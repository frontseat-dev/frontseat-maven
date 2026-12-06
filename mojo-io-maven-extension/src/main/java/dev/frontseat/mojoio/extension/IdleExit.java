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
 * it, as it stands when the spies are closed, after every spy was handed it (one may add an exception to
 * it), and before the command line reads whether it has exceptions: in Maven 3.9.11,
 * {@code MavenCli.execute} calls {@code maven.execute(request)}, {@code eventSpyDispatcher.onEvent(result)}
 * and {@code eventSpyDispatcher.close()}, and returns 1 where {@code result.hasExceptions()} (0 with
 * {@code --fail-never}), else 0; in 4.0.0-rc-7, {@code MavenInvoker.doExecute} does the same, closing the
 * spies in a {@code finally}. A result with an exception is never idle, so it exits as Maven says. A dry
 * run ({@code mojoio.graph.output}), which runs nothing, is never idle either. A result of none makes Maven's command
 * line return 0, dispose its container, and return to classworlds' {@code Launcher.main}, which calls
 * {@code System.exit} with it. The code is given there, as late as the process allows: a shutdown hook,
 * added once the result is known, halts the process with it.
 *
 * <p>Not held: the hook halts the process, so another shutdown hook still running then is cut short,
 * and what the JVM does as it exits (a flight recording's dump, {@code deleteOnExit}) is not done; a
 * failure after the result, as Maven disposes its container or, in Maven 4, closes what its context
 * holds, and an interrupt (Ctrl-C, 130) as the process exits, exit with the code, since the hook cannot
 * read the status the process was exiting with. Only Maven's command line is served
 * ({@link TestRuns#exitCode}), with mojo-io a core extension: Maven tells a core extension's spies alone,
 * and as a build extension of a POM mojo-io runs nothing of its own, so the build exits as Maven says.
 */
@Named("mojo-io-idle-exit")
@Singleton
public class IdleExit implements EventSpy {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(IdleExit.class);

    private volatile MavenSession session;

    private volatile MavenExecutionResult result;

    @Override
    public void init(Context context) {
        // Nothing to set up: the session and its result come as events.
    }

    @Override
    public void onEvent(Object event) {
        if (event instanceof ExecutionEvent e && e.getType() == ExecutionEvent.Type.SessionStarted) {
            session = e.getSession();
        } else if (event instanceof MavenExecutionResult told) {
            result = told;
        }
    }

    /** Once every spy was handed the result: where it has no exception and the build ran no test, the code. */
    private void exit(MavenExecutionResult result) {
        MavenSession built = session;
        if (built == null || result == null || result.hasExceptions() || !TestRuns.idle(built)
                || MojoIoConfig.from(built).graphOutput() != null) {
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
        MavenExecutionResult told = result;
        try {
            exit(told);
        } finally {
            session = null;
            result = null;
        }
    }
}
