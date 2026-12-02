package ai.bale.chess.transport;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** In-memory reliable byte stream for JVM tests only. It is never a Bale
 *  connection. Writes are queued as chunks; reads return at most
 *  {@code chunkSize} bytes so tests can force partial-frame reads and
 *  coalescing. */
public final class LoopbackByteStream implements ByteStream {
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    private final ArrayDeque<byte[]> chunks = new ArrayDeque<>();
    private final int chunkSize;
    private LoopbackByteStream peer;
    private boolean open = true;

    private LoopbackByteStream(int chunkSize) {
        this.chunkSize = Math.max(1, chunkSize);
    }

    /** Pair with a maximum read size that is deliberately small in tests. */
    public static LoopbackByteStream[] pair(int chunkSize) {
        LoopbackByteStream a = new LoopbackByteStream(chunkSize);
        LoopbackByteStream b = new LoopbackByteStream(chunkSize);
        a.peer = b;
        b.peer = a;
        return new LoopbackByteStream[]{a, b};
    }

    public static LoopbackByteStream[] pair() {
        return pair(4096);
    }

    @Override public int read(byte[] buffer) throws IOException {
        if (buffer == null || buffer.length == 0) throw new IOException("empty read buffer");
        lock.lock();
        try {
            while (open && chunks.isEmpty()) changed.await();
            if (chunks.isEmpty()) return -1;
            byte[] head = chunks.peekFirst();
            int n = Math.min(Math.min(buffer.length, chunkSize), head.length);
            System.arraycopy(head, 0, buffer, 0, n);
            if (n == head.length) chunks.removeFirst();
            else {
                byte[] rest = new byte[head.length - n];
                System.arraycopy(head, n, rest, 0, rest.length);
                chunks.removeFirst();
                chunks.addFirst(rest);
            }
            return n;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", ex);
        } finally {
            lock.unlock();
        }
    }

    @Override public void write(byte[] data) throws IOException {
        if (data == null) throw new IOException("null write");
        LoopbackByteStream target = peer;
        if (target == null) throw new IOException("stream not paired");
        target.enqueue(data.clone());
    }

    private void enqueue(byte[] data) throws IOException {
        lock.lock();
        try {
            if (!open) throw new IOException("stream closed");
            chunks.addLast(data);
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    @Override public boolean isOpen() {
        lock.lock();
        try {
            return open;
        } finally {
            lock.unlock();
        }
    }

    @Override public void close() {
        lock.lock();
        try {
            if (!open) return;
            open = false;
            chunks.clear();
            changed.signalAll();
            if (peer != null) peer.closeFromPeer();
        } finally {
            lock.unlock();
        }
    }

    private void closeFromPeer() {
        lock.lock();
        try {
            open = false;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }
}
