package eu.wohlben.qits.publicclaim;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * One request from qits-public, on one stream (qits-3523). qits-public is treated as hostile, so
 * nothing it sends is spliced: the request is parsed and checked here, and exactly one well-formed
 * HTTP/1.1 request, built anew, goes to the service's own HTTP port, with {@code Connection:
 * close}. Nothing after the request is read. The service's answer, which is trusted, is copied
 * back.
 *
 * <ul>
 *   <li>400: a request line that is not {@code METHOD /path[?query] HTTP/1.x}, {@code CONNECT}, an
 *       upgrade, a path {@link Guard#canonicalPath} refuses, a malformed header line (obs-fold, a
 *       space before the colon, a bare CR or LF, NUL), ambiguous framing (Content-Length with
 *       Transfer-Encoding, two Content-Lengths, a Transfer-Encoding but chunked), a declared
 *       Trailer.
 *   <li>404: a path outside every claimed prefix.
 *   <li>413 and 431: a body or a head over its bound.
 *   <li>Cut (reset): headers slower than the header timeout, a body slower than the body timeout,
 *       or no byte moving either way for the idle timeout.
 * </ul>
 */
final class PublicExchange {

  /** Binds the local socket to the address that marks a public request inside the service. */
  interface Sockets {
    void bind(Socket local) throws IOException;
  }

  private final Yamux.Stream stream;
  private final Guard guard;
  private final List<String> prefixes;
  private final String targetHost;
  private final int targetPort;
  private final Sockets sockets;
  private final In in;
  private final OutputStream out;

  private volatile long lastActivity = System.nanoTime();
  private volatile long phaseDeadline;
  /** Every request ends then, the answer included. */
  private volatile long requestEnd;
  private volatile boolean finished;
  private volatile Socket local;

  PublicExchange(
      Yamux.Stream stream, Guard guard, List<String> prefixes, String targetHost, int targetPort,
      Sockets sockets) {
    this.stream = stream;
    this.guard = guard;
    this.prefixes = prefixes;
    this.targetHost = targetHost;
    this.targetPort = targetPort;
    this.sockets = sockets;
    this.in = new In(stream.input());
    OutputStream raw = stream.output();
    this.out =
        new OutputStream() {
          @Override
          public void write(int b) throws IOException {
            raw.write(b);
            lastActivity = System.nanoTime();
          }

          @Override
          public void write(byte[] b, int off, int len) throws IOException {
            raw.write(b, off, len);
            lastActivity = System.nanoTime();
          }
        };
  }

  /** A refusal: the status and its text. */
  static final class Refused extends Exception {
    final int status;

    Refused(int status, String message) {
      super(message, null, false, false);
      this.status = status;
    }
  }

  /** Serves the one request; never throws. */
  void run() {
    requestEnd = System.nanoTime() + guard.maxRequestDuration().toNanos();
    phaseDeadline = System.nanoTime() + guard.headerTimeout().toNanos();
    Thread watchdog = Thread.ofVirtual().name("qits-public-watchdog").start(this::watch);
    try {
      serve();
    } catch (Refused r) {
      answer(r.status, r.getMessage());
    } catch (IOException | RuntimeException e) {
      stream.reset();
    } finally {
      finished = true;
      watchdog.interrupt();
      Socket l = local;
      if (l != null) {
        closeQuietly(l);
      }
      stream.finish();
    }
  }

  /**
   * Cuts the stream at the phase deadline, when nothing moved either way for the idle timeout (a
   * write with no progress included), or at the request's maximum duration.
   */
  private void watch() {
    long idle = guard.idleTimeout().toNanos();
    while (!finished) {
      long now = System.nanoTime();
      long wait =
          Math.min(Math.min(phaseDeadline - now, lastActivity + idle - now), requestEnd - now);
      if (wait <= 0) {
        stream.reset();
        Socket l = local;
        if (l != null) {
          closeQuietly(l);
        }
        return;
      }
      try {
        // At most 50 ms: a new phase moves the deadline.
        Thread.sleep(Math.max(1, Math.min(50, wait / 1_000_000)));
      } catch (InterruptedException e) {
        return;
      }
    }
  }

  private void serve() throws IOException, Refused {
    Head head = readHead();
    String prefix = Guard.match(head.path, prefixes);
    if (prefix == null) {
      throw new Refused(404, "404 page not found");
    }
    // The body bound counts the bytes spliced; a compressed body would pass it and grow past it in
    // a service that decompresses (ninth review). Only identity passes; the header is not sent.
    if (head.compressed) {
      throw new Refused(415, "415 a public request body is not compressed");
    }
    if (head.contentLength > guard.maxBodyBytes()) {
      throw new Refused(413, "413 request body too large");
    }
    phaseDeadline = System.nanoTime() + guard.bodyTimeout().toNanos();

    StringBuilder req = new StringBuilder(512);
    req.append(head.method).append(' ').append(head.target).append(" HTTP/1.1\r\n");
    req.append("Host: ").append(guard.publicHost()).append("\r\n");
    List<String> cookies = new ArrayList<>();
    for (String[] h : head.headers) {
      if (h[0].equalsIgnoreCase("cookie")) {
        cookies.add(h[1]);
      } else if (guard.allows(h[0]) && !h[0].equalsIgnoreCase("content-length")) {
        req.append(h[0]).append(": ").append(h[1]).append("\r\n");
      }
    }
    String cookie = PublicCookies.build(cookies, List.of());
    if (cookie != null) {
      req.append("Cookie: ").append(cookie).append("\r\n");
    }
    req.append("X-Forwarded-Host: ").append(guard.publicHost()).append("\r\n");
    req.append("X-Forwarded-Proto: https\r\n");
    req.append(Guard.PREFIX_HEADER).append(": ").append(prefix).append("\r\n");
    if (head.chunked) {
      req.append("Transfer-Encoding: chunked\r\n");
    } else if (head.contentLength >= 0) {
      req.append("Content-Length: ").append(head.contentLength).append("\r\n");
    }
    req.append("Connection: close\r\n\r\n");

    Socket l = new Socket();
    local = l;
    try {
      sockets.bind(l);
      l.connect(new InetSocketAddress(targetHost, targetPort), 5_000);
    } catch (IOException e) {
      throw new Refused(502, "502 the service cannot be reached");
    }
    OutputStream toService = l.getOutputStream();
    // No half-close after the request: Vert.x drops a connection whose input ends before it
    // answers. Connection: close ends it after the answer.
    try {
      toService.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
      if (head.chunked) {
        chunked(toService);
      } else if (head.contentLength > 0) {
        copy(toService, head.contentLength);
      }
      toService.flush();
    } catch (ServiceGone e) {
      // the service answered early and stopped reading; relay what it said
    }
    phaseDeadline = Long.MAX_VALUE;
    InputStream fromService = l.getInputStream();
    byte[] buf = new byte[16 * 1024];
    int n;
    while ((n = fromService.read(buf)) >= 0) {
      out.write(buf, 0, n);
    }
    stream.close();
  }

  /** A write to the service failed: it closed its side. */
  private static final class ServiceGone extends IOException {}

  private void write(OutputStream to, byte[] b, int off, int len) throws ServiceGone {
    try {
      to.write(b, off, len);
    } catch (IOException e) {
      throw new ServiceGone();
    }
  }

  private void copy(OutputStream to, long length) throws IOException {
    byte[] buf = new byte[16 * 1024];
    long left = length;
    while (left > 0) {
      int n = in.read(buf, 0, (int) Math.min(buf.length, left));
      if (n < 0) {
        throw new IOException("the body ended early");
      }
      write(to, buf, 0, n);
      left -= n;
    }
  }

  /** Decodes the chunked body within the bound and sends it chunked again, without trailers. */
  private void chunked(OutputStream to) throws IOException, Refused {
    long total = 0;
    byte[] buf = new byte[16 * 1024];
    while (true) {
      String line = in.line(1024);
      if (line == null) {
        throw new IOException("the body ended early");
      }
      int semi = line.indexOf(';');
      String hex = semi >= 0 ? line.substring(0, semi) : line;
      // Hex digits only: no sign, no space, 1 to 15 digits, so the size is never negative.
      if (!CHUNK_SIZE.matcher(hex).matches()) {
        throw new Refused(400, "400 bad chunk size");
      }
      long size = Long.parseLong(hex, 16);
      if (size < 0) {
        throw new Refused(400, "400 bad chunk size");
      }
      if (size == 0) {
        break;
      }
      // Checked before adding, so no sum can overflow past the bound.
      if (size > guard.maxBodyBytes() - total) {
        throw new Refused(413, "413 request body too large");
      }
      total += size;
      byte[] sizeLine = (Long.toHexString(size) + "\r\n").getBytes(StandardCharsets.US_ASCII);
      write(to, sizeLine, 0, sizeLine.length);
      long left = size;
      while (left > 0) {
        int n = in.read(buf, 0, (int) Math.min(buf.length, left));
        if (n < 0) {
          throw new IOException("the body ended early");
        }
        write(to, buf, 0, n);
        left -= n;
      }
      String end = in.line(2);
      if (end == null || !end.isEmpty()) {
        throw new Refused(400, "400 bad chunk");
      }
      write(to, CRLF, 0, 2);
    }
    // Trailers are read within the head bound and dropped: none reaches the service.
    int budget = guard.maxHeaderBytes();
    String t;
    while ((t = in.line(budget)) != null && !t.isEmpty()) {
      budget -= t.length() + 2;
    }
    if (t == null) {
      throw new IOException("the trailers did not end");
    }
    write(to, LAST_CHUNK, 0, LAST_CHUNK.length);
  }

  private static final byte[] CRLF = {'\r', '\n'};
  private static final java.util.regex.Pattern CHUNK_SIZE =
      java.util.regex.Pattern.compile("[0-9a-fA-F]{1,15}");
  private static final byte[] LAST_CHUNK = "0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

  /** The parsed head. */
  private record Head(
      String method, String target, String path, List<String[]> headers, long contentLength,
      boolean chunked, boolean compressed) {}

  private Head readHead() throws IOException, Refused {
    int budget = guard.maxHeaderBytes();
    String requestLine = in.line(budget);
    if (requestLine == null) {
      throw new IOException("no request");
    }
    budget -= requestLine.length() + 2;
    String[] parts = requestLine.split(" ", -1);
    if (parts.length != 3 || !parts[0].matches("[A-Z]{1,20}")) {
      throw new Refused(400, "400 bad request line");
    }
    String method = parts[0];
    String target = parts[1];
    String version = parts[2];
    if (!version.equals("HTTP/1.1") && !version.equals("HTTP/1.0")) {
      throw new Refused(400, "400 only HTTP/1.x");
    }
    if (method.equals("CONNECT")) {
      throw new Refused(400, "400 no CONNECT on a public request");
    }
    if (!target.startsWith("/")) {
      throw new Refused(400, "400 the target must be a path");
    }
    for (int i = 0; i < target.length(); i++) {
      char c = target.charAt(i);
      if (c <= 0x20 || c >= 0x7f || c == '#') {
        throw new Refused(400, "400 bad request target");
      }
    }
    int q = target.indexOf('?');
    String path = Guard.canonicalPath(q >= 0 ? target.substring(0, q) : target);
    if (path == null) {
      throw new Refused(400, "400 the path holds a dot segment, an escaped slash or ';'");
    }

    List<String[]> headers = new ArrayList<>();
    long contentLength = -1;
    boolean chunked = false;
    boolean transferEncoding = false;
    boolean compressed = false;
    while (true) {
      String line = in.line(budget);
      if (line == null) {
        throw new IOException("the head did not end");
      }
      budget -= line.length() + 2;
      if (line.isEmpty()) {
        break;
      }
      if (line.charAt(0) == ' ' || line.charAt(0) == '\t') {
        throw new Refused(400, "400 obsolete line folding");
      }
      int colon = line.indexOf(':');
      if (colon < 1) {
        throw new Refused(400, "400 bad header line");
      }
      String name = line.substring(0, colon);
      if (!token(name)) {
        throw new Refused(400, "400 bad header name");
      }
      String value = line.substring(colon + 1).strip();
      for (int i = 0; i < value.length(); i++) {
        char c = value.charAt(i);
        if ((c < 0x20 && c != '\t') || c == 0x7f) {
          // Every C0 control but HTAB, and DEL (RFC 9110 field-value).
          throw new Refused(400, "400 bad header value");
        }
      }
      String lower = name.toLowerCase(Locale.ROOT);
      switch (lower) {
        case "content-length" -> {
          long v;
          try {
            if (!value.matches("[0-9]{1,18}")) {
              throw new NumberFormatException();
            }
            v = Long.parseLong(value);
          } catch (NumberFormatException e) {
            throw new Refused(400, "400 bad Content-Length");
          }
          if (contentLength >= 0 && contentLength != v) {
            throw new Refused(400, "400 two Content-Lengths");
          }
          contentLength = v;
        }
        case "transfer-encoding" -> {
          if (transferEncoding || !value.equalsIgnoreCase("chunked")) {
            throw new Refused(400, "400 only Transfer-Encoding: chunked");
          }
          transferEncoding = true;
          chunked = true;
        }
        case "content-encoding" -> {
          for (String coding : value.split(",")) {
            String c = coding.strip();
            if (!c.isEmpty() && !c.equalsIgnoreCase("identity")) {
              compressed = true;
            }
          }
        }
        case "upgrade" -> throw new Refused(400, "400 no upgrade on a public request");
        case "trailer" -> throw new Refused(400, "400 no trailers on a public request");
        case "connection" -> {
          for (String tok : value.split(",")) {
            if (tok.strip().equalsIgnoreCase("upgrade")) {
              throw new Refused(400, "400 no upgrade on a public request");
            }
          }
        }
        default -> {}
      }
      headers.add(new String[] {name, value});
    }
    if (chunked && contentLength >= 0) {
      throw new Refused(400, "400 Content-Length and Transfer-Encoding together");
    }
    return new Head(method, target, path, headers, contentLength, chunked, compressed);
  }

  private static boolean token(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      boolean ok =
          (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
              || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
      if (!ok) {
        return false;
      }
    }
    return !s.isEmpty();
  }

  private void answer(int status, String text) {
    byte[] body = (text + "\n").getBytes(StandardCharsets.UTF_8);
    String head =
        "HTTP/1.1 " + status + " " + reason(status) + "\r\nContent-Type: text/plain; charset=utf-8\r\n"
            + "Content-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
    try {
      out.write(head.getBytes(StandardCharsets.US_ASCII));
      out.write(body);
      stream.close();
    } catch (IOException e) {
      stream.reset();
    }
  }

  private static String reason(int status) {
    return switch (status) {
      case 400 -> "Bad Request";
      case 404 -> "Not Found";
      case 413 -> "Content Too Large";
      case 415 -> "Unsupported Media Type";
      case 431 -> "Request Header Fields Too Large";
      case 502 -> "Bad Gateway";
      default -> "Error";
    };
  }

  private static void closeQuietly(Socket s) {
    try {
      s.close();
    } catch (IOException ignored) {
      // closing anyway
    }
  }

  /** The stream's input, buffered, with bounded CRLF lines; every byte read counts as activity. */
  private final class In {
    private final InputStream raw;
    private final byte[] buf = new byte[8192];
    private int pos;
    private int end;

    In(InputStream raw) {
      this.raw = raw;
    }

    private boolean fill() throws IOException {
      if (pos < end) {
        return true;
      }
      int n = raw.read(buf, 0, buf.length);
      if (n < 0) {
        return false;
      }
      lastActivity = System.nanoTime();
      pos = 0;
      end = n;
      return true;
    }

    int read(byte[] b, int off, int len) throws IOException {
      if (!fill()) {
        return -1;
      }
      int n = Math.min(len, end - pos);
      System.arraycopy(buf, pos, b, off, n);
      pos += n;
      return n;
    }

    /**
     * One line ending in CRLF, without it; null at the end of the stream. A line longer than max
     * is a 431, a bare CR or LF a 400.
     */
    String line(int max) throws IOException, Refused {
      ByteArrayOutputStream line = new ByteArrayOutputStream(128);
      while (true) {
        if (!fill()) {
          return null;
        }
        byte b = buf[pos++];
        if (b == '\r') {
          if (!fill()) {
            return null;
          }
          if (buf[pos++] != '\n') {
            throw new Refused(400, "400 a bare CR");
          }
          return line.toString(StandardCharsets.ISO_8859_1);
        }
        if (b == '\n') {
          throw new Refused(400, "400 a bare LF");
        }
        if (line.size() >= max) {
          throw new Refused(431, "431 request header fields too large");
        }
        line.write(b);
      }
    }
  }
}
