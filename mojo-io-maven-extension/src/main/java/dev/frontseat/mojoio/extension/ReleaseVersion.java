package dev.frontseat.mojoio.extension;

import org.apache.maven.project.MavenProject;

/**
 * Holds a project to the version a release builds at ({@code mojoio.release.version}): a build system that
 * releases at a version it planned, and builds what it ships with Maven, asks Maven to fail before anything
 * runs where the project's own version is another, so that what it ships says the version it is released at.
 */
final class ReleaseVersion {

    /** What a build that is no release is given: it checks nothing. */
    static final String DEVELOPMENT = "0.0.0-dev";

    private ReleaseVersion() {}

    /** Refuses {@code project} by name where its version is not {@code release}; nothing where none is given. */
    static void check(MavenProject project, String release) {
        if (release == null || release.equals(DEVELOPMENT) || release.equals(project.getVersion())) {
            return;
        }
        throw new Resolution.Refused("release-version", "the project " + project.getGroupId() + ":"
                + project.getArtifactId() + " is at version " + project.getVersion() + " in its POM, and is released at "
                + release + ". Set its version to " + release + ", as what is released says the version it is "
                + "released at.");
    }
}
