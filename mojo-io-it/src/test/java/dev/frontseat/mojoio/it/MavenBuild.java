package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Forks a real {@code mvn} (the one running this build) on a copy of a sample project, with the
 * freshly built extension loaded through {@code -Dmaven.ext.class.path}, the same core-extension
 * realm {@code .mvn/extensions.xml} uses.
 */
final class MavenBuild {

    private final Path projectDir;
    /** A local repository of the build's own, else the shared one. */
    private final Path localRepository;
    /** Read-only repositories after it, the shared one last. */
    private final List<Path> tail;
    /** Variables of the environment Maven is run with, besides this one's. */
    private final java.util.Map<String, String> environment;

    private MavenBuild(Path projectDir) {
        this(projectDir, null, List.of(), java.util.Map.of());
    }

    private MavenBuild(Path projectDir, Path localRepository, List<Path> tail, java.util.Map<String, String> environment) {
        this.projectDir = projectDir;
        this.localRepository = localRepository;
        this.tail = tail;
        this.environment = environment;
    }

    /** Copies {@code src/it/projects/<name>} to {@code target/it/<testName>/<checkout>}. */
    static MavenBuild checkout(String project, String testName, String checkout) {
        Path source = Path.of(System.getProperty("mojoio.it.projects")).resolve(project);
        Path target = Path.of(System.getProperty("mojoio.it.work")).resolve(testName).resolve(checkout);
        copyTree(source, target, false);
        return new MavenBuild(target);
    }

    /** An empty {@code target/it/<testName>/<name>}, e.g. for a build system's cache. */
    static Path emptyDir(String testName, String name) {
        Path dir = Path.of(System.getProperty("mojoio.it.work")).resolve(testName).resolve(name);
        deleteTree(dir);
        return dir;
    }

    /**
     * The Maven to fork: {@code -Dmojoio.it.maven.home=...} (e.g. a Maven 4 install), else the
     * Maven running this build.
     */
    static Path mavenHome() {
        String override = System.getProperty("mojoio.it.maven.home");
        return Path.of(override != null && !override.isBlank() ? override : System.getProperty("maven.home"));
    }

    /** {@code bin/mvnd} when the forked Maven home is a Maven Daemon distribution, else {@code bin/mvn}. */
    static Path executable() {
        Path mvnd = mavenHome().resolve("bin").resolve("mvnd");
        Path mvn = mavenHome().resolve("bin").resolve("mvn");
        if (!Files.isRegularFile(mvnd) && !Files.isRegularFile(mvn)) {
            throw new IllegalStateException("neither bin/mvnd nor bin/mvn in " + mavenHome()
                    + " (set -Dmojoio.it.maven.home to a Maven or Maven Daemon installation)");
        }
        return Files.isRegularFile(mvnd) ? mvnd : mvn;
    }

    /** Whether the ITs run through the Maven Daemon (one long-lived, parallel JVM for all builds). */
    static boolean daemon() {
        return executable().getFileName().toString().equals("mvnd");
    }

    Path dir() {
        return projectDir;
    }

    /** The same Maven, run in {@code dir} instead (a build system's sandbox). */
    MavenBuild at(Path dir) {
        return new MavenBuild(dir, localRepository, tail, environment);
    }

    /**
     * The same build, installing into a local repository of its own and reading, after it, {@code tail} and
     * then the shared one ({@code maven.repo.local.tail}), so that nothing it installs reaches the shared one.
     */
    MavenBuild installingInto(Path localRepository, Path... tail) {
        return new MavenBuild(projectDir, localRepository, List.of(tail), environment);
    }

    /** The same build, run with {@code variables} in its environment besides this one's. */
    MavenBuild withEnvironment(java.util.Map<String, String> variables) {
        java.util.Map<String, String> all = new java.util.HashMap<>(environment);
        all.putAll(variables);
        return new MavenBuild(projectDir, localRepository, tail, java.util.Map.copyOf(all));
    }

    Result run(String... goals) {
        Result result = runAllowingFailure(goals);
        if (result.exitCode() != 0) {
            fail("Maven failed (" + result.exitCode() + "): " + String.join(" ", goals) + "\n" + result.log());
        }
        return result;
    }

    /** Copies every {@code target/} directory of {@code modules} from another checkout into this one. */
    void copyTargetsFrom(MavenBuild other, String... modules) {
        for (String module : modules) {
            copyTree(other.dir().resolve(module).resolve("target"), dir().resolve(module).resolve("target"), true);
        }
    }

    Result runAllowingFailure(String... goals) {
        List<String> cmd = new ArrayList<>();
        cmd.add(executable().toString());
        cmd.add("-B");
        cmd.add("-V"); // print the Maven version, so logs show which Maven line was exercised
        cmd.add("-Dmaven.ext.class.path=" + System.getProperty("mojoio.ext.classpath"));
        if (daemon()) {
            // A daemon keeps the model of every release version it read, by its coordinates alone, from one
            // build to the next: a build system's sandbox of the same reactor elsewhere would be given the
            // checkout's parent, and refused it as the wrong local POM.
            cmd.add("-Dmvnd.noModelCache=true");
        }
        String localRepo = System.getProperty("mojoio.it.localRepo");
        if (localRepository != null) {
            List<String> chain = new ArrayList<>();
            tail.forEach(t -> chain.add(t.toString()));
            if (localRepo != null && !localRepo.isBlank()) {
                chain.add(localRepo);
            }
            cmd.add("-Dmaven.repo.local=" + localRepository);
            if (!chain.isEmpty()) {
                cmd.add("-Dmaven.repo.local.tail=" + String.join(",", chain));
            }
        } else if (localRepo != null && !localRepo.isBlank()) {
            cmd.add("-Dmaven.repo.local=" + localRepo);
        }
        cmd.addAll(List.of(goals));
        try {
            Path log = Files.createTempFile(projectDir.getParent(), "build-", ".log");
            ProcessBuilder builder = new ProcessBuilder(cmd);
            builder.environment().putAll(environment);
            Process process = builder
                    .directory(projectDir.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
            if (!process.waitFor(10, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                fail("Maven timed out: " + cmd);
            }
            String output = Files.readString(log, StandardCharsets.UTF_8);
            String expected = System.getProperty("mojoio.it.expectMavenVersion");
            if (expected != null && !expected.isBlank() && !output.contains("Apache Maven " + expected)) {
                fail("Expected to fork Maven " + expected + " but got:\n"
                        + output.lines().filter(l -> l.startsWith("Apache Maven")).findFirst().orElse(output));
            }
            return new Result(process.exitValue(), output);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    record Result(int exitCode, String log) {}

    private static void copyTree(Path source, Path target, boolean includeTarget) {
        deleteTree(target);
        try (Stream<Path> files = Files.walk(source)) {
            for (Path p : (Iterable<Path>) files::iterator) {
                Path rel = source.relativize(p);
                if (!includeTarget && (rel.toString().equals("target") || rel.toString().contains("/target")
                        || rel.toString().startsWith("target/"))) {
                    continue;
                }
                Path dest = target.resolve(rel.toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(dest);
                } else {
                    Files.copy(p, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void deleteTree(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> files = Files.walk(dir)) {
            for (Path p : files.sorted((a, b) -> b.compareTo(a)).toList()) {
                Files.delete(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** An empty repository of a fetch's own, beside the checkout. */
    Path emptyRepository() {
        Path repository = dir().resolveSibling(dir().getFileName() + "-repository");
        deleteTree(repository);
        return repository;
    }
}
