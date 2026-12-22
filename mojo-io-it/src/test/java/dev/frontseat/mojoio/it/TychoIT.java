package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A reactor Eclipse Tycho builds is fetched whole, as Tycho itself mirrors its target platform, and built
 * where nothing can be downloaded; what the mirror cannot hold is refused by name.
 */
class TychoIT {

    private static final String PROJECT = "tycho-mirror";

    private static Path fetched;

    /** The repository a fetch of the reactor left, fetched once for the tests that build from it offline. */
    private static synchronized Path fetched() {
        if (fetched == null) {
            MavenBuild online = MavenBuild.checkout(PROJECT, "tycho", "online");
            Path repository = online.emptyRepository();
            online.run("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build", "-Dmojoio.describe=model.json",
                    "-Dmaven.repo.local=" + repository);
            fetched = repository;
        }
        return fetched;
    }

    /**
     * A reactor of a target definition, a bundle, a test plug-in tycho-surefire runs in OSGi, a feature and
     * an update site, fetched once online, is built offline from what the fetch left: its test runs in the
     * runtime the mirror fetched, and its site is assembled.
     */
    @Test
    void aTychoReactorFetchedOnlineIsBuiltOffline() throws Exception {
        assumeFalse(MavenBuild.daemon(), "mvnd refuses a fetch of Tycho's: see aTychoReactorIsRefusedInMvndsDaemon");
        Path repository = fetched();

        MavenBuild offline = MavenBuild.checkout(PROJECT, "tycho", "offline");
        MavenBuild.Result built = offline.run("-o", "verify", "-Dmojoio.testReport=tests.json", "-Declipse.p2.mirrors=false",
                "-Dmaven.repo.local=" + repository);
        assertTrue(built.log().contains("Tests run: 1, Failures: 0"), built.log());
        var report = Files.readString(offline.dir().resolve("tests.json"));
        assertTrue(report.contains("\"executed\": 1") && report.contains("\"complete\": true"), report);
        assertTrue(Files.isDirectory(offline.dir().resolve("hello.site/target/repository/plugins")), built.log());
    }

    /**
     * The same reactor built project by project, each in a run of its own over what the runs before it left
     * ({@code mojoio.only}): the state of the bundle is replayed for the test plug-in, the feature and the
     * site built on it. What Tycho keeps of a project in its context is no text, is not recorded, and leaves
     * the state that is recorded replayable.
     *
     * <p>The aggregator is not named among the projects of a run: {@code -am} takes it as their parent, and
     * Maven 4 takes with an aggregator named every module of it, the site among them, which Tycho resolves
     * before the feature it is made of is built.
     */
    @Test
    void aTychoReactorIsBuiltProjectByProjectOffline() throws Exception {
        assumeFalse(MavenBuild.daemon(), "mvnd refuses a fetch of Tycho's: see aTychoReactorIsRefusedInMvndsDaemon");
        String[] offline = {"-o", "-Declipse.p2.mirrors=false", "-Dmaven.repo.local=" + fetched()};
        MavenBuild build = MavenBuild.checkout(PROJECT, "tycho", "tasks");
        JsonNode model = ModelFile.describe(build, offline);
        String aggregator = "com.example.mirror:parent";
        StringBuilder log = new StringBuilder();
        for (JsonNode project : model.get("projects")) {
            String id = project.get("id").asText();
            if (id.equals(aggregator)) {
                continue;
            }
            List<String> selected = new ArrayList<>(List.of(id));
            project.get("upstream").forEach(upstream -> {
                if (!upstream.get("id").asText().equals(aggregator)) {
                    selected.add(upstream.get("id").asText());
                }
            });
            List<String> run = new ArrayList<>(List.of(offline));
            run.addAll(List.of("-pl", String.join(",", selected), "-am", "-Dmojoio.only=" + id, "verify"));
            log.append(build.run(run.toArray(String[]::new)).log());
        }
        assertFalse(log.toString().contains("[mojo-io] INCOMPLETE"), log.toString());
        assertFalse(log.toString().contains("[mojo-io] cannot replay"), log.toString());
        assertTrue(log.toString().contains("Tests run: 1, Failures: 0"), log.toString());
        assertTrue(Files.isDirectory(build.dir().resolve("hello.site/target/repository/plugins")), log.toString());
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
        MavenBuild.Result result = build.runAllowingFailure("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build",
                "-Dmojoio.describe=model.json", "-Dmaven.repo.local=" + build.emptyRepository());
        assertNotEquals(0, result.exitCode(), result.log());
        assertTrue(result.log().contains("[mojo-io] REFUSED " + reason + ":"), result.log());
    }

}
