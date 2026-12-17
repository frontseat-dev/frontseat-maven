package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import org.junit.jupiter.api.Test;

/**
 * A reactor that builds a Maven plugin and uses it, as an ordinary build plugin of another of its
 * projects: described before the plugin is built, since describing reads no plugin, and built project by
 * project, the consumer handed the plugin's jar ({@code mojoio.artifacts}).
 */
class ReactorPluginIT {

    private static final String PROJECT = "reactor-plugin";
    private static final String PLUGIN = "com.example.inreactor:greeting-maven-plugin";
    private static final String CONSUMER = "com.example.inreactor:consumer";

    /**
     * The model says the consumer needs the plugin packaged, with nothing built; and a build system that
     * hands it the plugin's jar builds it stage by stage. The control: Maven, asked for the plan of the
     * same reactor through the phase the plugin is bound to, with nothing built, cannot read the plugin.
     */
    @Test
    void aReactorThatBuildsAPluginItUsesIsDescribedAndBuilt() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "reactor-plugin", "a");
        JsonNode model = ModelFile.describe(build);
        assertFalse(Files.exists(build.dir().resolve("plugin/target")), "describing builds nothing");
        JsonNode plugin = ModelFile.upstream(ModelFile.project(model, CONSUMER), PLUGIN);
        assertEquals("plugin", plugin.get("as").asText(), plugin.toString());
        assertEquals("package", plugin.get("needs").asText(), plugin.toString());
        JsonNode artifact = ModelFile.project(model, PLUGIN).get("artifact");
        assertEquals("plugin/target/greeting-maven-plugin-1.0.0.jar", artifact.get("path").asText(), artifact.toString());
        assertEquals("jar", artifact.get("extension").asText(), artifact.toString());
        boolean unplaced = false;
        for (JsonNode e : ModelFile.project(model, CONSUMER).get("executions")) {
            unplaced |= e.get("goal").asText().equals("greet") && e.get("phase").asText().equals("generate-resources");
        }
        assertTrue(unplaced, "the model's own phase: " + ModelFile.project(model, CONSUMER).get("executions"));

        new ReferenceBuildSystem(build, MavenBuild.emptyDir("reactor-plugin", "bs")).build("verify");
        assertEquals("Hello, consumer!", Files.readString(build.dir().resolve("consumer/target/greeting.txt")).trim());

        MavenBuild control = MavenBuild.checkout(PROJECT, "reactor-plugin", "control");
        MavenBuild.Result planned = control.runAllowingFailure("generate-resources");
        assertNotEquals(0, planned.exitCode(), planned.log());
        assertTrue(planned.log().contains("greeting-maven-plugin"), planned.log());
    }

    /**
     * The consumer alone, its plugin packaged by an earlier run, is built where it is handed the plugin's
     * jar. The control, on Maven 3: not handed it, Maven finds no plugin, since the reactor's own reader
     * gives a plugin only once it was packaged in the same build, and Maven 3 plans the consumer first.
     */
    @Test
    void aConsumerIsBuiltWhereItIsHandedThePluginsJar() {
        MavenBuild build = MavenBuild.checkout(PROJECT, "reactor-plugin-handed", "a");
        build.run("-pl", PLUGIN, "-am", "-Dmojoio.only=" + PLUGIN, "package");
        assertTrue(Files.isRegularFile(build.dir().resolve("plugin/target/greeting-maven-plugin-1.0.0.jar")));

        // Maven 3 plans the consumer before anything of its reactor is replayed. Maven 4 plans each step as
        // it comes to it, after the plugin's packaged state is replayed, and finds it in its reactor.
        if (!System.getProperty("mojoio.it.expectMavenVersion", "").startsWith("4")) {
            MavenBuild.Result unhanded = build.runAllowingFailure("-pl", CONSUMER + "," + PLUGIN, "-am",
                    "-Dmojoio.only=" + CONSUMER, "process-classes");
            assertNotEquals(0, unhanded.exitCode(), unhanded.log());
            assertTrue(unhanded.log().contains("greeting-maven-plugin"), unhanded.log());
        }

        build.run("-pl", CONSUMER + "," + PLUGIN, "-am", "-Dmojoio.only=" + CONSUMER,
                "-Dmojoio.artifacts=" + PLUGIN + ":1.0.0=plugin/target/greeting-maven-plugin-1.0.0.jar", "process-classes");
        assertTrue(Files.isRegularFile(build.dir().resolve("consumer/target/greeting.txt")));
    }

    /** An artifact handed by a path that is no file is refused by name, before any project is read. */
    @Test
    void anArtifactHandedByAPathThatIsNoFileIsRefusedByName() {
        MavenBuild build = MavenBuild.checkout(PROJECT, "reactor-plugin-missing", "a");
        MavenBuild.Result refused = build.runAllowingFailure("-pl", CONSUMER + "," + PLUGIN, "-am",
                "-Dmojoio.only=" + CONSUMER,
                "-Dmojoio.artifacts=" + PLUGIN + ":1.0.0=plugin/target/greeting-maven-plugin-1.0.0.jar", "process-classes");
        assertNotEquals(0, refused.exitCode(), refused.log());
        assertTrue(refused.log().contains("[mojo-io] REFUSED artifact-not-handed: mojoio.artifacts hands"), refused.log());
        assertFalse(Files.exists(build.dir().resolve("consumer/target")), refused.log());
    }
}
