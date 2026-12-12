package dev.justapie.kurumi.bootstrap;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.core.domain.properties.HasName.Predicates.name;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

class ArchitectureTest {
    @Test
    void coreDependenciesPointInward() {
        var core = new ClassFileImporter()
                .withImportOption(new ImportOption.DoNotIncludeTests())
                .importPackages("dev.justapie.kurumi.domain", "dev.justapie.kurumi.application");

        var domainDependencies = resideInAnyPackage("java..", "dev.justapie.kurumi.domain..")
                .or(name("lombok.Generated"));
        classes().that().resideInAPackage("..domain..")
                .should().onlyDependOnClassesThat(domainDependencies)
                .check(core);
        classes().that().resideInAPackage("..application..")
                .should().onlyDependOnClassesThat(domainDependencies.or(resideInAnyPackage(
                        "dev.justapie.kurumi.application..")))
                .check(core);
    }
}
