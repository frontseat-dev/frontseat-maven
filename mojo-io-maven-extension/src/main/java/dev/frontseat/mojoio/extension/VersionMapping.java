package dev.frontseat.mojoio.extension;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.maven.artifact.ArtifactUtils;
import org.apache.maven.model.BuildBase;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.ModelBase;
import org.apache.maven.model.Plugin;
import org.apache.maven.project.MavenProject;

/**
 * A release's versions, mapped before Maven reads the reactor, so that no source is rewritten: each place of a
 * POM where a coordinate's version is written (the project's own, its parent, dependencies, managed
 * dependencies and imports, plugins, managed plugins, plugins' dependencies, build extensions, and the same in
 * each profile) whose group and artifact are a mapped project's, and whose version, as Maven evaluates it
 * there, is that project's present version, says the project's new version, literally. Properties are never
 * changed; every other place is left as it is written. A project that does not move, or that no unit owns, keeps
 * its own version, written where it inherited one its parent no longer has.
 *
 * <p>The places are decided once, before the build reads the reactor ({@link #learn}), from the reactor as
 * Maven reads it as written; the build applies them as it reads each POM ({@link MappedPoms} on Maven 3.9,
 * {@link MappedModels} on Maven 4), and the same places of the POM's text are written to a file of the
 * session's own, outside the project ({@link #write}), which is what Maven installs and deploys.
 *
 * <p>What a session maps is held here while it runs ({@link #current}): Maven reads a POM through one
 * component for every session, and runs one session at a time in a process (the Maven Daemon too).
 */
final class VersionMapping {

    /** Where in a POM a coordinate's version is written. */
    enum Kind { OWN, PARENT, DEPENDENCY, MANAGED, PLUGIN, MANAGED_PLUGIN, EXTENSION }

    /**
     * A place of a POM and the version it is mapped to: of the project ({@code profile} -1) or of the profile at
     * that index; the coordinate at {@code index} of its list; a plugin's dependency at {@code dependency}, else
     * -1. {@code groupId} and {@code artifactId} are as the POM writes them (a plugin may write no group), so
     * that the place is found as it was decided. What stands in the POM's text from {@code start} to
     * {@code end} becomes {@code text}: the version's text, or a version element the POM writes empty or not at
     * all.
     */
    record Place(int profile, Kind kind, int index, int dependency, String groupId, String artifactId,
                 String version, int start, int end, String text) {

        String where() {
            String what = switch (kind) {
                case OWN -> "its own version";
                case PARENT -> "its parent";
                case DEPENDENCY -> "dependency " + index;
                case MANAGED -> "managed dependency " + index;
                case PLUGIN -> "plugin " + index + (dependency < 0 ? "" : ", its dependency " + dependency);
                case MANAGED_PLUGIN -> "managed plugin " + index + (dependency < 0 ? "" : ", its dependency " + dependency);
                case EXTENSION -> "extension " + index;
            };
            return profile < 0 ? what : what + " of profile " + profile;
        }
    }

    /**
     * A project as Maven read it as written: where its POM is, its coordinate, the properties Maven merged for
     * it (its parents', its own, and those of the profiles active, as Maven merges them), and which of its own
     * POM's profiles are active, by id.
     */
    record Project(Path pom, String groupId, String artifactId, String version, String parentGroupId,
                   String parentArtifactId, String parentVersion, Properties properties, Set<String> active,
                   Map<String, Set<String>> lineageActive) {

        Project(Path pom, String groupId, String artifactId, String version, String parentGroupId,
                String parentArtifactId, String parentVersion, Properties properties, Set<String> active) {
            this(pom, groupId, artifactId, version, parentGroupId, parentArtifactId, parentVersion, properties, active,
                    Map.of());
        }
    }

    /**
     * What Maven makes of texts of a project's POM, as it interpolates the project's model in the session:
     * Maven's own interpolator ({@code ModelInterpolator}, Maven 3.9's or Maven 4's), given the project and
     * {@code properties} as the model's, and the session's user and system properties (the environment among
     * them). A text Maven cannot evaluate is answered as Maven leaves it.
     */
    interface Evaluator {
        List<String> evaluate(Project project, Properties properties, List<String> texts);
    }

    /**
     * An entry a project's POM is given of its own, so that it reads what it inherits as Maven reads it there
     * ({@link #inherit}): a dependency, a managed dependency (an import among them), a plugin, a managed plugin,
     * a plugin's dependency ({@code dependencyGroupId} and the rest set) or a build extension. {@code plugin} is
     * the index of a plugin of the POM's own that the dependency goes into, else -1 for a new plugin.
     */
    record Added(Kind kind, String groupId, String artifactId, String type, String classifier, boolean imported,
                 String version, int plugin, String dependencyGroupId, String dependencyArtifactId,
                 String dependencyType, String dependencyClassifier, Copied copied) {}

    /**
     * What an added dependency copies of the one it stands for, beside its version, as that one is written: Maven
     * takes a project's own entry in place of an inherited one of its key whole, so nothing of it is lost.
     */
    record Copied(String scope, String optional, String systemPath, List<List<String>> exclusions) {
        static final Copied NONE = new Copied(null, null, null, List.of());

        static Copied of(PomText.Element dependency) {
            List<List<String>> exclusions = new ArrayList<>();
            for (PomText.Element e : within(dependency, "exclusions", "exclusion")) {
                exclusions.add(java.util.Arrays.asList(e.value("groupId"), e.value("artifactId")));
            }
            return new Copied(dependency.value("scope"), dependency.value("optional"), dependency.value("systemPath"),
                    exclusions);
        }
    }

    /**
     * What a project's effective model says of an entry of a key: its version, scope, whether it is optional, its
     * exclusions, and the model and file Maven read its version in.
     */
    record Read(String version, String scope, String optional, String exclusions, String fromId, Path fromFile) {}

    /** Where Maven says it read the version of an entry of a project's effective model. */
    record Located(Path file, int line, int column) {}

    private static volatile VersionMapping current;

    /** The places of each POM, by its file. */
    private final Map<Path, List<Place>> places;
    /** The entries each POM is given of its own, by its file. */
    private final Map<Path, List<Added>> added;
    /** Each POM's text as it was read, by its file. */
    private final Map<Path, PomText> texts;
    /** The version each project a release moves is set to, by its POM's file. */
    private final Map<Path, String> moving;
    /** What each {@code groupId:artifactId:version} a place may name is mapped to. */
    private final Map<String, String> targets;
    /** What each project is to read of each entry Maven says where it read, by its POM's file and the entry's key. */
    private final Map<Path, Map<String, String>> expected = new HashMap<>();
    /** What each project's effective model said as written, by its POM's file and the entry's key. */
    private final Map<Path, Map<String, Read>> asWrittenFacts = new HashMap<>();
    /** The groupId:artifactId of each project and of its ancestors in the reactor, by its POM's file. */
    private final Map<Path, Set<String>> lineageIds = new HashMap<>();
    /** The projects read, by their POM's file. */
    private final Map<Path, Project> projectsByPom = new HashMap<>();
    /** The places of each POM by where their text starts, once asked for. */
    private final Map<Path, Map<Integer, Place>> placesByStart = new ConcurrentHashMap<>();
    /** The POMs Maven has read with their places applied. */
    private final Set<Path> applied = ConcurrentHashMap.newKeySet();
    /**
     * What the file a project whose mojos run is given as its POM is called, before its own POM's name, beside it, as
     * flatten writes its own ({@code .mojo-io-pom.xml} for {@code pom.xml}).
     */
    static final String WRITTEN_PREFIX = ".mojo-io-";

    /** Each POM written, by the file it was read from. */
    private final Map<Path, Path> written = new ConcurrentHashMap<>();

    private VersionMapping(Map<Path, List<Place>> places, Map<Path, List<Added>> added, Map<Path, PomText> texts,
                           Map<Path, String> moving, Map<String, String> targets) {
        this.places = places;
        this.added = added;
        this.texts = texts;
        this.moving = moving;
        this.targets = targets;
    }

    /** What this session maps, or {@code null}: nothing is mapped. */
    static VersionMapping current() {
        return current;
    }

    /** Maps nothing, as a session told no mapping, and removes the POMs the last session wrote. */
    static void clear() {
        VersionMapping last = current;
        current = null;
        if (last != null) {
            for (Path each : last.written.values()) {
                try {
                    Files.deleteIfExists(each);
                } catch (IOException ignored) {
                    // a file left behind is written anew by the next session that maps the project
                }
            }
        }
    }

    /** The POM {@code file} was read from, where it is one this session wrote; else {@code file}. */
    static File source(File file) {
        VersionMapping mapping = current;
        if (mapping == null || file == null) {
            return file;
        }
        Path real = file.toPath().toAbsolutePath().normalize();
        for (Map.Entry<Path, Path> e : mapping.written.entrySet()) {
            if (e.getValue().equals(real)) {
                return e.getKey().toFile();
            }
        }
        return file;
    }

    /** Maps what {@code mapping} says, from now until the session ends. */
    static void use(VersionMapping mapping) {
        current = mapping;
    }

    /** The places of the POM {@code file}, and notes that Maven read it so; empty where it has none. */
    List<Place> placesOf(Path file) {
        Path key = real(file);
        List<Place> found = places.getOrDefault(key, List.of());
        if (!found.isEmpty() || added.containsKey(key)) {
            applied.add(key);
        }
        return found;
    }

    /** The entries the POM {@code file} is given of its own; empty where it has none. */
    List<Added> addedOf(Path file) {
        return added.getOrDefault(real(file), List.of());
    }

    /**
     * Of {@code projects}, those that do not move: the deepest of {@code versions} and {@code released} that holds
     * the POM of each is one of {@code released}, as {@link #learn} decides it.
     */
    static List<Project> released(List<Project> projects, Map<Path, String> versions, Map<Path, String> released) {
        return projects.stream().filter(p -> isReleased(p, versions, released)).toList();
    }

    private static boolean isReleased(Project project, Map<Path, String> versions, Map<Path, String> released) {
        Map.Entry<Path, String> moved = deepest(versions, project.pom().getParent());
        Map.Entry<Path, String> kept = deepest(released, project.pom().getParent());
        return kept != null && (moved == null || kept.getKey().getNameCount() > moved.getKey().getNameCount());
    }

    /**
     * Decides the places of every POM of {@code projects}, the reactor as Maven read it as written. A project's
     * directory is mapped by the deepest of {@code versions} and {@code released} that holds its POM: one of
     * {@code versions} moves to that version, and what names it takes it; one of {@code released} does not
     * move, what names it takes that released version, and its own POM is left as it is. {@code of} maps
     * {@code groupId:artifactId:version} as written elsewhere to a version, for what another reactor provides.
     * A place is read as Maven reads it ({@code evaluator}): outside a profile, or in an active one, with the
     * properties Maven merged for the project; in an inactive profile, with that profile's own properties over
     * the project's. A directory named that is not there is refused by name: it can be no project's.
     */
    static VersionMapping learn(List<Project> projects, Map<Path, String> versions, Map<Path, String> released,
                                Map<String, String> of, Evaluator evaluator) throws IOException {
        for (Map<Path, String> dirs : List.of(versions, released)) {
            for (Path each : dirs.keySet()) {
                if (!Files.isDirectory(each)) {
                    throw new Resolution.Refused("version-mapping", "the directory " + each + " is mapped, and is "
                            + "not there.");
                }
            }
        }
        for (Path both : versions.keySet()) {
            if (released.containsKey(both)) {
                throw new Resolution.Refused("version-mapping", "the directory " + both + " is named both to move "
                        + "(mojoio.versions) and not to (mojoio.released).");
            }
        }
        Map<String, String> targets = new HashMap<>(of);
        Map<Path, String> moving = new LinkedHashMap<>();
        for (Project project : projects) {
            boolean isReleased = isReleased(project, versions, released);
            Map.Entry<Path, String> moved = deepest(versions, project.pom().getParent());
            String to = isReleased ? deepest(released, project.pom().getParent()).getValue()
                    : moved == null ? null : moved.getValue();
            if (to == null) {
                continue;
            }
            if (!isReleased) {
                moving.put(project.pom(), to);
            }
            String key = project.groupId() + ":" + project.artifactId() + ":" + project.version();
            String before = targets.putIfAbsent(key, to);
            if (before != null && !before.equals(to)) {
                throw new Resolution.Refused("version-mapping", key + " is mapped to " + before + " and to " + to + ".");
            }
        }
        Map<Path, List<Place>> places = new LinkedHashMap<>();
        Map<Path, PomText> texts = new HashMap<>();
        for (Project project : projects) {
            PomText text = PomText.read(project.pom());
            texts.put(project.pom(), text);
            List<Place> found = places(project, text, targets, moving.get(project.pom()), evaluator);
            if (!found.isEmpty()) {
                places.put(project.pom(), found);
            }
        }
        return new VersionMapping(places, new LinkedHashMap<>(), texts, moving, targets);
    }

    /**
     * What each project reads of what it inherits, as Maven reads it there: a place an ancestor of the reactor
     * writes is read by Maven in each project that inherits it, with that project's properties and fields. The
     * ancestor's place is mapped as the ancestor reads it ({@link #learn}); a project that inherits it reads,
     * of a place that names a mapped project at its present version there, that project's new version, and of
     * any other, what Maven reads of it there once versions are mapped, as of a place of its own left as it is
     * written. Where that is not what the project would inherit, its POM is given an entry of its own (the
     * version set on an entry of its own that writes none, or a new entry), which Maven's inheritance takes over
     * the ancestor's, in the build and for whoever reads the POM it publishes.
     *
     * <p>{@code asWritten} are the projects as Maven read them as written, and {@code located} where Maven says it
     * read each version of each one's effective model, which the places, changing versions where they stand,
     * leave where they are. {@code evaluator} reads texts as Maven does: in a project as written, and in it as
     * mapped, at its new version and its parent's.
     */
    VersionMapping inherit(List<Project> asWritten, Map<Path, List<Located>> located, Map<Path, Map<String, Read>> facts,
                           Evaluator evaluator) {
        Evaluator before = evaluator;
        Evaluator after = evaluator;
        Map<Path, Project> mapped = new HashMap<>();
        for (Project p : asWritten) {
            String version = moving.getOrDefault(p.pom(), p.version());
            String parentVersion = places.getOrDefault(p.pom(), List.of()).stream().filter(x -> x.kind() == Kind.PARENT)
                    .map(Place::version).findFirst().orElse(p.parentVersion());
            mapped.put(p.pom(), new Project(p.pom(), p.groupId(), p.artifactId(), version, p.parentGroupId(),
                    p.parentArtifactId(), parentVersion, p.properties(), p.active(), p.lineageActive()));
        }
        Map<String, Project> byCoordinate = new HashMap<>();
        asWritten.forEach(p -> byCoordinate.put(p.groupId() + ":" + p.artifactId() + ":" + p.version(), p));
        Map<Path, List<Project>> lineages = new HashMap<>();
        for (Project project : asWritten) {
            List<Project> lineage = new ArrayList<>();
            Project at = byCoordinate.get(project.parentGroupId() + ":" + project.parentArtifactId() + ":"
                    + project.parentVersion());
            while (at != null && !lineage.contains(at)) {
                lineage.add(at);
                at = byCoordinate.get(at.parentGroupId() + ":" + at.parentArtifactId() + ":" + at.parentVersion());
            }
            lineages.put(project.pom(), lineage);
        }
        List<Project> ordered = new ArrayList<>(asWritten);
        ordered.sort(java.util.Comparator.comparingInt(p -> lineages.get(p.pom()).size()));
        Map<Path, Map<String, String>> wanted = new HashMap<>();
        Map<Path, List<Place>> allPlaces = new LinkedHashMap<>(places);
        Map<Path, List<Added>> allAdded = new LinkedHashMap<>();
        Map<Path, Map<String, String>> expectedOf = new HashMap<>();
        Map<Path, Set<String>> ids = new HashMap<>();
        for (Project project : ordered) {
            List<Project> lineage = lineages.get(project.pom());
            Set<String> mineIds = new java.util.HashSet<>();
            mineIds.add(project.groupId() + ":" + project.artifactId());
            lineage.forEach(a -> mineIds.add(a.groupId() + ":" + a.artifactId()));
            ids.put(project.pom(), mineIds);
            Project after_ = mapped.get(project.pom());
            List<Inherited> inherited = inherited(project, lineage, located.getOrDefault(project.pom(), List.of()));
            if (inherited.isEmpty()) {
                continue;
            }
            List<String> texts1 = new ArrayList<>();
            for (Inherited each : inherited) {
                texts1.addAll(each.texts());
            }
            List<String> orig = before.evaluate(project, project.properties(), texts1);
            List<String> left = after.evaluate(after_, after_.properties(), texts1);
            Map<String, String> mine = new LinkedHashMap<>();
            Map<String, String> expect = expectedOf.computeIfAbsent(project.pom(), k -> new LinkedHashMap<>());
            Set<String> importKeys = new java.util.HashSet<>();
            List<Object[]> imports = new ArrayList<>();
            boolean importChanges = false;
            int at = 0;
            for (Inherited each : inherited) {
                int n = each.texts().size();
                List<String> o = orig.subList(at, at + n);
                List<String> l = left.subList(at, at + n);
                at += n;
                String key = each.key(o);
                String hit = targets.get(o.get(0) + ":" + o.get(1) + ":" + o.get(n - 1));
                String want = hit != null ? hit : l.get(n - 1);
                if (each.imported()) {
                    // The nearest of a key is what Maven imports; the project's own come first.
                    if (!importKeys.add(key)) {
                        continue;
                    }
                    expect.put(key, want);
                    if (each.owner() == project) {
                        continue;
                    }
                    String seen = seen(each, key, lineage, wanted, l.get(n - 1));
                    importChanges |= !java.util.Objects.equals(want, seen);
                    imports.add(new Object[] {each, new ArrayList<>(o), want, key});
                    continue;
                }
                expect.put(key, want);
                if (each.owner() == project) {
                    continue;
                }
                String seen = seen(each, key, lineage, wanted, l.get(n - 1));
                if (!java.util.Objects.equals(want, seen)) {
                    mine.put(key, want);
                    ownEntry(project, each, o, want, allPlaces, allAdded, before);
                }
            }
            if (importChanges) {
                // An import of its own goes before what it inherits, and the first import of a key is what Maven
                // takes: every import it inherits is given it of its own, in the order Maven reads them.
                for (Object[] each : imports) {
                    Inherited entry = (Inherited) each[0];
                    @SuppressWarnings("unchecked")
                    List<String> o = (List<String>) each[1];
                    String want = (String) each[2];
                    mine.put((String) each[3], want);
                    allAdded.computeIfAbsent(project.pom(), k -> new ArrayList<>()).add(new Added(Kind.MANAGED,
                            o.get(0), o.get(1), o.get(2), o.get(3), true, want, -1, null, null, null, null,
                            Copied.of(entry.element())));
                }
            }
            if (!mine.isEmpty()) {
                wanted.put(project.pom(), mine);
            }
        }
        VersionMapping out = new VersionMapping(allPlaces, allAdded, texts, moving, targets);
        out.expected.putAll(expectedOf);
        out.asWrittenFacts.putAll(facts);
        out.lineageIds.putAll(ids);
        asWritten.forEach(p -> out.projectsByPom.put(p.pom(), p));
        return out;
    }

    /**
     * An entry a project inherits, as written in an ancestor's POM ({@code owner}): its element, the kind of entry
     * it is (where in the POM it stands), the plugin it is a dependency of, and whether it is an import.
     */
    record Inherited(Project owner, PomText.Element element, Kind kind, PomText.Element plugin, boolean imported) {

        /** The texts it is read by: group, artifact, type, classifier ({@code plugin}'s group and artifact), version. */
        List<String> texts() {
            List<String> out = new ArrayList<>();
            String group = element.value("groupId");
            boolean isPlugin = element.name.equals("plugin");
            out.add(group == null ? (isPlugin ? "org.apache.maven.plugins" : "") : group);
            out.add(value(element, "artifactId", ""));
            out.add(value(element, "type", isPlugin || element.name.equals("extension") ? "" : "jar"));
            out.add(value(element, "classifier", ""));
            if (plugin != null) {
                String pluginGroup = plugin.value("groupId");
                out.add(pluginGroup == null ? "org.apache.maven.plugins" : pluginGroup);
                out.add(value(plugin, "artifactId", ""));
            }
            out.add(element.child("version").value());
            return out;
        }

        /** The entry's key as Maven merges entries by it, of the texts as read. */
        String key(List<String> read) {
            String coordinate = read.get(0) + ":" + read.get(1)
                    + (kind == Kind.DEPENDENCY || kind == Kind.MANAGED || plugin != null ? ":" + read.get(2) + ":" + read.get(3) : "");
            String in = plugin == null ? "" : read.get(4) + ":" + read.get(5) + "/";
            return imported ? "IMPORT/" + read.get(0) + ":" + read.get(1) : kind + "/" + in + coordinate;
        }

        private static String value(PomText.Element element, String name, String otherwise) {
            String value = element.value(name);
            return value == null ? otherwise : value;
        }
    }

    /**
     * What {@code project} inherits that a POM of the reactor above it writes: each entry of its effective model
     * whose version Maven read in an ancestor's POM, and each import an ancestor writes and the project does not
     * itself, the nearest ancestor's (Maven's effective model keeps no import).
     */
    private List<Inherited> inherited(Project project, List<Project> lineage, List<Located> located) {
        Map<Path, Project> owners = new HashMap<>();
        lineage.forEach(p -> owners.put(p.pom(), p));
        owners.put(project.pom(), project);
        List<Inherited> out = new ArrayList<>();
        Set<PomText.Element> seen = new java.util.HashSet<>();
        for (Located at : located) {
            Project owner = owners.get(at.file());
            if (owner == null) {
                continue;
            }
            PomText.Element version = texts.get(owner.pom()).versionAt(at.line(), at.column());
            if (version == null || !seen.add(version.parent)) {
                continue;
            }
            Inherited each = of(owner, version.parent);
            if (each != null) {
                out.add(each);
            }
        }
        // Imports, which an effective model keeps none of: the project's own first, then each ancestor's, nearest
        // first, each with the profiles Maven activated of it in this project.
        for (PomText.Element entry : imports(texts.get(project.pom()), project.active())) {
            out.add(new Inherited(project, entry, Kind.MANAGED, null, true));
        }
        for (Project owner : lineage) {
            Set<String> active = project.lineageActive().getOrDefault(owner.groupId() + ":" + owner.artifactId(), Set.of());
            for (PomText.Element entry : imports(texts.get(owner.pom()), active)) {
                if (entry.child("version") != null) {
                    out.add(new Inherited(owner, entry, Kind.MANAGED, null, true));
                }
            }
        }
        return out;
    }

    /**
     * The imports a POM writes, in its own section and in those of its profiles {@code active} names, as Maven merges
     * them: an active profile's entry takes the place of the POM's own of its key, a later profile's an earlier's.
     */
    private static List<PomText.Element> imports(PomText text, Set<String> active) {
        Map<String, PomText.Element> merged = new LinkedHashMap<>();
        List<PomText.Element> bases = new ArrayList<>();
        bases.add(text.project);
        if (text.project.child("profiles") != null) {
            for (PomText.Element profile : text.project.child("profiles").all("profile")) {
                if (active.contains(id(profile))) {
                    bases.add(profile);
                }
            }
        }
        for (PomText.Element base : bases) {
            for (PomText.Element entry : within(base, "dependencyManagement", "dependencies", "dependency")) {
                if ("import".equals(entry.value("scope")) && entry.child("version") != null) {
                    merged.put(entry.value("groupId") + ":" + entry.value("artifactId") + ":" + entry.value("type") + ":"
                            + entry.value("classifier"), entry);
                }
            }
        }
        return new ArrayList<>(merged.values());
    }

    /** The entry {@code element} of {@code owner}'s POM is, where it is one a project inherits; else {@code null}. */
    private static Inherited of(Project owner, PomText.Element element) {
        PomText.Element container = element.parent;
        PomText.Element section = container == null ? null : container.parent;
        if (container == null || section == null) {
            return null;
        }
        switch (element.name) {
            case "dependency" -> {
                if (section.name.equals("dependencyManagement")) {
                    return "import".equals(element.value("scope")) ? null : new Inherited(owner, element, Kind.MANAGED, null, false);
                }
                if (section.name.equals("plugin")) {
                    PomText.Element plugins = section.parent;
                    Kind kind = plugins != null && plugins.parent != null && plugins.parent.name.equals("pluginManagement")
                            ? Kind.MANAGED_PLUGIN : Kind.PLUGIN;
                    return new Inherited(owner, element, kind, section, false);
                }
                return new Inherited(owner, element, Kind.DEPENDENCY, null, false);
            }
            case "plugin" -> {
                if (section.name.equals("pluginManagement")) {
                    return new Inherited(owner, element, Kind.MANAGED_PLUGIN, null, false);
                }
                return section.name.equals("build") ? new Inherited(owner, element, Kind.PLUGIN, null, false) : null;
            }
            case "extension" -> {
                return new Inherited(owner, element, Kind.EXTENSION, null, false);
            }
            default -> {
                return null;
            }
        }
    }

    /**
     * What a project would read of an inherited entry were it given none of its own: what the nearest ancestor
     * beneath the entry's owner was given of its own for its key, else the entry's place as its owner maps it,
     * else what Maven reads of it in the project once versions are mapped ({@code left}).
     */
    private String seen(Inherited each, String key, List<Project> lineage, Map<Path, Map<String, String>> wanted,
                        String left) {
        for (Project between : lineage) {
            if (between == each.owner()) {
                break;
            }
            Map<String, String> theirs = wanted.get(between.pom());
            if (theirs != null && theirs.containsKey(key)) {
                return theirs.get(key);
            }
        }
        PomText.Element version = each.element().child("version");
        Place place = placesByStart.computeIfAbsent(each.owner().pom(), k -> {
            Map<Integer, Place> byStart = new HashMap<>();
            for (Place p : places.getOrDefault(k, List.of())) {
                if (p.kind() != Kind.OWN) {
                    byStart.put(p.start(), p);
                }
            }
            return byStart;
        }).get(version.contentStart);
        return place != null && place.end() == version.contentEnd ? place.version() : left;
    }

    /**
     * Gives {@code project}'s POM an entry of its own for an inherited one, read as {@code read}, at {@code version}:
     * the version set on an entry of its own of that key that writes none, else a new entry.
     */
    private void ownEntry(Project project, Inherited each, List<String> read, String version,
                          Map<Path, List<Place>> allPlaces, Map<Path, List<Added>> allAdded, Evaluator before) {
        PomText text = texts.get(project.pom());
        boolean dependencyOfPlugin = each.plugin() != null;
        String group = read.get(0);
        String artifact = read.get(1);
        String type = read.get(2);
        String classifier = read.get(3);
        // The project's own entries of the same container, read as Maven reads them, to find one of the same key.
        List<Coordinate> own = new ArrayList<>();
        for (Coordinate c : coordinates(text.project, List.of())) {
            if (c.kind() == each.kind() && c.profile() < 0 && (c.dependency() >= 0) == dependencyOfPlugin) {
                own.add(c);
            }
        }
        List<String> ownTexts = new ArrayList<>();
        for (Coordinate c : own) {
            PomText.Element e = c.element();
            PomText.Element p = dependencyOfPlugin ? e.parent.parent : null;
            String g = e.value("groupId");
            ownTexts.add(g == null ? c.defaultGroup() == null ? "" : c.defaultGroup() : g);
            ownTexts.add(e.value("artifactId") == null ? "" : e.value("artifactId"));
            ownTexts.add(e.value("type") == null ? (e.name.equals("dependency") ? "jar" : "") : e.value("type"));
            ownTexts.add(e.value("classifier") == null ? "" : e.value("classifier"));
            String pg = p == null ? null : p.value("groupId");
            ownTexts.add(p == null ? "" : pg == null ? "org.apache.maven.plugins" : pg);
            ownTexts.add(p == null ? "" : p.value("artifactId"));
        }
        List<String> ownRead = own.isEmpty() ? List.of() : before.evaluate(project, project.properties(), ownTexts);
        String pluginGroup = dependencyOfPlugin ? read.get(4) : null;
        String pluginArtifact = dependencyOfPlugin ? read.get(5) : null;
        boolean keyed = each.kind() == Kind.DEPENDENCY || each.kind() == Kind.MANAGED || dependencyOfPlugin;
        for (int i = 0; i < own.size(); i++) {
            List<String> r = ownRead.subList(6 * i, 6 * i + 6);
            boolean same = r.get(0).equals(group) && r.get(1).equals(artifact)
                    && (!keyed || r.get(2).equals(type) && r.get(3).equals(classifier))
                    && (!dependencyOfPlugin || r.get(4).equals(pluginGroup) && r.get(5).equals(pluginArtifact));
            if (!same) {
                continue;
            }
            Coordinate c = own.get(i);
            if (c.element().child("version") != null) {
                return; // its own version, which its own places map
            }
            PomText.Element artifactElement = c.element().child("artifactId");
            allPlaces.computeIfAbsent(project.pom(), k -> new ArrayList<>()).add(new Place(-1, c.kind(), c.index(),
                    c.dependency(), c.element().value("groupId"), c.element().value("artifactId"), version,
                    artifactElement.end, artifactElement.end, text.newline() + indent(text.text, artifactElement)
                            + "<version>" + PomText.escape(version) + "</version>"));
            return;
        }
        int plugin = -1;
        if (dependencyOfPlugin) {
            List<Coordinate> plugins = new ArrayList<>();
            for (Coordinate c : coordinates(text.project, List.of())) {
                if (c.kind() == each.kind() && c.profile() < 0 && c.dependency() < 0) {
                    plugins.add(c);
                }
            }
            List<String> pluginTexts = new ArrayList<>();
            for (Coordinate c : plugins) {
                String g = c.element().value("groupId");
                pluginTexts.add(g == null ? "org.apache.maven.plugins" : g);
                pluginTexts.add(c.element().value("artifactId") == null ? "" : c.element().value("artifactId"));
            }
            List<String> pluginRead = plugins.isEmpty() ? List.of() : before.evaluate(project, project.properties(), pluginTexts);
            for (int i = 0; i < plugins.size(); i++) {
                if (pluginRead.get(2 * i).equals(pluginGroup) && pluginRead.get(2 * i + 1).equals(pluginArtifact)) {
                    plugin = plugins.get(i).index();
                }
            }
        }
        boolean dependency = each.element().name.equals("dependency");
        Copied copied = dependency ? Copied.of(each.element()) : Copied.NONE;
        Added entry = dependencyOfPlugin
                ? new Added(each.kind(), pluginGroup, pluginArtifact, "", "", false, version, plugin, group, artifact,
                        type, classifier, copied)
                : new Added(each.kind(), group, artifact, type, classifier, each.imported(), version, -1, null, null,
                        null, null, copied);
        allAdded.computeIfAbsent(project.pom(), k -> new ArrayList<>()).add(entry);
    }

    private static Map.Entry<Path, String> deepest(Map<Path, String> dirs, Path dir) {
        Map.Entry<Path, String> best = null;
        for (Map.Entry<Path, String> e : dirs.entrySet()) {
            if (dir.startsWith(e.getKey()) && (best == null || e.getKey().getNameCount() > best.getKey().getNameCount())) {
                best = e;
            }
        }
        return best;
    }

    /** The places of one POM: each coordinate that names a mapped project at its present version, and its own. */
    private static List<Place> places(Project project, PomText text, Map<String, String> targets, String own,
                                      Evaluator evaluator) {
        List<Place> out = new ArrayList<>();
        PomText.Element root = text.project;
        List<PomText.Element> profiles = root.child("profiles") == null ? List.of() : root.child("profiles").all("profile");
        // Each coordinate read in its context: -1 for what Maven reads in the project (outside a profile, or in an
        // active one), else the inactive profile's index.
        Map<Integer, List<Coordinate>> contexts = new java.util.TreeMap<>();
        for (Coordinate c : coordinates(root, profiles)) {
            if (c.element().child("version") == null) {
                continue;
            }
            int context = c.profile() >= 0 && !project.active().contains(id(profiles.get(c.profile())))
                    ? c.profile() : -1;
            contexts.computeIfAbsent(context, k -> new ArrayList<>()).add(c);
        }
        for (Map.Entry<Integer, List<Coordinate>> context : contexts.entrySet()) {
            Properties properties = new Properties();
            properties.putAll(project.properties());
            if (context.getKey() >= 0) {
                properties.putAll(properties(profiles.get(context.getKey())));
            }
            List<String> texts = new ArrayList<>();
            for (Coordinate c : context.getValue()) {
                String groupId = c.element().value("groupId");
                String artifactId = c.element().value("artifactId");
                texts.add(groupId == null ? c.defaultGroup() : groupId);
                texts.add(artifactId == null ? "" : artifactId);
                texts.add(c.element().child("version").value());
            }
            List<String> values = evaluator.evaluate(project, properties, texts);
            for (int i = 0; i < context.getValue().size(); i++) {
                Coordinate c = context.getValue().get(i);
                String to = targets.get(values.get(3 * i) + ":" + values.get(3 * i + 1) + ":" + values.get(3 * i + 2));
                if (to != null) {
                    PomText.Element version = c.element().child("version");
                    out.add(new Place(c.profile(), c.kind(), c.index(), c.dependency(), c.element().value("groupId"),
                            c.element().value("artifactId"), to, version.contentStart, version.contentEnd,
                            PomText.escape(to)));
                }
            }
        }
        PomText.Element version = root.child("version");
        if (own != null && version != null) {
            out.add(own(own, version.empty() ? version.start : version.contentStart,
                    version.empty() ? version.end : version.contentEnd,
                    version.empty() ? "<version>" + PomText.escape(own) + "</version>" : PomText.escape(own)));
        } else if (version == null || version.empty()) {
            // Inherited: written where what it inherits is no longer what it is to be (its own new version, or the
            // version it has now, for a project that does not move).
            String to = own != null ? own : project.version();
            if (to != null && !to.equals(inherited(project, out))) {
                if (version != null) {
                    out.add(own(to, version.start, version.end, "<version>" + PomText.escape(to) + "</version>"));
                } else {
                    PomText.Element artifact = root.child("artifactId");
                    if (artifact == null) {
                        throw new Resolution.Refused("version-mapping", "the POM " + project.pom() + " says no artifactId.");
                    }
                    out.add(own(to, artifact.end, artifact.end, text.newline() + indent(text.text, artifact)
                            + "<version>" + PomText.escape(to) + "</version>"));
                }
            }
        }
        return out;
    }

    private static Place own(String version, int start, int end, String text) {
        return new Place(-1, Kind.OWN, 0, -1, null, null, version, start, end, text);
    }

    /** The version a project that writes none of its own inherits, once its parent is mapped. */
    private static String inherited(Project project, List<Place> places) {
        return places.stream().filter(p -> p.kind() == Kind.PARENT).map(Place::version).findFirst()
                .orElse(project.parentVersion());
    }

    /** A profile's id, as Maven reads it: {@code default} where it writes none. */
    private static String id(PomText.Element profile) {
        String id = profile.value("id");
        return id == null ? "default" : id;
    }

    private static Properties properties(PomText.Element profile) {
        Properties out = new Properties();
        PomText.Element properties = profile.child("properties");
        if (properties != null) {
            for (PomText.Element each : properties.children) {
                out.setProperty(each.name, each.value());
            }
        }
        return out;
    }

    /** A coordinate of a POM's text: where it is, and the group a plugin is of where it writes none. */
    record Coordinate(int profile, Kind kind, int index, int dependency, PomText.Element element, String defaultGroup) {}

    /** Every coordinate of a POM where a version may be written, in the order Maven reads them. */
    static List<Coordinate> coordinates(PomText.Element project, List<PomText.Element> profiles) {
        List<Coordinate> out = new ArrayList<>();
        PomText.Element parent = project.child("parent");
        if (parent != null) {
            out.add(new Coordinate(-1, Kind.PARENT, 0, -1, parent, null));
        }
        base(project, -1, out);
        List<PomText.Element> extensions = within(project, "build", "extensions", "extension");
        for (int i = 0; i < extensions.size(); i++) {
            out.add(new Coordinate(-1, Kind.EXTENSION, i, -1, extensions.get(i), null));
        }
        for (int k = 0; k < profiles.size(); k++) {
            base(profiles.get(k), k, out);
        }
        return out;
    }

    private static void base(PomText.Element base, int profile, List<Coordinate> out) {
        List<PomText.Element> dependencies = within(base, "dependencies", "dependency");
        for (int i = 0; i < dependencies.size(); i++) {
            out.add(new Coordinate(profile, Kind.DEPENDENCY, i, -1, dependencies.get(i), null));
        }
        List<PomText.Element> managed = within(base, "dependencyManagement", "dependencies", "dependency");
        for (int i = 0; i < managed.size(); i++) {
            out.add(new Coordinate(profile, Kind.MANAGED, i, -1, managed.get(i), null));
        }
        plugins(within(base, "build", "plugins", "plugin"), Kind.PLUGIN, profile, out);
        plugins(within(base, "build", "pluginManagement", "plugins", "plugin"), Kind.MANAGED_PLUGIN, profile, out);
    }

    private static void plugins(List<PomText.Element> plugins, Kind kind, int profile, List<Coordinate> out) {
        for (int i = 0; i < plugins.size(); i++) {
            out.add(new Coordinate(profile, kind, i, -1, plugins.get(i), "org.apache.maven.plugins"));
            List<PomText.Element> dependencies = within(plugins.get(i), "dependencies", "dependency");
            for (int j = 0; j < dependencies.size(); j++) {
                out.add(new Coordinate(profile, kind, i, j, dependencies.get(j), null));
            }
        }
    }

    /** The elements at {@code path} beneath {@code from}: each step its first child of that name, the last all. */
    private static List<PomText.Element> within(PomText.Element from, String... path) {
        PomText.Element at = from;
        for (int i = 0; i < path.length - 1 && at != null; i++) {
            at = at.child(path[i]);
        }
        return at == null ? List.of() : at.all(path[path.length - 1]);
    }

    /** Applies {@code places} to a model of Maven 3.9 as Maven read it, refusing by name a place it does not find. */
    static void apply(org.apache.maven.model.Model model, List<Place> places, Path pom) {
        for (Place place : places) {
            try {
                switch (place.kind()) {
                    case OWN -> model.setVersion(place.version());
                    case PARENT -> {
                        check(place, model.getParent().getGroupId(), model.getParent().getArtifactId(), pom);
                        model.getParent().setVersion(place.version());
                    }
                    case EXTENSION -> {
                        org.apache.maven.model.Extension e = model.getBuild().getExtensions().get(place.index());
                        check(place, e.getGroupId(), e.getArtifactId(), pom);
                        e.setVersion(place.version());
                    }
                    case DEPENDENCY, MANAGED -> {
                        ModelBase base = place.profile() < 0 ? model : model.getProfiles().get(place.profile());
                        Dependency d = (place.kind() == Kind.DEPENDENCY ? base.getDependencies()
                                : base.getDependencyManagement().getDependencies()).get(place.index());
                        check(place, d.getGroupId(), d.getArtifactId(), pom);
                        d.setVersion(place.version());
                    }
                    case PLUGIN, MANAGED_PLUGIN -> {
                        BuildBase build = place.profile() < 0 ? model.getBuild()
                                : model.getProfiles().get(place.profile()).getBuild();
                        Plugin plugin = (place.kind() == Kind.PLUGIN ? build.getPlugins()
                                : build.getPluginManagement().getPlugins()).get(place.index());
                        if (place.dependency() < 0) {
                            check(place, rawGroup(plugin), plugin.getArtifactId(), pom);
                            plugin.setVersion(place.version());
                        } else {
                            Dependency d = plugin.getDependencies().get(place.dependency());
                            check(place, d.getGroupId(), d.getArtifactId(), pom);
                            d.setVersion(place.version());
                        }
                    }
                }
            } catch (NullPointerException | IndexOutOfBoundsException e) {
                throw missing(place, pom);
            }
        }
    }

    /** The group a plugin's POM writes: Maven 3.9's model says the default where none is written. */
    private static String rawGroup(Plugin plugin) {
        return plugin.getGroupId();
    }

    static void check(Place place, String groupId, String artifactId, Path pom) {
        boolean group = place.groupId() == null
                ? groupId == null || groupId.equals("org.apache.maven.plugins") : place.groupId().equals(groupId);
        if (!group || !Objects.equals(place.artifactId(), artifactId)) {
            throw missing(place, pom);
        }
    }

    static Resolution.Refused missing(Place place, Path pom) {
        return new Resolution.Refused("version-mapping", "the POM " + pom + " does not say, as Maven read it, what "
                + "it said where its versions were mapped (" + place.where() + "); was it changed while Maven ran?");
    }

    /**
     * After the projects are read: refuses by name where a POM with places was read by Maven without them
     * (another component that reads POMs ahead of this one, or a cache of models), and where a project released
     * at a version that is no SNAPSHOT names one; then writes the POM, with its places changed, of each project
     * {@code writes} says, beside its own ({@value #WRITTEN_PREFIX}…, removed when the session ends), and makes it the
     * project's POM file: Maven 4 builds the consumer POM from it again, and reads a profile's activation by a file
     * and a parent's relative path from where it is.
     */
    void projectsRead(List<MavenProject> projects, java.util.function.Predicate<MavenProject> writes) throws IOException {
        for (MavenProject project : projects) {
            Path pom = real(project.getFile().toPath());
            if ((places.containsKey(pom) || added.containsKey(pom)) && !applied.contains(pom)) {
                throw new Resolution.Refused("version-mapping", "Maven read the POM " + pom + " of "
                        + project.getId() + " without its versions mapped: something else reads POMs ahead of "
                        + "mojo-io, or a model of it was kept from before.");
            }
            snapshots(project, moving.get(pom));
            unreached(project);
        }
        for (MavenProject project : projects) {
            Path pom = real(project.getFile().toPath());
            List<Place> found = places.getOrDefault(pom, List.of());
            if (found.isEmpty() && !added.containsKey(pom) || !writes.test(project)) {
                continue;
            }
            // One for each POM, though two projects' POMs are in one directory.
            Path to = pom.resolveSibling(WRITTEN_PREFIX + pom.getFileName());
            write(texts.get(pom), found, addedOf(pom), to);
            written.put(pom, real(to));
            project.setPomFile(to.toFile());
        }
    }

    /** Writes {@code text} with {@code places} changed to {@code to}. */
    static Path write(PomText text, List<Place> places, Path to) throws IOException {
        return write(text, places, List.of(), to);
    }

    /** Writes {@code text} with {@code places} changed and {@code added} written in, to {@code to}. */
    static Path write(PomText text, List<Place> places, List<Added> added, Path to) throws IOException {
        List<PomText.Edit> edits = new ArrayList<>();
        for (Place place : places) {
            edits.add(new PomText.Edit(place.start(), place.end(), place.text()));
        }
        edits.addAll(edits(text, added));
        text.write(edits, to);
        return to;
    }

    /** Where in a POM's text an added entry is written: the element it goes beneath, and the path to it from there. */
    private record Container(PomText.Element base, List<String> path) {}

    /** What wrappers to write beneath an element, and what entries in each. */
    private static final class Node {
        final Map<String, Node> children = new LinkedHashMap<>();
        final List<String> entries = new ArrayList<>();
    }

    /** The text of {@code added}, each written at the end of the list it belongs in, which is made where there is none. */
    static List<PomText.Edit> edits(PomText text, List<Added> added) {
        Map<PomText.Element, Node> at = new LinkedHashMap<>();
        for (Added a : added) {
            Container container = container(text, a);
            PomText.Element deepest = container.base();
            int i = 0;
            while (i < container.path().size() && deepest.child(container.path().get(i)) != null) {
                deepest = deepest.child(container.path().get(i));
                i++;
            }
            Node node = at.computeIfAbsent(deepest, k -> new Node());
            for (String name : container.path().subList(i, container.path().size())) {
                node = node.children.computeIfAbsent(name, k -> new Node());
            }
            node.entries.add(entry(a));
        }
        List<PomText.Edit> out = new ArrayList<>();
        String nl = text.newline();
        for (Map.Entry<PomText.Element, Node> e : at.entrySet()) {
            PomText.Element element = e.getKey();
            if (element.empty()) {
                String indent = indent(text.text, element);
                out.add(new PomText.Edit(element.start, element.end, "<" + element.name + ">" + nl
                        + render(e.getValue(), indent + "  ", nl) + indent + "</" + element.name + ">"));
                continue;
            }
            int close = element.contentEnd;
            int lineStart = text.text.lastIndexOf('\n', close - 1) + 1;
            String before = text.text.substring(lineStart, close);
            if (before.isBlank()) {
                out.add(new PomText.Edit(lineStart, lineStart, render(e.getValue(), before + "  ", nl)));
            } else {
                String indent = indent(text.text, element);
                out.add(new PomText.Edit(close, close, nl + render(e.getValue(), indent + "  ", nl) + indent));
            }
        }
        return out;
    }

    private static String render(Node node, String indent, String nl) {
        StringBuilder out = new StringBuilder();
        for (String entry : node.entries) {
            for (String line : entry.split("\n")) {
                out.append(indent).append(line).append(nl);
            }
        }
        for (Map.Entry<String, Node> child : node.children.entrySet()) {
            out.append(indent).append('<').append(child.getKey()).append('>').append(nl);
            out.append(render(child.getValue(), indent + "  ", nl));
            out.append(indent).append("</").append(child.getKey()).append('>').append(nl);
        }
        return out.toString();
    }

    private static Container container(PomText text, Added a) {
        return switch (a.kind()) {
            case MANAGED -> new Container(text.project, List.of("dependencyManagement", "dependencies"));
            case DEPENDENCY -> new Container(text.project, List.of("dependencies"));
            case EXTENSION -> new Container(text.project, List.of("build", "extensions"));
            default -> {
                List<String> plugins = a.kind() == Kind.PLUGIN ? List.of("build", "plugins")
                        : List.of("build", "pluginManagement", "plugins");
                if (a.dependencyGroupId() != null && a.plugin() >= 0) {
                    yield new Container(within(text.project, plugins.toArray(new String[0])).get(a.plugin()),
                            List.of("dependencies"));
                }
                yield new Container(text.project, plugins);
            }
        };
    }

    /** An added entry's text, one element to a line. */
    private static String entry(Added a) {
        if (a.dependencyGroupId() != null) {
            String dependency = dependency(a.dependencyGroupId(), a.dependencyArtifactId(), a.version(),
                    a.dependencyType(), a.dependencyClassifier(), false, a.copied());
            if (a.plugin() >= 0) {
                return dependency;
            }
            return "<plugin>\n  " + element("groupId", a.groupId()) + "\n  " + element("artifactId", a.artifactId())
                    + "\n  <dependencies>\n" + indented(dependency, "    ") + "  </dependencies>\n</plugin>";
        }
        return switch (a.kind()) {
            case MANAGED, DEPENDENCY -> dependency(a.groupId(), a.artifactId(), a.version(), a.type(), a.classifier(),
                    a.imported(), a.copied());
            case EXTENSION -> "<extension>\n  " + element("groupId", a.groupId()) + "\n  "
                    + element("artifactId", a.artifactId()) + "\n  " + element("version", a.version()) + "\n</extension>";
            default -> "<plugin>\n  " + element("groupId", a.groupId()) + "\n  " + element("artifactId", a.artifactId())
                    + "\n  " + element("version", a.version()) + "\n</plugin>";
        };
    }

    private static String dependency(String group, String artifact, String version, String type, String classifier,
                                     boolean imported, Copied copied) {
        StringBuilder out = new StringBuilder("<dependency>\n");
        out.append("  ").append(element("groupId", group)).append('\n');
        out.append("  ").append(element("artifactId", artifact)).append('\n');
        out.append("  ").append(element("version", version)).append('\n');
        if (type != null && !type.isEmpty() && !type.equals("jar")) {
            out.append("  ").append(element("type", type)).append('\n');
        }
        if (classifier != null && !classifier.isEmpty()) {
            out.append("  ").append(element("classifier", classifier)).append('\n');
        }
        if (copied.scope() != null) {
            out.append("  ").append(element("scope", copied.scope())).append('\n');
        } else if (imported) {
            out.append("  ").append(element("scope", "import")).append('\n');
        }
        if (copied.optional() != null) {
            out.append("  ").append(element("optional", copied.optional())).append('\n');
        }
        if (copied.systemPath() != null) {
            out.append("  ").append(element("systemPath", copied.systemPath())).append('\n');
        }
        if (!copied.exclusions().isEmpty()) {
            out.append("  <exclusions>\n");
            for (List<String> e : copied.exclusions()) {
                out.append("    <exclusion>\n");
                if (e.get(0) != null) {
                    out.append("      ").append(element("groupId", e.get(0))).append('\n');
                }
                if (e.get(1) != null) {
                    out.append("      ").append(element("artifactId", e.get(1))).append('\n');
                }
                out.append("    </exclusion>\n");
            }
            out.append("  </exclusions>\n");
        }
        return out.append("</dependency>").toString();
    }

    private static String indented(String text, String indent) {
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n")) {
            out.append(indent).append(line).append('\n');
        }
        return out.toString();
    }

    private static String element(String name, String value) {
        return "<" + name + ">" + PomText.escape(value) + "</" + name + ">";
    }

    /** Adds {@code added} to a model of Maven 3.9 as Maven read it, as {@link #edits} writes them in its text. */
    static void add(org.apache.maven.model.Model model, List<Added> added) {
        for (Added a : added) {
            switch (a.kind()) {
                case MANAGED -> {
                    if (model.getDependencyManagement() == null) {
                        model.setDependencyManagement(new org.apache.maven.model.DependencyManagement());
                    }
                    model.getDependencyManagement().addDependency(dependency3(a.groupId(), a.artifactId(), a.version(),
                            a.type(), a.classifier(), a.imported(), a.copied()));
                }
                case DEPENDENCY -> model.addDependency(dependency3(a.groupId(), a.artifactId(), a.version(), a.type(),
                        a.classifier(), false, a.copied()));
                case EXTENSION -> {
                    org.apache.maven.model.Extension e = new org.apache.maven.model.Extension();
                    e.setGroupId(a.groupId());
                    e.setArtifactId(a.artifactId());
                    e.setVersion(a.version());
                    build3(model).addExtension(e);
                }
                default -> {
                    org.apache.maven.model.Build build = build3(model);
                    if (a.kind() == Kind.MANAGED_PLUGIN && build.getPluginManagement() == null) {
                        build.setPluginManagement(new org.apache.maven.model.PluginManagement());
                    }
                    List<Plugin> plugins = a.kind() == Kind.PLUGIN ? build.getPlugins() : build.getPluginManagement().getPlugins();
                    if (a.dependencyGroupId() != null && a.plugin() >= 0) {
                        plugins.get(a.plugin()).addDependency(dependency3(a.dependencyGroupId(),
                                a.dependencyArtifactId(), a.version(), a.dependencyType(), a.dependencyClassifier(), false, a.copied()));
                        continue;
                    }
                    Plugin plugin = new Plugin();
                    plugin.setGroupId(a.groupId());
                    plugin.setArtifactId(a.artifactId());
                    if (a.dependencyGroupId() != null) {
                        plugin.setVersion(null);
                        plugin.addDependency(dependency3(a.dependencyGroupId(), a.dependencyArtifactId(), a.version(),
                                a.dependencyType(), a.dependencyClassifier(), false, a.copied()));
                    } else {
                        plugin.setVersion(a.version());
                    }
                    if (a.kind() == Kind.PLUGIN) {
                        build.addPlugin(plugin);
                    } else {
                        build.getPluginManagement().addPlugin(plugin);
                    }
                }
            }
        }
    }

    private static org.apache.maven.model.Build build3(org.apache.maven.model.Model model) {
        if (model.getBuild() == null) {
            model.setBuild(new org.apache.maven.model.Build());
        }
        return model.getBuild();
    }

    private static Dependency dependency3(String group, String artifact, String version, String type, String classifier,
                                          boolean imported, Copied copied) {
        Dependency d = new Dependency();
        d.setGroupId(group);
        d.setArtifactId(artifact);
        d.setVersion(version);
        if (type != null && !type.isEmpty() && !type.equals("jar")) {
            d.setType(type);
        }
        if (classifier != null && !classifier.isEmpty()) {
            d.setClassifier(classifier);
        }
        if (copied.scope() != null) {
            d.setScope(copied.scope());
        } else if (imported) {
            d.setScope("import");
        }
        if (copied.optional() != null) {
            d.setOptional(copied.optional());
        }
        if (copied.systemPath() != null) {
            d.setSystemPath(copied.systemPath());
        }
        for (List<String> e : copied.exclusions()) {
            org.apache.maven.model.Exclusion exclusion = new org.apache.maven.model.Exclusion();
            exclusion.setGroupId(e.get(0));
            exclusion.setArtifactId(e.get(1));
            d.addExclusion(exclusion);
        }
        return d;
    }

    /** The whitespace a line starts with up to {@code element}'s tag, or nothing where it is not whitespace alone. */
    private static String indent(String text, PomText.Element element) {
        int tag = element.start;
        int line = text.lastIndexOf('\n', tag) + 1;
        String indent = text.substring(line, tag);
        return indent.isBlank() ? indent : "";
    }

    /**
     * Refuses by name a project released at {@code version}, which is no SNAPSHOT, whose POM names a SNAPSHOT,
     * as Maven's release plugin refuses one ({@code CheckDependencySnapshotsPhase}): its parent, its
     * dependencies, its build plugins, its report plugins and its build extensions, as Maven built them; and,
     * besides, what its own POM manages (dependencies and plugins), which it publishes: what it inherits is its
     * parent's to answer for.
     */
    static void snapshots(MavenProject project, String version) {
        if (version == null || ArtifactUtils.isSnapshot(version)) {
            return;
        }
        org.apache.maven.model.Model model = project.getModel();
        org.apache.maven.model.Model own = project.getOriginalModel() == null ? new org.apache.maven.model.Model()
                : project.getOriginalModel();
        List<String> named = new ArrayList<>();
        if (model.getParent() != null) {
            snapshot(named, model.getParent().getGroupId(), model.getParent().getArtifactId(), model.getParent().getVersion(), "its parent");
        }
        model.getDependencies().forEach(d -> snapshot(named, d, "a dependency"));
        if (model.getBuild() != null) {
            model.getBuild().getPlugins().forEach(p -> snapshot(named, p.getGroupId(), p.getArtifactId(), p.getVersion(), "a plugin"));
            model.getBuild().getExtensions().forEach(e -> snapshot(named, e.getGroupId(), e.getArtifactId(), e.getVersion(),
                    "a build extension"));
        }
        if (model.getReporting() != null) {
            model.getReporting().getPlugins().forEach(p -> snapshot(named, p.getGroupId(), p.getArtifactId(), p.getVersion(),
                    "a report plugin"));
        }
        Set<String> managed = new java.util.HashSet<>();
        if (own.getDependencyManagement() != null) {
            own.getDependencyManagement().getDependencies().forEach(d -> managed.add(d.getManagementKey()));
        }
        if (model.getDependencyManagement() != null) {
            model.getDependencyManagement().getDependencies().stream()
                    .filter(d -> managed.contains(d.getManagementKey()))
                    .forEach(d -> snapshot(named, d, "a dependency it manages"));
        }
        Set<String> plugins = new java.util.HashSet<>();
        if (own.getBuild() != null && own.getBuild().getPluginManagement() != null) {
            own.getBuild().getPluginManagement().getPlugins().forEach(p -> plugins.add(p.getKey()));
        }
        if (model.getBuild() != null && model.getBuild().getPluginManagement() != null) {
            model.getBuild().getPluginManagement().getPlugins().stream().filter(p -> plugins.contains(p.getKey()))
                    .forEach(p -> snapshot(named, p.getGroupId(), p.getArtifactId(), p.getVersion(), "a plugin it manages"));
        }
        if (!named.isEmpty()) {
            throw new Resolution.Refused("snapshot-reference", "the project " + project.getGroupId() + ":"
                    + project.getArtifactId() + " is released at " + version + ", and its POM names "
                    + String.join(", ", named.stream().distinct().toList()) + ". What is released names no "
                    + "SNAPSHOT: release what it names too, or name a release of it.");
        }
    }

    private static void snapshot(List<String> named, Dependency d, String what) {
        snapshot(named, d.getGroupId(), d.getArtifactId(), d.getVersion(), what);
    }

    private static void snapshot(List<String> named, String groupId, String artifactId, String version, String what) {
        if (version != null && ArtifactUtils.isSnapshot(version)) {
            named.add(groupId + ":" + artifactId + ":" + version + " (" + what + ")");
        }
    }

    /** The file Maven names as where it read something (a path, or a {@code file:} URI); {@code null} for none. */
    static Path fileOf(String location) {
        try {
            return real(location.startsWith("file:") ? Path.of(java.net.URI.create(location)) : Path.of(location));
        } catch (RuntimeException notAFile) {
            return null;
        }
    }

    /**
     * Refuses by name a project whose effective model, as Maven built it with the mapping, still names a mapped
     * project at the version it moves from: a place the mapping did not reach, which would build and publish
     * what is no release.
     */
    void unreached(MavenProject project) {
        org.apache.maven.model.Model model = project.getModel();
        List<String> named = new ArrayList<>();
        if (model.getParent() != null) {
            unreached(named, model.getParent().getGroupId(), model.getParent().getArtifactId(), model.getParent().getVersion(), "its parent");
        }
        model.getDependencies().forEach(d -> unreached(named, d.getGroupId(), d.getArtifactId(), d.getVersion(), "a dependency"));
        if (model.getDependencyManagement() != null) {
            model.getDependencyManagement().getDependencies().forEach(d -> unreached(named, d.getGroupId(),
                    d.getArtifactId(), d.getVersion(), "a managed dependency"));
        }
        if (model.getBuild() != null) {
            List<Plugin> plugins = new ArrayList<>(model.getBuild().getPlugins());
            if (model.getBuild().getPluginManagement() != null) {
                plugins.addAll(model.getBuild().getPluginManagement().getPlugins());
            }
            for (Plugin plugin : plugins) {
                unreached(named, plugin.getGroupId(), plugin.getArtifactId(), plugin.getVersion(), "a plugin");
                plugin.getDependencies().forEach(d -> unreached(named, d.getGroupId(), d.getArtifactId(), d.getVersion(),
                        "a plugin's dependency"));
            }
            model.getBuild().getExtensions().forEach(e -> unreached(named, e.getGroupId(), e.getArtifactId(),
                    e.getVersion(), "a build extension"));
        }
        if (!named.isEmpty()) {
            throw new Resolution.Refused("version-mapping", "the project " + project.getGroupId() + ":"
                    + project.getArtifactId() + " still names " + String.join(", ", named.stream().distinct().toList())
                    + ", at the version a release moves it from: the mapping did not reach where Maven read it.");
        }
        Path pom = real(source(project.getFile()).toPath());
        Map<String, String> wanted = expected.getOrDefault(pom, Map.of());
        Map<String, Read> before = asWrittenFacts.getOrDefault(pom, Map.of());
        Set<String> lineage = lineageIds.getOrDefault(pom, Set.of());
        Map<String, Read> after = facts(model);
        List<String> otherwise = new ArrayList<>();
        // What Maven says where it read: as the mapping decided.
        for (Map.Entry<String, String> e : wanted.entrySet()) {
            if (e.getKey().startsWith("IMPORT/")) {
                continue;
            }
            Read read = after.get(e.getKey());
            if (read != null && !java.util.Objects.equals(read.version(), e.getValue())) {
                otherwise.add(e.getKey() + " at " + read.version() + ", not " + e.getValue());
            }
        }
        // What it imports: each BOM Maven imported as written, at its version mapped, and none else, known by the file
        // or model Maven read it in.
        Map<String, Set<String>> wasImported = imported(before, lineage, false);
        Map<String, Set<String>> nowImported = imported(after, lineage, true);
        for (Map.Entry<String, Set<String>> e : nowImported.entrySet()) {
            Set<String> was = wasImported.get(e.getKey());
            if (was != null && !was.equals(e.getValue())) {
                otherwise.add(e.getKey() + " imported at " + e.getValue() + ", where the mapping makes it " + was);
            }
        }
        // And all else as it was: a dependency's scope, whether it is optional and its exclusions, and the BOM an
        // imported entry is managed by; but where Maven reads that BOM from another file than as written (a release
        // of it), which may say otherwise.
        Map<String, Set<Path>> wasFiles = providers(before, lineage);
        Map<String, Set<Path>> nowFiles = providers(after, lineage);
        for (Map.Entry<String, Read> e : after.entrySet()) {
            Read was = before.get(e.getKey());
            Read now = e.getValue();
            if (was == null || !(e.getKey().startsWith("DEPENDENCY/") || e.getKey().startsWith("MANAGED/"))) {
                continue;
            }
            String wasFrom = ga(was.fromId());
            boolean imported = wasFrom != null && !lineage.contains(wasFrom);
            if (imported && !wasFrom.equals(ga(now.fromId()))) {
                // Another BOM manages it now: the order of the imports is not Maven's as written.
                otherwise.add(e.getKey() + " is managed by " + ga(now.fromId()) + " where it was by " + wasFrom);
                continue;
            }
            if (imported && !java.util.Objects.equals(wasFiles.get(wasFrom), nowFiles.get(wasFrom))) {
                // The same BOM, read at another version or from another file: what it says of the entry is its own.
                continue;
            }
            if (!java.util.Objects.equals(was.scope(), now.scope()) || !java.util.Objects.equals(was.optional(), now.optional())
                    || !java.util.Objects.equals(was.exclusions(), now.exclusions())) {
                otherwise.add(e.getKey() + " is " + now.scope() + "/" + now.optional() + "/" + now.exclusions()
                        + " where it was " + was.scope() + "/" + was.optional() + "/" + was.exclusions());
            }
        }
        if (!otherwise.isEmpty()) {
            throw new Resolution.Refused("version-mapping", "the project " + project.getGroupId() + ":"
                    + project.getArtifactId() + " reads otherwise than the mapping decided: "
                    + String.join(", ", otherwise) + ".");
        }
    }

    /**
     * The BOMs a project's managed entries come from, by groupId:artifactId, at the versions Maven read them at: of a
     * reactor project, the version as written ({@code mapped} false, through the mapping) or as mapped; else as its
     * model says.
     */
    private Map<String, Set<String>> imported(Map<String, Read> facts, Set<String> lineage, boolean mapped) {
        Map<String, Set<String>> out = new HashMap<>();
        for (Map.Entry<String, Read> e : facts.entrySet()) {
            Read read = e.getValue();
            String[] id = read.fromId() == null ? new String[0] : read.fromId().split(":");
            if (!e.getKey().startsWith("MANAGED/") || id.length != 3 || lineage.contains(id[0] + ":" + id[1])) {
                continue;
            }
            Project bom = read.fromFile() == null ? null : projectsByPom.get(read.fromFile());
            String version = bom == null ? id[2] : mapped ? moving.getOrDefault(bom.pom(), bom.version()) : bom.version();
            if (!mapped) {
                version = targets.getOrDefault(id[0] + ":" + id[1] + ":" + version, version);
            }
            out.computeIfAbsent(id[0] + ":" + id[1], k -> new java.util.TreeSet<>()).add(version);
        }
        return out;
    }

    /** The files each BOM a project's managed entries come from was read from, by its groupId:artifactId. */
    private static Map<String, Set<Path>> providers(Map<String, Read> facts, Set<String> lineage) {
        Map<String, Set<Path>> out = new HashMap<>();
        for (Read read : facts.values()) {
            String from = ga(read.fromId());
            if (from != null && !lineage.contains(from) && read.fromFile() != null) {
                out.computeIfAbsent(from, k -> new java.util.HashSet<>()).add(read.fromFile());
            }
        }
        return out;
    }

    private static String ga(String modelId) {
        if (modelId == null) {
            return null;
        }
        String[] id = modelId.split(":");
        return id.length >= 2 ? id[0] + ":" + id[1] : null;
    }

    /** What a Maven 3.9 model (or Maven 4's, as Maven 3.9's API shows it) says of each entry of a key. */
    static Map<String, Read> facts(org.apache.maven.model.Model model) {
        Map<String, Read> out = new LinkedHashMap<>();
        model.getDependencies().forEach(d -> out.put("DEPENDENCY/" + key(d), read(d)));
        if (model.getDependencyManagement() != null) {
            model.getDependencyManagement().getDependencies().forEach(d -> out.put("MANAGED/" + key(d), read(d)));
        }
        if (model.getBuild() != null) {
            plugins(out, "PLUGIN/", model.getBuild().getPlugins());
            if (model.getBuild().getPluginManagement() != null) {
                plugins(out, "MANAGED_PLUGIN/", model.getBuild().getPluginManagement().getPlugins());
            }
            model.getBuild().getExtensions().forEach(e -> out.put("EXTENSION/" + e.getGroupId() + ":" + e.getArtifactId(),
                    new Read(e.getVersion(), null, null, null, sourceId(e.getLocation("version")), sourceFile(e.getLocation("version")))));
        }
        return out;
    }

    private static Read read(Dependency d) {
        org.apache.maven.model.InputLocation at = d.getLocation("version");
        List<String> exclusions = new ArrayList<>();
        d.getExclusions().forEach(e -> exclusions.add(e.getGroupId() + ":" + e.getArtifactId()));
        java.util.Collections.sort(exclusions);
        return new Read(d.getVersion(), d.getScope(), d.getOptional(), String.join(",", exclusions), sourceId(at),
                sourceFile(at));
    }

    private static String sourceId(org.apache.maven.model.InputLocation at) {
        return at == null || at.getSource() == null ? null : at.getSource().getModelId();
    }

    private static Path sourceFile(org.apache.maven.model.InputLocation at) {
        return at == null || at.getSource() == null || at.getSource().getLocation() == null ? null
                : fileOf(at.getSource().getLocation());
    }

    private static String key(Dependency d) {
        return d.getGroupId() + ":" + d.getArtifactId() + ":" + (d.getType() == null ? "jar" : d.getType()) + ":"
                + (d.getClassifier() == null ? "" : d.getClassifier());
    }

    private static void plugins(Map<String, Read> out, String kind, List<Plugin> plugins) {
        for (Plugin plugin : plugins) {
            String key = plugin.getGroupId() + ":" + plugin.getArtifactId();
            out.put(kind + key, new Read(plugin.getVersion(), null, null, null, sourceId(plugin.getLocation("version")),
                    sourceFile(plugin.getLocation("version"))));
            plugin.getDependencies().forEach(d -> out.put(kind + key + "/" + key(d), read(d)));
        }
    }

    private void unreached(List<String> named, String groupId, String artifactId, String version, String what) {
        String key = groupId + ":" + artifactId + ":" + version;
        String to = targets.get(key);
        if (to != null && !to.equals(version)) {
            named.add(key + " (" + what + ")");
        }
    }

    /** A file by its real path where it exists, so that a link and its target are one POM. */
    static Path real(Path file) {
        Path absolute = file.toAbsolutePath().normalize();
        try {
            return Files.exists(absolute) ? absolute.toRealPath() : absolute;
        } catch (IOException e) {
            return absolute;
        }
    }

    /** A POM file or a directory holding {@code pom.xml}, by its real path. */
    static Path pomOf(File fileOrDirectory) {
        Path path = real(fileOrDirectory.toPath());
        return Files.isDirectory(path) ? path.resolve("pom.xml") : path;
    }
}
