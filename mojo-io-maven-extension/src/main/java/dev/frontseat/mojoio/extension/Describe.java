package dev.frontseat.mojoio.extension;

import dev.frontseat.mojoio.spec.Json;
import dev.frontseat.mojoio.spec.ModelFormat;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.execution.BuildSuccess;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.lifecycle.internal.ProjectBuildList;
import org.apache.maven.lifecycle.internal.ReactorBuildStatus;
import org.apache.maven.lifecycle.internal.ReactorContext;
import org.apache.maven.lifecycle.internal.TaskSegment;
import org.apache.maven.lifecycle.internal.builder.Builder;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The builder {@code -b mojoio-describe} chooses: it writes the reactor's model ({@value ModelFormat#FORMAT},
 * docs/model.md) to each file {@code mojoio.describe} names, and builds nothing.
 *
 * <p>Maven hands a builder the reactor once its projects are read and sorted, after every lifecycle
 * participant's {@code afterProjectsRead}, and calculates a project's build plan only as a builder builds
 * the project ({@code LifecycleStarter}, Maven 3.9 and 4). So no plan is calculated and no plugin of the
 * reactor read: a reactor that builds a plugin it uses is described before the plugin is built. The
 * descriptor of a plugin from outside is read where the model gives an execution of it no phase
 * ({@link Model#executions}). It is
 * asked with a phase ({@code validate}), never a goal, whose descriptor Maven would read to segment it.
 *
 * <p>With {@code mojoio.resolve}, it resolves, per project, what {@link Resolution} lists: a fetch's
 * walk of its executions loads the external plugins it resolves (Surefire's and Failsafe's, to ask their
 * providers; Tycho's, to mirror p2), never a plugin of the reactor.
 */
@Named("mojoio-describe")
@Singleton
public class Describe implements Builder {

    private static final Logger LOG = LoggerFactory.getLogger(Describe.class);

    private final Model model;
    private final Resolution resolution;
    private final ModelExecutions executions;
    private final TychoFetch tycho;

    @Inject
    public Describe(Model model, Resolution resolution, ModelExecutions executions, TychoFetch tycho) {
        this.model = model;
        this.resolution = resolution;
        this.executions = executions;
        this.tycho = tycho;
    }

    @Override
    public void build(MavenSession session, ReactorContext reactorContext, ProjectBuildList projectBuilds,
                      List<TaskSegment> taskSegments, ReactorBuildStatus reactorBuildStatus) {
        MojoIoConfig config = MojoIoConfig.from(session);
        if (!config.describes()) {
            throw new Resolution.Refused("unknown-option", "-b mojoio-describe writes the model to the file "
                    + "mojoio.describe names, and was named none.");
        }
        Path root = root(session);
        Set<String> reactor = new LinkedHashSet<>();
        session.getProjects().forEach(p -> reactor.add(Model.id(p) + ":" + p.getVersion()));
        List<Object> projects = new ArrayList<>();
        for (MavenProject project : session.getProjects()) {
            long start = System.currentTimeMillis();
            // As Maven builds a project (BuilderCommon.attachToThread): what a mojo is configured with
            // (${project}) is the current project's, and what its extensions add (a packaging's mapping, an
            // artifact handler) is seen through its realm.
            MavenProject current = session.getCurrentProject();
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            Map<String, Object> described;
            try {
                session.setCurrentProject(project);
                if (project.getClassRealm() != null) {
                    Thread.currentThread().setContextClassLoader(project.getClassRealm());
                }
                described = model.describe(session, project, root);
                if (config.resolve() != MojoIoConfig.Resolve.NONE) {
                    described.put("resolved", resolved(session, project, reactor, config.resolve()));
                }
            } finally {
                session.setCurrentProject(current);
                Thread.currentThread().setContextClassLoader(loader);
            }
            projects.add(described);
            session.getResult().addBuildSummary(new BuildSuccess(project, System.currentTimeMillis() - start));
            LOG.info("[mojo-io] DESCRIBED {}", Model.id(project));
        }
        Map<String, Object> written = new LinkedHashMap<>();
        written.put("format", ModelFormat.FORMAT);
        written.put("version", ModelFormat.VERSION);
        written.put("projects", projects);
        String json = Json.write(written);
        for (Path file : config.describe()) {
            try {
                Files.createDirectories(file.getParent());
                Files.writeString(file, json, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            LOG.info("[mojo-io] MODEL written to {}", file);
        }
    }

    /** What {@code project} reads from outside, resolved as {@code resolve} says. */
    private List<Object> resolved(MavenSession session, MavenProject project, Set<String> reactor,
                                  MojoIoConfig.Resolve resolve) {
        boolean build = resolve == MojoIoConfig.Resolve.BUILD || resolve == MojoIoConfig.Resolve.DEPLOY;
        List<MojoExecution> walked = !build ? List.of()
                : executions.of(session, project, resolve == MojoIoConfig.Resolve.DEPLOY ? "deploy" : "verify");
        Map<MojoExecution, Function<String, Object>> evaluators = new HashMap<>();
        Set<MojoExecution> skipped = new LinkedHashSet<>();
        PathNormalizer normalizer = MojoIoExecutionStrategy.normalizer(session, project);
        for (MojoExecution m : walked) {
            ExecutionContext context = new ExecutionContext(session, project, m, normalizer);
            evaluators.put(m, expression -> {
                try {
                    return context.evaluateExpression(expression);
                } catch (NotCacheableException e) {
                    throw new IllegalStateException(e.getMessage(), e);
                }
            });
            if (ModelExecutions.skipped(context)) {
                skipped.add(m);
            }
        }
        if (build) {
            tycho.fetch(session, project, walked, skipped, evaluators);
        }
        // A skipped execution's plugin is read all the same: Maven loads it to ask it whether it skips.
        return resolution.resolve(session, project, walked, reactor, evaluators, build);
    }

    /**
     * The directory paths of the model are relative to: the one of the POM Maven was given ({@code -f}), else
     * the top project's. Not Maven's multi-module directory, which is wherever a {@code .mvn} is found above.
     */
    static Path root(MavenSession session) {
        java.io.File pom = session.getRequest().getPom();
        Path at = pom != null && pom.getAbsoluteFile().getParentFile() != null
                ? pom.getAbsoluteFile().getParentFile().toPath()
                : session.getTopLevelProject().getBasedir().toPath();
        return at.toAbsolutePath().normalize();
    }
}
