package com.peergrab.core;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/** Executable boundaries for the traditional service/repository architecture. */
@AnalyzeClasses(packages = "com.peergrab.core", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureRuleTest {
    @ArchTest
    static final ArchRule models_are_independent = noClasses()
            .that().resideInAPackage("..core.model..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..core.service..", "..core.repository..", "..core.integration..",
                    "org.springframework..", "java.sql..", "javax.sql..");

    @ArchTest
    static final ArchRule services_use_data_access_components = noClasses()
            .that().resideInAPackage("..core.service..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..web..", "..worker..", "org.springframework.web..",
                    "org.springframework.jdbc..", "org.springframework.data.redis..",
                    "org.apache.rocketmq..");

    @ArchTest
    static final ArchRule repositories_do_not_call_services = noClasses()
            .that().resideInAPackage("..core.repository..")
            .should().dependOnClassesThat().resideInAnyPackage("..core.service..", "..web..", "..worker..");

    @ArchTest
    static final ArchRule integrations_do_not_depend_on_entrypoints = noClasses()
            .that().resideInAPackage("..core.integration..")
            .should().dependOnClassesThat().resideInAnyPackage("..core.service..", "..web..", "..worker..");
}
