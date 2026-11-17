package com.peergrab.web;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

@AnalyzeClasses(packages = "com.peergrab.web", importOptions = ImportOption.DoNotIncludeTests.class)
class WebLayeringTest {
    @ArchTest
    static final ArchRule controllers_call_services = noClasses()
            .that().haveSimpleNameEndingWith("Controller")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..core.repository..", "..core.integration..", "org.springframework.jdbc..",
                    "org.springframework.data.redis..", "org.apache.rocketmq..");

    @ArchTest
    static final ArchRule web_does_not_start_worker_tasks = noClasses()
            .that().resideInAPackage("com.peergrab.web..")
            .should().dependOnClassesThat().resideInAPackage("com.peergrab.worker..");
}
