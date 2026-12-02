package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FetchedRepositoryTest {

    /**
     * What a repository says of when it was asked is removed; which repository a
     * file came from is kept without its date. The control: what an install writes of the repository
     * itself ({@code maven-metadata-local.xml}), a repository's own metadata and the files fetched are
     * left as they are, and Tycho's index is kept, in one order.
     */
    @Test
    void whatSaysWhenARepositoryWasAskedIsTakenOut(@TempDir Path repository) throws Exception {
        Path artifact = Files.createDirectories(repository.resolve("org/example/a/1.0"));
        Files.writeString(artifact.resolve("a-1.0.jar"), "jar");
        Files.writeString(artifact.resolve("_remote.repositories"), "#Wed Dec 02 12:00:00 CET 2026\nb.jar>central=\na.jar>central=\n");
        Files.writeString(artifact.resolve("a-1.0.pom.lastUpdated"), "x");
        Files.writeString(repository.resolve("org/example/a/maven-metadata-central.xml"), "<lastUpdated>1</lastUpdated>");
        Files.writeString(repository.resolve("org/example/a/maven-metadata-local.xml"), "local");
        Files.createDirectories(repository.resolve(".meta"));
        Files.writeString(repository.resolve(".meta/prefixes-central.txt"), "/org");
        Files.writeString(repository.resolve(".meta/prefixes-central.txt.sha1"), "0");
        Files.writeString(repository.resolve(".meta/p2-artifacts.properties"), "p2.osgi.bundle:b:1\np2.osgi.bundle:a:1\n");

        FetchedRepository.normalize(repository);

        assertEquals("a.jar>central=\nb.jar>central=\n", Files.readString(artifact.resolve("_remote.repositories")));
        assertEquals("jar", Files.readString(artifact.resolve("a-1.0.jar")));
        assertTrue(Files.isRegularFile(repository.resolve("org/example/a/maven-metadata-local.xml")));
        assertEquals("p2.osgi.bundle:a:1\np2.osgi.bundle:b:1\n", Files.readString(repository.resolve(".meta/p2-artifacts.properties")),
                "Tycho's index, in one order");
        assertFalse(Files.exists(artifact.resolve("a-1.0.pom.lastUpdated")));
        assertEquals("<lastUpdated>1</lastUpdated>", Files.readString(repository.resolve("org/example/a/maven-metadata-central.xml")),
                "a repository's own metadata, as it came");
        assertFalse(Files.exists(repository.resolve(".meta/prefixes-central.txt")));
        assertFalse(Files.exists(repository.resolve(".meta/prefixes-central.txt.sha1")));
        try (Stream<Path> files = Files.walk(repository)) {
            List<Path> left = files.filter(f -> f.getFileName().toString().endsWith(".mojo-io")).toList();
            assertEquals(List.of(), left, "nothing is left of a file written again");
        }
    }

    /** A link in the repository is not followed: what it leads to, outside it, is not written. */
    @Test
    void aLinkIsNotFollowed(@TempDir Path dir) throws Exception {
        Path repository = Files.createDirectories(dir.resolve("repository/org/example/a/1.0"));
        Path outside = dir.resolve("outside");
        Files.writeString(outside, "#a date\nkept=\n");
        Files.createSymbolicLink(repository.resolve("_remote.repositories"), outside);

        FetchedRepository.normalize(dir.resolve("repository"));

        assertEquals("#a date\nkept=\n", Files.readString(outside));
    }
}
