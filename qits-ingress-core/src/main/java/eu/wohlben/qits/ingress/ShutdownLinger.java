package eu.wohlben.qits.ingress;

import io.quarkus.runtime.ShutdownEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Duration;
import org.jboss.logging.Logger;

/**
 * The last wait before the process exits ({@code qits.ingress.shutdown.linger}, default none),
 * ported from the edge's {@code ShutdownLinger}. The last responses are written, but the kernel
 * may still be sending them; exiting at once can reset a client mid-answer. A client that reused a
 * keep-alive connection to a draining task meets that reset, and with no edge in front nothing
 * retries it for the client.
 *
 * <p>Observed last ({@code Integer.MAX_VALUE}), after every other shutdown step.
 */
@ApplicationScoped
public class ShutdownLinger {

  private static final Logger LOG = Logger.getLogger(ShutdownLinger.class);

  @Inject IngressConfig config;

  void lingering(@Observes @Priority(Integer.MAX_VALUE) ShutdownEvent event) {
    linger(config.shutdown().linger());
  }

  static void linger(Duration linger) {
    if (linger.isZero() || linger.isNegative()) {
      return;
    }
    LOG.infof("shutting down: lingering %dms so the last responses reach their clients", linger.toMillis());
    try {
      Thread.sleep(linger.toMillis());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
