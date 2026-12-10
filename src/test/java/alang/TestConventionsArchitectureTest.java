package alang;

import static com.tngtech.archunit.core.domain.AccessTarget.Predicates.declaredIn;
import static com.tngtech.archunit.core.domain.JavaAccess.Predicates.target;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.properties.HasName.Predicates.*;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.*;

import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.*;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;

/**
 * Rules for the test code itself, so the suites stay fast, honest and as reproducible as the
 * language they test. {@link ArchitectureTest} covers the toolchain; this class analyses only the
 * test classes.
 */
@AnalyzeClasses(packages = "alang", importOptions = ImportOption.OnlyIncludeTests.class)
class TestConventionsArchitectureTest {

    /** A test class, or a class nested in one. */
    private static final String IN_A_TEST_CLASS = ".*Test(\\$.*)?";
    /** The package of the tests that run the packaged jar. */
    private static final String INTEGRATION = "alang.it";
    /** The one test that changes the default locale, to show that the output does not follow it. */
    private static final String DETERMINISM_TEST = "alang.DeterminismTest";

    /** Meta-annotation of {@code @Test}, {@code @TestFactory}, {@code @ParameterizedTest} and {@code @ArchTest}. */
    private static final String TESTABLE = "org.junit.platform.commons.annotation.Testable";

    @ArchTest
    static final ArchRule test_methods_live_in_test_classes = methods()
            .that().areMetaAnnotatedWith(TESTABLE)
            .should().beDeclaredInClassesThat().haveSimpleNameEndingWith("Test")
            .because("surefire (and failsafe, for *IntegrationTest) runs only *Test classes, so a test method "
                    + "anywhere else silently never runs");

    @ArchTest
    static final ArchRule test_methods_are_runnable = methods()
            .that().areMetaAnnotatedWith(TESTABLE)
            .should().notBePrivate()
            .andShould().notBeStatic()
            .because("JUnit Jupiter silently skips a private or static test method");

    @ArchTest
    static final ArchRule before_and_after_all_are_static = methods()
            .that().areAnnotatedWith(BeforeAll.class)
            .or().areAnnotatedWith(AfterAll.class)
            .should().beStatic()
            .because("JUnit Jupiter only runs a non-static @BeforeAll or @AfterAll under the PER_CLASS "
                    + "lifecycle and fails the class otherwise")
            .allowEmptyShould(true);

    @ArchTest
    static final ArchRule arch_rules_are_constants = fields()
            .that().areAnnotatedWith(ArchTest.class)
            .should().beStatic()
            .andShould().beFinal()
            .because("a rule is a constant; a reassignable one could be replaced before it is checked");

    @ArchTest
    static final ArchRule no_disabled_test_classes = noClasses()
            .should().beAnnotatedWith(Disabled.class)
            .because("a disabled test gives false confidence; delete it or fix what it guards");

    @ArchTest
    static final ArchRule no_disabled_test_methods = noMethods()
            .should().beAnnotatedWith(Disabled.class)
            .because("a disabled test gives false confidence; delete it or fix what it guards");

    @ArchTest
    static final ArchRule tests_use_junit_jupiter = noClasses()
            .should().dependOnClassesThat().resideInAnyPackage("org.junit", "junit.framework..")
            .because("the suites use JUnit Jupiter (org.junit.jupiter); the JUnit 3 and 4 APIs must not "
                    + "creep back in");

    @ArchTest
    static final ArchRule tests_do_not_sleep = noClasses()
            .should().callMethod(Thread.class, "sleep", long.class)
            .orShould().callMethod(Thread.class, "sleep", long.class, int.class)
            .orShould().callMethod(Thread.class, "sleep", Duration.class)
            .orShould().callMethod(TimeUnit.class, "sleep", long.class)
            .because("a test that sleeps is slow and flaky; wait on a condition instead");

    @ArchTest
    static final ArchRule dynamic_tests_have_a_timeout = noClasses()
            .that().doNotHaveFullyQualifiedName(Harness.class.getName())
            .should().callMethodWhere(target(declaredIn(DynamicTest.class))
                    .and(target(nameMatching("dynamicTest|stream")))
                    .as("target is DynamicTest.(dynamicTest|stream)"))
            .because("JUnit's default timeout (junit-platform.properties) bounds a @TestFactory method but "
                    + "not the dynamic tests it returns; build them with Harness.dynamicTest, which fails each "
                    + "one after Harness.TEST_TIMEOUT so CI stays fast even when a test hangs");

    @ArchTest
    static final ArchRule waits_are_bounded = noClasses()
            .should().callMethod(Process.class, "waitFor")
            .orShould().callMethod(Thread.class, "join")
            .orShould().callMethodWhere(target(declaredIn(Assertions.class)).and(target(name("assertTimeout")))
                    .as("target is Assertions.assertTimeout"))
            .because("a wait without a limit can hang CI; pass one (process.waitFor(seconds, TimeUnit.SECONDS)), "
                    + "and use assertTimeoutPreemptively, since assertTimeout lets a hung executable run on and "
                    + "only fails once it returns");

    @ArchTest
    static final ArchRule tests_do_not_print = noClasses()
            .should().accessField(System.class, "out")
            .orShould().accessField(System.class, "err")
            .because("a test that prints adds noise instead of asserting; capture the program's output "
                    + "with Harness and assert on it");

    @ArchTest
    static final ArchRule tests_do_not_write_system_properties = noClasses()
            .should().callMethod(System.class, "setProperty", String.class, String.class)
            .orShould().callMethod(System.class, "clearProperty", String.class)
            .orShould().callMethod(System.class, "setProperties", Properties.class)
            .because("a system property is JVM-wide and outlives the test that set it; read settings "
                    + "such as -Dalang.fuzz, never write them");

    @ArchTest
    static final ArchRule tests_are_reproducible = noClasses()
            .should().callMethod(System.class, "currentTimeMillis")
            .orShould().callMethod(System.class, "nanoTime")
            .orShould().callMethod(Math.class, "random")
            .orShould().callMethod(UUID.class, "randomUUID")
            .orShould().callConstructor(Random.class)
            .orShould().callConstructor(SplittableRandom.class)
            // By name: a class literal here would be a dependency of this very class.
            .orShould().dependOnClassesThat().haveFullyQualifiedName("java.util.concurrent.ThreadLocalRandom")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("java.security.SecureRandom")
            .orShould().callMethodWhere(target(declaredIn(resideInAPackage("java.time.."))).and(target(name("now"))))
            .because("ALang promises that a failing test fails every time, identically, and the suites "
                    + "keep the same promise: seed every generator explicitly, as FuzzTest seeds from the "
                    + "file name");

    @ArchTest
    static final ArchRule test_classes_are_package_private = classes()
            .that().haveSimpleNameEndingWith("Test")
            .and().areTopLevelClasses()
            .should().notBePublic()
            .because("JUnit Jupiter runs package-private classes, and a public test class invites other tests to "
                    + "depend on it; put what several tests share in Harness");

    @ArchTest
    static final ArchRule test_classes_are_independent = classes()
            .that().haveNameMatching(IN_A_TEST_CLASS)
            .should(notDependOnAnotherTestClass())
            .because("each test class runs alone (--filter, -Dtest=, an IDE), so one that uses another's helpers "
                    + "breaks when that one changes; put what several tests share in Harness or alang.it.Alang");

    @ArchTest
    static final ArchRule integration_tests_live_in_alang_it = classes()
            .that().haveSimpleNameEndingWith("IntegrationTest")
            .should().resideInAPackage(INTEGRATION)
            .because("the *IntegrationTest classes run the packaged jar through alang.it.Alang, which only "
                    + "that package can reach");

    @ArchTest
    static final ArchRule alang_it_holds_only_integration_tests = methods()
            .that().areMetaAnnotatedWith(TESTABLE)
            .and().areDeclaredInClassesThat().resideInAPackage(INTEGRATION)
            .should().beDeclaredInClassesThat().haveSimpleNameEndingWith("IntegrationTest")
            .because("surefire runs *Test classes before `package` builds target/alang.jar, so a test of the jar "
                    + "named anything but *IntegrationTest would run on a stale jar, or none; failsafe runs "
                    + "*IntegrationTest after it");

    @ArchTest
    static final ArchRule tests_do_not_change_jvm_wide_state = noClasses()
            .that().doNotHaveFullyQualifiedName(DETERMINISM_TEST)
            .should().callMethod(Locale.class, "setDefault", Locale.class)
            .orShould().callMethod(Locale.class, "setDefault", Locale.Category.class, Locale.class)
            .orShould().callMethod(TimeZone.class, "setDefault", TimeZone.class)
            .orShould().callMethod(System.class, "setOut", java.io.PrintStream.class)
            .orShould().callMethod(System.class, "setErr", java.io.PrintStream.class)
            .orShould().callMethod(System.class, "setIn", java.io.InputStream.class)
            .because("the default locale, time zone and standard streams belong to the whole JVM, and each test "
                    + "method runs on a thread of its own (junit-platform.properties), so a change leaks into "
                    + "whatever runs beside or after it; pass a stream or a Locale in instead. DeterminismTest "
                    + "alone switches the locale, to show the output does not follow it, and restores it");

    /** Depends on no class of another alang *Test class (its own nested classes are fine). */
    private static ArchCondition<JavaClass> notDependOnAnotherTestClass() {
        return new ArchCondition<>("not depend on another test class") {
            @Override
            public void check(JavaClass origin, ConditionEvents events) {
                String own = topLevel(origin).getName();
                for (Dependency d : origin.getDirectDependenciesFromSelf()) {
                    JavaClass target = topLevel(d.getTargetClass());
                    if (target.getPackageName().startsWith("alang") && target.getName().endsWith("Test")
                            && !target.getName().equals(own)) {
                        events.add(SimpleConditionEvent.violated(d, d.getDescription()));
                    }
                }
            }
        };
    }

    private static JavaClass topLevel(JavaClass c) {
        JavaClass top = c;
        while (top.getEnclosingClass().isPresent()) {
            top = top.getEnclosingClass().get();
        }
        return top;
    }
}
