package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
        Files.writeString(record, "provider-1.0.jar>a:b=\n");
        assertSame(colon, Resolution.recorded(artifact, List.of(colon), id -> id.replace(":", "-COLON-")));

        Files.writeString(record, "provider-1.0.jar>other=\n");
        assertNull(Resolution.recorded(artifact, List.of(CENTRAL)));
        Files.writeString(record, "provider-1.0.jar>central-mirror=\n");
        assertNull(Resolution.recorded(artifact, List.of(CENTRAL)));
    }

    /**
     * A goal named by a plugin's prefix is refused in a fetch by name: Maven reads the prefix from what a
     * repository lists of a group's plugins, which follows upstream. The controls: a phase, and a goal
     * named by its plugin's coordinates, with an execution or without one.
     */
    @Test
    void aGoalNamedByItsPluginsPrefixIsRefusedInAFetch() {
        Resolution.Refused refused = assertThrows(Resolution.Refused.class,
                () -> Resolution.unprefixed(List.of("verify", "spotless:check")));
        assertTrue(refused.getMessage().startsWith("[mojo-io] REFUSED plugin-prefix:"), refused.getMessage());
        assertTrue(refused.getMessage().contains("spotless:check"), refused.getMessage());
        assertThrows(Resolution.Refused.class, () -> Resolution.unprefixed(List.of("spotless:check@format")));
        assertDoesNotThrow(() -> Resolution.unprefixed(List.of("clean", "verify",
                "com.diffplug.spotless:spotless-maven-plugin:2.44.0:check",
                "com.diffplug.spotless:spotless-maven-plugin:2.44.0:check@format",
                "org.apache.maven.plugins:maven-surefire-plugin:test")));
    }
}
