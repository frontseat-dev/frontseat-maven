package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * What a build system that releases is given of the project it releases: a project it does not release
 * refused by name in a release ({@code mojoio.release.unserved}), the main artifact by a name of its own
 * ({@code mojoio.release.artifact}) and the POM a repository is given beside it, its CI-friendly version
 * said as Maven built it ({@code mojoio.release.pom}).
 */
class ReleaseFilesIT {

    /** A release of what the build system says it does not release is refused by name before anything runs. */
    @Test
    void aReleaseOfAProjectTheBuildSystemDoesNotReleaseIsRefusedByName() {
        MavenBuild build = MavenBuild.checkout("basic-multimodule", "release-files", "unserved");
        MavenBuild.Result refused = build.runAllowingFailure("package", "-DskipTests",
                "-Dmojoio.release.version=1.0.0-SNAPSHOT", "-Dmojoio.release.unserved=com.example.samples:basic-multimodule");
        assertNotEquals(0, refused.exitCode(), refused.log());
        assertTrue(refused.log().contains("[mojo-io] REFUSED release-not-served: the project "
                + "com.example.samples:basic-multimodule would be released at 1.0.0-SNAPSHOT"), refused.log());
        assertFalse(build.dir().resolve("lib-core/target/classes").toFile().exists(), refused.log());
    }

    /** The control: a build that is no release is refused nothing. */
    @Test
    void aBuildThatIsNoReleaseIsRefusedNothingItDoesNotRelease() {
        MavenBuild build = MavenBuild.checkout("basic-multimodule", "release-files", "unserved-control");
        MavenBuild.Result built = build.run("package", "-DskipTests",
                "-Dmojoio.release.version=0.0.0-dev", "-Dmojoio.release.unserved=com.example.samples:basic-multimodule");
        assertFalse(built.log().contains("[mojo-io] REFUSED"), built.log());
    }

    /**
     * A project versioned by {@code ${revision}}, built at the release's version, is given its main artifact
     * by the name asked for, and its POM with the version it was built at.
     */
    @Test
    void aCiFriendlyProjectIsGivenItsArtifactAndItsPomAtTheVersionItWasBuiltAt() throws IOException {
        MavenBuild build = MavenBuild.checkout("ci-friendly", "release-files", "ci-friendly");
        build.run("package", "-Drevision=2.0.0", "-Dmojoio.only=com.example.samples:ci-friendly",
                "-Dmojoio.release.version=2.0.0", "-Dmojoio.release.artifact=released/ci-friendly.jar",
                "-Dmojoio.release.pom=released/ci-friendly.pom");
        Path jar = build.dir().resolve("released/ci-friendly.jar");
        assertArrayEquals(Files.readAllBytes(build.dir().resolve("target/ci-friendly-2.0.0.jar")), Files.readAllBytes(jar));
        String pom = Files.readString(build.dir().resolve("released/ci-friendly.pom"));
        assertTrue(pom.contains("<version>2.0.0</version>"), pom);
        assertFalse(pom.contains("${revision}"), pom);
        assertTrue(pom.contains("<revision>2.0.0</revision>"), pom);
    }

    /** The control: a POM whose versions are written plainly is written as it says them. */
    @Test
    void aPomWrittenPlainlyIsGivenAsItSaysItsVersions() throws IOException {
        MavenBuild build = MavenBuild.checkout("basic-multimodule", "release-files", "plain");
        build.run("package", "-DskipTests", "-pl", "lib-core", "-am", "-Dmojoio.only=com.example.samples:lib-core",
                "-Dmojoio.release.pom=released/lib-core.pom", "-Dmojoio.release.artifact=released/lib-core.jar");
        String pom = Files.readString(build.dir().resolve("released/lib-core.pom"));
        assertTrue(pom.contains("<version>1.0.0-SNAPSHOT</version>"), pom);
        assertEquals(1, pom.split("<version>1.0.0-SNAPSHOT</version>", -1).length - 1, pom);
        assertTrue(Files.isRegularFile(build.dir().resolve("released/lib-core.jar")));
    }

    /** What a release is given is of one project, which mojoio.only names: otherwise it is refused by name. */
    @Test
    void whatAReleaseIsGivenOfNoOneProjectIsRefusedByName() {
        MavenBuild build = MavenBuild.checkout("basic-multimodule", "release-files", "no-one");
        MavenBuild.Result refused = build.runAllowingFailure("package", "-DskipTests",
                "-Dmojoio.release.artifact=released/any.jar");
        assertNotEquals(0, refused.exitCode(), refused.log());
        assertTrue(refused.log().contains("[mojo-io] REFUSED release-artifact"), refused.log());
    }

    /**
     * A POM in an encoding other than UTF-8 is read and written in the one it says: what it says in it is
     * kept.
     */
    @Test
    void aPomInAnotherEncodingIsWrittenInTheOneItSays() throws IOException {
        MavenBuild build = MavenBuild.checkout("ci-friendly", "release-files", "latin");
        Path pom = build.dir().resolve("pom.xml");
        String written = Files.readString(pom).replace("encoding=\"UTF-8\"", "encoding=\"ISO-8859-1\"")
                .replace("<properties>", "<developers><developer><name>Zo\u00eb</name></developer></developers>\n  <properties>");
        Files.write(pom, written.getBytes(StandardCharsets.ISO_8859_1));
        build.run("package", "-Drevision=2.0.0", "-Dmojoio.only=com.example.samples:ci-friendly",
                "-Dmojoio.release.version=2.0.0", "-Dmojoio.release.pom=released/ci-friendly.pom");
        byte[] released = Files.readAllBytes(build.dir().resolve("released/ci-friendly.pom"));
        String said = new String(released, StandardCharsets.ISO_8859_1);
        assertTrue(said.contains("encoding=\"ISO-8859-1\""), said);
        assertTrue(said.contains("<name>Zo\u00eb</name>"), said);
    }

    /**
     * A CI-friendly property a profile of the POM defines is said as the build was told it there too, and
     * one the POM uses and defines nowhere is said in its properties.
     */
    @Test
    void aCiFriendlyPropertyIsSaidAsToldWhereverThePomDefinesOrUsesIt() throws IOException {
        MavenBuild build = MavenBuild.checkout("ci-friendly", "release-files", "profile");
        Path pom = build.dir().resolve("pom.xml");
        Files.writeString(pom, Files.readString(pom).replace("<revision>0.1.0</revision>", "")
                .replace("</properties>", "</properties>\n  <profiles><profile><id>versioned</id>"
                        + "<activation><activeByDefault>true</activeByDefault></activation>"
                        + "<properties><revision>0.1.0</revision></properties></profile>"
                        + "<profile><id>dev</id><properties><revision>0.1.0</revision></properties></profile>"
                        + "</profiles>"));
        build.run("package", "-Drevision=2.0.0", "-Dmojoio.only=com.example.samples:ci-friendly",
                "-Dmojoio.release.version=2.0.0", "-Dmojoio.release.pom=released/ci-friendly.pom");
        String said = Files.readString(build.dir().resolve("released/ci-friendly.pom"));
        assertFalse(said.contains("0.1.0"), said);
        // Its own properties too, as the build had it whatever profile is active, and each profile's.
        assertEquals(3, said.split("<revision>2.0.0</revision>", -1).length - 1, said);

        MavenBuild undefined = MavenBuild.checkout("ci-friendly", "release-files", "undefined");
        Path bare = undefined.dir().resolve("pom.xml");
        Files.writeString(bare, Files.readString(bare).replace("<revision>0.1.0</revision>", "")
                .replace("<artifactId>ci-friendly</artifactId>", "<artifactId>ci-friendly</artifactId>\n  <description>${revision}</description>"));
        undefined.run("package", "-Drevision=2.0.0", "-Dmojoio.only=com.example.samples:ci-friendly",
                "-Dmojoio.release.version=2.0.0", "-Dmojoio.release.pom=released/ci-friendly.pom");
        String told = Files.readString(undefined.dir().resolve("released/ci-friendly.pom"));
        assertTrue(told.contains("<revision>2.0.0</revision>"), told);
    }

    /**
     * A POM asked for alone is written alone: what a build system ships of a project of no main artifact
     * it can say, which it refuses in a release, and every other build packages.
     */
    @Test
    void aPomAskedForAloneIsWrittenAlone() throws IOException {
        MavenBuild build = MavenBuild.checkout("ci-friendly", "release-files", "pom-alone");
        build.run("package", "-Dmojoio.only=com.example.samples:ci-friendly",
                "-Dmojoio.release.version=0.0.0-dev", "-Dmojoio.release.unserved=com.example.samples:ci-friendly",
                "-Dmojoio.release.pom=released/ci-friendly.pom");
        assertTrue(Files.isRegularFile(build.dir().resolve("released/ci-friendly.pom")));
        try (var listed = Files.list(build.dir().resolve("released"))) {
            assertEquals(1, listed.count());
        }
    }

    /**
     * A POM project's POM is written alone by a build of its validate phase, where a build system ships it, in
     * a release it refuses, and every other build packages it.
     */
    @Test
    void aPomProjectsPomIsWrittenByItsValidatePhase() throws IOException {
        MavenBuild build = MavenBuild.checkout("basic-multimodule", "release-files", "pom-project");
        build.run("validate", "-N", "-Dmojoio.only=com.example.samples:basic-multimodule",
                "-Dmojoio.release.version=0.0.0-dev",
                "-Dmojoio.release.unserved=com.example.samples:basic-multimodule",
                "-Dmojoio.release.pom=released/basic-multimodule.pom");
        String pom = Files.readString(build.dir().resolve("released/basic-multimodule.pom"));
        assertTrue(pom.contains("<packaging>pom</packaging>"), pom);
    }
}
