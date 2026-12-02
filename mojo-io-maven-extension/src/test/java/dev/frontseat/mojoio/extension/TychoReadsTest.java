package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.plugin.descriptor.MojoDescriptor;
import org.apache.maven.plugin.descriptor.PluginDescriptor;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.classworlds.ClassWorld;
import org.codehaus.plexus.util.xml.Xpp3Dom;
import org.junit.jupiter.api.Test;

class TychoReadsTest {

    /**
     * A project Tycho 3.0.5 builds cannot be asked what Tycho downloads (TychoProjectManager arrives in
     * 4.0.0, getDependencyArtifacts in 4.0.6), and is refused by name, whether Tycho is known by its build
     * extension or by a packaging of its own. The control: a project Tycho does not build is asked nothing.
     */
    @Test
    void aTychoThatCannotBeAskedIsRefusedByName() throws Exception {
        MavenProject extension = project("jar");
        Plugin tycho = new Plugin();
        tycho.setGroupId("org.eclipse.tycho");
        tycho.setArtifactId("tycho-maven-plugin");
        tycho.setVersion("3.0.5");
        tycho.setExtensions(true);
        extension.getBuild().addPlugin(tycho);
        Resolution.Refused refused = assertThrows(Resolution.Refused.class,
                () -> TychoReads.fetch(null, null, extension));
        assertTrue(refused.getMessage().startsWith("[mojo-io] REFUSED tycho-version:"), refused.getMessage());
        assertTrue(refused.getMessage().contains("Tycho 3.0.5"), refused.getMessage());

        MavenProject packaging = project("eclipse-plugin");
        assertThrows(Resolution.Refused.class, () -> TychoReads.fetch(null, null, packaging));

        assertDoesNotThrow(() -> TychoReads.fetch(null, null, project("jar")));
    }

    /**
     * A Tycho goal that resolves as it runs what no fetch is told of is refused by name, and a baseline
     * where one is named. The controls: the same goal skipped, a baseline turned off, and the goal of
     * metadata that names no baseline are not.
     */
    @Test
    void aGoalThatResolvesAsItRunsIsRefusedUnlessItIsSkipped() {
        MojoExecution test = execution("tycho-surefire-plugin", "plugin-test", null);
        Resolution.Refused refused = assertThrows(Resolution.Refused.class, () -> refuse(test, Set.of()));
        assertTrue(refused.getMessage().startsWith("[mojo-io] REFUSED tycho-goal:"), refused.getMessage());
        assertTrue(refused.getMessage().contains("tycho-surefire-plugin:plugin-test"), refused.getMessage());
        assertDoesNotThrow(() -> refuse(test, Set.of(test)));

        Xpp3Dom baseline = new Xpp3Dom("configuration");
        Xpp3Dom repositories = new Xpp3Dom("baselineRepositories");
        repositories.addChild(new Xpp3Dom("repository"));
        baseline.addChild(repositories);
        MojoExecution named = execution("tycho-p2-plugin", "p2-metadata-default", baseline);
        assertThrows(Resolution.Refused.class, () -> refuse(named, Set.of()));

        Xpp3Dom disabled = new Xpp3Dom("configuration");
        disabled.addChild(repositories);
        Xpp3Dom mode = new Xpp3Dom("baselineMode");
        mode.setValue("disable");
        disabled.addChild(mode);
        assertDoesNotThrow(() -> refuse(execution("tycho-p2-plugin", "p2-metadata", disabled), Set.of()));
        assertDoesNotThrow(() -> refuse(execution("tycho-p2-plugin", "p2-metadata-default", null), Set.of()));
        assertDoesNotThrow(() -> refuse(execution("tycho-compiler-plugin", "compile", null), Set.of()));
    }

    private static void refuse(MojoExecution m, Set<MojoExecution> skipped) {
        TychoReads.refuseGoals(project("eclipse-plugin"), List.of(m), skipped, Map.of(m, expression -> expression));
    }

    private static MojoExecution execution(String artifactId, String goal, Xpp3Dom configuration) {
        PluginDescriptor plugin = new PluginDescriptor();
        plugin.setGroupId("org.eclipse.tycho");
        plugin.setArtifactId(artifactId);
        plugin.setVersion("5.0.1");
        MojoDescriptor mojo = new MojoDescriptor();
        mojo.setGoal(goal);
        mojo.setPluginDescriptor(plugin);
        MojoExecution m = new MojoExecution(mojo, "default-" + goal);
        m.setConfiguration(configuration);
        return m;
    }

    /** A project of {@code packaging} whose realm holds nothing of Tycho's, as one of Tycho 3 does. */
    private static MavenProject project(String packaging) {
        Model model = new Model();
        model.setGroupId("com.example");
        model.setArtifactId("bundle");
        model.setVersion("1.0.0");
        model.setPackaging(packaging);
        model.setBuild(new Build());
        MavenProject project = new MavenProject(model);
        project.setFile(new File("pom.xml").getAbsoluteFile());
        try {
            project.setClassRealm(new ClassWorld().newRealm("project", TychoReadsTest.class.getClassLoader()));
        } catch (org.codehaus.plexus.classworlds.realm.DuplicateRealmException e) {
            throw new IllegalStateException(e);
        }
        return project;
    }
}
