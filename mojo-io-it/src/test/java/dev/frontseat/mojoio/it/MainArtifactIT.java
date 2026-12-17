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
 * Each project's main artifact, predicted from its model: the extension of its packaging's handler, and
 * where the execution its packaging binds to package writes, as the model configures it. Where the model
 * cannot say it, or the execution leaves no main artifact, the model says none. What is predicted is
 * checked by the run that packages ({@code mojoio.artifact.expect}).
 */
class MainArtifactIT {

    private static final String PROJECT = "main-artifact";

    /**
     * A jar named by properties and a version of the build's own, a Maven plugin's, one its packaging's
     * execution writes elsewhere in the project, one beside another jar execution, one an active profile
     * names, one named by a property the POM defines and a mojo sets otherwise when the build runs, and a
     * war, are said where that execution writes them. The control: the build leaves each there.
     */
    @Test
    void theMainArtifactIsWhereThePackagingsExecutionWrites() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "main-artifact-written", "a");
        JsonNode model = ModelFile.describe(build);
        assertTrue(ModelFile.project(model, "main-artifact").get("artifact").isNull(),
                "a POM's packaging binds nothing to package");
        assertEquals("plain/target/plain-lite-2.1.0.jar", path(model, "plain"));
        assertEquals("jar", ModelFile.project(model, "plain").get("artifact").get("extension").asText());
        // A Maven plugin's packaging binds the jar plugin's jar to package, as a jar's does.
        assertEquals("plugin/target/plugin-2.1.0.jar", path(model, "plugin"));
        assertEquals("moved/dist/moved-2.1.0.jar", path(model, "moved"));
        assertEquals("two-jars/target/two-jars-2.1.0.jar", path(model, "two-jars"));
        assertEquals("profiled/target/profiled-special.jar", path(model, "profiled"));
        // Maven names it as the model was built, whatever the mojo sets the property to.
        assertEquals("overridden/target/overridden-pom.jar", path(model, "overridden"));
        assertEquals("webapp/target/webapp-2.1.0.war", path(model, "webapp"));
        assertEquals("war", ModelFile.project(model, "webapp").get("artifact").get("extension").asText());

        build.run("verify", "-pl", "plain,moved,two-jars,profiled,overridden", "-am");
        assertEquals(List.of("plain-lite-2.1.0.jar"), jars(build.dir().resolve("plain")));
        assertEquals(List.of("moved-2.1.0.jar"), jars(build.dir().resolve("moved")));
        assertTrue(Files.isRegularFile(build.dir().resolve("moved/dist/moved-2.1.0.jar")));
        assertEquals(List.of("two-jars-2.1.0-extra.jar", "two-jars-2.1.0.jar"), jars(build.dir().resolve("two-jars")));
        assertEquals(List.of("profiled-special.jar"), jars(build.dir().resolve("profiled")));
        assertEquals(List.of("overridden-pom.jar"), jars(build.dir().resolve("overridden")));
    }

    /**
     * No file is said where the execution the packaging binds is classified, so the jar is attached and is
     * no main artifact; where it is bound to no phase, and another jar runs; and where its name holds a
     * property nothing defines, which a mojo may set when the build runs.
     */
    @Test
    void aMainArtifactTheModelCannotSayIsSaidToBeNone() {
        MavenBuild build = MavenBuild.checkout(PROJECT, "main-artifact-none", "a");
        JsonNode model = ModelFile.describe(build);
        for (String project : List.of("classified", "rebound", "unresolved", "parsed")) {
            assertTrue(ModelFile.project(model, project).get("artifact").isNull(),
                    project + ": " + ModelFile.project(model, project).get("artifact"));
        }
    }

    /**
     * What a prediction misses is said by the run that packages: a jar named by the time the model was
     * built, which a later build names otherwise, and a jar that may be written empty (skipIfEmpty), which
     * is not written where there are no classes. The control: a prediction Maven meets says nothing.
     */
    @Test
    void aPredictionTheRunDoesNotMeetIsSaidByTheRun() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "main-artifact-checked", "a");
        JsonNode model = ModelFile.describe(build);
        for (String project : List.of("stamped", "empty", "plain")) {
            String expected = path(model, project);
            String id = ModelFile.project(model, project).get("id").asText();
            MavenBuild.Result run = build.run("-pl", project, "-am", "-Dmojoio.only=" + id,
                    "-Dmojoio.artifact.expect=" + expected, "package");
            boolean said = run.log().contains("[mojo-io] ARTIFACT " + id + " was expected at " + build.dir().resolve(expected));
            assertEquals(!project.equals("plain"), said, project + "\n" + run.log());
        }
        assertEquals(List.of(), jars(build.dir().resolve("empty")));
    }

    /**
     * Where a deploy publishes is said as the effective model says it: inherited from the parent, its URL
     * interpolated, and a repository a project says of its own in place of its parent's.
     */
    @Test
    void whereADeployPublishesIsSaidAsTheEffectiveModelSaysIt() {
        MavenBuild build = MavenBuild.checkout(PROJECT, "main-artifact-deployed", "a");
        JsonNode model = ModelFile.describe(build);
        JsonNode plain = ModelFile.project(model, "plain").get("deploy");
        assertEquals("releases", plain.get("id").asText(), plain.toString());
        assertEquals("https://repo.example.com/maven/releases", plain.get("url").asText());
        JsonNode moved = ModelFile.project(model, "moved").get("deploy");
        assertEquals("moved-releases", moved.get("id").asText(), moved.toString());
        assertEquals("https://moved.example.com/releases", moved.get("url").asText());
    }

    /** A bundle of a Tycho reactor: its model says no repository to deploy to. */
    @Test
    void aTychoBundleSaysNoDeploy() {
        assumeFalse(MavenBuild.daemon(), "mvnd refuses a fetch of Tycho's: see TychoIT");
        MavenBuild build = MavenBuild.checkout("tycho-mirror", "main-artifact-tycho", "a");
        JsonNode bundle = ModelFile.project(ModelFile.describe(build), "hello.bundle");
        assertTrue(bundle.get("deploy").isNull(), bundle.toString());
        assertFalse(bundle.get("packaging").asText().isEmpty(), bundle.toString());
    }

    private static String path(JsonNode model, String project) {
        JsonNode artifact = ModelFile.project(model, project).get("artifact");
        assertTrue(artifact != null && artifact.isObject(), project + ": " + artifact);
        return artifact.get("path").asText();
    }

    /** The jars a build left anywhere in a project's directory, by name, in order. */
    private static List<String> jars(Path project) throws Exception {
        try (Stream<Path> files = Files.walk(project)) {
            return files.filter(f -> f.toString().endsWith(".jar")).map(f -> f.getFileName().toString()).sorted().toList();
        }
    }
}
