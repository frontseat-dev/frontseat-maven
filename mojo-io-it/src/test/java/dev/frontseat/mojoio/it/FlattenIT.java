package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;

/**
 * flatten-maven-plugin with updatePomFile makes the flattened POM the project's POM file, in the Maven
 * process that runs it. Built task by task, the mojos that package and publish the POM run in other
 * processes: the POM file comes from replayed state there, and what they package and publish is what one
 * Maven build does.
 */
class FlattenIT {

    private static final String PROJECT = "flatten-pom";
    private static final String GROUP = "com.example.samples";

    @Test
    void laterTasksPackageAndPublishTheFlattenedPom() throws Exception {
        Path cache = MavenBuild.emptyDir("flatten", "bs");
        MavenBuild a = MavenBuild.checkout(PROJECT, "flatten", "a");
        JsonNode flatten = TaskGraph.execution(TaskGraph.project(TaskGraph.export(a, "package"), "lib"), "flatten");
        assertTrue(flatten.get("cacheable").asBoolean(), flatten.toString());
        assertEquals(List.of("{projectRoot}/.flattened-pom.xml"), outputPaths(flatten));

        List<ReferenceBuildSystem.Outcome> cold = new ReferenceBuildSystem(a, cache, "stage").build("package");
        assertTrue(cold.stream().noneMatch(ReferenceBuildSystem.Outcome::hit), cold.toString());

        // A fresh checkout: the flattened POMs and the state that names them come from the cache.
        MavenBuild b = MavenBuild.checkout(PROJECT, "flatten", "b");
        List<ReferenceBuildSystem.Outcome> warm = new ReferenceBuildSystem(b, cache, "stage").build("package");
        assertTrue(warm.stream().allMatch(ReferenceBuildSystem.Outcome::hit), warm.toString());
        assertTrue(Files.isRegularFile(b.dir().resolve("lib/.flattened-pom.xml")), "the flattened POM is an output");

        // A release: a goal bound to no phase, run later for one project at a time. No mojo runs before it.
        Path released = b.emptyRepository();
        for (String module : List.of("lib", "app")) {
            MavenBuild.Result deploy = b.run("-pl", GROUP + ":" + module, "-am", "-Dmojoio.only=" + GROUP + ":" + module,
                    "deploy:deploy", to(released));
            assertFalse(deploy.log().contains(":flatten ("), "flatten does not run again:\n" + deploy.log());
        }

        // The control: one Maven build of the whole reactor.
        MavenBuild control = MavenBuild.checkout(PROJECT, "flatten", "control");
        Path expected = control.emptyRepository();
        control.run("package", "deploy:deploy", "-Dmojoio.enabled=false", to(expected));

        for (String module : List.of("lib", "app")) {
            // The jar holds the project's POM file as its packaging saw it: a task after the one that flattened.
            String packaged = packagedPom(b, module);
            assertFalse(packaged.contains("<parent>"), packaged);
            assertFalse(packaged.contains("${revision}"), packaged);
            assertEquals(packagedPom(control, module), packaged, module);
            // Maven 3 deploys the project's POM file, Maven 4 the consumer POM it makes of pom.xml.
            assertEquals(deployedPom(expected, module), deployedPom(released, module), module);
        }
        String app = packagedPom(b, "app");
        assertTrue(app.replaceAll("\\s+", "").contains("<artifactId>lib</artifactId><version>1.2.3</version>"), app);
    }

    private static List<String> outputPaths(JsonNode execution) {
        List<String> paths = new ArrayList<>();
        execution.get("outputs").forEach(o -> paths.add(o.get("path").asText()));
        return paths;
    }

    private static String to(Path repository) {
        return "-DaltDeploymentRepository=it::" + repository.toUri();
    }

    /** The POM of {@code module} as it was deployed to {@code repository}. */
    private static String deployedPom(Path repository, String module) throws IOException {
        return Files.readString(repository.resolve(GROUP.replace('.', '/')).resolve(module).resolve("1.2.3")
                .resolve(module + "-1.2.3.pom"));
    }

    /** The POM the jar plugin put into {@code module}'s jar. */
    private static String packagedPom(MavenBuild build, String module) throws IOException {
        try (ZipFile jar = new ZipFile(build.dir().resolve(module).resolve("target").resolve(module + "-1.2.3.jar").toFile())) {
            return new String(jar.getInputStream(jar.getEntry("META-INF/maven/" + GROUP + "/" + module + "/pom.xml"))
                    .readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
