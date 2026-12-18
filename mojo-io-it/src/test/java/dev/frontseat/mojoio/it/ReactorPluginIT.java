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
 * project, the plugin's jar found from its replayed state.
 */
class ReactorPluginIT {

    private static final String PROJECT = "reactor-plugin";
    private static final String PLUGIN = "com.example.inreactor:greeting-maven-plugin";
    private static final String CONSUMER = "com.example.inreactor:consumer";
    private static final String APP = "com.example.inreactor:app";

    /**
     * The model says the consumer needs the plugin packaged, with nothing built; and a build system builds
     * it stage by stage. The control: Maven, asked for the plan of the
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
     * The consumer alone, its plugin packaged by an earlier run: Maven 3 plans the consumer before any of
     * its reactor runs, so the plugin's packaged state is replayed before Maven plans.
     */
    @Test
    void aConsumerIsBuiltWithThePluginsReplayedJar() {
        MavenBuild build = MavenBuild.checkout(PROJECT, "reactor-plugin-replayed", "a");
        build.run("-pl", PLUGIN, "-am", "-Dmojoio.only=" + PLUGIN, "package");
        assertTrue(Files.isRegularFile(build.dir().resolve("plugin/target/greeting-maven-plugin-1.0.0.jar")));

        MavenBuild.Result result = build.run("-pl", CONSUMER + "," + PLUGIN, "-am", "-Dmojoio.only=" + CONSUMER,
                "process-classes");
        assertTrue(Files.isRegularFile(build.dir().resolve("consumer/target/greeting.txt")));
        assertFalse(result.log().contains(":descriptor ("), "the plugin is not built again:\n" + result.log());
    }

    /**
     * A project that only depends on the consumer: Maven 3 plans every project of its reactor, the
     * consumer among them, so the plugin the consumer uses is replayed too.
     */
    @Test
    void aProjectBuiltOnTheConsumerIsBuiltWithThePluginsReplayedJar() {
        MavenBuild build = MavenBuild.checkout(PROJECT, "reactor-plugin-downstream", "a");
        build.run("-pl", CONSUMER, "-am", "-Dmojoio.only=" + PLUGIN + "," + CONSUMER, "package");

        build.run("-pl", APP + "," + CONSUMER + "," + PLUGIN, "-am", "-Dmojoio.only=" + APP, "process-classes");
        assertTrue(Files.isRegularFile(build.dir().resolve("app/target/classes/sample/app/App.class")));
    }
}
