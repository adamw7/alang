package alang;

import static com.tngtech.archunit.base.DescribedPredicate.not;
import static com.tngtech.archunit.core.domain.AccessTarget.Predicates.declaredIn;
import static com.tngtech.archunit.core.domain.JavaAccess.Predicates.target;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.*;
import static com.tngtech.archunit.core.domain.properties.HasName.Predicates.nameMatching;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.*;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;
import static com.tngtech.archunit.library.GeneralCodingRules.*;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.*;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.*;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.io.*;
import java.net.*;
import java.nio.charset.Charset;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Architecture rules for the toolchain, checked by ArchUnit on every {@code mvn test}.
 *
 * <p>The first rules fix the package layering and who may change the model. The rest turn the
 * README's promises about the toolchain itself into checks: the same bytes out on every run,
 * machine and locale, and I/O only at the command-line boundary. Every rule says why it exists and
 * how to comply. The rules for the test code are in {@link TestConventionsArchitectureTest}.
 */
@AnalyzeClasses(packages = "alang", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    private static final String CLI = "alang.cli..";
    private static final String API = "alang.api..";
    private static final String MAIN = "alang.cli.Main";
    /** Where `alang serve` reads its options and starts the server. */
    private static final String SERVE_COMMAND = "alang.cli.ToolCommands";
    /** The HTTP transport of `serve --http`: the one class that serves the network, so it may read the clock. */
    private static final String HTTP = "alang.cli.HttpTransport";
    /** It and its nested classes, such as the HttpsConfigurator that turns on TLS 1.3. */
    private static final String HTTP_AND_NESTED = HTTP.replace(".", "\\.") + "(\\$.*)?";
    /** The tasks of an MCP session and its nested classes: they carry timestamps, so they read the clock. */
    private static final String TASKS = "alang\\.cli\\.Tasks(\\$.*)?";
    private static final String GENERATED_PARSER = "alang.parser..";
    /** What answers host fns over --hosts, nested classes included: the one place that starts a process. */
    private static final String HOSTS = "alang\\.cli\\.Hosts(\\$.*)?";
    /**
     * Where two threads meet: the MCP server, its HTTP transport and its task store, which serve calls side by side,
     * the Meter that the watchdog stops, and the Cancellation a host sets from a thread of its own.
     */
    private static final String SHARED_BETWEEN_THREADS =
            "alang\\.cli\\.(McpServer|HttpTransport|Tasks)(\\$.*)?|alang\\.interp\\.Meter|alang\\.api\\.Cancellation";
    /** The one logger of `alang serve`. */
    private static final String SERVE_LOG = "alang.cli.ServeLog";
    /** What `serve` runs on, nested classes included: the MCP server, its HTTP transport and what they use to serve. */
    private static final String SERVER = "alang\\.cli\\.(McpServer|HttpTransport|Reloader|Skills|Hosts|Tasks|Watchdog)(\\$.*)?";
    /** What writes on a PrintStream. */
    private static final String PRINTS = "print|println|printf|format|append|write|writeBytes|flush";

    // ---------------------------------------------------------------- structure

    /**
     * Who may depend on whom. Read bottom-up: util, diag, the model (AST and types), then the
     * parser, interpreter, checker, verifier and C backend, with the CLI on top. {@code ast} and
     * {@code types} share a layer because they refer to each other (an AST node stores its resolved
     * type; a struct or enum type points at its declaration). Every class must be in a layer, so a
     * new package has to be placed here first.
     */
    @ArchTest
    static final ArchRule layers = layeredArchitecture()
            .consideringOnlyDependenciesInLayers()
            .ensureAllClassesAreContainedInArchitecture()
            .layer("Api").definedBy(API)
            .layer("Cli").definedBy(CLI)
            .layer("Verify").definedBy("alang.verify..")
            .layer("Check").definedBy("alang.check..")
            .layer("Cgen").definedBy("alang.cgen..")
            .layer("Interp").definedBy("alang.interp..")
            .layer("Parse").definedBy("alang.parse..")
            .layer("GeneratedParser").definedBy(GENERATED_PARSER)
            .layer("Model").definedBy("alang.ast..", "alang.types..")
            .layer("Diag").definedBy("alang.diag..")
            .layer("Util").definedBy("alang.util..")
            .whereLayer("Api").mayNotBeAccessedByAnyLayer()
            .whereLayer("Cli").mayOnlyBeAccessedByLayers("Api")
            .whereLayer("Verify").mayOnlyBeAccessedByLayers("Cli")
            .whereLayer("Verify").mayOnlyAccessLayers("Interp", "Model", "Diag", "Util")
            .whereLayer("Check").mayOnlyAccessLayers("Interp", "Model", "Diag", "Util")
            .whereLayer("Cgen").mayOnlyAccessLayers("Interp", "Model", "Diag", "Util")
            .whereLayer("Interp").mayOnlyAccessLayers("Model", "Diag", "Util")
            .whereLayer("Parse").mayOnlyAccessLayers("GeneratedParser", "Model", "Diag", "Util")
            .whereLayer("GeneratedParser").mayOnlyBeAccessedByLayers("Parse")
            .whereLayer("Model").mayOnlyAccessLayers("Diag", "Util")
            .whereLayer("Diag").mayOnlyAccessLayers("Util")
            .whereLayer("Util").mayNotAccessAnyLayer()
            .because("the layers keep the checker, interpreter and C backend independent of each "
                    + "other's internals and of the CLI; alang.api, the embedding API, sits on top and wraps the "
                    + "CLI's compile-and-call plumbing so that it behaves exactly as `alang call` does");

    /**
     * alang.api is the supported Java API: a host must be able to use it without touching an internal type,
     * so that the internals can change in any release. Its public members take and return only JDK types and
     * alang.api types.
     */
    @ArchTest
    static final ArchRule api_exposes_only_api_types = methods()
            .that().areDeclaredInClassesThat().resideInAPackage(API)
            .and().arePublic()
            .and().areDeclaredInClassesThat().arePublic()
            .should().haveRawReturnType(resideInAnyPackage("java..", API).or(primitive()).as("a JDK or alang.api type"))
            .andShould().haveRawParameterTypes(allOf(resideInAnyPackage("java..", API).or(primitive()))
                    .as("JDK or alang.api types"))
            .because("an internal type in the API would make every internal change a breaking one");

    @ArchTest
    static final ArchRule api_constructors_are_hidden = noConstructors()
            .that().areDeclaredInClassesThat().resideInAPackage(API)
            .and().areDeclaredInClassesThat().areNotRecords()
            .should().bePublic()
            .because("API objects come from Alang.compile and the options' factories, so their fields can change "
                    + "without breaking a host");

    @ArchTest
    static final ArchRule api_classes_are_final = classes()
            .that().resideInAPackage(API)
            .and().areNotInterfaces()
            .and().areNotAnonymousClasses()
            .should().haveModifier(JavaModifier.FINAL)
            .because("a host that subclasses an API class depends on how it calls itself, which may change in any "
                    + "release; the extension point is the Host interface");

    @ArchTest
    static final ArchRule antlr_stays_in_the_parser = noClasses()
            .that().resideOutsideOfPackages("alang.parse..", GENERATED_PARSER)
            .should().dependOnClassesThat().resideInAPackage("org.antlr..")
            .because("alang.parse turns the parse tree into the AST; work on Ast nodes instead");

    @ArchTest
    static final ArchRule only_the_jdk_and_antlr = noClasses()
            .that().haveNameNotMatching(HTTP_AND_NESTED)
            .should().dependOnClassesThat().resideOutsideOfPackages("java..", "alang..", "org.antlr.v4.runtime..")
            .because("target/alang.jar shades in every dependency, and the toolchain needs only the JDK and "
                    + "the ANTLR runtime; a new library is a decision for the pom, not a side effect of an import");

    @ArchTest
    static final ArchRule only_the_jdk_server = noClasses()
            .that().haveNameMatching(HTTP_AND_NESTED)
            .should().dependOnClassesThat().resideOutsideOfPackages("java..", "alang..", "com.sun.net.httpserver..",
                    "javax.net.ssl..")
            .because("`serve --http` uses the JDK's own HTTP server (module jdk.httpserver) and TLS (javax.net.ssl), so "
                    + "the jar still needs no web framework");

    @ArchTest
    static final ArchRule entry_point_is_cli_main = methods()
            .that().haveName("main").and().arePublic().and().areStatic()
            .should().beDeclaredInClassesThat().haveFullyQualifiedName(MAIN)
            .because("the jar's manifest and bin/alang start alang.cli.Main; a main method anywhere else "
                    + "is unreachable");

    // ---------------------------------------------------------------- the model

    /**
     * The parser builds the AST and the checker annotates it once: types, resolved names, constant
     * values. Everything after that reads those annotations, so the same checked program can be run,
     * tested and compiled any number of times with the same result.
     */
    @ArchTest
    static final ArchRule only_the_parser_and_checker_write_the_ast = noClasses()
            .that().resideOutsideOfPackages("alang.ast..", "alang.parse..", "alang.check..")
            .should().setFieldWhere(target(declaredIn(resideInAPackage("alang.ast.."))))
            .because("the interpreter, C backend and CLI read the checker's annotations; keep run-time "
                    + "state in the interpreter, not on the AST");

    @ArchTest
    static final ArchRule types_and_diagnostics_are_values = fields()
            .that().areDeclaredInClassesThat().resideInAnyPackage("alang.types..", "alang.diag..")
            .should().beFinal()
            .because("a Type is shared by every node the checker annotates with it, and a Diagnostic is "
                    + "what --json reports; build a new one instead of changing it");

    @ArchTest
    static final ArchRule no_mutable_static_state = fields()
            .that().areStatic()
            .and().areDeclaredInClassesThat().resideOutsideOfPackage(GENERATED_PARSER)
            .should().beFinal()
            .because("one JVM checks, runs and tests many programs (`alang test`, the test suites), so a "
                    + "static field that changes would carry one run into the next; pass state explicitly. "
                    + "The ANTLR-generated parser is exempt");

    @ArchTest
    static final ArchRule no_optional_fields = noFields()
            .should().haveRawType(Optional.class)
            .because("Optional models a possibly-absent return value, not a field; a field holds the value "
                    + "itself");

    @ArchTest
    static final ArchRule only_the_interpreter_traps = noClasses()
            .that().resideOutsideOfPackage("alang.interp..")
            .should().callConstructorWhere(target(declaredIn("alang.interp.Trap"))
                    .or(target(declaredIn("alang.interp.Stopped")))
                    .as("target is a constructor of Trap or Stopped"))
            .because("a Trap is what a running program did, with an R code and the span it was at; before the program "
                    + "runs a problem is a Diagnostic, and alang.cli and alang.api report the Traps they catch "
                    + "without making their own");

    // ---------------------------------------------------------------- I/O and errors only at the boundary

    @ArchTest
    static final ArchRule io_only_in_the_cli = noClasses()
            .that().resideOutsideOfPackages(CLI, API)
            .should().dependOnClassesThat().resideInAnyPackage("java.nio.file..", "java.nio.channels..", "java.net..")
            .orShould().dependOnClassesThat().belongToAnyOf(File.class, FileDescriptor.class,
                    FileInputStream.class, FileOutputStream.class, FileReader.class, FileWriter.class,
                    RandomAccessFile.class, ProcessBuilder.class, Process.class)
            .because("the checker, interpreter and C backend receive sources and output streams from "
                    + "alang.cli or alang.api; read or write files there and pass the contents in");

    @ArchTest
    static final ArchRule only_hosts_starts_processes = noClasses()
            .that().haveNameNotMatching(HOSTS)
            .should().dependOnClassesThat().belongToAnyOf(ProcessBuilder.class, Process.class, ProcessHandle.class)
            .because("a tool reaches nothing but the host fns its host answers: the only commands the toolchain "
                    + "runs are the ones --hosts names, started, timed and stopped by alang.cli.Hosts");

    @ArchTest
    static final ArchRule only_the_http_transport_uses_the_network = noClasses()
            .that().haveNameNotMatching(HTTP_AND_NESTED)
            .should().dependOnClassesThat(resideInAnyPackage("java.net..", "javax.net..", "com.sun.net..")
                    .and(not(belongToAnyOf(URI.class, URISyntaxException.class)))
                    .as("a network class (java.net but URI, javax.net, com.sun.net)"))
            .because("`serve --http` is the toolchain's one network endpoint; everything else gets its input from "
                    + "stdin, files, or the host fns a host answers. A URI names a file, as the language server's do");

    @ArchTest
    static final ArchRule no_outbound_connections = noClasses()
            .should().dependOnClassesThat().resideInAPackage("java.net.http..")
            .orShould().dependOnClassesThat().belongToAnyOf(Socket.class, DatagramSocket.class, URL.class,
                    URLConnection.class)
            .because("the toolchain never fetches anything: a program reaches the web only through a host fn, which "
                    + "the host answers, and packages are vendored, not downloaded");

    @ArchTest
    static final ArchRule no_java_serialization = noClasses()
            .should().dependOnClassesThat().belongToAnyOf(ObjectInputStream.class, ObjectOutputStream.class,
                    ObjectInput.class, ObjectOutput.class, Externalizable.class)
            .because("`serve` reads what a stranger may have written, and Java deserialization runs code chosen by "
                    + "its input; data crosses the boundary as JSON (alang.util.Json)");

    @ArchTest
    static final ArchRule only_exceptions_and_enums_are_serializable = classes()
            .that().areAssignableTo(Serializable.class)
            .and().areNotInterfaces()
            .should().beAssignableTo(Throwable.class)
            .orShould().beAssignableTo(Enum.class)
            .because("nothing is written with Java serialization (see no_java_serialization), so only the types "
                    + "that inherit Serializable from the JDK may be");

    @ArchTest
    static final ArchRule only_main_exits_or_reads_stdin = noClasses()
            .that().doNotHaveFullyQualifiedName(MAIN)
            .should().callMethod(System.class, "exit", int.class)
            .orShould().accessField(System.class, "in")
            .because("failures are reported as diagnostics or traps and input arrives as arguments; only "
                    + "alang.cli.Main owns the process, while Frontend and the rest run in-process under the "
                    + "test suites");

    @ArchTest
    static final ArchRule no_standard_streams = NO_CLASSES_SHOULD_ACCESS_STANDARD_STREAMS
            .because("System.out and System.err encode with the host charset; write to the UTF-8 "
                    + "PrintStream that alang.cli passes in");

    @ArchTest
    static final ArchRule no_stack_traces = noClasses()
            // Matched on any Throwable subtype: callMethod(Throwable.class, ...) would only match calls
            // whose receiver is declared as Throwable itself, missing e.printStackTrace() on an IOException.
            .should().callMethodWhere(target(declaredIn(assignableTo(Throwable.class)))
                    .and(target(nameMatching("printStackTrace|getStackTrace")))
                    .as("target is <a Throwable>.(printStackTrace|getStackTrace)"))
            .because("a stack trace is not a report: say what went wrong with a diagnostic or trap that "
                    + "has a stable Code");

    @ArchTest
    static final ArchRule no_logging = noClasses()
            .should().dependOnClassesThat().resideInAPackage("java.util.logging..")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("java.lang.System$Logger")
            .because("the toolchain's only output is what alang.cli writes; a logger adds timestamps and "
                    + "destinations chosen by the host");

    // ---------------------------------------------------------------- one logger

    @ArchTest
    static final ArchRule serve_has_one_logger = classes()
            .that().implement("alang.cli.McpServer$Log")
            .should().haveFullyQualifiedName(SERVE_LOG)
            .because("everything `alang serve` tells its operator goes through ServeLog, so that over --http the log "
                    + "is JSON lines and nothing else, and over stdio text, the same everywhere; pass a ServeLog "
                    + "(ServeLog.text, or HttpTransport.jsonLog) instead of writing another McpServer.Log");

    @ArchTest
    static final ArchRule only_the_logger_writes_the_servers_log = noCodeUnits()
            .that().areDeclaredInClassesThat().haveNameMatching(SERVER)
            // The protocol's answers on stdout, which are not the log.
            .and().doNotHaveFullName("alang.cli.McpServer.send(java.io.PrintStream, java.util.Map)")
            .should(printOnAPrintStream())
            .because("the server's classes log through their McpServer.Log, never on a PrintStream of their own: "
                    + "a line written there would be text in the JSON log of --http, or mixed with another thread's");

    @ArchTest
    static final ArchRule serve_reports_only_through_the_logger = noCodeUnits()
            .that().areDeclaredInClassesThat().haveFullyQualifiedName(SERVE_COMMAND)
            .and().haveNameMatching("serve|lambda\\$serve\\$.*")
            .should(printOnAPrintStream())
            .because("once `alang serve` has read its options, stderr is the operator's log: give what it reports, "
                    + "the program's diagnostics and why the server could not start included, to its ServeLog");

    @ArchTest
    static final ArchRule the_json_log_gets_its_time_from_the_transport = noClasses()
            .that().doNotHaveFullyQualifiedName(HTTP)
            .and().doNotHaveFullyQualifiedName(SERVE_LOG)
            .should().callMethod(SERVE_LOG, "json", PrintStream.class.getName(), "java.util.function.Supplier")
            .because("the JSON log stamps each line with the time, and only the HTTP transport reads the clock: "
                    + "make the log with HttpTransport.jsonLog");

    @ArchTest
    static final ArchRule errors_are_specific = NO_CLASSES_SHOULD_THROW_GENERIC_EXCEPTIONS
            .because("program errors are Traps or diagnostics with a stable Code; internal bugs use "
                    + "IllegalStateException or AssertionError");

    @ArchTest
    static final ArchRule checked_exceptions_stay_in_the_cli = noCodeUnits()
            .that().areDeclaredInClassesThat().resideOutsideOfPackages(CLI, API)
            .should().declareThrowableOfType(assignableTo(Exception.class)
                    .and(not(assignableTo(RuntimeException.class))).as("a checked exception"))
            .because("the core does no I/O and reports problems as Traps or diagnostics; an IOException "
                    + "from the stream alang.cli passed in is handled where the write happens");

    @ArchTest
    static final ArchRule exceptions_are_named_consistently = classes()
            .that().haveSimpleNameEndingWith("Exception")
            .should().beAssignableTo(Exception.class)
            .because("a type named *Exception must be one");

    // ---------------------------------------------------------------- determinism

    @ArchTest
    static final ArchRule no_clock_randomness_or_environment = noClasses()
            .that().doNotHaveFullyQualifiedName(HTTP)
            .and().haveNameNotMatching(TASKS)
            .should().dependOnClassesThat(resideInAnyPackage("java.time..")
                    .or(assignableTo(RandomGenerator.class))
                    .or(assignableTo(Date.class)).or(assignableTo(Calendar.class)).or(assignableTo(TimeZone.class)))
            .orShould().callMethodWhere(calls(System.class,
                    "currentTimeMillis|nanoTime|getenv|getProperty|getProperties|identityHashCode"))
            .orShould().callMethodWhere(calls(Math.class, "random"))
            .orShould().callMethodWhere(calls(StrictMath.class, "random"))
            .orShould().callMethodWhere(calls(UUID.class, "randomUUID"))
            .because("the toolchain must produce the same bytes on every run and machine; take any "
                    + "such input as an explicit argument from alang.cli. The HTTP transport alone reads the clock, "
                    + "for its log and metrics, and draws session ids; the MCP server's task store reads it for the "
                    + "timestamps of tasks and to forget finished ones; none of this reaches a program");

    @ArchTest
    static final ArchRule single_threaded = noClasses()
            .that().haveNameNotMatching("alang\\.cli\\.McpServer(\\$.*)?")
            .and().doNotHaveFullyQualifiedName("alang.cli.Watchdog")
            .and().doNotHaveFullyQualifiedName(HTTP)
            .and().doNotHaveFullyQualifiedName("alang.cli.Hosts")
            .should().dependOnClassesThat(resideInAnyPackage("java.util.concurrent..").or(assignableTo(Thread.class)))
            .because("evaluation order is part of the determinism guarantee; keep the toolchain single-threaded. "
                    + "Only the host-facing server runs several tool calls at once (and, with --watch, polls "
                    + "the program's files on a timer), and only its watchdog stops one that runs past its time "
                    + "limit: each call is still one run on one thread, and another thread can only stop it, "
                    + "through its Meter. The --hosts commands that answer host fn calls are read on threads of "
                    + "their own while the run waits for each reply");

    @ArchTest
    static final ArchRule locale_independent_text = noClasses()
            .should().callMethod(String.class, "format", String.class, Object[].class)
            .orShould().callMethod(String.class, "formatted", Object[].class)
            .orShould().callMethod(String.class, "toLowerCase")
            .orShould().callMethod(String.class, "toUpperCase")
            .orShould().callMethod(PrintStream.class, "printf", String.class, Object[].class)
            .orShould().callMethod(PrintStream.class, "format", String.class, Object[].class)
            .orShould().callMethodWhere(calls(Locale.class, "getDefault|setDefault"))
            .orShould().dependOnClassesThat().resideInAPackage("java.text..")
            .because("output must not change with the host locale; pass Locale.ROOT "
                    + "(String.format(Locale.ROOT, ...), s.toLowerCase(Locale.ROOT)) or concatenate");

    @ArchTest
    static final ArchRule charset_independent_text = noClasses()
            .should().callMethod(String.class, "getBytes")
            .orShould().callConstructor(String.class, byte[].class)
            .orShould().callConstructor(String.class, byte[].class, int.class, int.class)
            .orShould().callMethod(ByteArrayOutputStream.class, "toString")
            .orShould().callConstructor(PrintStream.class, OutputStream.class)
            .orShould().callConstructor(PrintStream.class, OutputStream.class, boolean.class)
            .orShould().callConstructor(PrintWriter.class, OutputStream.class)
            .orShould().callConstructor(PrintWriter.class, OutputStream.class, boolean.class)
            .orShould().callConstructor(InputStreamReader.class, InputStream.class)
            .orShould().callConstructor(OutputStreamWriter.class, OutputStream.class)
            .orShould().callMethod(Charset.class, "defaultCharset")
            .because("bytes must not change with the host's default charset; name StandardCharsets.UTF_8 "
                    + "(s.getBytes(UTF_8), new String(bytes, UTF_8), new PrintStream(out, autoFlush, UTF_8))");

    @ArchTest
    static final ArchRule floats_are_correctly_rounded = noClasses()
            .should().callMethodWhere(calls(Math.class,
                    "sin|cos|tan|asin|acos|atan|atan2|sinh|cosh|tanh|exp|expm1|log|log10|log1p|pow|cbrt|hypot"))
            .orShould().dependOnClassesThat().belongToAnyOf(StrictMath.class)
            .because("float results are bit-exact between the interpreter and the C backend, so ALang has "
                    + "only correctly rounded operations (+ - * /, sqrt, floor, ceil, abs, min, max, "
                    + "conversions, and round and trunc built from them); the transcendental functions may differ in the last bit between JVMs "
                    + "and C libraries");

    @ArchTest
    static final ArchRule no_jvm_limits_or_gc = noClasses()
            .that().doNotHaveFullyQualifiedName(HTTP)
            .should().dependOnClassesThat(resideInAPackage("java.lang.ref..")
                    .or(belongToAnyOf(Runtime.class))
                    .or(assignableTo(VirtualMachineError.class)))
            .because("a program's limits are the step budget and the checker's memory bound, the same "
                    + "everywhere; heap size, stack depth and GC timing differ between machines, so never "
                    + "read them, catch StackOverflowError or OutOfMemoryError, or wait for a reference. The HTTP "
                    + "transport only adds a shutdown hook, to finish its calls on SIGTERM");

    @ArchTest
    static final ArchRule threads_meet_only_where_declared = fields()
            .that().haveModifier(JavaModifier.VOLATILE)
            .should().beDeclaredInClassesThat().haveNameMatching(SHARED_BETWEEN_THREADS)
            .because("volatile marks state that another thread reads; outside the server, the Meter and the "
                    + "Cancellation, the toolchain runs on one thread (see single_threaded)");

    @ArchTest
    static final ArchRule locks_only_where_threads_meet = methods()
            .that().haveModifier(JavaModifier.SYNCHRONIZED)
            .should().beDeclaredInClassesThat().haveNameMatching(SHARED_BETWEEN_THREADS)
            .because("a lock outside the classes that are shared between threads guards nothing and hides that a "
                    + "class is meant for one thread (see single_threaded)");

    @ArchTest
    static final ArchRule no_legacy_synchronized_collections = noClasses()
            .should().dependOnClassesThat().belongToAnyOf(Vector.class, Hashtable.class, Stack.class,
                    StringBuffer.class, StringTokenizer.class)
            .because("these lock on every call, and Hashtable iterates in an order that depends on its history; "
                    + "use ArrayList, ArrayDeque, HashMap or LinkedHashMap, StringBuilder, and String.split");

    @ArchTest
    static final ArchRule no_assert_statements = noClasses()
            .should().accessFieldWhere(target(nameMatching("\\$assertionsDisabled"))
                    .as("target is $assertionsDisabled (an assert statement)"))
            .because("the JVM skips assert statements unless it runs with -ea, which bin/alang and `java -jar` do "
                    + "not pass, so an assert checks nothing where it matters; throw IllegalStateException or "
                    + "AssertionError");

    @ArchTest
    static final ArchRule pure_java = noMethods()
            .should().haveModifier(JavaModifier.NATIVE)
            .because("the jar runs unchanged on every JVM and OS, and its floats are bit-exact because only Java "
                    + "computes them; no JNI");

    @ArchTest
    static final ArchRule no_native_libraries = noClasses()
            .should().callMethodWhere(calls(System.class, "load|loadLibrary"))
            .orShould().dependOnClassesThat().resideInAPackage("java.lang.foreign..")
            .because("the jar runs unchanged on every JVM and OS, and its floats are bit-exact because only Java "
                    + "computes them; native code is the C backend's output, never part of the toolchain");

    @ArchTest
    static final ArchRule only_the_jdk_modules_it_needs = noClasses()
            .should().dependOnClassesThat().resideInAnyPackage("java.awt..", "java.sql..", "java.rmi..",
                    "java.beans..", "java.lang.management..", "java.lang.instrument..", "java.util.prefs..")
            .because("the toolchain is a compiler, a runtime and a server: it has no use for a GUI, a database, RMI, "
                    + "JavaBeans, preferences or the JVM's management interfaces, each of which would read state of "
                    + "the host or need a JDK module a minimal runtime image leaves out");

    @ArchTest
    static final ArchRule no_reflection = noClasses()
            .should().dependOnClassesThat().resideInAnyPackage("java.lang.reflect..", "java.lang.invoke..")
            .orShould().callMethodWhere(calls(Class.class, "forName"))
            .because("reflection lists members in an unspecified order and bypasses the exhaustive switches "
                    + "over the sealed AST and type hierarchies; dispatch with a switch instead");

    private static DescribedPredicate<JavaClass> primitive() {
        return DescribedPredicate.describe("primitive", JavaClass::isPrimitive);
    }

    private static DescribedPredicate<List<JavaClass>> allOf(DescribedPredicate<? super JavaClass> each) {
        return DescribedPredicate.describe("all " + each.getDescription(), list -> list.stream().allMatch(each));
    }

    /** Calls a method of a PrintStream that writes on it ({@link #PRINTS}). */
    private static ArchCondition<JavaCodeUnit> printOnAPrintStream() {
        return new ArchCondition<>("write on a PrintStream (" + PRINTS + ")") {
            @Override
            public void check(JavaCodeUnit unit, ConditionEvents events) {
                for (JavaMethodCall call : unit.getMethodCallsFromSelf()) {
                    if (call.getTargetOwner().isAssignableTo(PrintStream.class) && call.getName().matches(PRINTS)) {
                        events.add(SimpleConditionEvent.satisfied(call, call.getDescription()));
                    }
                }
            }
        };
    }

    /** An access to a member of {@code owner} whose name matches {@code names}. */
    private static DescribedPredicate<JavaAccess<?>> calls(Class<?> owner, String names) {
        return target(declaredIn(owner)).and(target(nameMatching(names)))
                .as("target is %s.(%s)", owner.getSimpleName(), names);
    }
}
