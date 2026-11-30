package eu.wohlben.qits.id;

import java.util.UUID;

/**
 * A TEST FIXTURE, not the real type. {@code IdRules} matches qits-id-core's names as strings — the
 * pom says why there is no dependency to import the real ones — so the fixtures carry those exact
 * names, top-level: this class and {@link RandomUuid}. It also calls {@code randomUUID()} itself,
 * undeclared, which the rule must forgive: this package is where ids are made.
 */
public final class Ids {

  private Ids() {}

  public static UUID newId() {
    return UUID.randomUUID();
  }
}
