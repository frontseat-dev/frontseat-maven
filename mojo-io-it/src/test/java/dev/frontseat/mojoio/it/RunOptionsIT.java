package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * How a tool runs one stage of one project: from a phase ({@code mojoio.from}), what is bound before it
 * replayed, but for the goals named to run again ({@code mojoio.rerun}); and leaving goals out
 * ({@code mojoio.omit}), as a build that runs no test does.
 */
class RunOptionsIT {

    private static final String PROJECT = "basic-multimodule";
    private static final String LIB = "com.example.samples:lib-core";

    /**
     * Built from generate-test-sources through verify, the compile is replayed and not run again, and the
     * tests omitted do not run; the jar is made. The control: the same run, nothing omitted, runs them.
     */
    @Test
    void aRunFromAPhaseReplaysWhatIsBeforeItAndLeavesOutWhatItOmits() {
        MavenBuild build = MavenBuild.checkout(PROJECT, "run-options", "from");
        build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB, "process-classes");
        MavenBuild.Result omitted = build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB,
                "-Dmojoio.from=generate-test-sources",
                "-Dmojoio.omit=org.apache.maven.plugins:maven-surefire-plugin:test", "verify");
        assertTrue(omitted.log().contains("[mojo-io] FROM  maven-compiler-plugin:compile@default-compile bound before "
                + "generate-test-sources: replayed"), omitted.log());
        assertFalse(omitted.log().contains("maven-compiler-plugin:3.13.0:compile (default-compile)"), omitted.log());
        assertTrue(omitted.log().contains("[mojo-io] OMIT  maven-surefire-plugin:test@default-test"), omitted.log());
        assertFalse(Files.exists(build.dir().resolve("lib-core/target/surefire-reports")), omitted.log());
        assertTrue(Files.isRegularFile(build.dir().resolve("lib-core/target/test-classes/sample/core/GreeterTest.class")));
        assertTrue(Files.isRegularFile(build.dir().resolve("lib-core/target/lib-core-1.0.0-SNAPSHOT.jar")));

        MavenBuild.Result all = build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB,
                "-Dmojoio.from=generate-test-sources", "verify");
        assertTrue(Files.isDirectory(build.dir().resolve("lib-core/target/surefire-reports")), all.log());
    }

    /**
     * A goal named to run again runs, and records its state anew, although it is bound before the phase the run starts
     * from; what else is bound before it is replayed, and a goal bound later, or a run that starts from no phase, runs
     * as it would. The control: not named, it is replayed. A goal both named and omitted is omitted.
     */
    @Test
    void aGoalNamedToRunAgainRunsAlthoughBoundBeforeThePhase() throws Exception {
        String resources = "org.apache.maven.plugins:maven-resources-plugin:resources";
        String rerun = "-Dmojoio.rerun=" + resources + ",org.apache.maven.plugins:maven-jar-plugin:jar";
        String from = "-Dmojoio.from=generate-test-sources";
        String omit = "-Dmojoio.omit=org.apache.maven.plugins:maven-surefire-plugin:test";
        MavenBuild build = MavenBuild.checkout(PROJECT, "run-options", "rerun");

        MavenBuild.Result whole = lib(build, rerun, "process-classes");
        assertFalse(whole.log().contains("[mojo-io] RERUN"), whole.log());
        assertEquals(1, runs(whole, "resources"), whole.log());

        Path state = build.dir().resolve(
                "lib-core/target/mojo-io/state/maven-resources-plugin-resources-default-resources.state");
        Files.delete(state);
        MavenBuild.Result again = lib(build, from, omit, rerun, "package");
        assertTrue(Files.isRegularFile(state), again.log());
        assertTrue(again.log().contains("[mojo-io] RERUN maven-resources-plugin:resources@default-resources bound before "
                + "generate-test-sources: run again (mojoio.rerun)"), again.log());
        assertEquals(1, runs(again, "resources"), again.log());
        assertEquals(0, runs(again, "compile"), again.log());
        assertFalse(again.log().contains("[mojo-io] RERUN maven-jar-plugin"), again.log());
        assertEquals(1, runs(again, "jar"), again.log());

        MavenBuild.Result control = lib(build, from, omit, "package");
        assertEquals(0, runs(control, "resources"), control.log());

        MavenBuild.Result omitted = lib(build, from, omit + "," + resources, rerun, "package");
        assertTrue(omitted.log().contains("[mojo-io] OMIT  maven-resources-plugin:resources@default-resources"),
                omitted.log());
        assertEquals(0, runs(omitted, "resources"), omitted.log());
    }

    private static MavenBuild.Result lib(MavenBuild build, String... args) {
        List<String> all = new ArrayList<>(List.of("-pl", LIB, "-am", "-Dmojoio.only=" + LIB));
        all.addAll(List.of(args));
        return build.run(all.toArray(String[]::new));
    }

    /** How many executions of {@code goal} Maven ran, by the banner it logs: {@code --- jar:3.4.2:jar (default-jar) @ …}. */
    private static long runs(MavenBuild.Result result, String goal) {
        return result.log().lines().filter(l -> l.contains("--- ") && l.contains(":" + goal + " (")).count();
    }
}
