package dev.frontseat.mojoio.extension;

import dev.frontseat.mojoio.spec.StateChange;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.model.Resource;
import org.apache.maven.project.MavenProject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The parts of {@link MavenProject} that mojos commonly mutate and that later mojos read. A snapshot
 * is taken before an execution and diffed afterwards; the diff is recorded in the execution's state
 * file and replayed when the execution does not run.
 *
 * <p>Changes this class cannot replay (removed source roots, changed resources, replaced attachments, a
 * project moved to another directory) make the recorded state incomplete rather than being silently
 * dropped. Changes it cannot see at all (static fields, the session, system properties in a parallel
 * build) are not held.
 */
final class ProjectState {

    private static final Logger LOG = LoggerFactory.getLogger(ProjectState.class);

    static final String COMPILE_SOURCE_ROOT = "compileSourceRoot";
    static final String TEST_COMPILE_SOURCE_ROOT = "testCompileSourceRoot";
    static final String PROPERTY = "property";
    static final String PROPERTY_REMOVED = "propertyRemoved";
    static final String ARTIFACT_FILE = "artifactFile";
    static final String ATTACHED_ARTIFACT = "attachedArtifact";
    /** The project's POM file, where a mojo set another (flatten's, shade's dependency-reduced POM). */
    static final String POM_FILE = "pomFile";
    /** A {@link #POM_FILE} record's name where the project's directory moved with the file, as setFile moves it. */
    static final String MOVED = "directory";
    /**
     * The project's original model, where a mojo set it to the model a file holds (flatten sets the flattened
     * one, which it writes and makes the project's POM file): value = that file, read again on replay.
     */
    static final String ORIGINAL_MODEL = "originalModel";
    static final String SYSTEM_PROPERTY = "systemProperty";
    static final String SYSTEM_PROPERTY_REMOVED = "systemPropertyRemoved";
    /**
     * A text value in the project context ({@code MavenProject#setContextValue}), or, named
     * {@code @<class>#<key>}, in the context of the object of that class kept there: Eclipse Tycho's
     * ReactorProject, where its mojos hand values to later ones (the Service-Component header).
     */
    static final String CONTEXT_VALUE = "contextValue";

    /** JVM and Maven runtime properties: they change for reasons unrelated to the mojo. */
    private static final java.util.List<String> JVM_PREFIXES = java.util.List.of(
            "java.", "jdk.", "sun.", "os.", "user.", "file.", "line.", "path.", "awt.", "javax.", "jna.",
            "maven.", "classworlds.", "library.", "native.", "stdout.", "stderr.", "socksProxy", "http.", "https.");

    private final List<String> compileSourceRoots;
    private final List<String> testCompileSourceRoots;
    private final List<String> resources;
    private final List<String> testResources;
    private final Map<String, String> properties;
    private final String artifactFile;
    private final Map<String, String> systemProperties;
    /** Text values of the project context, and of the contexts of objects kept in it. */
    private final Map<String, String> contextValues;
    /** The other values, by identity: replay cannot recreate them. */
    private final Map<String, Object> contextObjects;
    /** type:classifier -> file, in attachment order. */
    private final Map<String, String> attachedArtifacts;
    /** type:classifier -> the artifact's identity ({@link #identity}), in attachment order. */
    private final Map<String, String> attachedIdentities;
    private final String pomFile;
    /** The original model, by identity. */
    private final Object originalModel;
    private final String basedir;

    private ProjectState(MavenProject project, boolean trackSystemProperties) {
        compileSourceRoots = new ArrayList<>(project.getCompileSourceRoots());
        testCompileSourceRoots = new ArrayList<>(project.getTestCompileSourceRoots());
        resources = describe(project.getResources());
        testResources = describe(project.getTestResources());
        properties = new TreeMap<>();
        project.getProperties().forEach((k, v) -> properties.put(String.valueOf(k), String.valueOf(v)));
        File file = project.getArtifact() == null ? null : project.getArtifact().getFile();
        artifactFile = file == null ? null : file.getAbsolutePath();
        systemProperties = new TreeMap<>();
        (trackSystemProperties ? System.getProperties() : new java.util.Properties()).forEach((k, v) -> {
            String name = String.valueOf(k);
            if (JVM_PREFIXES.stream().noneMatch(name::startsWith)) {
                systemProperties.put(name, String.valueOf(v));
            }
        });
        contextValues = new TreeMap<>();
        contextObjects = new TreeMap<>();
        context(project).forEach((k, v) -> {
            if (v instanceof String text) {
                contextValues.put(k, text);
            } else if (v != null) {
                contextObjects.put(k, v);
                // Named by class: Tycho's key holds an identity hash, different in every JVM.
                String owner = "@" + v.getClass().getName() + "#";
                context(v).forEach((nk, nv) -> {
                    if (nv instanceof String text) {
                        contextValues.put(owner + nk, text);
                    } else if (nv != null) {
                        contextObjects.put(owner + nk, nv);
                    }
                });
            }
        });
        attachedArtifacts = new LinkedHashMap<>();
        attachedIdentities = new LinkedHashMap<>();
        for (Artifact a : project.getAttachedArtifacts()) {
            String id = attachmentId(a.getType(), a.getClassifier());
            attachedArtifacts.put(id, a.getFile() == null ? null : a.getFile().getAbsolutePath());
            attachedIdentities.put(id, identity(a));
        }
        pomFile = project.getFile() == null ? null : project.getFile().getAbsolutePath();
        originalModel = project.getOriginalModel();
        basedir = project.getBasedir() == null ? null : project.getBasedir().getAbsolutePath();
    }

    static ProjectState capture(MavenProject project) {
        return new ProjectState(project, true);
    }

    static ProjectState capture(MavenProject project, boolean systemProperties) {
        return new ProjectState(project, systemProperties);
    }

    /** Normalized records that turn {@code this} into {@code after}. */
    List<StateChange> diff(ProjectState after, PathNormalizer n) throws NotCacheableException {
        List<StateChange> records = new ArrayList<>();
        diffRoots(COMPILE_SOURCE_ROOT, compileSourceRoots, after.compileSourceRoots, records, n);
        diffRoots(TEST_COMPILE_SOURCE_ROOT, testCompileSourceRoots, after.testCompileSourceRoots, records, n);
        if (!resources.equals(after.resources) || !testResources.equals(after.testResources)) {
            throw new NotCacheableException("execution changed project resources");
        }
        for (Map.Entry<String, String> e : attachedArtifacts.entrySet()) {
            if (!Objects.equals(e.getValue(), after.attachedArtifacts.get(e.getKey()))
                    || !Objects.equals(attachedIdentities.get(e.getKey()), after.attachedIdentities.get(e.getKey()))) {
                throw new NotCacheableException("execution removed or replaced attached artifact " + e.getKey());
            }
        }
        // MavenProject.setFile moves the project's directory to the new POM's (shade's dependency-reduced POM
        // where it is written elsewhere), which replay does as it did; any other move it cannot.
        boolean followed = after.pomFile != null && after.basedir != null
                && new File(after.pomFile).getParentFile().getAbsolutePath().equals(after.basedir);
        if (!Objects.equals(basedir, after.basedir) && (!followed || Objects.equals(pomFile, after.pomFile))) {
            throw new NotCacheableException("execution moved the project's directory");
        }
        Map<String, String> changed = new LinkedHashMap<>();
        after.properties.forEach((k, v) -> {
            if (!Objects.equals(properties.get(k), v)) {
                changed.put(k, v);
            }
        });
        changed.forEach((k, v) -> records.add(new StateChange(PROPERTY, k, n.normalize(v))));
        for (String k : properties.keySet()) {
            if (!after.properties.containsKey(k)) {
                records.add(new StateChange(PROPERTY_REMOVED, k, null));
            }
        }
        after.contextValues.forEach((k, v) -> {
            if (!Objects.equals(contextValues.get(k), v)) {
                records.add(new StateChange(CONTEXT_VALUE, k, n.normalize(v)));
            }
        });
        for (String k : contextValues.keySet()) {
            if (!after.contextValues.containsKey(k)) {
                throw new NotCacheableException("execution removed context value " + k);
            }
        }
        // An object is not recorded and not replayed: Tycho keeps what it computed of a project there, and
        // a reactor of its is built project by project without them (TychoIT).
        after.contextObjects.forEach((k, v) -> {
            if (contextObjects.get(k) != v) {
                LOG.debug("[mojo-io] execution set context value {} ({}): not recorded", k, v.getClass().getName());
            }
        });
        if (!Objects.equals(artifactFile, after.artifactFile)) {
            records.add(new StateChange(ARTIFACT_FILE, "", n.normalize(after.artifactFile)));
        }
        after.systemProperties.forEach((k, v) -> {
            if (!Objects.equals(systemProperties.get(k), v)) {
                records.add(new StateChange(SYSTEM_PROPERTY, k, n.normalize(v)));
            }
        });
        for (String k : systemProperties.keySet()) {
            if (!after.systemProperties.containsKey(k)) {
                records.add(new StateChange(SYSTEM_PROPERTY_REMOVED, k, null));
            }
        }
        for (Map.Entry<String, String> e : after.attachedArtifacts.entrySet()) {
            if (!attachedArtifacts.containsKey(e.getKey())) {
                records.add(new StateChange(ATTACHED_ARTIFACT, after.attachedIdentities.get(e.getKey()),
                        n.normalize(e.getValue())));
            }
        }
        if (!Objects.equals(pomFile, after.pomFile)) {
            if (after.pomFile == null) {
                throw new NotCacheableException("execution removed the project's POM file");
            }
            records.add(new StateChange(POM_FILE, Objects.equals(basedir, after.basedir) ? "" : MOVED,
                    n.normalize(after.pomFile)));
        }
        if (originalModel != after.originalModel) {
            // Replayable only as the model a file holds: the POM file the project has now, read as it is.
            org.apache.maven.model.Model set = (org.apache.maven.model.Model) after.originalModel;
            if (set == null || after.pomFile == null || !written(set).equals(written(read(new File(after.pomFile))))) {
                throw new NotCacheableException("execution set the project's original model to one no file holds");
            }
            records.add(new StateChange(ORIGINAL_MODEL, "", n.normalize(after.pomFile)));
        }
        return records;
    }

    private static void diffRoots(String kind, List<String> before, List<String> after, List<StateChange> out,
                                  PathNormalizer n) throws NotCacheableException {
        if (!after.containsAll(before)) {
            throw new NotCacheableException("execution removed a " + kind);
        }
        for (String root : after) {
            if (!before.contains(root)) {
                out.add(new StateChange(kind, "", n.normalize(root)));
            }
        }
    }

    /** Replays normalized records onto {@code project}. */
    static void apply(List<StateChange> records, MavenProject project, PathNormalizer n) {
        for (StateChange r : records) {
            String value = n.denormalize(r.value());
            switch (r.kind()) {
                case COMPILE_SOURCE_ROOT -> project.addCompileSourceRoot(value);
                case TEST_COMPILE_SOURCE_ROOT -> project.addTestCompileSourceRoot(value);
                case PROPERTY -> project.getProperties().setProperty(r.name(), value);
                case PROPERTY_REMOVED -> project.getProperties().remove(r.name());
                case ARTIFACT_FILE -> project.getArtifact().setFile(value == null ? null : new File(value));
                case ATTACHED_ARTIFACT -> attach(project, r.name(), value);
                case POM_FILE -> {
                    if (MOVED.equals(r.name())) {
                        project.setFile(new File(value));
                    } else {
                        project.setPomFile(new File(value));
                    }
                }
                case ORIGINAL_MODEL -> {
                    org.apache.maven.model.Model model = read(new File(value));
                    if (model == null) {
                        throw new IllegalStateException("[mojo-io] the original model recorded, " + value
                                + ", cannot be read");
                    }
                    project.setOriginalModel(model);
                }
                case SYSTEM_PROPERTY -> System.setProperty(r.name(), value);
                case SYSTEM_PROPERTY_REMOVED -> System.clearProperty(r.name());
                case CONTEXT_VALUE -> setContextValue(project, r.name(), value);
                default -> throw new IllegalStateException("Unknown state record kind " + r.kind());
            }
        }
    }

    /** Whether {@code r}'s effect is (still) visible on {@code project}. */
    static boolean holds(StateChange r, MavenProject project, PathNormalizer n) {
        String value = n.denormalize(r.value());
        return switch (r.kind()) {
            case COMPILE_SOURCE_ROOT -> project.getCompileSourceRoots().contains(value);
            case TEST_COMPILE_SOURCE_ROOT -> project.getTestCompileSourceRoots().contains(value);
            case PROPERTY -> Objects.equals(project.getProperties().getProperty(r.name()), value);
            case PROPERTY_REMOVED -> !project.getProperties().containsKey(r.name());
            case ARTIFACT_FILE -> project.getArtifact() != null && project.getArtifact().getFile() != null
                    && project.getArtifact().getFile().getAbsolutePath().equals(value);
            case ATTACHED_ARTIFACT -> project.getAttachedArtifacts().stream().anyMatch(a -> identity(a).equals(r.name()));
            case POM_FILE -> project.getFile() != null && project.getFile().getAbsolutePath().equals(value);
            case ORIGINAL_MODEL -> project.getOriginalModel() != null
                    && written(project.getOriginalModel()).equals(written(read(new File(value))));
            case SYSTEM_PROPERTY -> Objects.equals(System.getProperty(r.name()), value);
            case SYSTEM_PROPERTY_REMOVED -> System.getProperty(r.name()) == null;
            case CONTEXT_VALUE -> Objects.equals(contextValue(project, r.name()), value);
            default -> false;
        };
    }

    /**
     * The context of {@code owner} (a MavenProject, or an object kept in its context with one of its
     * own): neither has an API to list it. Empty if there is no readable {@code context} map.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> context(Object owner) {
        for (Class<?> c = owner.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            java.lang.reflect.Field f;
            try {
                f = c.getDeclaredField("context");
            } catch (NoSuchFieldException e) {
                continue;
            }
            if (!Map.class.isAssignableFrom(f.getType())) {
                return Map.of();
            }
            try {
                f.setAccessible(true);
                Map<String, Object> context = (Map<String, Object>) f.get(owner);
                return context == null ? Map.of() : new LinkedHashMap<>(context);
            } catch (ReflectiveOperationException | RuntimeException e) {
                return Map.of();
            }
        }
        return Map.of();
    }

    /** The object of class {@code className} in the project context, or {@code null}. */
    private static Object contextOwner(MavenProject project, String className) {
        for (Object v : context(project).values()) {
            if (v != null && v.getClass().getName().equals(className)) {
                return v;
            }
        }
        return null;
    }

    private static Object contextValue(MavenProject project, String name) {
        if (!name.startsWith("@")) {
            return project.getContextValue(name);
        }
        int i = name.indexOf('#');
        Object owner = contextOwner(project, name.substring(1, i));
        return owner == null ? null : context(owner).get(name.substring(i + 1));
    }

    private static void setContextValue(MavenProject project, String name, String value) {
        if (!name.startsWith("@")) {
            project.setContextValue(name, value);
            return;
        }
        int i = name.indexOf('#');
        Object owner = contextOwner(project, name.substring(1, i));
        if (owner == null) {
            throw new IllegalStateException("cannot replay context value " + name + ": no "
                    + name.substring(1, i) + " in the context of " + project.getId());
        }
        try {
            owner.getClass().getMethod("setContextValue", String.class, Object.class)
                    .invoke(owner, name.substring(i + 1), value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot replay context value " + name, e);
        }
    }

    static String attachmentId(String type, String classifier) {
        return type + ":" + (classifier == null ? "" : classifier);
    }

    /** The facts of an attached artifact Maven reads where it installs and deploys it, in a fixed order. */
    private static final List<String> FACTS = List.of("type", "classifier", "extension", "directory", "packaging",
            "language", "addedToClasspath", "includesDependencies");

    /**
     * An attached artifact's exact identity: its type and classifier, and the facts of its handler (the
     * extension its file is installed and deployed with among them), as {@code name=value} pairs joined by
     * {@code &}, each URL-encoded. Replay attaches the artifact with a handler of these facts, not with the one
     * Maven would look up for its type, which a mojo need not have used.
     */
    static String identity(Artifact a) {
        org.apache.maven.artifact.handler.ArtifactHandler h = a.getArtifactHandler();
        Map<String, String> facts = new LinkedHashMap<>();
        facts.put("type", a.getType());
        facts.put("classifier", a.getClassifier() == null ? "" : a.getClassifier());
        facts.put("extension", h == null ? a.getType() : h.getExtension());
        facts.put("directory", h == null ? null : h.getDirectory());
        facts.put("packaging", h == null ? null : h.getPackaging());
        facts.put("language", h == null ? null : h.getLanguage());
        facts.put("addedToClasspath", h == null ? null : String.valueOf(h.isAddedToClasspath()));
        facts.put("includesDependencies", h == null ? null : String.valueOf(h.isIncludesDependencies()));
        StringBuilder out = new StringBuilder();
        for (String fact : FACTS) {
            String value = facts.get(fact);
            if (value == null) {
                continue;
            }
            if (out.length() > 0) {
                out.append('&');
            }
            out.append(fact).append('=').append(java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8));
        }
        return out.toString();
    }

    /** The facts {@link #identity} wrote. */
    static Map<String, String> facts(String identity) {
        Map<String, String> facts = new LinkedHashMap<>();
        for (String pair : identity.split("&")) {
            int at = pair.indexOf('=');
            if (at <= 0 || !FACTS.contains(pair.substring(0, at))) {
                throw new IllegalStateException("not an attached artifact's identity: " + identity);
            }
            facts.put(pair.substring(0, at), java.net.URLDecoder.decode(pair.substring(at + 1),
                    java.nio.charset.StandardCharsets.UTF_8));
        }
        if (!facts.containsKey("type") || !facts.containsKey("extension")) {
            throw new IllegalStateException("not an attached artifact's identity: " + identity);
        }
        return facts;
    }

    /**
     * Attaches the artifact {@code identity} says, at {@code file}, with a handler of the facts recorded. Where
     * one of its type and classifier is attached already (replayed twice), it is pointed at the file.
     */
    private static void attach(MavenProject project, String identity, String file) {
        Map<String, String> facts = facts(identity);
        String type = facts.get("type");
        String classifier = facts.getOrDefault("classifier", "").isEmpty() ? null : facts.get("classifier");
        for (Artifact a : project.getAttachedArtifacts()) {
            if (attachmentId(a.getType(), a.getClassifier()).equals(attachmentId(type, classifier))) {
                a.setFile(new File(file));
                return;
            }
        }
        Recorded handler = new Recorded(facts.get("extension"), facts.get("directory"), classifier,
                facts.get("packaging"), Boolean.parseBoolean(facts.get("includesDependencies")), facts.get("language"),
                Boolean.parseBoolean(facts.get("addedToClasspath")));
        Artifact artifact = new org.apache.maven.artifact.DefaultArtifact(project.getGroupId(), project.getArtifactId(),
                project.getVersion(), null, type, classifier, handler);
        artifact.setFile(new File(file));
        project.addAttachedArtifact(artifact);
    }

    /**
     * The version the POM {@code file} says its project is at, as it is written: its own, or its parent's where
     * it says none; {@code null} where the file cannot be read or says neither.
     */
    static String versionOf(File file) {
        org.apache.maven.model.Model model = read(file);
        if (model == null) {
            return null;
        }
        if (model.getVersion() != null) {
            return model.getVersion();
        }
        return model.getParent() == null ? null : model.getParent().getVersion();
    }

    /** The model {@code file} holds, as Maven's reader reads it; {@code null} where it cannot be read. */
    private static org.apache.maven.model.Model read(File file) {
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(file.toPath())) {
            return new org.apache.maven.model.io.xpp3.MavenXpp3Reader().read(in, false);
        } catch (java.io.IOException | org.codehaus.plexus.util.xml.pull.XmlPullParserException e) {
            return null;
        }
    }

    /** A model as Maven's writer writes it: two models it writes alike say the same. */
    private static String written(org.apache.maven.model.Model model) {
        if (model == null) {
            return "";
        }
        java.io.StringWriter out = new java.io.StringWriter();
        try {
            new org.apache.maven.model.io.xpp3.MavenXpp3Writer().write(out, model);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return out.toString();
    }

    /** A handler of the facts a state recorded, as the one an artifact was attached with said them. */
    private record Recorded(String getExtension, String getDirectory, String getClassifier, String getPackaging,
                            boolean isIncludesDependencies, String getLanguage, boolean isAddedToClasspath)
            implements org.apache.maven.artifact.handler.ArtifactHandler {}

    private static List<String> describe(List<Resource> resources) {
        List<String> out = new ArrayList<>();
        for (Resource r : resources) {
            out.add(r.getDirectory() + "|" + r.getTargetPath() + "|" + r.getFiltering() + "|" + r.getIncludes()
                    + "|" + r.getExcludes());
        }
        return out;
    }
}
