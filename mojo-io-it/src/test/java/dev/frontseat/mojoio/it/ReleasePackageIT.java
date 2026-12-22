package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.Test;

/**
 * A build tool builds and keeps every project at {@code 0.0.0}, and releases by running Maven again from where a
 * project is packed, at the release's versions, over the state that build recorded. Held to a reference: one ordinary
 * {@code mvn deploy} with the same mapping. The projects: app, a Spring Boot archive, nests lib, and lib needs base.
 */
class ReleasePackageIT {

    private static final String TEST = "release-package";
    private static final String GROUP = "com/example/release";
    private static final String OMIT = "-Dmojoio.omit=org.apache.maven.plugins:maven-surefire-plugin:test";
    private static final String FLATTEN = "org.codehaus.mojo:flatten-maven-plugin:flatten";
    /** The goals bound before the cut that write the version. */
    private static final String RERUN = "-Dmojoio.rerun=" + FLATTEN
            + ",org.springframework.boot:spring-boot-maven-plugin:build-info"
            + ",org.apache.maven.plugins:maven-resources-plugin:resources";
    /** lib and app are released; base is not, and is read from a repository at the version last released. */
    private static final List<String> MAPPING = List.of("-Dmojoio.versions=lib=1.4.0,app=2.0.0",
            "-Dmojoio.released=base=1.2.0");

    /**
     * The projects of a release in one Maven, kept through {@code package}, named in the reverse of the order they
     * need each other in, and built in parallel: Maven orders them, so app nests the lib of this release. Nothing is
     * compiled, and what is deployed is what the reference deploys, byte for byte.
     */
    @Test
    void theProjectsOfAReleaseAreReleasedInOneMaven() throws IOException {
        String name = "one-maven";
        List<String> mapping = List.of("-Dmojoio.versions=base=1.2.0,lib=1.4.0,app=2.0.0");
        Path expected = reference(name, null, mapping, "base,lib,app");
        assertSaysItsVersions(expected);

        MavenBuild build = builtAtZero(name, null, "package");
        Map<String, String> classes = mainClasses(build.dir());
        assertEquals(3, classes.size(), classes.toString());
        Path staged = MavenBuild.emptyDir(TEST, name + "-staged");
        MavenBuild.Result release = build.run(slice("app,lib,base", "prepare-package", staged, mapping, RERUN, "-T4"));

        for (String goal : List.of("flatten", "resources", "deploy")) {
            assertTrue(ran(release, goal, "lib") && ran(release, goal, "app"), release.log());
        }
        assertFalse(ran(release, "compile", "\\w+") || ran(release, "testCompile", "\\w+"), release.log());
        assertEquals(classes, mainClasses(build.dir()));
        assertSameFiles(expected, staged);
    }

    /**
     * One Maven per project, in the order they need each other, over projects kept through their classes and cut where
     * their tests are compiled, with a project that is not released read from a repository: as the reference again. The
     * main classes are not compiled, and the projects a slice only reads run nothing.
     */
    @Test
    void eachProjectIsReleasedInAMavenOfItsOwn() throws IOException {
        String name = "one-by-one";
        Path released = earlierRelease(name);
        Path expected = reference(name, released, MAPPING, "lib,app");
        assertSaysItsVersions(expected);

        MavenBuild build = builtAtZero(name, released, "process-classes");
        Map<String, String> classes = mainClasses(build.dir());
        Path staged = MavenBuild.emptyDir(TEST, name + "-staged");
        for (String project : List.of("lib", "app")) {
            MavenBuild.Result slice = build.run(slice(project, "generate-test-sources", staged, MAPPING, RERUN));
            assertFalse(ran(slice, "compile", "\\w+"), slice.log());
            assertTrue(ran(slice, "testCompile", project), slice.log());
            assertFalse(Pattern.compile("--- .* @ (?!" + project + " )").matcher(slice.log()).find(), slice.log());
        }
        assertEquals(classes, mainClasses(build.dir()));
        assertSameFiles(expected, staged);
    }

    /**
     * A parent the published POMs keep (flatten resolves only the CI-friendly version) is released at a version of its
     * own, and named at it by lib's and app's POMs.
     */
    @Test
    void aParentThePublishedPomsKeepIsReleasedAtItsVersion() throws IOException {
        String name = "kept-parent";
        String kept = "-Dflatten.mode=resolveCiFriendliesOnly";
        List<String> mapping = List.of("-Dmojoio.versions=.=3.0.0,lib=1.4.0,app=2.0.0", "-Dmojoio.released=base=1.2.0");
        Path released = earlierRelease(name, kept);
        // All but base: named with its modules' parent, Maven 4 would select base with it.
        Path expected = reference(name, released, mapping, "!base", kept);
        String app = Files.readString(expected.resolve(GROUP).resolve("app/2.0.0/app-2.0.0.pom"));
        assertTrue(Pattern.compile("<parent>.*<artifactId>parent</artifactId>\\s*<version>3\\.0\\.0</version>.*</parent>"
                + ".*<artifactId>app</artifactId>\\s*<version>2\\.0\\.0</version>", Pattern.DOTALL).matcher(app).find(), app);

        MavenBuild build = builtAtZero(name, released, "process-classes", kept);
        Path staged = MavenBuild.emptyDir(TEST, name + "-staged");
        for (String project : List.of("parent", "lib", "app")) {
            build.run(slice(project, "prepare-package", staged, mapping, RERUN, kept));
        }
        assertSameFiles(expected, staged);
    }

    /**
     * The control of {@code mojoio.rerun}: with flatten alone named, what the other goals bound before the cut wrote
     * says the version it was built at, in the project's jar and in the jar of it another nests.
     */
    @Test
    void whatIsWrittenBeforeTheCutAndNotRunAgainSaysTheVersionItWasBuiltAt() throws IOException {
        String name = "early";
        MavenBuild build = builtAtZero(name, earlierRelease(name), "package");
        Path staged = MavenBuild.emptyDir(TEST, name + "-staged");
        build.run(slice("lib,app", "prepare-package", staged, MAPPING, "-Dmojoio.rerun=" + FLATTEN));

        Path app = staged.resolve(GROUP).resolve("app/2.0.0/app-2.0.0.jar");
        assertTrue(entry(app, "META-INF/MANIFEST.MF").contains("Implementation-Version: 2.0.0"));
        assertTrue(entry(app, "META-INF/build-info.properties").contains("build.version=0.0.0"));
        assertEquals("app.version=0.0.0", entry(app, "BOOT-INF/classes/app-version.properties").trim());
        assertEquals("lib.version=0.0.0", entry(bytes(app, "BOOT-INF/lib/lib-1.4.0.jar"), "lib-version.properties").trim());
    }

    /**
     * The POM flatten wrote at {@code 0.0.0}, replayed, would be deployed as the release's: refused by name before
     * anything runs. The control: with no mapping, the same run replays it, and passes.
     */
    @Test
    void aPomWrittenBeforeTheCutAtAnotherVersionIsRefused() throws IOException {
        String name = "early-pom";
        MavenBuild build = builtAtZero(name, earlierRelease(name), "package");
        Path staged = MavenBuild.emptyDir(TEST, name + "-staged");
        MavenBuild.Result refused = build.runAllowingFailure(slice("lib", "prepare-package", staged, MAPPING));
        assertNotEquals(0, refused.exitCode(), refused.log());
        assertTrue(refused.log().contains("[mojo-io] REFUSED version-mapping: the POM " + FLATTEN + "@flatten set for "
                + "com.example.release:lib, .flattened-pom.xml, says version 0.0.0, and the project is at 1.4.0"), refused.log());
        assertTrue(refused.log().contains("-Dmojoio.rerun=" + FLATTEN), refused.log());
        assertFalse(ran(refused, "jar", "lib"), refused.log());
        assertFalse(Files.exists(staged));

        build.run(slice("lib", "prepare-package", staged, List.of()));
    }

    /**
     * A change of the project no state holds (build-helper's add-resource) is said by the build that records it. A
     * release would lack it, and runs the goal again without being told. The control: with no mapping, the same run
     * says it is not replayed, and does not run it.
     */
    @Test
    void aGoalWhoseStateCannotBeReplayedRunsAgainInARelease() {
        MavenBuild build = MavenBuild.checkout("basic-multimodule", TEST, "unreplayable");
        String[] lib = {"package", "-Pmore-resources", "-pl", "lib-core", "-am", "-Dmojoio.only=lib-core", OMIT};
        MavenBuild.Result built = build.run(lib);
        assertTrue(built.log().contains("[mojo-io] INCOMPLETE org.codehaus.mojo:build-helper-maven-plugin:3.6.1:"
                + "add-resource@more-resources @ lib-core: execution changed project resources"), built.log());

        String cut = "-Dmojoio.from=prepare-package";
        MavenBuild.Result unmapped = build.run(with(lib, cut));
        assertTrue(unmapped.log().contains("[mojo-io] cannot replay org.codehaus.mojo:build-helper-maven-plugin:3.6.1:"
                + "add-resource@more-resources for lib-core: execution changed project resources"), unmapped.log());
        assertFalse(ran(unmapped, "add-resource", "lib-core"), unmapped.log());

        MavenBuild.Result released = build.run(with(lib, cut, "-Dmojoio.versions=.=2.0.0"));
        assertTrue(ran(released, "add-resource", "lib-core"), released.log());
        assertFalse(ran(released, "compile", "lib-core"), released.log());
        assertTrue(Files.isRegularFile(build.dir().resolve("lib-core/target/lib-core-2.0.0.jar")), released.log());
    }

    /**
     * A fetch for a build that ends in {@code deploy} ({@code mojoio.resolve=deploy}) resolves the plugins bound after
     * {@code verify}, Maven's install and deploy among them. The control: a fetch for a build resolves neither.
     */
    @Test
    void aFetchForAReleaseResolvesThePluginsBoundAfterVerify() {
        MavenBuild build = MavenBuild.checkout(TEST, TEST, "fetch");
        for (String resolve : List.of("build", "deploy")) {
            JsonNode model = ModelFile.describe(build, "-Dmojoio.resolve=" + resolve,
                    "-Dmaven.repo.local=" + build.emptyRepository(), "-pl", "lib", "-am", "validate");
            String resolved = ModelFile.project(model, "com.example.release:lib").get("resolved").toString();
            for (String plugin : List.of("install", "deploy")) {
                assertEquals(resolve.equals("deploy"),
                        resolved.contains("\"org.apache.maven.plugins:maven-" + plugin + "-plugin:"), resolve + ": " + resolved);
            }
        }
    }

    /** A build of every project at {@code 0.0.0}, a project at a time, as a tool that ends each at {@code last}. */
    private static MavenBuild builtAtZero(String name, Path released, String last, String... flags) {
        MavenBuild build = checkout(name, released);
        for (String project : List.of("parent", "base", "lib", "app")) {
            build.run(with(flags, last, "-pl", ":" + project, "-am", "-Dmojoio.only=" + project, OMIT));
        }
        return build;
    }

    /** The release of {@code projects} from {@code cut}, over what the build at {@code 0.0.0} left. */
    private static String[] slice(String projects, String cut, Path staged, List<String> mapping, String... flags) {
        List<String> args = new ArrayList<>(List.of("deploy", deployTo(staged), "-pl", ":" + projects.replace(",", ",:"),
                "-am", "-Dmojoio.only=" + projects, "-Dmojoio.from=" + cut, OMIT));
        args.addAll(mapping);
        return with(flags, args.toArray(String[]::new));
    }

    /** What one ordinary build of {@code projects} with the mapping deploys: what a release is held to. */
    private static Path reference(String name, Path released, List<String> mapping, String projects, String... flags) {
        Path staged = MavenBuild.emptyDir(TEST, name + "-reference-staged");
        List<String> args = new ArrayList<>(List.of("deploy", deployTo(staged), "-pl", projects, OMIT));
        args.addAll(mapping);
        checkout(name + "-reference", released).run(with(flags, args.toArray(String[]::new)));
        return staged;
    }

    /** A repository that holds base as it was last released, 1.2.0, and the parent it then had. */
    private static Path earlierRelease(String name, String... flags) {
        Path released = MavenBuild.emptyDir(TEST, name + "-released");
        MavenBuild.checkout(TEST, TEST, name + "-earlier").installingInto(released).run(with(flags, "install", "-pl",
                "base", "-am", "-Dmojoio.versions=.=1.0.0,base=1.2.0"));
        return released;
    }

    /** A checkout that installs into a repository of its own, and reads {@code released} besides, where there is one. */
    private static MavenBuild checkout(String name, Path released) {
        MavenBuild build = MavenBuild.checkout(TEST, TEST, name);
        return released == null ? build.installingInto(build.emptyRepository())
                : build.installingInto(build.emptyRepository(), released);
    }

    private static boolean maven4() {
        return System.getProperty("mojoio.it.expectMavenVersion", "").startsWith("4");
    }

    /**
     * The POM flatten wrote, where it is deployed: Maven 3.9's POM of the project; Maven 4's build POM, beside the
     * consumer POM Maven 4 makes of the mapped model, which keeps the parent.
     */
    private static Path flattened(Path group, String artifact, String version) {
        return group.resolve(artifact).resolve(version).resolve(artifact + "-" + version + (maven4() ? "-build" : "") + ".pom");
    }

    /** What the reference deploys says the release's versions wherever a version is said. */
    private static void assertSaysItsVersions(Path staged) throws IOException {
        Path group = staged.resolve(GROUP);
        Path app = group.resolve("app/2.0.0/app-2.0.0.jar");
        Path lib = group.resolve("lib/1.4.0/lib-1.4.0.jar");
        String appPom = Files.readString(flattened(group, "app", "2.0.0"));
        assertNames(appPom, "app", "2.0.0", "lib", "1.4.0");
        assertFalse(appPom.contains("<parent>"), appPom);
        assertNames(Files.readString(flattened(group, "lib", "1.4.0")), "lib", "1.4.0", "base", "1.2.0");
        if (maven4()) {
            // Maven 4's consumer POM names the release's versions too, and keeps the parent the mapping leaves.
            String consumer = Files.readString(group.resolve("app/2.0.0/app-2.0.0.pom"));
            assertTrue(Pattern.compile("<artifactId>app</artifactId>\\s*<version>2\\.0\\.0</version>").matcher(consumer).find(), consumer);
            assertTrue(Pattern.compile("<artifactId>lib</artifactId>\\s*<version>1\\.4\\.0</version>").matcher(consumer).find(), consumer);
        }
        assertNames(entry(app, "META-INF/maven/com.example.release/app/pom.xml"), "app", "2.0.0", "lib", "1.4.0");
        assertTrue(entry(app, "META-INF/maven/com.example.release/app/pom.properties").contains("version=2.0.0"));
        assertTrue(entry(app, "META-INF/MANIFEST.MF").contains("Implementation-Version: 2.0.0"));
        assertTrue(entry(app, "META-INF/build-info.properties").contains("build.version=2.0.0"));
        assertEquals("app.version=2.0.0", entry(app, "BOOT-INF/classes/app-version.properties").trim());
        byte[] nestedLib = bytes(app, "BOOT-INF/lib/lib-1.4.0.jar");
        assertArrayEquals(Files.readAllBytes(lib), nestedLib);
        assertTrue(entry(nestedLib, "META-INF/maven/com.example.release/lib/pom.properties").contains("version=1.4.0"));
        assertEquals("lib.version=1.4.0", entry(nestedLib, "lib-version.properties").trim());
        assertTrue(entry(bytes(app, "BOOT-INF/lib/base-1.2.0.jar"), "META-INF/maven/com.example.release/base/pom.properties")
                .contains("version=1.2.0"));
        try (ZipFile sources = new ZipFile(group.resolve("app/2.0.0/app-2.0.0-sources.jar").toFile())) {
            assertTrue(sources.getEntry("sample/release/app/App.java") != null);
        }
    }

    /** A POM that says {@code artifact} at {@code version} and depends on {@code on} at {@code onVersion}. */
    private static void assertNames(String pom, String artifact, String version, String on, String onVersion) {
        assertTrue(Pattern.compile("<artifactId>" + artifact + "</artifactId>\\s*<version>" + Pattern.quote(version)
                + "</version>").matcher(pom).find(), pom);
        assertTrue(Pattern.compile("<artifactId>" + on + "</artifactId>\\s*<version>" + Pattern.quote(onVersion)
                + "</version>").matcher(pom).find(), pom);
        assertFalse(pom.contains("0.0.0"), pom);
    }

    /** Every jar and POM {@code expected} holds is in {@code actual}, with the same bytes, and no other is. */
    private static void assertSameFiles(Path expected, Path actual) throws IOException {
        Map<String, String> want = artifacts(expected);
        assertFalse(want.isEmpty());
        assertEquals(want, artifacts(actual));
    }

    /** The jars and POMs beneath {@code repository}, by path, each with the hash of its bytes. */
    private static Map<String, String> artifacts(Path repository) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> files = Files.walk(repository)) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(f -> f.toString().endsWith(".jar") || f.toString().endsWith(".pom")).toList()) {
                out.put(repository.relativize(file).toString(), sha256(Files.readAllBytes(file)));
            }
        }
        return out;
    }

    /** Each class file of the projects' main classes, with the hash of its bytes and when it was last written. */
    private static Map<String, String> mainClasses(Path checkout) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> files = Files.walk(checkout)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".class"))
                    .filter(f -> checkout.relativize(f).toString().contains("target/classes/")).toList()) {
                out.put(checkout.relativize(file).toString(), sha256(Files.readAllBytes(file)) + " @ "
                        + Files.getLastModifiedTime(file).toMillis());
            }
        }
        return out;
    }

    /**
     * Whether Maven ran {@code goal} in {@code project} (a pattern), by the banner it logs as it starts a mojo:
     * {@code --- compiler:3.13.0:compile (default-compile) @ lib ---}.
     */
    private static boolean ran(MavenBuild.Result result, String goal, String project) {
        return Pattern.compile("--- [\\w.-]+:[\\w.-]+:" + goal + " \\([^)]*\\) @ " + project + " ---")
                .matcher(result.log()).find();
    }

    private static String deployTo(Path repository) {
        return "-DaltDeploymentRepository=local::" + repository.toUri();
    }

    private static String[] with(String[] flags, String... more) {
        List<String> all = new ArrayList<>(List.of(more));
        all.addAll(List.of(flags));
        return all.toArray(String[]::new);
    }

    private static String entry(Path jar, String name) throws IOException {
        return new String(bytes(jar, name), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(Path jar, String name) throws IOException {
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry entry = zip.getEntry(name);
            assertTrue(entry != null, name + " in " + jar);
            return zip.getInputStream(entry).readAllBytes();
        }
    }

    /** An entry of a jar held in memory: one nested in another. */
    private static String entry(byte[] jar, String name) throws IOException {
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(jar))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (entry.getName().equals(name)) {
                    return new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError(name + " in a nested jar");
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new UncheckedIOException(new IOException(e));
        }
    }
}
