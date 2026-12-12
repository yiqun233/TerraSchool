package org.teraschool.server;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

class ModuleBoundaryTest {
  @Test
  void boundaries() {
    // 测试类与主代码同包同 classpath，白盒测试需要引用 *.internal 才能构造夹具；
    // 这里只对主代码执行边界规则，避免既有白盒测试把门禁染红。
    var classes =
        new ClassFileImporter()
            .importPackages("org.teraschool")
            .that(
                com.tngtech.archunit.base.DescribedPredicate.describe(
                    "主代码（排除测试类）",
                    (com.tngtech.archunit.core.domain.JavaClass type) ->
                        !type.getSimpleName().endsWith("Test")
                            && !type.getSimpleName().endsWith("Tests")));
    var modules =
        classes.stream()
            .map(type -> type.getPackageName().split("\\."))
            .filter(parts -> parts.length > 2 && !parts[2].equals("server"))
            .map(parts -> parts[2])
            .collect(java.util.stream.Collectors.toSet());
    for (String module : modules)
      noClasses()
          .that()
          .resideOutsideOfPackage("org.teraschool." + module + "..")
          .should()
          .dependOnClassesThat()
          .resideInAPackage("org.teraschool." + module + ".internal..")
          .check(classes);
    noClasses()
        .that()
        .resideOutsideOfPackage("org.teraschool.server..")
        .should()
        .dependOnClassesThat()
        .resideInAPackage("org.teraschool.server..")
        .check(classes);
    slices().matching("org.teraschool.(*)..").should().beFreeOfCycles().check(classes);
  }
}
