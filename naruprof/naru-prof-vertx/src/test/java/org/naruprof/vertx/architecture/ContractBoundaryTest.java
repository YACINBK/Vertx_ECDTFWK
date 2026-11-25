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

    /** Pyramid: concrete implementations are wired only at the assembly level. */
    @ArchTest
    static final ArchRule only_the_assembly_chooses_the_service_implementation =
            noClasses()
                    .that().resideOutsideOfPackages("org.naruprof.vertx.assembly..", "org.naruprof.vertx.service..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage("org.naruprof.vertx.service..");

    /** Web adapter, application service, peer clients and contracts are plain classes; Spring lives in the assembly. */
    @ArchTest
    static final ArchRule layers_carry_no_container_wiring =
            noClasses()
                    .that().resideInAnyPackage(
                            "org.naruprof.vertx.adapter..",
                            "org.naruprof.vertx.service..",
                            "org.naruprof.vertx.client..",
                            "org.naruprof.vertx.contract..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage("org.springframework..");

    @ArchTest
    static final ArchRule nothing_reaches_into_the_assembly =
            noClasses()
                    .that().resideInAnyPackage(
                            "org.naruprof.vertx.adapter..",
                            "org.naruprof.vertx.service..",
                            "org.naruprof.vertx.client..",
                            "org.naruprof.vertx.contract..",
                            "org.naruprof.vertx.config..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage("org.naruprof.vertx.assembly..");
}
