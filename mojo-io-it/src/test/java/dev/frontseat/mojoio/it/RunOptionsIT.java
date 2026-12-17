package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import org.junit.jupiter.api.Test;

/**
 * How a tool runs one stage of one project: from a phase ({@code mojoio.from}), what is bound before it
 * replayed; leaving goals out ({@code mojoio.omit}), as a build that runs no test does; and told where it
 * expects the main artifact ({@code mojoio.artifact.expect}), said by name where Maven made it elsewhere.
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
     * A main artifact Maven made elsewhere than the tool expected is said by name, and the build passes.
     * The control: expected where Maven makes it, nothing is said.
     */
    @Test
    void aMainArtifactMadeElsewhereThanExpectedIsSaidByName() {
        MavenBuild build = MavenBuild.checkout(PROJECT, "run-options", "expect");
        MavenBuild.Result elsewhere = build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB, "-DskipTests",
                "-Dmojoio.artifact.expect=lib-core/target/elsewhere.jar", "package");
        assertTrue(elsewhere.log().contains("[mojo-io] ARTIFACT " + LIB + " was expected at "
                + build.dir().resolve("lib-core/target/elsewhere.jar") + ", and Maven made "
                + build.dir().resolve("lib-core/target/lib-core-1.0.0-SNAPSHOT.jar")), elsewhere.log());

        MavenBuild.Result there = build.run("-pl", LIB, "-am", "-Dmojoio.only=" + LIB, "-DskipTests",
                "-Dmojoio.artifact.expect=lib-core/target/lib-core-1.0.0-SNAPSHOT.jar", "package");
        assertFalse(there.log().contains("[mojo-io] ARTIFACT"), there.log());
    }
}
