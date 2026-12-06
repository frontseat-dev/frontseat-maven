package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FetchedRepositoryTest {

    /**
     * What a repository says of when it was asked and what it held then is removed; which repository a
     * file came from is kept without its date. The control: what an install writes of the repository
     * itself ({@code maven-metadata-local.xml}), Tycho's index and the files fetched are left as they are.
     */
    @Test
    void normalizedFilesAreNotReplacedWhileTheirDirectoryIsEnumerated(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("_remote.repositories");
        Files.writeString(file, "# generated at a different time\nlib.jar>central=\n");
        FetchedRepository.normalize(dir);
        String expected = Files.readString(file);
        var date = java.nio.file.attribute.FileTime.fromMillis(1000);
        Files.setLastModifiedTime(file, date);
        FetchedRepository.normalize(dir);
        assertEquals(expected, Files.readString(file));
        assertEquals(date, Files.getLastModifiedTime(file));
    }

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
        Files.writeString(repository.resolve(".meta/p2-artifacts.properties"), "index");

        FetchedRepository.normalize(repository);

        assertEquals("a.jar>central=\nb.jar>central=\n", Files.readString(artifact.resolve("_remote.repositories")));
        assertEquals("jar", Files.readString(artifact.resolve("a-1.0.jar")));
        assertTrue(Files.isRegularFile(repository.resolve("org/example/a/maven-metadata-local.xml")));
        assertEquals("index", Files.readString(repository.resolve(".meta/p2-artifacts.properties")), "Tycho's index");
        assertFalse(Files.exists(artifact.resolve("a-1.0.pom.lastUpdated")));
        assertFalse(Files.exists(repository.resolve("org/example/a/maven-metadata-central.xml")));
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

    /**
     * The locks Maven's resolver 2 takes, and the directories a fetch left empty, are removed. The
     * control: a directory that holds a file is kept.
     */
    @Test
    void locksAndWhatIsLeftEmptyAreRemoved(@TempDir Path repository) throws Exception {
        Files.createDirectories(repository.resolve(".locks/artifact"));
        Files.writeString(repository.resolve(".locks/artifact/org.example~a~1.0.lock"), "");
        Files.createDirectories(repository.resolve("org/example/b/1.0"));
        Files.writeString(repository.resolve("org/example/b/1.0/b-1.0.pom.lastUpdated"), "x");
        Files.createDirectories(repository.resolve("org/example/a/1.0"));
        Files.writeString(repository.resolve("org/example/a/1.0/a-1.0.jar"), "jar");

        FetchedRepository.normalize(repository);

        assertFalse(Files.exists(repository.resolve(".locks")));
        assertFalse(Files.exists(repository.resolve("org/example/b")), "left empty");
        assertTrue(Files.isRegularFile(repository.resolve("org/example/a/1.0/a-1.0.jar")));
        assertTrue(Files.isDirectory(repository), "the repository itself is kept");
    }

    /** A fetch that left no repository where it was named is not taken as one made the same. */
    @Test
    void aRepositoryThatIsNotThereIsNotPassedOver(@TempDir Path dir) {
        assertThrows(java.io.UncheckedIOException.class, () -> FetchedRepository.normalize(dir.resolve("none")));
    }

    /**
     * The repository Maven shares is known where it is reached through a link, and a repository of the
     * fetch's own through a link is its own, as it really is. The control: another directory is its own.
     */
    @Test
    void theSharedRepositoryIsKnownAsItReallyIs(@TempDir Path dir) throws Exception {
        Path shared = Files.createDirectories(dir.resolve("home/.m2/repository"));
        Path linked = Files.createSymbolicLink(dir.resolve("linked"), shared);
        assertNull(FetchedRepository.own(linked, shared));
        assertNull(FetchedRepository.own(shared, dir.resolve("linked")));

        Path mine = Files.createDirectories(dir.resolve("mine"));
        Path toMine = Files.createSymbolicLink(dir.resolve("to-mine"), mine);
        assertEquals(mine.toRealPath(), FetchedRepository.own(toMine, shared));
        assertEquals(mine.toRealPath().resolve("not-yet"), FetchedRepository.own(toMine.resolve("not-yet"), shared),
                "a repository not made yet");
    }
}
