package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BiFunction;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.RemoteRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ResolutionTest {

    private static final RemoteRepository CENTRAL =
            new RemoteRepository.Builder("central", "default", "https://repo.maven.apache.org/maven2").build();

    /**
     * The repository recorded beside a file is found by its id as Maven 3.9's resolver writes it, and by
     * its id and a sha1 of its address as Maven 4's does. The controls: another id, and an id followed by
     * what is no sha1, are not taken for it.
     */
    @Test
    void theRepositoryRecordedBesideAFileIsFoundAsEitherResolverWritesIt(@TempDir Path dir) throws Exception {
        Artifact artifact = new DefaultArtifact("org.example:provider:1.0")
                .setFile(Files.writeString(dir.resolve("provider-1.0.jar"), "jar").toFile());
        Path record = dir.resolve("_remote.repositories");

        Files.writeString(record, "provider-1.0.jar>central=\n");
        assertSame(CENTRAL, Resolution.recorded(artifact, List.of(CENTRAL)));
        Files.writeString(record, "provider-1.0.jar>central-0123456789abcdef0123456789abcdef01234567=\n");
        assertSame(CENTRAL, Resolution.recorded(artifact, List.of(CENTRAL)));

        // Resolver 2 writes an id as a path segment, an id that is none made one.
        RemoteRepository colon = new RemoteRepository.Builder("a:b", "default", "https://example.com/m2").build();
        Files.writeString(record, "provider-1.0.jar>a-COLON-b-0123456789abcdef0123456789abcdef01234567=\n");
        assertSame(colon, Resolution.recorded(artifact, List.of(colon), id -> id.replace(":", "-COLON-")));
        // Resolver 2.0.13 to 2.0.22 key it by its id alone, made a path segment.
        Files.writeString(record, "provider-1.0.jar>a-COLON-b=\n");
        assertSame(colon, Resolution.recorded(artifact, List.of(colon), id -> id.replace(":", "-COLON-")));
        Files.writeString(record, "provider-1.0.jar>a:b=\n");
        assertSame(colon, Resolution.recorded(artifact, List.of(colon), id -> id.replace(":", "-COLON-")));

        Files.writeString(record, "provider-1.0.jar>other=\n");
        assertNull(Resolution.recorded(artifact, List.of(CENTRAL)));
        Files.writeString(record, "provider-1.0.jar>central-mirror=\n");
        assertNull(Resolution.recorded(artifact, List.of(CENTRAL)));
    }

    /**
     * A goal is refused where Maven would take its plugin from a repository's metadata: a prefix Maven
     * finds in no plugin of a project but in what a repository lists of a group ({@code plugin-prefix}),
     * with a version or without; and {@code groupId:artifactId:goal} of a plugin a project does not
     * version, or whose prefix it finds among a project's plugins that the project does not version
     * ({@code unversioned-plugin}). The controls: a phase, Maven 4's {@code before:} and
     * {@code after:} phases, a prefix of a plugin a project versions, or named with its version, full
     * coordinates, and
     * {@code groupId:artifactId:goal} of a plugin every project versions.
     */
    @Test
    void aGoalIsRefusedWhereMavenWouldTakeItsPluginFromARepository() {
        MavenProject project = project();
        BiFunction<String, MavenProject, Resolution.Prefixed> fromRepository = (prefix, p) -> switch (prefix) {
            case "versions" -> new Resolution.Prefixed("org.codehaus.mojo", "versions-maven-plugin", true);
            case "surefire" -> new Resolution.Prefixed("org.apache.maven.plugins", "maven-surefire-plugin", false);
            case "managed" -> new Resolution.Prefixed("com.example", "managed-maven-plugin", false);
            default -> null;
        };

        Resolution.Refused prefix = assertThrows(Resolution.Refused.class,
                () -> Resolution.named(List.of("verify", "versions:display-dependency-updates"), project, null, List.of(project), fromRepository, task -> false));
        assertTrue(prefix.getMessage().startsWith("[mojo-io] REFUSED plugin-prefix:"), prefix.getMessage());
        assertThrows(Resolution.Refused.class,
                () -> Resolution.named(List.of("versions:2.18.0:help@x"), project, null, List.of(project), fromRepository, task -> false));
        Resolution.Refused unversioned = assertThrows(Resolution.Refused.class, () -> Resolution.named(
                List.of("org.codehaus.mojo:versions-maven-plugin:help"), project, null, List.of(project), fromRepository, task -> false));
        assertTrue(unversioned.getMessage().startsWith("[mojo-io] REFUSED unversioned-plugin:"), unversioned.getMessage());
        // A prefix Maven finds among the project's plugins, of a plugin the project does not version.
        assertThrows(Resolution.Refused.class, () -> Resolution.named(List.of("managed:run"), project, null, List.of(project), fromRepository, task -> false));
        assertDoesNotThrow(() -> Resolution.named(List.of("managed:1.0:run"), project, null, List.of(project), fromRepository, task -> false));

        assertDoesNotThrow(() -> Resolution.named(List.of("clean", "verify", "before:verify", "after:verify",
                "surefire:test", "surefire:test@x", "surefire:3.5.2:test",
                "org.apache.maven.plugins:maven-surefire-plugin:test",
                "org.codehaus.mojo:versions-maven-plugin:2.18.0:help"), project, null, List.of(project), fromRepository, task -> false));
    }

    /**
     * A goal is checked as Maven runs it: in the top-level project, and, where it does not aggregate, in
     * each project of the session; an aggregating goal is not asked of a module that would read a
     * repository's metadata for it. Whether a goal aggregates is asked only once the top-level project's
     * checks have passed, so that a refused goal is never resolved. The current project, where Maven
     * resolves a prefix with it, is checked for the prefix too.
     */
    @Test
    void aGoalIsCheckedInEachProjectMavenRunsItIn() {
        MavenProject root = project();
        Plugin versions = new Plugin();
        versions.setGroupId("org.codehaus.mojo");
        versions.setArtifactId("versions-maven-plugin");
        versions.setVersion("2.25.3");
        root.getBuild().addPlugin(versions);
        MavenProject module = project();
        BiFunction<String, MavenProject, Resolution.Prefixed> prefixes = (prefix, p) -> prefix.equals("versions")
                ? new Resolution.Prefixed("org.codehaus.mojo", "versions-maven-plugin", p != root) : null;
        java.util.function.Predicate<String> aggregates = task -> task.startsWith("versions:set");

        assertDoesNotThrow(() -> Resolution.named(List.of("versions:set"), root, root, List.of(root, module),
                prefixes, aggregates));
        Resolution.Refused refused = assertThrows(Resolution.Refused.class, () -> Resolution.named(
                List.of("versions:display-dependency-updates"), root, root, List.of(root, module), prefixes, aggregates));
        assertTrue(refused.getMessage().startsWith("[mojo-io] REFUSED plugin-prefix:"), refused.getMessage());

        // Refused in the top-level project, before anything asks whether it aggregates.
        assertThrows(Resolution.Refused.class, () -> Resolution.named(List.of("versions:set"), module, null,
                List.of(module), prefixes, task -> { throw new AssertionError("asked whether " + task + " aggregates"); }));
        // The current project, which Maven 3.9 resolves the prefix with.
        assertThrows(Resolution.Refused.class, () -> Resolution.named(List.of("versions:set"), root, module,
                List.of(module, root), prefixes, aggregates));
    }

    /** A project that versions surefire, in its build, and nothing else. */
    private static MavenProject project() {
        Model model = new Model();
        model.setGroupId("com.example");
        model.setArtifactId("app");
        model.setVersion("1.0");
        Build build = new Build();
        Plugin surefire = new Plugin();
        surefire.setArtifactId("maven-surefire-plugin");
        surefire.setVersion("3.5.2");
        build.addPlugin(surefire);
        model.setBuild(build);
        return new MavenProject(model);
    }
}
