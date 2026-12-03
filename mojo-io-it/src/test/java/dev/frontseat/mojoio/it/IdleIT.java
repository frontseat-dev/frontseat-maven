package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * A build told {@code -Dmojoio.idleExitCode} exits with it where it passed and ran no test, as Maven ran
 * it: whatever gave a module its tests, a source root a mojo adds, a dependency scanned for tests by a
 * property a mojo sets or by the command line over the POM's list, is seen by the tests it ran.
 */
class IdleIT {

    private static final String PROJECT = "idle-tests";
    private static final int IDLE = 5;

    /** A module that runs no test exits with the code it was told; the control, one that runs one, exits 0. */
    @Test
    void aBuildThatRanNoTestExitsWithTheCodeItWasTold() {
        assumeFalse(MavenBuild.daemon(), "mvnd refuses the code: see aBuildInMvndsDaemonIsRefusedTheCode");
        exits(IDLE, "plain");
        exits(IDLE, "unscanned");
        exits(0, "generated");
    }

    /** Tests of a test source root a mojo adds (build-helper's add-test-source) are run, and the build is not idle. */
    @Test
    void testsOfASourceRootAMojoAddsAreSeenToRun() {
        assumeFalse(MavenBuild.daemon());
        exits(0, "generated");
        exits(IDLE, "plain");
    }

    /**
     * A dependency scanned for tests by a property a mojo sets as the build runs (build-helper's
     * regex-property, dependenciesToScan) is seen to run its tests. The control: the same module where
     * no mojo sets it runs none.
     */
    @Test
    void aDependencyAMojoHasScannedForTestsIsSeenToRun() {
        assumeFalse(MavenBuild.daemon());
        exits(0, "scanned");
        exits(IDLE, "unscanned");
    }

    /**
     * {@code -DdependenciesToScan} over a list the POM writes is what Maven 3 has Surefire scan, and its
     * tests are seen to run; Maven 4 keeps the POM's list, and the build ran none. Either way the exit is
     * what Surefire did. The control: the POM's list alone, which names a module of no test, runs none.
     */
    @Test
    void theCommandLinesDependenciesToScanOverThePomsListIsSeenToRun() {
        assumeFalse(MavenBuild.daemon());
        MavenBuild.Result result = run("listed", "-DdependenciesToScan=com.example.idle:tests");
        boolean ran = result.log().contains("Tests run: 1, Failures: 0");
        if (!result.log().contains("Apache Maven 4.")) {
            assertTrue(ran, "Maven 3 scans what the command line names\n" + result.log());
        }
        assertEquals(ran ? 0 : IDLE, result.exitCode(), result.log());
        exits(IDLE, "listed");
    }

    /**
     * A goal named on the command line, a runner nobody here knows bound to no phase ({@code exec:exec}),
     * is taken to have run tests. The control: the same build without it is idle.
     */
    @Test
    void aGoalNamedOnTheCommandLineIsTakenToHaveRunTests() {
        assumeFalse(MavenBuild.daemon());
        exits(0, "plain", "org.codehaus.mojo:exec-maven-plugin:3.5.0:exec", "-Dexec.executable=true");
        exits(IDLE, "plain");
    }

    /** Failsafe's integration tests are seen to run. The control: the same module, its ITs skipped, is idle. */
    @Test
    void integrationTestsFailsafeRanAreSeenToRun() {
        assumeFalse(MavenBuild.daemon());
        exits(0, "integration");
        exits(IDLE, "integration", "-DskipITs");
    }

    /**
     * A test that failed where failures are ignored ({@code testFailureIgnore}) ran: the build passes, and
     * is not idle. The control: the same failure not ignored fails the build.
     */
    @Test
    void aTestThatFailedWhereFailuresAreIgnoredRan() {
        assumeFalse(MavenBuild.daemon());
        exits(0, "failing", "-Dmaven.test.failure.ignore=true");
        exits(1, "failing");
        exits(IDLE, "failing", "-DskipTests");
    }

    /**
     * The reports an earlier build left do not make a build whose tests are skipped run them: run, then
     * skipped, then run again, in one checkout, exit 0, the code, and 0.
     */
    @Test
    void reportsAnEarlierBuildLeftAreNoTestsOfABuildThatSkipsThem() {
        assumeFalse(MavenBuild.daemon());
        MavenBuild build = build("stale");
        String[] goals = {"verify", "-pl", "passing", "-am", "-Dmojoio.idleExitCode=" + IDLE};
        MavenBuild.Result first = build.runAllowingFailure(goals);
        assertEquals(0, first.exitCode(), first.log());
        String[] skipped = java.util.Arrays.copyOf(goals, goals.length + 1);
        skipped[goals.length] = "-DskipTests";
        MavenBuild.Result second = build.runAllowingFailure(skipped);
        assertEquals(IDLE, second.exitCode(), second.log());
        MavenBuild.Result third = build.runAllowingFailure(goals);
        assertEquals(0, third.exitCode(), third.log());
    }

    /**
     * A Surefire told to write no XML report ({@code disableXmlReport}) is taken to have run tests, though
     * its module has none. The control: a module of no test whose Surefire writes its reports is idle.
     */
    @Test
    void aTestExecutionThatWritesNoReportIsTakenToHaveRunTests() {
        assumeFalse(MavenBuild.daemon());
        exits(0, "unreported");
        exits(IDLE, "unreported", "-DskipTests");
        exits(IDLE, "plain");
    }

    /**
     * A build that another core extension fails after mojo-io has seen it end, its lifecycle participant
     * as the session ends or its event spy as it is handed Maven's result, is not idle: it fails as Maven
     * says, whichever extension comes first. The control: the same extension, told not to fail, leaves
     * the build idle.
     */
    @Test
    void aBuildAnotherExtensionFailsAfterMojoIoSawItEndIsNotIdle() {
        assumeFalse(MavenBuild.daemon());
        MavenBuild extension = MavenBuild.checkout("idle-failing-extension", "idle", "failing-extension");
        extension.run("package", "-Dmaven.core.version=" + System.getProperty("mojoio.it.mavenCoreVersion"));
        String jar = extension.dir().resolve("target/idle-failing-extension-1.0.0-SNAPSHOT.jar").toString();
        String mojoIo = System.getProperty("mojoio.ext.classpath");
        String separator = java.io.File.pathSeparator;
        for (String classpath : new String[] {mojoIo + separator + jar, jar + separator + mojoIo}) {
            String extensions = "-Dmaven.ext.class.path=" + classpath;
            String order = classpath.startsWith(jar) ? "first" : "after";
            for (String told : new String[] {"-Didle.failAfterSession=true", "-Didle.failInSpy=true"}) {
                MavenBuild.Result failed = build("extended-" + order + told.replaceAll("[^A-Za-z]", "-"))
                        .runAllowingFailure("verify", "-pl", "plain", "-am", "-Dmojoio.idleExitCode=" + IDLE,
                                extensions, told);
                assertEquals(1, failed.exitCode(), order + " " + told + "\n" + failed.log());
                assertTrue(failed.log().contains(", as told"), failed.log());
            }
            MavenBuild.Result idle = build("extended-" + order).runAllowingFailure("verify", "-pl", "plain", "-am",
                    "-Dmojoio.idleExitCode=" + IDLE, extensions);
            assertEquals(IDLE, idle.exitCode(), order + "\n" + idle.log());
        }
    }

    /**
     * mojo-io disabled ({@code mojoio.enabled=false}) still sees the tests a build ran. The control: a
     * module of no test, disabled too, is idle.
     */
    @Test
    void aBuildWithMojoIoDisabledIsSeenToRunItsTests() {
        assumeFalse(MavenBuild.daemon());
        exits(0, "passing", "-Dmojoio.enabled=false");
        exits(IDLE, "plain", "-Dmojoio.enabled=false");
    }

    /**
     * A process that embeds Maven, and returns from it (classworlds' {@code Launcher.mainWithExitCode}),
     * is refused the code by name: its process would be given it as it later exits. The control: the same
     * embedder told no code builds.
     */
    @Test
    void aProcessThatEmbedsMavenIsRefusedTheCode() throws Exception {
        assumeFalse(MavenBuild.daemon());
        Path home = MavenBuild.mavenHome();
        Path classworlds;
        try (java.util.stream.Stream<Path> boot = Files.list(home.resolve("boot"))) {
            classworlds = boot.filter(f -> f.getFileName().toString().startsWith("plexus-classworlds")
                    && f.getFileName().toString().endsWith(".jar")).findFirst().orElseThrow();
        }
        Path classes = Files.createDirectories(MavenBuild.emptyDir("idle", "embedder-classes"));
        Path source = classes.resolve("Embedder.java");
        Files.writeString(source, """
                public final class Embedder {
                    public static void main(String[] args) throws Exception {
                        int code = org.codehaus.plexus.classworlds.launcher.Launcher.mainWithExitCode(args);
                        System.out.println("[embedder] Maven returned " + code);
                        System.exit(code);
                    }
                }
                """);
        java.io.ByteArrayOutputStream said = new java.io.ByteArrayOutputStream();
        int compiled = javax.tools.ToolProvider.getSystemJavaCompiler().run(null, said, said,
                "-cp", classworlds.toString(), "-d", classes.toString(), source.toString());
        assertEquals(0, compiled, said.toString());

        MavenBuild.Result refused = embedded(home, classworlds, classes, "embedded", "-Dmojoio.idleExitCode=" + IDLE);
        assertEquals(1, refused.exitCode(), refused.log());
        assertTrue(refused.log().contains("[mojo-io] REFUSED idle-exit-outside-command-line:"), refused.log());
        MavenBuild.Result control = embedded(home, classworlds, classes, "embedded-control");
        assertEquals(0, control.exitCode(), control.log());
    }

    /** {@code verify} of {@code plain} by the embedder, as {@code bin/mvn} would start Maven. */
    private static MavenBuild.Result embedded(Path home, Path classworlds, Path classes, String checkout,
                                              String... more) throws Exception {
        MavenBuild build = build(checkout);
        java.util.List<String> command = new java.util.ArrayList<>(java.util.List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classworlds + java.io.File.pathSeparator + classes,
                "-Dclassworlds.conf=" + home.resolve("bin/m2.conf"), "-Dmaven.home=" + home,
                "-Dmaven.multiModuleProjectDirectory=" + build.dir(), "Embedder", "-B",
                "-Dmaven.ext.class.path=" + System.getProperty("mojoio.ext.classpath"),
                "verify", "-pl", "plain", "-am"));
        String localRepo = System.getProperty("mojoio.it.localRepo");
        if (localRepo != null && !localRepo.isBlank()) {
            command.add("-Dmaven.repo.local=" + localRepo);
        }
        command.addAll(java.util.List.of(more));
        Path log = Files.createTempFile(build.dir().getParent(), "embedded-", ".log");
        Process process = new ProcessBuilder(command).directory(build.dir().toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        if (!process.waitFor(10, java.util.concurrent.TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new AssertionError("the embedder timed out");
        }
        return new MavenBuild.Result(process.exitValue(), Files.readString(log));
    }

    /**
     * mojo-io as a build extension of a POM runs nothing of its own (Maven calls no lifecycle participant
     * of it, nor hands its event spy the result), so a build told the code exits as Maven says: 0, for a
     * build of no test. The control: the same build with mojo-io a core extension exits with the code.
     */
    @Test
    void mojoIoAsABuildExtensionLeavesTheExitToMaven() throws Exception {
        assumeFalse(MavenBuild.daemon());
        Path repository = MavenBuild.emptyDir("idle", "build-extension-repository");
        Path reactor = Path.of(System.getProperty("mojoio.it.reactor"));
        String version = null;
        for (String jar : System.getProperty("mojoio.ext.classpath").split(java.io.File.pathSeparator)) {
            String name = Path.of(jar).getFileName().toString();
            String artifact = name.startsWith("mojo-io-spec-") ? "mojo-io-spec" : "mojo-io-maven-extension";
            version = name.substring(artifact.length() + 1, name.length() - ".jar".length());
            Path dir = repository.resolve("dev/frontseat/mojoio").resolve(artifact).resolve(version);
            Files.createDirectories(dir);
            Files.copy(Path.of(jar), dir.resolve(artifact + "-" + version + ".jar"));
            Files.copy(reactor.resolve(artifact).resolve("pom.xml"), dir.resolve(artifact + "-" + version + ".pom"));
        }
        Path parent = repository.resolve("dev/frontseat/mojoio/mojo-io-parent").resolve(version);
        Files.createDirectories(parent);
        Files.copy(reactor.resolve("pom.xml"), parent.resolve("mojo-io-parent-" + version + ".pom"));

        MavenBuild build = MavenBuild.checkout("idle-build-extension", "idle", "build-extension");
        String[] goals = {"validate", "-Dmaven.ext.class.path=", "-Dmojoio.version=" + version,
                "-Dmaven.repo.local=" + repository};
        String[] told = java.util.Arrays.copyOf(goals, goals.length + 1);
        told[goals.length] = "-Dmojoio.idleExitCode=" + IDLE;
        MavenBuild.Result maven = build.runAllowingFailure(told);
        assertEquals(0, maven.exitCode(), maven.log());
        String[] core = java.util.Arrays.copyOf(told, told.length);
        core[1] = "-Dmaven.ext.class.path=" + System.getProperty("mojoio.ext.classpath");
        MavenBuild.Result control = build.runAllowingFailure(core);
        assertEquals(IDLE, control.exitCode(), control.log());
    }

    /** A build whose test failed fails, and is not taken for one that ran none. */
    @Test
    void aBuildWhoseTestFailedFailsAndIsNotIdle() {
        assumeFalse(MavenBuild.daemon());
        exits(1, "failing");
    }

    /** A code that is not one of 2 to 255 is refused by name, never repeated. The control: 5 is taken. */
    @Test
    void aCodeThatIsNoIdleCodeIsRefusedByName() {
        assumeFalse(MavenBuild.daemon());
        for (String code : new String[] {"0", "1", "256", "five"}) {
            MavenBuild.Result result = build("refused-" + code).runAllowingFailure("verify", "-pl", "plain", "-am",
                    "-Dmojoio.idleExitCode=" + code);
            assertEquals(1, result.exitCode(), result.log());
            assertTrue(result.log().contains("[mojo-io] REFUSED idle-exit-code:"), result.log());
            String refusal = result.log().lines().filter(l -> l.contains("REFUSED")).findFirst().orElseThrow();
            if (code.length() > 1) {
                assertTrue(!refusal.contains(code), "a refusal never repeats what it refused: " + refusal);
            }
        }
        exits(IDLE, "plain");
    }

    /**
     * In mvnd's daemon, whose process outlives the build, the code is refused by name. The control: the
     * same build told no code passes.
     */
    @Test
    void aBuildInMvndsDaemonIsRefusedTheCode() {
        assumeTrue(MavenBuild.daemon(), "only mvnd's daemon outlives its build");
        MavenBuild.Result result = build("mvnd").runAllowingFailure("verify", "-pl", "plain", "-am",
                "-Dmojoio.idleExitCode=" + IDLE);
        assertEquals(1, result.exitCode(), result.log());
        assertTrue(result.log().contains("[mojo-io] REFUSED idle-exit-in-mvnd:"), result.log());
        assertEquals(0, build("mvnd-control").runAllowingFailure("verify", "-pl", "plain", "-am").exitCode());
    }

    /** Asserts the exit of {@code mvn verify} of {@code module} and what it needs, told the idle code. */
    private static void exits(int expected, String module, String... more) {
        MavenBuild.Result result = run(module, more);
        assertEquals(expected, result.exitCode(), module + " " + String.join(" ", more) + "\n" + result.log());
    }

    /** {@code mvn verify} of {@code module} and what it needs, told the idle code. */
    private static MavenBuild.Result run(String module, String... more) {
        java.util.List<String> goals = new java.util.ArrayList<>(java.util.List.of("verify", "-pl", module, "-am",
                "-Dmojoio.idleExitCode=" + IDLE));
        goals.addAll(java.util.List.of(more));
        return build(module + String.join("", more).replaceAll("[^A-Za-z0-9]", "-"))
                .runAllowingFailure(goals.toArray(String[]::new));
    }

    private static MavenBuild build(String checkout) {
        return MavenBuild.checkout(PROJECT, "idle", checkout);
    }
}
