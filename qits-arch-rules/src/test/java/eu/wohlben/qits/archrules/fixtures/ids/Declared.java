package eu.wohlben.qits.archrules.fixtures.ids;

import eu.wohlben.qits.id.RandomUuid;
import java.util.UUID;

/** The written opt-out, on a method and on a constructor. */
public class Declared {

  final UUID secret;

  @RandomUuid(reason = "a secret")
  public Declared() {
    this.secret = UUID.randomUUID();
  }

  @RandomUuid(reason = "a nonce")
  static String nonce() {
    return UUID.randomUUID().toString();
  }
}
