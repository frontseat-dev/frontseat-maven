package dev.frontseat.mojoio.extension;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.LinkOption;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;

/**
 * The local repository a fetch ({@code mojoio.resolve}) leaves, made the same whenever it is made of the
 * same POMs: what Maven's resolver and Tycho write of when and from where they asked, and not of what
 * they found, is taken out, so that two fetches leave the same bytes.
 *
 * <ul>
 *   <li>{@code _remote.repositories} keeps which repository each file came from, which an offline build
 *       reads, without the date the resolver writes first, its entries sorted;</li>
 *   <li>{@code *.lastUpdated} and {@code resolver-status.properties} say when a repository was last
 *       asked, and that a lookup failed, which an offline build does not ask again: they are removed;</li>
 *   <li>a repository's {@code maven-metadata-<id>.xml} says what it held when it was asked, and
 *       {@code .meta/prefixes-<id>.txt} what a repository says it holds, by which the resolver filters
 *       what it asks of it: an offline build asks no repository, and reads neither, so they are removed
 *       (Tycho's index beside them, {@code .meta/p2-*}, is kept). Offline, Maven would read a group's
 *       {@code maven-metadata-<id>.xml} for a prefix no plugin of the project has, and an artifact's for a
 *       version a repository decides, each of which a fetch refuses by name
 *       ({@code plugin-prefix}, {@code floating-version}, {@code unversioned-plugin});</li>
 *   <li>a {@code .headers} file of Tycho's HTTP cache ({@code .cache/tycho}) keeps the response Tycho
 *       reads offline (its code, its last modification, its tag, where it was moved), without when it
 *       was fetched ({@code FILE-LAST_UPDATED}) and what is said of the answer rather than of the file:
 *       its date, its age and when it expires;</li>
 *   <li>the locks Maven's resolver 2 takes ({@code .locks}), and every directory left empty, are removed.</li>
 * </ul>
 *
 * <p>Only a repository of the fetch's own is made so ({@link #own}): one a person or other builds share
 * would lose what they keep of when to ask again.
 */
final class FetchedRepository {

    /** What a {@code .headers} file says of the answer and not of the file it is the answer for. */
    private static final Set<String> OF_THE_ANSWER = Set.of("FILE-LAST_UPDATED", "date", "age", "expires");

    private FetchedRepository() {}

    /**
     * The local repository the fetch fills, as Maven's resolver has it (by {@code -Dmaven.repo.local} or
     * settings' {@code <localRepository>}), or {@code null} where it is the one Maven uses by default
     * ({@code ~/.m2/repository}), which is shared. Both are compared as they really are, links followed.
     */
    static Path own(MavenSession session) throws MavenExecutionException {
        return own(session.getRepositorySession().getLocalRepository().getBasedir().toPath(),
                Path.of(System.getProperty("user.home"), ".m2", "repository"));
    }

    private static final String RESERVATION = ".mojo-io-fetch";

    /** Reserve an empty repository before Maven reads models or resolves project dependencies. */
    static Path reserve(MavenSession session) throws MavenExecutionException {
        Path repository = own(session);
        if (repository == null || session.getRepositorySession().getLocalRepositoryManager()
                instanceof org.eclipse.aether.util.repository.ChainedLocalRepositoryManager) throw shared();
        try {
            Files.createDirectories(repository);
            try (var entries = Files.list(repository)) {
                if (entries.findAny().isPresent()) throw shared();
            }
            Files.createFile(repository.resolve(RESERVATION));
            return repository;
        } catch (java.nio.file.FileAlreadyExistsException taken) {
            throw shared();
        } catch (IOException e) {
            throw new MavenExecutionException("cannot reserve fetch repository " + repository, e);
        }
    }

    private static MavenExecutionException shared() {
        return new MavenExecutionException(new Resolution.Refused("shared-repository",
                "an online fetch needs a single empty local repository of its own. Name one with -Dmaven.repo.local.")
                .getMessage(), (java.io.File) null);
    }

    static void release(Path repository) throws MavenExecutionException {
        try {
            Files.delete(repository.resolve(RESERVATION));
        } catch (IOException e) {
            throw new MavenExecutionException("cannot release fetch repository " + repository, e);
        }
    }

    /** {@code repository}, really, or {@code null} where it really is {@code shared}. */
    static Path own(Path repository, Path shared) throws MavenExecutionException {
        Path real = real(repository);
        return real.equals(real(shared)) ? null : real;
    }

    /** Where {@code path} really is: its nearest part that is there with its links followed, and the rest. */
    private static Path real(Path path) throws MavenExecutionException {
        Path absolute = path.toAbsolutePath().normalize();
        Path there = absolute;
        while (there != null && !Files.exists(there)) {
            there = there.getParent();
        }
        if (there == null) {
            return absolute;
        }
        try {
            return there.toRealPath().resolve(there.relativize(absolute)).normalize();
        } catch (IOException e) {
            throw new MavenExecutionException("[mojo-io] where the local repository " + path + " is could not be read: "
                    + e.getMessage(), e);
        }
    }

    static void normalize(Path repository) {
        try {
            if (!Files.isDirectory(repository)) {
                throw new NoSuchFileException(repository.toString(), null, "no directory was left there");
            }
            normalizeDirectory(repository, repository);
        } catch (IOException e) {
            throw new UncheckedIOException("[mojo-io] the fetched repository " + repository + " could not be made "
                    + "the same each time: " + e.getMessage(), e);
        }
    }

    // A FUSE directory may return an entry again or skip a sibling when its entries
    // change during readdir. Close the listing before deleting or replacing anything.
    private static List<Path> children(Path dir) throws IOException {
        try (var paths = Files.list(dir)) {
            return paths.toList();
        }
    }

    private static void normalizeDirectory(Path repository, Path dir) throws IOException {
        for (Path child : children(dir)) {
            try {
                var attrs = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isDirectory()) {
                    if (child.equals(repository.resolve(".locks"))) {
                        delete(child);
                    } else {
                        normalizeDirectory(repository, child);
                    }
                } else if (attrs.isRegularFile()) {
                    normalizeFile(repository, child);
                }
            } catch (NoSuchFileException gone) {
                // A resolver removed this entry after it was listed.
            }
        }
        if (!dir.equals(repository)) {
            try {
                Files.deleteIfExists(dir);
            } catch (DirectoryNotEmptyException retained) {
                // The offline build still needs something in this directory.
            }
        }
    }

    private static void normalizeFile(Path repository, Path file) throws IOException {
        String name = file.getFileName().toString();
        Path relative = repository.relativize(file);
        try {
            if (name.endsWith(".lastUpdated") || name.equals("resolver-status.properties")
                    || (name.startsWith("maven-metadata-") && !name.startsWith("maven-metadata-local."))
                    || (relative.startsWith(".meta") && name.startsWith("prefixes-"))) {
                Files.deleteIfExists(file);
            } else if (name.equals("_remote.repositories")) {
                rewrite(file, lines -> lines.stream().filter(l -> !l.startsWith("#")).sorted().toList());
            } else if (name.endsWith(".headers") && relative.startsWith(Path.of(".cache", "tycho"))) {
                rewrite(file, lines -> lines.stream().filter(l -> !OF_THE_ANSWER.contains(key(l))).toList());
            }
        } catch (NoSuchFileException gone) {
            // removed while the repository was walked: nothing of it is left to make the same
        }
    }

    /** Deletes {@code dir} and all beneath it, following no link. */
    static void delete(Path dir) throws IOException {
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            for (Path child : children(dir)) {
                delete(child);
            }
        }
        Files.deleteIfExists(dir);
    }

    /** Writes {@code file} again, whole: beside it first, then moved over it, so no reader sees it half written. */
    private static void rewrite(Path file, Function<List<String>, List<String>> keep) throws IOException {
        String original = Files.readString(file, StandardCharsets.ISO_8859_1);
        String normalized = keep.apply(original.lines().toList()).stream()
                .map(l -> l + "\n").collect(Collectors.joining());
        if (original.equals(normalized)) {
            return;
        }
        Path written = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".mojo-io");
        try {
            Files.writeString(written, normalized, StandardCharsets.ISO_8859_1);
            Files.move(written, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(written);
        }
    }

    /** The key of a line of a properties file, as written: up to its first unescaped {@code =} or {@code :}. */
    private static String key(String line) {
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\') {
                i++;
            } else if (c == '=' || c == ':') {
                return line.substring(0, i).trim();
            }
        }
        return line.trim();
    }
}
