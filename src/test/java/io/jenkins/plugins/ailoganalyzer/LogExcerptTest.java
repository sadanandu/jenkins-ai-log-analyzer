package io.jenkins.plugins.ailoganalyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.StringReader;
import org.junit.jupiter.api.Test;

class LogExcerptTest {

    @Test
    void smallLogIsKeptWholeAsPlainText() throws IOException {
        LogExcerpt log = LogExcerpt.read(
                new StringReader("one\r\n\u001b[8mha:////AAAA\u001b[0mtwo\n\n\u001b[31mERROR\u001b[0m three"));
        assertEquals("one\ntwo\nERROR three\n", log.text());
        assertFalse(log.excerpted());
    }

    @Test
    void errorAfterCarriageReturnProgressSurvives() throws IOException {
        StringBuilder raw = new StringBuilder("Cloning\r\n");
        for (int i = 0; i < 1_000; i++) {
            raw.append("Receiving objects: ").append(i).append("/1000\r");
        }
        LogExcerpt log = LogExcerpt.read(new StringReader(raw + "fatal: early EOF\n"));
        assertTrue(log.text().startsWith("Cloning\nReceiving objects: 0/1000\n"));
        assertTrue(log.text().endsWith("Receiving objects: 999/1000\nfatal: early EOF\n"));
        assertFalse(log.excerpted());
    }

    @Test
    void largeLogKeepsStartErrorContextAndEndInOrder() throws IOException {
        StringBuilder raw = new StringBuilder();
        for (int i = 0; i < 100_000; i++) {
            raw.append("line ").append(i).append(i == 50_000 ? " NullPointerException\n" : "\n");
        }
        LogExcerpt log = LogExcerpt.read(new StringReader(raw.toString()));
        String text = log.text();
        assertTrue(log.excerpted());
        assertTrue(text.length() <= LogExcerpt.MAX_CHARS + 100, "length " + text.length());
        assertTrue(text.startsWith("line 0\n"));
        assertTrue(text.endsWith("line 99999\n"));
        assertTrue(text.contains(" lines omitted ...]\nline 49995\n"));
        assertTrue(text.contains("line 50000 NullPointerException\n"));
        assertTrue(text.contains("line 50005\n[... "));

        // Every line is either present or counted by a marker.
        long lines = 0;
        for (String line : text.split("\n")) {
            lines += line.startsWith("[... ") ? Long.parseLong(line.split(" ")[1]) : 1;
        }
        assertEquals(100_000, lines);
    }

    @Test
    void manyErrorsStayWithinTheLimit() throws IOException {
        LogExcerpt log = LogExcerpt.read(new StringReader("ERROR again and again\n".repeat(50_000) + "the end\n"));
        assertTrue(log.text().length() <= LogExcerpt.MAX_CHARS + 100);
        assertTrue(log.text().endsWith("the end\n"));
    }

    @Test
    void singleEnormousLineIsCut() throws IOException {
        LogExcerpt log = LogExcerpt.read(new StringReader("x".repeat(5_000_000)));
        assertEquals("x".repeat(LogExcerpt.MAX_LINE) + " [... 4998000 characters omitted ...]\n", log.text());
        assertTrue(log.excerpted());
    }
}
