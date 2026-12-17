package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Hooks around a phase (pre-/post-integration-test; Maven 4's before:/after:) hold process-local
 * state, so a build system runs each bracket in one Maven, as a stage of the project.
 */
class HookBracketsIT {

    @Test
    void buildSystemRunsTheBracketAsOneTask() throws Exception {
        MavenBuild build = MavenBuild.checkout("it-hooks", "hooks-run", "checkout");
        List<ReferenceBuildSystem.Outcome> outcomes =
                new ReferenceBuildSystem(build, MavenBuild.emptyDir("hooks-run", "bs")).build("verify");
        assertTrue(outcomes.stream().anyMatch(o -> o.task().endsWith(":verify")), outcomes.toString());
        assertTrue(Files.isRegularFile(build.dir().resolve("target/failsafe-reports/TEST-sample.hooks.ServerIT.xml")));

        // Control: splitting the bracket into per-phase tasks loses the "server" between processes.
        // Not under mvnd: there the "process" is the daemon, and the server outlives each invocation.
        if (MavenBuild.daemon()) {
            return;
        }
        MavenBuild split = MavenBuild.checkout("it-hooks", "hooks-run", "split");
        ReferenceBuildSystem.TaskFailed failed = assertThrows(ReferenceBuildSystem.TaskFailed.class,
                () -> new ReferenceBuildSystem(split, MavenBuild.emptyDir("hooks-run", "split-bs"), false).build("verify"));
        assertTrue(failed.task.endsWith(":integration-test") || failed.task.endsWith(":verify"), failed.task);
    }
}
