package dev.frontseat.mojoio.extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/** What a project needs of the projects of its reactor, as its model says: reactor plugins, references, phases. */
final class Upstream {

    private Upstream() {}

    /**
     * Reactor projects a mojo's plugin is made of: the plugin itself, when it is built in this reactor,
     * and its {@code <dependencies>} (for example a build-tools module holding a checkstyle
     * configuration). Maven loads them as packaged artifacts.
     */
    static List<String> pluginReactorDependencies(MojoExecution m, MavenSession session) {
        Set<String> reactor = new java.util.HashSet<>();
        session.getAllProjects().forEach(p -> reactor.add(p.getGroupId() + ":" + p.getArtifactId()));
        List<String> ids = new java.util.ArrayList<>();
        if (reactor.contains(m.getGroupId() + ":" + m.getArtifactId())) {
            ids.add(m.getGroupId() + ":" + m.getArtifactId());
        }
        if (m.getPlugin() != null && m.getPlugin().getDependencies() != null) {
            for (org.apache.maven.model.Dependency d : m.getPlugin().getDependencies()) {
                String id = d.getGroupId() + ":" + d.getArtifactId();
                if (reactor.contains(id) && !ids.contains(id)) {
                    ids.add(id);
                }
            }
        }
        for (MojoExecution fork : ForkedGoals.of(m)) {
            for (String id : pluginReactorDependencies(fork, session)) {
                if (!ids.contains(id)) {
                    ids.add(id);
                }
            }
        }
        return ids;
    }

    /** Reactor projects other than {@code project} named by coordinates in its build plugins' configuration. */
    static List<String> configurationReferences(MavenProject project, java.util.Set<String> reactorIds) {
        java.util.Set<String> found = new java.util.LinkedHashSet<>();
        for (org.apache.maven.model.Plugin plugin : project.getBuildPlugins()) {
            collectReferences(plugin.getConfiguration(), reactorIds, found);
            for (org.apache.maven.model.PluginExecution e : plugin.getExecutions()) {
                collectReferences(e.getConfiguration(), reactorIds, found);
            }
        }
        found.remove(project.getGroupId() + ":" + project.getArtifactId());
        return new ArrayList<>(found);
    }

    static void collectReferences(Object configuration, java.util.Set<String> reactorIds, java.util.Set<String> found) {
        if (!(configuration instanceof org.codehaus.plexus.util.xml.Xpp3Dom node)) {
            return;
        }
        org.codehaus.plexus.util.xml.Xpp3Dom g = node.getChild("groupId");
        org.codehaus.plexus.util.xml.Xpp3Dom a = node.getChild("artifactId");
        if (g != null && a != null && g.getValue() != null && a.getValue() != null) {
            String id = g.getValue().trim() + ":" + a.getValue().trim();
            if (reactorIds.contains(id)) {
                found.add(id);
            }
        }
        for (org.codehaus.plexus.util.xml.Xpp3Dom child : node.getChildren()) {
            collectReferences(child, reactorIds, found);
        }
    }

    /**
     * The reactor projects other than {@code project} an execution's configuration names, as a dependency's facts
     * ({@code type}, {@code classifier}): by {@code groupId} and {@code artifactId} elements side by side (the
     * dependency plugin's {@code artifactItems}), or by one value {@code groupId:artifactId[:version[:…]]} of an
     * element named {@code artifact}; with no version, or the one the reactor builds. What such an execution reads
     * of it is taken to be the file it packaged. A name in a list of what to leave out is taken as one too, which
     * may stop more than is needed and never less.
     */
    static Map<String, Map<String, Object>> configured(MojoExecution m, MavenProject project,
                                                       Map<String, MavenProject> reactor) {
        Map<String, Map<String, Object>> found = new java.util.LinkedHashMap<>();
        configured(m.getConfiguration(), reactor, found);
        found.remove(project.getGroupId() + ":" + project.getArtifactId());
        return found;
    }

    private static void configured(Object configuration, Map<String, MavenProject> reactor,
                                   Map<String, Map<String, Object>> found) {
        if (!(configuration instanceof Xpp3Dom node)) {
            return;
        }
        String g = value(node, "groupId");
        String a = value(node, "artifactId");
        if (g != null && a != null && Model.built(reactor.get(g + ":" + a), value(node, "version"))) {
            put(found, g + ":" + a, value(node, "type"), value(node, "classifier"));
        }
        if ("artifact".equals(node.getName()) && node.getChildCount() == 0 && node.getValue() != null) {
            // groupId:artifactId[:version[:packaging[:classifier]]], as the dependency plugin reads it.
            String[] parts = node.getValue().trim().split(":");
            if (parts.length >= 2 && Model.built(reactor.get(parts[0] + ":" + parts[1]), parts.length > 2 ? parts[2] : null)) {
                put(found, parts[0] + ":" + parts[1], parts.length > 3 ? parts[3] : null, parts.length > 4 ? parts[4] : null);
            }
        }
        for (Xpp3Dom child : node.getChildren()) {
            configured(child, reactor, found);
        }
    }

    private static void put(Map<String, Map<String, Object>> found, String id, String type, String classifier) {
        Map<String, Object> dependency = new java.util.HashMap<>();
        dependency.put("type", type == null ? "jar" : type);
        dependency.put("classifier", classifier);
        found.putIfAbsent(id, dependency);
    }

    /** Dependency types whose artifact Maven can take from the upstream project's classes directory. */
    private static final Set<String> RESOLVABLE_WHEN_READY = Set.of("jar", "pom", "bundle", "maven-plugin", "ejb");

    /**
     * The upstream phase a dependency needs. Where the lifecycle asks for "ready" (classes compiled),
     * that only serves the plain main artifact. Anything else only exists once the upstream project is
     * packaged: an attached artifact (any classifier: tests, sources, javadoc, …; or a type that implies
     * one: test-jar, java-source, javadoc, ejb-client) and archives such as war or zip. A main artifact
     * replaced when the project is packaged or after ({@code replacedAt}, see {@link #replacedAt}) is
     * there once the phase it is replaced by is done.
     */
    static String upstreamPhase(Map<String, Object> dependency, String phase) {
        Object replaced = dependency.get("replacedAt");
        if (dependency.get("classifier") == null && replaced instanceof String at
                && (phase.equals("ready") || phase.equals("package"))) {
            return at;
        }
        boolean packaged = dependency.get("classifier") != null
                || !RESOLVABLE_WHEN_READY.contains(String.valueOf(dependency.get("type")));
        return packaged && phase.equals("ready") ? "package" : phase;
    }

    /**
     * The phase by which {@code project}'s main artifact is replaced, or {@code null} where it is not, so
     * that what depends on it reads the file it is replaced with, as Maven's reactor gives it, and not
     * the classes: the Shade plugin's shade goal, run in the lifecycle (not bound to {@code none}),
     * unless it attaches the shaded jar ({@code shadedArtifactAttached}), writes it elsewhere
     * ({@code outputFile}) or names it otherwise than the build does ({@code finalName}). It is
     * replaced by the phase its execution is bound to, and never before the project is packaged. A
     * value that is not plainly one that keeps the main artifact is taken as replacing it, which waits
     * for more than may be needed and never for less.
     */
    static String replacedAt(MavenProject project, LifecycleModel model) {
        if (project == null) {
            return null;
        }
        String at = null;
        for (org.apache.maven.model.Plugin plugin : project.getBuildPlugins()) {
            if (!"org.apache.maven.plugins".equals(plugin.getGroupId()) || !"maven-shade-plugin".equals(plugin.getArtifactId())) {
                continue;
            }
            for (org.apache.maven.model.PluginExecution e : plugin.getExecutions()) {
                if (!e.getGoals().contains("shade")) {
                    continue;
                }
                String phase = e.getPhase() == null || e.getPhase().isBlank() ? "package" : e.getPhase().trim();
                if (phase.equals("none")) {
                    continue;
                }
                Object configuration = e.getConfiguration() != null ? e.getConfiguration() : plugin.getConfiguration();
                Xpp3Dom c = configuration instanceof Xpp3Dom dom ? dom : null;
                boolean attaches = "true".equals(value(c, "shadedArtifactAttached"));
                String output = value(c, "outputFile");
                String name = value(c, "finalName");
                boolean renamed = name != null && !name.equals(project.getBuild().getFinalName());
                if (attaches || output != null || renamed) {
                    continue;
                }
                at = model.later(at, model.later("package", model.treePhase(phase)));
            }
        }
        return at;
    }

    /** A parameter's value as the configuration writes it, trimmed, or {@code null} where it writes none. */
    private static String value(Xpp3Dom configuration, String name) {
        Xpp3Dom child = configuration == null ? null : configuration.getChild(name);
        return child == null || child.getValue() == null || child.getValue().isBlank() ? null : child.getValue().trim();
    }
}
