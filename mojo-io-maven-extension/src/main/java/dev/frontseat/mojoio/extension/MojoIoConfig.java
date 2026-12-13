package dev.frontseat.mojoio.extension;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Properties;
import org.apache.maven.execution.MavenSession;

/**
 * Settings, read from {@code -D} user properties first, then system properties.
 *
 * <ul>
 *   <li>{@code mojoio.enabled} (default {@code true}): master switch.</li>
 *   <li>{@code mojoio.state.enabled} (default {@code true}): record each execution's project-state
 *       changes in {@code target/mojo-io/state/} and replay them for executions that do not run.</li>
 *   <li>{@code mojoio.graph.output} (default unset): write the task graph to this file instead of
 *       running mojos (dry run). Several files, comma-separated, are each written the same graph, so a
 *       build system can hand each project of a reactor a file of its own.</li>
 *   <li>{@code mojoio.resolve} (default {@code false}): with the graph, resolve every artifact the build
 *       reads (each project's dependencies, each mojo's plugin, the test providers surefire and failsafe
 *       pick when tests run, the compiler's annotation processors) and list each in the graph with the
 *       repository it came from and its sha256; refuse by name a version that floats (a range,
 *       {@code LATEST} or {@code RELEASE}), a SNAPSHOT from outside the reactor and a plugin with no
 *       version, which no fetch can hold.</li>
 *   <li>{@code mojoio.graph.granularity} ({@code phase}, {@code stage} (default), {@code module}): how the
 *       graph groups a project's executions into tasks. {@code phase}: one task per lifecycle phase (with its
 *       hooks). {@code stage}: compile, test, package, verify. {@code module}: one task per project. Fewer,
 *       bigger tasks mean fewer Maven invocations for a build system; smaller ones mean finer caching.</li>
 *   <li>{@code mojoio.only} (default unset): comma-separated project ids ({@code groupId:artifactId} or
 *       {@code artifactId}). Other projects in the reactor replay their state but run no mojos, so
 *       {@code -pl app -am -Dmojoio.only=app} builds only {@code app} against its upstream modules'
 *       outputs (how a build system runs one task).</li>
 *   <li>{@code mojoio.idleExitCode} (default unset): a code from 2 to 255 Maven's command line exits with
 *       where the build passed and ran no test, as Maven ran it ({@link TestRuns}, {@link IdleExit}); a
 *       user or system property ({@code MAVEN_OPTS}) alike, refused in mvnd's daemon, anywhere else that
 *       embeds Maven, and where mojo-io is no core extension.</li>
 *   <li>{@code mojoio.release.version} (default unset): the version a release builds at. A project whose
 *       mojos run ({@code mojoio.only}) and whose own version is another is refused by name before anything
 *       runs ({@link ReleaseVersion}); {@code 0.0.0-dev}, what a build that is no release is given, checks
 *       nothing.</li>
 *   <li>{@code mojoio.release.unserved} (default unset): comma-separated project ids
 *       ({@code groupId:artifactId}) a build system does not release. Told a release's version, other than
 *       {@code 0.0.0-dev}, the build is refused by name before anything runs ({@link ReleaseFiles#unserved}).</li>
 *   <li>{@code mojoio.release.artifact} (default unset): where the main artifact of the one project whose
 *       mojos run ({@code mojoio.only}) is copied once the build has passed, by a name of the build system's
 *       own ({@link ReleaseFiles}).</li>
 *   <li>{@code mojoio.release.pom} (default unset): where that project's POM is written once the build has
 *       passed, as its file says it, with the version Maven built it at in place of what Maven's CI-friendly
 *       properties ({@code ${revision}}, {@code ${sha1}}, {@code ${changelist}}) say in its version and its
 *       parent's: the POM a repository is given beside its main artifact ({@link ReleaseFiles#pom}).</li>
 * </ul>
 */
public record MojoIoConfig(boolean enabled, boolean state, List<Path> graphOutputs, boolean resolve,
                           java.util.Set<String> only, Granularity granularity, String releaseVersion,
                           java.util.Set<String> releaseUnserved, Path releaseArtifact, Path releasePom) {

    /** How the task graph groups a project's executions into tasks. */
    public enum Granularity { PHASE, STAGE, MODULE }

    /** The first file the graph is written to, or {@code null} where no graph is asked for (a real build). */
    public Path graphOutput() {
        return graphOutputs.isEmpty() ? null : graphOutputs.get(0);
    }

    /** Whether {@code project}'s mojos should run (see {@code mojoio.only}). */
    public boolean runs(org.apache.maven.project.MavenProject project) {
        return only.isEmpty() || only.contains(project.getArtifactId())
                || only.contains(project.getGroupId() + ":" + project.getArtifactId());
    }

    public static MojoIoConfig from(MavenSession session) {
        Properties user = session.getUserProperties();
        Properties system = session.getSystemProperties();
        String graph = get(user, system, "mojoio.graph.output", null);
        Path base = session.getRequest().getBaseDirectory() == null ? Paths.get("")
                : Paths.get(session.getRequest().getBaseDirectory());
        return new MojoIoConfig(
                bool(user, system, "mojoio.enabled", true),
                bool(user, system, "mojoio.state.enabled", true),
                graph == null ? List.of() : java.util.Arrays.stream(graph.split("\\s*,\\s*"))
                        .filter(f -> !f.isBlank()).map(f -> base.resolve(f).toAbsolutePath().normalize()).toList(),
                bool(user, system, "mojoio.resolve", false),
                java.util.Set.of(get(user, system, "mojoio.only", "").split("\\s*,\\s*")).stream()
                        .filter(x -> !x.isBlank()).collect(java.util.stream.Collectors.toUnmodifiableSet()),
                Granularity.valueOf(get(user, system, "mojoio.graph.granularity", "stage").toUpperCase(java.util.Locale.ROOT)),
                get(user, system, "mojoio.release.version", null),
                ids(get(user, system, "mojoio.release.unserved", "")),
                path(base, get(user, system, "mojoio.release.artifact", null)),
                path(base, get(user, system, "mojoio.release.pom", null)));
    }

    private static java.util.Set<String> ids(String list) {
        return java.util.Arrays.stream(list.split("\\s*,\\s*")).filter(x -> !x.isBlank())
                .collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
    }

    private static Path path(Path base, String file) {
        return file == null ? null : base.resolve(file).toAbsolutePath().normalize();
    }

    private static String get(Properties user, Properties system, String name, String def) {
        String v = user.getProperty(name);
        if (v == null) {
            v = system.getProperty(name);
        }
        return v == null || v.isBlank() ? def : v.trim();
    }

    private static boolean bool(Properties user, Properties system, String name, boolean def) {
        return Boolean.parseBoolean(get(user, system, name, Boolean.toString(def)));
    }
}
