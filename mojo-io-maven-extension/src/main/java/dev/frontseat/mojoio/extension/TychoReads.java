package dev.frontseat.mojoio.extension;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Plugin;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/**
 * What Eclipse Tycho downloads while it builds a project, beyond what Maven's resolver resolves for it:
 * asked of Tycho itself, as its mojos ask it, and refused by name where a goal reads more than a fetch
 * can ask for, so that a fetch never passes for a build it does not hold.
 *
 * <p>Asked, of Tycho 4.0.6 or later, for a project Tycho builds:
 * <ul>
 *   <li>the artifacts of the project's target platform that no project of the reactor builds, its
 *       fragments among them ({@code TychoProjectManager.getDependencyArtifacts}): bundles of p2 and
 *       their sources, which Tycho fetches when a mojo first asks where one is;</li>
 *   <li>for a bundle ({@code OsgiBundleProject}), what Tycho's classpath contributors add to its
 *       classpath, for its compile and its tests, in every plugin of the build
 *       ({@code PluginRealmHelper.visitPluginExtensions}), as {@code TychoProjectManager} asks them:
 *       the specification packages of OSGi's annotations, Declarative Services' among them, what a target
 *       definition names as implicit dependencies, and what {@code pde.bnd} adds. A contributor swallows a
 *       failure to resolve, so each of these fails the fetch: a contributor of a specification package
 *       ({@code AbstractSpecificationClasspathContributor}) that answers nothing for a project it applies
 *       to ({@code isValidProject}); the target platform's that answers fewer entries than the target
 *       definitions name implicit dependencies; and an entry of no file, or of a file that is not there
 *       outside the project's own directory (what a mojo of the project makes, which no fetch runs, is
 *       inside it).</li>
 * </ul>
 *
 * <p>Refused by name ({@link #refuseGoals}), where the execution is not skipped, since each resolves as it
 * runs what no fetch is told of:
 * <ul>
 *   <li>{@code tycho-surefire-plugin}'s {@code test}, {@code plugin-test} and {@code bnd-test}: the OSGi
 *       or bnd runtime the tests run in ({@code AbstractEclipseTestMojo}, {@code BndTestMojo});</li>
 *   <li>{@code tycho-p2-director-plugin}'s {@code materialize-products} and {@code director}: the
 *       products' installations;</li>
 *   <li>{@code tycho-eclipse-plugin}'s {@code eclipse-run} and {@code eclipse-build}, and
 *       {@code tycho-apitools-plugin}'s {@code verify}: the Eclipse application each runs, and the API
 *       baseline;</li>
 *   <li>{@code target-platform-configuration}'s {@code mirror-target-platform}, and
 *       {@code tycho-p2-extras-plugin}'s {@code mirror} and {@code compare-version-with-baselines}: whole
 *       repositories;</li>
 *   <li>a baseline: {@code tycho-p2-plugin}'s {@code p2-metadata} where it names
 *       {@code baselineRepositories} and its {@code baselineMode} is not {@code disable}, and
 *       {@code tycho-baseline-plugin}'s {@code verify} where it names {@code baselines}.</li>
 * </ul>
 * A Tycho below 4.0.6, which cannot be asked so, is refused by name too: Tycho is known by its build
 * extension ({@code tycho-maven-plugin}) or by a packaging of its own, which every version has.
 *
 * <p>Not held: the version Tycho picks of a package it adds by a range of its own (the annotations'
 * {@code [1,2)}, Declarative Services' specification) is whichever its repositories hold when the fetch
 * asks: the bytes of those picks follow upstream. Refusing them would refuse every annotated bundle.
 *
 * <p>Tycho is reached by name, through the project's realm, where its build extension is, not compiled
 * against.
 */
final class TychoReads {

    private static final String MANAGER = "org.eclipse.tycho.core.TychoProjectManager";
    private static final String HELPER = "org.eclipse.tycho.helper.PluginRealmHelper";
    private static final String TYCHO = "org.eclipse.tycho";
    private static final String EXTENSION = "tycho-maven-plugin";

    /** Tycho's own packagings, by which a project is Tycho's whichever its version. */
    private static final Set<String> PACKAGINGS = Set.of("eclipse-plugin", "eclipse-test-plugin", "eclipse-feature",
            "eclipse-repository", "eclipse-target-definition", "p2-installable-unit", "p2-maven-repository");

    /** Goals that resolve as they run what no fetch is told of, by {@code artifactId:goal}, with what. */
    private static final Map<String, String> RUN = Map.ofEntries(
            Map.entry("tycho-surefire-plugin:test", "resolves the OSGi runtime its tests run in"),
            Map.entry("tycho-surefire-plugin:plugin-test", "resolves the OSGi runtime its tests run in"),
            Map.entry("tycho-surefire-plugin:bnd-test", "resolves the bnd runtime its tests run in"),
            Map.entry("tycho-p2-director-plugin:materialize-products", "installs each product from p2"),
            Map.entry("tycho-p2-director-plugin:director", "installs from the p2 repositories it names"),
            Map.entry("tycho-eclipse-plugin:eclipse-run", "resolves the Eclipse application it runs"),
            Map.entry("tycho-eclipse-plugin:eclipse-build", "resolves the Eclipse application it builds with"),
            Map.entry("tycho-apitools-plugin:verify", "resolves the API tools and the API baseline"),
            Map.entry("target-platform-configuration:mirror-target-platform", "copies the whole target platform"),
            Map.entry("tycho-p2-extras-plugin:mirror", "mirrors the p2 repositories it names"),
            Map.entry("tycho-p2-extras-plugin:compare-version-with-baselines", "reads the baselines it names"));

    /** Goals that read a baseline where their configuration names one, by {@code artifactId:goal}. */
    private static final Map<String, String> BASELINES = Map.of(
            "tycho-p2-plugin:p2-metadata", "baselineRepositories",
            "tycho-p2-plugin:p2-metadata-default", "baselineRepositories",
            "tycho-baseline-plugin:verify", "baselines");

    private TychoReads() {}

    /**
     * Refuses each execution of {@code executions} not in {@code skipped} that resolves, as it runs, what
     * no fetch can ask for (see the class). {@code evaluate} evaluates an expression of an execution's
     * configuration.
     */
    static void refuseGoals(MavenProject project, List<MojoExecution> executions, Set<MojoExecution> skipped,
                            Map<MojoExecution, Function<String, Object>> evaluate) {
        for (MojoExecution m : executions) {
            if (!TYCHO.equals(m.getGroupId()) || skipped.contains(m)) {
                continue;
            }
            String goal = m.getArtifactId() + ":" + m.getGoal();
            String what = RUN.get(goal);
            String baseline = BASELINES.get(goal);
            Function<String, Object> evaluator = evaluate.get(m);
            if (what == null && baseline != null && names(m, baseline, evaluator)
                    && !"disable".equals(String.valueOf(value(m, "baselineMode", evaluator)))) {
                what = "reads the baseline it names (" + baseline + ")";
            }
            if (what != null) {
                throw new Resolution.Refused("tycho-goal", project.getGroupId() + ":" + project.getArtifactId()
                        + ": " + goal + " (" + m.getExecutionId() + ") " + what + " when it runs, which a fetch is not "
                        + "told of, so an offline build of what was fetched would fail. Skip it, or build it online.");
            }
        }
    }

    /** Whether the execution's configuration names {@code parameter}: a list of one or more, or a value. */
    private static boolean names(MojoExecution m, String parameter, Function<String, Object> evaluate) {
        Xpp3Dom node = m.getConfiguration() == null ? null : m.getConfiguration().getChild(parameter);
        if (node == null) {
            return false;
        }
        if (node.getChildCount() > 0) {
            return true;
        }
        Object v = value(m, parameter, evaluate);
        return v instanceof Collection<?> c ? !c.isEmpty() : v != null && !String.valueOf(v).isBlank();
    }

    /** A parameter's value as the execution is configured: its value, else its default, evaluated. */
    private static Object value(MojoExecution m, String parameter, Function<String, Object> evaluate) {
        Xpp3Dom node = m.getConfiguration() == null ? null : m.getConfiguration().getChild(parameter);
        if (node == null) {
            return null;
        }
        for (String written : new String[] {node.getValue(), node.getAttribute("default-value")}) {
            if (written != null && !written.isBlank()) {
                Object v = evaluate == null ? written.trim() : evaluate.apply(written.trim());
                if (v != null) {
                    return v;
                }
            }
        }
        return null;
    }

    /** Whether Tycho builds {@code project}: its build extension is among its plugins, or it has a Tycho packaging. */
    static boolean built(MavenProject project) {
        if (PACKAGINGS.contains(project.getPackaging())) {
            return true;
        }
        for (Plugin plugin : project.getBuildPlugins()) {
            if (TYCHO.equals(plugin.getGroupId()) && EXTENSION.equals(plugin.getArtifactId()) && plugin.isExtensions()) {
                return true;
            }
        }
        return false;
    }

    static void fetch(org.codehaus.plexus.PlexusContainer container, MavenSession session, MavenProject project) {
        if (!built(project)) {
            return;
        }
        ClassLoader realm = project.getClassRealm();
        Class<?> managerType;
        Method dependencyArtifacts;
        try {
            if (realm == null) {
                throw new ClassNotFoundException(MANAGER);
            }
            managerType = realm.loadClass(MANAGER);
            dependencyArtifacts = managerType.getMethod("getDependencyArtifacts", MavenProject.class);
        } catch (ClassNotFoundException | NoSuchMethodException below) {
            throw new Resolution.Refused("tycho-version", project.getGroupId() + ":" + project.getArtifactId()
                    + " is built by Tycho " + version(project) + ", which cannot be asked what it downloads while it "
                    + "builds (TychoProjectManager.getDependencyArtifacts, Tycho 4.0.6 and later), so a fetch would "
                    + "not hold it. Use Tycho 4.0.6 or later.");
        }
        ClassLoader before = Thread.currentThread().getContextClassLoader();
        Thread.currentThread().setContextClassLoader(realm);
        try {
            ClassLoader tycho = managerType.getClassLoader();
            Object manager = container.lookup(managerType);
            Optional<?> artifacts = (Optional<?>) dependencyArtifacts.invoke(manager, project);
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
            // As TychoProjectManager asks the contributors: of a bundle alone.
            Optional<?> type = (Optional<?>) managerType.getMethod("getTychoProject", MavenProject.class).invoke(manager, project);
            Class<?> bundle = Class.forName("org.eclipse.tycho.core.osgitools.OsgiBundleProject", false, tycho);
            if (type.isPresent() && bundle.isInstance(type.get())) {
                contributions(container, session, project, manager, tycho);
            }
        } catch (ReflectiveOperationException | org.codehaus.plexus.component.repository.exception.ComponentLookupException e) {
            throw refused(project, e);
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    /** Asks every classpath contributor of the build what it adds to a bundle's classpath, and fails where one could not resolve it. */
    private static void contributions(org.codehaus.plexus.PlexusContainer container, MavenSession session,
                                      MavenProject project, Object manager, ClassLoader tycho)
            throws ReflectiveOperationException, org.codehaus.plexus.component.repository.exception.ComponentLookupException {
        Object helper = container.lookup(Class.forName(HELPER, false, tycho));
        Class<?> contributor = Class.forName("org.eclipse.tycho.classpath.ClasspathContributor", false, tycho);
        Method entries = contributor.getMethod("getAdditionalClasspathEntries", MavenProject.class, String.class);
        Method locations = Class.forName("org.eclipse.tycho.ClasspathEntry", false, tycho).getMethod("getLocations");
        Class<?> specification = Class.forName("org.eclipse.tycho.core.osgitools.AbstractSpecificationClasspathContributor",
                false, tycho);
        Method applies = specification.getDeclaredMethod("isValidProject", MavenProject.class);
        applies.setAccessible(true);
        Field packageName = specification.getDeclaredField("packageName");
        packageName.setAccessible(true);
        Class<?> targetPlatform = optional("org.eclipse.tycho.core.osgitools.targetplatform.TargetPlatformClasspathContributor", tycho);
        Path own = project.getBasedir().toPath().toAbsolutePath().normalize();
        Method visit = helper.getClass().getMethod("visitPluginExtensions", MavenProject.class, MavenSession.class,
                Class.class, Consumer.class);
        for (String scope : List.of("compile", "test")) {
            Consumer<Object> ask = c -> {
                try {
                    List<?> added = (List<?>) entries.invoke(c, project, scope);
                    added = added == null ? List.of() : added;
                    if (specification.isInstance(c) && added.isEmpty() && (boolean) applies.invoke(c, project)) {
                        throw refused(project, "Tycho could not resolve the specification package " + packageName.get(c)
                                + " it adds to the classpath");
                    }
                    if (targetPlatform != null && targetPlatform.isInstance(c) && added.size() < implicit(manager, project)) {
                        throw refused(project, "Tycho could not resolve in the target platform every implicit dependency "
                                + "its target definitions name");
                    }
                    for (Object entry : added) {
                        List<?> files = (List<?>) locations.invoke(entry);
                        if (files.isEmpty()) {
                            throw refused(project, c.getClass().getName() + " added " + entry + ", of no file");
                        }
                        for (Object file : files) {
                            if (!(file instanceof File f)
                                    || !f.toPath().toAbsolutePath().normalize().startsWith(own) && !f.exists()) {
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
    }

    /** How many implicit dependencies the project's target definitions name, as the target platform's contributor counts them. */
    private static long implicit(Object manager, MavenProject project) throws ReflectiveOperationException {
        Optional<?> platform = (Optional<?>) manager.getClass().getMethod("getTargetPlatform", MavenProject.class)
                .invoke(manager, project);
        if (platform.isEmpty()) {
            return 0;
        }
        Object configuration = manager.getClass().getMethod("getTargetPlatformConfiguration", MavenProject.class)
                .invoke(manager, project);
        Method implicit = Class.forName("org.eclipse.tycho.targetplatform.TargetDefinition", false,
                manager.getClass().getClassLoader()).getMethod("implicitDependencies");
        List<Object> all = new ArrayList<>();
        for (Object target : (Collection<?>) configuration.getClass().getMethod("getTargets").invoke(configuration)) {
            ((Stream<?>) implicit.invoke(target)).forEach(all::add);
        }
        return all.stream().distinct().count();
    }

    private static Class<?> optional(String name, ClassLoader loader) {
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException absent) {
            return null;
        }
    }

    /** The version of Tycho's build extension the project names, or that it names none. */
    private static String version(MavenProject project) {
        for (Plugin plugin : project.getBuildPlugins()) {
            if (TYCHO.equals(plugin.getGroupId()) && EXTENSION.equals(plugin.getArtifactId())) {
                return plugin.getVersion();
            }
        }
        return "(no " + EXTENSION + " named)";
    }

    private static Resolution.Refused refused(MavenProject project, Throwable cause) {
        while (cause instanceof InvocationTargetException i && i.getCause() != null) {
            cause = i.getCause();
        }
        if (cause instanceof Resolution.Refused r) {
            return r;
        }
        return refused(project, "Tycho could not be asked what it reads (" + cause + ")");
    }

    private static Resolution.Refused refused(MavenProject project, String why) {
        return new Resolution.Refused("tycho", project.getGroupId() + ":" + project.getArtifactId() + ": " + why
                + ", so a fetch would not hold what Tycho reads while it builds it.");
    }
}
