package dev.frontseat.mojoio.extension;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.maven.model.Model;
import org.apache.maven.model.Profile;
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
     * each of those properties the build was told ({@code user}) is said as it was told, wherever the POM
     * defines it (a profile's among it), and in its own properties where it is used and defined nowhere in
     * it. It is read and written in the encoding it says. A POM of another model than Maven 3's (4.0.0) is
     * refused by name in a release ({@code release}): Maven 4 publishes a consumer POM made of it, which this
     * does not make; a build that is no release writes it as it is.
     */
    static void pom(MavenProject project, Path to, java.util.Properties user, String release) throws IOException {
        if (to == null) {
            return;
        }
        Path file = project.getFile().toPath();
        Model model;
        try (InputStream in = Files.newInputStream(file)) {
            model = new MavenXpp3Reader().read(in, false);
        } catch (XmlPullParserException e) {
            throw new IOException("the POM of " + project.getId() + " could not be read again: " + e.getMessage(), e);
        }
        if (model.getModelVersion() != null && !model.getModelVersion().equals("4.0.0") && release != null
                && !release.equals(ReleaseVersion.DEVELOPMENT)) {
            throw new Resolution.Refused("release-pom-model", "the project " + project.getId() + " is of the "
                    + "model " + model.getModelVersion() + ", whose consumer POM is not made here: release it with "
                    + "a POM of the model 4.0.0.");
        }
        if (model.getVersion() != null && CI_FRIENDLY.matcher(model.getVersion()).find()) {
            model.setVersion(project.getVersion());
        }
        if (model.getParent() != null && model.getParent().getVersion() != null
                && CI_FRIENDLY.matcher(model.getParent().getVersion()).find()
                && project.getModel().getParent() != null) {
            model.getParent().setVersion(project.getModel().getParent().getVersion());
        }
        String written = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
        for (String property : new String[] {"revision", "sha1", "changelist"}) {
            String told = user.getProperty(property);
            if (told == null) {
                continue;
            }
            boolean defined = model.getProperties().containsKey(property);
            for (Profile profile : model.getProfiles()) {
                if (profile.getProperties().containsKey(property)) {
                    profile.getProperties().setProperty(property, told);
                    defined = true;
                }
            }
            if (model.getProperties().containsKey(property)
                    || (!defined && written.contains("${" + property + "}"))) {
                model.getProperties().setProperty(property, told);
            }
        }
        Files.createDirectories(to.getParent());
        try (OutputStream out = Files.newOutputStream(to)) {
            new MavenXpp3Writer().write(out, model);
        }
    }
}
