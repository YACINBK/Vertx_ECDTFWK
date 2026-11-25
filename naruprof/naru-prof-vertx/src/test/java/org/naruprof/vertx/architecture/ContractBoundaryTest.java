package org.naruprof.vertx.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * Pyramid layering: web adapter → published facade; private peer clients (the "DAL") are reached
 * only through facade contracts; only the assembly wires concrete clients.
 */
@AnalyzeClasses(packages = "org.naruprof.vertx", importOptions = ImportOption.DoNotIncludeTests.class)
class ContractBoundaryTest {

    @ArchTest
    static final ArchRule contracts_must_not_depend_on_framework_or_implementations =
            noClasses()
                    .that().resideInAnyPackage("org.naruprof.vertx.contract..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage(
                            "io.vertx..",
                            "org.springframework..",
                            "org.naruprof.vertx.adapter..",
                            "org.naruprof.vertx.assembly..",
                            "org.naruprof.vertx.client..",
                            "org.naruprof.vertx.service..",
                            "org.naruprof.vertx.config..");

    @ArchTest
    static final ArchRule web_adapter_reaches_peers_only_through_the_facade =
            noClasses()
                    .that().resideInAnyPackage("org.naruprof.vertx.adapter..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage("org.naruprof.vertx.client..", "org.naruprof.vertx.service..");

    @ArchTest
    static final ArchRule application_service_is_framework_and_transport_free =
            noClasses()
                    .that().resideInAnyPackage("org.naruprof.vertx.service..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage(
                            "io.vertx..",
                            "org.naruprof.vertx.adapter..",
                            "org.naruprof.vertx.client..");

    @ArchTest
    static final ArchRule private_clients_do_not_reach_up_into_web_or_service =
            noClasses()
                    .that().resideInAnyPackage("org.naruprof.vertx.client..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage("org.naruprof.vertx.adapter..", "org.naruprof.vertx.service..");

    @ArchTest
    static final ArchRule only_the_assembly_wires_concrete_clients =
            noClasses()
                    .that().resideOutsideOfPackages("org.naruprof.vertx.assembly..", "org.naruprof.vertx.client..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage("org.naruprof.vertx.client..");
}
