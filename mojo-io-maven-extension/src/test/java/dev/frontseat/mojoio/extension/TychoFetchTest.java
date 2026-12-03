package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TychoFetchTest {

    /**
     * A project of a Tycho below 4.0.5, which has no mirror-target-platform, is refused by name, and so is
     * a packaging of Tycho's with no build extension of Tycho's, which Tycho cannot build (one in
     * {@code .mvn/extensions.xml} alone binds nothing it needs). The controls: Tycho 4.0.5, and a project
     * Tycho does not build.
     */
    @Test
    void aTychoWithNoMirrorIsRefusedByName() {
        Resolution.Refused old = assertThrows(Resolution.Refused.class,
                () -> TychoFetch.loadable(tycho("jar", "4.0.4"), false));
        assertTrue(old.getMessage().startsWith("[mojo-io] REFUSED tycho-version:"), old.getMessage());
        assertFalse(old.getMessage().contains("4.0.4"), "a refusal never repeats what it refused");

        Resolution.Refused unbuilt = assertThrows(Resolution.Refused.class,
                () -> TychoFetch.loadable(project("eclipse-plugin"), false));
        assertTrue(unbuilt.getMessage().contains("declares no tycho-maven-plugin build extension"), unbuilt.getMessage());
        assertTrue(unbuilt.getMessage().contains(".mvn/extensions.xml"), unbuilt.getMessage());

        assertDoesNotThrow(() -> TychoFetch.loadable(tycho("eclipse-plugin", "4.0.5"), false));
        assertDoesNotThrow(() -> TychoFetch.loadable(project("jar"), false));
    }

    /**
     * In mvnd's daemon, whose p2 agent outlives a build and keeps the mirrors of the first that asked it,
     * a fetch of a project Tycho builds is refused by name. The control: one Tycho does not build is not.
     */
    @Test
    void aFetchOfTychoInMvndsDaemonIsRefusedByName() {
        Resolution.Refused refused = assertThrows(Resolution.Refused.class,
                () -> TychoFetch.loadable(tycho("eclipse-plugin", "5.0.1"), true));
        assertTrue(refused.getMessage().startsWith("[mojo-io] REFUSED tycho-mvnd:"), refused.getMessage());
        assertDoesNotThrow(() -> TychoFetch.loadable(project("jar"), true));
    }

    /**
     * A Tycho goal that reads, as it runs, from somewhere the target platform is not is refused by name,
     * and a baseline where one is named. The controls: the same goal skipped, a baseline turned off, the
     * goal of metadata that names no baseline, and tycho-surefire's tests, which the mirror holds.
     */
    @Test
    void aGoalThatReadsBeyondTheTargetPlatformIsRefusedUnlessItIsSkipped() {
        MojoExecution director = execution("tycho-p2-director-plugin", "director", null);
        Resolution.Refused refused = assertThrows(Resolution.Refused.class, () -> refuse(director, Set.of()));
        assertTrue(refused.getMessage().startsWith("[mojo-io] REFUSED tycho-goal:"), refused.getMessage());
        assertTrue(refused.getMessage().contains("tycho-p2-director-plugin:director"), refused.getMessage());
        assertDoesNotThrow(() -> refuse(director, Set.of(director)));

        Xpp3Dom baseline = new Xpp3Dom("configuration");
        Xpp3Dom repositories = new Xpp3Dom("baselineRepositories");
        repositories.addChild(new Xpp3Dom("repository"));
        baseline.addChild(repositories);
        assertThrows(Resolution.Refused.class, () -> refuse(execution("tycho-p2-plugin", "p2-metadata-default", baseline),
                Set.of()));

        Xpp3Dom disabled = new Xpp3Dom("configuration");
        disabled.addChild(repositories);
        Xpp3Dom mode = new Xpp3Dom("baselineMode");
        mode.setValue("disable");
        disabled.addChild(mode);
        assertDoesNotThrow(() -> refuse(execution("tycho-p2-plugin", "p2-metadata", disabled), Set.of()));
        assertDoesNotThrow(() -> refuse(execution("tycho-p2-plugin", "p2-metadata-default", null), Set.of()));
        assertDoesNotThrow(() -> refuse(execution("tycho-surefire-plugin", "plugin-test", null), Set.of()));
        assertDoesNotThrow(() -> refuse(execution("tycho-surefire-plugin", "test", null), Set.of()));
        assertDoesNotThrow(() -> refuse(execution("tycho-compiler-plugin", "compile", null), Set.of()));
    }

    /**
     * Every goal that resolves through bnd's workspace, reads a baseline, installs from repositories it
     * names, runs an Eclipse application, or reads every version of a range or the target definitions
     * themselves is refused, of Tycho and of its extras alike. The controls: bnd's clean, and a goal of the
     * extras that reads nothing beyond the target platform.
     */
    @Test
    void everyGoalThatReadsBeyondTheTargetPlatformIsRefused() {
        for (String goal : List.of("tycho-surefire-plugin:bnd-test", "tycho-bnd-plugin:initialize",
                "tycho-bnd-plugin:compile", "tycho-bnd-plugin:test-compile", "tycho-bnd-plugin:integration-test",
                "tycho-bnd-plugin:build", "tycho-bnd-plugin:run", "tycho-apitools-plugin:verify",
                "tycho-eclipse-plugin:eclipse-run", "tycho-eclipse-plugin:eclipse-build", "tycho-sbom-plugin:generator",
                "tycho-cleancode-plugin:cleanup", "tycho-cleancode-plugin:quickfix", "tycho-cleancode-plugin:manifest",
                "tycho-baseline-plugin:check-dependencies")) {
            String[] g = goal.split(":");
            assertThrows(Resolution.Refused.class, () -> refuse(execution(g[0], g[1], null), Set.of()), goal);
        }
        for (String extras : List.of("tycho-p2-extras-plugin:mirror", "tycho-p2-extras-plugin:p2-manager",
                "tycho-p2-extras-plugin:compare-version-with-baselines", "tycho-document-bundle-plugin:build-help-index",
                "tycho-document-bundle-plugin:schema-to-html",
                "target-platform-validation-plugin:validate-target-platform")) {
            String[] g = extras.split(":");
            MojoExecution m = execution("org.eclipse.tycho.extras", g[0], g[1], null);
            Resolution.Refused refused = assertThrows(Resolution.Refused.class, () -> refuse(m, Set.of()), extras);
            assertTrue(refused.getMessage().contains(extras), refused.getMessage());
        }
        assertDoesNotThrow(() -> refuse(execution("tycho-bnd-plugin", "clean", null), Set.of()));
        assertDoesNotThrow(() -> refuse(execution("org.eclipse.tycho.extras", "tycho-source-feature-plugin",
                "source-feature", null), Set.of()));
    }

    /**
     * tycho-bnd's {@code process}, which Tycho binds in every bundle, resolves through bnd's workspace only
     * where the bundle has {@code pde.bnd}, and is refused there alone. The control: a bundle without one.
     */
    @Test
    void bndsProcessIsRefusedWhereTheBundleHasPdeBnd(@TempDir Path bundle) throws Exception {
        MojoExecution process = execution("tycho-bnd-plugin", "process", null);
        MavenProject project = project("eclipse-plugin");
        project.setFile(bundle.resolve("pom.xml").toFile());
        Map<MojoExecution, java.util.function.Function<String, Object>> evaluate = Map.of(process, e -> e);
        assertDoesNotThrow(() -> TychoFetch.refuseGoals(project, List.of(process), Set.of(), evaluate));
        Files.writeString(bundle.resolve("pde.bnd"), "-exportcontents: *\n");
        Resolution.Refused refused = assertThrows(Resolution.Refused.class,
                () -> TychoFetch.refuseGoals(project, List.of(process), Set.of(), evaluate));
        assertTrue(refused.getMessage().contains("tycho-bnd-plugin:process"), refused.getMessage());
    }

    /**
     * materialize-products installs a product's Java runtime from JustJ only where a product of the
     * project includes one and its productRepository is not blank, and is refused there alone. The
     * controls: a product that includes none, and a blank productRepository.
     */
    @Test
    void aProductsJavaRuntimeFromJustJIsRefusedByName(@TempDir Path site) throws Exception {
        Xpp3Dom justj = new Xpp3Dom("configuration");
        Xpp3Dom repository = new Xpp3Dom("productRepository");
        repository.setAttribute("default-value", "https://download.eclipse.org/justj/jres");
        justj.addChild(repository);
        MojoExecution products = execution("tycho-p2-director-plugin", "materialize-products", justj);
        MavenProject project = project("eclipse-repository");
        project.setFile(site.resolve("pom.xml").toFile());
        Map<MojoExecution, java.util.function.Function<String, Object>> evaluate = Map.of(products, e -> e);

        Files.writeString(site.resolve("app.product"), "<?xml version=\"1.0\"?><product uid=\"app\"/>");
        assertDoesNotThrow(() -> TychoFetch.refuseGoals(project, List.of(products), Set.of(), evaluate));

        Files.writeString(site.resolve("app.product"), "<?xml version=\"1.0\"?><product uid=\"app\" includeJRE=\"true\"/>");
        Resolution.Refused refused = assertThrows(Resolution.Refused.class,
                () -> TychoFetch.refuseGoals(project, List.of(products), Set.of(), evaluate));
        assertTrue(refused.getMessage().contains("JustJ"), refused.getMessage());

        Xpp3Dom blank = new Xpp3Dom("configuration");
        Xpp3Dom none = new Xpp3Dom("productRepository");
        none.setValue(" ");
        blank.addChild(none);
        MojoExecution unset = execution("tycho-p2-director-plugin", "materialize-products", blank);
        assertDoesNotThrow(() -> TychoFetch.refuseGoals(project, List.of(unset), Set.of(), Map.of(unset, e -> e)));
    }

    /**
     * A project tycho-surefire tests in a reactor of no eclipse-target-definition is refused by name. The
     * controls: the same reactor with a target definition, and the tests skipped.
     */
    @Test
    void testsInAReactorOfNoTargetDefinitionAreRefusedByName() {
        MojoExecution test = execution("tycho-surefire-plugin", "test", null);
        MavenProject tests = project("eclipse-test-plugin");
        Resolution.Refused refused = assertThrows(Resolution.Refused.class,
                () -> TychoFetch.tested(tests, List.of(test), Set.of(), List.of(project("pom"), tests)));
        assertTrue(refused.getMessage().startsWith("[mojo-io] REFUSED tests-without-target-definition:"),
                refused.getMessage());
        assertDoesNotThrow(() -> TychoFetch.tested(tests, List.of(test), Set.of(),
                List.of(project("eclipse-target-definition"), tests)));
        assertDoesNotThrow(() -> TychoFetch.tested(tests, List.of(test), Set.of(test), List.of(tests)));
    }

    /** A unit is pinned at one version: not blank, not 0.0.0, not a range, no variable. */
    @Test
    void aUnitIsPinnedAtOneVersionAlone() {
        for (String floating : new String[] {null, "", " ", "0.0.0", "[1.0,2.0)", "(1.0,2.0]", "${version}"}) {
            assertFalse(TychoFetch.pinned(floating), String.valueOf(floating));
        }
        assertTrue(TychoFetch.pinned("3.19.200.v20241004-0654"));
        assertTrue(TychoFetch.pinned("5.11.3"));
    }

    /**
     * A fetch turns p2's mirrors off as Tycho reads them, over what the build was told, the deprecated
     * switch too where it was said. The control: where it was not said, it is left unsaid.
     */
    @Test
    void aFetchTurnsP2sMirrorsOff() {
        MavenExecutionRequest request = new DefaultMavenExecutionRequest();
        request.getUserProperties().setProperty("eclipse.p2.mirrors", "true");
        request.getSystemProperties().setProperty("tycho.disableP2Mirrors", "false");
        MavenSession session = session(request);
        TychoFetch.mirrorsOff(session);
        assertEquals("false", session.getUserProperties().getProperty("eclipse.p2.mirrors"));
        assertEquals("true", session.getUserProperties().getProperty("tycho.disableP2Mirrors"));

        MavenSession unsaid = session(new DefaultMavenExecutionRequest());
        TychoFetch.mirrorsOff(unsaid);
        assertEquals("false", unsaid.getUserProperties().getProperty("eclipse.p2.mirrors"));
        assertFalse(unsaid.getUserProperties().containsKey("tycho.disableP2Mirrors"));
    }

    @SuppressWarnings("deprecation")
    private static MavenSession session(MavenExecutionRequest request) {
        return new MavenSession(null, null, request, new DefaultMavenExecutionResult());
    }

    private static void refuse(MojoExecution m, Set<MojoExecution> skipped) {
        TychoFetch.refuseGoals(project("eclipse-plugin"), List.of(m), skipped, Map.of(m, expression -> expression));
    }

    private static MojoExecution execution(String artifactId, String goal, Xpp3Dom configuration) {
        return execution("org.eclipse.tycho", artifactId, goal, configuration);
    }

    private static MojoExecution execution(String groupId, String artifactId, String goal, Xpp3Dom configuration) {
        PluginDescriptor plugin = new PluginDescriptor();
        plugin.setGroupId(groupId);
        plugin.setArtifactId(artifactId);
        plugin.setVersion("5.0.1");
        MojoDescriptor mojo = new MojoDescriptor();
        mojo.setGoal(goal);
        mojo.setPluginDescriptor(plugin);
        MojoExecution m = new MojoExecution(mojo, "default-" + goal);
        m.setConfiguration(configuration);
        return m;
    }

    /** A project of {@code packaging} with Tycho's build extension at {@code version}. */
    private static MavenProject tycho(String packaging, String version) {
        MavenProject project = project(packaging);
        Plugin tycho = new Plugin();
        tycho.setGroupId("org.eclipse.tycho");
        tycho.setArtifactId("tycho-maven-plugin");
        tycho.setVersion(version);
        tycho.setExtensions(true);
        project.getBuild().addPlugin(tycho);
        return project;
    }

    private static MavenProject project(String packaging) {
        Model model = new Model();
        model.setGroupId("com.example");
        model.setArtifactId("bundle");
        model.setVersion("1.0.0");
        model.setPackaging(packaging);
        model.setBuild(new Build());
        MavenProject project = new MavenProject(model);
        project.setFile(new File("pom.xml").getAbsoluteFile());
        return project;
    }
}
