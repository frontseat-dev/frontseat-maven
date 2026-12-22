package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MojoIoConfigTest {

    private static MojoIoConfig config(String name, String value) {
        Properties user = new Properties();
        user.setProperty(name, value);
        return MojoIoConfig.from(user, new Properties(), Path.of("").toAbsolutePath());
    }

    /** {@code mojoio.rerun} names goals as {@code mojoio.omit} does, and an execution by its plugin and goal. */
    @Test
    void theGoalsToRunAgainAreNamedByPluginAndGoal() {
        MojoIoConfig config = config("mojoio.rerun", "org.codehaus.mojo:flatten-maven-plugin:flatten , "
                + "org.apache.maven.plugins:maven-resources-plugin:resources");
        assertEquals(Set.of("org.codehaus.mojo:flatten-maven-plugin:flatten",
                "org.apache.maven.plugins:maven-resources-plugin:resources"), config.rerun());
        assertTrue(config.reruns("org.codehaus.mojo", "flatten-maven-plugin", "flatten"));
        assertTrue(config.reruns("org.apache.maven.plugins", "maven-resources-plugin", "resources"));
        // Another goal of a plugin named, and the same goal of another plugin, are not.
        assertFalse(config.reruns("org.apache.maven.plugins", "maven-resources-plugin", "testResources"));
        assertFalse(config.reruns("com.example", "flatten-maven-plugin", "flatten"));
    }

    /** A goal named by a prefix, or with its version, is no goal Maven's executions are matched by. */
    @Test
    void aGoalToRunAgainNamedOtherwiseIsRefused() {
        for (String named : new String[] {"flatten:flatten", "org.codehaus.mojo:flatten-maven-plugin:1.7.2:flatten",
                "org.codehaus.mojo::flatten"}) {
            Resolution.Refused refused = assertThrows(Resolution.Refused.class, () -> config("mojoio.rerun", named), named);
            assertEquals("[mojo-io] REFUSED unknown-option: mojoio.rerun names a goal by what is no "
                    + "groupId:artifactId:goal.", refused.getMessage());
        }
    }
}
