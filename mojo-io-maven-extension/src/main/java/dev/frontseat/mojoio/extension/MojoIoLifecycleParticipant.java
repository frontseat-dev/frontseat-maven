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
import org.apache.maven.project.DefaultProjectBuildingRequest;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuilder;
import org.apache.maven.project.ProjectBuildingException;
import org.apache.maven.project.ProjectBuildingResult;
import org.eclipse.aether.DefaultRepositoryCache;
import org.eclipse.aether.DefaultRepositorySystemSession;

/**
 * At the start of the session: hands Maven what {@code mojoio.artifacts} names ({@link HandedArtifacts}), and
 * decides where a release's versions are mapped ({@link VersionMapping}).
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
    private final ProjectBuilder projectBuilder;
    private final ModelExecutions executions;
    /** The projects of this session's reactor that do not move, which a continuation leaves out. */
    private volatile java.util.List<VersionMapping.Project> released = java.util.List.of();
    private final DeployedFiles deployed;
    /** Maven 3.9's interpolator, taken only on Maven 3.9. */
    private final javax.inject.Provider<org.apache.maven.model.interpolation.ModelInterpolator> interpolator;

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
                                      RuntimeInformation runtime, TestReport testReport, FetchSession fetch,
                                      ProjectBuilder projectBuilder,
                                      javax.inject.Provider<org.apache.maven.model.interpolation.ModelInterpolator> interpolator,
                                      ModelExecutions executions, DeployedFiles deployed) {
        this.projectBuilder = projectBuilder;
        this.executions = executions;
        this.deployed = deployed;
        this.interpolator = interpolator;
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
        released = java.util.List.of();
        VersionMapping.clear();
        try {
            config = MojoIoConfig.from(session);
            Continuation.options(config, session.getRequest().getBuilderId());
            handed.use(config.artifacts());
            if (config.maps() && System.getProperty("mvnd.id") != null
                    && !"true".equals(session.getUserProperties().getProperty("mvnd.noModelCache",
                    System.getProperty("mvnd.noModelCache")))) {
                throw new Resolution.Refused("version-mapping", "the Maven Daemon keeps the models it reads from one "
                        + "build to the next, and a mapped model would be read again where the POM has changed since. "
                        + "Map versions with -Dmvnd.noModelCache=true.");
            }
            if (config.maps()) {
                java.util.List<VersionMapping.Project> reactor = new java.util.ArrayList<>();
                VersionMapping.use(asWritten(session, config, reactor));
                released = config.continues()
                        ? VersionMapping.released(reactor, real(config.versions()), real(config.released()))
                        : java.util.List.of();
                if (runtime.getMavenVersion().startsWith("3.")) {
                    Continuation.exclude(session, released, true);
                }
            }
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
     * Pass 1 of a release's versions ({@link VersionMapping}): the reactor, and the other reactors named
     * ({@code mojoio.reactors}), read by Maven's own project builder as they are written, with a cache of their
     * own, before Maven reads them for the build; what each project is and evaluates its expressions to
     * decides the places of each POM.
     */
    private VersionMapping asWritten(MavenSession session, MojoIoConfig config,
                                     java.util.List<VersionMapping.Project> reactor) throws MavenExecutionException {
        java.io.File top = session.getRequest().getPom();
        if (top == null) {
            throw new MavenExecutionException(new Resolution.Refused("version-mapping", "versions are mapped in a "
                    + "reactor, and Maven was given no POM.").getMessage(), (java.io.File) null);
        }
        try {
            // Each project's effective model, as the line of Maven read it: what its places are interpolated as.
            java.util.Map<java.nio.file.Path, Object> models = new java.util.HashMap<>();
            // Where Maven read each version of each effective model: what a project inherits, and from where.
            java.util.Map<java.nio.file.Path, java.util.List<VersionMapping.Located>> located = new java.util.HashMap<>();
            java.util.List<VersionMapping.Project> projects = read(session, config, top, models, located, reactor);
            java.util.Map<java.nio.file.Path, java.util.Map<String, VersionMapping.Read>> facts = new java.util.HashMap<>();
            models.forEach((pom, model) -> facts.put(pom, model instanceof org.apache.maven.model.Model three
                    ? VersionMapping.facts(three) : AsWrittenOnMaven4.facts((org.apache.maven.api.model.Model) model)));
            VersionMapping.Evaluator evaluator = evaluator(session, models);
            VersionMapping mapping = VersionMapping.learn(projects, real(config.versions()), real(config.released()),
                    config.versionsOf(), evaluator);
            return mapping.inherit(projects, located, facts, evaluator);
        } catch (AsWrittenOnMaven4.Unread e) {
            throw new MavenExecutionException("[mojo-io] the reactor could not be read as it is written, to map "
                    + "its versions: " + e.getMessage(), (java.io.File) null);
        } catch (ProjectBuildingException e) {
            StringBuilder problems = new StringBuilder();
            if (e.getResults() != null) {
                for (ProjectBuildingResult result : e.getResults()) {
                    for (org.apache.maven.model.building.ModelProblem problem : result.getProblems()) {
                        if (problem.getSeverity() != org.apache.maven.model.building.ModelProblem.Severity.WARNING) {
                            problems.append("\n  ").append(problem.getMessage()).append(" @ ").append(problem.getSource());
                        }
                    }
                }
            }
            throw new MavenExecutionException("[mojo-io] the reactor could not be read as it is written, to map "
                    + "its versions: " + e.getMessage() + problems, e);
        } catch (java.io.IOException e) {
            throw new MavenExecutionException("[mojo-io] a POM could not be read to map its versions: "
                    + e.getMessage(), e);
        }
    }

    private VersionMapping.Evaluator evaluator(MavenSession session, java.util.Map<java.nio.file.Path, Object> models) {
        return runtime.getMavenVersion().startsWith("3.")
                ? AsWrittenOnMaven3.evaluator(interpolator.get(), session, cast(models))
                : AsWrittenOnMaven4.evaluator(session, cast(models));
    }

    /**
     * The reactor and the other reactors named ({@code mojoio.reactors}) as Maven reads them, each effective model
     * kept in {@code models} and where Maven read each version of it in {@code located}; the reactor's own projects
     * in {@code reactor} too. Maven 4 reads each root
     * apart, and answers no import of one from another: each other reactor is read first, and its POMs are handed
     * to the next as they are written.
     */
    private java.util.List<VersionMapping.Project> read(MavenSession session, MojoIoConfig config, java.io.File top,
            java.util.Map<java.nio.file.Path, Object> models,
            java.util.Map<java.nio.file.Path, java.util.List<VersionMapping.Located>> located,
            java.util.List<VersionMapping.Project> reactor) throws ProjectBuildingException {
        java.util.List<VersionMapping.Project> projects = new java.util.ArrayList<>();
        java.util.Map<String, java.io.File> written = new java.util.HashMap<>();
        java.util.List<java.io.File> roots = new java.util.ArrayList<>();
        config.reactors().forEach(r -> roots.add(VersionMapping.pomOf(r.toFile()).toFile()));
        roots.add(VersionMapping.pomOf(top).toFile());
        for (java.io.File root : roots) {
            DefaultProjectBuildingRequest request = new DefaultProjectBuildingRequest(session.getProjectBuildingRequest());
            DefaultRepositorySystemSession first = new DefaultRepositorySystemSession(session.getRepositorySession());
            first.setCache(new DefaultRepositoryCache());
            first.setWorkspaceReader(new AsWritten(java.util.Map.copyOf(written), first.getWorkspaceReader()));
            request.setRepositorySession(first);
            request.setResolveDependencies(false);
            request.setProcessPlugins(false);
            java.util.List<VersionMapping.Project> read = new java.util.ArrayList<>();
            try (Lent lent = Lent.to(session.getRepositorySession().getWorkspaceReader(),
                    new AsWritten(java.util.Map.copyOf(written), null))) {
                if (runtime.getMavenVersion().startsWith("3.")) {
                    for (ProjectBuildingResult result : projectBuilder.build(java.util.List.of(root), true, request)) {
                        VersionMapping.Project project = AsWrittenOnMaven3.project(result.getProject(), cast(models));
                        read.add(project);
                        located.put(project.pom(), AsWrittenOnMaven3.located(result.getProject()));
                    }
                } else {
                    read.addAll(AsWrittenOnMaven4.read(session, root.toPath(), cast(models), located));
                }
            }
            if (root == roots.get(roots.size() - 1)) {
                reactor.addAll(read);
            }
            for (VersionMapping.Project project : read) {
                projects.add(project);
                written.putIfAbsent(project.groupId() + ":" + project.artifactId() + ":" + project.version(),
                        project.pom().toFile());
            }
        }
        return projects;
    }

    /**
     * A reader lent to the front of Maven 4's own chain of workspace readers while a reactor is read as written,
     * and taken back after: Maven 4 reads a reactor with its own session, not the one it is given, and fills
     * that chain only once the reactor is read for the build. Maven 3.9's reader is not such a chain, and reads
     * with the session it is given.
     */
    private record Lent(Object chain, java.lang.reflect.Method set, java.util.List<?> before) implements AutoCloseable {

        static Lent to(org.eclipse.aether.repository.WorkspaceReader live, org.eclipse.aether.repository.WorkspaceReader first) {
            if (live == null) {
                return new Lent(null, null, null);
            }
            try {
                java.lang.reflect.Method get = live.getClass().getMethod("getReaders");
                java.lang.reflect.Method set = live.getClass().getMethod("setReaders", java.util.Collection.class);
                java.util.List<Object> before = new java.util.ArrayList<>((java.util.Collection<?>) get.invoke(live));
                java.util.List<Object> with = new java.util.ArrayList<>();
                with.add(first);
                with.addAll(before);
                set.invoke(live, with);
                return new Lent(live, set, before);
            } catch (NoSuchMethodException none) {
                return new Lent(null, null, null);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("[mojo-io] Maven's workspace readers could not be read: " + e, e);
            }
        }

        @Override
        public void close() {
            if (chain == null) {
                return;
            }
            try {
                set.invoke(chain, before);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("[mojo-io] Maven's workspace readers could not be given back: " + e, e);
            }
        }
    }

    /**
     * The POMs of other reactors as they are written, by {@code groupId:artifactId:version}, which a reactor read
     * as written is answered with before anything else: an import or a parent of another reactor at its present
     * version.
     */
    private static final class AsWritten implements org.eclipse.aether.repository.WorkspaceReader {
        private static final org.eclipse.aether.repository.WorkspaceRepository REPOSITORY =
                new org.eclipse.aether.repository.WorkspaceRepository("mojo-io-as-written");
        private final java.util.Map<String, java.io.File> poms;
        private final org.eclipse.aether.repository.WorkspaceReader next;

        AsWritten(java.util.Map<String, java.io.File> poms, org.eclipse.aether.repository.WorkspaceReader next) {
            this.poms = poms;
            this.next = next;
        }

        @Override
        public org.eclipse.aether.repository.WorkspaceRepository getRepository() {
            return next != null ? next.getRepository() : REPOSITORY;
        }

        @Override
        public java.io.File findArtifact(org.eclipse.aether.artifact.Artifact artifact) {
            if ("pom".equals(artifact.getExtension()) && artifact.getClassifier().isEmpty()) {
                java.io.File pom = poms.get(artifact.getGroupId() + ":" + artifact.getArtifactId() + ":"
                        + artifact.getBaseVersion());
                if (pom != null) {
                    return pom;
                }
            }
            return next == null ? null : next.findArtifact(artifact);
        }

        @Override
        public java.util.List<String> findVersions(org.eclipse.aether.artifact.Artifact artifact) {
            return next == null ? java.util.List.of() : next.findVersions(artifact);
        }
    }

    /** The models of one line of Maven, which only that line's reader and evaluator name the type of. */
    @SuppressWarnings("unchecked")
    private static <T> java.util.Map<java.nio.file.Path, T> cast(java.util.Map<java.nio.file.Path, Object> models) {
        return (java.util.Map<java.nio.file.Path, T>) (java.util.Map<?, ?>) models;
    }

    private static java.util.Map<java.nio.file.Path, String> real(java.util.Map<java.nio.file.Path, String> dirs) {
        java.util.Map<java.nio.file.Path, String> out = new java.util.LinkedHashMap<>();
        dirs.forEach((dir, version) -> out.put(VersionMapping.real(dir), version));
        return out;
    }

    /**
     * A release's versions: a POM read without its places, and a project released at a version that is no
     * SNAPSHOT that names one, are refused by name; each mapped POM is written and made its project's file
     * ({@link VersionMapping#projectsRead}). Resolving for a fetch: a repository the fetch does not name for
     * itself, a plugin with no version, and a project Tycho builds that a fetch cannot ask Tycho for, are
     * refused before anything is resolved.
     */
    @Override
    public void afterProjectsRead(MavenSession session) throws MavenExecutionException {
        var config = MojoIoConfig.from(session);
        if (!runtime.getMavenVersion().startsWith("3.")) {
            Continuation.exclude(session, released, false);
        }
        VersionMapping mapping = VersionMapping.current();
        if (mapping != null) {
            java.util.List<MavenProject> all = session.getAllProjects() != null ? session.getAllProjects()
                    : session.getProjects();
            try {
                java.util.List<MavenProject> selected = session.getProjects() == null ? all : session.getProjects();
                mapping.projectsRead(all, p -> config.runs(p) && selected.contains(p));
            } catch (Resolution.Refused e) {
                throw new MavenExecutionException(e.getMessage(),
                        session.getTopLevelProject() == null ? null : session.getTopLevelProject().getFile());
            } catch (java.io.IOException e) {
                throw new MavenExecutionException("[mojo-io] a mapped POM could not be written: " + e.getMessage(), e);
            }
        }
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
            if (config.continues()) {
                Continuation.check(session, executions);
            }
        } catch (Resolution.Refused e) {
            throw new MavenExecutionException(e.getMessage(),
                    session.getTopLevelProject() == null ? null : session.getTopLevelProject().getFile());
        }
        if (config.deployed() != null) {
            java.util.Map<String, String> directories = new java.util.HashMap<>();
            java.nio.file.Path root = Describe.root(session);
            for (MavenProject project : session.getProjects()) {
                directories.put(project.getGroupId() + ":" + project.getArtifactId(),
                        root.relativize(project.getBasedir().toPath().toAbsolutePath().normalize()).toString());
            }
            try {
                deployed.start(config.deployed(), directories);
            } catch (Resolution.Refused e) {
                throw new MavenExecutionException(e.getMessage(), (java.io.File) null);
            }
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
        try {
            finishSession(session);
        } finally {
            // released() reads the mapped project file, even after the last mojo has run.
            VersionMapping.clear();
        }
    }

    private void finishSession(MavenSession session) throws MavenExecutionException {
        StateFiles.reset();
        handed.clear();
        MojoIoConfig config = MojoIoConfig.from(session);
        boolean failed = session.getResult() != null && session.getResult().hasExceptions();
        try {
            deployed.finish();
            if (!config.describes()) {
                stopped(session, config, failed);
            }
        } catch (RuntimeException | MavenExecutionException e) {
            fetch.finish(session.getResult(), false);
            testReport.finish(session, false);
            throw e instanceof MavenExecutionException m ? m
                    : new MavenExecutionException("[mojo-io] " + e.getMessage(), e);
        }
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
     * What a build that stops leaves for the session that continues it, where it passed: for each project whose
     * mojos ran, the hash of each file its state names ({@link Retained}); and, where asked ({@code mojoio.incomplete}), the
     * executions whose state was recorded incomplete, which a tool does not continue from.
     */
    private void stopped(MavenSession session, MojoIoConfig config, boolean failed) throws MavenExecutionException {
        try {
            // A build that failed is no result to continue from: it leaves no hashes, and what it left is refused.
            if (config.stops() && !config.continues() && session.getProjects() != null) {
                for (MavenProject project : session.getProjects()) {
                    if (!config.runs(project) || !strategy.started(session, project)) {
                        continue;
                    }
                    if (failed) {
                        java.nio.file.Files.deleteIfExists(Retained.file(project));
                    } else {
                        Retained.write(project, MojoIoExecutionStrategy.normalizer(session, project));
                    }
                }
            }
            if (config.incomplete() != null) {
                java.util.List<Object> entries = new java.util.ArrayList<>();
                for (MojoIoExecutionStrategy.Incomplete i : strategy.incomplete(session)) {
                    java.util.Map<String, Object> entry = new java.util.LinkedHashMap<>();
                    entry.put("project", i.project());
                    entry.put("execution", i.execution());
                    entry.put("phase", i.phase());
                    entry.put("reason", i.reason());
                    entries.add(entry);
                }
                java.util.Map<String, Object> report = new java.util.LinkedHashMap<>();
                report.put("format", "mojo-io-incomplete");
                report.put("version", 1);
                report.put("incomplete", entries);
                java.nio.file.Files.createDirectories(config.incomplete().getParent());
                java.nio.file.Files.writeString(config.incomplete(), dev.frontseat.mojoio.spec.Json.write(report),
                        java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (java.io.IOException | java.io.UncheckedIOException e) {
            throw new MavenExecutionException("[mojo-io] what the build leaves for the session that continues it "
                    + "could not be written: " + e.getMessage(), e);
        }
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
