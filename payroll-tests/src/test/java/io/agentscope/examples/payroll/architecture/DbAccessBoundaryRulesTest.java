package io.agentscope.examples.payroll.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/**
 * 数据库访问边界（方案 M0）：JDBC 类型不得越过存储层。
 *
 * <p>与 {@link MybatisBoundaryRules} 互补：那边管「谁能用 MyBatis」，这里管「谁不能碰 JDBC」。
 * 服务层与 Web 层一旦直接依赖 {@code java.sql} / {@code javax.sql}，就等于绕过 store 端口与
 * 事务登记表，最终会把连接归属重新打散。
 */
@AnalyzeClasses(
        packages = {
            "io.agentscope.examples.payroll",
            "io.agentscope.payroll.runtime",
            "io.agentscope.payroll.sandbox"
        },
        importOptions = ImportOption.DoNotIncludeTests.class)
class DbAccessBoundaryRulesTest {

    @ArchTest
    static final ArchRule service_and_web_must_not_depend_on_jdbc =
            noClasses()
                    .that()
                    .resideInAnyPackage("..service..", "..web..")
                    .should()
                    .dependOnClassesThat()
                    .resideInAnyPackage("java.sql..", "javax.sql..")
                    .because("连接只能由 db 存储层获取；service/web 直接使用 JDBC 会绕过事务与连接所有权");

    @ArchTest
    static final ArchRule mybatis_only_in_db_package =
            noClasses()
                    .that()
                    .resideInAPackage("io.agentscope..")
                    .and()
                    .resideOutsideOfPackage("..db..")
                    .should()
                    .dependOnClassesThat()
                    .resideInAPackage("org.apache.ibatis..")
                    .because("MyBatis 只出现在 db 包（含 mapper / support），装配外不得直接使用");
}
