package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.apache.maven.model.Model;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;

class ReleaseVersionTest {

    private static MavenProject project(String version) {
        Model model = new Model();
        model.setGroupId("com.example");
        model.setArtifactId("app");
        model.setVersion(version);
        return new MavenProject(model);
    }

    /** A project whose POM says another version than the release's is refused by name, saying both. */
    @Test
    void aProjectAtAnotherVersionThanTheReleaseIsRefusedByName() {
        var refused = assertThrows(Resolution.Refused.class, () -> ReleaseVersion.check(project("0.1.0"), "0.2.0"));
        assertEquals("[mojo-io] REFUSED release-version: the project com.example:app is at version 0.1.0 in its "
                + "POM, and is released at 0.2.0. Set its version to 0.2.0, as what is released says the version it "
                + "is released at.", refused.getMessage());
    }

    /** The controls: the same version, a build that is no release, and none given, check nothing. */
    @Test
    void aProjectAtTheReleasesVersionOrInNoReleaseIsNotRefused() {
        assertDoesNotThrow(() -> ReleaseVersion.check(project("0.2.0"), "0.2.0"));
        assertDoesNotThrow(() -> ReleaseVersion.check(project("0.1.0"), "0.0.0-dev"));
        assertDoesNotThrow(() -> ReleaseVersion.check(project("0.1.0"), null));
    }
}
