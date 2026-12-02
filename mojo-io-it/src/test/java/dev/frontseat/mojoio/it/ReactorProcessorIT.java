package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * An annotation processor built in the same reactor, named in configuration with a release version (as
 * in mapstruct-examples): its version says nothing about its content. The graph makes the compile wait
 * for the processor's tasks, so a build system's hash of the compile covers the processor's content.
 */
class ReactorProcessorIT {

    @Test
    void aChangedReactorProcessorReachesTheTask() throws Exception {
        MavenBuild build = MavenBuild.checkout("reactor-processor", "reactor-processor", "checkout");
        JsonNode app = TaskGraph.project(TaskGraph.export(build, "package"), "app");
        assertTrue(TaskGraph.execution(app, "compile").get("cacheable").asBoolean(), app.toString());
        assertTrue(TaskGraph.texts(TaskGraph.task(app, "compile").get("dependsOn")).stream()
                .anyMatch(d -> d.startsWith("com.example.samples:processor:")), app.toString());

        Path cache = MavenBuild.emptyDir("reactor-processor", "bs");
        ReferenceBuildSystem bs = new ReferenceBuildSystem(build, cache, "stage");
        bs.build("package");
        Path info = build.dir().resolve("app/target/generated-sources/annotations/sample/app/Info.java");
        assertTrue(Files.readString(info).contains("processor v1"));

        Path processor = build.dir().resolve("processor/src/main/java/sample/processor/InfoProcessor.java");
        Files.writeString(processor, Files.readString(processor).replace("processor v1", "processor v2"));
        List<String> missed = bs.build("package").stream().filter(o -> !o.hit())
                .map(ReferenceBuildSystem.Outcome::task).collect(Collectors.toList());
        assertTrue(missed.contains("com.example.samples:app:compile"), missed.toString());
        assertTrue(Files.readString(info).contains("processor v2"), Files.readString(info));
    }

    /**
     * A plugin's configuration that names a project of the reactor at another version names a released
     * artifact, as japicmp's baseline does: its version counts in the fingerprint, so another baseline
     * is another fingerprint. The control: the same baseline exported again is the same fingerprint.
     */
    @Test
    void aReactorProjectNamedAtAnotherVersionCountsByThatVersion() throws Exception {
        MavenBuild build = MavenBuild.checkout("reactor-processor", "baseline", "checkout");
        Path declarations = Files.createDirectories(build.dir().resolve(".mvn/plugin-io"));
        Files.copy(Path.of(System.getProperty("mojoio.it.projects")).resolve("../../../../examples/plugin-io/common-plugins.xml")
                .normalize(), declarations.resolve("common-plugins.xml"));
        Path pom = build.dir().resolve("app/pom.xml");
        String plain = Files.readString(pom);
        JsonNode at = baseline(build, pom, plain, "0.9.0");
        JsonNode cmp = TaskGraph.execution(at, "cmp");
        assertTrue(cmp.get("cacheable").asBoolean(), cmp.toString());
        assertEquals(cmp.get("fingerprint"), TaskGraph.execution(baseline(build, pom, plain, "0.9.0"), "cmp").get("fingerprint"),
                "stable across exports");
        assertNotEquals(cmp.get("fingerprint"), TaskGraph.execution(baseline(build, pom, plain, "0.8.0"), "cmp").get("fingerprint"),
                "another baseline");
    }

    /** app with japicmp comparing it against the processor at {@code version}, as its graph says it. */
    private static JsonNode baseline(MavenBuild build, Path pom, String plain, String version) throws Exception {
        Files.writeString(pom, plain.replace("    <plugins>\n", """
                    <plugins>
                      <plugin>
                        <groupId>com.github.siom79.japicmp</groupId>
                        <artifactId>japicmp-maven-plugin</artifactId>
                        <version>0.26.2</version>
                        <configuration>
                          <oldVersion>
                            <dependency>
                              <groupId>com.example.samples</groupId>
                              <artifactId>processor</artifactId>
                              <version>%s</version>
                            </dependency>
                          </oldVersion>
                        </configuration>
                        <executions>
                          <execution>
                            <phase>verify</phase>
                            <goals>
                              <goal>cmp</goal>
                            </goals>
                          </execution>
                        </executions>
                      </plugin>
                """.formatted(version)));
        return TaskGraph.project(TaskGraph.export(build, "verify"), "app");
    }
}
