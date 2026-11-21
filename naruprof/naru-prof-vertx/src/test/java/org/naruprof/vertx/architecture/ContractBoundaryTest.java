package org.naruprof.vertx.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(packages = "org.naruprof.vertx")
class ContractBoundaryTest {

    @ArchTest
    static final ArchRule contracts_must_not_depend_on_framework_or_adapters =
            noClasses()
                    .that().resideInAnyPackage("org.naruprof.vertx.contract..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage(
                            "io.vertx..",
                            "org.springframework..",
                            "org.naruprof.vertx.adapter..",
                            "org.naruprof.vertx.assembly..");
}
