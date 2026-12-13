package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * A build told the version it releases at ({@code -Dmojoio.release.version}) refuses by name, before anything
 * runs, a project whose mojos run and whose POM says another version; one whose mojos do not run
 * ({@code mojoio.only}) is not held to it.
 */
class ReleaseVersionIT {

    private static final String PROJECT = "basic-multimodule";

    /** A project at another version than the release's is refused by name, and nothing is compiled. */
    @Test
    void aProjectAtAnotherVersionThanTheReleaseIsRefusedByName() {
        MavenBuild build = MavenBuild.checkout(PROJECT, "release-version", "other");
        MavenBuild.Result refused = build.runAllowingFailure("package", "-DskipTests",
                "-Dmojoio.release.version=2.0.0");
        assertNotEquals(0, refused.exitCode(), refused.log());
        assertTrue(refused.log().contains("[mojo-io] REFUSED release-version: the project com.example.samples:basic-multimodule is "
                + "at version 1.0.0-SNAPSHOT in its POM, and is released at 2.0.0."), refused.log());
        assertFalse(build.dir().resolve("lib-core/target/classes").toFile().exists(), refused.log());
    }

    /** The controls: the release's own version, and a build that is no release, build the project. */
    @Test
    void aProjectAtTheReleasesVersionOrInNoReleaseIsBuilt() {
        for (String release : new String[] {"1.0.0-SNAPSHOT", "0.0.0-dev"}) {
            MavenBuild build = MavenBuild.checkout(PROJECT, "release-version", "control-" + release);
            MavenBuild.Result built = build.run("package", "-DskipTests",
                    "-Dmojoio.release.version=" + release);
            assertEquals(0, built.exitCode(), built.log());
            assertFalse(built.log().contains("[mojo-io] REFUSED"), built.log());
        }
    }
}
