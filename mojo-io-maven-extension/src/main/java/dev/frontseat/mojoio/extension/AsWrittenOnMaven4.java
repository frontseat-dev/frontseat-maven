package dev.frontseat.mojoio.extension;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Collectors;
import org.apache.maven.api.Session;
import org.apache.maven.api.model.Model;
import org.apache.maven.api.model.Parent;
import org.apache.maven.api.model.Profile;
import org.apache.maven.api.services.BuilderProblem;
import org.apache.maven.api.services.ModelBuilder;
import org.apache.maven.api.services.ModelBuilderException;
import org.apache.maven.api.services.ModelBuilderRequest;
import org.apache.maven.api.services.ModelBuilderResult;
import org.apache.maven.api.services.Sources;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenSession;

/**
 * A reactor read as it is written on Maven 4 ({@link VersionMapping}'s pass 1): by Maven 4's own model builder,
 * as its project builder reads a reactor, with the request's profiles and properties. Not through the project
 * builder, which on Maven 4 loads each project's build extensions whatever it is told: a reactor that loads one
 * at a version its release maps from could not be read as written. Loaded on Maven 4 alone.
 */
final class AsWrittenOnMaven4 {

    private AsWrittenOnMaven4() {}

    /** What Maven 4 could not read of a reactor, as it said it. */
    static final class Unread extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Unread(String problems) {
            super(problems);
        }
    }

    private static Session session(MavenSession maven) {
        try {
            return (Session) maven.getClass().getMethod("getSession").invoke(maven);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("[mojo-io] Maven 4's session could not be had: " + e, e);
        }
    }

    /** Each project's effective model as Maven 4 read it, by its POM's real path. */
    static List<VersionMapping.Project> read(MavenSession maven, Path pom, Map<Path, Model> models,
                                             Map<Path, List<VersionMapping.Located>> located) {
        Session session = session(maven);
        MavenExecutionRequest given = maven.getRequest();
        List<Profile> profiles = new ArrayList<>();
        for (Object each : given.getProfiles()) {
            try {
                profiles.add((Profile) each.getClass().getMethod("getDelegate").invoke(each));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("[mojo-io] a profile of the settings could not be read: " + e, e);
            }
        }
        ModelBuilderRequest request = ModelBuilderRequest.builder()
                .session(session)
                .source(Sources.buildSource(pom))
                .requestType(ModelBuilderRequest.RequestType.BUILD_PROJECT)
                .recursive(true)
                .locationTracking(true)
                .profiles(profiles)
                .activeProfileIds(given.getActiveProfiles())
                .inactiveProfileIds(given.getInactiveProfiles())
                .systemProperties(map(given.getSystemProperties()))
                .userProperties(map(given.getUserProperties()))
                .repositories(session.getRemoteRepositories())
                .build();
        ModelBuilderResult result;
        try {
            result = session.getService(ModelBuilder.class).newSession().build(request);
        } catch (ModelBuilderException e) {
            String problems = e.getResult() == null ? e.getMessage() : e.getResult().getProblemCollector().problems()
                    .filter(p -> p.getSeverity() != BuilderProblem.Severity.WARNING)
                    .map(p -> p.getMessage() + " @ " + p.getLocation())
                    .collect(Collectors.joining("\n  ", "\n  ", ""));
            throw new Unread(problems);
        }
        List<VersionMapping.Project> out = new ArrayList<>();
        add(result, out, models, located);
        return out;
    }

    private static void add(ModelBuilderResult result, List<VersionMapping.Project> out, Map<Path, Model> models,
                            Map<Path, List<VersionMapping.Located>> located) {
        Model model = result.getEffectiveModel();
        if (model != null && model.getPomFile() != null) {
            Parent parent = model.getParent();
            Properties properties = new Properties();
            properties.putAll(model.getProperties());
            Path pom = VersionMapping.real(model.getPomFile());
            java.util.Set<String> active = new java.util.TreeSet<>();
            // The profiles Maven activated in each model of the lineage, by the model's id (groupId:artifactId:version
            // as it is written): the project's own model is the one of its groupId and artifactId, which no parent
            // shares with it. The settings' profiles are said apart.
            for (Map.Entry<String, List<Profile>> each : result.getActivePomProfilesByModel().entrySet()) {
                String[] id = each.getKey().split(":", -1);
                // The id is the model's as written, before interpolation: a groupId written as an expression is
                // told by the artifactId, which a parent written with that expression cannot share with the child.
                boolean group = id.length >= 2 && (id[0].equals(model.getGroupId()) || id[0].contains("${"));
                if (group && id[1].equals(model.getArtifactId())) {
                    each.getValue().forEach(profile -> active.add(profile.getId()));
                }
            }
            models.put(pom, model);
            if (located != null) {
                located.put(pom, located(model));
            }
            Map<String, java.util.Set<String>> lineageActive = new java.util.HashMap<>();
            for (Map.Entry<String, List<Profile>> each : result.getActivePomProfilesByModel().entrySet()) {
                String[] id = each.getKey().split(":", -1);
                if (id.length >= 2) {
                    java.util.Set<String> ids = lineageActive.computeIfAbsent(id[0] + ":" + id[1], k -> new java.util.TreeSet<>());
                    each.getValue().forEach(profile -> ids.add(profile.getId()));
                }
            }
            out.add(new VersionMapping.Project(pom, model.getGroupId(), model.getArtifactId(), model.getVersion(),
                    parent == null ? null : parent.getGroupId(), parent == null ? null : parent.getArtifactId(),
                    parent == null ? null : parent.getVersion(), properties, active, lineageActive));
        }
        for (ModelBuilderResult child : result.getChildren()) {
            add(child, out, models, located);
        }
    }

    /** What an effective model says of each entry of a key, read through Maven 4's own Maven 3.9 API of it. */
    static Map<String, VersionMapping.Read> facts(Model model) {
        try {
            return VersionMapping.facts(org.apache.maven.model.Model.class.getConstructor(Model.class).newInstance(model));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("[mojo-io] Maven 4's model could not be read as Maven 3.9's: " + e, e);
        }
    }

    /** Where Maven 4 says it read each version of an effective model, by the file it was in. */
    static List<VersionMapping.Located> located(Model model) {
        List<org.apache.maven.api.model.InputLocation> at = new ArrayList<>();
        model.getDependencies().forEach(d -> at.add(d.getLocation("version")));
        if (model.getDependencyManagement() != null) {
            model.getDependencyManagement().getDependencies().forEach(d -> at.add(d.getLocation("version")));
        }
        if (model.getBuild() != null) {
            List<org.apache.maven.api.model.Plugin> plugins = new ArrayList<>(model.getBuild().getPlugins());
            if (model.getBuild().getPluginManagement() != null) {
                plugins.addAll(model.getBuild().getPluginManagement().getPlugins());
            }
            for (org.apache.maven.api.model.Plugin plugin : plugins) {
                at.add(plugin.getLocation("version"));
                plugin.getDependencies().forEach(d -> at.add(d.getLocation("version")));
            }
            model.getBuild().getExtensions().forEach(e -> at.add(e.getLocation("version")));
        }
        List<VersionMapping.Located> out = new ArrayList<>();
        for (org.apache.maven.api.model.InputLocation each : at) {
            if (each != null && each.getSource() != null && each.getSource().getLocation() != null) {
                Path file = VersionMapping.fileOf(each.getSource().getLocation());
                if (file != null) {
                    out.add(new VersionMapping.Located(file, each.getLineNumber(), each.getColumnNumber()));
                }
            }
        }
        return out;
    }

    /** What Maven 4's own interpolator makes of texts of a project's POM, in {@code maven}'s session. */
    static VersionMapping.Evaluator evaluator(MavenSession maven, Map<Path, Model> models) {
        Session session = session(maven);
        org.apache.maven.api.services.model.ModelInterpolator interpolator;
        try {
            interpolator = session.getService(org.apache.maven.api.services.Lookup.class)
                    .lookup(org.apache.maven.api.services.model.ModelInterpolator.class);
        } catch (RuntimeException e) {
            throw new Resolution.Refused("version-mapping", "this Maven gives no interpolator of a model, by which "
                    + "the versions a POM writes are read as Maven reads them: " + e.getMessage());
        }
        MavenExecutionRequest given = maven.getRequest();
        Map<String, String> user = map(given.getUserProperties());
        Map<String, String> system = map(given.getSystemProperties());
        return (project, properties, texts) -> {
            ModelBuilderRequest request = ModelBuilderRequest.builder()
                    .session(session)
                    .source(Sources.buildSource(project.pom()))
                    .requestType(ModelBuilderRequest.RequestType.BUILD_PROJECT)
                    .userProperties(user)
                    .systemProperties(system)
                    .build();
            List<org.apache.maven.api.model.Dependency> places = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                places.add(org.apache.maven.api.model.Dependency.newBuilder().groupId("mojo-io")
                        .artifactId("place" + i).version(texts.get(i)).build());
            }
            Model effective = models.get(project.pom());
            // The project at the version it is read at (as written, or as mapped), and its parent's.
            Model.Builder builder = Model.newBuilder(effective, true).version(project.version())
                    .properties(map(properties)).dependencies(places);
            if (effective.getParent() != null && project.parentVersion() != null) {
                builder.parent(effective.getParent().withVersion(project.parentVersion()));
            }
            Model model = builder.build();
            Model read = interpolator.interpolateModel(model, effective.getProjectDirectory(), request,
                    new Problems());
            List<String> out = new ArrayList<>();
            read.getDependencies().forEach(d -> out.add(d.getVersion()));
            return out;
        };
    }

    /** Where Maven 4's interpolator says what it could not evaluate: it leaves that as written, as Maven does. */
    private static final class Problems implements org.apache.maven.api.services.ModelProblemCollector {
        private final org.apache.maven.api.services.ProblemCollector<org.apache.maven.api.services.ModelProblem> problems =
                org.apache.maven.api.services.ProblemCollector.create(100);
        private String source;
        private Model root;

        @Override
        public org.apache.maven.api.services.ProblemCollector<org.apache.maven.api.services.ModelProblem> getProblemCollector() {
            return problems;
        }

        @Override
        public void add(BuilderProblem.Severity severity, org.apache.maven.api.services.ModelProblem.Version version,
                        String message, org.apache.maven.api.model.InputLocation location, Exception exception) {
            // Maven leaves what it could not evaluate as written; so is it read here.
        }

        @Override
        public ModelBuilderException newModelBuilderException() {
            throw new UnsupportedOperationException("[mojo-io] no model is built here");
        }

        @Override
        public void setSource(String source) {
            this.source = source;
        }

        @Override
        public void setSource(Model model) {
            this.source = model == null ? null : model.getId();
        }

        @Override
        public String getSource() {
            return source;
        }

        @Override
        public void setRootModel(Model model) {
            this.root = model;
        }

        @Override
        public Model getRootModel() {
            return root;
        }
    }

    private static Map<String, String> map(Properties properties) {
        Map<String, String> out = new java.util.HashMap<>();
        properties.stringPropertyNames().forEach(name -> out.put(name, properties.getProperty(name)));
        return out;
    }
}
