package eu.wohlben.qits.archrules.fixtures.ids;

import eu.wohlben.qits.id.RandomUuid;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The same omission behind a lambda and a method reference, and inside an anonymous class whose
 * enclosing method is declared: a nested class does not inherit the annotation.
 */
public class ForgottenInALambda {

  Supplier<UUID> lazily() {
    return () -> UUID.randomUUID();
  }

  Supplier<UUID> byReference() {
    return UUID::randomUUID;
  }

  @RandomUuid(reason = "does not reach the anonymous class")
  Supplier<UUID> anonymously() {
    return new Supplier<>() {
      @Override
      public UUID get() {
        return UUID.randomUUID();
      }
    };
  }
}
