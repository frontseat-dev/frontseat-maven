package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestRunsTest {

    /**
     * An execution nobody here knows, bound to a phase Maven runs tests in, is taken to have run tests, so
     * the build is not idle. The control: one bound to another phase leaves the build idle.
     */
    @Test
    void aRunnerNobodyKnowsInATestPhaseIsTakenToHaveRunTests() {
        MavenSession elsewhere = session(new DefaultMavenExecutionRequest());
        TestRuns.after(elsewhere, execution("org.codehaus.mojo", "exec-maven-plugin", "exec", "compile"), null);
        assertTrue(TestRuns.idle(elsewhere));

        for (String phase : new String[] {"test", "integration-test"}) {
            MavenSession tested = session(new DefaultMavenExecutionRequest());
            TestRuns.after(tested, execution("org.scalatest", "scalatest-maven-plugin", "test", phase), null);
            assertFalse(TestRuns.idle(tested), phase);
        }
    }

    /** A Surefire whose reports cannot be read is taken to have run tests. */
    @Test
    void aTestExecutionWhoseReportsCannotBeReadIsTakenToHaveRunTests() {
        MavenSession session = session(new DefaultMavenExecutionRequest());
        TestRuns.after(session, execution("org.apache.maven.plugins", "maven-surefire-plugin", "test", "test"), null);
        assertFalse(TestRuns.idle(session));
    }

    /** A report counts the tests its root says; one that cannot be read counts as -1, which is not none. */
    @Test
    void aReportCountsItsTests(@TempDir Path dir) throws Exception {
        Path none = Files.writeString(dir.resolve("TEST-none.xml"), "<?xml version=\"1.0\"?><testsuite name=\"a\" tests=\"0\"/>");
        Path three = Files.writeString(dir.resolve("TEST-three.xml"), "<testsuite name=\"b\" tests=\"3\"><testcase/></testsuite>");
        Path broken = Files.writeString(dir.resolve("TEST-broken.xml"), "<testsuite name=\"c\"");
        assertEquals(0, TestRuns.tests(none));
        assertEquals(3, TestRuns.tests(three));
        assertEquals(-1, TestRuns.tests(broken));
    }

    /**
     * The idle code is one of 2 to 255, refused by name otherwise and in mvnd's daemon, never repeated.
     * The controls: 5 is taken, and a build told none has none.
     */
    @Test
    void anIdleCodeIsOneOf2To255AndNoneInMvnd() {
        assertNull(TestRuns.exitCode(session(new DefaultMavenExecutionRequest()), false));
        assertEquals(5, TestRuns.exitCode(told("5"), false));
        for (String code : new String[] {"0", "1", "256", "-3", "five"}) {
            Resolution.Refused refused = assertThrows(Resolution.Refused.class, () -> TestRuns.exitCode(told(code), false));
            assertTrue(refused.getMessage().startsWith("[mojo-io] REFUSED idle-exit-code:"), refused.getMessage());
        }
        Resolution.Refused daemon = assertThrows(Resolution.Refused.class, () -> TestRuns.exitCode(told("5"), true));
        assertTrue(daemon.getMessage().startsWith("[mojo-io] REFUSED idle-exit-in-mvnd:"), daemon.getMessage());
        assertNull(TestRuns.exitCode(session(new DefaultMavenExecutionRequest()), true));
    }

    private static MavenSession told(String code) {
        MavenExecutionRequest request = new DefaultMavenExecutionRequest();
        request.getUserProperties().setProperty(TestRuns.EXIT_CODE, code);
        return session(request);
    }

    @SuppressWarnings("deprecation")
    private static MavenSession session(MavenExecutionRequest request) {
        return new MavenSession(null, null, request, new DefaultMavenExecutionResult());
    }

    private static MojoExecution execution(String groupId, String artifactId, String goal, String phase) {
        PluginDescriptor plugin = new PluginDescriptor();
        plugin.setGroupId(groupId);
        plugin.setArtifactId(artifactId);
        plugin.setVersion("1.0.0");
        MojoDescriptor mojo = new MojoDescriptor();
        mojo.setGoal(goal);
        mojo.setPluginDescriptor(plugin);
        MojoExecution m = new MojoExecution(mojo, "default-" + goal);
        m.setLifecyclePhase(phase);
        return m;
    }
}
