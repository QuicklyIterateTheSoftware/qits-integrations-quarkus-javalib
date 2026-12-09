package eu.wohlben.qits.publicclaim;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.Test;

/**
 * The wire as Go speaks it: the golden files of qits-integrations-golib's publicclaim
 * (testdata/wire, copied to src/test/resources/wire). Java writes the same control lines, and a
 * Java session doing what the Go session did writes the same bytes, on either side.
 */
class WireTest {

  static byte[] resource(String name) throws IOException {
    try (InputStream in = WireTest.class.getResourceAsStream("/wire/" + name)) {
      return in.readAllBytes();
    }
  }

  /** The frames of a pinned file, each with its body. */
  static List<byte[]> frames(byte[] all) {
    List<byte[]> out = new ArrayList<>();
    ByteBuffer b = ByteBuffer.wrap(all);
    while (b.hasRemaining()) {
      int start = b.position();
      b.get();
      byte type = b.get();
      b.getShort();
      b.getInt();
      int length = b.getInt();
      if (type == Yamux.DATA) {
        b.position(b.position() + length);
      }
      byte[] frame = new byte[b.position() - start];
      System.arraycopy(all, start, frame, 0, frame.length);
      out.add(frame);
    }
    return out;
  }

  @Test
  void theControlLinesAreGos() throws IOException {
    List<Message> messages =
        List.of(
            Message.claim(
                List.of("/onboarding/api/redeem", "/onboarding/hooks"),
                "qits-onboarding-service", "2026.1208.120000", "a1b2c3d4e5f6"),
            new Message("claimed", List.of("/onboarding/api/redeem", "/onboarding/hooks"),
                null, null, "public-task-1", null, null, null),
            new Message("refused", null, null, null, null, null, "not-declared", "/githost/api"),
            new Message("refused", null, null, null, null, null, "draining", null),
            Message.of("goaway"),
            new Message("revoked", null, null, null, null, null, null, "/onboarding/hooks"),
            Message.of("release"));
    StringBuilder all = new StringBuilder();
    messages.forEach(m -> all.append(m.line()));
    String golden = new String(resource("control.jsonl"), StandardCharsets.UTF_8);
    assertEquals(golden, all.toString());
    String[] lines = golden.split("\n");
    for (int i = 0; i < lines.length; i++) {
      assertEquals(messages.get(i), Message.parse(lines[i]), lines[i]);
    }
  }

  /** What the peer sends, frame by frame, when the test says. */
  static final class Feed extends InputStream {
    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
    private byte[] current = new byte[0];
    private int pos;

    void send(byte[] b) {
      queue.add(b);
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      while (pos == current.length) {
        try {
          current = queue.take();
        } catch (InterruptedException e) {
          throw new IOException(e);
        }
        pos = 0;
        if (current.length == 0) {
          return -1;
        }
      }
      int n = Math.min(len, current.length - pos);
      System.arraycopy(current, pos, b, off, n);
      pos += n;
      return n;
    }
  }

  /** What one side wrote. */
  static final class Recorder extends OutputStream {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    @Override
    public synchronized void write(int b) {
      out.write(b);
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) {
      out.write(b, off, len);
    }

    synchronized byte[] bytes() {
      return out.toByteArray();
    }

    synchronized int size() {
      return out.size();
    }
  }

  static void waitFor(Recorder r, int size) throws InterruptedException {
    for (int i = 0; i < 500 && r.size() < size; i++) {
      Thread.sleep(10);
    }
    assertTrue(r.size() >= size, "wrote " + r.size() + " of " + size + " bytes");
  }

  static byte[] readAll(Yamux.Stream s) throws IOException {
    return s.input().readAllBytes();
  }

  static byte[] readN(Yamux.Stream s, int n) throws IOException {
    return s.input().readNBytes(n);
  }

  static final byte[] CLAIM =
      "{\"op\":\"claim\",\"prefixes\":[\"/a\"],\"service\":\"svc\",\"version\":\"1\",\"instance\":\"h\"}\n"
          .getBytes(StandardCharsets.UTF_8);
  static final byte[] CLAIMED =
      "{\"op\":\"claimed\",\"prefixes\":[\"/a\"],\"task\":\"t\"}\n".getBytes(StandardCharsets.UTF_8);
  static final byte[] REQUEST =
      "GET /a HTTP/1.1\r\nHost: public.qits.example.test\r\n\r\n".getBytes(StandardCharsets.UTF_8);
  static final byte[] RESPONSE = "HTTP/1.1 204 No Content\r\n\r\n".getBytes(StandardCharsets.UTF_8);

  /** The service's side: the Java client writes client.bin when Go's server writes server.bin. */
  @Test
  void theClientSideWritesWhatGoWrites() throws Exception {
    byte[] golden = resource("client.bin");
    List<byte[]> server = frames(resource("server.bin"));
    Feed feed = new Feed();
    Recorder out = new Recorder();
    Yamux y = new Yamux(feed, out, () -> {}, true, null);

    Yamux.Stream control = y.open();
    control.write(CLAIM, 0, CLAIM.length);
    feed.send(server.get(0)); // ACK of the control stream
    feed.send(server.get(1)); // claimed
    assertArrayEquals(CLAIMED, readN(control, CLAIMED.length));

    feed.send(server.get(2)); // SYN of a request stream
    Yamux.Stream request = y.accept();
    assertEquals(2, request.id());
    feed.send(server.get(3)); // the request
    feed.send(server.get(4)); // FIN
    assertArrayEquals(REQUEST, readAll(request));
    request.write(RESPONSE, 0, RESPONSE.length);
    request.close();

    feed.send(server.get(5)); // ping
    waitFor(out, golden.length);
    feed.send(server.get(6)); // go away
    assertEquals(hex(golden), hex(out.bytes()));
    y.close();
  }

  /** qits-public's side, as the test double speaks it: server.bin. */
  @Test
  void theTestDoublesServerSideWritesWhatGoWrites() throws Exception {
    byte[] golden = resource("server.bin");
    List<byte[]> client = frames(resource("client.bin"));
    Feed feed = new Feed();
    Recorder out = new Recorder();
    Yamux y = new Yamux(feed, out, () -> {}, false, null);

    feed.send(client.get(0)); // SYN of the control stream
    feed.send(client.get(1)); // claim
    Yamux.Stream control = y.accept();
    assertArrayEquals(CLAIM, readN(control, CLAIM.length));
    control.write(CLAIMED, 0, CLAIMED.length);

    Yamux.Stream request = y.open();
    feed.send(client.get(2)); // ACK
    Thread.sleep(50);
    request.write(REQUEST, 0, REQUEST.length);
    request.close();
    feed.send(client.get(3)); // the response
    feed.send(client.get(4)); // FIN
    assertArrayEquals(RESPONSE, readAll(request));

    Thread pong = Thread.ofVirtual().start(() -> {
      try {
        Thread.sleep(100);
      } catch (InterruptedException ignored) {
        // on
      }
      feed.send(client.get(5));
    });
    assertTrue(y.ping(5000));
    pong.join();
    y.goAway();
    assertEquals(hex(golden), hex(out.bytes()));
    y.close();
  }

  /** A data frame larger than the window the stream granted ends the session. */
  @Test
  void aStreamThatOverrunsItsWindowEndsTheSession() throws Exception {
    Feed feed = new Feed();
    Yamux y = new Yamux(feed, new Recorder(), () -> {}, true, null);
    ByteBuffer syn = ByteBuffer.allocate(12).put((byte) 0).put(Yamux.WINDOW_UPDATE)
        .putShort((short) Yamux.SYN).putInt(2).putInt(0);
    feed.send(syn.array());
    int big = Yamux.WINDOW + 1;
    ByteBuffer data = ByteBuffer.allocate(12 + big).put((byte) 0).put(Yamux.DATA).putShort((short) 0)
        .putInt(2).putInt(big);
    feed.send(data.array());
    assertTrue(y.awaitEnd(5000));
    assertTrue(y.isClosed());
  }

  /**
   * qits-3579: the peer answered and sent FIN, then the session ended before the answer was read.
   * The answer is whole: it reads to its end, not as a reset.
   */
  @Test
  void aStreamThePeerFinishedReadsToItsEndAfterTheSessionEnds() throws Exception {
    Feed feed = new Feed();
    Yamux y = new Yamux(feed, new Recorder(), () -> {}, false, null);
    Yamux.Stream s = y.open();
    feed.send(header(Yamux.WINDOW_UPDATE, Yamux.ACK, s.id(), 0));
    feed.send(data(s.id(), RESPONSE));
    feed.send(header(Yamux.WINDOW_UPDATE, Yamux.FIN, s.id(), 0));
    feed.send(new byte[0]);
    assertTrue(y.awaitEnd(5000));
    assertArrayEquals(RESPONSE, readAll(s));
  }

  /** A stream the peer never finished is cut when the session ends: no truncated answer. */
  @Test
  void aStreamThePeerDidNotFinishIsResetWhenTheSessionEnds() throws Exception {
    Feed feed = new Feed();
    Yamux y = new Yamux(feed, new Recorder(), () -> {}, false, null);
    Yamux.Stream s = y.open();
    feed.send(header(Yamux.WINDOW_UPDATE, Yamux.ACK, s.id(), 0));
    feed.send(data(s.id(), RESPONSE));
    feed.send(new byte[0]);
    assertTrue(y.awaitEnd(5000));
    assertArrayEquals(RESPONSE, readN(s, RESPONSE.length));
    IOException cut = assertThrows(IOException.class, () -> readAll(s));
    assertEquals("stream " + s.id() + " was reset", cut.getMessage());
  }

  static byte[] header(byte type, int flags, int id, int length) {
    return ByteBuffer.allocate(Yamux.HEADER).put((byte) 0).put(type).putShort((short) flags)
        .putInt(id).putInt(length).array();
  }

  static byte[] data(int id, byte[] body) {
    return ByteBuffer.allocate(Yamux.HEADER + body.length).put(header(Yamux.DATA, 0, id, body.length))
        .put(body).array();
  }

  static String hex(byte[] b) {
    StringBuilder s = new StringBuilder();
    for (byte x : b) {
      s.append(String.format("%02x", x));
    }
    return s.toString();
  }
}
