package dev.frontseat.mojoio.extension;

import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.lifecycle.internal.MojoDescriptorCreator;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.rtinfo.RuntimeInformation;
import org.apache.maven.plugin.prefix.DefaultPluginPrefixRequest;
import org.apache.maven.plugin.prefix.NoPluginFoundForPrefixException;
import org.apache.maven.plugin.prefix.PluginPrefixResolver;
import org.apache.maven.plugin.prefix.PluginPrefixResult;
import org.apache.maven.project.MavenProject;

/**
 * At the end of the session: makes what a fetch left the same each time ({@link FetchedRepository}), writes
 * the task graph (dry run), and checks that a build restricted with {@code mojoio.only} really built the
 * projects it names.
 */
@Named("mojo-io")
@Singleton
public class MojoIoLifecycleParticipant extends AbstractMavenLifecycleParticipant {

    /** In the project's build directory when a selected project was not built (see below). */
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MojoIoLifecycleParticipant.class);

    static final String NOT_BUILT_MARKER = "mojo-io/not-built";
    static final String NOT_BUILT_MESSAGE = "[mojo-io] NOT BUILT";

    private final TaskGraphCollector graph;
    private final MojoIoExecutionStrategy strategy;
    private final PluginPrefixResolver prefixes;
    private final MojoDescriptorCreator mojos;
    private final RuntimeInformation runtime;

    /**
     * The plugin Maven resolves {@code prefix} to, for {@code project}, as it does for a goal of the command
     * line ({@code MojoDescriptorCreator.findPluginForPrefix}): from the project's own plugins, or from what
     * a repository lists of a group's plugins. {@code null} for a prefix found nowhere: Maven fails on it.
     */
    private Resolution.Prefixed prefixed(MavenSession session, String prefix, MavenProject project) {
        DefaultPluginPrefixRequest request = new DefaultPluginPrefixRequest(prefix, session);
        request.setPom(project.getModel());
        request.setRepositories(project.getRemotePluginRepositories());
        try {
            PluginPrefixResult result = prefixes.resolve(request);
            return new Resolution.Prefixed(result.getGroupId(), result.getArtifactId(), result.getRepository() != null);
        } catch (NoPluginFoundForPrefixException absent) {
            return null;
        }
    }

    /**
     * Whether Maven runs {@code task} once, in the top-level project, as it decides it when it calculates
     * the task's segment ({@code DefaultLifecycleTaskSegmentCalculator}): its mojo aggregates or needs no
     * project. Where Maven cannot resolve the goal, it says why, and the fetch fails with that.
     */
    private boolean aggregates(MavenSession session, String task) throws Exception {
        MojoDescriptor mojo = mojos.getMojoDescriptor(task, session, session.getTopLevelProject());
        return mojo.isAggregator() || !mojo.isProjectRequired();
    }

    /**
     * Checks the goals of the command line as Maven runs them ({@link Resolution#named}), and fails as Maven
     * would where Maven cannot say whether a goal aggregates: with what Maven said, never as a refusal.
     */
    static void goals(java.util.List<String> goals, MavenProject top, MavenProject current,
                      java.util.List<MavenProject> projects,
                      java.util.function.BiFunction<String, MavenProject, Resolution.Prefixed> prefixes,
                      Resolution.Aggregates aggregates, java.io.File pom) throws MavenExecutionException {
        try {
            Resolution.named(goals, top, current, projects, prefixes, task -> {
                try {
                    return aggregates.test(task);
                } catch (Exception maven) {
                    throw new Unresolved(maven);
                }
            });
        } catch (Resolution.Refused e) {
            throw new MavenExecutionException(e.getMessage(), pom);
        } catch (Unresolved e) {
            throw new MavenExecutionException(e.getCause().getMessage(), e.getCause());
        }
    }

    /** What Maven said where it could not resolve a goal, carried out of {@link Resolution#named}. */
    private static final class Unresolved extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Unresolved(Exception maven) {
            super(maven);
        }
    }

    @Inject
    public MojoIoLifecycleParticipant(TaskGraphCollector graph, MojoIoExecutionStrategy strategy,
                                      PluginPrefixResolver prefixes, MojoDescriptorCreator mojos,
                                      RuntimeInformation runtime) {
        this.prefixes = prefixes;
        this.mojos = mojos;
        this.runtime = runtime;
        this.graph = graph;
        this.strategy = strategy;
    }

    /**
     * A build told to exit with a code of its own where it ran no test ({@code mojoio.idleExitCode}) is
     * refused, before anything runs, where that cannot be done: a code that is not one of 2 to 255 (0 is a
     * build that passed, 1 one that failed), and in mvnd's daemon, whose process outlives the build.
     */
    @Override
    public void afterSessionStart(MavenSession session) throws MavenExecutionException {
        try {
            TestRuns.exitCode(session, System.getProperty("mvnd.id") != null);
        } catch (Resolution.Refused e) {
            throw new MavenExecutionException(e.getMessage(), (java.io.File) null);
        }
    }

    /**
     * Resolving for a fetch: a repository the fetch does not name for itself, and a plugin with no version,
     * are refused before anything is resolved.
     */
    @Override
    public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        if (!MojoIoConfig.from(session).resolve()) {
            return;
        }
        if (FetchedRepository.own(session) == null) {
            throw new MavenExecutionException(new Resolution.Refused("shared-repository", "a fetch fills a local "
                    + "repository of its own, which it then makes the same each time, and was named none. Name "
                    + "one with -Dmaven.repo.local or settings' <localRepository>, other than ~/.m2/repository.").getMessage(),
                    session.getTopLevelProject() == null ? null : session.getTopLevelProject().getFile());
        }
        try {
            MavenProject top = session.getTopLevelProject();
            // Maven 3.9 resolves a prefix, as it calculates a task's segment, with the current project: the first.
            MavenProject current = runtime.getMavenVersion().startsWith("3.") && !session.getProjects().isEmpty()
                    ? session.getProjects().get(0) : null;
            goals(session.getGoals(), top, current, session.getProjects(),
                    (prefix, project) -> prefixed(session, prefix, project), task -> aggregates(session, task),
                    top == null ? null : top.getFile());
        } catch (Resolution.Refused e) {
            throw new MavenExecutionException(e.getMessage(),
                    session.getTopLevelProject() == null ? null : session.getTopLevelProject().getFile());
        }
        for (MavenProject project : session.getProjects()) {
            try {
                Resolution.versioned(project);
            } catch (Resolution.Refused e) {
                throw new MavenExecutionException(e.getMessage(), project.getFile());
            }
        }
    }

    @Override
    public void afterSessionEnd(MavenSession session) throws MavenExecutionException {
        StateFiles.reset();
        MojoIoConfig config = MojoIoConfig.from(session);
        if (!config.enabled()) {
            return;
        }
        java.nio.file.Path own = config.resolve() ? FetchedRepository.own(session) : null;
        // A fetch that failed has said why; what it left is not made anything.
        boolean failed = session.getResult() != null && session.getResult().hasExceptions();
        if (own != null && !failed) {
            try {
                FetchedRepository.normalize(own);
            } catch (java.io.UncheckedIOException e) {
                throw new MavenExecutionException(e.getMessage(), e.getCause());
            }
        }
        if (config.graphOutput() != null) {
            graph.write(session, config.graphOutputs(), config.granularity());
            return;
        }
        selected(session, config);
        // Last, once nothing else of the build can fail it: a build that passed and ran no test says so.
        Integer idle = TestRuns.exitCode(session, false);
        if (idle != null && session.getResult() != null && !session.getResult().hasExceptions()
                && TestRuns.idle(session)) {
            LOG.info("[mojo-io] IDLE no test ran: exiting {} (mojoio.idleExitCode)", idle);
            System.exit(idle);
        }
    }

    /**
     * Fails a build restricted with {@code mojoio.only} that did not really build the project it names.
     */
    private void selected(MavenSession session, MojoIoConfig config) throws MavenExecutionException {
        // A build system runs one task per invocation and caches what it leaves behind. If the build
        // ended without failing and without reaching a selected project, an empty result must not look
        // like success. Seen under mvnd: its builder has one cancel flag per daemon, set when a client
        // connection drops; a build that starts while the previous connection is being torn down can
        // see it, skip every project and report success.
        if (config.only().isEmpty() || session.getResult() == null || session.getResult().hasExceptions()
                || session.getProjects() == null) {
            return;
        }
        MavenProject selected = null;
        for (MavenProject project : session.getProjects()) {
            if (config.runs(project)) {
                selected = project;
            }
        }
        if (selected == null) {
            throw new MavenExecutionException("[mojo-io] mojoio.only=" + config.only() + " matches no project of this "
                    + "build: nothing was run.", session.getTopLevelProject() == null ? null
                    : session.getTopLevelProject().getFile());
        }
        // Not called at all: the build stopped before any project. (Called, but not for the selected
        // project, is legitimate: an aggregator goal runs once, for the top-level project.)
        if (!strategy.calledIn(session) && !strategy.started(session, selected)
                && session.getResult().getBuildSummary(selected) == null) {
            // A marker for the caller: this failure, unlike a failing mojo, is worth one retry.
            try {
                java.nio.file.Path marker = java.nio.file.Path.of(selected.getBuild().getDirectory())
                        .resolve(NOT_BUILT_MARKER);
                java.nio.file.Files.createDirectories(marker.getParent());
                java.nio.file.Files.writeString(marker, "");
            } catch (java.io.IOException | RuntimeException ignored) {
                // the failure below is what matters
            }
            throw new MavenExecutionException(NOT_BUILT_MESSAGE + ": " + selected.getGroupId() + ":"
                    + selected.getArtifactId() + " is selected by mojoio.only, but the build ended without "
                    + "running anything. Run the task again.", selected.getFile());
        }
    }
}
