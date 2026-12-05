package com.awap.common.resilience;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * Keeps the shared resilience kernel dependency-free (issue #421).
 *
 * <p>The kernel is used by every module, so it may only depend on the JDK. A Spring Data Redis or
 * Caffeine import here would leak an infrastructure choice into the shared kernel and force every
 * module that needs a retry policy to carry that dependency.
 */
@AnalyzeClasses(packages = "com.awap.common", importOptions = ImportOption.DoNotIncludeTests.class)
class ResilienceArchitectureTest {

  @ArchTest
  static final ArchRule resilienceKernelDependsOnTheJdkOnly =
      classes()
          .that()
          .resideInAPackage("com.awap.common.resilience..")
          .should()
          .onlyDependOnClassesThat()
          .resideInAnyPackage("java..", "com.awap.common.resilience..");

  @ArchTest
  static final ArchRule resilienceKernelUsesNoSpring =
      classes()
          .that()
          .resideInAPackage("com.awap.common.resilience..")
          .should()
          .onlyDependOnClassesThat()
          .resideOutsideOfPackage("org.springframework..");
}
