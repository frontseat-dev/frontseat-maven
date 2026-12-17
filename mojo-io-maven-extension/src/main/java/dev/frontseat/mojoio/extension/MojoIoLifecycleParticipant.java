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
 * At the start of the session: hands Maven what {@code mojoio.artifacts} names ({@link HandedArtifacts}).
 * Once the projects are read: refuses what a release or a fetch cannot hold. At the end: makes what a
 * fetch left the same each time ({@link FetchedRepository}), checks that a build restricted with
 * {@code mojoio.only} really built the projects it names, and says where Maven made a main artifact that
 * a tool expected elsewhere ({@code mojoio.artifact.expect}).
 */
@Named("mojo-io")
@Singleton
public class MojoIoLifecycleParticipant extends AbstractMavenLifecycleParticipant {

    /** In the project's build directory when a selected project was not built (see below). */
    static final String NOT_BUILT_MARKER = "mojo-io/not-built";
    static final String NOT_BUILT_MESSAGE = "[mojo-io] NOT BUILT";

    private final MojoIoExecutionStrategy strategy;
    private final HandedArtifacts handed;
    private final PluginPrefixResolver prefixes;
    private final MojoDescriptorCreator mojos;
    private final RuntimeInformation runtime;
    private final TestReport testReport;
    private final FetchSession fetch;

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
    public MojoIoLifecycleParticipant(MojoIoExecutionStrategy strategy, HandedArtifacts handed,
                                      PluginPrefixResolver prefixes, MojoDescriptorCreator mojos,
                                      RuntimeInformation runtime, TestReport testReport, FetchSession fetch) {
        this.handed = handed;
        this.fetch = fetch;
        this.testReport = testReport;
        this.prefixes = prefixes;
        this.mojos = mojos;
        this.runtime = runtime;
        this.strategy = strategy;
    }

    /**
     * What {@code mojoio.artifacts} names is handed to Maven before any project is read. Resolving for a
     * fetch: p2's mirrors are not used ({@link TychoFetch#mirrorsOff}), before Tycho asks any p2 repository,
     * so that what is fetched comes from the repository named and nowhere else.
     */
    @Override
    public void afterSessionStart(MavenSession session) throws MavenExecutionException {
        MojoIoConfig config;
        try {
            config = MojoIoConfig.from(session);
            handed.use(config.artifacts());
        } catch (Resolution.Refused e) {
            throw new MavenExecutionException(e.getMessage(), (java.io.File) null);
        }
        if (config.resolve() != MojoIoConfig.Resolve.NONE) {
            TychoFetch.mirrorsOff(session);
            if (!session.isOffline()) {
                fetch.reserve(session);
            }
        }
    }

    /**
     * Resolving for a fetch: a repository the fetch does not name for itself, a plugin with no version, and
     * a project Tycho builds that a fetch cannot ask Tycho for, are refused before anything is resolved.
     */
    @Override
    public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        var config = MojoIoConfig.from(session);
        for (MavenProject project : session.getProjects()) {
            if (!config.runs(project)) continue;
            try {
                ReleaseVersion.check(project, config.releaseVersion());
            } catch (Resolution.Refused e) {
                throw new MavenExecutionException(e.getMessage(), project.getFile());
            }
        }
        try {
            ReleaseFiles.unserved(config.releaseUnserved(), config.releaseVersion());
        } catch (Resolution.Refused e) {
            throw new MavenExecutionException(e.getMessage(),
                    session.getTopLevelProject() == null ? null : session.getTopLevelProject().getFile());
        }
        if (config.resolve() == MojoIoConfig.Resolve.NONE) {
            return;
        }
        if (FetchedRepository.own(session) == null) {
            throw new MavenExecutionException(new Resolution.Refused("shared-repository", "a fetch fills a local "
                    + "repository of its own, which it then makes the same each time, and was named none. Name "
                    + "one with -Dmaven.repo.local or settings' <localRepository>, other than ~/.m2/repository.").getMessage(),
                    session.getTopLevelProject() == null ? null : session.getTopLevelProject().getFile());
        }
        try {
            FetchSession.check(session);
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
        boolean daemon = System.getProperty("mvnd.id") != null;
        for (MavenProject project : session.getProjects()) {
            try {
                Resolution.versioned(project);
                TychoFetch.loadable(project, daemon);
            } catch (Resolution.Refused e) {
                throw new MavenExecutionException(e.getMessage(), project.getFile());
            }
        }
    }

    @Override
    public void afterSessionEnd(MavenSession session) throws MavenExecutionException {
        StateFiles.reset();
        handed.clear();
        MojoIoConfig config = MojoIoConfig.from(session);
        boolean failed = session.getResult() != null && session.getResult().hasExceptions();
        fetch.finish(session.getResult(), !failed);
        if (config.describes()) {
            return;
        }
        try {
            checkSelected(session, config);
            if (!failed) {
                expected(session, config);
                released(session, config);
            }
        } catch (MavenExecutionException failure) {
            testReport.finish(session, false);
            throw failure;
        }
        testReport.finish(session, !failed);
    }

    /**
     * What a release is given of the one project whose mojos ran, once the build has passed: its main
     * artifact and its POM, where each is asked for ({@link ReleaseFiles}).
     */
    private void released(MavenSession session, MojoIoConfig config) throws MavenExecutionException {
        if (config.releaseArtifact() == null && config.releasePom() == null) {
            return;
        }
        java.util.List<MavenProject> running = session.getProjects() == null ? java.util.List.of()
                : session.getProjects().stream().filter(config::runs).toList();
        if (config.only().isEmpty() || running.size() != 1) {
            throw new MavenExecutionException("[mojo-io] REFUSED release-artifact: what a release is given is of "
                    + "one project, which mojoio.only names, and " + running.size() + " ran.",
                    session.getTopLevelProject() == null ? null : session.getTopLevelProject().getFile());
        }
        MavenProject project = running.get(0);
        try {
            ReleaseFiles.artifact(project, config.releaseArtifact());
            ReleaseFiles.pom(project, config.releasePom(), session.getUserProperties(), config.releaseVersion());
        } catch (Resolution.Refused e) {
            throw new MavenExecutionException(e.getMessage(), project.getFile());
        } catch (java.io.IOException e) {
            throw new MavenExecutionException("[mojo-io] what a release is given of " + project.getId()
                    + " could not be written: " + e.getMessage(), e);
        }
    }

    /**
     * Says by name where the one project whose mojos ran has a main artifact elsewhere than a tool expected
     * ({@code mojoio.artifact.expect}), or none: the tool predicted it from the model, and what depends on
     * it by that path will not find it. Fails nothing.
     */
    private static void expected(MavenSession session, MojoIoConfig config) {
        if (config.artifactExpect() == null || session.getProjects() == null) {
            return;
        }
        java.util.List<MavenProject> running = session.getProjects().stream().filter(config::runs).toList();
        if (running.size() != 1) {
            return;
        }
        MavenProject project = running.get(0);
        java.io.File made = project.getArtifact() == null ? null : project.getArtifact().getFile();
        java.nio.file.Path at = made == null || !made.isFile() ? null : made.toPath().toAbsolutePath().normalize();
        if (!config.artifactExpect().equals(at)) {
            org.slf4j.LoggerFactory.getLogger(MojoIoLifecycleParticipant.class).warn(
                    "[mojo-io] ARTIFACT {} was expected at {}, and Maven made {}", Model.id(project),
                    config.artifactExpect(), at == null ? "no main artifact file" : at.toString());
        }
    }

    private void checkSelected(MavenSession session, MojoIoConfig config) throws MavenExecutionException {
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
