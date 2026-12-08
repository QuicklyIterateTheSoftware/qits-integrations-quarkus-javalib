package eu.wohlben.qits.publicclaim;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * A small yamux (hashicorp/yamux, its spec.md) session over one connection: the multiplexer
 * qits-public speaks. No maintained Java yamux exists, so this is the part of the spec the claim
 * needs, written to send the bytes hashicorp/yamux v0.1.2 sends (pinned by the Go golden files in
 * {@code src/test/resources/wire}).
 *
 * <ul>
 *   <li>A frame is a 12-byte header (version 0, type, flags, stream id, length, big-endian) and,
 *       for a data frame, length bytes.
 *   <li>The client opens odd streams, the server even ones. Opening sends a window update with
 *       SYN; accepting answers with ACK.
 *   <li>Each stream starts with a 256 KiB window each way. A reader returns window as it reads, once
 *       half the window is consumed, as Go does.
 *   <li>Close sends FIN (half-close); a reset (RST) or a session end aborts a stream.
 *   <li>A ping is answered; a go away ends the session's new streams.
 * </ul>
 *
 * <p>The peer is not trusted (qits-3523): a data frame longer than the window ends the session
 * before anything is allocated, a window update that would overflow ends it, and at most {@value
 * #ACCEPT_BACKLOG} opened streams wait to be accepted; one more is reset at once, as Go's
 * AcceptBacklog does. All streams together buffer at most {@value #MAX_SESSION_BUFFER} bytes; one
 * more ends the session.
 *
 * Blocking I/O on virtual threads: one reader thread per session; writers write under a lock.
 */
public final class Yamux implements Closeable {

  static final int HEADER = 12;
  static final byte DATA = 0;
  static final byte WINDOW_UPDATE = 1;
  static final byte PING = 2;
  static final byte GO_AWAY = 3;
  static final int SYN = 1;
  static final int ACK = 2;
  static final int FIN = 4;
  static final int RST = 8;
  static final int WINDOW = 256 * 1024;
  static final int ACCEPT_BACKLOG = 64;

  /** All streams of a session together buffer at most this many bytes; past it the session ends. */
  static final long MAX_SESSION_BUFFER = 8L * 1024 * 1024;

  /** Ping requests the peer may send per second, and the burst; above them the session ends. */
  static final int PINGS_PER_SECOND = 5;
  static final int PING_BURST = 20;

  /**
   * A stream whose data frames are more than this many and carry fewer than {@link
   * #MIN_BYTES_PER_FRAME} bytes on average ends the session: a peer slicing its data into tiny
   * frames only to cost work here.
   */
  static final int SMALL_FRAME_GRACE = 1024;
  static final int MIN_BYTES_PER_FRAME = 32;

  /** A write to the peer that takes longer than this ends the session. */
  static final long DEFAULT_WRITE_TIMEOUT_MILLIS = 10_000;

  private final DataInputStream in;
  private final OutputStream out;
  private final Closeable transport;
  private final Map<Integer, Stream> streams = new ConcurrentHashMap<>();
  private final LinkedBlockingQueue<Stream> accepts = new LinkedBlockingQueue<>();
  /** Bytes buffered by all streams together, unread. */
  private final java.util.concurrent.atomic.AtomicLong buffered =
      new java.util.concurrent.atomic.AtomicLong();
  private final Object writeLock = new Object();
  private final Object idLock = new Object();
  private int nextId;
  private volatile boolean closed;
  private volatile boolean remoteGoAway;
  private volatile IOException cause;
  private final Map<Integer, CountDownLatch> pings = new ConcurrentHashMap<>();
  private final AtomicInteger nextPing = new AtomicInteger();
  private final Thread reader;
  private final Consumer<Yamux> onEnd;
  /** The frame body buffer of the reader thread: one per session, not one per frame. */
  private final byte[] frameBody = new byte[WINDOW];
  /** Ping ids to answer; the reader never writes a pong itself. */
  private final java.util.concurrent.ArrayBlockingQueue<Integer> pongs =
      new java.util.concurrent.ArrayBlockingQueue<>(PING_BURST);
  private double pingTokens = PING_BURST;
  private long pingLast = System.nanoTime();
  /** When the write in progress started, or 0. */
  private volatile long writingSince;
  private volatile long writeTimeoutNanos = DEFAULT_WRITE_TIMEOUT_MILLIS * 1_000_000;

  private static final Stream END = new Stream(null, 0);

  /**
   * A session on a connection whose handshake is done.
   *
   * @param client true for the service's side (odd streams)
   * @param onEnd runs once, on the reader thread, when the session ends
   */
  public Yamux(
      InputStream in, OutputStream out, Closeable transport, boolean client, Consumer<Yamux> onEnd) {
    this.in = new DataInputStream(in);
    this.out = out;
    this.transport = transport;
    this.nextId = client ? 1 : 2;
    this.onEnd = onEnd == null ? s -> {} : onEnd;
    this.reader = Thread.ofVirtual().name("qits-public-yamux").start(this::readLoop);
    Thread.ofVirtual().name("qits-public-yamux-pong").start(this::pongLoop);
    Thread.ofVirtual().name("qits-public-yamux-writes").start(this::writeWatch);
  }

  /** For tests: how long a write may take before the session ends. */
  void writeTimeout(java.time.Duration d) {
    writeTimeoutNanos = d.toNanos();
  }

  /** Answers pings off the reader thread, so a peer that stops reading cannot stall reading. */
  private void pongLoop() {
    while (!closed) {
      Integer id;
      try {
        id = pongs.poll(1, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        return;
      }
      if (id != null) {
        try {
          frame(PING, ACK, 0, id, null, 0);
        } catch (IOException e) {
          return;
        }
      }
    }
  }

  /** Ends the session when one write has blocked longer than the write timeout. */
  private void writeWatch() {
    while (!closed) {
      try {
        Thread.sleep(Math.max(10, Math.min(500, writeTimeoutNanos / 4_000_000)));
      } catch (InterruptedException e) {
        return;
      }
      long since = writingSince;
      if (since != 0 && System.nanoTime() - since > writeTimeoutNanos) {
        end(new IOException("a write to the peer took longer than the write timeout"));
      }
    }
  }

  /** Opens a stream: a window update with SYN. */
  public Stream open() throws IOException {
    if (closed || remoteGoAway) {
      throw new IOException("the session is closed");
    }
    Stream s;
    synchronized (idLock) {
      s = new Stream(this, nextId);
      nextId += 2;
      streams.put(s.id, s);
    }
    s.state = State.SYN_SENT;
    frame(WINDOW_UPDATE, SYN, s.id, 0, null, 0);
    return s;
  }

  /** The next stream the peer opened, answered with ACK; null once the session ended. */
  public Stream accept() throws IOException {
    Stream s;
    try {
      s = accepts.take();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("interrupted");
    }
    if (s == END) {
      accepts.offer(END);
      return null;
    }
    s.windowUpdate();
    return s;
  }

  /** Pings the peer and waits for its answer; false when none came in time. */
  public boolean ping(long millis) throws IOException {
    int id = nextPing.getAndIncrement();
    CountDownLatch answered = new CountDownLatch(1);
    pings.put(id, answered);
    try {
      frame(PING, SYN, 0, id, null, 0);
      return answered.await(millis, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("interrupted");
    } finally {
      pings.remove(id);
    }
  }

  /** Sends a go away (normal termination): the peer opens no more streams. */
  public void goAway() throws IOException {
    frame(GO_AWAY, 0, 0, 0, null, 0);
  }

  public boolean isClosed() {
    return closed;
  }

  /** Why the session ended, if it ended on an error. */
  public IOException cause() {
    return cause;
  }

  /** Waits for the reader to end. */
  public boolean awaitEnd(long millis) throws InterruptedException {
    return reader.join(java.time.Duration.ofMillis(millis));
  }

  /** Ends the session: every stream is aborted and the connection closed. */
  @Override
  public void close() {
    end(null);
  }

  private void end(IOException why) {
    synchronized (this) {
      if (closed) {
        return;
      }
      closed = true;
      if (why != null) {
        cause = why;
      }
    }
    for (Stream s : streams.values()) {
      s.abort();
    }
    accepts.offer(END);
    try {
      transport.close();
    } catch (IOException ignored) {
      // closing anyway
    }
  }

  void frame(byte type, int flags, int id, int length, byte[] body, int offset) throws IOException {
    if (closed) {
      throw new IOException("the session is closed", cause);
    }
    ByteBuffer header = ByteBuffer.allocate(HEADER);
    header.put((byte) 0).put(type).putShort((short) flags).putInt(id).putInt(length);
    synchronized (writeLock) {
      if (closed) {
        throw new IOException("the session is closed", cause);
      }
      writingSince = System.nanoTime();
      try {
        out.write(header.array());
        if (type == DATA && length > 0) {
          out.write(body, offset, length);
        }
        out.flush();
      } catch (IOException e) {
        end(e);
        throw e;
      } finally {
        writingSince = 0;
      }
    }
  }

  private void readLoop() {
    try {
      byte[] header = new byte[HEADER];
      while (!closed) {
        in.readFully(header);
        ByteBuffer h = ByteBuffer.wrap(header);
        byte version = h.get();
        byte type = h.get();
        int flags = h.getShort() & 0xffff;
        int id = h.getInt();
        int length = h.getInt();
        if (version != 0) {
          throw new IOException("yamux version " + version + " is not known");
        }
        switch (type) {
          case DATA, WINDOW_UPDATE -> stream(type, flags, id, length);
          case PING -> {
            if ((flags & SYN) != 0) {
              long now = System.nanoTime();
              pingTokens = Math.min(PING_BURST, pingTokens + (now - pingLast) / 1e9 * PINGS_PER_SECOND);
              pingLast = now;
              if (pingTokens < 1 || !pongs.offer(length)) {
                throw new IOException("the peer sent pings faster than allowed");
              }
              pingTokens--;
            } else if ((flags & ACK) != 0) {
              CountDownLatch answered = pings.get(length);
              if (answered != null) {
                answered.countDown();
              }
            }
          }
          case GO_AWAY -> remoteGoAway = true;
          default -> throw new IOException("yamux frame type " + type + " is not known");
        }
      }
    } catch (EOFException e) {
      end(null);
    } catch (IOException e) {
      end(e);
    } finally {
      end(null);
      onEnd.accept(this);
    }
  }

  private void stream(byte type, int flags, int id, int length) throws IOException {
    Stream s = streams.get(id);
    if (type == DATA && (length < 0 || length > WINDOW)) {
      // Checked before any allocation: the length is the peer's word.
      throw new IOException("a data frame of " + length + " bytes is longer than any window");
    }
    boolean refused = false;
    if ((flags & SYN) != 0) {
      if (s != null) {
        throw new IOException("stream " + id + " opened twice");
      }
      s = new Stream(this, id);
      s.state = State.SYN_RECEIVED;
      if (accepts.size() >= ACCEPT_BACKLOG) {
        refused = true;
      } else {
        streams.put(id, s);
        accepts.offer(s);
      }
    }
    boolean body = type == DATA && length > 0;
    if (body) {
      in.readFully(frameBody, 0, length);
    }
    if (refused) {
      frame(WINDOW_UPDATE, RST, id, 0, null, 0);
      return;
    }
    if (s == null) {
      return; // a stream we already forgot: its frames are dropped, as Go does
    }
    if (type == WINDOW_UPDATE) {
      s.grow(length);
    } else if (type == DATA) {
      s.receive(frameBody, length);
    }
    s.flags(flags);
  }

  void forget(Stream s) {
    streams.remove(s.id);
  }

  enum State {
    INIT,
    SYN_SENT,
    SYN_RECEIVED,
    ESTABLISHED,
    LOCAL_CLOSE,
    REMOTE_CLOSE,
    CLOSED,
    RESET
  }

  /** One stream: a full-duplex byte pipe with half-close. */
  public static final class Stream implements Closeable {
    final Yamux session;
    final int id;
    State state = State.INIT;
    /**
     * What arrived and was not read yet: one ring buffer, grown as needed up to the window, so the
     * memory of a stream is its bytes, never its frame count.
     */
    private byte[] ring = new byte[0];
    private int bufferedBytes;
    private int head;
    private long dataFrames;
    private long dataBytes;
    private int recvWindow = WINDOW;
    private int sendWindow = WINDOW;
    private boolean discard;

    Stream(Yamux session, int id) {
      this.session = session;
      this.id = id;
    }

    public int id() {
      return id;
    }

    /** Reads at least one byte, or -1 at the peer's FIN; throws on a reset or a session end. */
    public int read(byte[] b, int off, int len) throws IOException {
      int n;
      synchronized (this) {
        while (bufferedBytes == 0) {
          if (state == State.RESET) {
            throw new IOException("stream " + id + " was reset");
          }
          if (state == State.REMOTE_CLOSE || state == State.CLOSED) {
            return -1;
          }
          if (session.closed) {
            throw new IOException("the session ended", session.cause);
          }
          waitHere();
        }
        n = Math.min(len, Math.min(bufferedBytes, ring.length - head));
        System.arraycopy(ring, head, b, off, n);
        head = (head + n) % ring.length;
        bufferedBytes -= n;
        session.buffered.addAndGet(-n);
        if (bufferedBytes == 0) {
          head = 0;
        }
      }
      windowUpdate();
      return n;
    }

    /** Writes all of b, as the peer's window lets it. */
    public void write(byte[] b, int off, int len) throws IOException {
      while (len > 0) {
        int n;
        int flags;
        synchronized (this) {
          while (sendWindow == 0) {
            if (state == State.RESET || session.closed) {
              throw new IOException("stream " + id + " is gone");
            }
            waitHere();
          }
          if (state == State.LOCAL_CLOSE || state == State.CLOSED || state == State.RESET) {
            throw new IOException("stream " + id + " is closed for writing");
          }
          n = Math.min(len, sendWindow);
          sendWindow -= n;
          flags = sendFlags();
        }
        session.frame(DATA, flags, id, n, b, off);
        off += n;
        len -= n;
      }
    }

    /** Half-closes: a window update with FIN. */
    @Override
    public void close() throws IOException {
      int flags;
      synchronized (this) {
        switch (state) {
          case SYN_SENT, SYN_RECEIVED, ESTABLISHED -> state = State.LOCAL_CLOSE;
          case REMOTE_CLOSE -> state = State.CLOSED;
          default -> {
            return;
          }
        }
        flags = sendFlags() | FIN;
        if (state == State.CLOSED) {
          session.forget(this);
        }
        notifyAll();
      }
      session.frame(WINDOW_UPDATE, flags, id, 0, null, 0);
    }

    /**
     * Done with a stream qits-public opened: half-closes it, drops what it buffered and forgets it,
     * so a peer that never closes its side holds no memory here. Its later frames are dropped.
     */
    public void finish() {
      synchronized (this) {
        drop();
      }
      try {
        close();
      } catch (IOException ignored) {
        // the session is gone; so is the stream
      }
      session.forget(this);
    }

    /** Aborts: RST, the peer's read fails. */
    public void reset() {
      synchronized (this) {
        if (state == State.CLOSED || state == State.RESET) {
          return;
        }
        state = State.RESET;
        drop();
        session.forget(this);
        notifyAll();
      }
      try {
        session.frame(WINDOW_UPDATE, RST, id, 0, null, 0);
      } catch (IOException ignored) {
        // the session is gone; so is the stream
      }
    }

    /** Go's sendFlags: ACK on the first frame after the peer's SYN. */
    private int sendFlags() {
      if (state == State.SYN_RECEIVED) {
        state = State.ESTABLISHED;
        return ACK;
      }
      return 0;
    }

    /** Go's sendWindowUpdate: returns window once half is consumed, or carries the ACK. */
    void windowUpdate() throws IOException {
      int delta;
      int flags;
      synchronized (this) {
        delta = (WINDOW - bufferedBytes) - recvWindow;
        flags = sendFlags();
        if (delta < WINDOW / 2 && flags == 0) {
          return;
        }
        recvWindow += delta;
      }
      session.frame(WINDOW_UPDATE, flags, id, delta, null, 0);
    }

    synchronized void receive(byte[] body, int length) throws IOException {
      dataFrames++;
      dataBytes += length;
      if (dataFrames > SMALL_FRAME_GRACE && dataBytes < dataFrames * MIN_BYTES_PER_FRAME) {
        throw new IOException(
            "stream " + id + " got " + dataFrames + " data frames for " + dataBytes + " bytes");
      }
      if (discard || length == 0) {
        return;
      }
      if (length > recvWindow) {
        throw new IOException("stream " + id + " overran its window");
      }
      recvWindow -= length;
      long total = session.buffered.addAndGet(length);
      if (total > MAX_SESSION_BUFFER) {
        throw new IOException("the session buffers " + total + " bytes, more than " + MAX_SESSION_BUFFER);
      }
      int need = bufferedBytes + length;
      if (need > ring.length) {
        int size = Math.max(4096, ring.length);
        while (size < need) {
          size *= 2;
        }
        byte[] grown = new byte[Math.min(size, WINDOW)];
        copyOut(grown);
        ring = grown;
        head = 0;
      }
      int tail = (head + bufferedBytes) % ring.length;
      int first = Math.min(length, ring.length - tail);
      System.arraycopy(body, 0, ring, tail, first);
      System.arraycopy(body, first, ring, 0, length - first);
      bufferedBytes += length;
      notifyAll();
    }

    /** Copies the buffered bytes, in order, to the start of to. */
    private void copyOut(byte[] to) {
      int first = Math.min(bufferedBytes, ring.length - head);
      if (first > 0) {
        System.arraycopy(ring, head, to, 0, first);
      }
      if (bufferedBytes > first) {
        System.arraycopy(ring, 0, to, first, bufferedBytes - first);
      }
    }

    synchronized void grow(int delta) throws IOException {
      if (delta < 0 || (long) sendWindow + delta > Integer.MAX_VALUE) {
        throw new IOException("stream " + id + " got a window update of " + delta);
      }
      sendWindow += delta;
      notifyAll();
    }

    synchronized void flags(int flags) {
      if ((flags & ACK) != 0 && state == State.SYN_SENT) {
        state = State.ESTABLISHED;
      }
      if ((flags & FIN) != 0) {
        switch (state) {
          case SYN_SENT, SYN_RECEIVED, ESTABLISHED -> state = State.REMOTE_CLOSE;
          case LOCAL_CLOSE -> {
            state = State.CLOSED;
            session.forget(this);
          }
          default -> {}
        }
      }
      if ((flags & RST) != 0) {
        state = State.RESET;
        session.forget(this);
      }
      notifyAll();
    }

    /** Drops what the stream buffered and any data that still arrives for it. */
    private synchronized void drop() {
      discard = true;
      ring = new byte[0];
      session.buffered.addAndGet(-bufferedBytes);
      bufferedBytes = 0;
      head = 0;
    }

    synchronized void abort() {
      if (state != State.CLOSED) {
        state = State.RESET;
      }
      notifyAll();
    }

    private void waitHere() throws InterruptedIOException {
      try {
        wait(TimeUnit.SECONDS.toMillis(1));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException("interrupted");
      }
    }

    /** This stream as an InputStream. */
    public InputStream input() {
      return new InputStream() {
        @Override
        public int read() throws IOException {
          byte[] one = new byte[1];
          int n = Stream.this.read(one, 0, 1);
          return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
          return len == 0 ? 0 : Stream.this.read(b, off, len);
        }
      };
    }

    /** This stream as an OutputStream; close half-closes. */
    public OutputStream output() {
      return new OutputStream() {
        @Override
        public void write(int b) throws IOException {
          Stream.this.write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
          Stream.this.write(b, off, len);
        }

        @Override
        public void close() throws IOException {
          Stream.this.close();
        }
      };
    }
  }
}
