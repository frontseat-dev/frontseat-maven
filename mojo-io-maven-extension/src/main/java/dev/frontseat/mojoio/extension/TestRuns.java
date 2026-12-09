package dev.frontseat.mojoio.extension;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.stream.Stream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;

/**
 * Whether a build ran a test, as it ran ({@code mojoio.idleExitCode}): told by what each test execution
 * wrote, never predicted from how the build is configured.
 *
 * <p>Surefire's {@code test} and Failsafe's {@code integration-test} write a report for each test set they
 * run, {@code TEST-*.xml} in their {@code reportsDirectory}, whose {@code tests} counts its tests. An
 * execution its switches skip as it runs ({@code skip}, {@code skipTests}, {@code skipITs},
 * {@code skipExec}) ran none; any other ran tests where its report directory holds, once it has run, a
 * report that counts one. A report of tests all skipped counts them, so they ran. A report an earlier
 * build left is not told from one rewritten with the same bytes (no report says when it was written), so
 * it counts too: such a build exits 0, never idle where a test may have run. One told to write no such
 * report ({@code disableXmlReport}, or a {@code statelessTestsetReporter} of its own), whose reports
 * cannot be read, or whose report directory cannot be said, is taken to have run tests. So is any other
 * execution bound to the {@code test} or {@code integration-test} phase, and any goal named on the
 * command line (bound to no phase): a runner nobody here knows (Tycho's, ScalaTest's, a JavaScript test
 * run, {@code exec:exec}). The build is idle only where every test it may have run is known not to have
 * run.
 *
 * <p>Not seen: a runner nobody here knows bound to another phase ({@code verify}, say). Frontseat's
 * Maven plugin runs lifecycle phases alone, so a test it runs is in one of these phases or Surefire's or
 * Failsafe's.
 */
final class TestRuns {

    /** The phases Maven runs tests in, where an execution nobody knows is taken for a runner. */
    private static final Set<String> TEST_PHASES = Set.of("test", "integration-test");

    /** Per build: whether a test may have run. */
    private static final Map<MavenSession, Boolean> RAN = Collections.synchronizedMap(new WeakHashMap<>());

    private TestRuns() {}

    /**
     * A test execution about to run: the directory it writes its reports to, {@code null} where they are
     * no reports this reads, and whether its switches skip it.
     */
    record Before(Path directory, boolean skipped) {}

    /**
     * A known test execution about to run: where it writes its reports and whether its switches skip it,
     * as the build stands when it runs; {@code null} where it is no test execution, or one whose switches
     * cannot be read (it is counted as having run tests when it has run, see {@link #after}).
     */
    static Before before(MavenSession session, MavenProject project, MojoExecution m) {
        if (!Resolution.isTestRunner(m)) {
            return null;
        }
        boolean skipped;
        try {
            skipped = Boolean.TRUE.equals(TaskGraphCollector.skip(new ExecutionContext(session, project, m, null), false, TaskGraphCollector.SKIPS));
        } catch (RuntimeException unsaid) {
            return null;
        }
        return new Before(reports(session, project, m), skipped);
    }

    /** Records what {@code m} ran, once it has run, from what its report directory held before. */
    static void after(MavenSession session, MojoExecution m, Before before) {
        if (Resolution.isTestRunner(m)) {
            if (before == null || (!before.skipped() && (before.directory() == null || counted(before.directory())))) {
                RAN.put(session, true);
            }
        } else if (m.getLifecyclePhase() == null || TEST_PHASES.contains(m.getLifecyclePhase())) {
            RAN.put(session, true);
        }
    }

    /** The property a build is told its idle exit code by. */
    static final String EXIT_CODE = "mojoio.idleExitCode";

    /** Classworlds' launcher, whose {@code main} exits the process with what Maven returns to it. */
    private static final String LAUNCHER = "org.codehaus.plexus.classworlds.launcher.Launcher";

    /** Maven 4's command line, and the property by which its launcher runs another (mvnsh, mvnenc, mvnup). */
    private static final String MAVEN_CLING = "org.apache.maven.cling.MavenCling";

    /**
     * Whether this thread runs Maven's command line, which exits the process with Maven's own code: called
     * from classworlds' {@code Launcher.main} (directly, or through a wrapper's main in the same JVM), into
     * Maven 3's {@code MavenCli.main} or Maven 4's {@code MavenCling.main} told to run itself
     * ({@code maven.mainClass} unset or {@link #MAVEN_CLING}). Not an embedder that returns from Maven
     * ({@code Launcher.mainWithExitCode}, {@code MavenCli.doMain}), mvnd's daemon, nor Maven 4's shell.
     */
    static boolean commandLine() {
        return commandLine(Thread.currentThread().getStackTrace(), System.getProperty("maven.mainClass"));
    }

    static boolean commandLine(StackTraceElement[] stack, String mainClass) {
        boolean launched = false;
        boolean maven3 = false;
        boolean maven4 = false;
        for (StackTraceElement frame : stack) {
            if (!"main".equals(frame.getMethodName())) {
                continue;
            }
            launched |= LAUNCHER.equals(frame.getClassName());
            maven3 |= "org.apache.maven.cli.MavenCli".equals(frame.getClassName());
            maven4 |= MAVEN_CLING.equals(frame.getClassName());
        }
        return launched && (maven3 || (maven4 && (mainClass == null || MAVEN_CLING.equals(mainClass))));
    }

    /**
     * The code the build exits with where it ran no test ({@link #EXIT_CODE}), or {@code null} where it was
     * told none; refused by name where it is not one of 2 to 255 (0 is a build that passed, 1 one that
     * failed), in mvnd's daemon ({@code daemon}), whose process outlives the build, and anywhere else that
     * is not Maven's command line ({@code commandLine}, see {@link #commandLine()}), whose process would
     * be given the code as it later exits.
     */
    static Integer exitCode(MavenSession session, boolean daemon, boolean commandLine) {
        String told = session.getUserProperties().getProperty(EXIT_CODE,
                session.getSystemProperties().getProperty(EXIT_CODE));
        if (told == null || told.isBlank()) {
            return null;
        }
        if (daemon) {
            throw new Resolution.Refused("idle-exit-in-mvnd", EXIT_CODE + " ends the process the build runs in, "
                    + "and mvnd's daemon outlives the build. Run the build with mvn.");
        }
        if (!commandLine) {
            throw new Resolution.Refused("idle-exit-outside-command-line", EXIT_CODE + " sets the exit code of "
                    + "Maven's command line (mvn), and this process is not it. Run the build with mvn.");
        }
        try {
            int code = Integer.parseInt(told.trim());
            if (code >= 2 && code <= 255) {
                return code;
            }
        } catch (NumberFormatException notANumber) {
            // refused below
        }
        throw new Resolution.Refused("idle-exit-code", EXIT_CODE + " is no code from 2 to 255 (0 is a build "
                + "that passed, 1 one that failed, and no process exits with another).");
    }

    /** Whether the build ran no test, as far as it was seen to. */
    static boolean idle(MavenSession session) {
        return !RAN.getOrDefault(session, false);
    }

    /** The directory the execution writes its reports to, or {@code null} where they are no reports this reads. */
    private static Path reports(MavenSession session, MavenProject project, MojoExecution m) {
        ExecutionContext context = new ExecutionContext(session, project, m, null);
        try {
            if (Boolean.parseBoolean(String.valueOf(context.parameter("disableXmlReport")))
                    || context.parameterNode("statelessTestsetReporter") != null) {
                return null;
            }
            Object directory = context.parameter("reportsDirectory");
            if (directory == null) {
                return null;
            }
            File file = new File(String.valueOf(directory));
            return (file.isAbsolute() ? file : new File(project.getBasedir(), file.getPath())).toPath();
        } catch (NotCacheableException | RuntimeException unsaid) {
            return null;
        }
    }

    /** Whether a {@code TEST-*.xml} of the directory counts a test; true where the directory cannot be listed. */
    static boolean counted(Path directory) {
        if (!Files.isDirectory(directory)) {
            return false;
        }
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(TestRuns::report).anyMatch(f -> tests(f) != 0);
        } catch (IOException | java.io.UncheckedIOException e) {
            return true;
        }
    }

    private static boolean report(Path f) {
        String name = f.getFileName().toString();
        return name.startsWith("TEST-") && name.endsWith(".xml") && Files.isRegularFile(f);
    }

    /** The tests a report counts, its root's {@code tests}; -1 where it cannot be read. */
    static long tests(Path report) {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        try (var in = Files.newInputStream(report)) {
            XMLStreamReader xml = factory.createXMLStreamReader(in);
            while (xml.hasNext()) {
                if (xml.next() == XMLStreamConstants.START_ELEMENT) {
                    String tests = xml.getAttributeValue(null, "tests");
                    return tests == null ? -1 : Long.parseLong(tests.trim());
                }
            }
            return -1;
        } catch (IOException | XMLStreamException | NumberFormatException unread) {
            return -1;
        }
    }
}
