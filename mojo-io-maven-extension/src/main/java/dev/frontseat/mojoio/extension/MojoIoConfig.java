package dev.frontseat.mojoio.extension;

import dev.frontseat.mojoio.spec.ModelFormat;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.project.MavenProject;

/**
 * Settings, read from {@code -D} user properties first, then system properties.
 *
 * <ul>
 *   <li>{@code mojoio.describe} (default unset): with {@code -b mojoio-describe}, write the reactor's model
 *       ({@value ModelFormat#FORMAT}) to this file and build nothing ({@link Describe}). Several files,
 *       comma-separated, are each written the same model, so a tool can hand each project of a reactor a file
 *       of its own.</li>
 *   <li>{@code mojoio.resolve} (default unset), with {@code mojoio.describe}: {@code dependencies} resolves
 *       each project's own dependencies, from its model alone, and lists them in the model ({@code resolved});
 *       {@code build} resolves, besides, every artifact an offline build up to {@code verify} reads: each
 *       external build plugin bound up to {@code verify}, what a project adds to a reactor plugin, the
 *       compiler's annotation processors, the providers Surefire and Failsafe pick, and what Tycho reads of
 *       p2. Either refuses by name a version that floats (a range, {@code LATEST} or {@code RELEASE}), a
 *       SNAPSHOT from outside the reactor and a plugin with no version, which no fetch can hold.</li>
 *   <li>{@code mojoio.only} (default unset): comma-separated project ids ({@code groupId:artifactId} or
 *       {@code artifactId}). Other projects in the reactor replay their state but run no mojos, so
 *       {@code -pl app -am -Dmojoio.only=app} builds only {@code app} against its upstream projects'
 *       outputs.</li>
 *   <li>{@code mojoio.from} (default unset): a phase of the default lifecycle. Of the projects
 *       {@code mojoio.only} selects, executions bound before it are not run: their recorded state is
 *       replayed, as an earlier run of the project left it.</li>
 *   <li>{@code mojoio.omit} (default unset): comma-separated {@code groupId:artifactId:goal}; executions of
 *       those goals are not run (a build that runs no test leaves out the goals that run them).</li>
 *   <li>{@code mojoio.artifacts} (default unset): comma-separated
 *       {@code groupId:artifactId:version[:extension[:classifier]]=path}: built reactor artifacts by path,
 *       which Maven is answered with ({@link HandedArtifacts}) where its reactor has none, as for a plugin the
 *       reactor builds and an earlier run packaged. Each path must exist.</li>
 *   <li>{@code mojoio.artifact.expect} (default unset): where a tool expects the main artifact of the one
 *       project whose mojos run; once the build has passed, mojo-io says by name where Maven made it
 *       elsewhere, and fails nothing.</li>
 *   <li>{@code mojoio.testReport} (default unset): where the run's test report is written
 *       ({@link TestReport}).</li>
 *   <li>{@code mojoio.release.version} (default unset): the version a release builds at. A project whose
 *       mojos run ({@code mojoio.only}) and whose own version is another is refused by name before anything
 *       runs ({@link ReleaseVersion}); {@code 0.0.0-dev}, what a build that is no release is given, checks
 *       nothing.</li>
 *   <li>{@code mojoio.release.unserved} (default unset): comma-separated project ids
 *       ({@code groupId:artifactId}) a tool does not release. Told a release's version, other than
 *       {@code 0.0.0-dev}, the build is refused by name before anything runs ({@link ReleaseFiles#unserved}).</li>
 *   <li>{@code mojoio.release.artifact} (default unset): where the main artifact of the one project whose
 *       mojos run is copied once the build has passed ({@link ReleaseFiles}); refused by name where Maven made
 *       no main artifact file.</li>
 *   <li>{@code mojoio.release.pom} (default unset): where that project's POM is written once the build has
 *       passed, with the version Maven built it at in place of what Maven's CI-friendly properties say
 *       ({@link ReleaseFiles#pom}).</li>
 * </ul>
 */
public record MojoIoConfig(List<Path> describe, Resolve resolve, Set<String> only, String from, Set<String> omit,
                           Map<String, Path> artifacts, Path artifactExpect, String releaseVersion,
                           Set<String> releaseUnserved, Path releaseArtifact, Path releasePom) {

    /** What a description resolves. */
    public enum Resolve { NONE, DEPENDENCIES, BUILD }

    /** Whether {@code project}'s mojos should run (see {@code mojoio.only}). */
    public boolean runs(MavenProject project) {
        return only.isEmpty() || only.contains(project.getArtifactId())
                || only.contains(project.getGroupId() + ":" + project.getArtifactId());
    }

    /** Whether the build describes the reactor and builds nothing. */
    public boolean describes() {
        return !describe.isEmpty();
    }

    /** Whether an execution of {@code groupId:artifactId:goal} is left out ({@code mojoio.omit}). */
    public boolean omits(String groupId, String artifactId, String goal) {
        return omit.contains(groupId + ":" + artifactId + ":" + goal);
    }

    public static MojoIoConfig from(MavenSession session) {
        return from(session.getUserProperties(), session.getSystemProperties(),
                session.getRequest().getBaseDirectory() == null ? Paths.get("")
                        : Paths.get(session.getRequest().getBaseDirectory()));
    }

    static MojoIoConfig from(Properties user, Properties system, Path base) {
        return new MojoIoConfig(
                list(get(user, system, "mojoio.describe", "")).stream()
                        .map(f -> base.resolve(f).toAbsolutePath().normalize()).toList(),
                resolve(get(user, system, "mojoio.resolve", null)),
                new TreeSet<>(list(get(user, system, "mojoio.only", ""))),
                get(user, system, "mojoio.from", null),
                new TreeSet<>(list(get(user, system, "mojoio.omit", ""))),
                artifacts(base, get(user, system, "mojoio.artifacts", "")),
                path(base, get(user, system, "mojoio.artifact.expect", null)),
                get(user, system, "mojoio.release.version", null),
                new TreeSet<>(list(get(user, system, "mojoio.release.unserved", ""))),
                path(base, get(user, system, "mojoio.release.artifact", null)),
                path(base, get(user, system, "mojoio.release.pom", null)));
    }

    private static Resolve resolve(String value) {
        if (value == null) {
            return Resolve.NONE;
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "dependencies" -> Resolve.DEPENDENCIES;
            case "build" -> Resolve.BUILD;
            default -> throw new Resolution.Refused("unknown-option", "mojoio.resolve is dependencies or build.");
        };
    }

    /**
     * {@code coordinate=path}, comma-separated, keyed by the coordinate as {@link HandedArtifacts} matches it:
     * the extension {@code jar} and the classifier empty where none is written.
     */
    static Map<String, Path> artifacts(Path base, String list) {
        Map<String, Path> out = new LinkedHashMap<>();
        for (String entry : list(list)) {
            int at = entry.indexOf('=');
            String[] parts = at < 0 ? new String[0] : entry.substring(0, at).split(":", -1);
            if (parts.length < 3 || parts.length > 5 || Arrays.stream(parts).anyMatch(String::isBlank)
                    || at == entry.length() - 1) {
                throw new Resolution.Refused("unknown-option", "mojoio.artifacts names an artifact by what is no "
                        + "groupId:artifactId:version[:extension[:classifier]]=path.");
            }
            String extension = parts.length > 3 ? parts[3] : "jar";
            String classifier = parts.length > 4 ? parts[4] : "";
            out.put(HandedArtifacts.key(parts[0], parts[1], extension, classifier, parts[2]),
                    base.resolve(entry.substring(at + 1).trim()).toAbsolutePath().normalize());
        }
        return out;
    }

    private static List<String> list(String value) {
        return Arrays.stream(value.split("\\s*,\\s*")).map(String::trim).filter(x -> !x.isBlank())
                .collect(Collectors.toList());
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
}
