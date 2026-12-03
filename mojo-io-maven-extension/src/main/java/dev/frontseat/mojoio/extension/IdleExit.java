package dev.frontseat.mojoio.extension;

import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.eventspy.EventSpy;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenExecutionResult;
import org.apache.maven.execution.MavenSession;

/**
 * Exits with the code the build was told ({@code mojoio.idleExitCode}) where Maven's own result says it
 * passed and it ran no test ({@link TestRuns}).
 *
 * <p>It is decided from the {@link MavenExecutionResult} Maven's command line hands its event spies once
 * {@code DefaultMaven.execute} has returned, every lifecycle participant's {@code afterSessionEnd} among
 * it, and before the command line reads whether the result has exceptions: in Maven 3.9.11,
 * {@code MavenCli.execute} calls {@code maven.execute(request)}, {@code eventSpyDispatcher.onEvent(result)}
 * and {@code eventSpyDispatcher.close()}, and returns 1 where {@code result.hasExceptions()} (0 with
 * {@code --fail-never}), else 0; in 4.0.0-rc-7, {@code MavenInvoker.doExecute} does the same. A result
 * with an exception is never idle, so it exits as Maven says. A result of none makes Maven's command
 * line return 0, dispose its container, and return to classworlds' {@code Launcher.main}, which calls
 * {@code System.exit} with it. The code is given there, as late as the process allows: a shutdown hook,
 * added once the result is known, halts the process with it.
 *
 * <p>Not held: the hook halts the process, so another shutdown hook still running then is cut short;
 * and a failure as Maven disposes its container, after the result (which classworlds' launcher exits
 * 100 for), exits with the code. Only Maven's command line is served ({@link TestRuns#exitCode}).
 */
@Named("mojo-io-idle-exit")
@Singleton
public class IdleExit implements EventSpy {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(IdleExit.class);

    /** Whether Maven's command line gave this spy its events: it does so for a core extension alone. */
    private volatile boolean initialized;

    private volatile MavenSession session;

    @Override
    public void init(Context context) {
        initialized = true;
    }

    /** Whether this spy is given Maven's events, so that it can be told its result. */
    boolean initialized() {
        return initialized;
    }

    @Override
    public void onEvent(Object event) {
        if (event instanceof ExecutionEvent e && e.getType() == ExecutionEvent.Type.SessionStarted) {
            session = e.getSession();
        } else if (event instanceof MavenExecutionResult result) {
            exit(result);
        }
    }

    private void exit(MavenExecutionResult result) {
        MavenSession built = session;
        if (built == null || result.hasExceptions() || !TestRuns.idle(built)) {
            return;
        }
        Integer code;
        try {
            code = TestRuns.exitCode(built, false, true);
        } catch (Resolution.Refused refused) {
            // Refused as the projects were read, and the build failed then.
            return;
        }
        if (code == null) {
            return;
        }
        LOG.info("[mojo-io] IDLE no test ran: exiting {} ({})", code, TestRuns.EXIT_CODE);
        int status = code;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> Runtime.getRuntime().halt(status), "mojo-io-idle-exit"));
    }

    @Override
    public void close() {
        session = null;
    }
}
