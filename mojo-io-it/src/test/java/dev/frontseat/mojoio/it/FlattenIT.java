package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;

/**
 * flatten-maven-plugin with updatePomFile makes the flattened POM the project's POM file, in the Maven
 * process that runs it. Built stage by stage, the mojos that package the POM, and the POM a release is
 * given, are of later processes: the POM file comes from replayed state there.
 */
class FlattenIT {

    private static final String PROJECT = "flatten-pom";
    private static final String GROUP = "com.example.samples";

    @Test
    void laterStagesPackageAndReleaseTheFlattenedPom() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "flatten", "a");
        new ReferenceBuildSystem(build, MavenBuild.emptyDir("flatten", "bs")).build("package");

        for (String module : List.of("lib", "app")) {
            String packaged = packagedPom(build, module);
            assertFalse(packaged.contains("<parent>"), packaged);
            assertFalse(packaged.contains("${revision}"), packaged);

            String id = GROUP + ":" + module;
            MavenBuild.Result released = build.run("-pl", id, "-am", "-Dmojoio.only=" + id, "-Dmojoio.from=verify",
                    "verify", "-Dmojoio.release.pom=released/" + module + ".pom");
            assertFalse(released.log().contains(":flatten ("), "flatten does not run again:\n" + released.log());
            String pom = Files.readString(build.dir().resolve("released/" + module + ".pom"));
            assertFalse(pom.contains("<parent>"), pom);
        }
        String app = packagedPom(build, "app");
        assertTrue(app.replaceAll("\\s+", "").contains("<artifactId>lib</artifactId><version>1.2.3</version>"), app);
    }

    /** The POM the jar plugin put into {@code module}'s jar. */
    private static String packagedPom(MavenBuild build, String module) throws IOException {
        try (ZipFile jar = new ZipFile(build.dir().resolve(module).resolve("target").resolve(module + "-1.2.3.jar").toFile())) {
            return new String(jar.getInputStream(jar.getEntry("META-INF/maven/" + GROUP + "/" + module + "/pom.xml"))
                    .readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
