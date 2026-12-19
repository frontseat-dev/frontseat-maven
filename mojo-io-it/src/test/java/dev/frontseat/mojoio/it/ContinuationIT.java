package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;

/**
 * A build that stops each project before the first execution that needs a key ({@code mojoio.defer}), and a later
 * session that continues the reactor's own lifecycle from there through {@code deploy} ({@code mojoio.continue}),
 * in a root assembled as a build system assembles one: the sources, and over them what the build wrote, with the
 * build's own directory unreadable. What the continuation deploys is what an uninterrupted {@code mvn deploy} of
 * the same reactor deploys, and it says what it deployed ({@code mojoio.deployed}).
 */
class ContinuationIT {

    private static final String DEFER = "-Dmojoio.defer=org.apache.maven.plugins:maven-jarsigner-plugin:sign";

    /** A mojo Maven ran, by the banner it logs as it starts one: {@code --- compiler:3.13.0:compile (…) @ lib ---}. */
    private static boolean ran(MavenBuild.Result result, String goal, String project) {
        return Pattern.compile("--- [\\w.-]+:[\\w.-]+:" + Pattern.quote(goal) + " \\([^)]*\\) @ " + Pattern.quote(project)
                + " ---").matcher(result.log()).find();
    }

    private static String deployTo(Path repository) {
        return "-DaltDeploymentRepository=target::" + repository.toUri();
    }

    /**
     * The reactor of flatten and shade, continued from its build in a root assembled from its sources and what the
     * build wrote, the build's directory unreadable: nothing is compiled, packaged, shaded or flattened again, and
     * the repository holds what an uninterrupted deploy puts there, the POMs flatten and shade set among it (and
     * Maven 4's consumer and build POMs), byte for byte. What the continuation says it deployed is exactly that.
     */
    @Test
    void aReactorContinuedFromWhatItsBuildWroteDeploysWhatAnUninterruptedDeployDoes() throws IOException {
        continuedAsUninterrupted("assembled", build -> { }, "-Drevision=1.4.0");
    }

    /** The same, each project's build directory outside its own directory, beside the projects. */
    @Test
    void aBuildDirectoryOutsideTheProjectIsContinuedFrom() throws IOException {
        continuedAsUninterrupted("outside", build -> {
            edit(build.dir().resolve("pom.xml"), "<plugins>\n      <plugin>\n        <groupId>org.codehaus.mojo</groupId>",
                    "<directory>${project.basedir}/out/${project.artifactId}</directory>\n    <plugins>\n      <plugin>\n"
                            + "        <groupId>org.codehaus.mojo</groupId>");
            for (String module : List.of("lib", "app")) {
                edit(build.dir().resolve(module).resolve("pom.xml"), "<build>",
                        "<build>\n    <directory>${project.basedir}/../out/${project.artifactId}</directory>");
            }
        }, "-Drevision=1.4.0");
    }

    /**
     * An attachment made with a handler of its own, which no component registers for its type: the continuation
     * deploys it with the extension that handler gave it ({@code -linux.so}), as an uninterrupted deploy does, and
     * not with the type's.
     */
    @Test
    void anAttachmentIsDeployedWithTheHandlerItWasAttachedWith() throws IOException {
        Path repository = continuedAsUninterrupted("handler", build -> { }, "-Drevision=1.4.0", "-Phandler");
        assertTrue(Files.isRegularFile(repository.resolve("com/example/continuation/lib/1.4.0/lib-1.4.0-linux.so")));
    }

    /**
     * Builds {@code continuation} to {@code verify} with a key deferred, continues it through {@code deploy} in a
     * root assembled from its sources and what the build wrote, and holds what it deployed to what an uninterrupted
     * deploy of the same reactor deploys. The repository it deployed to.
     */
    private Path continuedAsUninterrupted(String name, Consumer<MavenBuild> edits, String... flags) throws IOException {
        MavenBuild reference = MavenBuild.checkout("continuation", "continuation", name + "-reference");
        edits.accept(reference);
        Path expected = MavenBuild.emptyDir("continuation", name + "-expected");
        reference.installingInto(reference.emptyRepository()).run(with(flags, "deploy", deployTo(expected)));

        MavenBuild build = MavenBuild.checkout("continuation", "continuation", name + "-build");
        edits.accept(build);
        build.installingInto(build.emptyRepository()).run(with(flags, "verify", DEFER));

        MavenBuild continued = assemble("continuation", build, name + "-continued", edits);
        Path repository = MavenBuild.emptyDir("continuation", name + "-deployed");
        Path report = MavenBuild.emptyDir("continuation", name + "-report");
        MavenBuild.Result result;
        try (Unreadable ignored = Unreadable.of(build.dir())) {
            result = continued.installingInto(continued.emptyRepository()).run(with(flags, "deploy", DEFER,
                    "-Dmojoio.continue", deployTo(repository), "-Dmojoio.deployed=" + report));
        }
        for (String project : List.of("lib", "app")) {
            for (String goal : List.of("compile", "jar", "jar-no-fork", "shade", "flatten")) {
                assertFalse(ran(result, goal, project), goal + " ran again @ " + project + "\n" + result.log());
            }
            assertTrue(ran(result, "deploy", project), result.log());
        }
        assertEquals(files(expected, true), files(repository, true));
        assertEquals(files(expected, false).keySet(), files(repository, false).keySet());
        assertReports(report, repository);
        return repository;
    }

    /**
     * A file the build left that the continuation would publish, changed before it runs, is refused by name, and
     * nothing runs or is deployed. The control: {@link #aReactorContinuedFromWhatItsBuildWroteDeploysWhatAnUninterruptedDeployDoes}.
     */
    @Test
    void aRetainedFileThatChangedIsRefusedBeforeAnythingRuns() throws IOException {
        MavenBuild build = MavenBuild.checkout("continuation", "continuation", "corrupted-build");
        build.installingInto(build.emptyRepository()).run("verify", "-Drevision=1.4.0", DEFER);
        MavenBuild continued = assemble("continuation", build, "corrupted-continued", b -> { });
        Path jar = continued.dir().resolve("lib/target/lib-1.4.0.jar");
        byte[] bytes = Files.readAllBytes(jar);
        bytes[bytes.length / 2] ^= 1;
        Files.write(jar, bytes);
        Path repository = MavenBuild.emptyDir("continuation", "corrupted-deployed");
        MavenBuild.Result refused = continued.installingInto(continued.emptyRepository()).runAllowingFailure("deploy",
                "-Drevision=1.4.0", DEFER, "-Dmojoio.continue", deployTo(repository));
        assertNotEquals(0, refused.exitCode(), refused.log());
        assertTrue(refused.log().contains("[mojo-io] REFUSED retained-file: what the build of "
                + "com.example.continuation:lib left is not what it made: @@BASEDIR@@/target/lib-1.4.0.jar (other "
                + "bytes than the build left)"), refused.log());
        assertFalse(refused.log().contains(" @ parent ---"), refused.log());
        assertEquals(Map.of(), files(repository, false));
    }

    /**
     * A build whose execution changed what mojo-io sees and cannot replay (a resource directory added) says so
     * ({@code mojoio.incomplete}); a continuation from its result is refused by name. The control: the result of
     * the build before it, which says nothing incomplete, is continued from, and deploys what an uninterrupted
     * deploy does.
     */
    @Test
    void aBuildRecordedIncompleteIsNotContinuedFromAndTheOneBeforeItIs() throws IOException {
        MavenBuild reference = MavenBuild.checkout("continuation", "continuation", "incomplete-reference");
        Path expected = MavenBuild.emptyDir("continuation", "incomplete-expected");
        reference.installingInto(reference.emptyRepository()).run("deploy", "-Drevision=1.4.0", "-Pincomplete",
                deployTo(expected));

        MavenBuild first = MavenBuild.checkout("continuation", "continuation", "incomplete-first");
        Path firstReport = first.dir().resolveSibling("incomplete-first.json");
        first.installingInto(first.emptyRepository()).run("process-classes", "-Drevision=1.4.0", "-Pincomplete", DEFER,
                "-Dmojoio.incomplete=" + firstReport);
        assertEquals(0, ModelFile.read(firstReport).get("incomplete").size(), Files.readString(firstReport));

        MavenBuild second = assemble("continuation", first, "incomplete-second", b -> { });
        Path secondReport = second.dir().resolveSibling("incomplete-second.json");
        second.installingInto(second.emptyRepository()).run("verify", "-Drevision=1.4.0", "-Pincomplete", DEFER,
                "-Dmojoio.from=generate-test-sources", "-Dmojoio.incomplete=" + secondReport);
        JsonNode incomplete = ModelFile.read(secondReport).get("incomplete");
        assertEquals(1, incomplete.size(), Files.readString(secondReport));
        assertEquals("com.example.continuation:lib", incomplete.get(0).get("project").asText());
        assertTrue(incomplete.get(0).get("execution").asText().endsWith(":add-resource@more-resources"),
                incomplete.toString());
        assertEquals("execution changed project resources", incomplete.get(0).get("reason").asText());

        MavenBuild fromSecond = assemble("continuation", second, "incomplete-from-second", b -> { });
        Path refusedRepository = MavenBuild.emptyDir("continuation", "incomplete-refused");
        MavenBuild.Result refused = fromSecond.installingInto(fromSecond.emptyRepository()).runAllowingFailure("deploy",
                "-Drevision=1.4.0", "-Pincomplete", DEFER, "-Dmojoio.continue", deployTo(refusedRepository));
        assertNotEquals(0, refused.exitCode(), refused.log());
        assertTrue(refused.log().contains("[mojo-io] REFUSED incomplete-state: the state "
                + "org.codehaus.mojo:build-helper-maven-plugin:3.6.0:add-resource@more-resources of "
                + "com.example.continuation:lib is incomplete"), refused.log());
        assertEquals(Map.of(), files(refusedRepository, false));

        MavenBuild fromFirst = assemble("continuation", first, "incomplete-from-first", b -> { });
        Path repository = MavenBuild.emptyDir("continuation", "incomplete-deployed");
        MavenBuild.Result result = fromFirst.installingInto(fromFirst.emptyRepository()).run("deploy",
                "-Drevision=1.4.0", "-Pincomplete", DEFER, "-Dmojoio.continue", deployTo(repository));
        assertFalse(ran(result, "compile", "lib"), result.log());
        assertTrue(ran(result, "add-resource", "lib"), result.log());
        assertTrue(ran(result, "jar", "lib"), result.log());
        assertEquals(files(expected, true), files(repository, true));
    }

    /**
     * p signs its jar at package with a key the build is not given, and packs it into a zip; q copies p's jar at
     * generate-resources; r copies q's. The build stops p before the signing, q before it copies p, r before it
     * copies q, and needs no key; the continuation, given one, signs p's jar, packs it, and q and r pack what was
     * signed: what each deploys holds the signed bytes p deploys.
     */
    @Test
    void whatReadsAJarSignedWhereTheKeyIsIsMadeThereToo() throws IOException {
        Path keystore = keystore("signed");
        MavenBuild build = MavenBuild.checkout("continuation-signed", "continuation", "signed-build");
        MavenBuild.Result built = build.installingInto(build.emptyRepository()).run("verify", DEFER);
        assertTrue(built.log().contains("[mojo-io] STOP  p before org.apache.maven.plugins:maven-jarsigner-plugin:"
                + "3.1.0:sign@sign: mojoio.defer names it"), built.log());
        assertTrue(built.log().contains("[mojo-io] STOP  q before org.apache.maven.plugins:maven-dependency-plugin:"
                + "3.8.1:copy@pack-p: it reads com.example.signed:p through package"), built.log());
        assertTrue(built.log().contains("[mojo-io] STOP  r before org.apache.maven.plugins:maven-dependency-plugin:"
                + "3.8.1:copy@pack-q: it reads com.example.signed:q through package"), built.log());
        assertFalse(ran(built, "sign", "p"), built.log());
        // The lifecycle source:jar forks runs within it, before p stops: nothing of it is left to the continuation.
        assertFalse(built.log().contains("DEFER build-helper-maven-plugin"), built.log());

        MavenBuild continued = assemble("continuation-signed", build, "signed-continued", b -> { });
        Path repository = MavenBuild.emptyDir("continuation", "signed-deployed");
        MavenBuild.Result result;
        try (Unreadable ignored = Unreadable.of(build.dir())) {
            result = continued.installingInto(continued.emptyRepository()).run("deploy", DEFER, "-Dmojoio.continue",
                    "-Dsign.keystore=" + keystore, deployTo(repository));
        }
        assertFalse(ran(result, "compile", "p"), result.log());
        assertTrue(ran(result, "sign", "p"), result.log());
        assertTrue(ran(result, "copy", "q"), result.log());
        assertTrue(ran(result, "copy", "r"), result.log());
        Path group = repository.resolve("com/example/signed");
        byte[] p = Files.readAllBytes(group.resolve("p/1.4.0/p-1.4.0.jar"));
        assertNotNull(entry(group.resolve("p/1.4.0/p-1.4.0.jar"), "META-INF/IT.SF"), "p's jar is not signed");
        assertArrayEquals(p, entry(group.resolve("p/1.4.0/p-1.4.0-dist.zip"), "p.jar"));
        assertNotNull(entry(group.resolve("p/1.4.0/p-1.4.0-sources.jar"), "sample/signed/p/Extra.java"));
        assertArrayEquals(p, entry(group.resolve("q/1.4.0/q-1.4.0.jar"), "packed/p.jar"));
        assertArrayEquals(Files.readAllBytes(group.resolve("q/1.4.0/q-1.4.0.jar")),
                entry(group.resolve("r/1.4.0/r-1.4.0.jar"), "packed/q.jar"));
    }

    /**
     * The same reactor built a project at a time, as a build system runs it ({@code -pl <id> -am -Dmojoio.only=<id>}):
     * a project that runs nothing of p still knows where p stops, and so where it stops itself.
     */
    @Test
    void aProjectBuiltAloneStopsWhereWhatItReadsStops() throws IOException {
        Path keystore = keystore("signed-alone");
        MavenBuild build = MavenBuild.checkout("continuation-signed", "continuation", "signed-alone-build");
        MavenBuild built = build.installingInto(build.emptyRepository());
        for (String project : List.of("p", "q", "r")) {
            MavenBuild.Result result = built.run("verify", DEFER, "-pl", project, "-am",
                    "-Dmojoio.only=com.example.signed:" + project);
            assertTrue(result.log().contains("[mojo-io] STOP  " + project + " before"), result.log());
            assertFalse(ran(result, "copy", project), result.log());
        }
        MavenBuild continued = assemble("continuation-signed", build, "signed-alone-continued", b -> { });
        Path repository = MavenBuild.emptyDir("continuation", "signed-alone-deployed");
        continued.installingInto(continued.emptyRepository()).run("deploy", DEFER, "-Dmojoio.continue",
                "-Dsign.keystore=" + keystore, deployTo(repository));
        Path group = repository.resolve("com/example/signed");
        assertArrayEquals(Files.readAllBytes(group.resolve("p/1.4.0/p-1.4.0.jar")),
                entry(group.resolve("q/1.4.0/q-1.4.0.jar"), "packed/p.jar"));
    }

    /**
     * p signs its jar in place at verify, after what q and r read of it is made: the build stops p alone, and q and r
     * pack the jar p's package made, as s, which packs its dependencies, packs it. An uninterrupted deploy builds p
     * whole before q and s, on Maven 3.9 and 4 alike, so q and s pack the jar p signed, and r packs that q. The
     * continuation deploys the same, though q, r and s packed the unsigned one in the build.
     */
    @Test
    void aJarSignedInPlaceAfterOthersReadItIsWhatTheyShip() throws IOException {
        Path keystore = keystore("signed-late");
        MavenBuild reference = MavenBuild.checkout("continuation-signed", "continuation", "signed-late-reference");
        Path expected = MavenBuild.emptyDir("continuation", "signed-late-expected");
        reference.installingInto(reference.emptyRepository()).run("deploy", "-Dsign.phase=verify",
                "-Dsign.keystore=" + keystore, deployTo(expected));
        assertPacksWhatWasSigned(expected);

        MavenBuild build = MavenBuild.checkout("continuation-signed", "continuation", "signed-late-build");
        MavenBuild.Result built = build.installingInto(build.emptyRepository()).run("verify", DEFER,
                "-Dsign.phase=verify");
        assertTrue(built.log().contains("[mojo-io] STOP  p before org.apache.maven.plugins:maven-jarsigner-plugin:"
                + "3.1.0:sign@sign"), built.log());
        assertFalse(built.log().contains("[mojo-io] STOP  q"), built.log());
        assertFalse(built.log().contains("[mojo-io] STOP  r"), built.log());

        MavenBuild continued = assemble("continuation-signed", build, "signed-late-continued", b -> { });
        Path repository = MavenBuild.emptyDir("continuation", "signed-late-deployed");
        MavenBuild.Result result;
        try (Unreadable ignored = Unreadable.of(build.dir())) {
            result = continued.installingInto(continued.emptyRepository()).run("deploy", DEFER, "-Dmojoio.continue",
                    "-Dsign.phase=verify", "-Dsign.keystore=" + keystore, deployTo(repository));
        }
        assertTrue(ran(result, "sign", "p"), result.log());
        assertFalse(ran(result, "compile", "p"), result.log());
        assertPacksWhatWasSigned(repository);
        assertEquals(files(expected, false).keySet(), files(repository, false).keySet());
    }

    /**
     * In {@code repository}: p's jar is signed and verifies, q holds that jar (named in its configuration), s holds
     * it too (as its dependencies resolve it), and r holds the q deployed.
     */
    private static void assertPacksWhatWasSigned(Path repository) throws IOException {
        Path group = repository.resolve("com/example/signed");
        Path p = group.resolve("p/1.4.0/p-1.4.0.jar");
        verified(p);
        assertArrayEquals(Files.readAllBytes(p), entry(group.resolve("q/1.4.0/q-1.4.0.jar"), "packed/p.jar"),
                "q holds another p than the one deployed");
        assertArrayEquals(Files.readAllBytes(group.resolve("q/1.4.0/q-1.4.0.jar")),
                entry(group.resolve("r/1.4.0/r-1.4.0.jar"), "packed/q.jar"), "r holds another q than the one deployed");
        assertArrayEquals(Files.readAllBytes(p), entry(group.resolve("s/1.4.0/s-1.4.0.jar"), "deps/p.jar"),
                "s holds another p than the one deployed");
    }

    /** The JDK's jarsigner verifies {@code jar}'s signature. */
    private static void verified(Path jar) {
        try {
            Process verify = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "jarsigner").toString(),
                    "-verify", jar.toString()).redirectErrorStream(true).start();
            String out = new String(verify.getInputStream().readAllBytes());
            assertEquals(0, verify.waitFor(), out);
            assertTrue(out.contains("jar verified."), jar + ": " + out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * A release that moves app, tool and last, and reads the parent, the BOM and lib at 1.2.0 from a repository:
     * the continuation leaves those out of its session, tool skips its deploy, and the deploy held to the end of
     * the session takes the file app attached after its own deploy execution. It deploys app's and last's files
     * alone, and says so.
     */
    @Test
    void aReleaseOfPartOfAReactorDeploysWhatItsParticipantsDeploy() throws IOException {
        Subset subset = Subset.built("subset");
        Path repository = MavenBuild.emptyDir("continuation", "subset-deployed");
        Path report = MavenBuild.emptyDir("continuation", "subset-report");
        MavenBuild.Result result = subset.continued(repository, "-Dmojoio.deployed=" + report);
        assertEquals(0, result.exitCode(), result.log());
        assertTrue(result.log().contains("Skipping artifact deployment"), result.log());
        Set<String> expected = new java.util.TreeSet<>(Set.of("com/example/subset/app/1.4.0/app-1.4.0.jar",
                "com/example/subset/app/1.4.0/app-1.4.0.pom", "com/example/subset/app/1.4.0/app-1.4.0-late.txt",
                "com/example/subset/last/1.4.0/last-1.4.0.jar", "com/example/subset/last/1.4.0/last-1.4.0.pom"));
        if (System.getProperty("mojoio.it.expectMavenVersion", "").startsWith("4")) {
            // Maven 4 deploys the build POM beside the consumer POM.
            expected.add("com/example/subset/app/1.4.0/app-1.4.0-build.pom");
            expected.add("com/example/subset/last/1.4.0/last-1.4.0-build.pom");
        }
        assertEquals(expected, artifacts(files(repository, false).keySet()));
        for (String project : List.of("app", "tool", "last")) {
            assertFalse(ran(result, "compile", project), result.log());
        }
        for (String released : List.of("parent", "bom", "lib")) {
            assertFalse(result.log().contains(" @ " + released + " ---"), result.log());
        }
        String app = Files.readString(repository.resolve("com/example/subset/app/1.4.0/app-1.4.0.pom"));
        assertTrue(app.contains("<version>1.2.0</version>"), app);
        assertFalse(app.contains("1.0.0-SNAPSHOT"), app);
        assertReports(report, repository);
    }

    /** A participant that fails after the others deployed theirs, held to the end: nothing is deployed. */
    @Test
    void aParticipantThatFailsLeavesNothingDeployed() throws IOException {
        Subset subset = Subset.built("subset-fails");
        Path repository = MavenBuild.emptyDir("continuation", "subset-fails-deployed");
        Path report = MavenBuild.emptyDir("continuation", "subset-fails-report");
        MavenBuild.Result result = subset.continued(repository, "-Dmojoio.deployed=" + report, "-DfailLast");
        assertNotEquals(0, result.exitCode(), result.log());
        assertTrue(result.log().contains("last fails at install"), result.log());
        assertEquals(Map.of(), files(repository, false));
        assertEquals(0, ModelFile.read(report.resolve("deployed.json")).get("deployed").size());
    }

    /**
     * A participant that would deploy and names nowhere to is refused by name before anything runs; tool, whose
     * deploy is skipped, and app, which names its repository, are not. The control:
     * {@link #aReleaseOfPartOfAReactorDeploysWhatItsParticipantsDeploy}.
     */
    @Test
    void aParticipantWithNowhereToDeployIsRefusedBeforeAnythingRuns() throws IOException {
        Subset subset = Subset.built("subset-nowhere");
        Path last = subset.continued().dir().resolve("last/pom.xml");
        edit(last, "<distributionManagement>\n    <repository><id>target</id><url>${target.url}</url></repository>\n"
                + "  </distributionManagement>", "");
        Path repository = MavenBuild.emptyDir("continuation", "subset-nowhere-deployed");
        MavenBuild.Result refused = subset.continued(repository);
        assertNotEquals(0, refused.exitCode(), refused.log());
        assertTrue(refused.log().contains("[mojo-io] REFUSED nowhere-to-deploy: com.example.subset:last would deploy, "
                + "and names no repository to deploy to"), refused.log());
        assertFalse(refused.log().contains(" @ app ---"), refused.log());
        assertEquals(Map.of(), files(repository, false));
    }

    /**
     * A fetch for what continues a build ({@code mojoio.resolve=deploy}) resolves the plugins bound after
     * {@code verify}, Maven's install and deploy among them. The control: a fetch for a build resolves neither.
     */
    @Test
    void aFetchForWhatContinuesABuildResolvesThePluginsBoundAfterVerify() {
        MavenBuild build = MavenBuild.checkout("continuation-subset", "continuation", "fetch");
        for (String resolve : List.of("build", "deploy")) {
            JsonNode model = ModelFile.describe(build, "-Dmojoio.resolve=" + resolve,
                    "-Dmaven.repo.local=" + build.emptyRepository());
            JsonNode app = ModelFile.project(model, "com.example.subset:app");
            boolean deploy = false;
            boolean install = false;
            for (JsonNode r : app.get("resolved")) {
                deploy |= r.get("coordinate").asText().startsWith("org.apache.maven.plugins:maven-deploy-plugin:");
                install |= r.get("coordinate").asText().startsWith("org.apache.maven.plugins:maven-install-plugin:");
            }
            assertEquals(resolve.equals("deploy"), deploy, resolve + ": " + app.get("resolved"));
            assertEquals(resolve.equals("deploy"), install, resolve + ": " + app.get("resolved"));
        }
    }

    /** The subset's release 1.2.0 of what does not move, and its build of what does, to be continued. */
    private record Subset(String name, Path released, MavenBuild build, MavenBuild continued) {

        static final String[] MAPPING = {"-Dmojoio.versions=app=1.4.0,tool=1.4.0,last=1.4.0",
                "-Dmojoio.released=.=1.2.0"};

        static Subset built(String name) throws IOException {
            Path released = MavenBuild.emptyDir("continuation", name + "-released");
            MavenBuild earlier = MavenBuild.checkout("continuation-subset", "continuation", name + "-1.2.0");
            earlier.installingInto(earlier.emptyRepository()).run("deploy", "-pl", ".,bom,lib",
                    "-Dmojoio.versions=.=1.2.0", "-DaltDeploymentRepository=released::" + released.toUri());
            MavenBuild build = MavenBuild.checkout("continuation-subset", "continuation", name + "-build");
            build.installingInto(build.emptyRepository(), released).run(with(MAPPING, "verify", "-pl", "app,tool,last",
                    DEFER));
            return new Subset(name, released, build, assemble("continuation-subset", build, name + "-continued",
                    b -> { }));
        }

        MavenBuild.Result continued(Path repository, String... flags) {
            List<String> args = new ArrayList<>(List.of(MAPPING));
            // One thread, as mvn builds: in a parallel build (the Maven Daemon's) Maven itself does not hold app's
            // attachment made after its deploy execution to come before last's deploy, which flushes them all.
            args.addAll(List.of("deploy", "-T1", DEFER, "-Dmojoio.continue", "-Dtarget.url=" + repository.toUri()));
            args.addAll(List.of(flags));
            try (Unreadable ignored = Unreadable.of(build.dir())) {
                return continued.installingInto(continued.emptyRepository(), released)
                        .runAllowingFailure(args.toArray(String[]::new));
            }
        }
    }

    /**
     * What the continuation says it deployed is exactly what the repository holds of artifacts: each file, its
     * coordinates and its sha256, and the bytes kept beside the report are those.
     */
    private static void assertReports(Path report, Path repository) throws IOException {
        JsonNode deployed = ModelFile.read(report.resolve("deployed.json")).get("deployed");
        Map<String, String> said = new TreeMap<>();
        for (JsonNode d : deployed) {
            String path = d.get("path").asText();
            assertNull(said.put(path, d.get("sha256").asText()), "said twice: " + path);
            String classifier = d.get("classifier").asText();
            assertEquals(d.get("groupId").asText().replace('.', '/') + "/" + d.get("artifactId").asText() + "/"
                    + d.get("version").asText() + "/" + d.get("artifactId").asText() + "-" + d.get("version").asText()
                    + (classifier.isEmpty() ? "" : "-" + classifier) + "." + d.get("extension").asText(), path);
            assertEquals(sha256(repository.resolve(path)), sha256(report.resolve(path)), path);
            assertEquals("target", d.get("repository").get("id").asText());
        }
        Map<String, String> held = new TreeMap<>();
        for (String path : artifacts(files(repository, false).keySet())) {
            held.put(path, sha256(repository.resolve(path)));
        }
        assertEquals(held, said);
    }

    /** The paths of artifacts among a repository's files: no metadata, no checksum. */
    private static Set<String> artifacts(Set<String> files) {
        Set<String> out = new java.util.TreeSet<>();
        for (String f : files) {
            if (!f.contains("maven-metadata") && !f.endsWith(".sha1") && !f.endsWith(".md5") && !f.endsWith(".sha256")
                    && !f.endsWith(".sha512")) {
                out.add(f);
            }
        }
        return out;
    }

    /**
     * Each file of a repository by its path, with its sha256 where {@code bytes} and else nothing; its metadata,
     * which says when it was written, and the checksums of that, are left out where {@code bytes}.
     */
    private static Map<String, String> files(Path repository, boolean bytes) throws IOException {
        Map<String, String> out = new TreeMap<>();
        if (!Files.isDirectory(repository)) {
            return out;
        }
        try (Stream<Path> walk = Files.walk(repository)) {
            for (Path f : walk.filter(Files::isRegularFile).toList()) {
                String rel = repository.relativize(f).toString();
                if (bytes && rel.contains("maven-metadata")) {
                    continue;
                }
                out.put(rel, bytes ? sha256(f) : "");
            }
        }
        return out;
    }

    /**
     * A root as a build system assembles one to continue a build: a fresh checkout of {@code project} (edited as
     * the build's was), and over it every file the build added or changed anywhere in its checkout.
     */
    private static MavenBuild assemble(String project, MavenBuild built, String checkout, Consumer<MavenBuild> edits)
            throws IOException {
        MavenBuild fresh = MavenBuild.checkout(project, "continuation", checkout);
        edits.accept(fresh);
        try (Stream<Path> walk = Files.walk(built.dir())) {
            for (Path f : walk.filter(Files::isRegularFile).toList()) {
                Path rel = built.dir().relativize(f);
                Path to = fresh.dir().resolve(rel.toString());
                if (Files.isRegularFile(to) && Files.mismatch(f, to) == -1) {
                    continue;
                }
                Files.createDirectories(to.getParent());
                Files.copy(f, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return fresh;
    }

    private static String[] with(String[] flags, String... more) {
        List<String> all = new ArrayList<>(List.of(more));
        all.addAll(List.of(flags));
        return all.toArray(String[]::new);
    }

    private static void edit(Path file, String from, String to) {
        try {
            String text = Files.readString(file);
            assertTrue(text.contains(from), file + " holds no " + from);
            Files.writeString(file, text.replace(from, to));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A keystore of one throwaway key, alias {@code it}, made with the JDK's keytool. */
    private static Path keystore(String name) {
        Path dir = MavenBuild.emptyDir("continuation", name + "-key");
        Path keystore = dir.resolve("it.p12");
        try {
            Files.createDirectories(dir);
            Process keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair", "-alias", "it", "-keyalg", "EC", "-groupname", "secp256r1", "-keystore",
                    keystore.toString(), "-storetype", "PKCS12", "-storepass", "itpass", "-keypass", "itpass", "-dname",
                    "CN=mojo-io it", "-validity", "3650").redirectErrorStream(true).start();
            String out = new String(keytool.getInputStream().readAllBytes());
            assertEquals(0, keytool.waitFor(), out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return keystore;
    }

    private static byte[] entry(Path zip, String name) throws IOException {
        try (ZipFile file = new ZipFile(zip.toFile())) {
            ZipEntry entry = file.getEntry(name);
            if (entry == null) {
                return null;
            }
            try (InputStream in = file.getInputStream(entry)) {
                return in.readAllBytes();
            }
        }
    }

    private static String sha256(Path file) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A directory no one may read, until closed: what a build left there cannot be read by what continues it. */
    private record Unreadable(Path dir, Set<PosixFilePermission> before) implements AutoCloseable {

        static Unreadable of(Path dir) {
            try {
                Set<PosixFilePermission> before = Files.getPosixFilePermissions(dir);
                Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("---------"));
                return new Unreadable(dir, before);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public void close() {
            try {
                Files.setPosixFilePermissions(dir, before);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
