package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * mojo-io as the contract for a build system's cache and sandbox (the Nx use case): the reference build
 * system caches Maven's stages with its own hashing and storage and runs each in a fresh sandbox, using
 * only the model, state files and one project's stage at a time.
 */
class ExternalBuildSystemIT {

    @Test
    void externalBuildSystemCachesMavenStagesFromTheModelAlone() throws Exception {
        Path buildSystemCache = MavenBuild.emptyDir("external", "bs");

        // Cold: every task runs.
        MavenBuild a = MavenBuild.checkout("basic-multimodule", "external", "a");
        List<ReferenceBuildSystem.Outcome> cold = new ReferenceBuildSystem(a, buildSystemCache).build("test");
        assertTrue(cold.stream().map(ReferenceBuildSystem.Outcome::task).toList()
                .containsAll(List.of("com.example.samples:lib-core:compile", "com.example.samples:lib-core:test",
                        "com.example.samples:app:compile", "com.example.samples:app:test")), cold.toString());
        assertTrue(cold.stream().noneMatch(ReferenceBuildSystem.Outcome::hit), cold.toString());

        // Fresh checkout elsewhere: everything comes from the build system's cache, nothing runs.
        MavenBuild b = MavenBuild.checkout("basic-multimodule", "external", "b");
        ReferenceBuildSystem bs = new ReferenceBuildSystem(b, buildSystemCache);
        List<ReferenceBuildSystem.Outcome> warm = bs.build("test");
        assertTrue(warm.stream().allMatch(ReferenceBuildSystem.Outcome::hit), warm.toString());
        assertTrue(Files.isRegularFile(b.dir().resolve("lib-core/target/classes/sample/core/Greeter.class")));
        assertTrue(Files.isRegularFile(b.dir().resolve("app/target/surefire-reports/TEST-sample.app.AppTest.xml")));
        // Written by JaCoCo's agent inside the test JVM.
        assertTrue(Files.isRegularFile(b.dir().resolve("lib-core/target/jacoco.exec")), "what the agent wrote is restored");

        // Change one test: only that project's test stage runs, against restored upstream outputs and
        // replayed state (lib-core's classes, JaCoCo's argLine relocated to the sandbox).
        Path test = b.dir().resolve("app/src/test/java/sample/app/AppTest.java");
        Files.writeString(test, Files.readString(test).replace("class AppTest {", """
                class AppTest {

                    @Test
                    void greetsSomeoneElse() {
                        assertEquals("Hello, b!", App.run("b"));
                    }
                """));
        List<ReferenceBuildSystem.Outcome> incremental = bs.build("test");
        assertTrue(missed(incremental).contains("com.example.samples:app:test"), incremental.toString());
        assertTrue(missed(incremental).stream().noneMatch(t -> t.startsWith("com.example.samples:lib-core:")),
                incremental.toString());
        assertTrue(Files.readString(b.dir().resolve("app/target/surefire-reports/TEST-sample.app.AppTest.xml"))
                .contains("tests=\"3\""));
        assertTrue(Files.size(b.dir().resolve("app/target/jacoco.exec")) > 0, "agent attached via replayed state");

        // app needs lib-core's classes alone: a changed lib-core test runs lib-core's tasks again, and app's
        // compile, given lib-core's classes as they were, is a hit.
        Path libTest = b.dir().resolve("lib-core/src/test/java/sample/core/GreeterTest.java");
        Files.writeString(libTest, Files.readString(libTest).replace("class GreeterTest {", """
                class GreeterTest {

                    @Test
                    void greetsTheWorld() {
                        assertEquals("Hello, world!", new Greeter().greet("world"));
                    }
                """));
        List<ReferenceBuildSystem.Outcome> byLibTest = bs.build("test");
        assertTrue(missed(byLibTest).contains("com.example.samples:lib-core:test"), byLibTest.toString());
        assertTrue(byLibTest.contains(new ReferenceBuildSystem.Outcome("com.example.samples:app:compile", true)),
                byLibTest.toString());
    }

    /**
     * What a project needs of the projects of its reactor, however far, and why, as the model says it. b
     * depends on c in test scope; on a's test-jar, which only exists once a is packaged; through c, on d,
     * at run time; and on tools, which a plugin it runs is given, packaged. c names tools only in a
     * plugin's configuration. The project must also build stage by stage.
     */
    @Test
    void theModelSaysWhatEachProjectNeedsOfItsReactor() throws Exception {
        MavenBuild build = MavenBuild.checkout("task-ordering", "ordering", "checkout");
        JsonNode model = ModelFile.describe(build);
        JsonNode b = ModelFile.project(model, "com.example.samples:b");
        assertUpstream(b, "c", "dependency", "test", "process-classes");
        assertUpstream(b, "a", "dependency", "test", "package");
        assertUpstream(b, "d", "dependency", null, "process-classes");
        assertUpstream(b, "tools", "plugin", null, "package");
        JsonNode parent = ModelFile.upstream(b, "task-ordering");
        assertEquals("parent", parent.get("as").asText(), parent.toString());
        assertTrue(parent.get("needs").isNull(), parent.toString());
        assertUpstream(ModelFile.project(model, "com.example.samples:c"), "tools", "configuration", null, null);
        assertNull(ModelFile.upstream(ModelFile.project(model, "com.example.samples:d"), "b"));

        List<ReferenceBuildSystem.Outcome> cold = new ReferenceBuildSystem(build, MavenBuild.emptyDir("ordering", "bs"))
                .build("verify");
        assertTrue(cold.stream().noneMatch(ReferenceBuildSystem.Outcome::hit), cold.toString());
        assertTrue(Files.readString(build.dir().resolve("b/target/surefire-reports/TEST-sample.b.MainBTest.xml"))
                .contains("tests=\"1\""));
    }

    private static void assertUpstream(JsonNode project, String id, String as, String scope, String needs) {
        JsonNode u = ModelFile.upstream(project, id);
        assertTrue(u != null, id + " is upstream of " + project.get("id") + ": " + project.get("upstream"));
        assertEquals(as, u.get("as").asText(), u.toString());
        if (scope != null) {
            assertEquals(scope, u.get("scope").asText(), u.toString());
        }
        if (needs == null) {
            assertTrue(u.get("needs").isNull(), u.toString());
        } else {
            assertEquals(needs, u.get("needs").asText(), u.toString());
        }
    }

    /**
     * A project whose main jar the Shade plugin replaces gives what depends on it the shaded jar, as Maven's
     * reactor does: app needs lib's package, and compiles, stage by stage, against classes only the shaded
     * jar holds. The control: where the shaded jar is attached, the main artifact is the plain one, and app
     * needs lib's classes alone.
     */
    @Test
    void aMainJarTheShadePluginReplacesIsWhatItsDependentsCompileAgainst() throws Exception {
        MavenBuild build = MavenBuild.checkout("shaded-main", "shaded-main", "checkout");
        ReferenceBuildSystem bs = new ReferenceBuildSystem(build, MavenBuild.emptyDir("shaded-main", "bs"));
        List<ReferenceBuildSystem.Outcome> built = bs.build("verify");
        assertTrue(built.stream().anyMatch(o -> o.task().equals("com.example.frontseat:app:compile")), built.toString());
        assertEquals("package", needs(bs.model(), "app", "lib"));

        MavenBuild attached = MavenBuild.checkout("shaded-main", "shaded-main", "attached");
        Path lib = attached.dir().resolve("lib/pom.xml");
        Files.writeString(lib, Files.readString(lib).replace("<shadedArtifactAttached>false<", "<shadedArtifactAttached>true<"));
        assertEquals("process-classes", needs(ModelFile.describe(attached), "app", "lib"));
    }

    /**
     * The shaded jar replaces the main artifact by the phase its execution is bound to: bound to verify, app
     * needs lib's verify, and compiles, stage by stage, against the shaded jar. The controls: an execution
     * bound to none, and a shaded jar named otherwise than the build names it, replace nothing.
     */
    @Test
    void aMainJarIsReplacedByThePhaseTheShadeExecutionIsBoundTo() throws Exception {
        MavenBuild verify = MavenBuild.checkout("shaded-main", "shaded-phase", "verify");
        shade(verify, "<phase>package</phase>", "<phase>verify</phase>");
        ReferenceBuildSystem bs = new ReferenceBuildSystem(verify, MavenBuild.emptyDir("shaded-phase", "bs"));
        List<ReferenceBuildSystem.Outcome> built = bs.build("verify");
        assertTrue(built.stream().anyMatch(o -> o.task().equals("com.example.frontseat:app:compile")), built.toString());
        assertEquals("verify", needs(bs.model(), "app", "lib"));

        for (String[] keeps : List.of(new String[] {"<phase>package</phase>", "<phase>none</phase>"},
                new String[] {"<shadedArtifactAttached>false</shadedArtifactAttached>",
                        "<shadedArtifactAttached>false</shadedArtifactAttached><finalName>other</finalName>"})) {
            MavenBuild plain = MavenBuild.checkout("shaded-main", "shaded-phase", "plain");
            shade(plain, keeps[0], keeps[1]);
            assertEquals("process-classes", needs(ModelFile.describe(plain), "app", "lib"), keeps[1]);
        }
    }

    private static String needs(JsonNode model, String project, String upstream) {
        JsonNode u = ModelFile.upstream(ModelFile.project(model, project), upstream);
        assertTrue(u != null, project + " needs " + upstream);
        return u.get("needs").asText();
    }

    private static void shade(MavenBuild build, String from, String to) throws IOException {
        Path lib = build.dir().resolve("lib/pom.xml");
        String pom = Files.readString(lib);
        assertTrue(pom.contains(from), pom);
        Files.writeString(lib, pom.replace(from, to));
    }

    /**
     * A plugin dependency built in the same reactor (a build-tools module) is loaded as a packaged
     * artifact: the stage that runs the plugin waits for that module's package, so a changed tool runs it
     * again. A mojo after the compile still gets the project's whole test classpath.
     */
    @Test
    void reactorPluginDependenciesReachTheStagesThatLoadThem() throws Exception {
        MavenBuild build = MavenBuild.checkout("task-ordering", "plugin-deps", "checkout");
        ReferenceBuildSystem bs = new ReferenceBuildSystem(build, MavenBuild.emptyDir("plugin-deps", "bs"));
        bs.build("verify");
        assertEquals("tool v1", Files.readString(build.dir().resolve("b/target/tool-copy.txt")).trim());
        String afterCompile = Files.readString(build.dir().resolve("b/target/test-classpath-after-compile.txt"));
        assertTrue(afterCompile.contains("junit-jupiter"), "test-scope dependencies after a compile-scope mojo: " + afterCompile);

        Files.writeString(build.dir().resolve("tools/src/main/resources/tool.txt"), "tool v2\n");
        List<String> missed = missed(bs.build("verify"));
        assertTrue(missed.contains("com.example.samples:b:compile"), missed.toString());
        assertEquals("tool v2", Files.readString(build.dir().resolve("b/target/tool-copy.txt")).trim());
    }

    static List<String> missed(List<ReferenceBuildSystem.Outcome> outcomes) {
        return outcomes.stream().filter(o -> !o.hit()).map(ReferenceBuildSystem.Outcome::task).collect(Collectors.toList());
    }
}
