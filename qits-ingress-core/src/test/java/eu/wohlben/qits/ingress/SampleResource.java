package eu.wohlben.qits.ingress;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The sample service the suites drive. It checks nothing itself and echoes what reached it, so a
 * test reads exactly what the gate let through.
 */
@Path("/")
public class SampleResource {

  static final List<String> ECHOED =
      List.of(
          "authorization",
          "x-qits-caller",
          "x-qits-causation-id",
          "x-qits-user",
          "x-forwarded-host",
          "cookie");

  @GET
  @Path("api/echo")
  @Produces(MediaType.APPLICATION_JSON)
  public Map<String, String> echo(@Context HttpHeaders headers) {
    return echoed(headers, null);
  }

  @POST
  @Path("api/echo")
  @Consumes(MediaType.TEXT_PLAIN)
  @Produces(MediaType.APPLICATION_JSON)
  public Map<String, String> echoBody(String body, @Context HttpHeaders headers) {
    return echoed(headers, body);
  }

  @GET
  @Path("api/packument/{name: .+}")
  @Produces(MediaType.TEXT_PLAIN)
  public String packument(@PathParam("name") String name) {
    return "packument:" + name;
  }

  @GET
  @Path("public/ping")
  @Produces(MediaType.TEXT_PLAIN)
  public String ping() {
    return "pong";
  }

  /** The length and SHA-256 of the body that arrived: proves a held body is whole. */
  @POST
  @Path("api/digest")
  @Consumes(MediaType.APPLICATION_OCTET_STREAM)
  @Produces(MediaType.TEXT_PLAIN)
  public String digest(byte[] body) throws java.security.NoSuchAlgorithmException {
    return body.length
        + ":"
        + java.util.HexFormat.of()
            .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(body));
  }

  @GET
  @Path("pages/home")
  @Produces(MediaType.TEXT_HTML)
  public String home() {
    return "<h1>home</h1>";
  }

  private static Map<String, String> echoed(HttpHeaders headers, String body) {
    Map<String, String> out = new LinkedHashMap<>();
    for (String name : ECHOED) {
      String value = headers.getHeaderString(name);
      out.put(name, value == null ? "-" : value);
    }
    if (body != null) {
      out.put("body", body);
    }
    return out;
  }
}
