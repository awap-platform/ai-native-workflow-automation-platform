package com.awap.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.constructors;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaConstructor;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

/**
 * Enforces the engine decomposition rules from issue #410: constructor parameter budgets and no
 * hand-instantiated application services inside another application service.
 */
@AnalyzeClasses(
    packages = "com.awap.engine.application",
    importOptions = ImportOption.DoNotIncludeTests.class)
class EngineDecompositionArchitectureTest {

  @ArchTest
  static final ArchRule engine_constructors_have_at_most_twelve_parameters =
      constructors()
          .that()
          .areDeclaredInClassesThat()
          .resideInAPackage("com.awap.engine.application")
          .should(haveAtMostParameters(12));

  @ArchTest
  static final ArchRule application_services_do_not_instantiate_other_services =
      noClasses()
          .that()
          .resideInAPackage("com.awap.engine.application")
          .and()
          .haveSimpleNameEndingWith("Service")
          .should(notInstantiateAnotherApplicationService());

  private static ArchCondition<JavaConstructor> haveAtMostParameters(int max) {
    return new ArchCondition<>("have at most " + max + " parameters") {
      @Override
      public void check(JavaConstructor constructor, ConditionEvents events) {
        int count = constructor.getRawParameterTypes().size();
        String message =
            constructor.getFullName() + " declares " + count + " parameters (max " + max + ").";
        events.add(new SimpleConditionEvent(constructor, count <= max, message));
      }
    };
  }

  private static ArchCondition<JavaClass> notInstantiateAnotherApplicationService() {
    return new ArchCondition<>("not instantiate another engine application service") {
      @Override
      public void check(JavaClass item, ConditionEvents events) {
        item.getConstructorCallsFromSelf()
            .forEach(
                call -> {
                  String owner = call.getTarget().getOwner().getName();
                  boolean violation =
                      owner.startsWith("com.awap.engine.application.")
                          && owner.endsWith("Service")
                          && !owner.equals(item.getName());
                  if (violation) {
                    events.add(
                        SimpleConditionEvent.violated(
                            call, item.getName() + " instantiates " + owner + " directly."));
                  }
                });
      }
    };
  }
}
