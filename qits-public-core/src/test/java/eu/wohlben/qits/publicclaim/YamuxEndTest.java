package eu.wohlben.qits.publicclaim;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * A stream whose peer finished sending (FIN) keeps what arrived when the session ends, as Go's
 * yamux does: a reader gets the bytes, then the end. Before, the end dropped them, so a request or
 * answer that was complete on the wire was lost when the other side closed the session right
 * after it (the flaky stop test, tenth review).
 */
class YamuxEndTest {

  @Test
  void aFinishedStreamKeepsItsBytesWhenTheSessionEnds() throws Exception {
    byte[] body = "HTTP/1.1 200 OK\r\n\r\nhello".getBytes(StandardCharsets.US_ASCII);
    ByteArrayOutputStream wire = new ByteArrayOutputStream();
    frame(wire, Yamux.WINDOW_UPDATE, 1, 2, 0, new byte[0]); // SYN, stream 2
    frame(wire, Yamux.DATA, 0, 2, body.length, body);
    frame(wire, Yamux.WINDOW_UPDATE, 4, 2, 0, new byte[0]); // FIN
    java.util.concurrent.CountDownLatch accepted = new java.util.concurrent.CountDownLatch(1);
    ByteArrayInputStream frames = new ByteArrayInputStream(wire.toByteArray());
    // The frames, then the end of the input once the stream is accepted.
    InputStream in =
        new InputStream() {
          @Override
          public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
          }

          @Override
          public int read(byte[] b, int off, int len) throws IOException {
            int n = frames.read(b, off, len);
            if (n < 0) {
              try {
                accepted.await();
              } catch (InterruptedException e) {
                throw new IOException(e);
              }
            }
            return n;
          }
        };
    Yamux y = new Yamux(in, new ByteArrayOutputStream(), () -> {}, true, null);
    Yamux.Stream s = y.accept();
    accepted.countDown();
    // The session ends before anything is read.
    assertTrue(y.awaitEnd(5000), "the session ended");
    assertArrayEquals(body, s.input().readAllBytes());
  }

  private static void frame(ByteArrayOutputStream out, byte type, int flags, int id, int length, byte[] body) {
    ByteBuffer h = ByteBuffer.allocate(12);
    h.put((byte) 0).put(type).putShort((short) flags).putInt(id).putInt(length);
    out.writeBytes(h.array());
    out.writeBytes(body);
  }
}
