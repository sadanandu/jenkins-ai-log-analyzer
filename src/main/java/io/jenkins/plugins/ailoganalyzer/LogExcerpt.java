package io.jenkins.plugins.ailoganalyzer;

import hudson.console.ConsoleNote;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.regex.Pattern;

/**
 * Plain text of a console log, read in one pass with bounded memory. Empty lines are dropped. A log of up to
 * {@link #MAX_CHARS} is otherwise kept whole, except that lines over {@link #MAX_LINE} are cut.
 * A larger one is reduced to its start, the lines around likely errors, and its end, with markers for what is missing.
 */
final class LogExcerpt {

    static final int MAX_CHARS = 100_000;
    static final int MAX_LINE = 2_000;
    private static final int HEAD = 15_000;
    private static final int HEAD_AND_ERRORS = 60_000;
    private static final int TAIL = MAX_CHARS - HEAD_AND_ERRORS;
    /** Raw lines are cut later than {@link #MAX_LINE} because hidden console notes make them longer. */
    private static final int MAX_RAW_LINE = 16_000;

    private static final int CONTEXT = 5;
    private static final Pattern ERROR = Pattern.compile(
            "error|exception|fail|fatal|denied|timed out|timeout|traceback|panic|cannot |not found|no such|killed|abort",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ANSI_COLOR = Pattern.compile("\u001b\\[[0-9;]*[mK]");

    private static final class Line {
        final String text;
        boolean nearError;

        Line(String text, boolean nearError) {
            this.text = text;
            this.nearError = nearError;
        }
    }

    private final StringBuilder kept = new StringBuilder();
    /** The latest lines, which wait here until it is known whether an error follows them. */
    private final Deque<Line> tail = new ArrayDeque<>();

    private int tailChars;
    private int tailLimit = MAX_CHARS;
    private int contextLeft;
    private int omittedLines;
    private boolean excerpted;

    private LogExcerpt() {}

    static LogExcerpt read(Reader source) throws IOException {
        LogExcerpt log = new LogExcerpt();
        Reader reader = new BufferedReader(source);
        StringBuilder line = new StringBuilder();
        long dropped = 0;
        for (int c; (c = reader.read()) != -1; ) {
            if (c == '\n' || c == '\r') { // progress output ends its lines with '\r' alone
                if (line.length() > 0) {
                    log.add(line.toString(), dropped);
                }
                line.setLength(0);
                dropped = 0;
            } else if (line.length() < MAX_RAW_LINE) {
                line.append((char) c);
            } else {
                dropped++;
            }
        }
        if (line.length() > 0) {
            log.add(line.toString(), dropped);
        }
        log.markOmission();
        log.tail.forEach(l -> log.kept.append(l.text));
        return log;
    }

    String text() {
        return kept.toString();
    }

    boolean excerpted() {
        return excerpted;
    }

    private void add(String raw, long dropped) {
        String text = ANSI_COLOR.matcher(ConsoleNote.removeNotes(raw)).replaceAll("").stripTrailing();
        if (text.length() > MAX_LINE) {
            dropped += text.length() - MAX_LINE;
            text = text.substring(0, MAX_LINE);
        }
        if (dropped > 0) {
            text += " [... " + dropped + " characters omitted ...]";
            excerpted = true;
        }
        if (ERROR.matcher(text).find()) {
            contextLeft = CONTEXT + 1;
            Iterator<Line> previous = tail.descendingIterator();
            for (int i = 0; i < CONTEXT && previous.hasNext(); i++) {
                previous.next().nearError = true;
            }
        }
        tail.add(new Line(text + "\n", contextLeft > 0));
        contextLeft = Math.max(0, contextLeft - 1);
        tailChars += text.length() + 1;
        if (tailChars > tailLimit) {
            tailLimit = TAIL;
            while (tailChars > tailLimit) {
                evict(tail.remove());
            }
        }
    }

    private void evict(Line line) {
        tailChars -= line.text.length();
        if (kept.length() + line.text.length() <= (line.nearError ? HEAD_AND_ERRORS : HEAD)) {
            markOmission();
            kept.append(line.text);
        } else {
            omittedLines++;
        }
    }

    private void markOmission() {
        if (omittedLines > 0) {
            kept.append("[... ").append(omittedLines).append(" lines omitted ...]\n");
            omittedLines = 0;
            excerpted = true;
        }
    }
}
