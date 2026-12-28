package io.jenkins.plugins.ailoganalyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.Util;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

class LogAnalysisTest {

    /** The contents of the files that a log is copied to. */
    private static List<String> copy(String log) throws IOException {
        Path directory = Files.createTempDirectory("LogAnalysisTest");
        try {
            LogAnalysis.copyLog(new StringReader(log), directory);
            String[] names = directory.toFile().list();
            Arrays.sort(names);
            List<String> files = new ArrayList<>();
            for (String name : names) {
                assertEquals(String.format("console-%03d.log", files.size() + 1), name);
                files.add(Files.readString(directory.resolve(name)));
            }
            return files;
        } finally {
            Util.deleteRecursive(directory.toFile());
        }
    }

    @Test
    void copyIsPlainTextWithTheSameLines() throws IOException {
        assertEquals(
                List.of("one\n\ntwo\nERROR three\n"),
                copy("one\r\n\r\n\u001b[8mha:////AAAA\u001b[0mtwo\n\u001b[31mERROR\u001b[0m three"));
        assertEquals(List.of(), copy(""));
    }

    @Test
    void errorAfterCarriageReturnProgressIsALineOfItsOwn() throws IOException {
        assertEquals(List.of("10%\n20%\nfatal: early EOF\n"), copy("10%\r20%\rfatal: early EOF\n"));
    }

    @Test
    void longLinesAreSplitAndNulsReplaced() throws IOException {
        String line = "x".repeat(LogAnalysis.MAX_LINE);
        assertEquals(List.of(line + "\n" + line + "\ny z\n"), copy(line + line + "y\0z"));
    }

    @Test
    void largeLogIsSplitBetweenLines() throws IOException {
        String log = "0123456789\n".repeat(2_000_000);
        List<String> files = copy(log);
        assertEquals(3, files.size());
        assertEquals(log, String.join("", files));
        for (String file : files) {
            assertTrue(file.startsWith("0") && file.endsWith("9\n"));
            assertTrue(file.length() <= LogAnalysis.MAX_FILE + LogAnalysis.MAX_LINE);
        }
    }

    @Test
    void collectedFilesKeepTheirPathsAndTimes() throws IOException {
        Path directory = Files.createTempDirectory("LogAnalysisTest");
        try {
            LogAnalysis.copyFiles(directory.resolve("nothing"), directory);
            Path file = directory.resolve("logs/workspace/a/b.log");
            Files.createDirectories(file.getParent());
            Files.write(file, "50%\rcaf\u00e9 \0\nend".getBytes(StandardCharsets.ISO_8859_1));
            Files.setLastModifiedTime(file, FileTime.fromMillis(1_000_000));
            LogAnalysis.copyFiles(directory.resolve("logs"), directory.resolve("copy"));
            Path copy = directory.resolve("copy/workspace/a/b.log");
            assertEquals("50%\ncaf\ufffd  \nend\n", Files.readString(copy));
            assertEquals(1_000_000, Files.getLastModifiedTime(copy).toMillis());
        } finally {
            Util.deleteRecursive(directory.toFile());
        }
    }
}
