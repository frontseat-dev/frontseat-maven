package dev.frontseat.mojoio.extension;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import javax.inject.Inject;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.lifecycle.internal.LifecycleExecutionPlanCalculator;
import org.apache.maven.lifecycle.internal.MojoDescriptorCreator;
import org.apache.maven.model.Plugin;
import org.apache.maven.plugin.BuildPluginManager;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.PlexusContainer;
import org.codehaus.plexus.util.xml.Xpp3Dom;

/**
 * What a fetch does for a project Eclipse Tycho builds: it runs Tycho's own
 * {@code target-platform-configuration:mirror-target-platform}, at the Tycho the reactor loads, so that
 * Tycho downloads into the fetch's repository what it reads of p2 while it builds, and refuses by name
 * what that cannot hold.
 *
 * <p>The mirror mirrors an {@code eclipse-target-definition} project's whole target platform, and of
 * another project what its own p2 metadata requires (its publishing repository, which a fetch builds
 * nothing into): so a reactor whose tests tycho-surefire runs, in an OSGi runtime of the target
 * platform's bundles, is fetched whole only where it has a target definition, and is refused by name
 * where it has none ({@code tests-without-target-definition}). Tycho downloads through the artifact
 * repository it keeps in the local repository, so that what the mirror reads is there for an offline
 * build; where it writes its copy, a directory of its own, is deleted.
 *
 * <p>A target definition's unit that names no one version ({@code 0.0.0}, a blank, or a range, which
 * Tycho resolves to the highest the repository holds when it is asked), a location that takes a whole
 * repository and one that refers to another target definition are refused by name
 * ({@code unpinned-target-unit}), as Maven's own floating versions are.
 *
 * <p>Refused by name ({@code tycho-goal}), where the execution is not skipped, since each reads, when it
 * runs, from somewhere the target platform is not: the goals of {@code tycho-bnd-plugin} but
 * {@code clean} (the bnd workspace's own repositories; {@code process}, which Tycho binds in every bundle,
 * only where the bundle has {@code pde.bnd}); a baseline ({@code tycho-p2-plugin}'s {@code p2-metadata}
 * where it names {@code baselineRepositories} and its {@code baselineMode} is not {@code disable},
 * {@code tycho-baseline-plugin}'s {@code verify} where it names {@code baselines},
 * {@code tycho-p2-extras-plugin}'s {@code compare-version-with-baselines}, and
 * {@code tycho-apitools-plugin}'s {@code verify}); the repositories a goal names itself
 * ({@code tycho-p2-director-plugin}'s {@code director}, {@code tycho-p2-extras-plugin}'s {@code mirror});
 * a product's Java runtime from JustJ ({@code materialize-products} where a product of the project says
 * {@code includeJRE} and its {@code productRepository} is not blank); every goal that runs an Eclipse
 * application, which Tycho resolves from repositories of its own; and {@code validate-target-platform}
 * and {@code check-dependencies}, which read the target definitions and every version of a range.
 *
 * <p>Tycho is asked for a fetch from 4.0.5, the first that has {@code mirror-target-platform}; one below,
 * and a project of Tycho's packaging that declares no Tycho build extension, are refused by name. So is
 * a fetch of a project Tycho builds in mvnd's daemon ({@code tycho-mvnd}): p2's provisioning agent is one
 * for the daemon's life, and keeps the artifact repository manager it made for the first build that
 * asked it, mirrors on or off, which nothing Tycho shows can tell.
 *
 * <p>Tycho is reached by name, through the project's realm, where its build extension is, not compiled
 * against.
 */
@Named
@Singleton
public class TychoFetch {

    private static final String TYCHO = "org.eclipse.tycho";
    private static final String EXTENSION = "tycho-maven-plugin";
    private static final String PLATFORM = "target-platform-configuration";
    private static final String MIRROR = "mirror-target-platform";
    private static final String DEFINITION = "eclipse-target-definition";
    private static final String MANAGER = "org.eclipse.tycho.core.TychoProjectManager";

    /** The first Tycho that has {@code mirror-target-platform}. */
    static final ComparableVersion FIRST = new ComparableVersion("4.0.5");

    /**
     * What Tycho reads to use a p2 repository's mirrors: {@code eclipse.p2.mirrors}, and before it the
     * deprecated {@code tycho.disableP2Mirrors}, each first of the user's properties
     * ({@code MavenPropertyHelper.getGlobalProperty}). Mirrors on, Tycho fetches from whichever host it
     * picks and keeps in its cache which, and what it picked: a fetch would not leave the same bytes twice.
     */
    static final String P2_MIRRORS = "eclipse.p2.mirrors";

    /** Tycho's own plugins and its extras', whose goals are read by {@code artifactId:goal} alike. */
    private static final Set<String> GROUPS = Set.of(TYCHO, "org.eclipse.tycho.extras");

    /** Tycho's own packagings, by which a project is Tycho's whichever its version. */
    private static final Set<String> PACKAGINGS = Set.of("eclipse-plugin", "eclipse-test-plugin", "eclipse-feature",
            "eclipse-repository", DEFINITION, "p2-installable-unit", "p2-maven-repository");

    /** tycho-surefire's goals that run tests in an OSGi runtime of the target platform. */
    private static final Set<String> TESTS = Set.of("tycho-surefire-plugin:test", "tycho-surefire-plugin:plugin-test");

    private static final String BND = "resolves through the bnd workspace's own repositories";
    private static final String APPLICATION = "runs an Eclipse application, which Tycho resolves from repositories of its own";

    /** tycho-bnd's goal Tycho binds in every bundle, which reads bnd's workspace only where the bundle has {@code pde.bnd}. */
    private static final String PROCESS = "tycho-bnd-plugin:process";

    /** {@code materialize-products}, which installs a product's Java runtime from JustJ where the product includes one. */
    private static final String PRODUCTS = "tycho-p2-director-plugin:materialize-products";

    /** Goals that read, as they run, from somewhere the target platform is not, by {@code artifactId:goal}, with where. */
    private static final Map<String, String> RUN = Map.ofEntries(
            Map.entry("tycho-surefire-plugin:bnd-test", BND),
            Map.entry("tycho-bnd-plugin:initialize", BND),
            Map.entry("tycho-bnd-plugin:compile", BND),
            Map.entry("tycho-bnd-plugin:test-compile", BND),
            Map.entry("tycho-bnd-plugin:integration-test", BND),
            Map.entry("tycho-bnd-plugin:build", BND),
            Map.entry("tycho-bnd-plugin:run", BND),
            Map.entry("tycho-p2-extras-plugin:compare-version-with-baselines", "reads the baselines it names"),
            Map.entry("tycho-apitools-plugin:verify", "reads the API baseline it names and " + APPLICATION),
            Map.entry("tycho-p2-director-plugin:director", "installs from the p2 repositories it names"),
            Map.entry("tycho-p2-extras-plugin:mirror", "mirrors the p2 repositories it names"),
            Map.entry("tycho-p2-extras-plugin:p2-manager", APPLICATION),
            Map.entry("tycho-eclipse-plugin:eclipse-run", APPLICATION),
            Map.entry("tycho-eclipse-plugin:eclipse-build", APPLICATION),
            Map.entry("tycho-document-bundle-plugin:build-help-index", APPLICATION),
            Map.entry("tycho-document-bundle-plugin:schema-to-html", APPLICATION),
            Map.entry("tycho-sbom-plugin:generator", APPLICATION),
            Map.entry("tycho-cleancode-plugin:cleanup", APPLICATION),
            Map.entry("tycho-cleancode-plugin:quickfix", APPLICATION),
            Map.entry("tycho-cleancode-plugin:manifest", APPLICATION),
            Map.entry("target-platform-validation-plugin:validate-target-platform",
                    "resolves the target definitions it validates"),
            Map.entry("tycho-baseline-plugin:check-dependencies", "fetches every version of each dependency's range"));

    /** Goals that read a baseline where their configuration names one, by {@code artifactId:goal}. */
    private static final Map<String, String> BASELINES = Map.of(
            "tycho-p2-plugin:p2-metadata", "baselineRepositories",
            "tycho-p2-plugin:p2-metadata-default", "baselineRepositories",
            "tycho-baseline-plugin:verify", "baselines");

    /** A version that is a range, as p2 writes one. */
    private static final Pattern RANGE = Pattern.compile("^\\s*[\\[(].*");

    private final PlexusContainer container;
    private final MojoDescriptorCreator mojos;
    private final LifecycleExecutionPlanCalculator plans;
    private final BuildPluginManager plugins;

    @Inject
    public TychoFetch(PlexusContainer container, MojoDescriptorCreator mojos, LifecycleExecutionPlanCalculator plans,
                      BuildPluginManager plugins) {
        this.container = container;
        this.mojos = mojos;
        this.plans = plans;
        this.plugins = plugins;
    }

    /** Turns p2's mirrors off for Tycho, whatever else the build was told. */
    static void mirrorsOff(MavenSession session) {
        java.util.Properties user = session.getUserProperties();
        user.setProperty(P2_MIRRORS, "false");
        String deprecated = "tycho.disableP2Mirrors";
        boolean said = user.containsKey(deprecated) || session.getSystemProperties().containsKey(deprecated);
        if (session.getSettings() != null) {
            for (org.apache.maven.settings.Profile profile : session.getSettings().getProfiles()) {
                said |= profile.getProperties().containsKey(deprecated);
            }
        }
        if (said) {
            user.setProperty(deprecated, "true");
        }
    }

    /** Whether Tycho builds {@code project}: its build extension is among its plugins, or it has a Tycho packaging. */
    static boolean built(MavenProject project) {
        return PACKAGINGS.contains(project.getPackaging()) || extension(project) != null;
    }

    /** Tycho's build extension among the project's plugins, or {@code null}. */
    private static Plugin extension(MavenProject project) {
        for (Plugin plugin : project.getBuildPlugins()) {
            if (TYCHO.equals(plugin.getGroupId()) && EXTENSION.equals(plugin.getArtifactId()) && plugin.isExtensions()) {
                return plugin;
            }
        }
        return null;
    }

    /**
     * Refuses, before anything is resolved, a project Tycho builds that a fetch cannot ask Tycho for: in
     * mvnd's daemon ({@code daemon}), with no Tycho build extension declared, or of a Tycho below
     * {@link #FIRST}.
     */
    static void loadable(MavenProject project, boolean daemon) {
        if (!built(project)) {
            return;
        }
        String id = project.getGroupId() + ":" + project.getArtifactId();
        if (daemon) {
            throw new Resolution.Refused("tycho-mvnd", id + " is built by Tycho, in mvnd's daemon, whose p2 agent "
                    + "outlives a build and keeps the mirrors of the first that asked it, which a fetch cannot be sure "
                    + "it turned off. Fetch it with mvn.");
        }
        Plugin extension = extension(project);
        if (extension == null) {
            throw new Resolution.Refused("tycho-version", id + " has a packaging of Tycho's but declares no "
                    + "tycho-maven-plugin build extension (<extensions>true</extensions> among its build plugins), "
                    + "which Tycho needs to build it: one in .mvn/extensions.xml alone does not. Declare it in the "
                    + "project's build.");
        }
        String version = extension.getVersion();
        if (version == null || version.contains("${") || new ComparableVersion(version).compareTo(FIRST) < 0) {
            throw new Resolution.Refused("tycho-version", id + " is built by a Tycho that has no "
                    + MIRROR + ", which a fetch runs to hold what Tycho reads of p2. Use Tycho " + FIRST + " or later.");
        }
    }

    /**
     * Refuses each execution of {@code executions} not in {@code skipped} that reads, as it runs, from
     * somewhere no fetch reaches (see the class). {@code evaluate} evaluates an expression of an
     * execution's configuration.
     */
    static void refuseGoals(MavenProject project, List<MojoExecution> executions, Set<MojoExecution> skipped,
                            Map<MojoExecution, Function<String, Object>> evaluate) {
        for (MojoExecution m : executions) {
            if (!GROUPS.contains(m.getGroupId()) || skipped.contains(m)) {
                continue;
            }
            String goal = m.getArtifactId() + ":" + m.getGoal();
            String what = RUN.get(goal);
            Function<String, Object> evaluator = evaluate.get(m);
            if (PROCESS.equals(goal) && new File(project.getBasedir(), "pde.bnd").isFile()) {
                what = BND + ", for the pde.bnd it reads";
            }
            String baseline = BASELINES.get(goal);
            if (what == null && baseline != null && names(m, baseline, evaluator)
                    && !"disable".equals(String.valueOf(value(m, "baselineMode", evaluator)))) {
                what = "reads the baseline it names (" + baseline + ")";
            }
            if (what == null && PRODUCTS.equals(goal) && includesJre(project) && names(m, "productRepository", evaluator)) {
                what = "installs the Java runtime a product includes (includeJRE) from JustJ (productRepository)";
            }
            if (what != null) {
                throw new Resolution.Refused("tycho-goal", project.getGroupId() + ":" + project.getArtifactId()
                        + ": " + goal + " (" + m.getExecutionId() + ") " + what + " when it runs, which a fetch does "
                        + "not hold, so an offline build of what was fetched would fail. Skip it, or build it online.");
            }
        }
    }

    /**
     * Refuses a project whose tests tycho-surefire runs (an execution of {@link #TESTS} not in
     * {@code skipped}) in a reactor of no {@code eclipse-target-definition}, whose whole target platform,
     * the runtime the tests run in among it, the mirror alone fetches.
     */
    static void tested(MavenProject project, List<MojoExecution> executions, Set<MojoExecution> skipped,
                       List<MavenProject> reactor) {
        boolean tests = executions.stream().anyMatch(m -> TYCHO.equals(m.getGroupId()) && !skipped.contains(m)
                && TESTS.contains(m.getArtifactId() + ":" + m.getGoal()));
        if (tests && reactor.stream().noneMatch(p -> DEFINITION.equals(p.getPackaging()))) {
            throw new Resolution.Refused("tests-without-target-definition", project.getGroupId() + ":"
                    + project.getArtifactId() + " is tested by tycho-surefire in an OSGi runtime of its target platform, "
                    + "which a fetch holds whole only where the reactor has a project of packaging " + DEFINITION
                    + ". Make the project that holds the .target one, and name it as the target platform's "
                    + "<target><artifact>.");
        }
    }

    /** Whether a product of the project ({@code *.product} in its directory) includes a Java runtime. */
    static boolean includesJre(MavenProject project) {
        File[] products = project.getBasedir() == null ? null
                : project.getBasedir().listFiles((dir, name) -> name.endsWith(".product"));
        if (products == null) {
            return false;
        }
        for (File product : products) {
            try {
                org.w3c.dom.Element root = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
                        .parse(product).getDocumentElement();
                if (Boolean.parseBoolean(root.getAttribute("includeJRE").trim())) {
                    return true;
                }
            } catch (Exception unread) {
                // Tycho reads it, and fails on it, as it builds the product.
                return true;
            }
        }
        return false;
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

    /**
     * Fetches what Tycho reads of p2 to build {@code project}, refusing first what that cannot hold: see
     * the class.
     */
    void fetch(MavenSession session, MavenProject project, List<MojoExecution> executions, Set<MojoExecution> skipped,
               Map<MojoExecution, Function<String, Object>> evaluate) {
        if (!built(project)) {
            return;
        }
        refuseGoals(project, executions, skipped, evaluate);
        tested(project, executions, skipped, session.getProjects());
        pinned(project);
        mirror(session, project);
    }

    /** Refuses a location of the project's target definitions that does not pin what it takes. */
    private void pinned(MavenProject project) {
        String id = project.getGroupId() + ":" + project.getArtifactId();
        ClassLoader before = Thread.currentThread().getContextClassLoader();
        try {
            ClassLoader realm = project.getClassRealm();
            Class<?> type = realm.loadClass(MANAGER);
            Thread.currentThread().setContextClassLoader(realm);
            Object manager = container.lookup(type);
            Object configuration = type.getMethod("getTargetPlatformConfiguration", MavenProject.class)
                    .invoke(manager, project);
            ClassLoader tycho = type.getClassLoader();
            Class<?> units = Class.forName("org.eclipse.tycho.targetplatform.TargetDefinition$InstallableUnitLocation",
                    false, tycho);
            Class<?> whole = Class.forName("org.eclipse.tycho.targetplatform.TargetDefinition$RepositoryLocation",
                    false, tycho);
            Class<?> reference = Class.forName(
                    "org.eclipse.tycho.targetplatform.TargetDefinition$TargetReferenceLocation", false, tycho);
            Method unitsOf = units.getMethod("getUnits");
            Class<?> unit = Class.forName("org.eclipse.tycho.targetplatform.TargetDefinition$Unit", false, tycho);
            Method unitId = unit.getMethod("getId");
            Method unitVersion = unit.getMethod("getVersion");
            for (Object target : (Collection<?>) configuration.getClass().getMethod("getTargets").invoke(configuration)) {
                Method locations = target.getClass().getMethod("getLocations");
                locations.setAccessible(true);
                for (Object location : (Collection<?>) locations.invoke(target)) {
                    if (whole.isInstance(location)) {
                        throw unpinned(id, "a location that takes a whole repository, whatever it holds when it is asked");
                    }
                    if (reference.isInstance(location)) {
                        throw unpinned(id, "a location that refers to another target definition, read when it is asked");
                    }
                    if (!units.isInstance(location)) {
                        continue;
                    }
                    unitsOf.setAccessible(true);
                    for (Object u : (Collection<?>) unitsOf.invoke(location)) {
                        unitId.setAccessible(true);
                        unitVersion.setAccessible(true);
                        if (!pinned((String) unitVersion.invoke(u))) {
                            throw unpinned(id, "the unit " + unitId.invoke(u) + " at no one version");
                        }
                    }
                }
            }
        } catch (Resolution.Refused r) {
            throw r;
        } catch (InvocationTargetException e) {
            throw tycho(id, e.getCause() == null ? e : e.getCause());
        } catch (Exception e) {
            throw tycho(id, e);
        } finally {
            Thread.currentThread().setContextClassLoader(before);
        }
    }

    /** Whether a unit's version names one version: not blank, not {@code 0.0.0}, not a range, no variable. */
    static boolean pinned(String version) {
        if (version == null || version.isBlank() || version.contains("${") || RANGE.matcher(version).matches()) {
            return false;
        }
        String v = version.trim();
        return !v.equals("0.0.0") && !v.equals("0.0.0.qualifier");
    }

    private static Resolution.Refused unpinned(String id, String what) {
        return new Resolution.Refused("unpinned-target-unit", id + ": its target platform takes " + what
                + ", which a fetch cannot hold. Name each unit at the one version it takes.");
    }

    /**
     * Runs {@code mirror-target-platform} of the project's Tycho, configured as the build configures it and
     * as Maven configures a goal of the command line, its copy written to a directory of its own and
     * deleted.
     */
    private void mirror(MavenSession session, MavenProject project) {
        String id = project.getGroupId() + ":" + project.getArtifactId();
        String version = extension(project).getVersion();
        Path destination = null;
        MavenProject current = session.getCurrentProject();
        try {
            // Both the mirror and the fetched bundles belong to this fetch.
            // A remote worker can make its system temporary directory read-only.
            Path repository = session.getRepositorySession().getLocalRepository().getBasedir().toPath();
            destination = Files.createTempDirectory(repository, ".mojo-io-mirror-");
            session.setCurrentProject(project);
            MojoDescriptor descriptor = mojos.getMojoDescriptor(TYCHO + ":" + PLATFORM + ":" + version + ":" + MIRROR,
                    session, project);
            MojoExecution execution = new MojoExecution(descriptor, "mojo-io-fetch", MojoExecution.Source.CLI);
            setup(session, project, execution);
            Xpp3Dom configuration = execution.getConfiguration() == null ? new Xpp3Dom("configuration")
                    : execution.getConfiguration();
            Xpp3Dom to = configuration.getChild("destination");
            if (to == null) {
                to = new Xpp3Dom("destination");
                configuration.addChild(to);
            }
            to.setValue(destination.toString());
            execution.setConfiguration(configuration);
            plugins.executeMojo(session, execution);
        } catch (Resolution.Refused r) {
            throw r;
        } catch (Exception e) {
            throw tycho(id, e);
        } finally {
            session.setCurrentProject(current);
            if (destination != null) {
                try {
                    FetchedRepository.delete(destination);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        }
    }

    /**
     * Configures an execution as Maven configures a goal of the command line: Maven 3.9's calculator takes
     * the session, the project and the execution, Maven 4's the executions already planned besides.
     */
    private void setup(MavenSession session, MavenProject project, MojoExecution execution) throws Exception {
        for (Method method : LifecycleExecutionPlanCalculator.class.getMethods()) {
            if (!method.getName().equals("setupMojoExecution")) {
                continue;
            }
            try {
                if (method.getParameterCount() == 3) {
                    method.invoke(plans, session, project, execution);
                    return;
                }
                if (method.getParameterCount() == 4) {
                    method.invoke(plans, session, project, execution, new java.util.HashSet<String>());
                    return;
                }
            } catch (InvocationTargetException e) {
                throw e.getCause() instanceof Exception cause ? cause : e;
            }
        }
        throw new IllegalStateException("Maven has no LifecycleExecutionPlanCalculator.setupMojoExecution");
    }

    private static Resolution.Refused tycho(String id, Throwable cause) {
        return new Resolution.Refused("tycho", id + ": Tycho could not fetch what it reads of p2 to build it ("
                + cause + ").");
    }
}
