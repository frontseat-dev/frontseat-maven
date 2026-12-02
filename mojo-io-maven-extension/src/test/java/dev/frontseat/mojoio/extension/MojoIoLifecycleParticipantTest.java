package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.model.Build;
import org.apache.maven.model.Model;
import org.apache.maven.plugin.PluginResolutionException;
import org.apache.maven.model.Plugin;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;

class MojoIoLifecycleParticipantTest {

    /**
     * Where Maven cannot say whether a goal aggregates (its plugin's descriptor could not be fetched), the
     * fetch fails with what Maven said, as Maven would, and is not taken for a goal that does not aggregate
     * and refused by name in a module.
     */
    @Test
    void aGoalMavenCannotResolveFailsTheFetchWithWhatMavenSaid() {
        MavenProject root = project("root");
        MavenProject module = project("module");
        Plugin plugin = new Plugin();
        plugin.setGroupId("org.codehaus.mojo");
        plugin.setArtifactId("versions-maven-plugin");
        Plugin declared = plugin.clone();
        declared.setVersion("2.18.0");
        root.getBuild().addPlugin(declared);
        PluginResolutionException maven = new PluginResolutionException(plugin,
                new Exception("Could not transfer artifact org.codehaus.mojo:versions-maven-plugin:jar:2.18.0: status code: 429"));
        MavenExecutionException failed = assertThrows(MavenExecutionException.class, () -> MojoIoLifecycleParticipant.goals(
                List.of("versions:set"), root, root, List.of(root, module),
                (prefix, p) -> new Resolution.Prefixed("org.codehaus.mojo", "versions-maven-plugin", p != root),
                task -> { throw maven; }, null));
        assertEquals(maven.getMessage(), failed.getMessage());
        assertSame(maven, failed.getCause());
        assertFalse(failed.getMessage().contains("REFUSED"), failed.getMessage());
    }

    private static MavenProject project(String artifactId) {
        Model model = new Model();
        model.setGroupId("com.example");
        model.setArtifactId(artifactId);
        model.setVersion("1.0");
        model.setBuild(new Build());
        return new MavenProject(model);
    }
}
