package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * An annotation processor built in the same reactor, named in configuration with a release version (as
 * in mapstruct-examples): its version says nothing about its content. The model says the project that
 * names it needs it, so a build system's hash of the compile covers the processor's content.
 */
class ReactorProcessorIT {

    @Test
    void aChangedReactorProcessorReachesTheStage() throws Exception {
        MavenBuild build = MavenBuild.checkout("reactor-processor", "reactor-processor", "checkout");
        JsonNode processor = ModelFile.upstream(ModelFile.project(ModelFile.describe(build), "app"), "processor");
        assertTrue(processor != null, "the processor is upstream of app");
        // A dependency of app, which the compiler's configuration names besides: all of it is needed.
        assertTrue(processor.get("needs").isNull(), processor.toString());

        Path cache = MavenBuild.emptyDir("reactor-processor", "bs");
        ReferenceBuildSystem bs = new ReferenceBuildSystem(build, cache);
        bs.build("package");
        Path info = build.dir().resolve("app/target/generated-sources/annotations/sample/app/Info.java");
        assertTrue(Files.readString(info).contains("processor v1"));

        Path source = build.dir().resolve("processor/src/main/java/sample/processor/InfoProcessor.java");
        Files.writeString(source, Files.readString(source).replace("processor v1", "processor v2"));
        List<String> missed = ExternalBuildSystemIT.missed(bs.build("package"));
        assertTrue(missed.contains("com.example.samples:app:compile"), missed.toString());
        assertTrue(Files.readString(info).contains("processor v2"), Files.readString(info));
    }
}
