package com.example.idle.extension;

import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenSession;

/** Fails the build as its session ends, where told {@code -Didle.failAfterSession=true}. */
@Named("idle-fail-after-session")
@Singleton
public class FailAfterSession extends AbstractMavenLifecycleParticipant {

    @Override
    public void afterSessionEnd(MavenSession session) throws MavenExecutionException {
        if (Boolean.parseBoolean(session.getUserProperties().getProperty("idle.failAfterSession"))) {
            throw new MavenExecutionException("failed after the session, as told", (java.io.File) null);
        }
    }
}
