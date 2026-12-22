package dev.frontseat.mojoio.it;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.jar.JarFile;
import java.util.stream.Stream;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

/**
 * A release's versions, mapped before Maven reads the reactor ({@code mojoio.versions}, {@code mojoio.released},
 * {@code mojoio.versions.of}, {@code mojoio.reactors}): each place of a POM that names a mapped project at its
 * present version, as Maven evaluates it there, says the new version literally; properties, outside coordinates
 * and deliberate older references are left alone. What Maven installs is the POM written so (Maven 3.9), or its
 * build POM, and a consumer POM made of the mapped model (Maven 4).
 */
class VersionMappingIT {

    private static boolean maven4() {
        return System.getProperty("mojoio.it.expectMavenVersion", "").startsWith("4");
    }

    /** The POM Maven installed as the project's file: Maven 3.9's POM, Maven 4's build POM. */
    private static Path installed(Path repository, String groupPath, String artifactId, String version) {
        return repository.resolve(groupPath).resolve(artifactId).resolve(version)
                .resolve(artifactId + "-" + version + (maven4() ? "-build" : "") + ".pom");
    }

    @Test
    void aReleaseCopiesTheMappedPomBeforeSessionCleanup() throws IOException {
        MavenBuild build = MavenBuild.checkout("basic-multimodule", "version-mapping", "release-files");
        Path lib = build.dir().resolve("lib-core");
        String source = Files.readString(lib.resolve("pom.xml"));
        build.run("package", "-DskipTests", "-pl", "lib-core", "-am", "-Dmojoio.only=com.example.samples:lib-core",
                "-Dmojoio.versions=.=1.4.0", "-Dmojoio.release.version=1.4.0",
                "-Dmojoio.release.pom=released/lib-core.pom", "-Dmojoio.release.artifact=released/lib-core.jar");
        String pom = Files.readString(build.dir().resolve("released/lib-core.pom"));
        assertTrue(pom.contains("<version>1.4.0</version>"), pom);
        assertFalse(pom.contains("<version>1.0.0-SNAPSHOT</version>"), pom);
        assertTrue(Files.isRegularFile(build.dir().resolve("released/lib-core.jar")));
        assertEquals(source, Files.readString(lib.resolve("pom.xml")));
        assertFalse(Files.exists(lib.resolve(".mojo-io-pom.xml")));
    }

    /**
     * Resource filtering runs before the split. Both invocations need the same mapping, since packaging
     * replays compilation and carries the filtered file into the jar. A literal matching the old version stays.
     */
    @Test
    void aSplitBuildFiltersResourcesAtTheMappedVersion() throws IOException {
        MavenBuild build = MavenBuild.checkout("basic-multimodule", "version-mapping", "split");
        String mapping = "-Dmojoio.versions=.=1.4.0";
        String only = "-Dmojoio.only=com.example.samples:lib-core";
        Path lib = build.dir().resolve("lib-core");
        Path resource = lib.resolve("src/main/resources/greeting.properties");
        Files.writeString(resource, Files.readString(resource) + "\nprotocol=1.0.0-SNAPSHOT\n");

        build.run("-pl", "lib-core", "-am", only, mapping, "process-classes");
        MavenBuild.Result packaged = build.run("-pl", "lib-core", "-am", only, mapping,
                "-Dmojoio.from=generate-test-sources", "-DskipTests", "package");
        assertTrue(packaged.log().contains("FROM  maven-compiler-plugin:compile@default-compile"), packaged.log());
        try (JarFile jar = new JarFile(lib.resolve("target/lib-core-1.4.0.jar").toFile());
                InputStream in = jar.getInputStream(jar.getJarEntry("greeting.properties"))) {
            Properties values = new Properties();
            values.load(in);
            assertEquals("1.4.0", values.getProperty("version"));
            assertEquals("1.0.0-SNAPSHOT", values.getProperty("protocol"));
        }
    }

    /**
     * Two units of one reactor: the parent's directory at 1.4.0 (the parent, a BOM, a library that inherits its
     * version) and app at 2.0.0. Every place that names a reactor project at its present version takes its new
     * one: the parent, a BOM imported by a property, a profile's own property, a plugin, managed plugins and a
     * plugin's dependencies; the properties, an outside coordinate, a deliberate 1.2.0 and a reference through
     * a property a profile sets to 1.2.0 are left alone. What is installed is the POM's text with those places
     * changed and nothing else; on Maven 4, the consumer POM says the same.
     */
    @Test
    void twoUnitsOfOneReactorAreInstalledAtTheirVersions() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping", "version-mapping", "two-units");
        Path repository = build.emptyRepository();
        build.installingInto(repository).run("install", "-Dmojoio.versions=.=1.4.0,app=2.0.0");
        String group = "com/example/mapping";

        Pom parent = Pom.of(installed(repository, group, "parent", "1.4.0"));
        parent.says("/project/version", "1.4.0");
        parent.says("/project/properties/shared.version", "1.3.0-SNAPSHOT");
        parent.says("/project/build/pluginManagement/plugins/plugin[artifactId='lib']/version", "1.4.0");
        parent.says("/project/build/pluginManagement/plugins/plugin[artifactId='maven-antrun-plugin']/dependencies"
                + "/dependency[artifactId='lib']/version", "1.4.0");
        parent.says("/project/build/pluginManagement/plugins/plugin[artifactId='maven-antrun-plugin']/dependencies"
                + "/dependency[artifactId='bom']/version", "1.4.0");

        Pom bom = Pom.of(installed(repository, group, "bom", "1.4.0"));
        bom.says("/project/parent/version", "1.4.0");
        bom.says("/project/dependencyManagement/dependencies/dependency[artifactId='lib']/version", "1.4.0");

        // The library's text, its parent's version alone changed.
        Path lib = installed(repository, group, "lib", "1.4.0");
        assertEquals(Files.readString(build.dir().resolve("lib/pom.xml")).replace("1.3.0-SNAPSHOT", "1.4.0"),
                Files.readString(lib));
        Pom.of(lib).saysNothingAt("/project/version");

        Path appPom = installed(repository, group, "app", "2.0.0");
        Pom app = Pom.of(appPom);
        app.says("/project/parent/version", "1.4.0");
        app.says("/project/version", "2.0.0");
        app.says("/project/dependencyManagement/dependencies/dependency[artifactId='bom']/version", "1.4.0");
        String extra = "/project/profiles/profile[id='extra']";
        app.says(extra + "/properties/lib.v", "1.3.0-SNAPSHOT");
        app.says(extra + "/dependencyManagement/dependencies/dependency[artifactId='lib']/version", "1.4.0");
        app.says(extra + "/dependencies/dependency[artifactId='lib']/version", "1.2.0");
        app.says(extra + "/dependencies/dependency[artifactId='thing']/version", "1.3.0-SNAPSHOT");
        app.says(extra + "/build/plugins/plugin[artifactId='lib']/version", "1.4.0");
        app.says(extra + "/build/pluginManagement/plugins/plugin/dependencies/dependency/version", "1.4.0");
        app.says("/project/profiles/profile[id='older']/dependencies/dependency/version", "${shared.version}");
        String text = Files.readString(appPom);
        assertTrue(text.contains("<!-- The BOM, imported by a property the parent holds. -->"), text);

        Path installedGroup = repository.resolve(group);
        if (maven4()) {
            Pom consumer = Pom.of(installedGroup.resolve("app/2.0.0/app-2.0.0.pom"));
            consumer.says("/project/version", "2.0.0");
            consumer.says("/project/parent/version", "1.4.0");
            consumer.says("/project/dependencyManagement/dependencies/dependency[artifactId='bom']/version", "1.4.0");
        }
        for (String file : new String[] {"parent/1.4.0/parent-1.4.0.pom", "bom/1.4.0/bom-1.4.0.pom",
                "lib/1.4.0/lib-1.4.0.jar", "app/2.0.0/app-2.0.0.jar"}) {
            assertTrue(Files.isRegularFile(installedGroup.resolve(file)), file);
        }
        try (JarFile jar = new JarFile(installedGroup.resolve("app/2.0.0/app-2.0.0.jar").toFile())) {
            try (InputStream in = jar.getInputStream(jar.getEntry("META-INF/maven/com.example.mapping/app/pom.properties"))) {
                assertTrue(new String(in.readAllBytes()).contains("version=2.0.0"));
            }
        }
        assertFalse(Files.exists(installedGroup.resolve("app/0.9.0-SNAPSHOT")));
        assertFalse(Files.exists(installedGroup.resolve("lib/1.3.0-SNAPSHOT")));
        assertNothingWrittenIn(build.dir());
    }

    /**
     * {@code ${revision}} with no flatten, on a parent that is also the BOM: every place that says it takes the
     * version literally, and the property is left as it is.
     */
    @Test
    void aCiFriendlyVersionOfABomThatIsAParentIsMapped() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-revision", "version-mapping", "revision");
        Path repository = build.emptyRepository();
        build.installingInto(repository).run("install", "-Dmojoio.versions=.=1.4.0");

        String group = "com/example/revision";
        Pom root = Pom.of(installed(repository, group, "root", "1.4.0"));
        root.says("/project/version", "1.4.0");
        root.says("/project/properties/revision", "1.0.0-SNAPSHOT");
        root.says("/project/dependencyManagement/dependencies/dependency/version", "1.4.0");
        Pom.of(installed(repository, group, "child", "1.4.0")).says("/project/parent/version", "1.4.0");
        assertTrue(Files.isRegularFile(repository.resolve(group).resolve("child/1.4.0/child-1.4.0.jar")));
    }

    /** A parent outside the reactor at a released version, as Apache Commons' is, is left alone. */
    @Test
    void aParentOutsideTheReactorIsLeftAlone() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-outside", "version-mapping", "outside");
        Path repository = build.emptyRepository();
        build.installingInto(repository).run("install", "-Dmojoio.versions=.=1.4.0");
        Pom written = Pom.of(installed(repository, "com/example/outside", "single", "1.4.0"));
        written.says("/project/version", "1.4.0");
        written.says("/project/parent/version", "33");
    }

    /**
     * A unit that does not move ({@code mojoio.released}) is referenced at the version it was released at: by a
     * dependency and by a build extension, which Maven loads from the repository at that version, never at the
     * version written. Its own POM in the reactor names the parent that moves at its new version, and keeps the
     * version it inherited.
     */
    @Test
    void aUnitThatDoesNotMoveIsReferencedAtItsReleasedVersion() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-released", "version-mapping", "released");
        Path repository = build.emptyRepository();
        MavenBuild installing = build.installingInto(repository);
        installing.run("install", "-N", "-Dmojoio.versions=.=1.2.0");
        installing.at(build.dir().resolve("tool")).run("install", "-Dmojoio.versions=.=1.2.0",
                "-Dmojoio.versions.of=com.example.released:root:1.3.0-SNAPSHOT=1.2.0");
        assertTrue(Files.isRegularFile(repository.resolve("com/example/released/tool/1.2.0/tool-1.2.0.jar")));

        installing.run("install", "-Dmojoio.versions=.=1.4.0", "-Dmojoio.released=tool=1.2.0");
        String group = "com/example/released";
        Pom app = Pom.of(installed(repository, group, "app", "1.4.0"));
        app.says("/project/parent/version", "1.4.0");
        app.says("/project/dependencies/dependency/version", "1.2.0");
        app.says("/project/build/extensions/extension/version", "1.2.0");
        Pom tool = Pom.of(installed(repository, group, "tool", "1.3.0-SNAPSHOT"));
        tool.says("/project/parent/version", "1.4.0");
        tool.says("/project/version", "1.3.0-SNAPSHOT");
        assertTrue(Files.isRegularFile(repository.resolve(group).resolve("app/1.4.0/app-1.4.0.jar")));
    }

    /**
     * Another reactor's parent and BOM, of another repository ({@code mojoio.versions.of}): read as written at
     * their old coordinates before the build, and at their new ones by it, from one chain of repositories.
     */
    @Test
    void anotherReactorsParentAndBomAreMappedByTheirCoordinates() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-reactors", "version-mapping", "versions-of");
        Path written = MavenBuild.emptyDir("version-mapping", "versions-of-written");
        Path staged = MavenBuild.emptyDir("version-mapping", "versions-of-staged");
        MavenBuild a = build.at(build.dir().resolve("a"));
        a.installingInto(written).run("install");
        a.installingInto(staged).run("install", "-Dmojoio.versions=.=1.4.0");

        Path repository = build.emptyRepository();
        build.at(build.dir().resolve("b")).installingInto(repository, staged, written).run("install",
                "-Dmojoio.versions=.=3.0.0",
                "-Dmojoio.versions.of=com.example.other:parent:1.3.0-SNAPSHOT=1.4.0,"
                        + "com.example.other:bom:1.3.0-SNAPSHOT=1.4.0,com.example.other:lib:1.3.0-SNAPSHOT=1.4.0");
        Pom b = Pom.of(installed(repository, "com/example/other", "b-app", "3.0.0"));
        b.says("/project/parent/version", "1.4.0");
        b.says("/project/version", "3.0.0");
        b.says("/project/dependencyManagement/dependencies/dependency/version", "1.4.0");
        assertTrue(Files.isRegularFile(repository.resolve("com/example/other/b-app/3.0.0/b-app-3.0.0.jar")));
    }

    /**
     * Another reactor of the same repository ({@code mojoio.reactors}) is read as written from its source: the
     * directories it is in map it as they map this one's, and its parent is read from its source at the new
     * version.
     */
    @Test
    void anotherReactorOfTheSameRepositoryIsReadFromItsSource() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-reactors", "version-mapping", "reactors");
        Path staged = MavenBuild.emptyDir("version-mapping", "reactors-staged");
        build.at(build.dir().resolve("a")).installingInto(staged).run("install", "-Dmojoio.versions=.=1.4.0");

        Path repository = build.emptyRepository();
        build.at(build.dir().resolve("c")).installingInto(repository, staged).run("install",
                "-Dmojoio.reactors=../a", "-Dmojoio.versions=../a=1.4.0,.=3.0.0");
        Pom c = Pom.of(installed(repository, "com/example/other", "c-app", "3.0.0"));
        c.says("/project/parent/version", "1.4.0");
        c.says("/project/version", "3.0.0");
        c.says("/project/dependencyManagement/dependencies/dependency/version", "1.4.0");
        assertTrue(Files.isRegularFile(repository.resolve("com/example/other/c-app/3.0.0/c-app-3.0.0.jar")));
    }

    /**
     * A project released at a version that is no SNAPSHOT, whose POM still names a SNAPSHOT, is refused by name
     * before anything runs, as Maven's release plugin refuses one.
     */
    @Test
    void aReleaseThatNamesASnapshotIsRefusedByName() {
        MavenBuild build = MavenBuild.checkout("version-mapping", "version-mapping", "snapshot");
        MavenBuild.Result refused = build.installingInto(build.emptyRepository())
                .runAllowingFailure("package", "-Dmojoio.versions=app=2.0.0");
        assertNotEquals(0, refused.exitCode(), refused.log());
        assertTrue(refused.log().contains("[mojo-io] REFUSED snapshot-reference: the project com.example.mapping:app "
                + "is released at 2.0.0, and its POM names com.example.mapping:parent:1.3.0-SNAPSHOT (its parent)"),
                refused.log());
        assertFalse(Files.exists(build.dir().resolve("app/target/classes")), refused.log());
    }

    /** The control: the same project mapped to a SNAPSHOT is built. */
    @Test
    void aSnapshotMappedBesideSnapshotsIsBuilt() {
        MavenBuild build = MavenBuild.checkout("version-mapping", "version-mapping", "snapshot-control");
        build.installingInto(build.emptyRepository()).run("package", "-Dmojoio.versions=app=2.0.0-SNAPSHOT");
        assertTrue(Files.isRegularFile(build.dir().resolve("app/target/app-2.0.0-SNAPSHOT.jar")));
    }

    /**
     * A directory mapped that is not there is refused by name before anything runs: a mistyped one would leave
     * its project at the version of a directory above it. (The control is any mapping above.)
     */
    @Test
    void aDirectoryThatIsNotThereIsRefusedByName() {
        MavenBuild build = MavenBuild.checkout("version-mapping", "version-mapping", "mistyped");
        MavenBuild.Result refused = build.installingInto(build.emptyRepository())
                .runAllowingFailure("package", "-Dmojoio.versions=.=1.4.0,ap=2.0.0");
        assertNotEquals(0, refused.exitCode(), refused.log());
        assertTrue(refused.log().contains("[mojo-io] REFUSED version-mapping: the directory "), refused.log());
        assertTrue(refused.log().contains("ap is mapped, and is not there."), refused.log());
        assertFalse(Files.exists(build.dir().resolve("app/target/classes")), refused.log());
    }

    /**
     * A place is read as Maven reads it in the session: through the environment ({@code ${env.…}}) and the
     * JVM's system properties, and with the properties Maven merges for the active profiles, the later in the
     * POM over the earlier, even for a place inside the earlier; an inactive profile's place with its own
     * properties over the project's. What Maven does not evaluate in a model it reads as written (an unset
     * variable, {@code ${settings.…}}) names no version, and is left as it is written. Properties never change.
     */
    @Test
    void placesAreReadAsMavenReadsThemInTheSession() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-evaluated", "version-mapping", "evaluated");
        Path repository = build.emptyRepository();
        Map<String, String> environment = new HashMap<>(Map.of("MOJOIO_IT_LIB", "1.3.0-SNAPSHOT"));
        if (!MavenBuild.daemon()) {
            // The JVM a daemon runs in is started once, not by this command.
            environment.put("MAVEN_OPTS", "-Dmojoio.it.lib=1.3.0-SNAPSHOT");
        }
        build.installingInto(repository).withEnvironment(environment)
                .run("install", "-Pfrom-env,a,b", "-Dmojoio.versions=.=1.4.0");

        String group = "com/example/evaluated";
        Pom root = Pom.of(installed(repository, group, "root", "1.4.0"));
        root.says("/project/properties/lib.version", "0.0.0");
        root.says("/project/profiles/profile[id='from-env']/properties/lib.version", "${env.MOJOIO_IT_LIB}");
        Pom app = Pom.of(installed(repository, group, "app", "1.4.0"));
        app.says("/project/dependencies/dependency/version", "1.4.0");
        app.says("/project/profiles/profile[id='a']/properties/v", "1.0.0");
        app.says("/project/profiles/profile[id='a']/dependencyManagement/dependencies/dependency/version", "1.4.0");
        app.says("/project/profiles/profile[id='inactive']/dependencies/dependency/version", "${v}");
        app.says("/project/profiles/profile[id='unevaluated']/dependencies/dependency[not(classifier)]/version",
                "${env.MOJOIO_IT_UNSET}");
        app.says("/project/profiles/profile[id='unevaluated']/dependencies/dependency[classifier]/version",
                "${settings.localRepository}");
        app.says("/project/profiles/profile[id='system']/dependencies/dependency/version",
                MavenBuild.daemon() ? "${mojoio.it.lib}" : "1.4.0");
        assertTrue(Files.isRegularFile(repository.resolve(group).resolve("app/1.4.0/app-1.4.0.jar")));
    }

    /**
     * A POM's own active profiles are told from those of the same id elsewhere (a parent's from a repository,
     * the settings'), and one written with no id is Maven's {@code default}: a place in each is read with the
     * properties Maven merged, the later profile over the earlier; so are those of a POM whose group is written
     * as an expression.
     */
    @Test
    void aPomsOwnActiveProfilesAreToldFromOthersOfTheirId() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-profiles", "version-mapping", "profiles");
        Path repository = build.emptyRepository();
        build.at(build.dir().resolve("ext-parent")).installingInto(repository).run("install");
        build.at(build.dir().resolve("reactor")).installingInto(repository).run("install", "-Pshared",
                "-gs", build.dir().resolve("settings.xml").toString(), "-Dmojoio.versions=.=2.0.0");
        Pom root = Pom.of(installed(repository, "com/example/profiles", "root", "2.0.0"));
        root.says("/project/parent/version", "1");
        root.says("/project/profiles/profile[id='shared']/dependencyManagement/dependencies/dependency/version", "2.0.0");
        root.says("/project/profiles/profile[not(id)]/build/pluginManagement/plugins/plugin/version", "2.0.0");
        root.says("/project/profiles/profile[not(id)]/properties/w", "1.0.0");
        // A POM whose group is written as an expression: its own active profiles are told all the same.
        Pom lib = Pom.of(installed(repository, "com/example/profiles", "lib", "2.0.0"));
        lib.says("/project/profiles/profile[id='first']/build/pluginManagement/plugins/plugin/version", "2.0.0");
    }

    /**
     * A place whose variable is not set is read as Maven reads it, literally, and maps to nothing: where Maven
     * cannot build a project so, the mapping says what Maven says, before anything runs, as Maven alone does.
     */
    @Test
    void aPlaceWhoseVariableIsNotSetIsReadAsMavenReadsIt() {
        String maven = "must be a valid version but is '${env.MOJOIO_IT_LIB}'";
        MavenBuild plain = MavenBuild.checkout("version-mapping-evaluated", "version-mapping", "unset-plain");
        MavenBuild.Result alone = plain.installingInto(plain.emptyRepository()).runAllowingFailure("package", "-Pfrom-env");
        assertNotEquals(0, alone.exitCode(), alone.log());
        assertTrue(alone.log().contains(maven), alone.log());

        MavenBuild build = MavenBuild.checkout("version-mapping-evaluated", "version-mapping", "unset");
        MavenBuild.Result mapped = build.installingInto(build.emptyRepository())
                .runAllowingFailure("package", "-Pfrom-env", "-Dmojoio.versions=.=1.4.0");
        assertNotEquals(0, mapped.exitCode(), mapped.log());
        assertTrue(mapped.log().contains("[mojo-io] the reactor could not be read as it is written, to map its "
                + "versions"), mapped.log());
        assertTrue(mapped.log().contains(maven), mapped.log());
        assertFalse(Files.exists(build.dir().resolve("lib/target/classes")), mapped.log());
    }

    /**
     * A place a parent writes is read by Maven in each project that inherits it, with that project's properties and
     * profiles. The parent imports an outside BOM and then, in a profile each project with sources activates, its
     * own BOM, and manages a library (provided, with an exclusion) and a plugin, all at {@code ${lib.version}}, its
     * own version; app says {@code lib.version} is 1.2.0, releases it builds against. Mapped to 1.4.0, the parent's
     * places say 1.4.0, as the parent reads them, and app still reads 1.2.0, provided, with what the BOM imported
     * first manages: its build, the POM it installs and deploys (which says so of its own) and what consumes it from
     * the repository it was deployed to, with an empty local repository; other's build reads 1.4.0.
     */
    @Test
    void aPlaceAChildReadsOtherwiseThanItsParentIsReadAsTheChildReadsIt() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-inherited", "version-mapping", "inherited");
        Path repository = build.emptyRepository();
        Path released = MavenBuild.emptyDir("version-mapping", "inherited-released");
        inheritedReleased(build, repository, released, "inherited");

        String group = "com/example/inherited";
        Pom root = Pom.of(installed(repository, group, "root", "1.4.0"));
        root.says("/project/profiles/profile/dependencyManagement/dependencies/dependency[artifactId='bom']/version", "1.4.0");
        root.says("/project/dependencyManagement/dependencies/dependency[artifactId='tool']/version", "1.4.0");
        root.says("/project/build/pluginManagement/plugins/plugin[artifactId='tool']/version", "1.4.0");
        Pom app = Pom.of(installed(repository, group, "app", "1.4.0"));
        app.says("/project/properties/lib.version", "1.2.0");
        app.says("/project/dependencyManagement/dependencies/dependency[artifactId='bom']/version", "1.2.0");
        app.says("/project/dependencyManagement/dependencies/dependency[artifactId='ext-bom']/version", "1.0");
        app.says("/project/dependencyManagement/dependencies/dependency[artifactId='tool']/version", "1.2.0");
        app.says("/project/dependencyManagement/dependencies/dependency[artifactId='tool']/scope", "provided");
        app.says("/project/dependencyManagement/dependencies/dependency[artifactId='tool']/exclusions/exclusion/artifactId",
                "nothing");
        app.says("/project/build/pluginManagement/plugins/plugin[artifactId='tool']/version", "1.2.0");
        Pom.of(installed(repository, group, "other", "1.4.0")).saysNothingAt("/project/dependencyManagement");

        // What the build of each was given.
        MavenBuild installing = build.installingInto(repository);
        installing.run("dependency:list", "-DoutputFile=deps.txt", "-DincludeGroupIds=com.example.inherited",
                "-pl", "app,other", "-Dmojoio.versions=.=1.4.0");
        assertResolves(build.dir().resolve("app/deps.txt"), "lib:jar:1.2.0:compile", "tool:jar:1.2.0:provided");
        assertResolves(build.dir().resolve("other/deps.txt"), "lib:jar:1.4.0:compile", "tool:jar:1.4.0:provided");
        installing.run("help:effective-pom", "-Doutput=effective.xml", "-pl", "app", "-Dmojoio.versions=.=1.4.0");
        Pom.of(build.dir().resolve("app/effective.xml"))
                .says("/project/dependencyManagement/dependencies/dependency[artifactId='x']/version", "1.0");

        // What a consumer resolves of app from the repository it was deployed to, with an empty local repository: a
        // provided dependency is no consumer's. (Of other nothing manages lib for a consumer, with or without a
        // mapping: the import is in a parent's profile activated by a file, which no POM read from a repository
        // activates.)
        Path app_ = consume(build, released, "com.example.inherited", "app", "1.4.0");
        assertResolves(app_, "lib:jar:1.2.0");
        assertFalse(Files.readString(app_).contains(":tool:"), Files.readString(app_));
    }

    /** The same with every version of the reactor written {@code ${revision}}: Maven 4 says such a model's id as written. */
    @Test
    void aReactorAtRevisionIsReadAsTheChildReadsIt() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-inherited", "version-mapping", "inherited-revision");
        atRevision(build.dir());
        Path repository = build.emptyRepository();
        Path released = MavenBuild.emptyDir("version-mapping", "inherited-revision-released");
        inheritedReleased(build, repository, released, "inherited-revision");
        build.installingInto(repository).run("dependency:list", "-DoutputFile=deps.txt",
                "-DincludeGroupIds=com.example.inherited", "-pl", "app,other", "-Dmojoio.versions=.=1.4.0");
        assertResolves(build.dir().resolve("app/deps.txt"), "lib:jar:1.2.0:compile", "tool:jar:1.2.0:provided");
        assertResolves(build.dir().resolve("other/deps.txt"), "lib:jar:1.4.0:compile", "tool:jar:1.4.0:provided");
    }

    /**
     * A child that imports, itself, a BOM its parent imports too, naming it by an expression, reads its own: it is
     * not given the parent's.
     */
    @Test
    void aChildsOwnImportIsItsOwnHoweverItNamesIt() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-inherited", "version-mapping", "inherited-own-import");
        Path appPom = build.dir().resolve("app/pom.xml");
        Files.writeString(appPom, Files.readString(appPom)
                .replace("<lib.version>1.2.0</lib.version>", "<other.version>1.2.0</other.version>")
                .replace("</properties>", """
                        </properties>

                          <dependencyManagement>
                            <dependencies>
                              <dependency>
                                <groupId>${project.groupId}</groupId>
                                <artifactId>bom</artifactId>
                                <version>1.2.0</version>
                                <type>pom</type>
                                <scope>import</scope>
                              </dependency>
                            </dependencies>
                          </dependencyManagement>"""));
        Path repository = build.emptyRepository();
        Path released = MavenBuild.emptyDir("version-mapping", "inherited-own-import-released");
        inheritedReleased(build, repository, released, "inherited-own-import");
        build.installingInto(repository).run("dependency:list", "-DoutputFile=deps.txt",
                "-DincludeGroupIds=com.example.inherited", "-pl", "app", "-Dmojoio.versions=.=1.4.0");
        assertResolves(build.dir().resolve("app/deps.txt"), "lib:jar:1.2.0:compile", "tool:jar:1.4.0:provided");
    }

    /**
     * A parent that imports one BOM in its own section and again in a profile: where the profile is active, Maven
     * takes the profile's entry in place of the other, and so is it read.
     */
    @Test
    void anImportInAParentAndItsProfileIsReadAsMavenMergesThem() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-inherited", "version-mapping", "inherited-merged-import");
        Path rootPom = build.dir().resolve("pom.xml");
        String marker = "      <dependency>\n        <!-- Provided";
        String text = Files.readString(rootPom);
        assertTrue(text.contains(marker), text);
        Files.writeString(rootPom, text.replace(marker, "      <dependency>\n"
                + "        <groupId>com.example.inherited</groupId>\n"
                + "        <artifactId>bom</artifactId>\n"
                + "        <version>1.2.0</version>\n"
                + "        <type>pom</type>\n"
                + "        <scope>import</scope>\n"
                + "      </dependency>\n" + marker));
        Path repository = build.emptyRepository();
        Path released = MavenBuild.emptyDir("version-mapping", "inherited-merged-import-released");
        inheritedReleased(build, repository, released, "inherited-merged-import");
        build.installingInto(repository).run("dependency:list", "-DoutputFile=deps.txt",
                "-DincludeGroupIds=com.example.inherited", "-pl", "app,other", "-Dmojoio.versions=.=1.4.0");
        assertResolves(build.dir().resolve("app/deps.txt"), "lib:jar:1.2.0:compile");
        assertResolves(build.dir().resolve("other/deps.txt"), "lib:jar:1.4.0:compile");
    }

    /** Two projects whose POMs are in one directory are each given a POM of their own, and install their own. */
    @Test
    void twoPomsOfOneDirectoryAreEachWrittenApart() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-revision", "version-mapping", "two-in-one-directory");
        Path rootPom = build.dir().resolve("pom.xml");
        Files.writeString(rootPom, Files.readString(rootPom).replace("<module>child</module>",
                "<module>child</module>\n    <module>extra.xml</module>"));
        Files.writeString(build.dir().resolve("extra.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <modelVersion>4.0.0</modelVersion>
                  <parent>
                    <groupId>com.example.revision</groupId>
                    <artifactId>root</artifactId>
                    <version>${revision}</version>
                    <relativePath>pom.xml</relativePath>
                  </parent>
                  <artifactId>extra</artifactId>
                  <packaging>pom</packaging>
                </project>
                """);
        Path repository = build.emptyRepository();
        build.installingInto(repository).run("install", "-Dmojoio.versions=.=1.4.0");
        Pom.of(installed(repository, "com/example/revision", "extra", "1.4.0")).says("/project/artifactId", "extra");
        Pom.of(installed(repository, "com/example/revision", "root", "1.4.0")).says("/project/artifactId", "root");
        try (Stream<Path> files = Files.walk(build.dir())) {
            assertEquals(List.of(), files.filter(f -> f.getFileName().toString().startsWith(".mojo-io-")).toList());
        }
    }

    /**
     * A child that imports a BOM in a profile of its own, and inherits imports that must change: Maven 3.9 puts the
     * child's profiles' imports before what it inherits, which the imports it is given of its own would go ahead of.
     * Either way, what the child reads is what Maven reads as written, or the build is refused by name: never
     * another version.
     */
    @Test
    void aChildsProfileImportIsNeverOverriddenUnsaid() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-inherited", "version-mapping", "inherited-profile-import");
        Path ext2 = build.dir().resolve("ext2bom");
        Files.createDirectories(ext2);
        Files.writeString(ext2.resolve("pom.xml"), Files.readString(build.dir().resolve("extbom/pom.xml"))
                .replace("<artifactId>ext-bom</artifactId>", "<artifactId>ext2-bom</artifactId>")
                .replace("<version>1.0</version>\n      </dependency>", "<version>3.0</version>\n      </dependency>"));
        Path appPom = build.dir().resolve("app/pom.xml");
        Files.writeString(appPom, Files.readString(appPom).replace("</project>", """
                  <profiles>
                    <profile>
                      <id>own</id>
                      <activation>
                        <file>
                          <exists>${basedir}/src/main/java</exists>
                        </file>
                      </activation>
                      <dependencyManagement>
                        <dependencies>
                          <dependency>
                            <groupId>com.example.ext</groupId>
                            <artifactId>ext2-bom</artifactId>
                            <version>1.0</version>
                            <type>pom</type>
                            <scope>import</scope>
                          </dependency>
                        </dependencies>
                      </dependencyManagement>
                    </profile>
                  </profiles>
                </project>"""));
        Path repository = build.emptyRepository();
        Path released = MavenBuild.emptyDir("version-mapping", "inherited-profile-import-released");
        build.at(ext2).installingInto(repository).run("deploy", deployTo(released));
        MavenBuild installing = build.installingInto(repository);
        boolean built;
        try {
            inheritedReleased(build, repository, released, "inherited-profile-import");
            built = true;
        } catch (AssertionError refusedOrFailed) {
            built = false;
        }
        installing.run("help:effective-pom", "-Doutput=as-written.xml", "-pl", "app");
        // Maven 3.9 reads 3.0 (the child's profile's import first), Maven 4 1.0 (its own profiles' last).
        String asWritten = Pom.of(build.dir().resolve("app/as-written.xml")).text(
                "/project/dependencyManagement/dependencies/dependency[artifactId='x']/version");
        if (!built) {
            MavenBuild.Result mapped = installing.runAllowingFailure("validate", "-Dmojoio.versions=.=1.4.0");
            assertNotEquals(0, mapped.exitCode(), mapped.log());
            assertTrue(mapped.log().contains("[mojo-io] REFUSED version-mapping: the project com.example.inherited:app "
                    + "reads otherwise than the mapping decided"), mapped.log());
            return;
        }
        installing.run("help:effective-pom", "-Doutput=effective.xml", "-pl", "app", "-Dmojoio.versions=.=1.4.0");
        Pom.of(build.dir().resolve("app/effective.xml"))
                .says("/project/dependencyManagement/dependencies/dependency[artifactId='x']/version", asWritten);
    }

    /**
     * The releases 1.2.0 of the inherited reactor and the BOM it imports from elsewhere, then the reactor mapped to
     * 1.4.0, each installed and deployed.
     */
    private static void inheritedReleased(MavenBuild build, Path repository, Path released, String name) throws IOException {
        build.at(build.dir().resolve("extbom")).installingInto(repository).run("deploy", deployTo(released));
        // From the reactor as it was before app: Maven cannot read app until what it imports is there.
        MavenBuild earlier = MavenBuild.checkout("version-mapping-inherited", "version-mapping", name + "-1.2.0");
        if (Files.readString(build.dir().resolve("pom.xml")).contains("${revision}")) {
            atRevision(earlier.dir());
        }
        Path earlierPom = earlier.dir().resolve("pom.xml");
        Files.writeString(earlierPom, Files.readString(earlierPom).replace("<module>app</module>", ""));
        earlier.installingInto(repository).run("deploy", "-pl", "bom,lib,tool", "-am", "-Dmojoio.versions=.=1.2.0",
                deployTo(released));
        build.installingInto(repository).run("deploy", "-Dmojoio.versions=.=1.4.0", deployTo(released));
    }

    /** Every version the reactor writes at 1.3.0-SNAPSHOT written {@code ${revision}} instead, which it defines. */
    private static void atRevision(Path reactor) throws IOException {
        try (Stream<Path> files = Files.walk(reactor)) {
            for (Path pom : files.filter(f -> f.getFileName().toString().equals("pom.xml")).toList()) {
                String text = Files.readString(pom);
                if (!text.contains("<version>1.3.0-SNAPSHOT</version>")) {
                    continue;
                }
                text = text.replace("<version>1.3.0-SNAPSHOT</version>", "<version>${revision}</version>");
                text = text.contains("<properties>")
                        ? text.replace("<properties>", "<properties>\n    <revision>1.3.0-SNAPSHOT</revision>")
                        : text.replace("</project>", "  <properties>\n    <revision>1.3.0-SNAPSHOT</revision>\n  </properties>\n</project>");
                Files.writeString(pom, text);
            }
        }
    }

    /**
     * The shape of a monorepo: an aggregator no unit owns, a common base parent that manages its siblings at
     * {@code ${project.version}}, and each child a unit of its own at its own version. Each child reads what the
     * base manages as it reads it, and what consumes b from the repository it was deployed to resolves a at a's
     * version.
     */
    @Test
    void aBaseParentManagingItsSiblingsIsReadInEachChild() throws Exception {
        MavenBuild build = MavenBuild.checkout("version-mapping-monorepo", "version-mapping", "monorepo");
        Path repository = build.emptyRepository();
        Path released = MavenBuild.emptyDir("version-mapping", "monorepo-released");
        build.installingInto(repository).run("deploy", "-Dmojoio.versions=base=1.1.0,a=2.1.0,b=3.1.0", deployTo(released));

        String group = "com/example/mono";
        Pom base = Pom.of(installed(repository, group, "base", "1.1.0"));
        base.says("/project/dependencyManagement/dependencies/dependency[artifactId='a']/version", "2.1.0");
        base.says("/project/dependencyManagement/dependencies/dependency[artifactId='b']/version", "3.1.0");
        Pom a = Pom.of(installed(repository, group, "a", "2.1.0"));
        a.says("/project/parent/version", "1.1.0");
        a.says("/project/version", "2.1.0");
        Pom b = Pom.of(installed(repository, group, "b", "3.1.0"));
        b.says("/project/parent/version", "1.1.0");
        b.says("/project/version", "3.1.0");
        assertResolves(consume(build, released, "com.example.mono", "b", "3.1.0"), "a:jar:2.1.0");
    }

    /** Deploys to a repository of a directory, as to any: with checksums and metadata. */
    private static String deployTo(Path repository) {
        return "-DaltDeploymentRepository=released::" + repository.toUri();
    }

    /** What the consumer beside {@code build} resolves of a project deployed to {@code repository}, alone. */
    private static Path consume(MavenBuild build, Path repository, String group, String artifact, String version) {
        MavenBuild consumer = build.at(build.dir().resolve("consumer"));
        Path empty = MavenBuild.emptyDir("version-mapping", "consumer-" + artifact + "-repository");
        consumer.installingInto(empty).run("dependency:list", "-DoutputFile=deps-" + artifact + ".txt",
                "-DincludeGroupIds=" + group, "-Dreleased.url=" + repository.toUri(), "-Dconsumed.group=" + group,
                "-Dconsumed.artifact=" + artifact, "-Dconsumed.version=" + version);
        return build.dir().resolve("consumer").resolve("deps-" + artifact + ".txt");
    }

    private static void assertResolves(Path list, String... artifacts) throws IOException {
        String text = Files.readString(list);
        for (String artifact : artifacts) {
            // groupId:artifactId:type:version:scope, then what the list says of it, or nothing.
            boolean found = java.util.regex.Pattern.compile(":" + java.util.regex.Pattern.quote(artifact) + "(:|\\s|$)",
                    java.util.regex.Pattern.MULTILINE).matcher(text).find();
            assertTrue(found, artifact + " in " + list + ":\n" + text);
        }
    }

    /** Told no mapping, or an empty one, a build is the build it was: the POM installed as it is. */
    @Test
    void noMappingChangesNothing() throws Exception {
        for (String told : new String[] {null, "-Dmojoio.versions="}) {
            MavenBuild build = MavenBuild.checkout("version-mapping", "version-mapping",
                    told == null ? "none" : "empty");
            Path repository = build.emptyRepository();
            if (told == null) {
                build.installingInto(repository).run("install");
            } else {
                build.installingInto(repository).run("install", told);
            }
            assertArrayEquals(Files.readAllBytes(build.dir().resolve("app/pom.xml")),
                    Files.readAllBytes(installed(repository, "com/example/mapping", "app", "0.9.0-SNAPSHOT")));
            assertNothingWrittenIn(build.dir());
        }
    }

    /** Nothing is written into the checkout but what Maven builds into its build directories. */
    private static void assertNothingWrittenIn(Path checkout) throws IOException {
        try (Stream<Path> files = Files.walk(checkout)) {
            List<Path> added = files.filter(Files::isRegularFile).map(checkout::relativize)
                    .filter(f -> !f.toString().contains("target"))
                    .filter(f -> !Files.exists(Path.of(System.getProperty("mojoio.it.projects"), "version-mapping")
                            .resolve(f)))
                    .toList();
            assertEquals(List.of(), added);
        }
    }

    /** A POM read for its text at places, by XPath. */
    private record Pom(Path file, Document document) {

        static Pom of(Path file) {
            try {
                DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
                factory.setNamespaceAware(false);
                return new Pom(file, factory.newDocumentBuilder().parse(file.toFile()));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (Exception e) {
                throw new IllegalStateException(file + ": " + e, e);
            }
        }

        void says(String path, String expected) {
            NodeList nodes = nodes(path);
            assertEquals(1, nodes.getLength(), path + " in " + file + ":\n" + text());
            assertEquals(expected, nodes.item(0).getTextContent().trim(), path + " in " + file + ":\n" + text());
        }

        String text(String path) {
            NodeList nodes = nodes(path);
            assertEquals(1, nodes.getLength(), path + " in " + file + ":\n" + text());
            return nodes.item(0).getTextContent().trim();
        }

        void saysNothingAt(String path) {
            assertEquals(0, nodes(path).getLength(), path + " in " + file + ":\n" + text());
        }

        private NodeList nodes(String path) {
            try {
                return (NodeList) XPathFactory.newInstance().newXPath().evaluate(path, document, XPathConstants.NODESET);
            } catch (Exception e) {
                throw new IllegalStateException(path + ": " + e, e);
            }
        }

        private String text() {
            try {
                return Files.readString(file);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
