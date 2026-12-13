package dev.frontseat.mojoio.extension;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.maven.model.Model;
import org.apache.maven.model.io.xpp3.MavenXpp3Reader;
import org.apache.maven.model.io.xpp3.MavenXpp3Writer;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.pull.XmlPullParserException;

/**
 * What a build system that releases with Maven is given of the project it releases: the projects it does not
 * release refused by name ({@code mojoio.release.unserved}), the project's main artifact by a name of its own
 * ({@code mojoio.release.artifact}), and the POM a repository is given beside it
 * ({@code mojoio.release.pom}).
 */
final class ReleaseFiles {

    /** What Maven reads from the build's properties in a version (Maven's "CI friendly versions"). */
    private static final Pattern CI_FRIENDLY = Pattern.compile("\\$\\{(revision|sha1|changelist)}");

    private ReleaseFiles() {}

    /**
     * Refuses by name a release, at a version other than what a build that is no release is given, where
     * the build system says it does not release a project of it. A build that is no release is refused
     * nothing.
     */
    static void unserved(Set<String> unserved, String release) {
        if (unserved.isEmpty() || release == null || release.equals(ReleaseVersion.DEVELOPMENT)) {
            return;
        }
        throw new Resolution.Refused("release-not-served", "the project " + String.join(" and ", unserved)
                + " would be released at " + release + " with what this build releases, and releasing it is not "
                + "served by what builds it.");
    }

    /**
     * Copies the main artifact of {@code project} to {@code to}, where it is asked for: refused by name where
     * Maven left it no file.
     */
    static void artifact(MavenProject project, Path to) throws IOException {
        if (to == null) {
            return;
        }
        java.io.File file = project.getArtifact() == null ? null : project.getArtifact().getFile();
        if (file == null || !file.isFile()) {
            throw new Resolution.Refused("release-artifact", "the project " + project.getGroupId() + ":"
                    + project.getArtifactId() + " left no main artifact file to release.");
        }
        Files.createDirectories(to.getParent());
        Files.copy(file.toPath(), to, StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Writes the POM of {@code project} to {@code to}, where it is asked for: as its file says it, but where
     * its version, or its parent's, is made of Maven's CI-friendly properties, which it says as Maven built
     * the project, so that whoever reads it from a repository reads the version it is published at; and
     * each of those properties it defines is said as the build was told it ({@code user}), where it was.
     */
    static void pom(MavenProject project, Path to, java.util.Properties user) throws IOException {
        if (to == null) {
            return;
        }
        Model model;
        try (Reader reader = Files.newBufferedReader(project.getFile().toPath())) {
            model = new MavenXpp3Reader().read(reader, false);
        } catch (XmlPullParserException e) {
            throw new IOException("the POM of " + project.getId() + " could not be read again: " + e.getMessage(), e);
        }
        if (model.getVersion() != null && CI_FRIENDLY.matcher(model.getVersion()).find()) {
            model.setVersion(project.getVersion());
        }
        if (model.getParent() != null && model.getParent().getVersion() != null
                && CI_FRIENDLY.matcher(model.getParent().getVersion()).find()
                && project.getModel().getParent() != null) {
            model.getParent().setVersion(project.getModel().getParent().getVersion());
        }
        for (String property : new String[] {"revision", "sha1", "changelist"}) {
            if (model.getProperties().containsKey(property) && user.getProperty(property) != null) {
                model.getProperties().setProperty(property, user.getProperty(property));
            }
        }
        Files.createDirectories(to.getParent());
        try (Writer writer = Files.newBufferedWriter(to)) {
            new MavenXpp3Writer().write(writer, model);
        }
    }
}
