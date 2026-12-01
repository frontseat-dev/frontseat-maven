package dev.frontseat.mojoio.extension;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Properties;
import org.apache.maven.execution.MavenSession;

/**
 * Settings, read from {@code -D} user properties first, then system properties. The three features are
 * independent, so a tool can use exactly the parts it needs.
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
 *   <li>{@code mojoio.cache.enabled} (default {@code true}): the built-in local cache.</li>
 *   <li>{@code mojoio.cache.dir} (default {@code ~/.m2/mojo-io-cache}),
 *       {@code mojoio.cache.read} / {@code mojoio.cache.write} (default {@code true}).</li>
 *   <li>{@code mojoio.audit} ({@code off} (default), {@code warn}, {@code fail}): observe the files
 *       every mojo reads and writes and the processes it starts, and report what its declaration does not
 *       cover (see Audit). Turns the cache off.</li>
 *   <li>{@code mojoio.strict} ({@code off}, {@code warn} (default), {@code fail}): report files a declared
 *       mojo writes outside its declared outputs; such executions are never stored, and {@code fail}
 *       fails the build.</li>
 *   <li>{@code mojoio.strict.cleanOutputs} (default {@code false}): delete declared outputs before a
 *       declared mojo runs, so leftovers (e.g. classes of deleted sources) never reach an entry.</li>
 *   <li>{@code mojoio.only} (default unset): comma-separated project ids ({@code groupId:artifactId} or
 *       {@code artifactId}). Other projects in the reactor replay their state but run no mojos, so
 *       {@code -pl app -am -Dmojoio.only=app} builds only {@code app} against its upstream modules'
 *       restored outputs (how an external build system runs one task).</li>
 *   <li>{@code mojoio.prerequisites} (default {@code true}): when a goal such as
 *       {@code surefire:test} is invoked directly, first run (or restore) the lifecycle it depends on.</li>
 * </ul>
 */
public record MojoIoConfig(boolean enabled, boolean state, List<Path> graphOutputs, boolean resolve, boolean cache, Path cacheDir,
                           boolean read, boolean write, boolean prerequisites, Strict strict, boolean cleanOutputs,
                           java.util.Set<String> only, Granularity granularity) {

    public enum Strict { OFF, WARN, FAIL }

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
        String dir = get(user, system, "mojoio.cache.dir",
                Paths.get(System.getProperty("user.home"), ".m2", "mojo-io-cache").toString());
        String graph = get(user, system, "mojoio.graph.output", null);
        Path base = session.getRequest().getBaseDirectory() == null ? Paths.get("")
                : Paths.get(session.getRequest().getBaseDirectory());
        return new MojoIoConfig(
                bool(user, system, "mojoio.enabled", true),
                bool(user, system, "mojoio.state.enabled", true),
                graph == null ? List.of() : java.util.Arrays.stream(graph.split("\\s*,\\s*"))
                        .filter(f -> !f.isBlank()).map(f -> base.resolve(f).toAbsolutePath().normalize()).toList(),
                bool(user, system, "mojoio.resolve", false),
                // An audit runs every mojo, to observe it.
                bool(user, system, "mojoio.cache.enabled", true) && Audit.mode(session) == Audit.Mode.OFF,
                Paths.get(dir).toAbsolutePath().normalize(),
                bool(user, system, "mojoio.cache.read", true),
                bool(user, system, "mojoio.cache.write", true),
                bool(user, system, "mojoio.prerequisites", true),
                Strict.valueOf(get(user, system, "mojoio.strict", "warn").toUpperCase(java.util.Locale.ROOT)),
                bool(user, system, "mojoio.strict.cleanOutputs", false),
                java.util.Set.of(get(user, system, "mojoio.only", "").split("\\s*,\\s*")).stream()
                        .filter(x -> !x.isBlank()).collect(java.util.stream.Collectors.toUnmodifiableSet()),
                Granularity.valueOf(get(user, system, "mojoio.graph.granularity", "stage").toUpperCase(java.util.Locale.ROOT)));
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
