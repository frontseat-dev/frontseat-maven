package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.Model;
import org.apache.maven.model.Parent;
import org.apache.maven.model.Profile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VersionMappingTest {

    @TempDir
    Path dir;

    /**
     * Stands in for Maven's interpolator, which the ITs run: each {@code ${name}} the properties give, again
     * until none is left, and what they do not give left as written.
     */
    private static final VersionMapping.Evaluator PROPERTIES = (project, properties, texts) -> texts.stream()
            .map(text -> {
                String out = text;
                for (int i = 0; i < 10 && out.contains("${"); i++) {
                    for (String name : properties.stringPropertyNames()) {
                        out = out.replace("${" + name + "}", properties.getProperty(name));
                    }
                }
                return out;
            }).toList();

    private Path pom(String relative, String body) throws Exception {
        Path pom = dir.resolve(relative).resolve("pom.xml");
        Files.createDirectories(pom.getParent());
        Files.writeString(pom, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<project>\n" + body + "</project>\n");
        return VersionMapping.real(pom);
    }

    private static VersionMapping.Project project(Path pom, String artifactId, String version, String parentVersion,
                                                  String... properties) {
        Properties p = new Properties();
        for (int i = 0; i < properties.length; i += 2) {
            p.setProperty(properties[i], properties[i + 1]);
        }
        return new VersionMapping.Project(pom, "g", artifactId, version, parentVersion == null ? null : "g",
                parentVersion == null ? null : "root", parentVersion, p, java.util.Set.of());
    }

    private VersionMapping learn(List<VersionMapping.Project> projects, Map<String, String> versions) throws Exception {
        Map<Path, String> dirs = new java.util.LinkedHashMap<>();
        versions.forEach((d, v) -> dirs.put(VersionMapping.real(dir.resolve(d)), v));
        return VersionMapping.learn(projects, dirs, Map.of(), Map.of(), PROPERTIES);
    }

    /**
     * The rule: a place that evaluates to a mapped project's present version takes its new one; a property, an
     * outside coordinate and a reference to another version are left alone; a profile's own property is read
     * over the project's.
     */
    @Test
    void onlyAPlaceThatNamesAMappedProjectAtItsPresentVersionIsMapped() throws Exception {
        Path root = pom(".", "<groupId>g</groupId><artifactId>root</artifactId><version>1.0-SNAPSHOT</version>\n"
                + "<properties><v>1.0-SNAPSHOT</v></properties>\n");
        Path app = pom("app", "<parent><groupId>g</groupId><artifactId>root</artifactId><version>${v}</version></parent>\n"
                + "<artifactId>app</artifactId>\n"
                + "<dependencies>\n"
                + "  <dependency><groupId>g</groupId><artifactId>root</artifactId><version>0.9</version></dependency>\n"
                + "  <dependency><groupId>other</groupId><artifactId>root</artifactId><version>1.0-SNAPSHOT</version></dependency>\n"
                + "</dependencies>\n"
                + "<profiles><profile><id>p</id><properties><v>0.9</v></properties>\n"
                + "  <dependencies><dependency><groupId>g</groupId><artifactId>root</artifactId><version>${v}</version></dependency></dependencies>\n"
                + "</profile><profile><id>q</id>\n"
                + "  <dependencies><dependency><groupId>g</groupId><artifactId>root</artifactId><!-- here --><version>${v}</version></dependency></dependencies>\n"
                + "</profile></profiles>\n");
        VersionMapping mapping = learn(List.of(project(root, "root", "1.0-SNAPSHOT", null, "v", "1.0-SNAPSHOT"),
                project(app, "app", "1.0-SNAPSHOT", "1.0-SNAPSHOT", "v", "1.0-SNAPSHOT")), Map.of(".", "1.0", "app", "2.0"));

        List<VersionMapping.Place> places = mapping.placesOf(app);
        // Its own version is inherited, and its parent's is another: it is written.
        assertEquals(List.of("PARENT:-1", "DEPENDENCY:1", "OWN:-1"),
                places.stream().map(p -> p.kind() + ":" + p.profile()).toList(), places.toString());

        Path written = VersionMapping.write(PomText.read(app), places, dir.resolve("app/written.xml"));
        String text = Files.readString(written);
        assertTrue(text.contains("<parent><groupId>g</groupId><artifactId>root</artifactId><version>1.0</version></parent>\n"
                + "<artifactId>app</artifactId>\n<version>2.0</version>\n"), text);
        assertTrue(text.contains("<version>0.9</version></dependency>"), text);
        assertTrue(text.contains("<groupId>other</groupId><artifactId>root</artifactId><version>1.0-SNAPSHOT</version>"), text);
        assertTrue(text.contains("<properties><v>0.9</v></properties>"), text);
        assertTrue(text.contains("<!-- here --><version>1.0</version>"), text);
    }

    /** The places are applied to Maven 3.9's model of the POM, and one the model does not have is refused by name. */
    @Test
    void placesAreAppliedToTheModelMavenReadAndOneItLacksIsRefused() throws Exception {
        Model model = new Model();
        Parent parent = new Parent();
        parent.setGroupId("g");
        parent.setArtifactId("root");
        parent.setVersion("${v}");
        model.setParent(parent);
        Profile profile = new Profile();
        Dependency dependency = new Dependency();
        dependency.setGroupId("g");
        dependency.setArtifactId("root");
        dependency.setVersion("${v}");
        profile.addDependency(dependency);
        model.addProfile(profile);
        Path pom = dir.resolve("pom.xml");
        VersionMapping.apply(model, List.of(
                new VersionMapping.Place(-1, VersionMapping.Kind.PARENT, 0, -1, "g", "root", "1.0", 0, 0, "1.0"),
                new VersionMapping.Place(0, VersionMapping.Kind.DEPENDENCY, 0, -1, "g", "root", "1.0", 0, 0, "1.0"),
                new VersionMapping.Place(-1, VersionMapping.Kind.OWN, 0, -1, null, null, "1.0", 0, 0, "1.0")), pom);
        assertEquals("1.0", model.getParent().getVersion());
        assertEquals("1.0", model.getProfiles().get(0).getDependencies().get(0).getVersion());
        assertEquals("1.0", model.getVersion());

        var refused = assertThrows(Resolution.Refused.class, () -> VersionMapping.apply(model, List.of(
                new VersionMapping.Place(0, VersionMapping.Kind.DEPENDENCY, 0, -1, "g", "lib", "1.0", 0, 0, "1.0")), pom));
        assertTrue(refused.getMessage().startsWith("[mojo-io] REFUSED version-mapping: the POM "), refused.getMessage());
    }

    /**
     * An own version written as an empty element is written whole; one inherited where the parent now says
     * another is written, in the text's own line endings; and a project that does not move keeps the version it
     * inherited where its parent moves.
     */
    @Test
    void anOwnVersionIsWrittenWhereItIsEmptyOrNoLongerInherited() throws Exception {
        Path root = pom(".", "<groupId>g</groupId><artifactId>root</artifactId><version>1.0-SNAPSHOT</version>\n");
        Path empty = pom("empty", "<parent><groupId>g</groupId><artifactId>root</artifactId><version>1.0-SNAPSHOT</version></parent>\n"
                + "<artifactId>empty</artifactId><version/>\n");
        Path still = dir.resolve("still/pom.xml");
        Files.createDirectories(still.getParent());
        Files.writeString(still, "<project>\r\n  <parent><groupId>g</groupId><artifactId>root</artifactId>"
                + "<version>1.0-SNAPSHOT</version></parent>\r\n  <artifactId>still</artifactId>\r\n</project>\r\n");
        still = VersionMapping.real(still);
        VersionMapping mapping = VersionMapping.learn(List.of(project(root, "root", "1.0-SNAPSHOT", null),
                project(empty, "empty", "1.0-SNAPSHOT", "1.0-SNAPSHOT"),
                project(still, "still", "1.0-SNAPSHOT", "1.0-SNAPSHOT")),
                Map.of(VersionMapping.real(dir), "1.0", empty.getParent(), "2.0"), Map.of(still.getParent(), "0.9"),
                Map.of(), PROPERTIES);

        String written = Files.readString(VersionMapping.write(PomText.read(empty), mapping.placesOf(empty),
                dir.resolve("empty.xml")));
        assertTrue(written.contains("<artifactId>empty</artifactId><version>2.0</version>\n"), written);
        String kept = Files.readString(VersionMapping.write(PomText.read(still), mapping.placesOf(still),
                dir.resolve("still.xml")));
        assertEquals("<project>\r\n  <parent><groupId>g</groupId><artifactId>root</artifactId><version>1.0</version>"
                + "</parent>\r\n  <artifactId>still</artifactId>\r\n  <version>1.0-SNAPSHOT</version>\r\n</project>\r\n", kept);
    }

    /**
     * A place in an active profile is read with the properties Maven merged for the project, not the profile's
     * own; one in an inactive profile with that profile's own over the project's.
     */
    @Test
    void anActiveProfilesPlaceIsReadWithWhatMavenMerged() throws Exception {
        Path root = pom(".", "<groupId>g</groupId><artifactId>root</artifactId><version>1.0-SNAPSHOT</version>\n"
                + "<profiles>\n"
                + "<profile><id>a</id><properties><v>0.9</v></properties><dependencies><dependency>"
                + "<groupId>g</groupId><artifactId>root</artifactId><version>${v}</version></dependency></dependencies></profile>\n"
                + "<profile><id>c</id><properties><v>0.9</v></properties><dependencies><dependency>"
                + "<groupId>g</groupId><artifactId>root</artifactId><version>${v}</version></dependency></dependencies></profile>\n"
                + "</profiles>\n");
        Properties merged = new Properties();
        merged.setProperty("v", "1.0-SNAPSHOT");
        VersionMapping mapping = VersionMapping.learn(List.of(new VersionMapping.Project(root, "g", "root",
                "1.0-SNAPSHOT", null, null, null, merged, java.util.Set.of("a"))),
                Map.of(VersionMapping.real(dir), "1.0"), Map.of(), Map.of(), PROPERTIES);
        assertEquals(List.of("DEPENDENCY:0", "OWN:-1"), mapping.placesOf(root).stream()
                .map(p -> p.kind() + ":" + p.profile()).toList());
    }

    /** A directory mapped that is not there is refused by name. */
    @Test
    void aDirectoryThatIsNotThereIsRefusedByName() {
        var refused = assertThrows(Resolution.Refused.class, () -> VersionMapping.learn(List.of(),
                Map.of(dir.resolve("ap"), "2.0"), Map.of(), Map.of(), PROPERTIES));
        assertTrue(refused.getMessage().endsWith("ap is mapped, and is not there."), refused.getMessage());
    }

    /** A directory named both to move and not to is refused by name. */
    @Test
    void aDirectoryThatMovesAndDoesNotIsRefusedByName() throws Exception {
        Path app = Files.createDirectories(dir.resolve("app"));
        var refused = assertThrows(Resolution.Refused.class, () -> VersionMapping.learn(List.of(), Map.of(app, "2.0"),
                Map.of(app, "1.0"), Map.of(), PROPERTIES));
        assertTrue(refused.getMessage().startsWith("[mojo-io] REFUSED version-mapping: the directory "), refused.getMessage());
    }


    /** A POM's text keeps every character but the places changed: its encoding, comments, CDATA and layout. */
    @Test
    void aPomsTextKeepsEverythingButItsPlaces() throws Exception {
        String text = "<?xml version=\"1.0\" encoding=\"ISO-8859-1\"?>\n<!-- café -->\n<project a=\"x>y\">\n"
                + "  <version><![CDATA[1.0]]></version>\n  <name>a &amp; b</name>\n  <empty/>\n</project>\n";
        Path file = dir.resolve("latin.xml");
        Files.write(file, text.getBytes(StandardCharsets.ISO_8859_1));
        PomText pom = PomText.read(file);
        assertEquals(StandardCharsets.ISO_8859_1, pom.charset);
        assertEquals("1.0", pom.project.child("version").value());
        assertEquals("a & b", pom.project.value("name"));
        PomText.Element version = pom.project.child("version");
        pom.write(List.of(new PomText.Edit(version.contentStart, version.contentEnd, "2.0")), file);
        assertEquals(text.replace("<![CDATA[1.0]]>", "2.0"), new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1));
    }

    /** A POM whose text this does not read is refused by name. */
    @Test
    void aPomThatCannotBeReadIsRefusedByName() throws Exception {
        Path file = dir.resolve("bad.xml");
        Files.writeString(file, "<project><version>1</project>");
        var refused = assertThrows(Resolution.Refused.class, () -> PomText.read(file));
        assertTrue(refused.getMessage().startsWith("[mojo-io] REFUSED pom-text: "), refused.getMessage());
    }

    /** The options are read strictly: what is no directory=version or coordinate=version is refused by name. */
    @Test
    void mappingOptionsAreReadStrictly() {
        Path base = Path.of("/r");
        assertEquals(Map.of(Path.of("/r/app"), "2.0", Path.of("/r"), "1.0"),
                MojoIoConfig.directories(base, "mojoio.versions", ".=1.0, app=2.0"));
        assertEquals(Map.of("g:a:1-SNAPSHOT", "1"), MojoIoConfig.coordinates("g:a:1-SNAPSHOT=1"));
        for (String bad : new String[] {"app", "=1.0", "app=${x}", "app=1 0"}) {
            assertThrows(Resolution.Refused.class, () -> MojoIoConfig.directories(base, "mojoio.versions", bad), bad);
        }
        assertThrows(Resolution.Refused.class, () -> MojoIoConfig.directories(base, "mojoio.versions", "a=1,a=2"));
        for (String bad : new String[] {"g:a=1", "g:a:1:x=1", "g::1=1", "g:a:1="}) {
            assertThrows(Resolution.Refused.class, () -> MojoIoConfig.coordinates(bad), bad);
        }
    }
}
