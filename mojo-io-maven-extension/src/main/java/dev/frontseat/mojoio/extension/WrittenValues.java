package dev.frontseat.mojoio.extension;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.maven.model.BuildBase;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginContainer;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.model.Profile;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.descriptor.Parameter;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/**
 * A mojo parameter's value as the POMs write it, before Maven builds the model: the project's and its
 * parents' own POMs and their active profiles. Maven evaluates what a value is made of when it builds the
 * model, so a value made of what differs each time the build runs, or wherever it runs, is fixed then: the
 * value a dry run says is not the one a later build has.
 */
final class WrittenValues {

    private static final Pattern PROPERTY = Pattern.compile("\\$\\{([^}]+)}");

    private final MavenProject project;
    private final MojoExecution execution;

    WrittenValues(MavenProject project, MojoExecution execution) {
        this.project = project;
        this.execution = execution;
    }

    /**
     * What differs each time the build runs or wherever it runs that the parameter's value is made of, as
     * written ({@code ${maven.build.timestamp}}, {@code ${env.…}}), or {@code null} where nothing does.
     */
    String varying(String parameter) {
        for (String written : parameter(parameter)) {
            String found = varyingIn(written, 0);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private String varyingIn(String written, int depth) {
        if (written == null || depth > 16) {
            return null;
        }
        Matcher m = PROPERTY.matcher(written);
        while (m.find()) {
            String name = m.group(1);
            if (name.equals("maven.build.timestamp") || name.startsWith("env.")) {
                return m.group();
            }
            for (String inner : of(name)) {
                String found = varyingIn(inner, depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /** Each value a name stands for, as the POMs write it. */
    private List<String> of(String name) {
        List<String> values = new ArrayList<>();
        switch (name) {
            case "project.build.finalName" -> {
                eachBuild(b -> values.add(b.getFinalName()));
                values.add("${project.artifactId}-${project.version}");
            }
            case "project.build.directory" -> {
                eachBuild(b -> values.add(b.getDirectory()));
                values.add("${project.basedir}/target");
            }
            case "project.version" -> {
                for (Model model : models()) {
                    values.add(model.getVersion());
                    if (model.getParent() != null) {
                        values.add(model.getParent().getVersion());
                    }
                }
            }
            default -> {
                if (name.startsWith("project.") || name.startsWith("pom.") || name.equals("basedir")) {
                    break;
                }
                for (Model model : models()) {
                    values.add(model.getProperties().getProperty(name));
                }
                for (Profile profile : profiles()) {
                    values.add(profile.getProperties().getProperty(name));
                }
            }
        }
        values.removeIf(v -> v == null);
        return values;
    }

    /** What the POMs write for the parameter, and its default. */
    private List<String> parameter(String name) {
        List<String> values = new ArrayList<>();
        String key = execution.getGroupId() + ":" + execution.getArtifactId();
        List<PluginContainer> containers = new ArrayList<>();
        for (Model model : models()) {
            if (model.getBuild() != null) {
                containers.add(model.getBuild());
                if (model.getBuild().getPluginManagement() != null) {
                    containers.add(model.getBuild().getPluginManagement());
                }
            }
        }
        for (Profile profile : profiles()) {
            if (profile.getBuild() != null) {
                containers.add(profile.getBuild());
                if (profile.getBuild().getPluginManagement() != null) {
                    containers.add(profile.getBuild().getPluginManagement());
                }
            }
        }
        for (PluginContainer container : containers) {
            for (Plugin plugin : container.getPlugins()) {
                if (!key.equals(plugin.getGroupId() + ":" + plugin.getArtifactId())
                        && !(plugin.getGroupId() == null && key.equals("org.apache.maven.plugins:" + plugin.getArtifactId()))) {
                    continue;
                }
                values.add(child(plugin.getConfiguration(), name));
                for (PluginExecution e : plugin.getExecutions()) {
                    if (e.getId().equals(execution.getExecutionId())) {
                        values.add(child(e.getConfiguration(), name));
                    }
                }
            }
        }
        if (execution.getMojoDescriptor() != null) {
            Parameter parameter = execution.getMojoDescriptor().getParameterMap().get(name);
            if (parameter != null) {
                values.add(parameter.getDefaultValue());
                values.add(parameter.getExpression());
            }
        }
        values.removeIf(v -> v == null);
        return values;
    }

    private static String child(Object configuration, String name) {
        if (configuration instanceof Xpp3Dom dom && dom.getChild(name) != null) {
            return dom.getChild(name).getValue();
        }
        return null;
    }

    private void eachBuild(java.util.function.Consumer<org.apache.maven.model.Build> each) {
        for (Model model : models()) {
            if (model.getBuild() != null) {
                each.accept(model.getBuild());
            }
        }
        for (Profile profile : profiles()) {
            BuildBase build = profile.getBuild();
            if (build != null) {
                org.apache.maven.model.Build as = new org.apache.maven.model.Build();
                as.setFinalName(build.getFinalName());
                as.setDirectory(build.getDirectory());
                each.accept(as);
            }
        }
    }

    /** The POMs of the project and its parents, as written. */
    private List<Model> models() {
        List<Model> models = new ArrayList<>();
        for (MavenProject p = project; p != null; p = p.getParent()) {
            if (p.getOriginalModel() != null) {
                models.add(p.getOriginalModel());
            }
        }
        return models;
    }

    /** The active profiles of the project and its parents, as written. */
    private List<Profile> profiles() {
        List<Profile> profiles = new ArrayList<>();
        for (MavenProject p = project; p != null; p = p.getParent()) {
            if (p.getActiveProfiles() != null) {
                profiles.addAll(p.getActiveProfiles());
            }
        }
        return profiles;
    }
}
