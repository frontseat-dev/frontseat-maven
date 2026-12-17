package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * The compiler with annotationProcessorPaths: a fetch resolves each processor at the version the compiler
 * would take, evaluated as the compiler's configuration is, and refuses one that can change under the
 * same version (a SNAPSHOT) by name.
 */
class AnnotationProcessorsIT {

    private static final String PROJECT = "annotation-processors";

    private static JsonNode fetched(MavenBuild build, String... flags) {
        String[] args = new String[flags.length + 3];
        args[0] = "-Dmojoio.resolve=build";
        args[1] = "-Dmaven.repo.local=" + build.emptyRepository();
        args[2] = "validate";
        System.arraycopy(flags, 0, args, 3, flags.length);
        return ModelFile.project(ModelFile.describe(build, args), PROJECT);
    }

    @Test
    void processorPathsAreFetchedAtTheirVersion() {
        MavenBuild build = MavenBuild.checkout(PROJECT, "processors", "checkout");
        assertEquals("annotation-processor",
                ModelFile.resolved(fetched(build), "org.projectlombok:lombok:jar:1.18.30").get("for").asText());
        assertEquals("annotation-processor", ModelFile.resolved(fetched(build, "-Dlombok.version=1.18.34"),
                "org.projectlombok:lombok:jar:1.18.34").get("for").asText(), "another processor version");

        MavenBuild.Result snapshot = build.runAllowingFailure("-b", "mojoio-describe", "-Dmojoio.describe=model.json",
                "-Dmojoio.resolve=build", "-Dmaven.repo.local=" + build.emptyRepository(),
                "-Dlombok.version=1.18.99-SNAPSHOT", "validate");
        assertNotEquals(0, snapshot.exitCode(), snapshot.log());
        assertTrue(snapshot.log().contains("[mojo-io] REFUSED snapshot: org.projectlombok:lombok:1.18.99-SNAPSHOT"),
                snapshot.log());
    }

    /** No version in the path: the compiler takes it from dependency management, and so does the fetch. */
    @Test
    void managedProcessorVersionsAreFetched() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "processors-managed", "checkout");
        Path pom = build.dir().resolve("pom.xml");
        Files.writeString(pom, Files.readString(pom)
                .replace("<version>${lombok.version}</version>\n            </path>", "</path>")
                .replace("<annotationProcessorPaths>", "<annotationProcessorPathsUseDepMgmt>true</annotationProcessorPathsUseDepMgmt>\n          <annotationProcessorPaths>")
                .replace("  <dependencies>", """
                  <dependencyManagement>
                    <dependencies>
                      <dependency>
                        <groupId>org.projectlombok</groupId>
                        <artifactId>lombok</artifactId>
                        <version>${lombok.version}</version>
                      </dependency>
                    </dependencies>
                  </dependencyManagement>

                  <dependencies>"""));
        assertEquals("annotation-processor", ModelFile.resolved(fetched(build, "-Dlombok.version=1.18.34"),
                "org.projectlombok:lombok:jar:1.18.34").get("for").asText(), "the managed processor version");
    }
}
