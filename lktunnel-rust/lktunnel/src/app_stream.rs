//! Dedicated reliable application stream over a Bale call's QUIC carrier.
//! No NAT, TUN, SOCKS listener or direct socket is created. All public async
//! methods may wait for QUIC flow control; do not call them on an Android UI
//! thread. One application stream is opened per call.
use std::io;
use std::sync::{Arc, Weak};
use tokio::sync::{Mutex, watch};
use crate::{LkTunnel, TunnelRole};

pub const MAX_APP_FRAME: usize = 64 * 1024;
const MAGIC: &[u8; 8] = b"BCHESS01";

fn error(message: impl std::fmt::Display) -> io::Error {
    io::Error::new(io::ErrorKind::Other, message.to_string())
}
fn closed() -> io::Error { io::Error::new(io::ErrorKind::BrokenPipe, "application stream closed") }

/// One ordered duplex QUIC stream. Frame sends are serialized and await QUIC
/// backpressure; reads reject invalid lengths before allocating the payload.
/// The caller must close the stream on call teardown.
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
                stream.write_all(&(payload.len() as u32).to_be_bytes()).await.map_err(error)?;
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
                let mut header = [0u8;4];
                stream.read_exact(&mut header).await.map_err(error)?;
                let len = u32::from_be_bytes(header) as usize;
                if len == 0 || len > MAX_APP_FRAME {
                    return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid app frame length"));
                }
                let mut data = vec![0u8;len];
                stream.read_exact(&mut data).await.map_err(error)?;
                Ok(data)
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
    #[test]
    fn app_stream_loopback_frames_and_teardown() {
        crate::runtime().block_on(async {
            let (client, server) = crate::connect_loopback();
            let (c, s) = tokio::join!(client.open_app_stream(Duration::from_secs(20)),server.open_app_stream(Duration::from_secs(20)));
            let c = c.expect("client app stream"); let s = s.expect("server app stream");
            assert!(server.nat.lock().is_none());
            assert!(server.quic_server_handle.lock().is_none());
            assert!(client.socks5_handle.lock().is_none());
            c.send(b"first").await.unwrap(); c.send(b"second").await.unwrap();
            assert_eq!(s.recv().await.unwrap(), b"first"); assert_eq!(s.recv().await.unwrap(), b"second");
            let big = vec![7; MAX_APP_FRAME];
            let (sent, received) = tokio::join!(s.send(&big), c.recv());
            sent.unwrap(); assert_eq!(received.unwrap(), big);
            assert_eq!(c.send(&[]).await.unwrap_err().kind(),io::ErrorKind::InvalidInput);
            assert_eq!(c.send(&vec![0;MAX_APP_FRAME+1]).await.unwrap_err().kind(),io::ErrorKind::InvalidInput);
            let pending = { let c = c.clone(); tokio::spawn(async move { c.recv().await }) };
            tokio::task::yield_now().await;
            c.close();
            assert!(tokio::time::timeout(Duration::from_secs(2),pending).await.unwrap().unwrap().is_err());
            s.close(); client.disconnect(); server.disconnect();
        });
    }
    #[test]
    fn app_server_timeout_cleans_endpoint() {
        crate::runtime().block_on(async {
            let (client, server) = crate::connect_loopback();
            assert_eq!(server.open_app_stream(Duration::from_millis(20)).await.err().unwrap().kind(),io::ErrorKind::TimedOut);
            assert_eq!(server.open_app_stream(Duration::from_millis(20)).await.err().unwrap().kind(),io::ErrorKind::TimedOut);
            client.disconnect(); server.disconnect();
        });
    }
    #[test]
    fn app_stream_rejects_hostile_length() {
        crate::runtime().block_on(async {
            let (client,server)=crate::connect_loopback();
            let (a,b)=tokio::join!(client.open_app_stream(Duration::from_secs(20)),server.open_app_stream(Duration::from_secs(20)));
            let a=a.unwrap();let b=b.unwrap();
            a.sender.lock().await.write_all(&((MAX_APP_FRAME+1) as u32).to_be_bytes()).await.unwrap();
            assert_eq!(b.recv().await.unwrap_err().kind(),io::ErrorKind::InvalidData);
            a.close();b.close();client.disconnect();server.disconnect();
        });
    }

    #[test]
    fn client_handshake_cancellation_allows_retry() {
        let _ = env_logger::builder().is_test(true).try_init();
        crate::runtime().block_on(async {
            let (client,server)=crate::connect_loopback();
            let first=client.open_app_stream(Duration::from_millis(40)).await;
            assert_eq!(first.err().unwrap().kind(),io::ErrorKind::TimedOut);
            assert!(client.quic_rx_tx.lock().is_none());
            let (c,s)=tokio::join!(client.open_app_stream(Duration::from_secs(20)),server.open_app_stream(Duration::from_secs(20)));
            c.unwrap().close();s.unwrap().close();client.disconnect();server.disconnect();
        });
    }

}
