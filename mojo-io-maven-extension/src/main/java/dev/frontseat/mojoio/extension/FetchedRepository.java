package dev.frontseat.mojoio.extension;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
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
            Files.walkFileTree(repository, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (dir.equals(repository.resolve(".locks"))) {
                        delete(dir);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException e) throws IOException {
                    if (e != null && !(e instanceof NoSuchFileException)) {
                        throw e;
                    }
                    if (!dir.equals(repository)) {
                        try (java.util.stream.Stream<Path> left = Files.list(dir)) {
                            if (left.findAny().isEmpty()) {
                                Files.deleteIfExists(dir);
                            }
                        } catch (NoSuchFileException gone) {
                            // removed while the repository was walked
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (attrs.isRegularFile()) {
                        normalizeFile(repository, file);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) throws IOException {
                    if (e instanceof NoSuchFileException) {
                        return FileVisitResult.CONTINUE;
                    }
                    throw e;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("[mojo-io] the fetched repository " + repository + " could not be made "
                    + "the same each time: " + e.getMessage(), e);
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
    private static void delete(Path dir) throws IOException {
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                Files.deleteIfExists(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** Writes {@code file} again, whole: beside it first, then moved over it, so no reader sees it half written. */
    private static void rewrite(Path file, Function<List<String>, List<String>> keep) throws IOException {
        List<String> kept = keep.apply(Files.readAllLines(file, StandardCharsets.ISO_8859_1));
        Path written = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".mojo-io");
        try {
            Files.writeString(written, kept.stream().map(l -> l + "\n").collect(Collectors.joining()),
                    StandardCharsets.ISO_8859_1);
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
