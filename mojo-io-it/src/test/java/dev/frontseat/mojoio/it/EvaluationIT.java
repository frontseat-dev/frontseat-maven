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
 * What a build system that runs Maven where nothing can be downloaded is told by the graph: where each
 * project's graph is wanted, whether a test execution is skipped, and every artifact the build resolves,
 * with where it came from and its checksum, so that one online run fetches all an offline build reads.
 */
class EvaluationIT {

    private static final String PROJECT = "frontseat-evaluation";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** The same graph is written to every file named, so each project of a reactor can be given one. */
    @Test
    void theGraphIsWrittenToEachFileNamed() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "graph-files", "a");
        build.run("verify", "-Dmojoio.graph.output=graph.json,lib/graph.json,app/graph.json");
        String root = Files.readString(build.dir().resolve("graph.json"));
        assertEquals(root, Files.readString(build.dir().resolve("lib/graph.json")));
        assertEquals(root, Files.readString(build.dir().resolve("app/graph.json")));
        JsonNode app = project(JSON.readTree(root), "com.example.evaluation:app");
        assertEquals("{projectRoot}/target", app.get("buildDirectory").asText());
    }

    /**
     * A test execution says whether it is skipped: by a property its POM sets, it is; with nothing set,
     * it is not; where a mojo before it may set the property when the build runs, nobody can say.
     */
    @Test
    void aTestExecutionSaysWhetherItIsSkipped() throws Exception {
        MavenBuild build = MavenBuild.checkout(PROJECT, "skip", "a");
        build.run("verify", "-Dmojoio.graph.output=graph.json");
        JsonNode graph = JSON.readTree(build.dir().resolve("graph.json").toFile());
        assertEquals("true", surefire(graph, "skipped").get("skip").asText());
        assertEquals("false", surefire(graph, "lib").get("skip").asText());
        assertTrue(surefire(graph, "skipped-at-runtime").get("skip").isNull(),
                "a property read from a file by an earlier mojo decides it");
        // As Maven decides it when the build runs.
        MavenBuild.Result run = build.run("verify");
        assertTrue(run.log().contains("Tests are skipped."), run.log());
    }

    /**
     * Resolving online writes every artifact each project's build resolves, with the repository it came
     * from and its sha256, and leaves in the local repository all that an offline build then reads: the
     * test provider surefire resolves only when tests run among it. The control: the graph alone, which
     * resolves nothing, leaves too little for the same offline build.
     */
    @Test
    void whatTheBuildResolvesIsWrittenAndFetchedForAnOfflineBuild() throws Exception {
        MavenBuild online = MavenBuild.checkout(PROJECT, "resolve", "online");
        Path fetched = online.dir().resolveSibling("fetched");
        MavenBuild.deleteTree(fetched);
        online.run("verify", "-Dmojoio.resolve=true", "-Dmojoio.graph.output=graph.json",
                "-Dmaven.repo.local=" + fetched);
        JsonNode lib = project(JSON.readTree(online.dir().resolve("graph.json").toFile()), "com.example.evaluation:lib");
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
        dry.run("verify", "-Dmojoio.graph.output=graph.json", "-Dmaven.repo.local=" + described);
        MavenBuild control = MavenBuild.checkout(PROJECT, "resolve", "control");
        Path controlOwn = control.dir().resolveSibling("control-repository");
        MavenBuild.deleteTree(controlOwn);
        MavenBuild.Result failed = control.runAllowingFailure("-o", "verify",
                "-Dmaven.repo.local=" + controlOwn, "-Dmaven.repo.local.tail=" + described);
        assertNotEquals(0, failed.exitCode(), failed.log());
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
        online.run("verify", "-Dmojoio.resolve=true", "-Dmojoio.graph.output=graph.json",
                "-Dmaven.repo.local=" + fetched);
        JsonNode lib = project(JSON.readTree(online.dir().resolve("graph.json").toFile()), "com.example.evaluation:lib");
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
        MavenBuild.Result resolved = online.runAllowingFailure("verify", "-Dmojoio.resolve=true",
                "-Dmojoio.graph.output=graph.json", "-Dmaven.repo.local=" + fetched);
        assertEquals(0, resolved.exitCode(), resolved.log());
        JsonNode project = project(JSON.readTree(online.dir().resolve("graph.json").toFile()),
                "com.example.samples:it-hooks");
        JsonNode provider = resolved(project, "org.apache.maven.surefire:surefire-junit-platform:jar:3.5.3");
        assertEquals("test-provider", provider.get("for").asText());
        assertEquals("org.apache.maven.plugins:maven-failsafe-plugin", provider.get("via").asText());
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
     * and that a lookup failed, and of Tycho's HTTP cache, which writes when each answer came. A fetch
     * holds what Tycho reads while it builds, beyond what Maven's resolver resolves: the bundles of its
     * target platform from p2 (tycho-p2 requires one), with their sources and the framework's fragments,
     * and the specification packages Tycho puts on a bundle's classpath (OSGi's annotations), so an
     * offline build of what was fetched is built with nothing missing. The control: Maven's resolver
     * itself writes the date into each {@code _remote.repositories}, which the fetch takes out.
     */
    @Test
    void twoFetchesOfTheSamePomsLeaveTheSameBytes() throws Exception {
        for (String project : List.of(PROJECT, "tycho-bundles", "tycho-p2")) {
            Map<String, String> first = fetched(project, "first");
            Map<String, String> second = fetched(project, "second");
            assertEquals(first, second, project);
            assertTrue(first.keySet().stream().anyMatch(f -> f.endsWith("_remote.repositories")), project);
            assertTrue(first.keySet().stream().noneMatch(f -> f.endsWith(".lastUpdated")
                    || f.endsWith("resolver-status.properties") || f.startsWith(".meta/prefixes-")), project);
        }
        Path work = Path.of(System.getProperty("mojoio.it.work")).resolve("same-bytes");
        Map<String, String> p2 = files(work.resolve("tycho-p2-first-repository"));
        assertTrue(p2.keySet().stream().anyMatch(f -> f.contains("org.eclipse.equinox.common.source") && f.endsWith(".jar")),
                "a bundle of the p2 repository is fetched with its source: " + p2.keySet());
        assertTrue(p2.keySet().stream().anyMatch(f -> f.startsWith(".cache/tycho/") && f.endsWith(".headers")),
                "Tycho's cache is among what is fetched: " + p2.keySet());
        for (String project : List.of("tycho-bundles", "tycho-p2")) {
            MavenBuild offline = MavenBuild.checkout(project, "same-bytes", project + "-offline");
            MavenBuild.Result built = offline.run("-o", "verify",
                    "-Dmaven.repo.local=" + work.resolve(project + "-first-repository"));
            assertTrue(built.log().contains("Tests run: 1, Failures: 0"), built.log());
            assertFalse(built.log().contains("classpath might be incomplete"), project + "\n" + built.log());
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
        online.run("verify", "-Dmojoio.resolve=true", "-Dmojoio.graph.output=graph.json",
                "-Dmaven.repo.local=" + repository);
        return files(repository);
    }

    /** Each file of {@code repository}, by its path in it, with its sha256. */
    private static Map<String, String> files(Path repository) throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> files = Files.walk(repository)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                out.put(repository.relativize(f).toString(), sha256(f));
            }
        }
        return out;
    }

    /**
     * What Tycho reads that a fetch cannot hold is refused by name, one fetch made online and each other
     * offline, from a copy of what it left:
     * <ul>
     *   <li>a Tycho goal that resolves, as it runs, what no fetch is told of, before anything is fetched
     *       for its project: here the OSGi runtime tycho-surefire's plugin-test runs the tests in;</li>
     *   <li>a package Tycho adds to a bundle's classpath that it could not resolve, which Tycho itself
     *       only warns of: here the versioning annotations it adds to every bundle, taken out of the
     *       repository.</li>
     * </ul>
     * The controls: the same goal skipped is fetched, online, and fetched again offline from all it left.
     */
    @Test
    void whatTychoReadsThatAFetchCannotHoldIsRefusedByName() throws Exception {
        MavenBuild online = tychoTest("online", true);
        Path fetched = online.dir().resolveSibling("fetched");
        MavenBuild.deleteTree(fetched);
        MavenBuild.Result made = online.run("verify", "-Dmojoio.resolve=true", "-Dmojoio.graph.output=graph.json",
                "-Dmaven.repo.local=" + fetched);
        assertFalse(made.log().contains("[mojo-io] REFUSED"), made.log());

        MavenBuild goal = tychoTest("goal", false);
        MavenBuild.Result runtime = goal.runAllowingFailure("-o", "verify", "-Dmojoio.resolve=true",
                "-Dmojoio.graph.output=graph.json", "-Dmaven.repo.local=" + copy(fetched, goal.dir().resolveSibling("goal-repository")));
        assertNotEquals(0, runtime.exitCode(), runtime.log());
        assertTrue(runtime.log().contains("[mojo-io] REFUSED tycho-goal:"), runtime.log());
        assertTrue(runtime.log().contains("tycho-surefire-plugin:plugin-test"), runtime.log());

        MavenBuild without = tychoTest("without", true);
        Path missing = copy(fetched, without.dir().resolveSibling("without-repository"));
        MavenBuild.deleteTree(missing.resolve("org/osgi/org.osgi.annotation.versioning"));
        MavenBuild.Result unresolved = without.runAllowingFailure("-o", "verify", "-Dmojoio.resolve=true",
                "-Dmojoio.graph.output=graph.json", "-Dmaven.repo.local=" + missing);
        assertNotEquals(0, unresolved.exitCode(), unresolved.log());
        assertTrue(unresolved.log().contains("[mojo-io] REFUSED tycho:"), unresolved.log());
        assertTrue(unresolved.log().contains("org.osgi.annotation.versioning"), unresolved.log());

        MavenBuild again = tychoTest("again", true);
        MavenBuild.Result whole = again.run("-o", "verify", "-Dmojoio.resolve=true", "-Dmojoio.graph.output=graph.json",
                "-Dmaven.repo.local=" + copy(fetched, again.dir().resolveSibling("again-repository")));
        assertFalse(whole.log().contains("[mojo-io] REFUSED"), whole.log());
    }

    /**
     * tycho-bundles with tycho-surefire's plugin-test bound in its first bundle, skipped or not, and
     * without its p2 repository, which neither bundle requires anything of.
     */
    private static MavenBuild tychoTest(String which, boolean skip) throws Exception {
        MavenBuild build = MavenBuild.checkout("tycho-bundles", "tycho-refused", which);
        Path parent = build.dir().resolve("pom.xml");
        String root = Files.readString(parent);
        assertTrue(root.contains("<repositories>"), root);
        Files.writeString(parent, root.substring(0, root.indexOf("  <repositories>"))
                + root.substring(root.indexOf("</repositories>") + "</repositories>\n".length()));
        Path pom = build.dir().resolve("greeting/pom.xml");
        String greeting = Files.readString(pom);
        assertTrue(greeting.contains("</project>"), greeting);
        Files.writeString(pom, greeting.replace("</project>", """
                  <build>
                    <plugins>
                      <plugin>
                        <groupId>org.eclipse.tycho</groupId>
                        <artifactId>tycho-surefire-plugin</artifactId>
                        <version>5.0.1</version>
                        <configuration><skipITs>%s</skipITs></configuration>
                        <executions><execution><id>runtime</id><goals><goal>plugin-test</goal></goals></execution></executions>
                      </plugin>
                    </plugins>
                  </build>
                </project>
                """.formatted(skip)));
        return build;
    }

    /** A copy of {@code source} at {@code target}, made anew. */
    private static Path copy(Path source, Path target) throws Exception {
        MavenBuild.deleteTree(target);
        try (Stream<Path> files = Files.walk(source)) {
            for (Path f : files.toList()) {
                Path to = target.resolve(source.relativize(f).toString());
                if (Files.isDirectory(f)) {
                    Files.createDirectories(to);
                } else {
                    Files.copy(f, to);
                }
            }
        }
        return target;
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
        MavenBuild.Result result = exact.run("verify", "-Dmojoio.resolve=true", "-Dmojoio.graph.output=graph.json",
                "-Dmaven.repo.local=" + repository(exact));
        assertFalse(result.log().contains("[mojo-io] REFUSED"), result.log());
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
            MavenBuild.Result result = build.runAllowingFailure("verify", "-Dmojoio.resolve=true",
                    "-Dmojoio.graph.output=graph.json", "-Dmaven.repo.local=" + shared);
            assertNotEquals(0, result.exitCode(), result.log());
            assertTrue(result.log().contains("[mojo-io] REFUSED shared-repository:"), result.log());
            assertTrue(Files.isRegularFile(marker), "what the shared repository keeps is left in it");
        } finally {
            MavenBuild.deleteTree(marker.getParent());
        }
    }

    private static void refused(String project, String reason) {
        MavenBuild build = MavenBuild.checkout(project, "refused", project);
        MavenBuild.Result result = build.runAllowingFailure("verify", "-Dmojoio.resolve=true",
                "-Dmojoio.graph.output=graph.json", "-Dmaven.repo.local=" + repository(build));
        assertNotEquals(0, result.exitCode(), result.log());
        assertTrue(result.log().contains("[mojo-io] REFUSED " + reason + ":"), project + "\n" + result.log());
    }

    /** An empty repository of the fetch's own, beside its checkout. */
    private static Path repository(MavenBuild build) {
        Path repository = build.dir().resolveSibling(build.dir().getFileName() + "-repository");
        MavenBuild.deleteTree(repository);
        return repository;
    }

    private static JsonNode project(JsonNode graph, String id) {
        for (JsonNode p : graph.get("projects")) {
            if (p.get("id").asText().equals(id)) {
                return p;
            }
        }
        throw new AssertionError("no project " + id + " in " + graph);
    }

    private static JsonNode surefire(JsonNode graph, String artifactId) {
        for (JsonNode e : project(graph, "com.example.evaluation:" + artifactId).get("executions")) {
            if (e.get("plugin").asText().equals("org.apache.maven.plugins:maven-surefire-plugin")) {
                return e;
            }
        }
        throw new AssertionError("no surefire execution in " + artifactId);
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
