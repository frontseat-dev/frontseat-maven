package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import org.apache.maven.execution.DefaultMavenExecutionRequest;
import org.apache.maven.execution.DefaultMavenExecutionResult;
import org.apache.maven.execution.MavenExecutionRequest;
import org.apache.maven.execution.MavenSession;
import org.junit.jupiter.api.Test;

class MojoIoLifecycleParticipantTest {

    /**
     * A fetch turns p2's mirrors off as Tycho reads them, over what the build was told, the deprecated
     * switch too where it was said. The control: where it was not said, it is left unsaid.
     */
    @Test
    @SuppressWarnings("deprecation")
    void aFetchTurnsP2sMirrorsOff() {
        MavenExecutionRequest request = new DefaultMavenExecutionRequest();
        request.getUserProperties().setProperty("mojoio.resolve", "true");
        request.getUserProperties().setProperty("eclipse.p2.mirrors", "true");
        request.getSystemProperties().setProperty("tycho.disableP2Mirrors", "false");
        MavenSession session = new MavenSession(null, null, request, new DefaultMavenExecutionResult());

        new MojoIoLifecycleParticipant(null, null).afterSessionStart(session);

        assertEquals("false", session.getUserProperties().getProperty("eclipse.p2.mirrors"));
        assertEquals("true", session.getUserProperties().getProperty("tycho.disableP2Mirrors"));

        MavenExecutionRequest plain = new DefaultMavenExecutionRequest();
        plain.getUserProperties().setProperty("mojoio.resolve", "true");
        MavenSession unsaid = new MavenSession(null, null, plain, new DefaultMavenExecutionResult());
        new MojoIoLifecycleParticipant(null, null).afterSessionStart(unsaid);
        assertEquals("false", unsaid.getUserProperties().getProperty("eclipse.p2.mirrors"));
        assertFalse(unsaid.getUserProperties().containsKey("tycho.disableP2Mirrors"));

        MavenExecutionRequest build = new DefaultMavenExecutionRequest();
        MavenSession notAFetch = new MavenSession(null, null, build, new DefaultMavenExecutionResult());
        new MojoIoLifecycleParticipant(null, null).afterSessionStart(notAFetch);
        assertFalse(notAFetch.getUserProperties().containsKey("eclipse.p2.mirrors"), "a build that is no fetch is left as told");
    }
}
