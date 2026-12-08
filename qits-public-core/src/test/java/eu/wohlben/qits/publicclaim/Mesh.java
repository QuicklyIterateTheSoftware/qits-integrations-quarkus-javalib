package eu.wohlben.qits.publicclaim;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/** Swarm's ingress mesh in small: one published port, each new connection to the current task. */
final class Mesh implements AutoCloseable {
  private final ServerSocket server;
  volatile int target;

  Mesh(int target) throws IOException {
    this.target = target;
    server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    Thread.ofVirtual().start(this::loop);
  }

  int port() {
    return server.getLocalPort();
  }

  private void loop() {
    while (!server.isClosed()) {
      try {
        Socket in = server.accept();
        Socket out = new Socket();
        out.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), target), 2000);
        pipe(in, out);
        pipe(out, in);
      } catch (IOException e) {
        if (server.isClosed()) {
          return;
        }
      }
    }
  }

  private static void pipe(Socket from, Socket to) {
    Thread.ofVirtual().start(() -> {
      try (InputStream i = from.getInputStream(); OutputStream o = to.getOutputStream()) {
        i.transferTo(o);
      } catch (IOException ignored) {
        // one side ended
      } finally {
        try {
          from.close();
          to.close();
        } catch (IOException ignored) {
          // closing
        }
      }
    });
  }

  @Override
  public void close() throws IOException {
    server.close();
  }
}
