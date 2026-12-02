package dev.frontseat.mojoio.extension;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
 *   <li>a {@code .headers} file of Tycho's HTTP cache ({@code .cache/tycho}) keeps the response Tycho
 *       reads offline (its code, its last modification, its tag, where it was moved), without when it
 *       was fetched ({@code FILE-LAST_UPDATED}) and what is said of the answer rather than of the file:
 *       its date, its age, when it expires, a cookie and the caches it went through.</li>
 * </ul>
 */
final class FetchedRepository {

    /** What a {@code .headers} file says of the answer and not of the file it is the answer for. */
    private static final Set<String> OF_THE_ANSWER = Set.of("FILE-LAST_UPDATED", "date", "age", "expires",
            "set-cookie", "via", "x-cache", "x-cache-hits", "x-served-by", "x-timer", "cf-ray", "cf-cache-status");

    private FetchedRepository() {}

    static void normalize(Path repository) {
        if (!Files.isDirectory(repository)) {
            return;
        }
        try (Stream<Path> files = Files.walk(repository)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                if (name.endsWith(".lastUpdated") || name.equals("resolver-status.properties")) {
                    Files.delete(file);
                } else if (name.equals("_remote.repositories")) {
                    rewrite(file, lines -> lines.stream().filter(l -> !l.startsWith("#")).sorted().toList());
                } else if (name.endsWith(".headers") && repository.relativize(file).startsWith(Path.of(".cache", "tycho"))) {
                    rewrite(file, lines -> lines.stream().filter(l -> !OF_THE_ANSWER.contains(key(l))).toList());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("[mojo-io] the fetched repository " + repository + " could not be made "
                    + "the same each time: " + e.getMessage(), e);
        }
    }

    private static void rewrite(Path file, java.util.function.Function<List<String>, List<String>> keep) throws IOException {
        List<String> kept = keep.apply(Files.readAllLines(file, StandardCharsets.ISO_8859_1));
        Files.writeString(file, kept.stream().map(l -> l + "\n").collect(Collectors.joining()), StandardCharsets.ISO_8859_1);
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
