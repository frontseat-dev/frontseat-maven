package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;

/**
 * flatten-maven-plugin with updatePomFile makes the flattened POM the project's POM file and its original
 * model. In a later run, of the project or of one built on it, both come from replayed state, as the jars it
 * attached do.
 */
class FlattenIT {

    private static final String PROJECT = "flatten-pom";
    private static final String GROUP = "com.example.flatten";
    private static final String PARENT = GROUP + ":flatten-pom";
    private static final String LIB = GROUP + ":lib";
    private static final String APP = GROUP + ":app";
    private static final String TESTS = "-Dmojoio.omit=org.apache.maven.plugins:maven-surefire-plugin:test";
    private static final String JARS = "-Dmojoio.omit=org.apache.maven.plugins:maven-jar-plugin:jar";

    /**
     * A project as two tasks: its package without its tests, then its tests from the test phase without
     * what the package made, each on what the tasks before it left. The tests run on the classes replayed;
     * and a run from install installs the flattened POM and the attached jar, neither made again.
     */
    @Test
    void aProjectPackagedWithoutItsTestsIsTestedAndInstalledByLaterRuns() throws Exception {
        MavenBuild parent = MavenBuild.checkout(PROJECT, "flatten-tasks", "parent");
        parent.run("-pl", PARENT, "-am", "-Dmojoio.only=" + PARENT, "package");

        MavenBuild lib = restored("flatten-tasks", "lib", parent, "");
        MavenBuild.Result packaged = lib.run("-pl", LIB + "," + PARENT, "-am", "-Dmojoio.only=" + LIB, TESTS, "package");
        assertFalse(Files.exists(lib.dir().resolve("lib/target/surefire-reports")), packaged.log());

        MavenBuild tests = restored("flatten-tasks", "lib-tests", lib, "", "lib");
        MavenBuild.Result tested = tests.run("-pl", LIB + "," + PARENT, "-am", "-Dmojoio.only=" + LIB,
                "-Dmojoio.from=test", JARS, "verify");
        assertTrue(tested.log().contains("Tests run: 1, Failures: 0"), tested.log());
        assertFalse(ran(tested, "compile") || ran(tested, "flatten") || ran(tested, "jar"), tested.log());

        MavenBuild install = restored("flatten-tasks", "lib-install", lib, "", "lib");
        Path repository = install.emptyRepository();
        MavenBuild.Result installed = install.run("-pl", LIB + "," + PARENT, "-am", "-Dmojoio.only=" + LIB,
                "-Dmojoio.from=install", "install", "-Dmaven.repo.local=" + repository,
                "-Dmaven.repo.local.tail=" + System.getProperty("mojoio.it.localRepo"));
        assertFalse(ran(installed, "flatten") || ran(installed, "jar"), installed.log());
        assertTrue(Files.isRegularFile(repository.resolve("com/example/flatten/lib/1.2.3/lib-1.2.3-client.jar")),
                installed.log());
        // Maven 3 installs the POM file as the POM, Maven 4 beside the consumer POM it makes.
        assertTrue(installed.log().contains("/lib/.flattened-pom.xml to "), installed.log());
    }

    /**
     * The project built on it, in a run of its own on what the other left packaged: it compiles against
     * the jar the other attached, and is given the flattened POM as the POM of the other.
     */
    @Test
    void aProjectBuiltOnItIsGivenItsAttachedJarAndItsFlattenedPom() throws Exception {
        MavenBuild app = restored("flatten-downstream", "app", upstream("flatten-downstream"), "", "lib");
        MavenBuild.Result built = app.run("-pl", APP + "," + LIB + "," + PARENT, "-am", "-Dmojoio.only=" + APP, TESTS,
                "package");
        assertFalse(built.log().contains(") @ lib ---"), "lib runs nothing:\n" + built.log());
        assertTrue(Files.isRegularFile(app.dir().resolve("app/target/classes/sample/app/App.class")), built.log());
        assertFlattened(Files.readString(app.dir().resolve("app/target/upstream/lib-1.2.3.pom")));
    }

    /**
     * A project as its compile and, in a later run from the phase after it, its package. The jar is given
     * the flattened POM to carry, and the dependency-reduced POM shade writes is written from the flattened
     * original model: flatten does not run again.
     */
    @Test
    void aProjectCompiledIsPackagedByALaterRunWithTheFlattenedPom() throws Exception {
        MavenBuild compile = restored("flatten-stages", "compile", upstream("flatten-stages"), "", "lib");
        compile.run("-pl", APP + "," + LIB + "," + PARENT, "-am", "-Dmojoio.only=" + APP, "process-classes");

        MavenBuild pack = restored("flatten-stages", "package", compile, "", "lib", "app");
        MavenBuild.Result packaged = pack.run("-pl", APP + "," + LIB + "," + PARENT, "-am", "-Dmojoio.only=" + APP,
                "-Dmojoio.from=generate-test-sources", TESTS, "package");
        assertFalse(ran(packaged, "flatten") || ran(packaged, "compile"), packaged.log());
        try (ZipFile jar = new ZipFile(pack.dir().resolve("app/target/app-1.2.3.jar").toFile())) {
            assertFlattened(new String(jar.getInputStream(jar.getEntry("META-INF/maven/" + GROUP + "/app/pom.xml"))
                    .readAllBytes(), StandardCharsets.UTF_8));
        }
        assertFlattened(Files.readString(pack.dir().resolve("app/dependency-reduced-pom.xml")));
    }

    /** A checkout where the parent and lib are packaged. */
    private static MavenBuild upstream(String test) {
        MavenBuild build = MavenBuild.checkout(PROJECT, test, "upstream");
        build.run("-pl", LIB, "-am", "-Dmojoio.only=" + PARENT + "," + LIB, "package");
        return build;
    }

    /**
     * A checkout with what the tasks before left of {@code modules} in {@code from}: each build directory,
     * and the POM flatten wrote beside pom.xml.
     */
    private static MavenBuild restored(String test, String checkout, MavenBuild from, String... modules)
            throws IOException {
        MavenBuild build = MavenBuild.checkout(PROJECT, test, checkout);
        build.copyTargetsFrom(from, modules);
        for (String module : modules) {
            Files.copy(from.dir().resolve(module).resolve(".flattened-pom.xml"),
                    build.dir().resolve(module).resolve(".flattened-pom.xml"));
        }
        return build;
    }

    /** Whether {@code goal} ran in the build, of any plugin and project. */
    private static boolean ran(MavenBuild.Result result, String goal) {
        return result.log().contains(":" + goal + " (");
    }

    private static void assertFlattened(String pom) {
        assertFalse(pom.contains("<parent>"), pom);
        assertFalse(pom.contains("${revision}"), pom);
        assertTrue(pom.contains("<version>1.2.3</version>"), pom);
    }
}
