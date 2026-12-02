//! Dedicated reliable application stream over a Bale call's QUIC carrier.
//! No NAT, TUN, SOCKS listener or direct socket is created. All public async
//! methods may wait for QUIC flow control; do not call them on an Android UI
//! thread. One application stream is opened per call.
use std::io;
use std::sync::{Arc, Weak};
use tokio::sync::{Mutex, watch};
use crate::{LkTunnel, TunnelRole};

/// Largest single application payload accepted on the stream. The Java layer
/// owns length-prefix framing (4-byte big-endian, same cap); this crate only
/// moves raw ordered bytes.
pub const MAX_APP_FRAME: usize = 64 * 1024;
/// Largest chunk returned by one [`AppStream::recv`] call. Kept small so the
/// Java framed reader observes real partial reads.
const MAX_CHUNK: usize = 8 * 1024;
const MAGIC: &[u8; 8] = b"BCHESS01";

fn error(message: impl std::fmt::Display) -> io::Error {
    io::Error::new(io::ErrorKind::Other, message.to_string())
}
fn closed() -> io::Error { io::Error::new(io::ErrorKind::BrokenPipe, "application stream closed") }

/// One ordered duplex QUIC byte stream. Sends are serialized and await QUIC
/// backpressure; reads return at most [`MAX_CHUNK`] bytes. Application
/// framing lives above this type (see `FramedChannel`/`FrameCodec` in
/// `bale-chess`). The caller must close the stream on call teardown.
pub struct AppStream {
    sender: Mutex<quinn::SendStream>,
    receiver: Mutex<quinn::RecvStream>,
    stop: watch::Sender<bool>,
    endpoint: Option<quinn::Endpoint>,
    tunnel: Weak<LkTunnel>,
}

impl AppStream {
    fn new(sender: quinn::SendStream, receiver: quinn::RecvStream,
           endpoint: Option<quinn::Endpoint>, tunnel: &Arc<LkTunnel>) -> Arc<Self> {
        let (stop, _) = watch::channel(false);
        Arc::new(Self { sender: Mutex::new(sender), receiver: Mutex::new(receiver),
                        stop, endpoint, tunnel: Arc::downgrade(tunnel) })
    }
    pub async fn send(&self, payload: &[u8]) -> io::Result<()> {
        if payload.is_empty() || payload.len() > MAX_APP_FRAME {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "invalid app frame length"));
        }
        let mut stop = self.stop.subscribe();
        if *stop.borrow() { return Err(closed()); }
        tokio::select! {
            _ = stop.changed() => Err(closed()),
            result = async {
                let mut stream = self.sender.lock().await;
                stream.write_all(payload).await.map_err(error)
            } => result,
        }
    }
    pub async fn recv(&self) -> io::Result<Vec<u8>> {
        let mut stop = self.stop.subscribe();
        if *stop.borrow() { return Err(closed()); }
        tokio::select! {
            _ = stop.changed() => Err(closed()),
            result = async {
                let mut stream = self.receiver.lock().await;
                let mut buffer = vec![0u8; MAX_CHUNK];
                match stream.read(&mut buffer).await.map_err(error)? {
                    Some(read) if read > 0 => {
                        buffer.truncate(read);
                        Ok(buffer)
                    }
                    _ => Err(closed()),
                }
            } => result,
        }
    }
    pub fn close(&self) {
        if self.stop.send_replace(true) { return; }
        if let Some(endpoint) = &self.endpoint {
            endpoint.close(0u32.into(), b"app stream closed");
            if let Some(tunnel) = self.tunnel.upgrade() {
                *tunnel.app_quic_endpoint.lock() = None;
                *tunnel.quic_rx_tx.lock() = None;
            }
        }
        // Cancellation drops any pending operation and releases its lock;
        // reset both halves without blocking the calling thread.
        if let Ok(mut sender) = self.sender.try_lock() { let _ = sender.reset(0u32.into()); }
        if let Ok(mut receiver) = self.receiver.try_lock() { let _ = receiver.stop(0u32.into()); }
    }
}
impl Drop for AppStream { fn drop(&mut self) { self.close(); } }

impl LkTunnel {
    /// Open the application channel using this tunnel's existing caller/client
    /// or acceptor/server role. The supplied deadline bounds handshake waits.
    /// Requires an already-connected call. Failure leaves no app endpoint.
    pub async fn open_app_stream(self: &Arc<Self>, timeout: std::time::Duration) -> io::Result<Arc<AppStream>> {
        if !self.is_connected() { return Err(io::Error::new(io::ErrorKind::NotConnected, "call not connected")); }
        if self.role == TunnelRole::Client {
            tokio::time::timeout(timeout, async {
                self.ensure_quic_client().await.map_err(error)?;
                let client = self.quic_client.lock().clone().ok_or_else(closed)?;
                let (mut sender, receiver) = client.connection.open_bi().await.map_err(error)?;
                // QUIC exposes a locally opened bi stream to its peer only
                // after data is written; preamble identifies this protocol.
                sender.write_all(MAGIC).await.map_err(error)?;
                Ok(AppStream::new(sender,receiver,None,self))
            }).await.map_err(|_| io::Error::new(io::ErrorKind::TimedOut,"app channel timeout"))?
        } else {
            let server = self.enable_quic_server().map_err(error)?;
            let endpoint = server.endpoint;
            *self.app_quic_endpoint.lock() = Some(endpoint.clone());
            let opened = tokio::time::timeout(timeout, async {
                // An earlier, cancelled client may have left a stale QUIC
                // Initial in flight. Do not let one incomplete handshake
                // prevent a later valid connection from being accepted.
                let mut attempts = tokio::task::JoinSet::new();
                loop {
                    tokio::select! {
                        incoming = endpoint.accept(), if attempts.len() < 8 => {
                            let incoming = incoming.ok_or_else(closed)?;
                            attempts.spawn(async move {
                                tokio::time::timeout(std::time::Duration::from_secs(10), async {
                                    let connection = incoming.await.map_err(error)?;
                                    let (sender,mut receiver) = connection.accept_bi().await.map_err(error)?;
                                    let mut magic=[0;8];receiver.read_exact(&mut magic).await.map_err(error)?;
                                    if &magic != MAGIC { return Err(io::Error::new(io::ErrorKind::InvalidData,"not a chess app stream")); }
                                    Ok((sender,receiver))
                                }).await.map_err(|_| io::Error::new(io::ErrorKind::TimedOut,"handshake timeout"))?
                            });
                        }
                        completed = attempts.join_next(), if !attempts.is_empty() => {
                            if let Some(Ok(Ok((sender, receiver)))) = completed {
                                return Ok(AppStream::new(sender,receiver,Some(endpoint.clone()),self));
                            }
                        }
                    }
                }
            }).await.unwrap_or_else(|_| Err(io::Error::new(io::ErrorKind::TimedOut,"app channel timeout")));
            if opened.is_err() {
                endpoint.close(0u32.into(),b"app stream open failed");
                *self.app_quic_endpoint.lock() = None;
                *self.quic_rx_tx.lock() = None;
            }
            opened
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::Duration;

    /// Reassembles the raw byte stream into exact-length reads, buffering any
    /// surplus bytes from a chunk.
    struct Reader {
        pending: Vec<u8>,
    }

    impl Reader {
        fn new() -> Self { Self { pending: Vec::new() } }

        async fn read_exact(&mut self, len: usize, stream: &AppStream) -> Vec<u8> {
            while self.pending.len() < len {
                let chunk = stream.recv().await.expect("chunk");
                assert!(!chunk.is_empty());
                assert!(chunk.len() <= MAX_CHUNK, "chunk larger than MAX_CHUNK");
                self.pending.extend_from_slice(&chunk);
            }
            let rest = self.pending.split_off(len);
            std::mem::replace(&mut self.pending, rest)
        }
    }

    #[test]
    fn app_stream_loopback_bytes_and_teardown() {
        crate::runtime().block_on(async {
            let (client, server) = crate::connect_loopback();
            let (c, s) = tokio::join!(
                client.open_app_stream(Duration::from_secs(20)),
                server.open_app_stream(Duration::from_secs(20))
            );
            let c = c.expect("client app stream");
            let s = s.expect("server app stream");
            assert!(server.nat.lock().is_none());
            assert!(server.quic_server_handle.lock().is_none());
            assert!(client.socks5_handle.lock().is_none());

            // Ordered, bidirectional raw bytes.
            c.send(b"first").await.unwrap();
            c.send(b"second").await.unwrap();
            let mut server_reader = Reader::new();
            assert_eq!(server_reader.read_exact(5, &s).await, b"first".to_vec());
            assert_eq!(server_reader.read_exact(6, &s).await, b"second".to_vec());

            let big = vec![7u8; MAX_APP_FRAME];
            let (sent, received) = tokio::join!(s.send(&big), async {
                let mut client_reader = Reader::new();
                client_reader.read_exact(MAX_APP_FRAME, &c).await
            });
            sent.unwrap();
            assert_eq!(received, big);

            // One recv never returns more than MAX_CHUNK bytes.
            s.send(&big).await.unwrap();
            let chunk = c.recv().await.unwrap();
            assert!(chunk.len() <= MAX_CHUNK);

            assert_eq!(c.send(&[]).await.unwrap_err().kind(), io::ErrorKind::InvalidInput);
            assert_eq!(
                c.send(&vec![0; MAX_APP_FRAME + 1]).await.unwrap_err().kind(),
                io::ErrorKind::InvalidInput
            );

            let pending = { let c = c.clone(); tokio::spawn(async move { c.recv().await }) };
            tokio::task::yield_now().await;
            c.close();
            assert!(tokio::time::timeout(Duration::from_secs(2), pending)
                .await
                .unwrap()
                .unwrap()
                .is_err());
            s.close();
            client.disconnect();
            server.disconnect();
        });
    }

    #[test]
    fn app_server_timeout_cleans_endpoint() {
        crate::runtime().block_on(async {
            let (client, server) = crate::connect_loopback();
            assert_eq!(
                server.open_app_stream(Duration::from_millis(20)).await.err().unwrap().kind(),
                io::ErrorKind::TimedOut
            );
            assert_eq!(
                server.open_app_stream(Duration::from_millis(20)).await.err().unwrap().kind(),
                io::ErrorKind::TimedOut
            );
            client.disconnect();
            server.disconnect();
        });
    }

    #[test]
    fn client_handshake_cancellation_allows_retry() {
        let _ = env_logger::builder().is_test(true).try_init();
        crate::runtime().block_on(async {
            let (client, server) = crate::connect_loopback();
            let first = client.open_app_stream(Duration::from_millis(40)).await;
            assert_eq!(first.err().unwrap().kind(), io::ErrorKind::TimedOut);
            assert!(client.quic_rx_tx.lock().is_none());
            let (c, s) = tokio::join!(
                client.open_app_stream(Duration::from_secs(20)),
                server.open_app_stream(Duration::from_secs(20))
            );
            c.unwrap().close();
            s.unwrap().close();
            client.disconnect();
            server.disconnect();
        });
    }
}
