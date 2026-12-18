package dev.frontseat.mojoio.extension;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Model;
import org.apache.maven.model.Parent;
import org.apache.maven.model.Profile;
import org.apache.maven.model.building.DefaultModelBuildingRequest;
import org.apache.maven.model.interpolation.ModelInterpolator;
import org.apache.maven.project.MavenProject;

/**
 * A reactor read as it is written on Maven 3.9 ({@link VersionMapping}'s pass 1): what of a project its places
 * are read by, and what Maven 3.9 makes of a text of its POM. Loaded on Maven 3.9 alone.
 */
final class AsWrittenOnMaven3 {

    private AsWrittenOnMaven3() {}

    /** The project as Maven 3.9's project builder read it; its effective model kept in {@code models}. */
    static VersionMapping.Project project(MavenProject project, Map<Path, Model> models) {
        Parent parent = project.getModel().getParent();
        Path pom = VersionMapping.real(project.getFile().toPath());
        models.put(pom, project.getModel());
        return new VersionMapping.Project(pom, project.getGroupId(), project.getArtifactId(), project.getVersion(),
                parent == null ? null : parent.getGroupId(), parent == null ? null : parent.getArtifactId(),
                parent == null ? null : parent.getVersion(), project.getProperties(), active(project),
                lineageActive(project));
    }

    /**
     * The profiles Maven activated of each model of the project's lineage, in the project (a parent's profile is
     * activated in each project that inherits it), by the model's groupId:artifactId.
     */
    private static Map<String, Set<String>> lineageActive(MavenProject project) {
        Map<String, Set<String>> out = new java.util.HashMap<>();
        project.getInjectedProfileIds().forEach((modelId, ids) -> {
            String[] id = modelId.split(":");
            if (id.length >= 2) {
                out.computeIfAbsent(id[0] + ":" + id[1], k -> new TreeSet<>()).addAll(ids);
            }
        });
        return out;
    }

    /**
     * The ids of the project's own POM's profiles that are active. Maven 3.9 says the active profiles of the
     * project's own model and those of the settings ({@code DefaultProjectBuilder}): of them, those the POM
     * holds ({@link Profile#SOURCE_POM}).
     */
    private static Set<String> active(MavenProject project) {
        Set<String> own = new HashSet<>();
        if (project.getOriginalModel() != null) {
            project.getOriginalModel().getProfiles().forEach(p -> own.add(p.getId()));
        }
        Set<String> out = new TreeSet<>();
        for (Profile profile : project.getActiveProfiles()) {
            if (Profile.SOURCE_POM.equals(profile.getSource()) && own.contains(profile.getId())) {
                out.add(profile.getId());
            }
        }
        return out;
    }

    /** Where Maven 3.9 says it read each version of the project's effective model, by the file it was in. */
    static List<VersionMapping.Located> located(MavenProject project) {
        Model model = project.getModel();
        List<org.apache.maven.model.InputLocation> at = new ArrayList<>();
        model.getDependencies().forEach(d -> at.add(d.getLocation("version")));
        if (model.getDependencyManagement() != null) {
            model.getDependencyManagement().getDependencies().forEach(d -> at.add(d.getLocation("version")));
        }
        if (model.getBuild() != null) {
            List<org.apache.maven.model.Plugin> plugins = new ArrayList<>(model.getBuild().getPlugins());
            if (model.getBuild().getPluginManagement() != null) {
                plugins.addAll(model.getBuild().getPluginManagement().getPlugins());
            }
            for (org.apache.maven.model.Plugin plugin : plugins) {
                at.add(plugin.getLocation("version"));
                plugin.getDependencies().forEach(d -> at.add(d.getLocation("version")));
            }
            model.getBuild().getExtensions().forEach(e -> at.add(e.getLocation("version")));
        }
        List<VersionMapping.Located> out = new ArrayList<>();
        for (org.apache.maven.model.InputLocation each : at) {
            if (each != null && each.getSource() != null && each.getSource().getLocation() != null) {
                Path file = VersionMapping.fileOf(each.getSource().getLocation());
                if (file != null) {
                    out.add(new VersionMapping.Located(file, each.getLineNumber(), each.getColumnNumber()));
                }
            }
        }
        return out;
    }

    /**
     * What Maven 3.9's own interpolator makes of texts of a project's POM, in {@code session}: interpolated as
     * the project's effective model, as Maven read it ({@code models}), with {@code properties} as its
     * properties and a dependency for each text.
     */
    static VersionMapping.Evaluator evaluator(ModelInterpolator interpolator, MavenSession session,
                                              Map<Path, Model> models) {
        return (project, properties, texts) -> {
            Model model = models.get(project.pom()).clone();
            // The project at the version it is read at (as written, or as mapped), and its parent's.
            model.setVersion(project.version());
            if (model.getParent() != null && project.parentVersion() != null) {
                model.getParent().setVersion(project.parentVersion());
            }
            Properties own = new Properties();
            own.putAll(properties);
            model.setProperties(own);
            List<Dependency> places = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                Dependency place = new Dependency();
                place.setGroupId("mojo-io");
                place.setArtifactId("place" + i);
                place.setVersion(texts.get(i));
                places.add(place);
            }
            model.setDependencies(places);
            DefaultModelBuildingRequest request = new DefaultModelBuildingRequest();
            request.setUserProperties(session.getUserProperties());
            request.setSystemProperties(session.getSystemProperties());
            request.setBuildStartTime(session.getRequest().getStartTime());
            Model read = interpolator.interpolateModel(model, model.getProjectDirectory(), request, problem -> { });
            List<String> out = new ArrayList<>();
            read.getDependencies().forEach(d -> out.add(d.getVersion()));
            return out;
        };
    }
}
