package dev.frontseat.mojoio.extension;

import dev.frontseat.mojoio.spec.StateChange;
import dev.frontseat.mojoio.spec.StateFile;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.apache.maven.project.MavenProject;

/**
 * The files a project's recorded state names (its main artifact, what it attached, the POM a mojo set), each by
 * its SHA-256, as a build that stops left them ({@code <build directory>/mojo-io/retained}). A session that
 * continues the project replays the state that names them, and holds each to the hash recorded before anything
 * runs: what a later session publishes is made of what the build made, or nothing is.
 *
 * <p>The format is UTF-8 text, a line {@value #HEADER}, then one line a file: its SHA-256 in lowercase hex, a
 * space, and its path as the state names it ({@code @@BASEDIR@@} and the other tokens of {@link PathNormalizer}).
 * A directory is no file and is not held (a main artifact that is the classes' directory), but must be there. What
 * an execution that runs again in the continuation reads besides (the classes a re-run jar packs) is not held.
 */
final class Retained {

    static final String FILE = "mojo-io/retained";
    static final String HEADER = "mojo-io-retained 1";

    private static final Set<String> FILES = Set.of(ProjectState.ARTIFACT_FILE, ProjectState.ATTACHED_ARTIFACT,
            ProjectState.POM_FILE, ProjectState.ORIGINAL_MODEL);

    private Retained() {}

    static Path file(MavenProject project) {
        return Path.of(project.getBuild().getDirectory()).resolve(FILE);
    }

    /** Each file the complete state recorded of {@code project} names, as it names it. */
    private static Set<String> named(Map<String, StateFile> recorded) {
        Set<String> named = new java.util.TreeSet<>();
        for (StateFile state : recorded.values()) {
            if (state == null || !state.complete()) {
                continue;
            }
            for (StateChange change : state.changes()) {
                if (FILES.contains(change.kind()) && change.value() != null) {
                    named.add(change.value());
                }
            }
        }
        return named;
    }

    /** Writes what {@code project}'s state names, each file by what it holds now. */
    static void write(MavenProject project, PathNormalizer normalizer) {
        StringBuilder text = new StringBuilder(HEADER).append('\n');
        for (String path : named(StateFiles.recorded(project))) {
            Path file = Path.of(normalizer.denormalize(path));
            if (Files.isRegularFile(file)) {
                text.append(sha256(file)).append(' ').append(path).append('\n');
            }
        }
        Path to = file(project);
        try {
            Files.createDirectories(to.getParent());
            Path tmp = to.resolveSibling(to.getFileName() + ".tmp");
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            Files.move(tmp, to, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Refused by name, before anything runs: a state file of {@code project} that cannot be read or is incomplete,
     * a file its state names that the build recorded no hash of, and one that is not there or holds other bytes
     * than the build left.
     */
    static void check(MavenProject project, PathNormalizer normalizer) {
        Map<String, StateFile> recorded = StateFiles.recorded(project);
        if (recorded.isEmpty()) {
            return;
        }
        String id = project.getGroupId() + ":" + project.getArtifactId();
        for (Map.Entry<String, StateFile> e : recorded.entrySet()) {
            if (e.getValue() == null) {
                throw new Resolution.Refused("state-unreadable", "the state file " + e.getKey() + " of " + id
                        + " cannot be read: what the build recorded is not known.");
            }
            if (!e.getValue().complete()) {
                throw new Resolution.Refused("incomplete-state", "the state " + e.getValue().execution() + " of "
                        + id + " is incomplete (" + e.getValue().incompleteReason() + "): the result of the build "
                        + "it was recorded in is no result to continue from; continue from the one before it.");
            }
        }
        Map<String, String> hashes = read(project, id);
        List<String> wrong = new ArrayList<>();
        for (String path : named(recorded)) {
            Path file = Path.of(normalizer.denormalize(path));
            String hash = hashes.get(path);
            if (hash == null) {
                if (Files.isRegularFile(file)) {
                    wrong.add(path + " (the build recorded no hash of it)");
                } else if (!Files.isDirectory(file)) {
                    wrong.add(path + " (not there)");
                }
            } else if (!Files.isRegularFile(file)) {
                wrong.add(path + " (not there)");
            } else if (!hash.equals(sha256(file))) {
                wrong.add(path + " (other bytes than the build left)");
            }
        }
        if (!wrong.isEmpty()) {
            throw new Resolution.Refused("retained-file", "what the build of " + id + " left is not what it made: "
                    + String.join(", ", wrong) + ".");
        }
    }

    /**
     * Whether what {@code project} hands what reads it is not what its build left: a file the build hashed holds
     * other bytes or is gone, its main artifact or an attachment the build recorded is now another file, or the build
     * recorded no hashes of it at all (it was not built, and runs whole here). {@code built} is the state the build
     * recorded, as read before the session ran anything of the project.
     */
    static boolean changed(MavenProject project, PathNormalizer normalizer, Map<String, StateFile> built) {
        if (!Files.exists(file(project))) {
            return true;
        }
        Map<String, String> hashes = read(project, project.getGroupId() + ":" + project.getArtifactId());
        for (Map.Entry<String, String> e : hashes.entrySet()) {
            Path file = Path.of(normalizer.denormalize(e.getKey()));
            if (!Files.isRegularFile(file) || !e.getValue().equals(sha256(file))) {
                return true;
            }
        }
        java.util.Set<Path> held = new java.util.HashSet<>();
        hashes.keySet().forEach(path -> held.add(Path.of(normalizer.denormalize(path)).toAbsolutePath().normalize()));
        java.io.File main = project.getArtifact() == null ? null : project.getArtifact().getFile();
        if (main != null && main.isFile() && !held.contains(main.toPath().toAbsolutePath().normalize())) {
            return true;
        }
        java.util.Set<String> recorded = new java.util.HashSet<>();
        for (StateFile state : built.values()) {
            if (state != null) {
                for (StateChange c : state.changes()) {
                    if (ProjectState.ATTACHED_ARTIFACT.equals(c.kind())) {
                        Map<String, String> facts = ProjectState.facts(c.name());
                        recorded.add(ProjectState.attachmentId(facts.get("type"), facts.get("classifier")));
                    }
                }
            }
        }
        for (org.apache.maven.artifact.Artifact a : project.getAttachedArtifacts()) {
            if (recorded.contains(ProjectState.attachmentId(a.getType(), a.getClassifier())) && a.getFile() != null
                    && !held.contains(a.getFile().toPath().toAbsolutePath().normalize())) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, String> read(MavenProject project, String id) {
        Path file = file(project);
        List<String> lines;
        try {
            lines = Files.exists(file) ? Files.readAllLines(file, StandardCharsets.UTF_8) : List.of();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        if (lines.isEmpty() || !HEADER.equals(lines.get(0))) {
            throw new Resolution.Refused("retained-file", "the build of " + id + " recorded no hash of the files its "
                    + "state names (" + file + "): it was not built to be continued.");
        }
        Map<String, String> hashes = new TreeMap<>();
        for (String line : lines.subList(1, lines.size())) {
            int at = line.indexOf(' ');
            if (at != 64) {
                throw new Resolution.Refused("retained-file", "the record of what the build of " + id + " left ("
                        + file + ") cannot be read.");
            }
            hashes.put(line.substring(at + 1), line.substring(0, at));
        }
        return hashes;
    }

    static String sha256(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
                digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
