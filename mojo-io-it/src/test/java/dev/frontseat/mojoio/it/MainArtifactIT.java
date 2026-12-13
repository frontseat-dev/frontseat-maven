package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Each project's main artifact is what the execution its packaging binds to the package phase writes, as
 * that execution is configured: the output of its declaration, resolved. Where it cannot be said, or the
 * execution leaves no main artifact, the graph says why, and says no file.
 */
class MainArtifactIT {

    private static final String PROJECT = "main-artifact";

    /**
     * A jar named by properties and a version of the build's own, a Maven plugin's, one its packaging's
     * execution writes elsewhere in the project, one beside another jar execution, one an active profile
     * names, and one named by a property the POM defines and a mojo sets otherwise when the build runs, are
     * said where that execution writes them, each a file. The control: the build leaves each there.
     */
    @Test
    void theMainArtifactIsWhatThePackagingsExecutionWrites() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "main-artifact-written", "a");
        JsonNode graph = TaskGraph.export(build, "verify");
        // The line of Maven whose lifecycle mapping said it: Maven 4's under `mise run it:maven4`.
        String line = System.getProperty("mojoio.it.expectMavenVersion", "");
        assertTrue(graph.get("maven").asText().startsWith(line.isBlank() ? "3." : line), graph.get("maven").toString());
        assertTrue(TaskGraph.project(graph, "main-artifact").get("mainArtifact").isNull(),
                "a POM's packaging binds nothing to package");
        JsonNode plain = main(graph, "plain");
        assertEquals("{projectRoot}/target/plain-lite-2.1.0.jar", plain.get("path").asText(), plain.toString());
        assertEquals("file", plain.get("kind").asText());
        assertTrue(plain.get("execution").asText().endsWith(":jar@default-jar"), plain.toString());
        // A Maven plugin's packaging binds the jar plugin's jar to package, as a jar's does.
        assertEquals("{projectRoot}/target/plugin-2.1.0.jar", main(graph, "plugin").get("path").asText());
        assertEquals("{projectRoot}/dist/moved-2.1.0.jar", main(graph, "moved").get("path").asText());
        assertEquals("{projectRoot}/target/two-jars-2.1.0.jar", main(graph, "two-jars").get("path").asText());
        assertEquals("{projectRoot}/target/profiled-special.jar", main(graph, "profiled").get("path").asText());
        // Maven names it as the model was built, whatever the mojo sets the property to.
        assertEquals("{projectRoot}/target/overridden-pom.jar", main(graph, "overridden").get("path").asText());
        // Every output says whether it is a file or a directory.
        JsonNode jar = TaskGraph.execution(TaskGraph.project(graph, "plain"), "jar").get("outputs").get(0);
        assertEquals("file", jar.get("kind").asText(), jar.toString());
        JsonNode classes = TaskGraph.execution(TaskGraph.project(graph, "plain"), "compile").get("outputs").get(0);
        assertEquals("directory", classes.get("kind").asText(), classes.toString());

        build.run("verify", "-pl", "plain,moved,two-jars,profiled,overridden", "-am");
        assertEquals(List.of("plain-lite-2.1.0.jar"), jars(build.dir().resolve("plain")));
        assertEquals(List.of("moved-2.1.0.jar"), jars(build.dir().resolve("moved")));
        assertTrue(Files.isRegularFile(build.dir().resolve("moved/dist/moved-2.1.0.jar")));
        assertEquals(List.of("two-jars-2.1.0-extra.jar", "two-jars-2.1.0.jar"), jars(build.dir().resolve("two-jars")));
        assertEquals(List.of("profiled-special.jar"), jars(build.dir().resolve("profiled")));
        assertEquals(List.of("overridden-pom.jar"), jars(build.dir().resolve("overridden")));
    }

    /**
     * No file is said, and why, where the execution the packaging binds is no declared one (a war, a bundle
     * of an extension's packaging); where it names a property nothing defines, which a mojo may set when the
     * build runs, or the time the model was built; where it is classified, so the jar is attached and is no
     * main artifact; where it writes outside the project; where it may write nothing (skipIfEmpty); and where
     * it does not run.
     */
    @Test
    void aMainArtifactThatCannotBeSaidIsSaidToBeUnknown() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "main-artifact-unknown", "a");
        JsonNode graph = TaskGraph.export(build, "verify");
        unknown(graph, "webapp", "maven-war-plugin");
        unknown(graph, "bundle", "maven-bundle-plugin");
        unknown(graph, "unresolved", "${set.when.built}");
        unknown(graph, "parsed", "${parsedVersion.majorVersion}");
        unknown(graph, "stamped", "${maven.build.timestamp}");
        unknown(graph, "classified", "classified");
        unknown(graph, "outside", "outside the project");
        unknown(graph, "empty", "skipIfEmpty");
        unknown(graph, "rebound", "runs");
        JsonNode jar = TaskGraph.execution(TaskGraph.project(graph, "unresolved"), "jar");
        assertFalse(jar.get("cacheable").asBoolean(), "an output named by what is not known: " + jar);

        // The controls: no jar where skipIfEmpty finds no classes; and a stamped jar named by the time of
        // the build that made it, which is not the time the graph's model was built.
        build.run("verify", "-pl", "empty,stamped,parsed", "-am");
        assertEquals(List.of(), jars(build.dir().resolve("empty")));
        assertEquals(1, jars(build.dir().resolve("stamped")).size());
        assertEquals(List.of("parsed-2.jar"), jars(build.dir().resolve("parsed")));
    }

    /**
     * Where a deploy publishes is said as the effective model says it: inherited from the parent, its URL
     * interpolated, and a repository a project says of its own in place of its parent's. A Tycho bundle,
     * whose model says none, says none.
     */
    @Test
    void whereADeployPublishesIsSaidAsTheEffectiveModelSaysIt() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "main-artifact-deployed", "a");
        JsonNode graph = TaskGraph.export(build, "verify");
        JsonNode plain = TaskGraph.project(graph, "plain").get("distributionManagement");
        assertEquals("releases", plain.get("repository").get("id").asText(), plain.toString());
        assertEquals("https://repo.example.com/maven/releases", plain.get("repository").get("url").asText());
        assertEquals("https://repo.example.com/maven/snapshots", plain.get("snapshotRepository").get("url").asText());
        JsonNode moved = TaskGraph.project(graph, "moved").get("distributionManagement");
        assertEquals("moved-releases", moved.get("repository").get("id").asText(), moved.toString());
        assertEquals("https://moved.example.com/releases", moved.get("repository").get("url").asText());
        assertEquals("snapshots", moved.get("snapshotRepository").get("id").asText(), moved.toString());
    }

    /** A bundle of a Tycho reactor: Tycho's packaging, which no declaration describes, is said unknown. */
    @Test
    void aTychoBundlesMainArtifactIsSaidToBeUnknown() throws Exception {
        assumeFalse(MavenBuild.daemon(), "mvnd refuses a fetch of Tycho's: see TychoIT");
        MavenBuild build = MavenBuild.checkout("tycho-mirror", "main-artifact-tycho", "a");
        JsonNode graph = TaskGraph.export(build, "verify");
        unknown(graph, "hello.bundle", "tycho-packaging-plugin");
        assertTrue(TaskGraph.project(graph, "hello.bundle").get("distributionManagement").isNull(),
                "a model that says no repository");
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

    /** The jars a build left anywhere in a project's directory, by name, in order. */
    private static List<String> jars(Path project) throws Exception {
        try (Stream<Path> files = Files.walk(project)) {
            return files.filter(f -> f.toString().endsWith(".jar")).map(f -> f.getFileName().toString()).sorted().toList();
        }
    }
}
