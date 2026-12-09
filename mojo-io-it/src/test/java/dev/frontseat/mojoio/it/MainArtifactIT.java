package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import org.junit.jupiter.api.Test;

/**
 * Each project's main artifact is what the execution its packaging binds to the package phase writes, as
 * that execution is configured: the output of its declaration, resolved. Where it cannot be said, the graph
 * says why, and says no file.
 */
class MainArtifactIT {

    private static final String PROJECT = "main-artifact";

    /**
     * A jar named by properties and a version of the build's own, a Maven plugin's, and one its packaging's
     * execution classifies and writes elsewhere, are said where that execution writes them, each a file. The control:
     * the build leaves each there.
     */
    @Test
    void theMainArtifactIsWhatThePackagingsExecutionWrites() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "main-artifact-written", "a");
        JsonNode graph = TaskGraph.export(build, "verify");
        assertTrue(TaskGraph.project(graph, "main-artifact").get("mainArtifact").isNull(),
                "a POM's packaging binds nothing to package");
        JsonNode plain = main(graph, "plain");
        assertEquals("{projectRoot}/target/plain-lite-2.1.0.jar", plain.get("path").asText(), plain.toString());
        assertEquals("file", plain.get("kind").asText());
        assertTrue(plain.get("execution").asText().endsWith(":jar@default-jar"), plain.toString());
        // A Maven plugin's packaging binds the jar plugin's jar to package, as a jar's does.
        assertEquals("{projectRoot}/target/plugin-2.1.0.jar", main(graph, "plugin").get("path").asText());
        JsonNode moved = main(graph, "moved");
        assertEquals("{projectRoot}/dist/moved-2.1.0-core.jar", moved.get("path").asText(), moved.toString());
        // Every output says whether it is a file or a directory.
        JsonNode jar = TaskGraph.execution(TaskGraph.project(graph, "plain"), "jar").get("outputs").get(0);
        assertEquals("file", jar.get("kind").asText(), jar.toString());
        JsonNode classes = TaskGraph.execution(TaskGraph.project(graph, "plain"), "compile").get("outputs").get(0);
        assertEquals("directory", classes.get("kind").asText(), classes.toString());

        build.run("verify", "-pl", "plain,moved", "-am");
        assertTrue(Files.isRegularFile(build.dir().resolve("plain/target/plain-lite-2.1.0.jar")));
        assertTrue(Files.isRegularFile(build.dir().resolve("moved/dist/moved-2.1.0-core.jar")));
        assertFalse(Files.exists(build.dir().resolve("moved/target/moved-2.1.0.jar")));
    }

    /**
     * Where the execution the packaging binds is no declared one (a war, a bundle of an extension's
     * packaging), or names a property nothing defines, which a mojo may set when the build runs, no file is
     * said, and why.
     */
    @Test
    void aMainArtifactThatCannotBeSaidIsSaidToBeUnknown() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "main-artifact-unknown", "a");
        JsonNode graph = TaskGraph.export(build, "verify");
        unknown(graph, "webapp", "maven-war-plugin");
        unknown(graph, "bundle", "maven-bundle-plugin");
        unknown(graph, "unresolved", "${set.when.built}");
        JsonNode jar = TaskGraph.execution(TaskGraph.project(graph, "unresolved"), "jar");
        assertFalse(jar.get("cacheable").asBoolean(), "an output named by what is not known: " + jar);
    }

    /** A bundle of a Tycho reactor: Tycho's packaging, which no declaration describes, is said unknown. */
    @Test
    void aTychoBundlesMainArtifactIsSaidToBeUnknown() throws Exception {
        assumeFalse(MavenBuild.daemon(), "mvnd refuses a fetch of Tycho's: see TychoIT");
        MavenBuild build = MavenBuild.checkout("tycho-mirror", "main-artifact-tycho", "a");
        unknown(TaskGraph.export(build, "verify"), "hello.bundle", "tycho-packaging-plugin");
    }

    private static JsonNode main(JsonNode graph, String project) {
        JsonNode main = TaskGraph.project(graph, project).get("mainArtifact");
        assertTrue(main != null && main.isObject(), project + ": " + main);
        assertTrue(main.get("reason").isNull(), main.toString());
        return main;
    }

    private static void unknown(JsonNode graph, String project, String why) {
        JsonNode main = TaskGraph.project(graph, project).get("mainArtifact");
        assertTrue(main != null && main.isObject(), project + ": " + main);
        assertTrue(main.get("path").isNull(), main.toString());
        assertTrue(main.get("reason").asText().contains(why), main.toString());
    }
}
