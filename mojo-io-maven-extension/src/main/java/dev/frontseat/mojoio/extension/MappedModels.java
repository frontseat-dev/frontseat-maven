package dev.frontseat.mojoio.extension;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.apache.maven.api.di.Named;
import org.apache.maven.api.di.Singleton;
import org.apache.maven.api.model.Build;
import org.apache.maven.api.model.BuildBase;
import org.apache.maven.api.model.Dependency;
import org.apache.maven.api.model.DependencyManagement;
import org.apache.maven.api.model.Model;
import org.apache.maven.api.model.ModelBase;
import org.apache.maven.api.model.Plugin;
import org.apache.maven.api.model.PluginManagement;
import org.apache.maven.api.model.Profile;
import org.apache.maven.api.spi.ModelTransformer;

/**
 * Maven 4's reading of a POM, with a release's versions mapped ({@link VersionMapping}) where the POM is one
 * whose places were decided: the file model, as Maven read it from the POM and before anything is made of it.
 * Maven 4 does not read POMs through Maven 3.9's component ({@link MappedPoms}), and finds this one by its own
 * index ({@code META-INF/maven/org.apache.maven.api.di.Inject}), which Maven 3.9 does not read.
 */
@Named
@Singleton
public class MappedModels implements ModelTransformer {

    @Override
    public Model transformFileModel(Model model) {
        VersionMapping mapping = VersionMapping.current();
        if (mapping == null || model == null || model.getPomFile() == null) {
            return model;
        }
        Path pom = model.getPomFile();
        Model out = model;
        for (VersionMapping.Place place : mapping.placesOf(pom)) {
            try {
                out = apply(out, place, pom);
            } catch (NullPointerException | IndexOutOfBoundsException e) {
                throw VersionMapping.missing(place, pom);
            }
        }
        for (VersionMapping.Added added : mapping.addedOf(pom)) {
            out = add(out, added);
        }
        return out;
    }

    /** Adds an entry to a file model, as {@link VersionMapping#edits} writes it in the POM's text. */
    private static Model add(Model model, VersionMapping.Added a) {
        switch (a.kind()) {
            case MANAGED: {
                DependencyManagement managed = model.getDependencyManagement() == null
                        ? DependencyManagement.newInstance() : model.getDependencyManagement();
                List<Dependency> all = new ArrayList<>(managed.getDependencies());
                all.add(dependency(a.groupId(), a.artifactId(), a.version(), a.type(), a.classifier(), a.imported(), a.copied()));
                return model.withDependencyManagement(managed.withDependencies(all));
            }
            case DEPENDENCY: {
                List<Dependency> all = new ArrayList<>(model.getDependencies());
                all.add(dependency(a.groupId(), a.artifactId(), a.version(), a.type(), a.classifier(), false, a.copied()));
                return model.withDependencies(all);
            }
            case EXTENSION: {
                Build build = model.getBuild() == null ? Build.newInstance() : model.getBuild();
                List<org.apache.maven.api.model.Extension> all = new ArrayList<>(build.getExtensions());
                all.add(org.apache.maven.api.model.Extension.newBuilder().groupId(a.groupId())
                        .artifactId(a.artifactId()).version(a.version()).build());
                return model.withBuild(build.withExtensions(all));
            }
            default: {
                Build build = model.getBuild() == null ? Build.newInstance() : model.getBuild();
                boolean managed = a.kind() == VersionMapping.Kind.MANAGED_PLUGIN;
                PluginManagement management = build.getPluginManagement() == null
                        ? PluginManagement.newInstance() : build.getPluginManagement();
                List<Plugin> plugins = new ArrayList<>(managed ? management.getPlugins() : build.getPlugins());
                if (a.dependencyGroupId() != null) {
                    Dependency dependency = dependency(a.dependencyGroupId(), a.dependencyArtifactId(), a.version(),
                            a.dependencyType(), a.dependencyClassifier(), false, a.copied());
                    if (a.plugin() >= 0) {
                        Plugin p = plugins.get(a.plugin());
                        List<Dependency> deps = new ArrayList<>(p.getDependencies());
                        deps.add(dependency);
                        plugins.set(a.plugin(), p.withDependencies(deps));
                    } else {
                        plugins.add(Plugin.newBuilder().groupId(a.groupId()).artifactId(a.artifactId())
                                .dependencies(List.of(dependency)).build());
                    }
                } else {
                    plugins.add(Plugin.newBuilder().groupId(a.groupId()).artifactId(a.artifactId()).version(a.version())
                            .build());
                }
                Build changed = managed ? build.withPluginManagement(management.withPlugins(plugins))
                        : build.withPlugins(plugins);
                return model.withBuild(changed);
            }
        }
    }

    private static Dependency dependency(String group, String artifact, String version, String type, String classifier,
                                         boolean imported, VersionMapping.Copied copied) {
        Dependency.Builder d = Dependency.newBuilder().groupId(group).artifactId(artifact).version(version);
        if (type != null && !type.isEmpty() && !type.equals("jar")) {
            d.type(type);
        }
        if (classifier != null && !classifier.isEmpty()) {
            d.classifier(classifier);
        }
        if (copied.scope() != null) {
            d.scope(copied.scope());
        } else if (imported) {
            d.scope("import");
        }
        if (copied.optional() != null) {
            d.optional(copied.optional());
        }
        if (copied.systemPath() != null) {
            d.systemPath(copied.systemPath());
        }
        if (!copied.exclusions().isEmpty()) {
            List<org.apache.maven.api.model.Exclusion> exclusions = new ArrayList<>();
            for (List<String> e : copied.exclusions()) {
                exclusions.add(org.apache.maven.api.model.Exclusion.newBuilder().groupId(e.get(0)).artifactId(e.get(1)).build());
            }
            d.exclusions(exclusions);
        }
        return d.build();
    }

    private static Model apply(Model model, VersionMapping.Place place, Path pom) {
        String version = place.version();
        return switch (place.kind()) {
            case OWN -> model.withVersion(version);
            case PARENT -> {
                VersionMapping.check(place, model.getParent().getGroupId(), model.getParent().getArtifactId(), pom);
                yield model.withParent(model.getParent().withVersion(version));
            }
            case EXTENSION -> {
                Build build = model.getBuild();
                yield model.withBuild(build.withExtensions(at(build.getExtensions(), place.index(), e -> {
                    VersionMapping.check(place, e.getGroupId(), e.getArtifactId(), pom);
                    return e.withVersion(version);
                })));
            }
            default -> place.profile() < 0 ? (Model) base(model, place, pom)
                    : model.withProfiles(at(model.getProfiles(), place.profile(), p -> (Profile) base(p, place, pom)));
        };
    }

    /** The place in a project's or a profile's dependencies or build. */
    private static ModelBase base(ModelBase base, VersionMapping.Place place, Path pom) {
        UnaryOperator<Dependency> dependency = d -> {
            VersionMapping.check(place, d.getGroupId(), d.getArtifactId(), pom);
            return d.withVersion(place.version());
        };
        switch (place.kind()) {
            case DEPENDENCY:
                return base.withDependencies(at(base.getDependencies(), place.index(), dependency));
            case MANAGED: {
                DependencyManagement managed = base.getDependencyManagement();
                return base.withDependencyManagement(managed.withDependencies(
                        at(managed.getDependencies(), place.index(), dependency)));
            }
            default: {
                UnaryOperator<Plugin> plugin = p -> {
                    if (place.dependency() < 0) {
                        VersionMapping.check(place, p.getGroupId(), p.getArtifactId(), pom);
                        return p.withVersion(place.version());
                    }
                    return p.withDependencies(at(p.getDependencies(), place.dependency(), dependency));
                };
                if (base instanceof Model model) {
                    return model.withBuild((Build) plugins(model.getBuild(), place, plugin));
                }
                Profile profile = (Profile) base;
                return profile.withBuild(plugins(profile.getBuild(), place, plugin));
            }
        }
    }

    private static BuildBase plugins(BuildBase build, VersionMapping.Place place, UnaryOperator<Plugin> plugin) {
        if (place.kind() == VersionMapping.Kind.PLUGIN) {
            return build.withPlugins(at(build.getPlugins(), place.index(), plugin));
        }
        PluginManagement managed = build.getPluginManagement();
        return build.withPluginManagement(managed.withPlugins(at(managed.getPlugins(), place.index(), plugin)));
    }

    private static <T> List<T> at(List<T> list, int index, UnaryOperator<T> change) {
        List<T> out = new ArrayList<>(list);
        out.set(index, change.apply(out.get(index)));
        return out;
    }
}
