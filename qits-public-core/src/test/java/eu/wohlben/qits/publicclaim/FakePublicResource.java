package eu.wohlben.qits.publicclaim;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;
import java.util.Map;

/** Starts the qits-public test double before the application, and points the claim at it. */
public class FakePublicResource implements QuarkusTestResourceLifecycleManager {

  static final TestPki ANCHORS = new TestPki("qits test anchors");
  static final TestPki PUBLIC_CA = new TestPki("qits test public CA");
  static FakePublic fake;

  @Override
  public Map<String, String> start() {
    try {
      fake = new FakePublic(PUBLIC_CA, ANCHORS, 0);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
    return Map.of(
        "qits.public.address", "127.0.0.1:" + fake.port(),
        "qits.public.server-name", FakePublic.NAME,
        "QITS_APPLICATION", "qits-sample-service");
  }

  @Override
  public void stop() {
    try {
      fake.close();
    } catch (Exception ignored) {
      // the test is over
    }
  }
}
