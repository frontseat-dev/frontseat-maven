package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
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
     * The model says the consumer needs the plugin packaged, with nothing built; and a build system builds it stage by
     * stage. The control: Maven, asked for the plan of the same reactor through the phase the plugin is bound to, with
     * nothing built, cannot read the plugin.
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
     * The consumer alone, its plugin packaged by an earlier run, and then the app alone, which depends on the
     * consumer and does not use the plugin. Maven 3 plans every project of the reactor before one of them runs, the
     * consumer for the app too, and finds the plugin only by the jar replayed before it plans.
     */
    @Test
    void aProjectIsPlannedWithTheReplayedJarOfAPluginTheReactorBuilds() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "reactor-plugin-replayed", "a");
        build.run("-pl", PLUGIN, "-am", "-Dmojoio.only=" + PLUGIN, "package");

        Path greeting = build.dir().resolve("consumer/target/greeting.txt");
        MavenBuild.Result consumer = build.run("-pl", CONSUMER, "-am", "-Dmojoio.only=" + CONSUMER, "package");
        assertEquals("Hello, consumer!", Files.readString(greeting).trim(), "the plugin ran in the consumer");
        assertFalse(consumer.log().contains(":descriptor ("), "the plugin is not built again:\n" + consumer.log());
        Files.delete(greeting);

        MavenBuild.Result app = build.run("-pl", APP, "-am", "-Dmojoio.only=" + APP, "process-classes");
        assertTrue(Files.isRegularFile(build.dir().resolve("app/target/classes/sample/app/App.class")), "the app is built");
        assertFalse(Files.exists(greeting), "the consumer is only planned: its plugin does not run");
        assertFalse(app.log().contains(":descriptor ("), "the plugin is not built again:\n" + app.log());
    }
}
