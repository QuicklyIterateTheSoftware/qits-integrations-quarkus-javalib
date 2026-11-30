package eu.wohlben.qits.id;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A TEST FIXTURE mirroring the real annotation's name — see {@link Ids}. CLASS retention on
 * methods and constructors, as the real one: the self-test doubles as the proof that the rule reads
 * it from bytecode.
 */
@Target({ElementType.METHOD, ElementType.CONSTRUCTOR})
@Retention(RetentionPolicy.CLASS)
public @interface RandomUuid {
  String reason();
}
