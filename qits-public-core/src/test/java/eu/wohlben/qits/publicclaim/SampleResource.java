package eu.wohlben.qits.publicclaim;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;

/** The sample service's public endpoint. */
@Path("/sample/public")
public class SampleResource {

  @GET
  @Path("/{name}")
  public String hello(@PathParam("name") String name, @HeaderParam("Host") String host) {
    return "hello " + name + " via " + host;
  }
}
