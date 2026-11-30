package eu.wohlben.qits.archrules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.EvaluationResult;
import org.junit.jupiter.api.Test;

/**
 * The rule against its own fixtures: the declared shapes pass, the undeclared ones are named with
 * the repair, and qits-id-core's own package is forgiven. Programmatic {@code evaluate}, as in
 * {@link HttpClientRulesTest}, because half the assertions are that the rule fails.
 */
class IdRulesTest {

  private static final String FIXTURE = "eu.wohlben.qits.archrules.fixtures.ids.";

  private static final JavaClasses FIXTURES =
      new ClassFileImporter()
          .importPackages("eu.wohlben.qits.archrules.fixtures.ids", IdRules.ID_PACKAGE);

  private static final String REPORT = report(FIXTURES);

  @Test
  void aMethodThatMintsAV4IdAndDeclaredNothingViolates() {
    assertTrue(REPORT.contains("but " + FIXTURE + "Forgotten.create() does not declare"), REPORT);
  }

  @Test
  void fieldInitialisersCannotBeDeclared() {
    assertTrue(
        REPORT.contains("but " + FIXTURE + "ForgottenInAFieldInitialiser.<init>() does not"),
        REPORT);
    assertTrue(
        REPORT.contains("but " + FIXTURE + "ForgottenInAFieldInitialiser.<clinit>() does not"),
        REPORT);
  }

  /**
   * ArchUnit reports a lambda body from its enclosing method, not from javac's {@code
   * lambda$lazily$0}: the method that holds the lambda is the one named, and the one to declare.
   */
  @Test
  void lambdasAndMethodReferencesInUndeclaredMethodsViolate() {
    assertTrue(REPORT.contains("but " + FIXTURE + "ForgottenInALambda.lazily() does not"), REPORT);
    assertTrue(
        REPORT.contains("but " + FIXTURE + "ForgottenInALambda.byReference() does not"), REPORT);
  }

  @Test
  void anAnonymousClassDoesNotInheritItsEnclosingMethodsDeclaration() {
    assertTrue(REPORT.contains("but " + FIXTURE + "ForgottenInALambda$1.get()"), REPORT);
  }

  @Test
  void theViolationNamesTheRepair() {
    assertTrue(
        REPORT.contains(
            "use eu.wohlben.qits.id.Ids.newId(), or declare @RandomUuid(reason = ...) on the"
                + " method when the value must stay fully random (a secret, a nonce, a kept"
                + " prefix)"),
        REPORT);
  }

  /** Doubles as the proof that the CLASS-retention annotation is read from methods' bytecode. */
  @Test
  void aDeclaredMethodOrConstructorPasses() {
    assertFalse(REPORT.contains(FIXTURE + "Declared."), REPORT);
  }

  @Test
  void aLambdaOrMethodReferenceInsideADeclaredMethodPasses() {
    assertFalse(REPORT.contains("DeclaredLambda"), REPORT);
  }

  @Test
  void callingIdsAndTheIdPackageItselfPass() {
    assertFalse(REPORT.contains("UsesIds"), REPORT);
    assertFalse(REPORT.contains("but eu.wohlben.qits.id."), REPORT);
  }

  @Test
  void exactlyTheUndeclaredSitesAreReported() {
    // Forgotten 1, the field initialisers 2, ForgottenInALambda 3 (lambda, reference, anonymous).
    assertEquals(
        6,
        IdRules.newIdsAreVersionSeven.evaluate(FIXTURES).getFailureReport().getDetails().size(),
        REPORT);
  }

  @Test
  void aPackageThatMintsNothingPasses() {
    JavaClasses clean =
        new ClassFileImporter().importPackages("eu.wohlben.qits.archrules.fixtures.good");
    assertFalse(IdRules.newIdsAreVersionSeven.evaluate(clean).hasViolation());
  }

  private static String report(JavaClasses classes) {
    EvaluationResult result = IdRules.newIdsAreVersionSeven.evaluate(classes);
    return String.join("\n", result.getFailureReport().getDetails());
  }
}
