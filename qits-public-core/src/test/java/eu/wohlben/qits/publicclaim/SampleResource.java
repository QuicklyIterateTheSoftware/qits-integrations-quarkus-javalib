package eu.wohlben.qits.publicclaim;

import jakarta.ws.rs.CookieParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;

/** The sample service's public endpoint. */
@Path("/sample/public")
public class SampleResource {

  /** What marks the request: the claimed prefix header, as the application sees it. */
  @GET
  @Path("/mark")
  public String mark(@HeaderParam("X-Qits-Public-Prefix") String prefix) {
    return "prefix=" + prefix;
  }

  /** The platform cookies as RESTEasy hands them to the application (eighth review). */
  @GET
  @Path("/cookies")
  public String cookies(
      @CookieParam("qits-session") String session,
      @CookieParam("QITS-SESSION") String upper,
      @CookieParam("qits-device") String device,
      @CookieParam("theme") String theme) {
    return "session=" + session + " upper=" + upper + " device=" + device + " theme=" + theme;
  }

  @GET
  @Path("/{name}")
  public String hello(@PathParam("name") String name, @HeaderParam("Host") String host) {
    return "hello " + name + " via " + host;
  }
}
