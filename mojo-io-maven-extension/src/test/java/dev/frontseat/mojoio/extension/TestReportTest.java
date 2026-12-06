package dev.frontseat.mojoio.extension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.xml.stream.XMLStreamException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TestReportTest {
    @TempDir Path directory;

    @Test
    void countsClosedCasesAndRejectsAnIncompleteOrUnrelatedReport() throws Exception {
        Path report = directory.resolve("TEST-suite.xml");
        Files.writeString(report, "<testsuite><testcase/><testcase><skipped/></testcase>"
                + "<testcase><failure/></testcase></testsuite>");
        assertEquals(2, TestReport.executed(report));
        Files.writeString(report, "<testsuite><testcase/>");
        assertThrows(XMLStreamException.class, () -> TestReport.executed(report));
        Files.writeString(report, "<testsuite><error/></testsuite>");
        assertThrows(IOException.class, () -> TestReport.executed(report));
        Files.writeString(report, "<project/>");
        assertThrows(IOException.class, () -> TestReport.executed(report));
    }
}
