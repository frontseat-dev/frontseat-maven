package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * A reactor Eclipse Tycho builds is fetched whole, as Tycho itself mirrors its target platform, and built
 * where nothing can be downloaded; what the mirror cannot hold is refused by name.
 */
class TychoIT {

    private static final String PROJECT = "tycho-mirror";

    @Test
    void theGraphKeepsAnOsgiTestWhenTychoOverridesSkip() throws Exception {
        assumeFalse(MavenBuild.daemon());
        MavenBuild build = MavenBuild.checkout(PROJECT, "tycho-skip", "reactor");
        Path pom = build.dir().resolve("hello.tests/pom.xml");
        String configured = Files.readString(pom).replace("</project>", """
                <build><plugins><plugin>
                  <groupId>org.eclipse.tycho</groupId><artifactId>tycho-surefire-plugin</artifactId>
                  <configuration><skip>true</skip><skipTests>false</skipTests></configuration>
                </plugin></plugins></build></project>""");
        Files.writeString(pom, configured);
        var test = TaskGraph.execution(TaskGraph.project(TaskGraph.export(build, "verify"), "hello.tests"), "test");
        assertTrue(!test.required("skip").asBoolean(), test.toString());
        Files.writeString(pom, configured.replace("<skipTests>false", "<skipTests>true"));
        test = TaskGraph.execution(TaskGraph.project(TaskGraph.export(build, "verify"), "hello.tests"), "test");
        assertTrue(test.required("skip").asBoolean(), test.toString());
    }

    /**
     * A reactor of a target definition, a bundle, a test plug-in tycho-surefire runs in OSGi, a feature and
     * an update site, fetched once online, is built offline from what the fetch left: its test runs in the
     * runtime the mirror fetched, and its site is assembled.
     */
    @Test
    void aTychoReactorFetchedOnlineIsBuiltOffline() throws Exception {
        assumeFalse(MavenBuild.daemon(), "mvnd refuses a fetch of Tycho's: see aTychoReactorIsRefusedInMvndsDaemon");
        MavenBuild online = MavenBuild.checkout(PROJECT, "tycho", "online");
        Path repository = online.emptyRepository();
        online.run("verify", "-Dmojoio.resolve=true", "-Dmojoio.graph.output=graph.json",
                "-Dmaven.repo.local=" + repository);

        MavenBuild offline = MavenBuild.checkout(PROJECT, "tycho", "offline");
        MavenBuild.Result built = offline.run("-o", "verify", "-Dmojoio.testReport=tests.json", "-Declipse.p2.mirrors=false",
                "-Dmaven.repo.local=" + repository);
        assertTrue(built.log().contains("Tests run: 1, Failures: 0"), built.log());
        var report = Files.readString(offline.dir().resolve("tests.json"));
        assertTrue(report.contains("\"executed\": 1") && report.contains("\"complete\": true"), report);
        assertTrue(Files.isDirectory(offline.dir().resolve("hello.site/target/repository/plugins")), built.log());
    }

    /**
     * A unit of the target definition at no one version is refused by name, before anything is mirrored.
     * The control: the same reactor, its units pinned, is fetched ({@link #aTychoReactorFetchedOnlineIsBuiltOffline}).
     */
    @Test
    void aTargetUnitAtNoOneVersionIsRefusedByName() throws Exception {
        assumeFalse(MavenBuild.daemon(), "mvnd refuses a fetch of Tycho's: see aTychoReactorIsRefusedInMvndsDaemon");
        MavenBuild build = MavenBuild.checkout(PROJECT, "tycho", "unpinned");
        Path target = build.dir().resolve("platform/platform.target");
        Files.writeString(target, Files.readString(target)
                .replace("id=\"org.eclipse.equinox.common\" version=\"3.19.200.v20241004-0654\"",
                        "id=\"org.eclipse.equinox.common\" version=\"0.0.0\""));
        refused(build, "unpinned-target-unit");
    }

    /**
     * Tests tycho-surefire runs, in a reactor whose target platform is no eclipse-target-definition's, are
     * refused by name: the mirror fetches the runtime they run in only for one. The control: the same
     * reactor with its target definition ({@link #aTychoReactorFetchedOnlineIsBuiltOffline}).
     */
    @Test
    void testsInAReactorOfNoTargetDefinitionAreRefusedByName() throws Exception {
        assumeFalse(MavenBuild.daemon(), "mvnd refuses a fetch of Tycho's: see aTychoReactorIsRefusedInMvndsDaemon");
        MavenBuild build = MavenBuild.checkout(PROJECT, "tycho", "no-definition");
        Path pom = build.dir().resolve("pom.xml");
        Files.writeString(pom, Files.readString(pom)
                .replace("<module>platform</module>", "")
                .replaceAll("(?s)<artifact>.*?</artifact>",
                        "<file>\\${maven.multiModuleProjectDirectory}/platform/platform.target</file>"));
        refused(build, "tests-without-target-definition");
    }

    /**
     * In mvnd's daemon, whose p2 agent outlives a build, a fetch of a reactor Tycho builds is refused by
     * name. The control: mvnd fetches a reactor Tycho does not build ({@link EvaluationIT}).
     */
    @Test
    void aTychoReactorIsRefusedInMvndsDaemon() {
        assumeTrue(MavenBuild.daemon(), "only mvnd's daemon outlives its build");
        refused(MavenBuild.checkout(PROJECT, "tycho", "mvnd"), "tycho-mvnd");
    }

    private static void refused(MavenBuild build, String reason) {
        MavenBuild.Result result = build.runAllowingFailure("verify", "-Dmojoio.resolve=true",
                "-Dmojoio.graph.output=graph.json", "-Dmaven.repo.local=" + build.emptyRepository());
        assertNotEquals(0, result.exitCode(), result.log());
        assertTrue(result.log().contains("[mojo-io] REFUSED " + reason + ":"), result.log());
    }

}
