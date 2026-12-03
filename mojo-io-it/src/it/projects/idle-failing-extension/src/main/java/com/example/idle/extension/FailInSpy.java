package com.example.idle.extension;

import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.eventspy.AbstractEventSpy;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenExecutionResult;

/** Adds an exception to Maven's result as it is handed it, where told {@code -Didle.failInSpy=true}. */
@Named("idle-fail-in-spy")
@Singleton
public class FailInSpy extends AbstractEventSpy {

    private boolean fail;

    @Override
    public void onEvent(Object event) {
        if (event instanceof ExecutionEvent e && e.getType() == ExecutionEvent.Type.SessionStarted) {
            fail = Boolean.parseBoolean(e.getSession().getUserProperties().getProperty("idle.failInSpy"));
        } else if (event instanceof MavenExecutionResult result && fail) {
            result.addException(new IllegalStateException("failed in a spy, as told"));
        }
    }
}
