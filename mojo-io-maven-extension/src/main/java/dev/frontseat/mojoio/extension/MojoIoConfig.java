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
 *   <li>{@code mojoio.versions} (default unset): comma-separated {@code directory=version}: each project whose
 *       POM the directory holds (the deepest named, of these and {@code mojoio.released}) is set to that
 *       version, and every place of the reactor's POMs that names it at its present version, as Maven
 *       evaluates it there, says the new one ({@link VersionMapping}). A directory is read from the directory
 *       of the POM Maven is given, the reactor's root.</li>
 *   <li>{@code mojoio.released} (default unset): comma-separated {@code directory=version}: each project whose
 *       POM the directory holds does not move, and every place that names it at its present version says the
 *       version it was released at; it keeps its own version.</li>
 *   <li>{@code mojoio.versions.of} (default unset): comma-separated
 *       {@code groupId:artifactId:version=version}: what another reactor provides, which a place that names it
 *       at the first version names at the second.</li>
 *   <li>{@code mojoio.reactors} (default unset): comma-separated POMs, or directories holding one, of other
 *       reactors of the repository, read from the reactor's root as the directories are, and read as written
 *       beside this one before the build, so that the directories map what they provide too.</li>
 *   <li>{@code mojoio.defer} (default unset): comma-separated {@code groupId:artifactId:goal}, goals that need
 *       what the build is not given (a key). Given, even empty, the build stops each project before the first execution
 *       of one of them, of a goal whose effects cannot be recorded, or that reads what a project that stops has
 *       not made ({@link Stops}).</li>
 *   <li>{@code mojoio.continue} (default unset): {@code true} continues the reactor from what earlier builds
 *       recorded: each project's recorded executions are replayed, and its lifecycle runs from where it stopped
 *       ({@link Continuation}).</li>
 *   <li>{@code mojoio.deployed} (default unset): a directory the files Maven deploys in the session are copied
 *       to, with a report of them ({@link DeployedFiles}).</li>
 *   <li>{@code mojoio.incomplete} (default unset): where the executions whose state was recorded incomplete in
 *       the session are reported.</li>
 * </ul>
 */
public record MojoIoConfig(List<Path> describe, Resolve resolve, Set<String> only, String from, Set<String> omit,
                           Map<String, Path> artifacts, Path artifactExpect, String releaseVersion,
                           Set<String> releaseUnserved, Path releaseArtifact, Path releasePom,
                           Map<Path, String> versions, Map<Path, String> released, Map<String, String> versionsOf,
                           List<Path> reactors, Set<String> defer, boolean deferring, boolean continues,
                           Path deployed, Path incomplete) {

    /** Whether the session maps a release's versions ({@link VersionMapping}): told any mapping at all. */
    public boolean maps() {
        return !versions.isEmpty() || !released.isEmpty() || !versionsOf.isEmpty();
    }

    /** What a description resolves. */
    public enum Resolve { NONE, DEPENDENCIES, BUILD, DEPLOY }

    /** Whether {@code project}'s mojos should run (see {@code mojoio.only}). */
    public boolean runs(MavenProject project) {
        return only.isEmpty() || only.contains(project.getArtifactId())
                || only.contains(project.getGroupId() + ":" + project.getArtifactId());
    }

    /** Whether the build describes the reactor and builds nothing. */
    public boolean describes() {
        return !describe.isEmpty();
    }

    /** Whether an execution of {@code groupId:artifactId:goal} needs what the build is not given ({@code mojoio.defer}). */
    public boolean defers(String groupId, String artifactId, String goal) {
        return defer.contains(groupId + ":" + artifactId + ":" + goal);
    }

    /** Whether a project stops anywhere in this session ({@link Stops}): told what it defers, or continuing. */
    public boolean stops() {
        return deferring || continues;
    }

    /** Whether an execution of {@code groupId:artifactId:goal} is left out ({@code mojoio.omit}). */
    public boolean omits(String groupId, String artifactId, String goal) {
        return omit.contains(groupId + ":" + artifactId + ":" + goal);
    }

    public static MojoIoConfig from(MavenSession session) {
        Path base = session.getRequest().getBaseDirectory() == null ? Paths.get("")
                : Paths.get(session.getRequest().getBaseDirectory());
        java.io.File pom = session.getRequest().getPom();
        return from(session.getUserProperties(), session.getSystemProperties(), base,
                pom == null || pom.getAbsoluteFile().getParentFile() == null ? base
                        : pom.getAbsoluteFile().getParentFile().toPath());
    }

    static MojoIoConfig from(Properties user, Properties system, Path base) {
        return from(user, system, base, base);
    }

    /**
     * {@code reactor} is the directory of the POM Maven is given, the directories of a mapping are read from:
     * Maven 4's base directory is the root it finds above, not where it runs.
     */
    static MojoIoConfig from(Properties user, Properties system, Path base, Path reactor) {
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
                path(base, get(user, system, "mojoio.release.pom", null)),
                directories(reactor, "mojoio.versions", get(user, system, "mojoio.versions", "")),
                directories(reactor, "mojoio.released", get(user, system, "mojoio.released", "")),
                coordinates(get(user, system, "mojoio.versions.of", "")),
                list(get(user, system, "mojoio.reactors", "")).stream()
                        .map(f -> reactor.resolve(f).toAbsolutePath().normalize()).toList(),
                goals("mojoio.defer", get(user, system, "mojoio.defer", "")),
                raw(user, system, "mojoio.defer") != null,
                flag("mojoio.continue", raw(user, system, "mojoio.continue")),
                path(base, get(user, system, "mojoio.deployed", null)),
                path(base, get(user, system, "mojoio.incomplete", null)));
    }

    /** {@code directory=version}, comma-separated, each directory read from {@code base}. */
    static Map<Path, String> directories(Path base, String option, String list) {
        Map<Path, String> out = new LinkedHashMap<>();
        for (String entry : list(list)) {
            int at = entry.lastIndexOf('=');
            String version = at < 0 ? "" : entry.substring(at + 1).trim();
            if (at <= 0 || !version(version)) {
                throw new Resolution.Refused("unknown-option", option + " names a directory by what is no "
                        + "directory=version.");
            }
            Path directory = base.resolve(entry.substring(0, at).trim()).toAbsolutePath().normalize();
            String before = out.putIfAbsent(directory, version);
            if (before != null && !before.equals(version)) {
                throw new Resolution.Refused("unknown-option", option + " names one directory at two versions.");
            }
        }
        return out;
    }

    /** {@code groupId:artifactId:goal}, comma-separated. */
    private static Set<String> goals(String option, String list) {
        Set<String> out = new TreeSet<>();
        for (String entry : list(list)) {
            String[] parts = entry.split(":", -1);
            if (parts.length != 3 || Arrays.stream(parts).anyMatch(String::isBlank)) {
                throw new Resolution.Refused("unknown-option", option + " names a goal by what is no groupId:artifactId:goal.");
            }
            out.add(entry);
        }
        return out;
    }

    /**
     * A switch: set with no value ({@code -Dmojoio.continue}, which Maven 3.9 reads as {@code true} and Maven 4 as
     * nothing) or {@code true}; unset or {@code false}, off.
     */
    private static boolean flag(String option, String value) {
        if (value == null || value.trim().equalsIgnoreCase("false")) {
            return false;
        }
        if (!value.isBlank() && !value.trim().equalsIgnoreCase("true")) {
            throw new Resolution.Refused("unknown-option", option + " is true or false.");
        }
        return true;
    }

    /** {@code groupId:artifactId:version=version}, comma-separated, keyed by {@code groupId:artifactId:version}. */
    static Map<String, String> coordinates(String list) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String entry : list(list)) {
            int at = entry.lastIndexOf('=');
            String[] parts = at < 0 ? new String[0] : entry.substring(0, at).split(":", -1);
            String version = at < 0 ? "" : entry.substring(at + 1).trim();
            if (parts.length != 3 || Arrays.stream(parts).anyMatch(String::isBlank) || !version(version)) {
                throw new Resolution.Refused("unknown-option", "mojoio.versions.of names a coordinate by what is no "
                        + "groupId:artifactId:version=version.");
            }
            String key = parts[0].trim() + ":" + parts[1].trim() + ":" + parts[2].trim();
            String before = out.putIfAbsent(key, version);
            if (before != null && !before.equals(version)) {
                throw new Resolution.Refused("unknown-option", "mojoio.versions.of maps one coordinate to two versions.");
            }
        }
        return out;
    }

    /** A version a place may say literally: no expression, nothing that is no text of a version. */
    private static boolean version(String version) {
        return !version.isEmpty() && version.chars().noneMatch(c -> Character.isWhitespace(c) || "${}<>&\"'/".indexOf(c) >= 0);
    }

    private static Resolve resolve(String value) {
        if (value == null) {
            return Resolve.NONE;
        }
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "dependencies" -> Resolve.DEPENDENCIES;
            case "build" -> Resolve.BUILD;
            case "deploy" -> Resolve.DEPLOY;
            default -> throw new Resolution.Refused("unknown-option", "mojoio.resolve is dependencies, build or deploy.");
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

    private static String raw(Properties user, Properties system, String name) {
        String v = user.getProperty(name);
        return v != null ? v : system.getProperty(name);
    }

    private static String get(Properties user, Properties system, String name, String def) {
        String v = user.getProperty(name);
        if (v == null) {
            v = system.getProperty(name);
        }
        return v == null || v.isBlank() ? def : v.trim();
    }
}
