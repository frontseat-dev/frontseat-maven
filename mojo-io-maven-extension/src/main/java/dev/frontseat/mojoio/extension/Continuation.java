package dev.frontseat.mojoio.extension;

import java.util.ArrayList;
import java.util.List;
import org.apache.maven.artifact.ArtifactUtils;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.DeploymentRepository;
import org.apache.maven.model.DistributionManagement;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;

/**
 * A session that continues a reactor from what earlier builds recorded ({@code mojoio.continue}): one session of
 * the reactor, the projects that do not move ({@code mojoio.released}) left out of it, as {@code -pl '!…'} leaves
 * them out, and read from a repository; every other project takes part, and each deploys or not as its own
 * configuration says. Before anything runs, it refuses by name what it cannot continue to the end: a project
 * whose recorded state is incomplete or unreadable, a file the state names that holds other bytes than the build
 * left ({@link Retained}), and a project that would deploy and names nowhere to.
 */
final class Continuation {

    private Continuation() {}

    /** What the session continues with is refused, before any project is read, where it is not one session. */
    static void options(MojoIoConfig config, String builder) {
        if (config.continues() && (!config.only().isEmpty() || config.from() != null || config.describes())) {
            throw new Resolution.Refused("unknown-option", "mojoio.continue continues the reactor in one session, "
                    + "from where each project stopped, and takes neither mojoio.only, mojoio.from nor "
                    + "mojoio.describe.");
        }
        if (config.stops() && "concurrent".equals(builder)) {
            throw new Resolution.Refused("unknown-option", "where a project stops is decided from all of its "
                    + "executions before the first runs, and Maven 4's concurrent builder hands them a step at a "
                    + "time: stop and continue a build with another builder.");
        }
    }

    /**
     * Leaves the projects that do not move out of the session. Maven 3.9 is told them as {@code -pl
     * '!groupId:artifactId'} tells it, before it reads the reactor for the build ({@code maven3}); Maven 4, where
     * leaving out an aggregator leaves out its modules too, has them taken out of the session's projects once it
     * has read them, before it sorts them again for the build.
     */
    static void exclude(MavenSession session, List<VersionMapping.Project> released, boolean maven3) {
        if (released.isEmpty()) {
            return;
        }
        java.util.Set<String> ids = new java.util.LinkedHashSet<>();
        released.forEach(p -> ids.add(p.groupId() + ":" + p.artifactId()));
        if (maven3) {
            List<String> excluded = new ArrayList<>(session.getRequest().getExcludedProjects());
            ids.stream().filter(id -> !excluded.contains(id)).forEach(excluded::add);
            session.getRequest().setExcludedProjects(excluded);
        } else {
            session.setProjects(session.getProjects().stream()
                    .filter(p -> !ids.contains(p.getGroupId() + ":" + p.getArtifactId())).toList());
        }
    }

    /** Refuses by name what the session cannot continue, before anything runs. */
    static void check(MavenSession session, ModelExecutions executions) {
        List<String> nowhere = new ArrayList<>();
        // Only a session asked for the deploy phase deploys; a goal named alone (deploy:deploy) is Maven's to fail.
        boolean deploys = session.getGoals().stream().anyMatch(g -> Model.index(g) >= Model.index("deploy"));
        for (MavenProject project : session.getProjects()) {
            Retained.check(project, MojoIoExecutionStrategy.normalizer(session, project));
            if (deploys && deploysNowhere(session, project, executions)) {
                nowhere.add(project.getGroupId() + ":" + project.getArtifactId());
            }
        }
        if (!nowhere.isEmpty()) {
            throw new Resolution.Refused("nowhere-to-deploy", String.join(", ", nowhere) + " would deploy, and "
                    + "names no repository to deploy to: no distributionManagement repository for its version, nor "
                    + "altDeploymentRepository. Maven's deploy would fail it once the rest had run; skip its "
                    + "deploy (maven.deploy.skip) or name where it goes.");
        }
    }

    /**
     * Whether {@code project} runs Maven's deploy goal (bound to any phase), not skipped, and names no repository
     * to deploy to, as Maven's deploy plugin reads them: its {@code skip} ({@code true}, or, from 3.0,
     * {@code releases} or {@code snapshots} as its version is), then {@code altSnapshotDeploymentRepository} or {@code altReleaseDeploymentRepository} as its
     * version is, {@code altDeploymentRepository}, and the repository of its {@code distributionManagement} for
     * that version. A project whose deploy is another plugin's, which no execution of Maven's deploy goal is, is
     * not held to this.
     */
    static boolean deploysNowhere(MavenSession session, MavenProject project, ModelExecutions executions) {
        boolean snapshot = ArtifactUtils.isSnapshot(project.getVersion());
        MavenProject current = session.getCurrentProject();
        session.setCurrentProject(project);
        try {
            for (MojoExecution m : executions.of(session, project, "deploy")) {
                if (!"org.apache.maven.plugins".equals(m.getGroupId()) || !"maven-deploy-plugin".equals(m.getArtifactId())
                        || !"deploy".equals(m.getGoal())) {
                    continue;
                }
                ExecutionContext context = new ExecutionContext(session, project, m, null);
                String skip;
                String alternative;
                String general;
                try {
                    skip = text(context, "skip");
                    alternative = text(context, snapshot ? "altSnapshotDeploymentRepository"
                            : "altReleaseDeploymentRepository");
                    general = text(context, "altDeploymentRepository");
                } catch (NotCacheableException unknown) {
                    continue; // what Maven makes of it is not known here: Maven's deploy says
                }
                // Before 3.0, skip is a switch alone; from 3.0, releases or snapshots skip those alone.
                boolean three = m.getVersion() != null && !m.getVersion().startsWith("2.");
                if ("true".equalsIgnoreCase(skip) || (three && "releases".equals(skip) && !snapshot)
                        || (three && "snapshots".equals(skip) && snapshot)) {
                    continue;
                }
                if (alternative != null || general != null) {
                    continue;
                }
                DistributionManagement dm = project.getDistributionManagement();
                DeploymentRepository repository = dm == null ? null
                        : snapshot && dm.getSnapshotRepository() != null ? dm.getSnapshotRepository() : dm.getRepository();
                if (repository == null || repository.getUrl() == null || repository.getUrl().isBlank()) {
                    return true;
                }
            }
            return false;
        } finally {
            session.setCurrentProject(current);
        }
    }

    private static String text(ExecutionContext context, String parameter) throws NotCacheableException {
        org.codehaus.plexus.util.xml.Xpp3Dom node = context.parameterNode(parameter);
        if (node == null) {
            return null;
        }
        Object value = context.evaluateLeaf(node);
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value).trim();
    }
}
