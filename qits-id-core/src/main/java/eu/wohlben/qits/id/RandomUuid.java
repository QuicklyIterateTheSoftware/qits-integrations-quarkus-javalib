package eu.wohlben.qits.id;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * The written opt-out from {@link Ids}: this method or constructor calls {@link
 * java.util.UUID#randomUUID()} on purpose, because the value must stay fully random — a secret, a
 * nonce, or an id of which only a prefix is kept (a v7 prefix is the clock). qits-arch-rules'
 * {@code IdRules} reads it and passes the call; everywhere else a v4 id fails the build.
 *
 * <p>It covers calls in the annotated code unit and in its lambdas, never in a nested or anonymous
 * class. A call in a field initialiser cannot carry it: move the call into a private method that
 * does.
 *
 * <p>CLASS retention, like qits-http-core's {@code @RawHttpClient}: ArchUnit reads it from
 * bytecode, and nothing needs it at run time.
 */
@Documented
@Target({ElementType.METHOD, ElementType.CONSTRUCTOR})
@Retention(RetentionPolicy.CLASS)
public @interface RandomUuid {
  /** Why this UUID must stay fully random: a secret, a nonce, or only a prefix of it is kept. */
  String reason();
}
