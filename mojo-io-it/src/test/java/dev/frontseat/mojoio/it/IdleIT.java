package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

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
        exits(IDLE, "plain");
    }

    /**
     * A build that an extension after mojo-io fails as the session ends is not idle: it fails as Maven
     * says. The control: the same extension, told not to fail, leaves the build idle.
     */
    @Test
    void aBuildAnExtensionFailsAfterTheSessionIsNotIdle() {
        assumeFalse(MavenBuild.daemon());
        MavenBuild extension = MavenBuild.checkout("idle-failing-extension", "idle", "failing-extension");
        extension.run("package");
        String classpath = "-Dmaven.ext.class.path=" + System.getProperty("mojoio.ext.classpath")
                + java.io.File.pathSeparator
                + extension.dir().resolve("target/idle-failing-extension-1.0.0-SNAPSHOT.jar");
        MavenBuild.Result failed = build("extended-failing").runAllowingFailure("verify", "-pl", "plain", "-am",
                "-Dmojoio.idleExitCode=" + IDLE, classpath, "-Didle.failAfterSession=true");
        assertEquals(1, failed.exitCode(), failed.log());
        assertTrue(failed.log().contains("failed after the session, as told"), failed.log());
        MavenBuild.Result idle = build("extended").runAllowingFailure("verify", "-pl", "plain", "-am",
                "-Dmojoio.idleExitCode=" + IDLE, classpath);
        assertEquals(IDLE, idle.exitCode(), idle.log());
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
