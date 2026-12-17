package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * What a build system gets from mojo-io: a model to schedule and hash from, and state files that make
 * restored {@code target/} directories enough to continue a build.
 */
class ToolAgnosticIT {

    private static final String PROJECT = "basic-multimodule";

    /**
     * Simulates any tool that caches {@code target/}: build checkout A, copy only its target
     * directories into a fresh checkout B, and run just the next goal there. The recorded project state
     * (artifact files, generated source roots, JaCoCo's argLine) is replayed, relocated to B.
     */
    @Test
    void restoredTargetDirectoriesAreEnoughToContinueTheBuild() throws Exception {
        MavenBuild a = MavenBuild.checkout(PROJECT, "restore-target", "a");
        a.run("test-compile");
        assertTrue(Files.isRegularFile(a.dir().resolve(
                "lib-core/target/mojo-io/state/maven-compiler-plugin-compile-default-compile.state")));

        MavenBuild b = MavenBuild.checkout(PROJECT, "restore-target", "b");
        b.copyTargetsFrom(a, "lib-core", "app");
        MavenBuild.Result result = b.run("surefire:test");
        assertTrue(result.log().contains("[mojo-io] STATE org.jacoco:jacoco-maven-plugin"), result.log());
        assertFalse(result.log().contains("maven-compiler-plugin:3.13.0:compile ("), "compile must not run again");
        for (String module : List.of("lib-core", "app")) {
            assertTrue(Files.size(b.dir().resolve(module + "/target/jacoco.exec")) > 0,
                    "replayed argLine must point the agent at this checkout: " + module);
        }

        // Control: the same restore without state replay cannot continue the build.
        MavenBuild c = MavenBuild.checkout(PROJECT, "restore-target", "c");
        c.copyTargetsFrom(a, "lib-core", "app");
        for (String module : List.of("lib-core", "app")) {
            MavenBuild.deleteTree(c.dir().resolve(module + "/target/mojo-io/state"));
        }
        MavenBuild.Result control = c.runAllowingFailure("surefire:test");
        assertTrue(control.exitCode() != 0 || !Files.exists(c.dir().resolve("lib-core/target/jacoco.exec")),
                "without state replay the restored build should lose project state\n" + control.log());
    }

    /**
     * Restoring the packaged target/ directories is enough to install: the main artifact file and the
     * attached test and source jars all come from replayed state, no mojo before install runs.
     */
    @Test
    void restoredPackageInstallsWithAttachedArtifacts() throws Exception {
        MavenBuild a = MavenBuild.checkout(PROJECT, "restore-install", "a");
        a.run("package", "-DskipTests");

        Path installed = Path.of(System.getProperty("mojoio.it.localRepo"),
                "com/example/samples/lib-core/1.0.0-SNAPSHOT");
        MavenBuild.deleteTree(installed);
        MavenBuild b = MavenBuild.checkout(PROJECT, "restore-install", "b");
        b.copyTargetsFrom(a, "lib-core", "app");
        MavenBuild.Result result = b.run("install:install");
        assertFalse(result.log().contains("maven-jar-plugin:3.4.2:jar ("), "nothing is re-packaged");
        for (String suffix : List.of(".jar", "-tests.jar", "-sources.jar", ".pom")) {
            assertTrue(Files.isRegularFile(installed.resolve("lib-core-1.0.0-SNAPSHOT" + suffix)),
                    "installed lib-core" + suffix + "\n" + result.log());
        }
    }

    /**
     * The describe builder writes the model and builds nothing: no plan is calculated, so no mojo runs and
     * no plugin's descriptor is read, on Maven 3.9 and 4 alike. The control: the same reactor built runs
     * its mojos.
     */
    @Test
    void theModelIsDescribedWithoutAPlanAndNothingIsBuilt() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "describe", "checkout");
        Path file = build.dir().resolveSibling("model.json");
        MavenBuild.Result described = build.run("-X", "-b", "mojoio-describe", "-Dmojoio.describe=" + file, "validate");
        assertFalse(Files.exists(build.dir().resolve("lib-core/target")), "describing must not build");
        assertFalse(described.log().contains("=== PROJECT BUILD PLAN"), "no build plan is calculated");
        assertFalse(described.log().contains("[mojo-io] STATE"), described.log());
        assertTrue(described.log().contains("[mojo-io] DESCRIBED com.example.samples:app"), described.log());

        JsonNode model = ModelFile.read(file);
        assertEquals("mojo-io-model", model.get("format").asText());
        assertEquals(1, model.get("version").asInt());
        assertEquals(List.of("com.example.samples:basic-multimodule", "com.example.samples:lib-core",
                "com.example.samples:app"), ModelFile.texts(idsOf(model)), "Maven's reactor order");
        JsonNode app = ModelFile.project(model, "com.example.samples:app");
        assertEquals("app", app.get("path").asText());
        assertEquals("jar", app.get("packaging").asText());
        assertEquals(List.of("app/pom.xml", "pom.xml"), ModelFile.texts(app.get("poms")));
        assertEquals("app/target", app.get("buildDirectory").asText());
        assertEquals("app/target/app-1.0.0-SNAPSHOT.jar", app.get("artifact").get("path").asText());
        assertEquals("jar", app.get("artifact").get("extension").asText());
        JsonNode lib = ModelFile.upstream(app, "lib-core");
        assertEquals("dependency", lib.get("as").asText(), lib.toString());
        assertEquals("process-classes", lib.get("needs").asText(), lib.toString());
        assertTrue(ModelFile.texts(app.get("inputs")).containsAll(List.of("app/**", "!app/target/**", "pom.xml")),
                app.get("inputs").toString());
        boolean compile = false;
        for (JsonNode e : app.get("executions")) {
            compile |= e.get("plugin").asText().equals("org.apache.maven.plugins:maven-compiler-plugin")
                    && e.get("goal").asText().equals("compile") && e.get("phase").asText().equals("compile");
        }
        assertTrue(compile, app.get("executions").toString());
        // Where the POM writes no phase, an external plugin's descriptor says it, as Maven would plan it.
        Map<String, String> placed = new java.util.HashMap<>();
        for (JsonNode e : app.get("executions")) {
            placed.put(e.get("plugin").asText() + ":" + e.get("goal").asText(),
                    e.get("phase").isNull() ? null : e.get("phase").asText());
        }
        assertEquals("initialize", placed.get("org.jacoco:jacoco-maven-plugin:prepare-agent"), placed.toString());
        assertEquals("package", placed.get("org.apache.maven.plugins:maven-source-plugin:jar-no-fork"),
                placed.toString());
        assertFalse(app.has("resolved"), "nothing is resolved unless asked");

        MavenBuild.Result built = build.run("-X", "process-classes");
        assertTrue(built.log().contains("=== PROJECT BUILD PLAN"), "the control calculates its plan");
        assertTrue(Files.isDirectory(build.dir().resolve("lib-core/target/classes")));
    }

    private static JsonNode idsOf(JsonNode model) {
        com.fasterxml.jackson.databind.node.ArrayNode ids = new ObjectMapper().createArrayNode();
        model.get("projects").forEach(p -> ids.add(p.get("id").asText()));
        return ids;
    }

    /**
     * A build system that runs tasks in a shared workspace (Nx without a sandbox) keeps outputs of earlier
     * builds. Here lib-core's jar and its recorded state are older than its freshly compiled classes. A
     * task may only rely on the upstream state it depends on: app's compile needs lib-core "ready" (its
     * classes), so it must not pick up the old jar, and compiles against the new method in the classes.
     */
    @Test
    void upstreamStateBeyondWhatATaskNeedsIsNotTrusted() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "stale-upstream", "checkout");
        build.run("package", "-DskipTests");

        Path greeter = build.dir().resolve("lib-core/src/main/java/sample/core/Greeter.java");
        String source = Files.readString(greeter);
        Files.writeString(greeter, source.substring(0, source.lastIndexOf('}'))
                + "\n    public String shout(String name) {\n        return greet(name).toUpperCase();\n    }\n}\n");
        Path app = build.dir().resolve("app/src/main/java/sample/app/App.java");
        Files.writeString(app, Files.readString(app).replace("new Greeter().greet(name)", "new Greeter().shout(name)"));

        String compile = "org.apache.maven.plugins:maven-compiler-plugin:3.13.0:compile@default-compile";
        build.run("-pl", "com.example.samples:lib-core", "-am", "-Dmojoio.only=com.example.samples:lib-core", compile);
        MavenBuild.Result result = build.run("-pl", "com.example.samples:app", "-am",
                "-Dmojoio.only=com.example.samples:app", compile);
        assertFalse(result.log().contains("maven-jar-plugin:jar@default-jar @ lib-core replayed"),
                "lib-core's packaging state is beyond what compiling app needs\n" + result.log());
        assertTrue(result.log().contains("maven-compiler-plugin:3.13.0:compile@default-compile @ lib-core replayed"),
                result.log());
        assertTrue(Files.isRegularFile(build.dir().resolve("app/target/classes/sample/app/App.class")));
    }

}
