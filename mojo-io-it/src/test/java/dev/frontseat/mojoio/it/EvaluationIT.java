package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * What a build system that runs Maven where nothing can be downloaded is told by the model: where each
 * project's model is wanted, how many tests a run ran, and every artifact the build resolves,
 * with where it came from and its checksum, so that one online run fetches all an offline build reads.
 */
class EvaluationIT {

    private static final String PROJECT = "frontseat-evaluation";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void testReportCountsFreshCasesAndPreservesMavensOutcome() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "test-report", "reactor");
        Path report = build.dir().resolve("tests.json");
        String option = "-Dmojoio.testReport=" + report;
        build.run("test", option);
        assertEquals(2, JSON.readTree(report.toFile()).required("executed").intValue());
        assertTrue(JSON.readTree(report.toFile()).required("complete").booleanValue());

        build.run("test", option, "-DskipTests");
        assertEquals(0, JSON.readTree(report.toFile()).required("executed").intValue());
        assertTrue(JSON.readTree(report.toFile()).required("complete").booleanValue());

        Path test = build.dir().resolve("app/src/test/java/com/example/evaluation/app/AppTest.java");
        Files.writeString(test, Files.readString(test).replace("Hello, app!", "Wrong greeting"));
        assertNotEquals(0, build.runAllowingFailure("test", option).exitCode());
        assertEquals(2, JSON.readTree(report.toFile()).required("executed").intValue());
        assertFalse(JSON.readTree(report.toFile()).required("complete").booleanValue());
    }

    @Test
    void emptyTestClassesAndDisabledCasesAreIdle() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "test-report-empty", "reactor");
        Path report = build.dir().resolve("idle.json");
        String option = "-Dmojoio.testReport=" + report;
        Path test = build.dir().resolve("lib/src/test/java/com/example/evaluation/lib/GreetingTest.java");
        Files.writeString(test, Files.readString(test).replace("@Test", "@org.junit.jupiter.api.Disabled @Test"));
        build.run("-pl", "lib", "test", option);
        assertEquals(0, JSON.readTree(report.toFile()).required("executed").intValue());
        assertTrue(JSON.readTree(report.toFile()).required("complete").booleanValue());
        Files.delete(test);
        build.run("-pl", "lib", "clean", "test", option);
        assertEquals(0, JSON.readTree(report.toFile()).required("executed").intValue());
        assertTrue(JSON.readTree(report.toFile()).required("complete").booleanValue());
    }

    @Test
    void aFilteredRunCountsOnlyFreshSuitesAndAReportWriteFailureIsIncomplete() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "partial-reports", "reactor");
        Path tests = build.dir().resolve("lib/src/test/java");
        Path report = build.dir().resolve("summary.json");
        String simple = "import org.junit.jupiter.api.Test; class ExtraTest { @Test void runs() {} }";
        Files.writeString(tests.resolve("ExtraTest.java"), simple);
        build.run("-pl", "lib", "test", "-Dmojoio.testReport=summary.json");
        assertEquals(2, JSON.readTree(report.toFile()).required("executed").intValue());
        build.run("-pl", "lib", "test", "-Dtest=ExtraTest", "-Dmojoio.testReport=summary.json");
        assertTrue(JSON.readTree(report.toFile()).required("complete").booleanValue());
        assertEquals(1, JSON.readTree(report.toFile()).required("executed").intValue());

        String part = "longpackage".repeat(3);
        String name = String.join(".", java.util.Collections.nCopies(8, part));
        Path directory = tests.resolve(name.replace('.', '/'));
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("ExtraTest.java"), "package " + name + "; " + simple);
        build.run("-pl", "lib", "clean", "test", "-Dmojoio.testReport=summary.json");
        assertFalse(JSON.readTree(report.toFile()).required("complete").booleanValue());
    }

    @Test
    void failsafeReportsTheIntegrationTestItRuns() throws Exception {
        MavenBuild build = MavenBuild.checkout("it-hooks", "failsafe-report", "reactor");
        build.run("verify", "-Dmojoio.testReport=tests.json");
        var report = JSON.readTree(build.dir().resolve("tests.json").toFile());
        assertEquals(1, report.required("executed").intValue());
        assertTrue(report.required("complete").booleanValue());
    }

    /** The same model is written to every file named, so each project of a reactor can be given one. */
    @Test
    void theModelIsWrittenToEachFileNamed() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "model-files", "a");
        build.run("validate", "-b", "mojoio-describe", "-Dmojoio.describe=model.json,lib/model.json,app/model.json");
        String root = Files.readString(build.dir().resolve("model.json"));
        assertEquals(root, Files.readString(build.dir().resolve("lib/model.json")));
        assertEquals(root, Files.readString(build.dir().resolve("app/model.json")));
        JsonNode app = project(JSON.readTree(root), "com.example.evaluation:app");
        assertEquals("app/target", app.get("buildDirectory").asText());
    }

    /**
     * Resolving a project's dependencies alone ({@code dependencies}) lists them, of every scope, and reads
     * no plugin; resolving what its build reads ({@code build}) lists the plugins it runs too. The control
     * of what each leaves: an offline build of what the dependencies alone fetched fails for want of a
     * plugin, and one of what the build fetched passes ({@link #whatTheBuildResolvesIsWrittenAndFetchedForAnOfflineBuild}).
     */
    @Test
    void dependenciesAloneAreResolvedWithoutThePluginsTheBuildReads() throws Exception {
        MavenBuild online = MavenBuild.checkout(PROJECT, "resolve-dependencies", "online");
        Path fetched = online.dir().resolveSibling("fetched");
        MavenBuild.deleteTree(fetched);
        online.run("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=dependencies", "-Dmojoio.describe=model.json",
                "-Dmaven.repo.local=" + fetched);
        JsonNode lib = project(JSON.readTree(online.dir().resolve("model.json").toFile()), "com.example.evaluation:lib");
        assertEquals("test", resolved(lib, "org.junit.jupiter:junit-jupiter-api:jar:5.11.4").get("scope").asText());
        for (JsonNode r : lib.get("resolved")) {
            assertEquals("dependency", r.get("for").asText(), r.toString());
        }
        MavenBuild offline = MavenBuild.checkout(PROJECT, "resolve-dependencies", "offline");
        Path own = offline.dir().resolveSibling("offline-repository");
        MavenBuild.deleteTree(own);
        MavenBuild.Result failed = offline.runAllowingFailure("-o", "verify",
                "-Dmaven.repo.local=" + own, "-Dmaven.repo.local.tail=" + fetched);
        assertNotEquals(0, failed.exitCode(), failed.log());

        MavenBuild build = MavenBuild.checkout(PROJECT, "resolve-dependencies", "build");
        build.run("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build", "-Dmojoio.describe=model.json",
                "-Dmaven.repo.local=" + build.emptyRepository());
        JsonNode built = project(JSON.readTree(build.dir().resolve("model.json").toFile()), "com.example.evaluation:lib");
        boolean plugin = false;
        for (JsonNode r : built.get("resolved")) {
            plugin |= r.get("for").asText().equals("plugin");
        }
        assertTrue(plugin, built.get("resolved").toString());
    }

    /**
     * Resolving online writes every artifact each project's build resolves, with the repository it came
     * from and its sha256, and leaves in the local repository all that an offline build then reads: the
     * test provider surefire resolves only when tests run among it. The control: the model alone, which
     * resolves nothing, leaves too little for the same offline build.
     */
    @Test
    void whatTheBuildResolvesIsWrittenAndFetchedForAnOfflineBuild() throws Exception {
        MavenBuild online = MavenBuild.checkout(PROJECT, "resolve", "online");
        Path fetched = online.dir().resolveSibling("fetched");
        MavenBuild.deleteTree(fetched);
        online.run("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build", "-Dmojoio.describe=model.json",
                "-Dmaven.repo.local=" + fetched);
        JsonNode lib = project(JSON.readTree(online.dir().resolve("model.json").toFile()), "com.example.evaluation:lib");
        JsonNode api = resolved(lib, "org.junit.jupiter:junit-jupiter-api:jar:5.11.4");
        Path jar = fetched.resolve(api.get("path").asText());
        // The repository the resolver recorded beside the jar: Central, or the mirror that stands in for it.
        // Maven 3's resolver records it by its id, Maven 4's by its id and a sha1 of its address.
        String id = api.get("repository").get("id").asText();
        String record = Files.readString(jar.resolveSibling("_remote.repositories"));
        assertTrue(java.util.regex.Pattern.compile("(?m)^" + java.util.regex.Pattern.quote(jar.getFileName() + ">" + id)
                + "(-[0-9a-f]{40})?=$").matcher(record).find(), id + "\n" + record);
        if (id.equals("central")) {
            assertEquals("https://repo.maven.apache.org/maven2", api.get("repository").get("url").asText());
        }
        assertEquals(sha256(jar), api.get("sha256").asText());
        assertEquals("test", api.get("scope").asText());
        // The compiler Maven binds by default, whichever its version is.
        boolean compiler = false;
        for (JsonNode r : lib.get("resolved")) {
            compiler |= r.get("coordinate").asText().startsWith("org.apache.maven.plugins:maven-compiler-plugin:jar:")
                    && r.get("for").asText().equals("plugin");
        }
        assertTrue(compiler, lib.get("resolved").toString());

        MavenBuild offline = MavenBuild.checkout(PROJECT, "resolve", "offline");
        Path own = offline.dir().resolveSibling("offline-repository");
        MavenBuild.deleteTree(own);
        MavenBuild.Result built = offline.run("-o", "verify",
                "-Dmaven.repo.local=" + own, "-Dmaven.repo.local.tail=" + fetched);
        assertTrue(built.log().contains("Tests run: 1, Failures: 0"), built.log());

        MavenBuild dry = MavenBuild.checkout(PROJECT, "resolve", "dry");
        Path described = dry.dir().resolveSibling("described");
        MavenBuild.deleteTree(described);
        dry.run("validate", "-b", "mojoio-describe", "-Dmojoio.describe=model.json", "-Dmaven.repo.local=" + described);
        MavenBuild control = MavenBuild.checkout(PROJECT, "resolve", "control");
        Path controlOwn = control.dir().resolveSibling("control-repository");
        MavenBuild.deleteTree(controlOwn);
        MavenBuild.Result failed = control.runAllowingFailure("-o", "verify",
                "-Dmaven.repo.local=" + controlOwn, "-Dmaven.repo.local.tail=" + described);
        assertNotEquals(0, failed.exitCode(), failed.log());
    }

    /**
     * A build system that fetches first runs everything after offline, over the repository the fetch left and no
     * other: the model with each project's dependencies, written to several files; a project packaged without its
     * tests; and of the project built on it the compile, the rest without its tests, and its tests with their report.
     */
    @Test
    void whatWasFetchedIsEnoughForEachRunOfAProjectOffline() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "offline-runs", "reactor");
        String repository = "-Dmaven.repo.local=" + build.emptyRepository();
        build.run("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build", "-Dmojoio.describe=fetched.json",
                repository);
        String lib = "com.example.evaluation:lib";
        String app = "com.example.evaluation:app";
        String tests = "-Dmojoio.omit=org.apache.maven.plugins:maven-surefire-plugin:test";
        String from = "-Dmojoio.from=generate-test-sources";

        build.run("-o", repository, "validate", "-b", "mojoio-describe", "-Dmojoio.resolve=dependencies",
                "-Dmojoio.describe=model.json,app/model.json");
        assertEquals(Files.readString(build.dir().resolve("model.json")),
                Files.readString(build.dir().resolve("app/model.json")));
        JsonNode described = project(JSON.readTree(build.dir().resolve("app/model.json").toFile()), app);
        assertEquals("dependency",
                resolved(described, "org.junit.jupiter:junit-jupiter-api:jar:5.11.4").get("for").asText());

        build.run("-o", repository, "-pl", lib, "-am", "-Dmojoio.only=" + lib, tests, "package");
        build.run("-o", repository, "-pl", app, "-am", "-Dmojoio.only=" + app, "process-classes");
        MavenBuild.Result verified = build.run("-o", repository, "-pl", app, "-am", "-Dmojoio.only=" + app, from, tests,
                "verify");
        assertTrue(Files.isRegularFile(build.dir().resolve("app/target/app-1.0.0-SNAPSHOT.jar")), verified.log());
        assertFalse(Files.exists(build.dir().resolve("app/target/surefire-reports")), verified.log());
        build.run("-o", repository, "-pl", app, "-am", "-Dmojoio.only=" + app, from, "-Dmojoio.testReport=tests.json",
                "verify");
        JsonNode report = JSON.readTree(build.dir().resolve("tests.json").toFile());
        assertEquals(1, report.required("executed").intValue());
        assertTrue(report.required("complete").booleanValue());
    }

    /**
     * The test provider fetched is the one Surefire itself picks, whatever its version: Surefire 3.6.0
     * runs JUnit 4 and 5 on the JUnit Platform alone, and has no provider of JUnit 3. An offline build of
     * what was fetched then runs the tests, on Surefire 3.6.0 as on the version Maven binds by default.
     */
    @Test
    void theTestProviderFetchedIsTheOneSurefirePicks() throws Exception {
        MavenBuild online = MavenBuild.checkout(PROJECT, "provider", "online");
        Path pom = online.dir().resolve("pom.xml");
        Files.writeString(pom, Files.readString(pom).replace("  <dependencyManagement>\n",
                "  <build>\n    <pluginManagement>\n      <plugins>\n        <plugin>\n"
                        + "          <artifactId>maven-surefire-plugin</artifactId>\n          <version>3.6.0</version>\n"
                        + "        </plugin>\n      </plugins>\n    </pluginManagement>\n  </build>\n\n  <dependencyManagement>\n"));
        Path fetched = online.dir().resolveSibling("fetched");
        MavenBuild.deleteTree(fetched);
        online.run("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build", "-Dmojoio.describe=model.json",
                "-Dmaven.repo.local=" + fetched);
        JsonNode lib = project(JSON.readTree(online.dir().resolve("model.json").toFile()), "com.example.evaluation:lib");
        assertEquals("test-provider",
                resolved(lib, "org.apache.maven.surefire:surefire-junit-platform:jar:3.6.0").get("for").asText());
        for (JsonNode r : lib.get("resolved")) {
            assertFalse(r.get("coordinate").asText().contains("surefire-junit3"), r.toString());
        }
        Path own = online.dir().resolveSibling("offline-repository");
        MavenBuild.deleteTree(own);
        MavenBuild.Result built = online.run("-o", "verify",
                "-Dmaven.repo.local=" + own, "-Dmaven.repo.local.tail=" + fetched);
        assertTrue(built.log().contains("Tests run: 1, Failures: 0"), built.log());
    }

    /**
     * Failsafe runs integration tests with its integration-test goal, which is asked for its provider as
     * Surefire's test goal is; its verify goal runs no test, and is asked for none. A project with
     * Failsafe, at a version other than its Surefire's, is resolved with Failsafe's own provider, and an
     * offline build of what was fetched runs its integration tests. The
     * control, Surefire's provider, is {@link #theTestProviderFetchedIsTheOneSurefirePicks}.
     */
    @Test
    void theProviderFailsafeRunsIntegrationTestsWithIsFetched() throws Exception {
        MavenBuild online = MavenBuild.checkout("it-hooks", "failsafe", "online");
        // Failsafe at a version of its own, so that its provider is no Surefire's.
        Path pom = online.dir().resolve("pom.xml");
        Files.writeString(pom, Files.readString(pom).replace(
                "<artifactId>maven-failsafe-plugin</artifactId>\n        <version>3.5.2</version>",
                "<artifactId>maven-failsafe-plugin</artifactId>\n        <version>3.5.3</version>"));
        assertTrue(Files.readString(pom).contains("<version>3.5.3</version>"));
        Path fetched = online.dir().resolveSibling("fetched");
        MavenBuild.deleteTree(fetched);
        MavenBuild.Result resolved = online.runAllowingFailure("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build",
                "-Dmojoio.describe=model.json", "-Dmaven.repo.local=" + fetched);
        assertEquals(0, resolved.exitCode(), resolved.log());
        JsonNode project = project(JSON.readTree(online.dir().resolve("model.json").toFile()),
                "com.example.samples:it-hooks");
        JsonNode provider = resolved(project, "org.apache.maven.surefire:surefire-junit-platform:jar:3.5.3");
        assertEquals("test-provider", provider.get("for").asText());
        assertEquals("org.apache.maven.plugins:maven-failsafe-plugin", provider.get("via").asText());
        // The repository it came from, of the plugin's, as the resolver recorded it beside the jar.
        assertFalse(provider.get("repository").isNull(), provider.toString());
        MavenBuild offline = MavenBuild.checkout("it-hooks", "failsafe", "offline");
        Files.writeString(offline.dir().resolve("pom.xml"), Files.readString(pom));
        Path own = offline.dir().resolveSibling("offline-repository");
        MavenBuild.deleteTree(own);
        MavenBuild.Result built = offline.run("-o", "verify",
                "-Dmaven.repo.local=" + own, "-Dmaven.repo.local.tail=" + fetched);
        assertTrue(Files.isRegularFile(offline.dir().resolve("target/failsafe-reports/TEST-sample.hooks.ServerIT.xml")),
                built.log());
    }

    /**
     * Two fetches of the same POMs leave the same bytes: of Maven's resolver, which writes when it asked
     * and that a lookup failed, and of Tycho's HTTP cache, which writes when each answer came. An offline
     * build of what was fetched is built, Tycho's from its cache as it was left. The control: Maven's
     * resolver itself writes the date into each {@code _remote.repositories}, which the fetch takes out.
     * In mvnd's daemon, which refuses to fetch Tycho's ({@link TychoIT}), Maven's alone.
     */
    @Test
    void twoFetchesOfTheSamePomsLeaveTheSameBytes() throws Exception {
        boolean tycho = !MavenBuild.daemon();
        for (String project : tycho ? List.of(PROJECT, "tycho-bundles") : List.of(PROJECT)) {
            Map<String, String> first = fetched(project, "first");
            Map<String, String> second = fetched(project, "second");
            assertEquals(first, second, project);
            assertTrue(first.keySet().stream().anyMatch(f -> f.endsWith("_remote.repositories")), project);
            assertTrue(first.keySet().stream().noneMatch(f -> f.endsWith(".lastUpdated")
                    || f.endsWith("resolver-status.properties") || f.startsWith(".meta/prefixes-")
                    || Path.of(f).getFileName().toString().startsWith("maven-metadata-")), project);
        }
        if (tycho) {
            Path repository = Path.of(System.getProperty("mojoio.it.work")).resolve("same-bytes").resolve("tycho-bundles-first-repository");
            assertTrue(Files.isDirectory(repository.resolve(".cache/tycho")), "Tycho's cache is among what is fetched");
            MavenBuild offline = MavenBuild.checkout("tycho-bundles", "same-bytes", "tycho-offline");
            MavenBuild.Result built = offline.run("-o", "verify", "-Declipse.p2.mirrors=false",
                    "-Dmaven.repo.local=" + repository);
            assertTrue(built.log().contains("Tests run: 1, Failures: 0"), built.log());
        }

        // The control: what the resolver writes, as it writes it.
        MavenBuild plain = MavenBuild.checkout(PROJECT, "same-bytes", "plain");
        Path own = plain.dir().resolveSibling("plain-repository");
        MavenBuild.deleteTree(own);
        plain.run("verify", "-Dmaven.repo.local=" + own);
        try (Stream<Path> files = Files.walk(own)) {
            Path tracked = files.filter(f -> f.getFileName().toString().equals("_remote.repositories")).findFirst().orElseThrow();
            assertTrue(Files.readString(tracked).lines().anyMatch(l -> l.startsWith("#") && !l.startsWith("#NOTE")),
                    Files.readString(tracked));
        }
    }

    /** Fetches {@code project} into a repository of its own, and answers each file of it with its sha256. */
    private static Map<String, String> fetched(String project, String which) throws Exception {
        MavenBuild online = MavenBuild.checkout(project, "same-bytes", project + "-" + which);
        Path repository = online.dir().resolveSibling(project + "-" + which + "-repository");
        MavenBuild.deleteTree(repository);
        online.run("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build", "-Dmojoio.describe=model.json", "-Declipse.p2.mirrors=false",
                "-Dmaven.repo.local=" + repository);
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> files = Files.walk(repository)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                out.put(repository.relativize(f).toString(), sha256(f));
            }
        }
        return out;
    }

    /** A version that floats is refused by name when resolving, before anything is fetched for it. */
    @Test
    void aVersionThatFloatsIsRefusedByName() {
        refused("refused-range", "floating-version");
        refused("refused-latest", "floating-version");
        refused("refused-snapshot", "snapshot");
        refused("refused-unversioned-plugin", "unversioned-plugin");
        // The control: the same artifacts at exact versions are resolved.
        MavenBuild exact = MavenBuild.checkout("exact-versions", "refused", "exact");
        MavenBuild.Result result = exact.run("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build", "-Dmojoio.describe=model.json",
                "-Dmaven.repo.local=" + exact.emptyRepository());
        assertFalse(result.log().contains("[mojo-io] REFUSED"), result.log());
    }

    /**
     * A fetch of a goal whose plugin Maven would take from a repository's metadata is refused by name,
     * before anything is resolved: a prefix no plugin of the project has (Versions, of a group Maven looks
     * in by default), and {@code groupId:artifactId:goal} of a plugin the project does not version. The
     * control: a prefix of a plugin the project has (Surefire), which Maven finds in the project.
     */
    @Test
    void aGoalWhosePluginMavenWouldTakeFromARepositoryIsRefusedInAFetch() {
        MavenBuild build = MavenBuild.checkout("exact-versions", "refused", "prefix");
        MavenBuild.Result prefix = build.runAllowingFailure("versions:help", "-b", "mojoio-describe", "-Dmojoio.resolve=build",
                "-Dmojoio.describe=model.json", "-Dmaven.repo.local=" + build.emptyRepository());
        assertNotEquals(0, prefix.exitCode(), prefix.log());
        assertTrue(prefix.log().contains("[mojo-io] REFUSED plugin-prefix: versions:help"), prefix.log());
        MavenBuild.Result unversioned = build.runAllowingFailure("org.codehaus.mojo:versions-maven-plugin:help",
                "-b", "mojoio-describe", "-Dmojoio.resolve=build", "-Dmojoio.describe=model.json", "-Dmaven.repo.local=" + build.emptyRepository());
        assertNotEquals(0, unversioned.exitCode(), unversioned.log());
        assertTrue(unversioned.log().contains("[mojo-io] REFUSED unversioned-plugin: org.codehaus.mojo:versions-maven-plugin:help"),
                unversioned.log());

        MavenBuild.Result declared = build.run("test-compile", "surefire:test", "-b", "mojoio-describe", "-Dmojoio.resolve=build",
                "-Dmojoio.describe=model.json", "-Dmaven.repo.local=" + build.emptyRepository());
        assertFalse(declared.log().contains("[mojo-io] REFUSED"), declared.log());
    }

    /**
     * A goal is checked in each project Maven runs it in. A reactor whose root declares the Versions plugin
     * and whose module, of no parent, does not, and comes after the root (Maven 3.9 resolves a prefix
     * with the reactor's first project): an aggregating goal, which Maven runs in the root alone
     * ({@code versions:set}), is fetched; one that does not aggregate
     * ({@code versions:display-dependency-updates}), which Maven runs in the module too, reading its prefix
     * from a repository there, is refused by name.
     */
    @Test
    void aGoalIsCheckedInEachProjectMavenRunsItIn() throws Exception {
        MavenBuild build = MavenBuild.checkout("exact-versions", "refused", "aggregating");
        Files.writeString(build.dir().resolve("pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example.refused</groupId>
                  <artifactId>root</artifactId>
                  <version>1.0.0</version>
                  <packaging>pom</packaging>
                  <modules><module>module</module></modules>
                  <build>
                    <plugins>
                      <plugin>
                        <groupId>org.codehaus.mojo</groupId>
                        <artifactId>versions-maven-plugin</artifactId>
                        <version>2.18.0</version>
                      </plugin>
                    </plugins>
                  </build>
                </project>
                """);
        Files.createDirectories(build.dir().resolve("module"));
        Files.writeString(build.dir().resolve("module/pom.xml"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example.refused</groupId>
                  <artifactId>module</artifactId>
                  <version>1.0.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>com.example.refused</groupId>
                      <artifactId>root</artifactId>
                      <version>1.0.0</version>
                      <type>pom</type>
                    </dependency>
                  </dependencies>
                </project>
                """);
        MavenBuild.Result aggregating = build.run("versions:set", "-DnewVersion=2.0.0", "-b", "mojoio-describe", "-Dmojoio.resolve=build",
                "-Dmojoio.describe=model.json", "-Dmaven.repo.local=" + build.emptyRepository());
        assertFalse(aggregating.log().contains("[mojo-io] REFUSED"), aggregating.log());
        MavenBuild.Result each = build.runAllowingFailure("versions:display-dependency-updates", "-b", "mojoio-describe", "-Dmojoio.resolve=build",
                "-Dmojoio.describe=model.json", "-Dmaven.repo.local=" + build.emptyRepository());
        assertNotEquals(0, each.exitCode(), each.log());
        assertTrue(each.log().contains("[mojo-io] REFUSED plugin-prefix: versions:display-dependency-updates"), each.log());
        assertTrue(each.log().contains("com.example.refused:module"), each.log());
    }

    /**
     * A fetch into the repository a person and other builds share is refused by name, before anything is
     * resolved: it would take out of it what they keep of when to ask again. The control: the same fetch
     * into a repository of its own is made, above.
     */
    @Test
    void aFetchIntoTheSharedRepositoryIsRefusedByName() throws Exception {
        MavenBuild build = MavenBuild.checkout("exact-versions", "refused", "shared");
        Path shared = Path.of(System.getProperty("user.home"), ".m2", "repository");
        Path marker = shared.resolve("dev/frontseat/mojoio/it/untouched/resolver-status.properties");
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, "kept\n");
        try {
            MavenBuild.Result result = build.runAllowingFailure("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build",
                    "-Dmojoio.describe=model.json", "-Dmaven.repo.local=" + shared);
            assertNotEquals(0, result.exitCode(), result.log());
            assertTrue(result.log().contains("[mojo-io] REFUSED shared-repository:"), result.log());
            assertTrue(Files.isRegularFile(marker), "what the shared repository keeps is left in it");
        } finally {
            MavenBuild.deleteTree(marker.getParent());
        }
    }

    @Test
    void aFetchCannotBorrowFromAnotherLocalRepository() throws Exception {
        MavenBuild build = MavenBuild.checkout("exact-versions", "refused", "chained");
        Path tail = Files.createDirectories(build.dir().resolveSibling("existing-tail"));
        var result = build.runAllowingFailure("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build", "-Dmojoio.describe=model.json",
                "-Dmaven.repo.local=" + build.emptyRepository(), "-Dmaven.repo.local.tail=" + tail);
        assertNotEquals(0, result.exitCode(), result.log());
        assertTrue(result.log().contains("REFUSED shared-repository:"), result.log());
    }

    @Test
    void aFetchPreservesAnExistingNonDefaultRepository() throws Exception {
        MavenBuild build = MavenBuild.checkout("exact-versions", "refused", "shared-custom");
        Path repository = build.emptyRepository();
        Path marker = repository.resolve("dev/example/resolver-status.properties");
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, "shared data");
        var attempt = build.runAllowingFailure("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build",
                "-Dmojoio.describe=model.json", "-Dmaven.repo.local=" + repository);
        assertNotEquals(0, attempt.exitCode(), attempt.log());
        assertTrue(attempt.log().contains("[mojo-io] REFUSED shared-repository:"), attempt.log());
        assertEquals("shared data", Files.readString(marker));
    }

    @Test
    void anInvalidModelLeavesNoReservation() throws Exception {
        MavenBuild build = MavenBuild.checkout("exact-versions", "model-reservation", "reactor");
        Path repository = build.emptyRepository();
        Path pom = build.dir().resolve("pom.xml");
        Files.writeString(pom, "<project>");
        String local = "-Dmaven.repo.local=" + repository;
        assertNotEquals(0, build.runAllowingFailure("validate", "-Dmojoio.resolve=build", local).exitCode());
        assertFalse(Files.exists(repository.resolve(".mojo-io-fetch")));
    }

    @Test
    void remoteParentAndImportedBomMustHaveFixedVersions() throws Exception {
        MavenBuild build = MavenBuild.checkout("exact-versions", "model-versions", "reactor");
        Path server = build.dir().resolveSibling("remote-models");
        String coordinates = "<groupId>dev.example</groupId><artifactId>model</artifactId><version>VERSION</version>";
        String header = "<project><modelVersion>4.0.0</modelVersion>";
        String remote = "<repositories><repository><id>models</id><url>" + server.toUri()
                + "</url><snapshots><enabled>true</enabled></snapshots></repository></repositories>";
        Path metadata = server.resolve("dev/example/model/maven-metadata.xml");
        Files.createDirectories(metadata.getParent());
        publishPomOrMetadata(metadata, "<metadata><groupId>dev.example</groupId><artifactId>model</artifactId>"
                + "<versioning><versions><version>1.0</version></versions></versioning></metadata>");
        for (String version : List.of("1.0", "1.0-SNAPSHOT", "[1.0,2.0)")) {
            String model = coordinates.replace("VERSION", version);
            Path published = server.resolve("dev/example/model/" + version + "/model-" + version + ".pom");
            if (!version.startsWith("[")) {
                Files.createDirectories(published.getParent());
                publishPomOrMetadata(published, header + model + "<packaging>pom</packaging></project>");
            }
            for (String use : List.of("<parent>" + model + "<relativePath/></parent>",
                    "<dependencyManagement><dependencies><dependency>" + model
                    + "<type>pom</type><scope>import</scope></dependency></dependencies></dependencyManagement>")) {
                Files.writeString(build.dir().resolve("pom.xml"), header + use
                        + "<groupId>dev.example</groupId><artifactId>consumer</artifactId><version>1</version>"
                        + "<packaging>pom</packaging>" + remote + "</project>");
                var run = build.runAllowingFailure("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build", "-Dmojoio.describe=model.json",
                        "-Dmaven.repo.local=" + build.emptyRepository());
                if (version.startsWith("[")) {
                    assertNotEquals(0, run.exitCode(), run.log());
                    boolean refusedByMaven = use.startsWith("<dependencyManagement>")
                            && run.log().contains("Non-resolvable import POM")
                            && run.log().contains("dev.example:model:pom:" + version);
                    assertTrue(refusedByMaven || run.log().contains("REFUSED floating-version: dev.example:model:" + version), run.log());
                } else if (version.endsWith("-SNAPSHOT")) {
                    assertNotEquals(0, run.exitCode(), run.log());
                    assertTrue(run.log().contains("REFUSED snapshot: dev.example:model:1.0-SNAPSHOT"), run.log());
                } else {
                    assertEquals(0, run.exitCode(), run.log());
                }
            }
        }
    }

    private static void publishPomOrMetadata(Path file, String content) throws Exception {
        byte[] bytes = content.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(file, bytes);
        Files.writeString(file.resolveSibling(file.getFileName() + ".sha1"),
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(bytes)));
    }

    private static void refused(String project, String reason) {
        MavenBuild build = MavenBuild.checkout(project, "refused", project);
        MavenBuild.Result result = build.runAllowingFailure("validate", "-b", "mojoio-describe", "-Dmojoio.resolve=build",
                "-Dmojoio.describe=model.json", "-Dmaven.repo.local=" + build.emptyRepository());
        assertNotEquals(0, result.exitCode(), result.log());
        assertTrue(result.log().contains("[mojo-io] REFUSED " + reason + ":"), project + "\n" + result.log());
    }


    private static JsonNode project(JsonNode model, String id) {
        for (JsonNode p : model.get("projects")) {
            if (p.get("id").asText().equals(id)) {
                return p;
            }
        }
        throw new AssertionError("no project " + id + " in " + model);
    }

    private static JsonNode resolved(JsonNode project, String coordinate) {
        for (JsonNode r : project.get("resolved")) {
            if (r.get("coordinate").asText().equals(coordinate)) {
                return r;
            }
        }
        throw new AssertionError("nothing resolved as " + coordinate + " in " + project.get("resolved"));
    }

    private static String sha256(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }
}
