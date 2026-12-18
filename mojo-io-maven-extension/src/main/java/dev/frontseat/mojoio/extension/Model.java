package dev.frontseat.mojoio.extension;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.artifact.handler.ArtifactHandler;
import org.apache.maven.artifact.handler.manager.ArtifactHandlerManager;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.lifecycle.LifeCyclePluginAnalyzer;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/**
 * A project as the {@code mojo-io-model} format says it: what Maven's effective model and its reactor order
 * say of it, and, where the model gives an execution no phase, what the descriptor of a plugin from outside
 * says. No build plan is calculated and no plugin of the reactor is read, so a reactor that builds a plugin
 * it uses is described before that plugin is built.
 */
@Named
@Singleton
public class Model {

    /** The phases of the default lifecycle, in order, as Maven 3 names them; Maven 4's are read through them. */
    static final List<String> PHASES = List.of("validate", "initialize", "generate-sources", "process-sources",
            "generate-resources", "process-resources", "compile", "process-classes", "generate-test-sources",
            "process-test-sources", "generate-test-resources", "process-test-resources", "test-compile",
            "process-test-classes", "test", "prepare-package", "package", "pre-integration-test", "integration-test",
            "post-integration-test", "verify", "install", "deploy");

    /**
     * Maven 4's phases that no phase of Maven 3 is named as ({@code org.apache.maven.api.Lifecycle.Phase}),
     * each where it runs among Maven 3's: {@code unit-test} as {@code test}; {@code ready} after the compile
     * ({@code process-classes} is Maven 4's {@code after:compile}, which leaves {@code ready} out), so as the
     * first phase after it; {@code build} after {@code package}, so as the first phase after that.
     */
    private static final Map<String, String> MAVEN4 = Map.of("ready", "generate-test-sources", "unit-test", "test",
            "build", "pre-integration-test");

    /** The goals that make the archive a packaging binds to package, whose configuration says where it goes. */
    private static final Set<String> ARCHIVES = Set.of("jar", "war", "ear", "ejb", "rar");

    /** Where an upstream project's compiled classes are enough: its main artifact, plainly. */
    static final String COMPILED = "process-classes";

    private static final String PACKAGED = "package";

    /** The parameters Maven's jar, war, ear, ejb and rar plugins name where their archive goes, and how. */
    private static final List<String> ARCHIVE_PARAMETERS = List.of("outputDirectory", "finalName", "classifier");

    private static final LifecycleModel LIFECYCLE = LifecycleModel.builtin();

    private final LifeCyclePluginAnalyzer lifecycles;
    private final ArtifactHandlerManager handlers;
    private final org.apache.maven.plugin.BuildPluginManager plugins;

    @Inject
    public Model(LifeCyclePluginAnalyzer lifecycles, ArtifactHandlerManager handlers,
                 org.apache.maven.plugin.BuildPluginManager plugins) {
        this.lifecycles = lifecycles;
        this.handlers = handlers;
        this.plugins = plugins;
    }

    /** The project as the format says it, with paths relative to {@code root}; {@code resolved} is added apart. */
    Map<String, Object> describe(MavenSession session, MavenProject project, Path root) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", id(project));
        p.put("version", project.getVersion());
        p.put("path", relative(root, project.getBasedir().toPath()));
        p.put("packaging", project.getPackaging());
        List<String> poms = new ArrayList<>();
        for (MavenProject cur = project; cur != null && cur.getFile() != null; cur = cur.getParent()) {
            Path pom = VersionMapping.source(cur.getFile()).toPath().toAbsolutePath().normalize();
            if (!pom.startsWith(root)) {
                break;
            }
            poms.add(relative(root, pom));
        }
        p.put("poms", poms);
        Path build = Path.of(project.getBuild().getDirectory()).toAbsolutePath().normalize();
        p.put("buildDirectory", relative(root, build));
        p.put("artifact", artifact(project, root));
        p.put("deploy", deploy(project));
        p.put("upstream", upstream(session, project));
        p.put("executions", executions(session, project));
        p.put("inputs", inputs(project, root, build));
        return p;
    }

    static String id(MavenProject project) {
        return project.getGroupId() + ":" + project.getArtifactId();
    }

    /** {@code path} relative to {@code root}, {@code /}-separated, {@code ""} for the root itself. */
    static String relative(Path root, Path path) {
        return root.relativize(path.toAbsolutePath().normalize()).toString().replace(File.separatorChar, '/');
    }

    /** Where a deploy of the project publishes its releases, as its effective model says, or {@code null}. */
    static Map<String, Object> deploy(MavenProject project) {
        var distribution = project.getModel().getDistributionManagement();
        if (distribution == null || distribution.getRepository() == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", distribution.getRepository().getId());
        out.put("url", distribution.getRepository().getUrl());
        return out;
    }

    /**
     * The file the project's packaging leaves as its main artifact, predicted from its model: the extension of
     * the packaging's artifact handler, and the directory, name and classifier the package execution the
     * packaging binds ({@code default-<goal>}) is configured with, else the build's directory and final name.
     * {@code null} where the packaging binds nothing to package, where the project binds that execution to
     * another phase or to none, where it is classified (what it writes is attached, and no main artifact),
     * or where the model leaves a parameter to the plugin to say.
     */
    Map<String, Object> artifact(MavenProject project, Path root) {
        Set<Plugin> mapped = lifecycles.getPluginsBoundByDefaultToAllLifecycles(project.getPackaging());
        if (mapped == null) {
            return null;
        }
        Xpp3Dom configuration = null;
        boolean bound = false;
        for (Plugin plugin : mapped) {
            for (PluginExecution execution : plugin.getExecutions()) {
                if (!PACKAGED.equals(execution.getPhase())) {
                    continue;
                }
                Plugin own = project.getPlugin(plugin.getGroupId() + ":" + plugin.getArtifactId());
                PluginExecution configured = own == null ? null : own.getExecutionsAsMap().get(execution.getId());
                if (configured != null && configured.getPhase() != null && !configured.getPhase().isBlank()
                        && !PACKAGED.equals(configured.getPhase().trim())) {
                    continue; // the project binds it elsewhere, or to none: it packages nothing then
                }
                bound = true;
                // Where the archive goes is said by the goal that makes it, not by another bound at package
                // (the plugin plugin's addPluginArtifactMetadata has an outputDirectory of its own).
                if (!execution.getGoals().stream().anyMatch(ARCHIVES::contains)) {
                    continue;
                }
                Object written = configured != null && configured.getConfiguration() != null
                        ? configured.getConfiguration() : own == null ? null : own.getConfiguration();
                if (written instanceof Xpp3Dom dom) {
                    configuration = dom;
                }
            }
        }
        if (!bound) {
            return null;
        }
        Map<String, String> parameters = new HashMap<>();
        for (String name : ARCHIVE_PARAMETERS) {
            Xpp3Dom child = configuration == null ? null : configuration.getChild(name);
            String value = child == null || child.getValue() == null ? null : child.getValue().trim();
            if (value != null && !value.isEmpty()) {
                if (value.contains("${")) {
                    return null;
                }
                parameters.put(name, value);
            }
        }
        if (parameters.containsKey("classifier")) {
            return null;
        }
        ArtifactHandler handler = handlers.getArtifactHandler(project.getPackaging());
        String extension = handler == null || handler.getExtension() == null ? project.getPackaging()
                : handler.getExtension();
        Path directory = project.getBasedir().toPath().resolve(
                parameters.getOrDefault("outputDirectory", project.getBuild().getDirectory()));
        String name = parameters.getOrDefault("finalName", project.getBuild().getFinalName());
        if (name.contains("${") || project.getBuild().getDirectory().contains("${")) {
            return null; // a property no model defines, which a mojo may set as the build runs
        }
        Map<String, Object> artifact = new LinkedHashMap<>();
        artifact.put("path", relative(root, directory.resolve(name + "." + extension)));
        artifact.put("extension", extension);
        return artifact;
    }

    /**
     * Every project of the reactor {@code project} needs, however far, each once, in reactor order, with why
     * ({@code as}) and the phase of it that must be done ({@code needs}, {@code null} for all it binds):
     * <ul>
     *   <li>{@code dependency}: a dependency, of any scope, and what that brings with it at compile and at
     *       run time; its classes where its main artifact is plain, its package where it is attached, an
     *       archive or replaced (the Shade plugin's), and the phase it is replaced by;</li>
     *   <li>{@code plugin}: a build plugin of the project, or of a project it needs, or a dependency of one,
     *       and what each needs at run time: Maven loads them packaged;</li>
     *   <li>{@code configuration}: a project a plugin's configuration names by its coordinate, and what it
     *       needs;</li>
     *   <li>{@code parent}: a parent of the project or of a project it needs;</li>
     *   <li>{@code maven}: a project Maven puts before it for a reason of no model's (a build extension's,
     *       as Tycho's).</li>
     * </ul>
     */
    List<Object> upstream(MavenSession session, MavenProject project) {
        Map<String, MavenProject> reactor = new LinkedHashMap<>();
        for (MavenProject p : session.getProjects()) {
            reactor.put(id(p), p);
        }
        Map<String, Entry> entries = new LinkedHashMap<>();
        String own = id(project);

        // Dependencies, every scope of the project's own, and compile and runtime of theirs.
        Deque<MavenProject> queue = new ArrayDeque<>(List.of(project));
        Set<String> walked = new LinkedHashSet<>();
        while (!queue.isEmpty()) {
            MavenProject next = queue.poll();
            boolean direct = next == project;
            for (Dependency d : next.getDependencies()) {
                String id = d.getGroupId() + ":" + d.getArtifactId();
                String scope = d.getScope() == null || d.getScope().isBlank() ? "compile" : d.getScope();
                if (!built(reactor.get(id), d.getVersion()) || id.equals(own)
                        || !direct && !Set.of("compile", "runtime").contains(scope)) {
                    continue;
                }
                Map<String, Object> dependency = new HashMap<>();
                dependency.put("type", d.getType() == null ? "jar" : d.getType());
                dependency.put("classifier", d.getClassifier() == null || d.getClassifier().isBlank() ? null
                        : d.getClassifier());
                dependency.put("replacedAt", Upstream.replacedAt(reactor.get(id), LIFECYCLE));
                String needs = phase(Upstream.upstreamPhase(dependency, "ready"));
                entries.computeIfAbsent(id, k -> new Entry("dependency", direct ? scope : null, needs)).need(needs);
                if (walked.add(id)) {
                    queue.add(reactor.get(id));
                }
            }
        }

        // What Maven puts before it, however far: the projects the reactor's -am builds with it.
        List<MavenProject> before = session.getProjectDependencyGraph().getUpstreamProjects(project, true);
        Set<String> needed = new LinkedHashSet<>(entries.keySet());
        before.forEach(p -> needed.add(id(p)));

        // Projects a plugin's configuration names, and what Maven puts before each: in the reactor of every
        // action of the project, so their plugins are loaded too.
        Set<String> references = new LinkedHashSet<>(Upstream.configurationReferences(project, reactor.keySet()));
        for (String id : new ArrayList<>(references)) {
            session.getProjectDependencyGraph().getUpstreamProjects(reactor.get(id), true)
                    .forEach(p -> references.add(id(p)));
        }
        references.remove(own);
        needed.addAll(references);

        // Plugins of the project and of every project it needs, packaged with what they need at run time: a
        // plugin of the reactor's coordinate and version, which is the reactor's (another version of it is
        // from outside, as Maven's ProjectSorter draws no edge to it).
        Set<String> plugins = new LinkedHashSet<>();
        List<MavenProject> users = new ArrayList<>(List.of(project));
        needed.forEach(id -> {
            if (reactor.containsKey(id)) {
                users.add(reactor.get(id));
            }
        });
        for (MavenProject user : users) {
            for (Plugin plugin : user.getBuildPlugins()) {
                Map<String, String> ids = new LinkedHashMap<>();
                ids.put(plugin.getGroupId() + ":" + plugin.getArtifactId(), plugin.getVersion());
                plugin.getDependencies().forEach(d -> ids.put(d.getGroupId() + ":" + d.getArtifactId(), d.getVersion()));
                ids.forEach((id, version) -> {
                    if (built(reactor.get(id), version) && !id.equals(own)) {
                        plugins.add(id);
                    }
                });
            }
        }
        for (String id : new ArrayList<>(plugins)) {
            plugins.addAll(runtime(reactor.get(id), reactor));
        }
        plugins.remove(own);
        for (String id : plugins) {
            // A plugin that is also a dependency is said as a plugin: Maven loads it packaged, and a tool
            // hands it as one.
            entries.computeIfAbsent(id, k -> new Entry("plugin", null, PACKAGED)).need(PACKAGED);
            entries.get(id).as = "plugin";
        }

        for (String id : references) {
            entries.computeIfAbsent(id, k -> new Entry("configuration", null, null)).need(null);
        }

        // The rest Maven puts before it: parents, else what a build extension added.
        Set<String> parents = new LinkedHashSet<>();
        for (MavenProject user : users) {
            for (MavenProject parent = user.getParent(); parent != null; parent = parent.getParent()) {
                parents.add(id(parent));
            }
        }
        for (MavenProject p : before) {
            String id = id(p);
            if (!entries.containsKey(id)) {
                entries.put(id, new Entry(parents.contains(id) ? "parent" : "maven", null, null));
            } else if (parents.contains(id)) {
                entries.get(id).need(null);
            }
        }

        List<Object> out = new ArrayList<>();
        for (String id : reactor.keySet()) {
            Entry e = entries.get(id);
            if (e == null) {
                continue;
            }
            Map<String, Object> u = new LinkedHashMap<>();
            u.put("id", id);
            u.put("as", e.as);
            if (e.scope != null) {
                u.put("scope", e.scope);
            }
            u.put("needs", e.needs);
            out.add(u);
        }
        return out;
    }

    /**
     * Whether {@code project}, of the reactor, is what a plugin or a plugin's dependency of {@code version}
     * names: none where no version is written, which Maven then takes as the reactor's.
     */
    static boolean built(MavenProject project, String version) {
        return project != null && (version == null || version.isBlank() || version.trim().equals(project.getVersion()));
    }

    /** The projects of the reactor {@code project} brings at run time, however far: compile and runtime scope. */
    private static Set<String> runtime(MavenProject project, Map<String, MavenProject> reactor) {
        Set<String> seen = new LinkedHashSet<>();
        Deque<MavenProject> queue = new ArrayDeque<>(List.of(project));
        while (!queue.isEmpty()) {
            for (Dependency d : queue.poll().getDependencies()) {
                String id = d.getGroupId() + ":" + d.getArtifactId();
                String scope = d.getScope() == null || d.getScope().isBlank() ? "compile" : d.getScope();
                if (built(reactor.get(id), d.getVersion()) && Set.of("compile", "runtime").contains(scope)
                        && seen.add(id)) {
                    queue.add(reactor.get(id));
                }
            }
        }
        return seen;
    }

    /** Why a project is upstream, and the latest phase of it needed; {@code null} needs everything. */
    private static final class Entry {
        String as;
        final String scope;
        String needs;
        boolean all;

        Entry(String as, String scope, String needs) {
            this.as = as;
            this.scope = scope;
            this.needs = needs;
            this.all = needs == null;
        }

        void need(String phase) {
            if (all) {
                return;
            }
            if (phase == null) {
                all = true;
                needs = null;
            } else if (index(phase) > index(needs)) {
                needs = phase;
            }
        }
    }

    /** Maven 4's names of the tree phases {@link Upstream} speaks of, said as Maven 3 says them. */
    private static String phase(String phase) {
        return "ready".equals(phase) ? COMPILED : phase;
    }

    /** Where a phase is in the default lifecycle, by Maven 3's name or Maven 4's; -1 for none of it. */
    static int index(String phase) {
        if (phase == null) {
            return -1;
        }
        phase = phase.trim();
        // Maven 4 orders executions of one phase by a priority after it (package[100]).
        int priority = phase.indexOf('[');
        if (priority > 0 && phase.endsWith("]")) {
            phase = phase.substring(0, priority);
        }
        String maven4 = MAVEN4.get(phase);
        if (maven4 != null) {
            phase = maven4;
        }
        int at = PHASES.indexOf(phase);
        if (at >= 0) {
            return at;
        }
        // A hook of Maven 4 that a phase of Maven 3 is an alias of is where that phase is
        // (before:integration-test is pre-integration-test); another hook is where its phase is.
        for (Map.Entry<String, String> alias : LifecycleModel.BUILTIN_ALIASES.entrySet()) {
            if (alias.getValue().equals(phase)) {
                return PHASES.indexOf(alias.getKey());
            }
        }
        if (phase.startsWith("before:") || phase.startsWith("after:") || phase.startsWith("at:")) {
            return index(phase.substring(phase.indexOf(':') + 1));
        }
        String tree = LIFECYCLE.treePhase(phase);
        int order = LifecycleModel.EXECUTION_ORDER.indexOf(tree);
        if (order < 0) {
            return -1;
        }
        // The Maven 3 phase that ends the tree phase: everything of it is done there.
        for (int i = PHASES.size() - 1; i >= 0; i--) {
            if (LIFECYCLE.treePhase(PHASES.get(i)).equals(tree)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * The executions of the effective model, default bindings among them, as written. Where the model gives
     * one no phase, the phase its plugin's descriptor binds the goal to, where the plugin is from outside the
     * reactor and Maven can read it where it is (a fetch's repository, or online): what Maven itself takes
     * when it plans. A plugin of the reactor is never read, and one that cannot be read leaves the phase
     * {@code null}: only its descriptor says.
     */
    List<Object> executions(MavenSession session, MavenProject project) {
        List<Object> out = new ArrayList<>();
        for (Plugin plugin : project.getBuildPlugins()) {
            for (PluginExecution execution : plugin.getExecutions()) {
                for (String goal : execution.getGoals()) {
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("plugin", plugin.getGroupId() + ":" + plugin.getArtifactId());
                    e.put("version", plugin.getVersion());
                    e.put("goal", goal);
                    e.put("id", execution.getId());
                    String phase = execution.getPhase() == null || execution.getPhase().isBlank() ? null
                            : execution.getPhase().trim();
                    e.put("phase", phase != null ? phase : descriptorPhase(session, project, plugin, goal));
                    out.add(e);
                }
            }
        }
        return out;
    }

    /** The phase an external plugin's descriptor binds {@code goal} to, or {@code null} where it says none or cannot be read. */
    private String descriptorPhase(MavenSession session, MavenProject project, Plugin plugin, String goal) {
        String ga = plugin.getGroupId() + ":" + plugin.getArtifactId();
        boolean built = session.getProjects().stream().anyMatch(p -> id(p).equals(ga) && built(p, plugin.getVersion()));
        if (built || plugin.getVersion() == null || plugin.getVersion().isBlank()) {
            return null;
        }
        try {
            var descriptor = plugins.getMojoDescriptor(plugin, goal, project.getRemotePluginRepositories(),
                    session.getRepositorySession());
            String phase = descriptor == null ? null : descriptor.getPhase();
            return phase == null || phase.isBlank() ? null : phase.trim();
        } catch (Exception unreadable) {
            return null;
        }
    }

    /**
     * What a tool that cannot see what Maven reads keys the project's tasks on, from its model alone: its
     * directory, but its build directory and its modules'; its POMs; the reactor's {@code .mvn}; and every
     * path a value of its plugins' configuration names that is there, beneath the root and outside the
     * project. A mojo that reads what nothing in its configuration names, outside its project, is not seen.
     */
    static List<String> inputs(MavenProject project, Path root, Path build) {
        Path base = project.getBasedir().toPath().toAbsolutePath().normalize();
        String own = relative(root, base);
        List<String> out = new ArrayList<>();
        out.add(own.isEmpty() ? "**" : own + "/**");
        out.add("!" + relative(root, build) + "/**");
        for (String module : project.getModules()) {
            Path at = base.resolve(module).normalize();
            if (module.endsWith(".xml")) {
                at = at.getParent();
            }
            out.add("!" + relative(root, at) + "/**");
        }
        Set<String> beside = new TreeSet<>();
        for (MavenProject cur = project; cur != null && cur.getFile() != null; cur = cur.getParent()) {
            Path pom = VersionMapping.source(cur.getFile()).toPath().toAbsolutePath().normalize();
            if (pom.startsWith(root) && !pom.startsWith(base)) {
                beside.add(relative(root, pom));
            }
        }
        beside.add(".mvn/**");
        List<String> values = new ArrayList<>();
        for (Plugin plugin : project.getBuildPlugins()) {
            values(plugin.getConfiguration(), values);
            plugin.getExecutions().forEach(e -> values(e.getConfiguration(), values));
        }
        for (String value : values) {
            try {
                Path named = base.resolve(value).normalize();
                if (!named.startsWith(root) || named.startsWith(base) || named.equals(root) || !Files.exists(named)) {
                    continue;
                }
                beside.add(relative(root, named) + (Files.isDirectory(named) ? "/**" : ""));
            } catch (InvalidPathException notAPath) {
                // a value that names no path
            }
        }
        out.addAll(beside);
        return out;
    }

    private static void values(Object configuration, List<String> out) {
        if (!(configuration instanceof Xpp3Dom node)) {
            return;
        }
        String value = node.getValue();
        if (value != null && !value.isBlank() && !value.contains("${") && value.length() < 1024
                && value.indexOf('\n') < 0) {
            out.add(value.trim());
        }
        for (Xpp3Dom child : node.getChildren()) {
            values(child, out);
        }
    }
}
