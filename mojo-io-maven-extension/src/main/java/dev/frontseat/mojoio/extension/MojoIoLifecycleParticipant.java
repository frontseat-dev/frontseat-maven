package dev.frontseat.mojoio.extension;

import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;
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
    static final String NOT_BUILT_MARKER = "mojo-io/not-built";
    static final String NOT_BUILT_MESSAGE = "[mojo-io] NOT BUILT";

    private final TaskGraphCollector graph;
    private final MojoIoExecutionStrategy strategy;
    private final PluginPrefixResolver prefixes;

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

    @Inject
    public MojoIoLifecycleParticipant(TaskGraphCollector graph, MojoIoExecutionStrategy strategy,
                                      PluginPrefixResolver prefixes) {
        this.prefixes = prefixes;
        this.graph = graph;
        this.strategy = strategy;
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
            Resolution.named(session.getGoals(), session.getProjects(), (prefix, project) -> prefixed(session, prefix, project));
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
