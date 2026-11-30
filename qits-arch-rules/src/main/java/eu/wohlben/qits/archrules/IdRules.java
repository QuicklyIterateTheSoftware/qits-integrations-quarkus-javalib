package eu.wohlben.qits.archrules;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The guard for UUIDv7 ids (qits-2910): no code calls {@code java.util.UUID.randomUUID()} unless
 * the method or constructor making the call declares, in writing, why the value must stay fully
 * random. New ids come from qits-id-core's {@code Ids.newId()}, which leads with the creation
 * millisecond; a v4 id scatters B-tree inserts across the index and carries no order, and nothing
 * at runtime says so.
 *
 * <p>Enable it in a service with a test-scope dependency on this module and:
 *
 * <pre>{@code
 * @AnalyzeClasses(packages = "eu.wohlben.qits.myservice",
 *     importOptions = ImportOption.DoNotIncludeTests.class)
 * class ArchRulesTest {
 *   @ArchTest static final ArchTests IDS = ArchTests.in(IdRules.class);
 * }
 * }</pre>
 *
 * <p><b>What it judges is the code unit</b> — the method, constructor or static initialiser the
 * call sits in — and <b>what satisfies it is {@code @RandomUuid} on that code unit</b>. Finer than
 * {@link HttpClientRules}' class-wide decision on purpose: a class that holds one secret also mints
 * ids, and the opt-out must not leak to them. Two consequences:
 *
 * <ul>
 *   <li>A call inside a lambda or a method reference counts as the enclosing code unit's, so the
 *       method that holds the lambda is the one to declare. ArchUnit 1.4 already reports a lambda
 *       body's accesses from the enclosing method (measured on Java 25: the origin is {@code
 *       lazily()}, never javac's synthetic {@code lambda$lazily$0}). Should an ArchUnit hand over
 *       the synthetic method instead, {@code lambda$<name>$<n>} counts as declared when a method
 *       {@code <name>} of the same class — for {@code new}, a constructor — carries the annotation.
 *   <li>A nested or anonymous class does not inherit it: the repair is a named, annotated method.
 *       Nor can a field initialiser carry it: move the call into an annotated private method.
 * </ul>
 *
 * <p>A method reference {@code UUID::randomUUID} is judged like a call. An instance field
 * initialiser runs inside the constructors, so it is reported from {@code <init>}. qits-id-core's
 * own package is exempt.
 *
 * <p><b>Every judged type is named as a string, never imported</b>, for {@link
 * CausationRowRules}' reasons: no dependency on qits-id-core, a bare clone builds, and the fixture
 * mirror in this module's test sources is where a rename surfaces first.
 */
public final class IdRules {

  static final String UUID = "java.util.UUID";
  static final String RANDOM_UUID = "eu.wohlben.qits.id.RandomUuid";
  static final String ID_PACKAGE = "eu.wohlben.qits.id";

  /**
   * javac's synthetic lambda body, {@code lambda$<enclosing method>$<n>}: the fallback for an
   * ArchUnit that does not fold lambda bodies into their enclosing code unit.
   */
  private static final Pattern LAMBDA = Pattern.compile("lambda\\$(.+)\\$\\d+");

  private IdRules() {}

  // allowEmptyShould(true) for CausationRowRules' reason: a service that mints no UUID at all is a
  // state this rule describes, not a misconfigured rule.

  /** The decision rule: mint a v7 id, or declare why this one must stay random. */
  @ArchTest
  public static final ArchRule newIdsAreVersionSeven =
      classes()
          .should(mintNoRandomUuidUndeclared())
          .because(
              "new ids are UUIDv7 (qits-2910): a v4 id scatters B-tree inserts and carries no"
                  + " order")
          .allowEmptyShould(true);

  private static ArchCondition<JavaClass> mintNoRandomUuidUndeclared() {
    return new ArchCondition<>(
        "call " + UUID + ".randomUUID() only in a code unit declaring @" + RANDOM_UUID) {
      @Override
      public void check(JavaClass type, ConditionEvents events) {
        if (isExempt(type)) {
          return;
        }
        Stream.concat(
                type.getMethodCallsFromSelf().stream(), type.getMethodReferencesFromSelf().stream())
            .filter(IdRules::mintsARandomUuid)
            .filter(access -> !declared(access.getOrigin()))
            .forEach(
                access ->
                    events.add(
                        SimpleConditionEvent.violated(
                            type,
                            access.getDescription()
                                + ", but "
                                + access.getOrigin().getFullName()
                                + " does not declare @RandomUuid: use"
                                + " eu.wohlben.qits.id.Ids.newId(), or declare @RandomUuid(reason"
                                + " = ...) on the method when the value must stay fully random (a"
                                + " secret, a nonce, a kept prefix)")));
      }
    };
  }

  private static boolean mintsARandomUuid(JavaAccess<?> access) {
    return access.getTargetOwner().getName().equals(UUID)
        && access.getName().equals("randomUUID");
  }

  /**
   * {@code @RandomUuid} on the code unit itself, or — for a synthetic lambda body — on the method
   * (for {@code new}, any constructor) of the same class whose name javac gave the lambda.
   */
  private static boolean declared(JavaCodeUnit origin) {
    if (origin.isAnnotatedWith(RANDOM_UUID)) {
      return true;
    }
    Matcher lambda = LAMBDA.matcher(origin.getName());
    if (!lambda.matches()) {
      return false;
    }
    String enclosing = lambda.group(1);
    JavaClass owner = origin.getOwner();
    if (enclosing.equals("new")) {
      return owner.getConstructors().stream().anyMatch(c -> c.isAnnotatedWith(RANDOM_UUID));
    }
    return owner.getMethods().stream()
        .anyMatch(m -> m.getName().equals(enclosing) && m.isAnnotatedWith(RANDOM_UUID));
  }

  private static boolean isExempt(JavaClass type) {
    String pkg = type.getPackageName();
    return pkg.equals(ID_PACKAGE) || pkg.startsWith(ID_PACKAGE + ".");
  }
}
