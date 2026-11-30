package eu.wohlben.qits.archrules.fixtures.ids;

import java.util.UUID;

/** Mints a v4 id and declared nothing: the shape the rule exists to catch. */
public class Forgotten {

  UUID create() {
    return UUID.randomUUID();
  }
}
