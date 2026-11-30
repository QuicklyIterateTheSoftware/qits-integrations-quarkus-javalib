package eu.wohlben.qits.servicemock;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.junit.ArchTests;
import eu.wohlben.qits.archrules.IdRules;

/** The reactor obeys its own rule: new ids are UUIDv7, and the jti nonce says why it is not. */
@AnalyzeClasses(
    packages = "eu.wohlben.qits.servicemock",
    importOptions = ImportOption.DoNotIncludeTests.class)
class ArchRulesTest {
  @ArchTest static final ArchTests IDS = ArchTests.in(IdRules.class);
}
