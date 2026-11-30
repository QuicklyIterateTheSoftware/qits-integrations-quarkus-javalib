package eu.wohlben.qits.archrules.fixtures.ids;

import eu.wohlben.qits.id.Ids;
import java.util.UUID;

/** The prescribed shape: a v7 id from Ids, and UUID used for everything but minting. */
public class UsesIds {

  UUID create() {
    return Ids.newId();
  }

  UUID parse(String id) {
    return UUID.fromString(id);
  }
}
