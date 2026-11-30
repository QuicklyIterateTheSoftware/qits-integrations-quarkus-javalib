package eu.wohlben.qits.archrules.fixtures.ids;

import eu.wohlben.qits.id.RandomUuid;
import java.util.UUID;
import java.util.function.Supplier;

/** A lambda and a method reference inside a declared method: the declaration covers both. */
public class DeclaredLambda {

  @RandomUuid(reason = "only the first eight characters are kept")
  Supplier<String> prefixes() {
    return () -> UUID.randomUUID().toString().substring(0, 8);
  }

  @RandomUuid(reason = "a nonce per call")
  Supplier<UUID> nonces() {
    return UUID::randomUUID;
  }
}
