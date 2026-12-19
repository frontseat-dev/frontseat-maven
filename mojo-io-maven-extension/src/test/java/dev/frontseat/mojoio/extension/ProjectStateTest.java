package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frontseat.mojoio.spec.StateChange;
import java.io.File;
import java.nio.file.Path;
import java.util.List;
import org.apache.maven.model.Model;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;

class ProjectStateTest {

    private final PathNormalizer n = new PathNormalizer(Path.of("/work/p"), Path.of("/work"), Path.of("/m2"));

    private static MavenProject project() {
        MavenProject p = new MavenProject(new Model());
        p.setFile(new File("/work/p/pom.xml"));
        return p;
    }

    /** A hook that hands data to later mojos through a system property (e.g. properties-maven-plugin). */
    @Test
    void systemPropertyHandoffsAreRecordedAndReplayed() throws Exception {
        String name = "mojoio.test.handoff";
        System.clearProperty(name);
        MavenProject project = project();
        ProjectState before = ProjectState.capture(project);
        System.setProperty(name, "/work/p/target/port.txt");
        List<StateChange> diff = before.diff(ProjectState.capture(project), n);
        assertEquals(List.of(new StateChange("systemProperty", name, "@@BASEDIR@@/target/port.txt")), diff);

        System.clearProperty(name);
        ProjectState.apply(diff, project, n);
        assertEquals("/work/p/target/port.txt", System.getProperty(name));
        assertTrue(ProjectState.holds(diff.get(0), project, n));
        System.clearProperty(name);
    }

    /** Holds a context of its own, as Eclipse Tycho's ReactorProject does. */
    public static final class ContextOwner {
        private final java.util.Map<String, Object> context = new java.util.HashMap<>();

        public void setContextValue(String key, Object value) {
            context.put(key, value);
        }
    }

    /** Mojos that hand text to later ones through the project context, directly or nested (Tycho). */
    @Test
    void contextValueHandoffsAreRecordedAndReplayed() throws Exception {
        MavenProject project = project();
        ContextOwner owner = new ContextOwner();
        project.setContextValue("tycho.reactor-project.12345", owner);
        ProjectState before = ProjectState.capture(project, false);
        project.setContextValue("plain", "/work/p/target/x");
        owner.setContextValue("DeclarativeServicesMojoHeader", "OSGI-INF/a.xml");
        List<StateChange> diff = before.diff(ProjectState.capture(project, false), n);
        String nested = "@" + ContextOwner.class.getName() + "#DeclarativeServicesMojoHeader";
        assertEquals(List.of(
                new StateChange("contextValue", nested, "OSGI-INF/a.xml"),
                new StateChange("contextValue", "plain", "@@BASEDIR@@/target/x")), diff);

        // Another JVM: the owner is under another key; the record names it by class.
        MavenProject replayed = project();
        ContextOwner other = new ContextOwner();
        replayed.setContextValue("tycho.reactor-project.67890", other);
        ProjectState.apply(diff, replayed, n);
        assertEquals("/work/p/target/x", replayed.getContextValue("plain"));
        assertEquals("OSGI-INF/a.xml", other.context.get("DeclarativeServicesMojoHeader"));
        assertTrue(diff.stream().allMatch(r -> ProjectState.holds(r, replayed, n)));
    }

    /**
     * An attachment made with a handler of its own is replayed with that handler's facts, not with what its type
     * would be looked up as: its extension among them.
     */
    @Test
    void anAttachmentIsReplayedWithTheHandlerItWasAttachedWith() throws Exception {
        MavenProject project = project();
        project.setGroupId("g");
        project.setArtifactId("a");
        project.setVersion("1");
        ProjectState before = ProjectState.capture(project, false);
        org.apache.maven.artifact.handler.DefaultArtifactHandler handler =
                new org.apache.maven.artifact.handler.DefaultArtifactHandler("native-library");
        handler.setExtension("so");
        handler.setLanguage("c");
        org.apache.maven.artifact.Artifact attached = new org.apache.maven.artifact.DefaultArtifact("g", "a", "1", null,
                "native-library", "linux", handler);
        attached.setFile(new File("/work/p/target/a.so"));
        project.addAttachedArtifact(attached);
        List<StateChange> diff = before.diff(ProjectState.capture(project, false), n);
        assertEquals(1, diff.size(), diff.toString());
        assertEquals("type=native-library&classifier=linux&extension=so&directory=native-librarys&packaging=native-library"
                + "&language=c&addedToClasspath=false"
                + "&includesDependencies=false", diff.get(0).name());

        MavenProject replayed = project();
        replayed.setGroupId("g");
        replayed.setArtifactId("a");
        replayed.setVersion("1");
        ProjectState.apply(diff, replayed, n);
        org.apache.maven.artifact.Artifact again = replayed.getAttachedArtifacts().get(0);
        assertEquals("so", again.getArtifactHandler().getExtension());
        assertEquals("linux", again.getClassifier());
        assertEquals("native-library", again.getType());
        assertEquals(new File("/work/p/target/a.so"), again.getFile());
        assertTrue(ProjectState.holds(diff.get(0), replayed, n));
    }

    /**
     * The POM file a mojo set is replayed: flatten's, beside the POM; shade's dependency-reduced POM, which
     * MavenProject.setFile makes the project's directory move with, moved so again.
     */
    @Test
    void thePomFileAMojoSetIsReplayedAndAMovedProjectIsNot() throws Exception {
        MavenProject project = project();
        ProjectState before = ProjectState.capture(project, false);
        project.setPomFile(new File("/work/p/.flattened-pom.xml"));
        List<StateChange> diff = before.diff(ProjectState.capture(project, false), n);
        assertEquals(List.of(new StateChange("pomFile", "", "@@BASEDIR@@/.flattened-pom.xml")), diff);
        MavenProject replayed = project();
        ProjectState.apply(diff, replayed, n);
        assertEquals(new File("/work/p/.flattened-pom.xml"), replayed.getFile());
        assertEquals(new File("/work/p"), replayed.getBasedir());

        ProjectState unmoved = ProjectState.capture(project, false);
        project.setFile(new File("/work/p/target/dependency-reduced-pom.xml"));
        List<StateChange> moved = unmoved.diff(ProjectState.capture(project, false), n);
        assertEquals(List.of(new StateChange("pomFile", "directory", "@@BASEDIR@@/target/dependency-reduced-pom.xml")),
                moved);
        MavenProject again = project();
        ProjectState.apply(moved, again, n);
        assertEquals(new File("/work/p/target"), again.getBasedir());
        assertTrue(ProjectState.holds(moved.get(0), again, n));
    }

    /** A context value that is no text, which replay cannot make again, makes the state incomplete. */
    @Test
    void aContextObjectMakesTheStateIncomplete() {
        MavenProject project = project();
        ContextOwner owner = new ContextOwner();
        project.setContextValue("tycho.reactor-project.12345", owner);
        ProjectState before = ProjectState.capture(project, false);
        owner.setContextValue("someObject", new Object());
        NotCacheableException incomplete = org.junit.jupiter.api.Assertions.assertThrows(NotCacheableException.class,
                () -> before.diff(ProjectState.capture(project, false), n));
        assertTrue(incomplete.getMessage().startsWith("execution set context value @"), incomplete.getMessage());
    }

    @Test
    void jvmPropertiesAreNotState() throws Exception {
        MavenProject project = project();
        ProjectState before = ProjectState.capture(project);
        String old = System.getProperty("java.io.tmpdir");
        System.setProperty("java.io.tmpdir", "/elsewhere");
        try {
            assertTrue(before.diff(ProjectState.capture(project), n).isEmpty());
        } finally {
            System.setProperty("java.io.tmpdir", old);
        }
        assertNull(System.getProperty("mojoio.test.none"));
    }
}
