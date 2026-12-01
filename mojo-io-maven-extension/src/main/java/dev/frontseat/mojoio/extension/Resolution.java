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
 * and lists each in the graph: its coordinate, what it is for, the repository it came from and its sha256.
 *
 * <p>What a build reads is more than its dependencies and its plugins: surefire and failsafe resolve the
 * provider that runs the tests only when tests run, and the compiler resolves its annotation processor
 * path only when it compiles. Those are resolved here as the plugins pick them (see
 * {@link #testProviders}); a provider a plugin would not pick is resolved too, which costs a download and
 * changes nothing a build does.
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

    private static final String SUREFIRE_GROUP = "org.apache.maven.surefire";

    private final RepositorySystem system;
    private final ProjectDependenciesResolver projects;
    private final PluginDependenciesResolver plugins;

    @Inject
    public Resolution(RepositorySystem system, ProjectDependenciesResolver projects, PluginDependenciesResolver plugins) {
        this.system = system;
        this.projects = projects;
        this.plugins = plugins;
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

        private void visit(DependencyNode node, String what, String via) {
            Artifact artifact = node.getArtifact();
            if (artifact == null || reactor.contains(ga(artifact))) {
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
     * Resolves what {@code project}'s build reads and lists it, refusing what floats. {@code evaluate}
     * evaluates an expression of a mojo's configuration, as the mojo would see it.
     */
    public List<Object> resolve(MavenSession session, MavenProject project, List<MojoExecution> executions,
                                Set<String> reactor, Map<MojoExecution, Function<String, Object>> evaluate) {
        RepositorySystemSession repo = session.getRepositorySession();
        String id = project.getGroupId() + ":" + project.getArtifactId();
        Found found = new Found(repo, reactor, id);
        for (Dependency d : project.getDependencies()) {
            named(d.getGroupId() + ":" + d.getArtifactId(), d.getVersion(), reactor, "a dependency of " + id);
        }

        // The project's dependencies, every scope: what its classpaths are made of.
        DefaultDependencyResolutionRequest request = new DefaultDependencyResolutionRequest(project, repo);
        request.setResolutionFilter((node, parents) -> node.getArtifact() == null
                || !reactor.contains(ga(node.getArtifact())));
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
        Map<String, String> testDependencies = new LinkedHashMap<>();
        for (org.eclipse.aether.graph.Dependency d : result.getDependencies()) {
            testDependencies.put(ga(d.getArtifact()), d.getArtifact().getBaseVersion());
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
                Map<String, String> pluginDependencies = new LinkedHashMap<>();
                for (Dependency d : plugin.getDependencies()) {
                    pluginDependencies.put(d.getGroupId() + ":" + d.getArtifactId(), d.getVersion());
                }
                for (String[] provider : testProviders(m.getVersion(), testDependencies, pluginDependencies)) {
                    List<RemoteRepository> from = provider[0].equals(SUREFIRE_GROUP)
                            ? project.getRemotePluginRepositories() : project.getRemoteProjectRepositories();
                    found.walk(transitive(repo, new DefaultArtifact(provider[0], provider[1], "jar", provider[2]), from),
                            true, "test-provider", m.getGroupId() + ":" + m.getArtifactId());
                }
            }
            if (isCompiler(m)) {
                for (Artifact processor : processors(m, project, evaluator)) {
                    named(processor.getGroupId() + ":" + processor.getArtifactId(), processor.getVersion(), reactor,
                            "an annotation processor of " + id);
                    List<RemoteRepository> from = new ArrayList<>(project.getRemoteProjectRepositories());
                    from.addAll(project.getRemotePluginRepositories());
                    found.walk(transitive(repo, processor, from), true, "annotation-processor",
                            m.getGroupId() + ":" + m.getArtifactId());
                }
            }
        }
        return new ArrayList<>(found.entries.values());
    }

    /**
     * The test providers surefire and failsafe resolve when tests run, from their own rules
     * ({@code AbstractSurefireMojo}'s {@code ProviderInfo}s, 3.0.0 to 3.5.4): as group, artifact and
     * version. Every provider that may apply is listed, since surefire picks one from them when it runs.
     */
    static List<String[]> testProviders(String version, Map<String, String> testDependencies,
                                        Map<String, String> pluginDependencies) {
        List<String[]> out = new ArrayList<>();
        out.add(new String[] {SUREFIRE_GROUP, "surefire-junit3", version});
        if (testDependencies.containsKey("org.testng:testng")) {
            out.add(new String[] {SUREFIRE_GROUP, "surefire-testng", version});
        }
        boolean junit4 = testDependencies.containsKey("junit:junit") || testDependencies.containsKey("junit:junit-dep");
        if (junit4) {
            out.add(new String[] {SUREFIRE_GROUP, "surefire-junit4", version});
            out.add(new String[] {SUREFIRE_GROUP, "surefire-junit47", version});
        }
        String platform = pluginDependencies.get("org.junit.platform:junit-platform-engine");
        if (platform == null) {
            platform = testDependencies.get("org.junit.platform:junit-platform-commons");
        }
        if (platform != null && !testDependencies.containsKey("org.junit.platform:junit-platform-runner")) {
            out.add(new String[] {SUREFIRE_GROUP, "surefire-junit-platform", version});
            if (!pluginDependencies.containsKey("org.junit.platform:junit-platform-engine")) {
                String engine = null;
                String api = testDependencies.get("org.junit.jupiter:junit-jupiter-api");
                if (api != null && !testDependencies.containsKey("org.junit.jupiter:junit-jupiter-engine")) {
                    engine = api;
                    out.add(new String[] {"org.junit.jupiter", "junit-jupiter-engine", engine});
                }
                if (junit4 && engine != null && !testDependencies.containsKey("org.junit.vintage:junit-vintage-engine")) {
                    out.add(new String[] {"org.junit.vintage", "junit-vintage-engine", engine});
                }
            }
            out.add(new String[] {"org.junit.platform", "junit-platform-launcher", platform});
        }
        return out;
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
        if (version == null || reactor.contains(ga)) {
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

    private static boolean isTestRunner(MojoExecution m) {
        return m.getGroupId().equals("org.apache.maven.plugins")
                && (m.getArtifactId().equals("maven-surefire-plugin") || m.getArtifactId().equals("maven-failsafe-plugin"));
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

    /** What {@code _remote.repositories} beside the file says it was downloaded from, among {@code from}. */
    private static RemoteRepository recorded(Artifact artifact, List<RemoteRepository> from) {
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
                        if (r.getId().equals(id)) {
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

    static String ga(Artifact a) {
        return a.getGroupId() + ":" + a.getArtifactId();
    }

    /** {@code groupId:artifactId:extension[:classifier]:version}, as Maven's resolver writes one. */
    static String coordinate(Artifact a) {
        return a.getGroupId() + ":" + a.getArtifactId() + ":" + a.getExtension()
                + (a.getClassifier().isEmpty() ? "" : ":" + a.getClassifier()) + ":" + a.getBaseVersion();
    }
}
