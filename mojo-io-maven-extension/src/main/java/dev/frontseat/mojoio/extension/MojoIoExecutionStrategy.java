package dev.frontseat.mojoio.extension;

import dev.frontseat.mojoio.spec.StateChange;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.lifecycle.LifecycleExecutionException;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.MojoExecutionRunner;
import org.apache.maven.plugin.MojosExecutionStrategy;
import org.apache.maven.project.MavenProject;
import org.eclipse.sisu.Priority;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Entry point. Replaces Maven's default {@link MojosExecutionStrategy} (higher {@link Priority} wins)
 * and wraps every mojo execution:
 *
 * <ol>
 *   <li>a project {@code mojoio.only} does not select: run nothing;</li>
 *   <li>otherwise leave out what {@code mojoio.from} and {@code mojoio.omit} leave out, and where the project
 *       stops ({@link Stops}) everything from there, replay the recorded state of what does not run in this build
 *       (upstream projects, and the project's own executions outside what runs), as far as what runs needs it,
 *       then run each execution and record what it changed in the project;</li>
 *   <li>continuing ({@code mojoio.continue}): replay each project's recorded executions up to where it stops,
 *       and run it from there.</li>
 * </ol>
 */
@Named
@Singleton
@Priority(10)
public class MojoIoExecutionStrategy implements MojosExecutionStrategy {

    private static final Logger LOG = LoggerFactory.getLogger(MojoIoExecutionStrategy.class);
    private static final String PREFIX = "[mojo-io] ";

    /**
     * What replay applied, per build session, project id and execution identity (see
     * StateFiles#replayPending); a project id is present once it has been replayed. Keyed by session, not
     * by MavenProject: MavenProject's equals() is by coordinates, so in a long-lived JVM (mvnd) the same
     * module from an earlier build would count as already replayed. Thread-safe for parallel builders.
     */
    private final Map<MavenSession, Map<String, Map<String, List<StateChange>>>> replayedState =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** Per build and project: the identities of the executions that ran in this build, never replayed. */
    private final Map<MavenSession, Map<String, Set<String>>> executed = Collections.synchronizedMap(new WeakHashMap<>());

    /** Per build: the projects this strategy was called for. */
    private final Map<MavenSession, Set<String>> started = Collections.synchronizedMap(new WeakHashMap<>());

    private final Map<MavenSession, LifecycleModel> lifecycles = Collections.synchronizedMap(new WeakHashMap<>());

    private final Map<MavenSession, Set<String>> runningBySession = Collections.synchronizedMap(new WeakHashMap<>());

    private final Map<MavenSession, Set<String>> endedBySession = Collections.synchronizedMap(new WeakHashMap<>());

    private final Map<MavenSession, Map<String, Boolean>> changedBySession =
            Collections.synchronizedMap(new WeakHashMap<>());

    private final Map<MavenSession, Stops> stopsBySession = Collections.synchronizedMap(new WeakHashMap<>());

    private final Map<MavenSession, Map<String, Map<String, dev.frontseat.mojoio.spec.StateFile>>> recordedBySession =
            Collections.synchronizedMap(new WeakHashMap<>());

    private final Map<MavenSession, List<Incomplete>> incompleteBySession =
            Collections.synchronizedMap(new WeakHashMap<>());

    private final ModelExecutions modelExecutions;

    @Inject
    public MojoIoExecutionStrategy(ModelExecutions modelExecutions) {
        this.modelExecutions = modelExecutions;
    }

    @Override
    public void execute(List<MojoExecution> executions, MavenSession session, MojoExecutionRunner runner)
            throws LifecycleExecutionException {
        MojoIoConfig config = MojoIoConfig.from(session);
        MavenProject project = session.getCurrentProject();
        started.computeIfAbsent(session, k -> ConcurrentHashMap.newKeySet()).add(id(project));
        // A lifecycle an execution forks runs within that execution's own run (on a copy of the project, which
        // Maven puts in the session's place of it while the fork runs).
        boolean forked = running(session).contains(id(project));
        if (config.continues()) {
            continueWith(executions, session, project, runner, config, forked);
            return;
        }
        List<MojoExecution> stopped;
        try {
            stopped = config.stops() && !forked
                    ? stops(session).after(executions, session, project, config, lifecycle(session)) : List.of();
        } catch (Resolution.Refused e) {
            throw new LifecycleExecutionException(e.getMessage(), project);
        }
        if (!config.runs(project)) {
            // Only here so others can resolve it: it runs nothing. Its recorded state is replayed when a
            // selected project starts.
            LOG.info(PREFIX + "ONLY  {} not selected by mojoio.only: {} execution(s) not run", project.getArtifactId(),
                    executions.size());
            return;
        }
        List<MojoExecution> plan = new ArrayList<>();
        Set<String> omitted = new java.util.HashSet<>();
        for (MojoExecution m : executions) {
            if (config.omits(m.getGroupId(), m.getArtifactId(), m.getGoal())) {
                omitted.add(StateFiles.identity(StateFiles.executionId(m)));
                LOG.info(PREFIX + "OMIT  {}:{}@{} left out by mojoio.omit", m.getArtifactId(), m.getGoal(),
                        m.getExecutionId());
            } else if (stopped.contains(m)) {
                // Neither run nor replayed: a later session continues the project from here. What an earlier build
                // recorded of it is no state of this one's, and would be replayed as one.
                omitted.add(StateFiles.identity(StateFiles.executionId(m)));
                StateFiles.forget(project, m);
                LOG.info(PREFIX + "DEFER {}:{}@{} left to the session that continues {}", m.getArtifactId(),
                        m.getGoal(), m.getExecutionId(), project.getArtifactId());
            } else if (before(m, config.from())) {
                LOG.info(PREFIX + "FROM  {}:{}@{} bound before {}: replayed", m.getArtifactId(), m.getGoal(),
                        m.getExecutionId(), config.from());
            } else {
                plan.add(m);
            }
        }
        PathNormalizer normalizer = normalizer(session, project);
        if (!config.only().isEmpty()) {
            // Maven resolves the dependencies of every execution it was given, those left out among them
            // (MojoExecutor's DependencyContext): what upstream may be replayed is what they all need.
            replayUpstream(session, project, executions, config);
        }
        replayOwn(session, project, executions, plan, omitted, normalizer);
        for (MojoExecution m : plan) {
            executeOne(m, session, project, runner, normalizer);
        }
    }

    /**
     * {@code mojoio.continue}: of {@code project}'s executions, those before where it stops are replayed from what
     * an earlier build recorded, and from there on each runs, as an uninterrupted build would run it. It stops
     * before the first execution that a build stops before ({@link Stops}), or that has nothing recorded: a
     * build that went no further, a stage a tool set aside. A recorded state that is incomplete before that is
     * refused by name: the files of an execution whose effects were not all recorded are no result to continue
     * from. Within a forked lifecycle, which runs inside an execution that runs, everything runs.
     */
    private void continueWith(List<MojoExecution> executions, MavenSession session, MavenProject project,
                              MojoExecutionRunner runner, MojoIoConfig config, boolean forked)
            throws LifecycleExecutionException {
        PathNormalizer normalizer = normalizer(session, project);
        if (forked) {
            for (MojoExecution m : executions) {
                executeOne(m, session, project, runner, normalizer);
            }
            return;
        }
        Stops stops = stops(session);
        LifecycleModel model = lifecycle(session);
        Map<String, dev.frontseat.mojoio.spec.StateFile> recorded = recorded(session, project);
        List<MojoExecution> run = new ArrayList<>();
        List<String> replay = new ArrayList<>();
        for (MojoExecution m : executions) {
            if (config.omits(m.getGroupId(), m.getArtifactId(), m.getGoal())) {
                LOG.info(PREFIX + "OMIT  {}:{}@{} left out by mojoio.omit", m.getArtifactId(), m.getGoal(),
                        m.getExecutionId());
                continue;
            }
            String identity = StateFiles.identity(StateFiles.executionId(m));
            if (stops.of(project) == null) {
                String reason;
                try {
                    reason = stops.reason(m, session, project, config, model);
                } catch (Resolution.Refused | java.io.UncheckedIOException e) {
                    throw new LifecycleExecutionException(e.getMessage(), project);
                }
                dev.frontseat.mojoio.spec.StateFile state = recorded.get(identity);
                if (reason == null && state != null && !state.complete()) {
                    throw new LifecycleExecutionException(new Resolution.Refused("incomplete-state", "the state "
                            + StateFiles.executionId(m) + " of " + id(project) + " recorded is incomplete ("
                            + state.incompleteReason() + "): the result of the build it ran in is no result to "
                            + "continue from; continue from the one before.").getMessage(), project);
                }
                if (reason == null && state != null) {
                    replay.add(identity);
                    continue;
                }
                stops.stop(project, m, reason != null ? reason : "nothing of it is recorded", model);
            }
            run.add(m);
        }
        // In the order the executions ran: where two set the same thing (a POM file, the main artifact), the
        // later one's is what an uninterrupted build has.
        Map<String, List<StateChange>> applied = applied(session, project);
        for (String identity : replay) {
            if (!applied.containsKey(identity)) {
                try {
                    applied.put(identity, StateFiles.replay(project, recorded.get(identity), normalizer));
                } catch (Resolution.Refused e) {
                    throw new LifecycleExecutionException(e.getMessage(), project);
                }
            }
        }
        for (MojoExecution m : run) {
            executeOne(m, session, project, runner, normalizer);
        }
        ended(session).add(id(project));
    }

    /**
     * Whether {@code m} is bound to a phase of the default lifecycle before {@code from}, by Maven 3's
     * names or Maven 4's; an execution of no phase, or of none of that lifecycle, is never before it.
     */
    static boolean before(MojoExecution m, String from) {
        if (from == null || m.getLifecyclePhase() == null) {
            return false;
        }
        int at = Model.index(m.getLifecyclePhase());
        return at >= 0 && at < Model.index(from);
    }

    /** Whether Maven got as far as running {@code project}'s executions in this build. */
    boolean started(MavenSession session, MavenProject project) {
        Set<String> projects = started.get(session);
        return projects != null && projects.contains(id(project));
    }

    /** Whether Maven called this strategy at all in this build. */
    boolean calledIn(MavenSession session) {
        return started.containsKey(session);
    }

    /** Runs one execution and records what it changed in the project. */
    private void executeOne(MojoExecution m, MavenSession session, MavenProject project, MojoExecutionRunner runner,
                            PathNormalizer normalizer) throws LifecycleExecutionException {
        executed(session, project).add(StateFiles.identity(StateFiles.executionId(m)));
        // System properties are JVM-wide: with modules building in parallel (-T, mvnd) another module's
        // change would be attributed to this mojo, so they are only tracked in sequential builds.
        boolean trackSystemProperties = !session.isParallel();
        ProjectState before = ProjectState.capture(project, trackSystemProperties);
        Set<String> running = running(session);
        boolean outermost = running.add(id(project));
        try {
            runner.run(m);
        } finally {
            if (outermost) {
                running.remove(id(project));
            }
        }
        List<StateChange> state = List.of();
        String incomplete = null;
        try {
            state = before.diff(ProjectState.capture(project, trackSystemProperties), normalizer);
            state = withReplayedEffects(session, project, m, state, normalizer);
        } catch (NotCacheableException e) {
            incomplete = e.getMessage();
        }
        String phase = StateFiles.phaseOf(m, project, lifecycle(session));
        StateFiles.record(project, m, state, incomplete, phase);
        if (incomplete != null) {
            LOG.warn(PREFIX + "INCOMPLETE {} @ {}: {}", StateFiles.executionId(m), project.getArtifactId(), incomplete);
            incompleteBySession.computeIfAbsent(session, s -> Collections.synchronizedList(new ArrayList<>()))
                    .add(new Incomplete(id(project), StateFiles.executionId(m), phase, incomplete));
        }
    }

    /**
     * Replays {@code project}'s recorded state of the executions that are not in {@code plan}, are not
     * {@code omitted}, and have neither run nor been replayed in this build, through the last phase of the
     * executions Maven gave ({@code given}), those left out of the plan among them. Maven 3 calls the
     * strategy once per project; Maven 4's concurrent builder once per lifecycle step, with partial plans,
     * so later calls replay what the later steps need.
     */
    private void replayOwn(MavenSession session, MavenProject project, List<MojoExecution> given,
                           List<MojoExecution> plan, Set<String> omitted, PathNormalizer normalizer) {
        Map<String, List<StateChange>> applied = applied(session, project);
        Set<String> ran = executed(session, project);
        // State of phases after the last one in the plan is not this invocation's business. In a shared
        // workspace it is typically left over from an earlier build (an old jar's artifact file and
        // attachments, replayed into a compile task).
        LifecycleModel model = lifecycle(session);
        int last = -1;
        boolean known = !given.isEmpty();
        for (MojoExecution m : given) {
            int index = LifecycleModel.EXECUTION_ORDER.indexOf(String.valueOf(StateFiles.phaseOf(m, project, model)));
            known &= index >= 0;
            last = Math.max(last, index);
        }
        int through = known ? last : Integer.MAX_VALUE;
        applied.putAll(StateFiles.replayPending(project, plan, normalizer, state -> {
            String identity = StateFiles.identity(state.execution());
            return !applied.containsKey(identity) && !ran.contains(identity) && !omitted.contains(identity)
                    && (state.phase() == null || LifecycleModel.EXECUTION_ORDER.indexOf(state.phase()) <= through);
        }));
    }

    /**
     * {@code mojoio.only}: replays the state of the projects {@code project} builds on that this build does
     * not run, each through the phase {@code plan} needs it at (see UpstreamState). Projects it does not
     * depend on (parents) are replayed fully.
     */
    private synchronized void replayUpstream(MavenSession session, MavenProject project, List<MojoExecution> plan,
                                             MojoIoConfig config) {
        LifecycleModel model = lifecycle(session);
        Map<String, String> limits = UpstreamState.limits(model, session, project, plan);
        Set<String> dependencies = UpstreamState.reactorDependencies(session, project);
        for (MavenProject upstream : session.getProjectDependencyGraph().getUpstreamProjects(project, true)) {
            if (config.runs(upstream)) {
                continue;
            }
            String id = id(upstream);
            String limit = limits.get(id);
            if (limit == null && dependencies.contains(id)) {
                continue; // a dependency nothing in the plan needs
            }
            Set<String> through = limit == null ? null : model.doneBy(limit);
            Map<String, List<StateChange>> applied = applied(session, upstream);
            applied.putAll(StateFiles.replayPending(upstream, List.of(), normalizer(session, upstream),
                    state -> !applied.containsKey(StateFiles.identity(state.execution()))
                            && (through == null || state.phase() == null || through.contains(state.phase()))));
        }
    }

    /**
     * If this execution's recorded state was replayed earlier in this build (it was not in the plan seen
     * then), the diff around its run misses those changes: they were already there. Records that still
     * hold are its own effects and are added back.
     */
    private List<StateChange> withReplayedEffects(MavenSession session, MavenProject project, MojoExecution m,
                                                  List<StateChange> diff, PathNormalizer normalizer) {
        List<StateChange> earlier = applied(session, project).remove(StateFiles.identity(StateFiles.executionId(m)));
        if (earlier == null || earlier.isEmpty()) {
            return diff;
        }
        List<StateChange> merged = new ArrayList<>(diff);
        for (StateChange r : earlier) {
            boolean covered = diff.stream().anyMatch(d -> d.kind().equals(r.kind()) && Objects.equals(d.name(), r.name()));
            if (!covered && ProjectState.holds(r, project, normalizer)) {
                merged.add(r);
            }
        }
        return merged;
    }

    private Map<String, List<StateChange>> applied(MavenSession session, MavenProject project) {
        return replayedState.computeIfAbsent(session, s -> new ConcurrentHashMap<>())
                .computeIfAbsent(id(project), k -> new ConcurrentHashMap<>());
    }

    private Set<String> executed(MavenSession session, MavenProject project) {
        return executed.computeIfAbsent(session, s -> new ConcurrentHashMap<>())
                .computeIfAbsent(id(project), k -> ConcurrentHashMap.newKeySet());
    }

    /** The projects one of whose executions is running in {@code session}: a call for one of them is a fork. */
    private Set<String> running(MavenSession session) {
        return runningBySession.computeIfAbsent(session, s -> ConcurrentHashMap.newKeySet());
    }

    /** Where each project of {@code session} stops. */
    Stops stops(MavenSession session) {
        return stopsBySession.computeIfAbsent(session, s -> new Stops(modelExecutions,
                MojoIoConfig.from(session).continues() ? id -> changedSinceBuild(session, id) : null));
    }

    /**
     * Whether the project {@code id} of {@code session} hands what reads it other files than its build left
     * ({@link Retained#changed}). Once the project has ended in the session the answer is kept; one still running,
     * which only a reader the reactor sets no order for can meet, counts as changed and is asked again.
     */
    private boolean changedSinceBuild(MavenSession session, String id) {
        if (!ended(session).contains(id)) {
            return true;
        }
        return changedBySession.computeIfAbsent(session, s -> new ConcurrentHashMap<>()).computeIfAbsent(id, k -> {
            for (MavenProject p : session.getProjects()) {
                if (id(p).equals(id)) {
                    return Retained.changed(p, normalizer(session, p), recorded(session, p));
                }
            }
            return false;
        });
    }

    /** The projects whose executions have all run or been replayed in {@code session}. */
    private Set<String> ended(MavenSession session) {
        return endedBySession.computeIfAbsent(session, s -> ConcurrentHashMap.newKeySet());
    }

    /** What {@code project}'s earlier builds recorded, read once in {@code session}. */
    private Map<String, dev.frontseat.mojoio.spec.StateFile> recorded(MavenSession session, MavenProject project) {
        return recordedBySession.computeIfAbsent(session, s -> new ConcurrentHashMap<>())
                .computeIfAbsent(id(project), k -> StateFiles.recorded(project));
    }

    /** The executions whose state {@code session} recorded incomplete, in the order they ran. */
    List<Incomplete> incomplete(MavenSession session) {
        return List.copyOf(incompleteBySession.getOrDefault(session, List.of()));
    }

    /** An execution whose state was recorded incomplete: its project, its id, its phase and why. */
    record Incomplete(String project, String execution, String phase, String reason) {}

    private LifecycleModel lifecycle(MavenSession session) {
        return lifecycles.computeIfAbsent(session, LifecycleModel::load);
    }

    private static String id(MavenProject project) {
        return project.getGroupId() + ":" + project.getArtifactId();
    }

    static PathNormalizer normalizer(MavenSession session, MavenProject project) {
        Path root = session.getRequest().getMultiModuleProjectDirectory() != null
                ? session.getRequest().getMultiModuleProjectDirectory().toPath()
                : session.getTopLevelProject().getBasedir().toPath();
        Path repo = Path.of(session.getRepositorySession().getLocalRepository().getBasedir().getAbsolutePath());
        return new PathNormalizer(project.getBasedir().toPath(), root, repo);
    }
}
