package dev.frontseat.mojoio.extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Where each project of a session stops: before the first execution, in the order Maven runs them, that needs
 * what the build is not given ({@code mojoio.defer}: a key), whose effects mojo-io cannot record
 * ({@link #NOT_RECORDABLE}), or that reads, of a reactor project that stops, what that project has not made by
 * then. It is decided before each execution runs, from the model and the executions Maven plans, never from
 * what an execution did. That execution and every one after it, of that project, are left to a later session
 * ({@code mojoio.continue}), which continues the project's lifecycle from there. Only a session told what it
 * defers ({@code mojoio.defer}, even naming none), or one that continues, stops anywhere: any other build runs what it is asked to, as it always did.
 *
 * <p>In a session that continues a build, an execution that reads a project of the session at all (its classes
 * or its packaged files) stops too where that project's files are not what its build left: what continued it
 * changed one in place (a jar signed at {@code verify}), pointed its artifact at another file, or rebuilt it with no
 * record of what the build left ({@link Retained#changed}); a project still running when it is read counts as
 * changed. Maven 3.9's and Maven 4's builders build a project whole before what depends on it, so what an
 * uninterrupted build hands a reader is the file as that project ended.
 *
 * <p>What an execution reads of another project is what the model says it needs of it ({@link UpstreamState}):
 * through {@code ready} to compile against it, through {@code package} to read its packaged file, a dependency's
 * or one its configuration names ({@link Upstream#configured}). A project that stops at a phase within that is not
 * done by then. Where one its configuration names is not built in the session, where it stops is read from its
 * model ({@link ModelExecutions}).
 */
final class Stops {

    private static final Logger LOG = LoggerFactory.getLogger(Stops.class);

    /**
     * Goals whose effects mojo-io cannot record, by {@code groupId:artifactId:goal}, with why: what they do
     * reaches another project's execution through the session, not through the project.
     */
    static final Map<String, String> NOT_RECORDABLE = Map.of(
            "org.apache.maven.plugins:maven-install-plugin:install",
            "it may hand what it installs to the install of the session's last project (installAtEnd), through "
                    + "the session, which mojo-io does not record",
            "org.apache.maven.plugins:maven-deploy-plugin:deploy",
            "it may hand what it deploys to the deploy of the session's last project (deployAtEnd), through the "
                    + "session, which mojo-io does not record");

    /** Where a project stops: before {@code execution}, bound to {@code phase} (of the tree), and why. */
    record Stop(String execution, String phase, String reason) {}

    /** Each project's stop, by {@code groupId:artifactId}. */
    private final Map<String, Stop> stops = new ConcurrentHashMap<>();

    private final ModelExecutions executions;

    /**
     * In a session that continues a build: whether a project of it, by {@code groupId:artifactId}, holds now other
     * bytes than its build left of a file its state names ({@link Retained#changed}); {@code null} elsewhere.
     */
    private final java.util.function.Predicate<String> changed;

    Stops(ModelExecutions executions, java.util.function.Predicate<String> changed) {
        this.executions = executions;
        this.changed = changed;
    }

    /**
     * Where {@code project}, which the session does not build, would stop: before the first of the executions its
     * model binds through {@code deploy}, in the order of their phases, that a build stops before by itself. What it
     * reads of others is not followed.
     */
    private void fromModel(MavenProject project, MavenSession session, MojoIoConfig config, LifecycleModel model) {
        List<MojoExecution> planned = new ArrayList<>(executions.of(session, project, "deploy"));
        planned.sort(java.util.Comparator.comparingInt(m -> Model.index(m.getLifecyclePhase())));
        for (MojoExecution m : planned) {
            String reason = own(m, config);
            if (reason != null) {
                stop(project, m, reason, model);
                return;
            }
        }
    }

    /** Why a project stops before {@code m} by itself, whatever it reads of others; {@code null} where it does not. */
    private static String own(MojoExecution m, MojoIoConfig config) {
        if (config.defers(m.getGroupId(), m.getArtifactId(), m.getGoal())) {
            return "mojoio.defer names it";
        }
        String unrecordable = NOT_RECORDABLE.get(m.getGroupId() + ":" + m.getArtifactId() + ":" + m.getGoal());
        return unrecordable == null ? null : "its effects cannot be recorded: " + unrecordable;
    }

    /** {@code project}'s stop, or {@code null} where it has none yet. */
    Stop of(MavenProject project) {
        return stops.get(id(project));
    }

    /** Notes that {@code project} stops before {@code m}, for {@code reason}, where it had no stop yet. */
    Stop stop(MavenProject project, MojoExecution m, String reason, LifecycleModel model) {
        String phase = StateFiles.phaseOf(m, project, model);
        Stop stop = new Stop(StateFiles.executionId(m), phase == null ? "validate" : phase, reason);
        Stop before = stops.putIfAbsent(id(project), stop);
        if (before != null) {
            return before;
        }
        LOG.info("[mojo-io] STOP  {} before {}: {}", project.getArtifactId(), stop.execution(), reason);
        return stop;
    }

    /**
     * Of {@code executions}, those {@code project} does not run: from the first that stops it, in their order,
     * on; all of them where it stopped before. What {@code mojoio.omit} leaves out stops nothing.
     */
    List<MojoExecution> after(List<MojoExecution> executions, MavenSession session, MavenProject project,
                              MojoIoConfig config, LifecycleModel model) {
        List<MojoExecution> out = new ArrayList<>();
        for (MojoExecution m : executions) {
            if (config.omits(m.getGroupId(), m.getArtifactId(), m.getGoal())) {
                continue;
            }
            if (of(project) == null) {
                String reason = reason(m, session, project, config, model);
                if (reason == null) {
                    continue;
                }
                stop(project, m, reason, model);
            }
            out.add(m);
        }
        return out;
    }

    /**
     * Why {@code project} stops before {@code m}, decided from what is known before it runs; {@code null} where
     * it does not.
     */
    String reason(MojoExecution m, MavenSession session, MavenProject project, MojoIoConfig config,
                  LifecycleModel model) {
        String own = own(m, config);
        if (own != null) {
            return own;
        }
        Map<String, MavenProject> all = new java.util.HashMap<>();
        session.getAllProjects().forEach(p -> all.put(id(p), p));
        Map<String, String> needs = new java.util.LinkedHashMap<>(UpstreamState.limits(model, session, project, List.of(m)));
        for (Map.Entry<String, Map<String, Object>> named : Upstream.configured(m, project, all).entrySet()) {
            if (!stops.containsKey(named.getKey())
                    && session.getProjects().stream().noneMatch(p -> id(p).equals(named.getKey()))) {
                // Not in the session, Maven plans none of its executions: where it stops is read from its model.
                fromModel(all.get(named.getKey()), session, config, model);
            }
            named.getValue().put("replacedAt", Upstream.replacedAt(all.get(named.getKey()), model));
            needs.put(named.getKey(), model.later(needs.get(named.getKey()),
                    Upstream.upstreamPhase(named.getValue(), "package")));
        }
        if (stops.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, String> need : needs.entrySet()) {
            Stop upstream = stops.get(need.getKey());
            if (upstream != null && model.doneBy(need.getValue()).contains(upstream.phase())) {
                return "it reads " + need.getKey() + " through " + need.getValue() + ", which stops before "
                        + upstream.execution();
            }
            // A project whose own build continues here is built whole before what reads it, by Maven 3.9's and
            // Maven 4's builders alike: a file of it that what continues it changed in place (a jar signed at
            // verify) is what an uninterrupted build reads, not the one the build read.
            if (upstream != null && changed != null && changed.test(need.getKey())) {
                return "it reads " + need.getKey() + " through " + need.getValue() + ", whose files this session "
                        + "made otherwise than the build left them (from " + upstream.execution() + " on)";
            }
        }
        return null;
    }

    private static String id(MavenProject project) {
        return project.getGroupId() + ":" + project.getArtifactId();
    }
}
