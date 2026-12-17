package dev.frontseat.mojoio.extension;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Plugin;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.PluginResolutionException;
import org.apache.maven.plugin.internal.PluginDependenciesResolver;
import org.apache.maven.project.DefaultDependencyResolutionRequest;
import org.apache.maven.project.DependencyResolutionException;
import org.apache.maven.project.DependencyResolutionResult;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectDependenciesResolver;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.repository.ArtifactRepository;
import org.eclipse.aether.repository.LocalArtifactRequest;
import org.eclipse.aether.repository.LocalArtifactResult;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.DependencyRequest;
import org.eclipse.aether.version.VersionConstraint;

/**
 * Resolves every artifact a project's build reads ({@code mojoio.resolve}), so that one run where the
 * network is reached leaves in the local repository all that an offline build of the project then reads,
 * and lists each in the model: its coordinate, what it is for, the repository it came from and its sha256.
 *
 * <p>What a build reads is more than its dependencies and its plugins: surefire and failsafe resolve the
 * provider that runs the tests only when tests run, and the compiler resolves its annotation processor
 * path only when it compiles. Surefire is asked which provider it picks, and resolves it itself
 * ({@link #testProviders}); the annotation processors are resolved as the compiler's configuration names
 * them.
 *
 * <p>A version that floats is refused by name: a range, {@code LATEST} or {@code RELEASE} resolves to
 * whatever a repository holds when it is asked, and a SNAPSHOT from outside the reactor to whatever was
 * last deployed; neither is something a fetch can hold. So is a plugin the project names without a
 * version, which Maven resolves from the repository's metadata.
 */
@Named
@Singleton
public class Resolution {

    /** What a build reads that no fetch can hold, refused by name. */
    public static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Refused(String reason, String message) {
            super("[mojo-io] REFUSED " + reason + ": " + message);
        }
    }

    private final RepositorySystem system;
    private final ProjectDependenciesResolver projects;
    private final PluginDependenciesResolver plugins;
    private final org.apache.maven.plugin.BuildPluginManager buildPlugins;
    private final org.apache.maven.plugin.MavenPluginManager pluginManager;
    private final org.apache.maven.lifecycle.internal.LifecycleDependencyResolver lifecycle;
    private final org.apache.maven.execution.scope.internal.MojoExecutionScope scope;

    @Inject
    public Resolution(RepositorySystem system, ProjectDependenciesResolver projects, PluginDependenciesResolver plugins,
                      org.apache.maven.plugin.BuildPluginManager buildPlugins,
                      org.apache.maven.plugin.MavenPluginManager pluginManager,
                      org.apache.maven.lifecycle.internal.LifecycleDependencyResolver lifecycle,
                      org.apache.maven.execution.scope.internal.MojoExecutionScope scope) {
        this.scope = scope;
        this.buildPlugins = buildPlugins;
        this.system = system;
        this.projects = projects;
        this.plugins = plugins;
        this.pluginManager = pluginManager;
        this.lifecycle = lifecycle;
    }

    /** One artifact resolved, keyed by its coordinate and what it is for. */
    private final class Found {
        final Map<String, Map<String, Object>> entries = new TreeMap<>();
        final RepositorySystemSession session;
        final Set<String> reactor;
        final String project;

        Found(RepositorySystemSession session, Set<String> reactor, String project) {
            this.session = session;
            this.reactor = reactor;
            this.project = project;
        }

        /** Checks and records every node beneath {@code root}, its own artifact too where {@code self}. */
        void walk(DependencyNode root, boolean self, String what, String via) {
            if (self && root.getArtifact() != null) {
                visit(root, what, via);
            }
            for (DependencyNode child : root.getChildren()) {
                String through = via != null ? via : child.getArtifact() == null ? null : ga(child.getArtifact());
                visit(child, what, through);
                walk(child, false, what, through);
            }
        }

        /** Records an artifact resolved by a plugin itself, as it resolved it, from {@code from}. */
        void record(Artifact artifact, String what, String via, List<RemoteRepository> from) {
            if (artifact.isSnapshot()) {
                throw snapshot(ga(artifact) + ":" + artifact.getBaseVersion(), what + " in " + project);
            }
            String key = coordinate(artifact) + " " + what;
            if (entries.containsKey(key)) {
                return;
            }
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("coordinate", coordinate(artifact));
            e.put("for", what);
            e.put("scope", null);
            e.put("via", via);
            e.put("repository", repository(session, artifact, null, from));
            e.put("sha256", sha256(artifact.getFile().toPath()));
            e.put("path", session.getLocalRepositoryManager().getPathForLocalArtifact(artifact));
            entries.put(key, e);
        }

        private void visit(DependencyNode node, String what, String via) {
            Artifact artifact = node.getArtifact();
            if (artifact == null || reactor.contains(gav(artifact))) {
                return;
            }
            VersionConstraint constraint = node.getVersionConstraint();
            String named = node.getDependency() == null ? null : node.getDependency().getArtifact().getVersion();
            String context = (via == null || via.equals(ga(artifact)) ? "" : " through " + via) + " in " + project;
            if (constraint != null && constraint.getRange() != null) {
                throw floating(ga(artifact) + ":" + constraint, what + context);
            }
            if (metaVersion(named) || constraint != null && constraint.getVersion() != null
                    && metaVersion(constraint.getVersion().toString())) {
                throw floating(ga(artifact) + ":" + named, what + context);
            }
            if (artifact.isSnapshot()) {
                throw snapshot(ga(artifact) + ":" + artifact.getBaseVersion(), what + context);
            }
            String key = coordinate(artifact) + " " + what;
            if (entries.containsKey(key)) {
                return;
            }
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("coordinate", coordinate(artifact));
            e.put("for", what);
            e.put("scope", node.getDependency() == null || node.getDependency().getScope().isEmpty() ? null
                    : node.getDependency().getScope());
            e.put("via", via);
            ArtifactResult result = resolve(session, artifact, node.getRepositories());
            Artifact resolved = result.getArtifact();
            e.put("repository", repository(session, resolved, result.getRepository(), node.getRepositories()));
            e.put("sha256", sha256(resolved.getFile().toPath()));
            e.put("path", session.getLocalRepositoryManager().getPathForLocalArtifact(resolved));
            entries.put(key, e);
        }
    }

    /**
     * Resolves what {@code project}'s build reads and lists it, refusing what floats: its own dependencies,
     * of every scope, and, where {@code build}, what its {@code executions} read besides ({@link ModelExecutions}),
     * and the dependencies it adds to a plugin the reactor builds. {@code evaluate} evaluates an expression
     * of a mojo's configuration, as the mojo would see it.
     */
    /**
     * {@code reactor} holds each project of the reactor as {@code groupId:artifactId:version}: another
     * version of one is from outside, as Maven's ProjectSorter draws no edge to it.
     */
    public List<Object> resolve(MavenSession session, MavenProject project, List<MojoExecution> executions,
                                Set<String> reactor, Map<MojoExecution, Function<String, Object>> evaluate,
                                boolean build) {
        RepositorySystemSession repo = session.getRepositorySession();
        String id = project.getGroupId() + ":" + project.getArtifactId();
        Found found = new Found(repo, reactor, id);
        for (Dependency d : project.getDependencies()) {
            named(d.getGroupId() + ":" + d.getArtifactId(), d.getVersion(), reactor, "a dependency of " + id);
        }

        // The project's dependencies, every scope: what its classpaths are made of.
        DefaultDependencyResolutionRequest request = new DefaultDependencyResolutionRequest(project, repo);
        request.setResolutionFilter((node, parents) -> node.getArtifact() == null
                || !reactor.contains(gav(node.getArtifact())));
        DependencyResolutionResult result;
        DependencyResolutionException failed = null;
        try {
            result = projects.resolve(request);
        } catch (DependencyResolutionException e) {
            failed = e;
            result = e.getResult();
        }
        if (result != null && result.getDependencyGraph() != null) {
            found.walk(result.getDependencyGraph(), false, "dependency", null);
        }
        if (failed != null) {
            throw new IllegalStateException(failed.getMessage(), failed);
        }
        if (!build) {
            return new ArrayList<>(found.entries.values());
        }

        // What the project adds to a plugin the reactor builds: Maven puts it in the plugin's realm, beside
        // the plugin's own dependencies, which are its project's and fetched as that project's.
        for (Plugin plugin : project.getBuildPlugins()) {
            String ga = plugin.getGroupId() + ":" + plugin.getArtifactId();
            if (!reactor.contains(ga + ":" + plugin.getVersion())) {
                continue;
            }
            for (Dependency d : plugin.getDependencies()) {
                String dga = d.getGroupId() + ":" + d.getArtifactId();
                if (reactor.contains(dga + ":" + d.getVersion())) {
                    continue;
                }
                named(dga, d.getVersion(), reactor, "a dependency of the plugin " + ga + " in " + id);
                Artifact artifact = new DefaultArtifact(d.getGroupId(), d.getArtifactId(),
                        d.getClassifier() == null ? "" : d.getClassifier(), d.getType() == null ? "jar" : d.getType(),
                        d.getVersion());
                found.walk(transitive(repo, artifact, project.getRemotePluginRepositories()), true, "plugin", ga);
            }
        }

        // Each mojo's plugin, with its dependencies, as its realm is made.
        Set<String> seen = new LinkedHashSet<>();
        for (MojoExecution m : executions) {
            String key = m.getGroupId() + ":" + m.getArtifactId() + ":" + m.getVersion();
            Plugin plugin = plugin(project, m);
            if (seen.add(key)) {
                for (Dependency d : plugin.getDependencies()) {
                    named(d.getGroupId() + ":" + d.getArtifactId(), d.getVersion(), reactor,
                            "a dependency of the plugin " + m.getGroupId() + ":" + m.getArtifactId() + " in " + id);
                }
                found.walk(pluginGraph(plugin, project, repo), true, "plugin", m.getGroupId() + ":" + m.getArtifactId());
            }
            Function<String, Object> evaluator = evaluate.get(m);
            if (isTestRunner(m)) {
                for (Artifact provider : testProviders(session, project, m)) {
                    found.record(provider, "test-provider", m.getGroupId() + ":" + m.getArtifactId(),
                            project.getRemotePluginRepositories());
                }
            }
            if (isCompiler(m)) {
                for (Artifact processor : processors(m, project, evaluator)) {
                    named(processor.getGroupId() + ":" + processor.getArtifactId(), processor.getVersion(), reactor,
                            "an annotation processor of " + id);
                    // Each repository once: Maven 4's resolver refuses a list that names one twice.
                    Map<String, RemoteRepository> unique = new LinkedHashMap<>();
                    for (RemoteRepository r : project.getRemoteProjectRepositories()) {
                        unique.putIfAbsent(r.getId() + " " + r.getUrl(), r);
                    }
                    for (RemoteRepository r : project.getRemotePluginRepositories()) {
                        unique.putIfAbsent(r.getId() + " " + r.getUrl(), r);
                    }
                    List<RemoteRepository> from = new ArrayList<>(unique.values());
                    found.walk(transitive(repo, processor, from), true, "annotation-processor",
                            m.getGroupId() + ":" + m.getArtifactId());
                }
            }
        }
        return new ArrayList<>(found.entries.values());
    }

    /**
     * The test providers surefire or failsafe runs the tests with, as the plugin itself picks them
     * and resolves them: its own mojo, configured for the execution, is asked through the methods its
     * execution calls before it runs a test (setupStuff, verifyParameters, generateTestClasspath,
     * createProviders, and each provider's getProviderClasspath), which every Surefire 3 has. Which
     * provider applies, and what each brings, is never written here, so a Surefire that picks
     * otherwise is followed. One that cannot be asked so is refused by name.
     */
    private List<Artifact> testProviders(MavenSession session, MavenProject project, MojoExecution m) {
        String plugin = m.getArtifactId() + ":" + m.getVersion();
        Object mojo = null;
        boolean entered = false;
        try {
            // The test classpath, as the mojo would see it, but for the projects of the reactor, which a
            // description builds none of.
            java.util.Set<org.apache.maven.artifact.Artifact> reactor = new java.util.HashSet<>();
            for (MavenProject p : session.getProjects()) {
                reactor.add(p.getArtifact());
            }
            java.util.Collection<String> test = List.of(org.apache.maven.artifact.Artifact.SCOPE_COMPILE,
                    org.apache.maven.artifact.Artifact.SCOPE_SYSTEM, org.apache.maven.artifact.Artifact.SCOPE_PROVIDED,
                    org.apache.maven.artifact.Artifact.SCOPE_RUNTIME, org.apache.maven.artifact.Artifact.SCOPE_TEST);
            lifecycle.resolveProjectDependencies(project, test, test, session, false, reactor);
            project.setArtifactFilter(new org.apache.maven.artifact.resolver.filter.CumulativeScopeArtifactFilter(test));
            buildPlugins.getPluginRealm(session, m.getMojoDescriptor().getPluginDescriptor());
            // Configured as Maven configures a mojo it runs, in the scope of its execution.
            scope.enter();
            entered = true;
            scope.seed(MavenProject.class, project);
            scope.seed(MojoExecution.class, m);
            seedMaven4(session, project, m);
            mojo = pluginManager.getConfiguredMojo(org.apache.maven.plugin.Mojo.class, session, m);
            call(mojo, "setupStuff");
            call(mojo, "verifyParameters");
            Object classpath = call(mojo, "generateTestClasspath");
            Object providers = call(mojo, "createProviders", classpath);
            List<Artifact> out = new ArrayList<>();
            for (Object provider : (Iterable<?>) providers) {
                java.lang.reflect.Method resolved = provider.getClass().getMethod("getProviderClasspath");
                resolved.setAccessible(true);
                for (Object artifact : (Iterable<?>) resolved.invoke(provider)) {
                    out.add(org.apache.maven.RepositoryUtils.toArtifact((org.apache.maven.artifact.Artifact) artifact));
                }
            }
            return out;
        } catch (Exception e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException i && i.getCause() != null
                    ? i.getCause() : e;
            throw new Refused("test-provider", plugin + " of " + project.getGroupId() + ":" + project.getArtifactId()
                    + " could not be asked which provider it runs the tests with: " + cause);
        } finally {
            if (mojo != null) {
                pluginManager.releaseMojo(mojo, m);
            }
            if (entered) {
                try {
                    scope.exit();
                } catch (org.apache.maven.plugin.MojoExecutionException e) {
                    throw new IllegalStateException(e.getMessage(), e);
                }
            }
        }
    }

    /**
     * What Maven 4 seeds besides, in the scope of a mojo's execution (its DefaultBuildPluginManager): the
     * project and the execution of its own API. Maven 3.9 has neither, and nothing is seeded there.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void seedMaven4(MavenSession session, MavenProject project, MojoExecution m) throws ReflectiveOperationException {
        ClassLoader core = MavenSession.class.getClassLoader();
        Class<?> internal;
        try {
            internal = Class.forName("org.apache.maven.internal.impl.InternalMavenSession", false, core);
        } catch (ClassNotFoundException maven3) {
            return;
        }
        Object api = MavenSession.class.getMethod("getSession").invoke(session);
        Object v4 = internal.getMethod("from", Class.forName("org.apache.maven.api.Session", false, core)).invoke(null, api);
        Class project4 = Class.forName("org.apache.maven.api.Project", false, core);
        scope.seed(project4, internal.getMethod("getProject", MavenProject.class).invoke(v4, project));
        Class execution4 = Class.forName("org.apache.maven.api.MojoExecution", false, core);
        Object execution = Class.forName("org.apache.maven.internal.impl.DefaultMojoExecution", false, core)
                .getConstructor(internal, MojoExecution.class).newInstance(v4, m);
        scope.seed(execution4, execution);
    }

    /**
     * Calls a method of the mojo's class or of a class above it, by name, whatever its access, with
     * no arguments where it takes none, or with each given, or with an empty array for varargs alone.
     */
    static Object call(Object target, String name, Object... arguments) throws ReflectiveOperationException {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            for (java.lang.reflect.Method method : c.getDeclaredMethods()) {
                if (!method.getName().equals(name)) {
                    continue;
                }
                Object[] given = arguments;
                if (method.getParameterCount() != arguments.length) {
                    if (!(method.isVarArgs() && method.getParameterCount() == 1 && arguments.length == 0)) {
                        continue;
                    }
                    given = new Object[] {java.lang.reflect.Array.newInstance(
                            method.getParameterTypes()[0].getComponentType(), 0)};
                }
                method.setAccessible(true);
                return method.invoke(target, given);
            }
        }
        throw new NoSuchMethodException(target.getClass().getName() + "." + name);
    }

    /** The compiler's annotation processor path, each as its configuration names it. */
    private static List<Artifact> processors(MojoExecution m, MavenProject project, Function<String, Object> evaluate) {
        List<Artifact> out = new ArrayList<>();
        Xpp3Dom config = m.getConfiguration();
        Xpp3Dom paths = config == null ? null : config.getChild("annotationProcessorPaths");
        if (paths == null) {
            return out;
        }
        for (Xpp3Dom path : paths.getChildren()) {
            String g = value(path, "groupId", evaluate);
            String a = value(path, "artifactId", evaluate);
            String v = value(path, "version", evaluate);
            String type = value(path, "type", evaluate);
            String classifier = value(path, "classifier", evaluate);
            if (g == null || a == null) {
                continue;
            }
            if (v == null && project.getDependencyManagement() != null) {
                for (Dependency d : project.getDependencyManagement().getDependencies()) {
                    if (d.getGroupId().equals(g) && d.getArtifactId().equals(a)) {
                        v = d.getVersion();
                    }
                }
            }
            if (v == null) {
                throw new Refused("unversioned-plugin", "the annotation processor " + g + ":" + a + " of "
                        + project.getGroupId() + ":" + project.getArtifactId() + " has no version");
            }
            out.add(new DefaultArtifact(g, a, classifier == null ? "" : classifier, type == null ? "jar" : type, v));
        }
        return out;
    }

    private static String value(Xpp3Dom node, String name, Function<String, Object> evaluate) {
        Xpp3Dom child = node.getChild(name);
        if (child == null || child.getValue() == null || child.getValue().isBlank()) {
            return null;
        }
        Object v = evaluate == null ? child.getValue().trim() : evaluate.apply(child.getValue().trim());
        return v == null ? null : v.toString();
    }

    /** A version the project names, refused where it floats. */
    static void named(String ga, String version, Set<String> reactor, String what) {
        if (version == null || reactor.contains(ga + ":" + version.trim())) {
            return;
        }
        String v = version.trim();
        if (v.startsWith("[") || v.startsWith("(") || metaVersion(v)) {
            throw floating(ga + ":" + v, what);
        }
        if (v.endsWith("-SNAPSHOT")) {
            throw snapshot(ga + ":" + v, what);
        }
    }

    /** Plugins the project names with no version, which Maven takes from a repository's metadata. */
    static void versioned(MavenProject project) {
        for (Plugin plugin : project.getBuildPlugins()) {
            if (plugin.getVersion() == null || plugin.getVersion().isBlank()) {
                throw new Refused("unversioned-plugin", "the plugin " + plugin.getGroupId() + ":"
                        + plugin.getArtifactId() + " of " + project.getGroupId() + ":" + project.getArtifactId()
                        + " has no version, so Maven would use whichever is latest when it is asked. Give it one, in "
                        + "its <plugin> or in <pluginManagement>.");
            }
        }
    }

    /** Whether a goal aggregates, as Maven answers, which may fail. */
    interface Aggregates {
        boolean test(String task) throws Exception;
    }

    /** The plugin Maven resolves a prefix to, and whether from a repository's list of a group's plugins. */
    record Prefixed(String groupId, String artifactId, boolean repository) {}

    /**
     * Refuses a goal of {@code goals} whose plugin Maven would take, for a project of {@code projects}, from
     * what a repository's metadata says, which follows upstream and which a fetch does not keep, as Maven
     * reads a goal ({@code MojoDescriptorCreator}):
     * <ul>
     *   <li>a plugin named by its prefix ({@code prefix:goal}, {@code prefix:version:goal}, where the first
     *       part has no dot), where Maven finds the prefix not among a project's plugins but in what a
     *       repository lists of a group's plugins ({@code prefixes}, as Maven resolves one): {@code plugin-prefix};</li>
     *   <li>{@code groupId:artifactId:goal}, and {@code prefix:goal} of a plugin Maven finds among a
     *       project's plugins, where the project does not version the plugin, whose version Maven takes from
     *       a repository's metadata: {@code unversioned-plugin}.</li>
     * </ul>
     * Each is checked for each project Maven runs the goal in, as Maven resolves it: in the top-level
     * project, with the current project for the prefix where Maven 3.9 resolves it so ({@code current});
     * and, where the goal does not aggregate ({@code aggregates}, asked only once the top-level project's
     * checks have passed, so that a refused goal is never resolved), in each project of {@code projects}.
     * A phase, Maven 4's {@code before:} and {@code after:} phases among them, and a goal of four parts, are
     * not refused.
     */
    static void named(List<String> goals, MavenProject top, MavenProject current, List<MavenProject> projects,
                      java.util.function.BiFunction<String, MavenProject, Prefixed> prefixes,
                      java.util.function.Predicate<String> aggregates) {
        for (String task : goals) {
            if (task.indexOf(':') < 0 || task.startsWith("before:") || task.startsWith("after:")) {
                continue;
            }
            String[] parts = java.util.Arrays.stream(task.split(":")).filter(p -> !p.isEmpty()).toArray(String[]::new);
            if (parts.length >= 4) {
                continue;
            }
            // As Maven calculates the task's segment: the prefix with the current project, the version from the
            // top-level project's declaration.
            if (current != null && current != top) {
                goal(task, parts, current, top, prefixes);
            }
            goal(task, parts, top, top, prefixes);
            if (!aggregates.test(task)) {
                for (MavenProject project : projects) {
                    goal(task, parts, project, project, prefixes);
                }
            }
        }
    }

    /**
     * Refuses {@code task} where Maven, resolving its prefix with {@code prefixed} and its version from
     * {@code versioned}, would take its plugin from a repository's metadata.
     */
    private static void goal(String task, String[] parts, MavenProject prefixed, MavenProject versioned,
                             java.util.function.BiFunction<String, MavenProject, Prefixed> prefixes) {
        if (parts.length == 3 && parts[0].contains(".")) {
            if (!versions(versioned, parts[0], parts[1])) {
                throw new Refused("unversioned-plugin", task + " names the plugin " + parts[0] + ":" + parts[1]
                        + ", which " + versioned.getGroupId() + ":" + versioned.getArtifactId() + " does not version, "
                        + "so Maven would use whichever is latest when it is asked. Name its version, "
                        + "groupId:artifactId:version:goal, or give it one in the project.");
            }
            return;
        }
        Prefixed plugin = prefixes.apply(parts[0], prefixed);
        if (plugin == null) {
            return;
        }
        if (plugin.repository()) {
            throw new Refused("plugin-prefix", task + " names its plugin by the prefix " + parts[0] + ", which "
                    + "no plugin of " + prefixed.getGroupId() + ":" + prefixed.getArtifactId() + " has, so Maven "
                    + "reads it from what a repository lists of a group's plugins, as it lists them when asked: "
                    + "a fetch does not keep that list. Declare the plugin in the project, or name it by its "
                    + "coordinates, groupId:artifactId:version:goal.");
        }
        if (parts.length < 3 && !versions(versioned, plugin.groupId(), plugin.artifactId())) {
            throw new Refused("unversioned-plugin", task + " names by its prefix the plugin " + plugin.groupId()
                    + ":" + plugin.artifactId() + ", which " + versioned.getGroupId() + ":" + versioned.getArtifactId()
                    + " does not version, so Maven would use whichever is latest when it is asked. Give it a "
                    + "version in the project, or name it, prefix:version:goal.");
        }
    }

    /** Whether {@code project} gives the plugin a version, in its build or its plugin management. */
    private static boolean versions(MavenProject project, String groupId, String artifactId) {
        List<Plugin> plugins = new ArrayList<>(project.getBuildPlugins());
        if (project.getPluginManagement() != null) {
            plugins.addAll(project.getPluginManagement().getPlugins());
        }
        return plugins.stream().anyMatch(p -> groupId.equals(p.getGroupId()) && artifactId.equals(p.getArtifactId())
                && p.getVersion() != null && !p.getVersion().isBlank());
    }

    private static Refused floating(String what, String where) {
        return new Refused("floating-version", what + ", " + where + ", resolves to whatever a repository holds "
                + "when it is asked. Name one version.");
    }

    private static Refused snapshot(String what, String where) {
        return new Refused("snapshot", what + ", " + where + ", is whatever was last deployed. Depend on a "
                + "release, or build it in this reactor.");
    }

    private static boolean metaVersion(String v) {
        return "LATEST".equals(v) || "RELEASE".equals(v);
    }

    /**
     * A mojo that runs tests: Surefire's test goal and Failsafe's integration-test goal. Failsafe's verify
     * goal reads the reports the other left, and runs none.
     */
    static boolean isTestRunner(MojoExecution m) {
        return m.getGroupId().equals("org.apache.maven.plugins")
                && (m.getArtifactId().equals("maven-surefire-plugin") && m.getGoal().equals("test")
                        || m.getArtifactId().equals("maven-failsafe-plugin") && m.getGoal().equals("integration-test"));
    }

    private static boolean isCompiler(MojoExecution m) {
        return m.getGroupId().equals("org.apache.maven.plugins") && m.getArtifactId().equals("maven-compiler-plugin");
    }

    /** The plugin as the project declares it, with its dependencies, at the version the execution runs. */
    private static Plugin plugin(MavenProject project, MojoExecution m) {
        Plugin declared = project.getPlugin(m.getGroupId() + ":" + m.getArtifactId());
        Plugin plugin = declared != null ? declared.clone() : new Plugin();
        plugin.setGroupId(m.getGroupId());
        plugin.setArtifactId(m.getArtifactId());
        plugin.setVersion(m.getVersion());
        return plugin;
    }

    private DependencyNode pluginGraph(Plugin plugin, MavenProject project, RepositorySystemSession repo) {
        try {
            Artifact artifact = plugins.resolve(plugin, project.getRemotePluginRepositories(), repo);
            return plugins.resolve(plugin, artifact, null, project.getRemotePluginRepositories(), repo);
        } catch (PluginResolutionException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private DependencyNode transitive(RepositorySystemSession repo, Artifact artifact, List<RemoteRepository> from) {
        CollectRequest collect = new CollectRequest(new org.eclipse.aether.graph.Dependency(artifact, "runtime"), from);
        try {
            return system.resolveDependencies(repo, new DependencyRequest(collect, null)).getRoot();
        } catch (org.eclipse.aether.resolution.DependencyResolutionException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private ArtifactResult resolve(RepositorySystemSession repo, Artifact artifact, List<RemoteRepository> from) {
        try {
            return system.resolveArtifact(repo, new ArtifactRequest(artifact, from, null));
        } catch (ArtifactResolutionException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * The remote repository an artifact came from: the one resolution answers, else the one the local
     * repository recorded when it was downloaded (an offline build answers from the local repository).
     */
    private static Map<String, Object> repository(RepositorySystemSession repo, Artifact artifact,
                                                  ArtifactRepository answered, List<RemoteRepository> from) {
        RemoteRepository remote = answered instanceof RemoteRepository r ? r : null;
        if (remote == null) {
            LocalArtifactResult local = repo.getLocalRepositoryManager().find(repo,
                    new LocalArtifactRequest(artifact, from, null));
            remote = local.getRepository();
        }
        if (remote == null) {
            remote = recorded(artifact, from);
        }
        if (remote == null) {
            return null;
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", remote.getId());
        r.put("url", remote.getUrl().replaceAll("/+$", ""));
        return r;
    }

    /**
     * What {@code _remote.repositories} beside the file says it was downloaded from, among {@code from}:
     * by its id, as Maven 3.9's resolver writes it, by its id made a path segment, as resolver 2.0.13 to
     * 2.0.22 do, or by that and a sha1 of its address, as later ones do
     * ({@code PathUtils.stringToPathSegment(id)-<40 hex>}).
     */
    static RemoteRepository recorded(Artifact artifact, List<RemoteRepository> from) {
        return recorded(artifact, from, SEGMENT);
    }

    /** Resolver 2's {@code PathUtils.stringToPathSegment}, where Maven's resolver has it; resolver 1 writes the id as it is. */
    private static final UnaryOperator<String> SEGMENT = segment();

    private static UnaryOperator<String> segment() {
        try {
            java.lang.reflect.Method m = Class.forName("org.eclipse.aether.util.PathUtils", false,
                    RemoteRepository.class.getClassLoader()).getMethod("stringToPathSegment", String.class);
            return id -> {
                try {
                    return (String) m.invoke(null, id);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException(e);
                }
            };
        } catch (ClassNotFoundException | NoSuchMethodException resolver1) {
            return id -> id;
        }
    }

    /** {@link #recorded(Artifact, List)}, with {@code segment} for how the resolver writes an id as a path segment. */
    static RemoteRepository recorded(Artifact artifact, List<RemoteRepository> from, UnaryOperator<String> segment) {
        Path record = artifact.getFile().toPath().resolveSibling("_remote.repositories");
        if (!Files.isRegularFile(record)) {
            return null;
        }
        try {
            String prefix = artifact.getFile().getName() + ">";
            for (String line : Files.readAllLines(record)) {
                if (line.startsWith(prefix) && line.endsWith("=")) {
                    String id = line.substring(prefix.length(), line.length() - 1);
                    for (RemoteRepository r : from) {
                        String key = segment.apply(r.getId());
                        if (id.equals(r.getId()) || id.equals(key) || id.length() == key.length() + 41 && id.startsWith(key + "-")
                                && id.substring(key.length() + 1).matches("[0-9a-f]{40}")) {
                            return r;
                        }
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return null;
    }

    static String sha256(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            for (int n; (n = in.read(buffer)) > 0; ) {
                digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code groupId:artifactId:version}, the base version a SNAPSHOT is built at: how the reactor is keyed. */
    static String gav(Artifact a) {
        return ga(a) + ":" + a.getBaseVersion();
    }

    static String ga(Artifact a) {
        return a.getGroupId() + ":" + a.getArtifactId();
    }

    /** {@code groupId:artifactId:extension[:classifier]:version}, as Maven's resolver writes one. */
    static String coordinate(Artifact a) {
        return a.getGroupId() + ":" + a.getArtifactId() + ":" + a.getExtension()
                + (a.getClassifier().isEmpty() ? "" : ":" + a.getClassifier()) + ":" + a.getBaseVersion();
    }
}
