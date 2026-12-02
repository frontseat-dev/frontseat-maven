package dev.frontseat.mojoio.extension;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.artifact.Artifact;
import org.apache.maven.artifact.resolver.filter.CumulativeScopeArtifactFilter;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.lifecycle.LifecycleExecutionException;
import org.apache.maven.lifecycle.internal.LifecycleDependencyResolver;
import org.apache.maven.project.MavenProject;

/** The project's dependencies as the task graph lists them, without downloading or resolving any file. */
@Named
@Singleton
public class DependencyResolution {

    /** The scopes a test classpath is made of, as Maven's MojoExecutor maps {@code test}. */
    static final List<String> TEST_SCOPES = List.of(Artifact.SCOPE_COMPILE, Artifact.SCOPE_SYSTEM,
            Artifact.SCOPE_PROVIDED, Artifact.SCOPE_RUNTIME, Artifact.SCOPE_TEST);

    private final LifecycleDependencyResolver resolver;

    @Inject
    public DependencyResolution(LifecycleDependencyResolver resolver) {
        this.resolver = resolver;
    }

    /**
     * The project's external (non-reactor) dependencies with their scopes, collected without
     * downloading or resolving any file, as {@code groupId:artifactId:type[:classifier]:version:scope}.
     * Used by the task graph so a build system can hash the classpath without resolving it.
     */
    public List<String> externalDependencies(MavenProject project, MavenSession session) {
        Collection<String> test = TEST_SCOPES;
        try {
            resolver.resolveProjectDependencies(project, test, Collections.emptyList(), session, false,
                    Collections.<Artifact>emptySet());
        } catch (LifecycleExecutionException | RuntimeException e) {
            return List.of("<unresolved: " + e.getMessage() + ">");
        }
        project.setArtifactFilter(new CumulativeScopeArtifactFilter(test));
        java.util.Set<String> reactor = new java.util.HashSet<>();
        for (MavenProject p : session.getProjects()) {
            reactor.add(p.getGroupId() + ":" + p.getArtifactId());
        }
        java.util.List<String> result = new java.util.ArrayList<>();
        for (Artifact a : project.getArtifacts()) {
            if (reactor.contains(a.getGroupId() + ":" + a.getArtifactId())) {
                continue;
            }
            result.add(a.getGroupId() + ":" + a.getArtifactId() + ":" + a.getType()
                    + (a.getClassifier() == null || a.getClassifier().isEmpty() ? "" : ":" + a.getClassifier())
                    + ":" + a.getVersion() + ":" + a.getScope());
        }
        java.util.Collections.sort(result);
        return result;
    }
}
