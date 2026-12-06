package dev.frontseat.mojoio.extension;

import dev.frontseat.mojoio.spec.Json;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import org.apache.maven.MavenExecutionException;
import org.apache.maven.execution.MavenExecutionResult;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.execution.MojoExecutionEvent;
import org.apache.maven.execution.MojoExecutionListener;
import org.apache.maven.plugin.Mojo;
import javax.inject.Named;
import javax.inject.Singleton;
import java.util.IdentityHashMap;

/** A compact account of the native XML written by this build's test goals, on request only. */
@Named
@Singleton
public final class TestReport implements MojoExecutionListener {
    static final String PROPERTY = "mojoio.testReport";
    private final Map<MavenExecutionResult, Counts> builds = new WeakHashMap<>();

    record Stamp(Object fileKey, FileTime modified, long size) {}
    private record Reports(MojoExecutionEvent event, Path directory, Map<Path, Stamp> before, Counts count) {}
    private final Map<Mojo, Reports> active = new IdentityHashMap<>();
    private static final class Counts {
        long executed;
        boolean complete = true;
    }

    static String destination(MavenSession session) {
        return session.getUserProperties().getProperty(PROPERTY, session.getSystemProperties().getProperty(PROPERTY));
    }

    private Counts counts(MavenSession session) {
        return builds.computeIfAbsent(session.getResult(), ignored -> new Counts());
    }

    @Override
    public synchronized void beforeMojoExecution(MojoExecutionEvent event) {
        MavenSession session = event.getSession();
        if (destination(session) == null || !supported(event.getExecution())) return;
        var config = MojoIoConfig.from(session);
        if (!config.enabled() || config.graphOutput() != null) return;
        Counts count = counts(session);
        try {
            if (skipped(event)) return;
            var context = new ExecutionContext(session, event.getProject(), event.getExecution(), null);
            if (context.parameterNode("statelessTestsetReporter") != null
                    || context.parameterNode("disableXmlReport") != null
                    && Boolean.parseBoolean(String.valueOf(context.parameter("disableXmlReport")))) {
                throw new IOException("the runner uses a different XML reporter");
            }
            var directory = ((java.io.File) Resolution.call(event.getMojo(), "getReportsDirectory"))
                    .getCanonicalFile().toPath();
            for (Reports other : active.values()) {
                if (other.directory().equals(directory)) {
                    other.count().complete = false;
                    count.complete = false;
                }
            }
            active.put(event.getMojo(), new Reports(event, directory, files(directory), count));
        } catch (Exception unreadable) {
            incomplete(count, unreadable);
        }
    }

    @Override
    public void afterMojoExecutionSuccess(MojoExecutionEvent event) {
        collect(event, true);
    }

    @Override
    public void afterExecutionFailure(MojoExecutionEvent event) {
        collect(event, false);
    }

    private synchronized void collect(MojoExecutionEvent event, boolean passed) {
        var reports = active.remove(event.getMojo());
        if (reports == null) return;
        Counts count = reports.count();
        count.complete &= passed;
        try {
            boolean fresh = false;
            long executed = 0;
            for (var entry : files(reports.directory()).entrySet()) {
                if (entry.getValue().equals(reports.before().get(entry.getKey()))) {
                    continue;
                }
                if (!entry.getKey().getFileName().toString().endsWith(".xml")) {
                    incomplete(count, new IOException("the runner wrote diagnostics in " + entry.getKey()));
                    continue;
                }
                fresh = true;
                executed = Math.addExact(executed, executed(entry.getKey()));
            }
            count.executed = Math.addExact(count.executed, executed);
            if (!fresh && passed && !idle(event)) {
                throw new IOException("the runner had test candidates and left missing or ambiguous reports in "
                        + reports.directory());
            }
        } catch (Exception unreadable) {
            incomplete(count, unreadable);
        }
    }

    private static boolean skipped(MojoExecutionEvent event) throws ReflectiveOperationException {
        if ("org.eclipse.tycho".equals(event.getExecution().getGroupId())) {
            return Boolean.FALSE.equals(Resolution.call(event.getMojo(), "isCompatiblePackagingType",
                    event.getProject().getPackaging())) || Boolean.TRUE.equals(Resolution.call(event.getMojo(), "shouldSkip"));
        }
        return Boolean.TRUE.equals(Resolution.call(event.getMojo(), "isSkipExecution"));
    }

    /** Only the configured runner can establish that an empty report directory means idle. */
    private static boolean idle(MojoExecutionEvent event) throws ReflectiveOperationException {
        var mojo = event.getMojo();
        if ("org.eclipse.tycho".equals(event.getExecution().getGroupId())) {
            return Integer.valueOf(0).equals(Resolution.call(Resolution.call(mojo, "scanForTests"), "size"));
        }
        return !hasSuites(event)
                && Boolean.TRUE.equals(Resolution.call(Resolution.call(mojo, "scanForTestClasses"), "isEmpty"));
    }

    private static boolean hasSuites(MojoExecutionEvent event) throws ReflectiveOperationException {
        if (!event.getExecution().getMojoDescriptor().getParameterMap().containsKey("suiteXmlFiles")) return false;
        Mojo mojo = event.getMojo();
        try {
            return Boolean.TRUE.equals(Resolution.call(mojo, "hasSuiteXmlFiles"));
        } catch (NoSuchMethodException removed) {
            // Surefire 3.6.0 retains the configured field without the accessor.
            for (Class<?> type = mojo.getClass(); type != null; type = type.getSuperclass()) {
                try {
                    var field = type.getDeclaredField("suiteXmlFiles");
                    field.setAccessible(true);
                    var suites = (java.io.File[]) field.get(mojo);
                    return suites != null && suites.length != 0;
                } catch (NoSuchFieldException inherited) {
                    // The field can belong to the superclass of the injected mojo.
                }
            }
            throw removed;
        }
    }

    private static boolean supported(MojoExecution mojo) {
        return Resolution.isTestRunner(mojo) || "org.eclipse.tycho".equals(mojo.getGroupId())
                && "tycho-surefire-plugin".equals(mojo.getArtifactId())
                && ("test".equals(mojo.getGoal()) || "plugin-test".equals(mojo.getGoal()));
    }

    private static void incomplete(Counts count, Exception cause) {
        count.complete = false;
        org.slf4j.LoggerFactory.getLogger(TestReport.class).warn("[mojo-io] incomplete test report: {}", cause.toString());
    }

    private static Map<Path, Stamp> files(Path directory) throws IOException {
        Map<Path, Stamp> files = new HashMap<>();
        try (var entries = Files.newDirectoryStream(directory, "{TEST-*.xml,*.dump,*.dumpstream}")) {
            for (Path entry : entries) {
                var stat = Files.readAttributes(entry, BasicFileAttributes.class);
                if (!stat.isRegularFile()) {
                    throw new IOException(entry + " is not a test report file");
                }
                files.put(entry, new Stamp(stat.fileKey(), stat.lastModifiedTime(), stat.size()));
            }
        } catch (NoSuchFileException absent) {
            if (!directory.equals(Path.of(absent.getFile()))) {
                throw absent;
            }
        }
        return files;
    }

    /** Reads to the closing tag. A truncated report or an error outside a case cannot pass. */
    static long executed(Path file) throws IOException, XMLStreamException {
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        long ran = 0;
        boolean testcase = false;
        boolean skipped = false;
        int depth = 0;
        int caseDepth = 0;
        try (var input = Files.newInputStream(file)) {
            var xml = factory.createXMLStreamReader(input);
            try {
                while (xml.hasNext()) {
                    int event = xml.next();
                    if (event == XMLStreamConstants.START_ELEMENT) {
                        String name = xml.getLocalName();
                        if (depth++ == 0 && !"testsuite".equals(name) && !"testsuites".equals(name)) {
                            throw new IOException(file + " is not JUnit XML");
                        }
                        if ("testcase".equals(name)) {
                            if (testcase) throw new IOException(file + " holds a nested testcase");
                            testcase = true;
                            caseDepth = depth;
                            skipped = false;
                        } else if (testcase && depth == caseDepth + 1 && "skipped".equals(name)) {
                            skipped = true;
                        } else if (!testcase && "error".equals(name)) {
                            throw new IOException(file + " reports a failure outside a test case");
                        }
                    } else if (event == XMLStreamConstants.END_ELEMENT) {
                        if (testcase && depth == caseDepth) {
                            if (!skipped) ran++;
                            testcase = false;
                        }
                        depth--;
                    }
                }
            } finally {
                xml.close();
            }
        }
        return ran;
    }

    synchronized void finish(MavenSession session, boolean successful) throws MavenExecutionException {
        String path = destination(session);
        if (path == null) return;
        Counts count = counts(session);
        builds.remove(session.getResult());
        // Maven 3 propagates a normal MojoFailureException without issuing
        // afterExecutionFailure. The runner's closed XML still counts.
        for (Reports run : java.util.List.copyOf(active.values())) {
            if (run.count() == count) collect(run.event(), false);
        }
        try {
            Path destination = Path.of(session.getRequest().getBaseDirectory()).resolve(path);
            Files.writeString(destination, Json.write(Map.of("executed", count.executed,
                    "complete", count.complete && successful)));
        } catch (IOException | RuntimeException cannotWrite) {
            throw new MavenExecutionException("cannot write test report " + path, cannotWrite);
        }
    }
}
