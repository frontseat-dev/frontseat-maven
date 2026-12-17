package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Which upstream phase a reactor dependency needs when the lifecycle asks for "ready". */
class UpstreamPhaseTest {

    private static String phase(String type, String classifier) {
        Map<String, Object> dependency = new HashMap<>();
        dependency.put("type", type);
        dependency.put("classifier", classifier);
        return Upstream.upstreamPhase(dependency, "ready");
    }

    @Test
    void plainMainArtifactsAreServedByCompiledClasses() {
        assertEquals("ready", phase("jar", null));
        assertEquals("ready", phase("pom", null));
        assertEquals("ready", phase("bundle", null));
    }

    @Test
    void attachedArtifactsAndArchivesNeedThePackagedProject() {
        assertEquals("package", phase("test-jar", null));
        assertEquals("package", phase("jar", "tests"));
        assertEquals("package", phase("jar", "sources"));
        assertEquals("package", phase("java-source", null));
        assertEquals("package", phase("jar", "any-classifier"));
        assertEquals("package", phase("war", null));
        assertEquals("package", phase("zip", null));
    }

    @Test
    void aMainArtifactReplacedNeedsThePhaseItIsReplacedBy() {
        Map<String, Object> dependency = new HashMap<>();
        dependency.put("type", "jar");
        dependency.put("replacedAt", "package");
        assertEquals("package", Upstream.upstreamPhase(dependency, "ready"));
        dependency.put("replacedAt", "verify");
        assertEquals("verify", Upstream.upstreamPhase(dependency, "ready"));
        assertEquals("verify", Upstream.upstreamPhase(dependency, "package"));
        dependency.put("replacedAt", null);
        assertEquals("ready", Upstream.upstreamPhase(dependency, "ready"));
    }

    @Test
    void otherPhasesAreLeftAlone() {
        Map<String, Object> dependency = new HashMap<>();
        dependency.put("type", "test-jar");
        assertEquals("package", Upstream.upstreamPhase(dependency, "package"));
    }

    private static Map<String, Object> dependency(String id, String scope, String type) {
        Map<String, Object> dependency = new HashMap<>();
        dependency.put("id", id);
        dependency.put("scope", scope);
        dependency.put("type", type);
        return dependency;
    }
}
