package dev.frontseat.mojoio.extension;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.project.MavenProject;

/**
 * What Eclipse Tycho downloads while it builds a project, beyond what Maven's resolver resolves for it,
 * fetched by asking Tycho itself, as its mojos ask it: so that a fetch holds an offline build of a
 * project Tycho builds, and does not leave its classpath incomplete.
 *
 * <ul>
 *   <li>the artifacts of the project's target platform that no project of the reactor builds, its
 *       fragments among them ({@code DependencyArtifacts}): bundles of p2 and their sources, which
 *       Tycho fetches when a mojo first asks where one is;</li>
 *   <li>what Tycho's classpath contributors add to the project's classpath, for its compile and its
 *       tests, as its compiler finds them, in every plugin of the build
 *       ({@code PluginRealmHelper.visitPluginExtensions}): the specification packages of OSGi's
 *       annotations, Declarative Services' among them.</li>
 * </ul>
 *
 * <p>Tycho is reached by name, through the project's realm, where its build extension is, not compiled
 * against: a project without Tycho there asks it nothing. A Tycho that cannot be asked so is refused by
 * name, since a fetch that left what it reads out would claim
 * to hold a build it does not.
 */
final class TychoReads {

    private static final String MANAGER = "org.eclipse.tycho.core.TychoProjectManager";
    private static final String HELPER = "org.eclipse.tycho.helper.PluginRealmHelper";

    private TychoReads() {}

    static void fetch(org.codehaus.plexus.PlexusContainer container, MavenSession session, MavenProject project) {
        // Tycho is a build extension: its classes are in the project's realm, or the project is not
        // one Tycho builds.
        ClassLoader realm = project.getClassRealm();
        Class<?> managerType;
        try {
            managerType = realm == null ? null : realm.loadClass(MANAGER);
        } catch (ClassNotFoundException notTycho) {
            managerType = null;
        }
        if (managerType == null) {
            return;
        }
        ClassLoader before = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(realm);
        try {
            ClassLoader tycho = managerType.getClassLoader();
            Object manager = container.lookup(managerType);
            Optional<?> artifacts = (Optional<?>) manager.getClass()
                    .getMethod("getDependencyArtifacts", MavenProject.class).invoke(manager, project);
            if (artifacts.isPresent()) {
                Class<?> dependencies = Class.forName("org.eclipse.tycho.DependencyArtifacts", false, tycho);
                Class<?> descriptor = Class.forName("org.eclipse.tycho.ArtifactDescriptor", false, tycho);
                List<Object> each = new ArrayList<>((Collection<?>) dependencies.getMethod("getArtifacts").invoke(artifacts.get()));
                each.addAll((Collection<?>) dependencies.getMethod("getFragments").invoke(artifacts.get()));
                Method reactor = descriptor.getMethod("getMavenProject");
                Method location = descriptor.getMethod("getLocation", boolean.class);
                for (Object artifact : each) {
                    if (reactor.invoke(artifact) == null && location.invoke(artifact, true) == null) {
                        throw refused(project, descriptor.getMethod("getKey").invoke(artifact) + " could not be fetched");
                    }
                }
            }
            Object helper = container.lookup(Class.forName(HELPER, false, tycho));
            Class<?> contributor = Class.forName("org.eclipse.tycho.classpath.ClasspathContributor", false, tycho);
            Method entries = contributor.getMethod("getAdditionalClasspathEntries", MavenProject.class, String.class);
            Method locations = Class.forName("org.eclipse.tycho.ClasspathEntry", false, tycho).getMethod("getLocations");
            Method visit = helper.getClass().getMethod("visitPluginExtensions", MavenProject.class, MavenSession.class,
                    Class.class, Consumer.class);
            for (String scope : List.of("compile", "test")) {
                Consumer<Object> ask = c -> {
                    try {
                        List<?> added = (List<?>) entries.invoke(c, project, scope);
                        for (Object entry : added == null ? List.of() : added) {
                            for (Object file : (List<?>) locations.invoke(entry)) {
                                if (!(file instanceof File f) || !f.exists()) {
                                    throw refused(project, c.getClass().getName() + " added " + file + ", which is not there");
                                }
                            }
                        }
                    } catch (ReflectiveOperationException e) {
                        throw refused(project, e);
                    }
                };
                visit.invoke(helper, project, session, contributor, ask);
            }
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Resolution.Refused r) {
                throw r;
            }
            throw refused(project, e.getCause());
        } catch (ReflectiveOperationException | org.codehaus.plexus.component.repository.exception.ComponentLookupException e) {
            throw refused(project, e);
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    private static Resolution.Refused refused(MavenProject project, Throwable cause) {
        return refused(project, "Tycho could not be asked what it reads (" + cause + ")");
    }

    private static Resolution.Refused refused(MavenProject project, String why) {
        return new Resolution.Refused("tycho", project.getGroupId() + ":" + project.getArtifactId() + ": " + why
                + ", so a fetch would not hold what Tycho reads while it builds it.");
    }
}
