package io.jenkins.plugins.ailoganalyzer;

import hudson.AbortException;
import hudson.PluginWrapper;
import hudson.ProxyConfiguration;
import hudson.Util;
import hudson.console.ConsoleNote;
import hudson.model.Run;
import hudson.util.DaemonThreadFactory;
import hudson.util.NamingThreadFactory;
import hudson.util.Secret;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.net.Proxy;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import jenkins.model.Jenkins;
import jenkins.util.SystemProperties;
import net.sf.json.JSONObject;

/**
 * Runs WEB-INF/harness/analyze.py on a copy of a build's console log and the files of {@link LogCollector}, in a
 * separate process. All that it leaves behind is a report and a run log in one directory of the build.
 */
final class LogAnalysis {

    static final String REPORT = "report.txt";
    static final String RUN_LOG = "run.jsonl";

    private static final Logger LOGGER = Logger.getLogger(LogAnalysis.class.getName());
    private static final int TIMEOUT_SECONDS =
            SystemProperties.getInteger(LogAnalysis.class.getName() + ".timeoutSeconds", 600);
    private static final int MAX_CONCURRENT = 2;
    /** search_logs skips lines over 64 KiB and gives up on slow scans, so lines and files stay well below that. */
    static final int MAX_LINE = 16_000;

    static final int MAX_FILE = 8 * 1024 * 1024;
    private static final String NOTHING_COLLECTED = "{'collected': [], 'skipped': {}, 'problems': ["
            + "'When this build ended, no files were collected: it was turned off or failed, or the plugin was older.']}";
    private static final Pattern ANSI_COLOR = Pattern.compile("\u001b\\[[0-9;]*[mK]");

    /** Builds with an analysis that is queued or running. */
    private static final Set<String> RUNNING = ConcurrentHashMap.newKeySet();

    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(
            MAX_CONCURRENT, new NamingThreadFactory(new DaemonThreadFactory(), "AI log analysis"));

    private LogAnalysis() {}

    static Path directory(Run<?, ?> run) {
        return run.getRootDir().toPath().resolve("ai-log-analysis");
    }

    static boolean isRunning(Run<?, ?> run) {
        return RUNNING.contains(run.getExternalizableId());
    }

    /** Queues an analysis, unless the build already has one. */
    static void start(Run<?, ?> run) throws IOException {
        if (!RUNNING.add(run.getExternalizableId())) {
            return;
        }
        try {
            Path directory = directory(run);
            if (!Files.exists(directory)) {
                Files.createDirectory(directory);
            }
            Path runLog = directory.resolve(RUN_LOG);
            record(runLog, "start", Map.of("user", Jenkins.getAuthentication2().getName()));
            EXECUTOR.execute(() -> {
                try {
                    analyze(run, directory);
                } finally {
                    RUNNING.remove(run.getExternalizableId());
                }
            });
        } catch (IOException | RuntimeException e) {
            RUNNING.remove(run.getExternalizableId());
            throw e;
        }
    }

    private static void analyze(Run<?, ?> run, Path directory) {
        Path work = null;
        try {
            String problem;
            try {
                work = Files.createTempDirectory("ai-log-analysis-").toRealPath();
                problem = runProcess(run, directory, work);
            } catch (AbortException e) {
                problem = e.getMessage();
            } catch (IOException | RuntimeException e) {
                LOGGER.log(Level.WARNING, e, () -> "Could not analyze the log of " + run);
                problem = "The analysis could not run. The Jenkins system log has the reason.";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                problem = "The analysis was interrupted.";
            }
            if (problem != null) {
                record(directory.resolve(RUN_LOG), "end", Map.of("status", "failed", "message", problem));
            }
        } catch (IOException e) { // for example because the build was deleted
            LOGGER.log(Level.WARNING, e, () -> "Could not write the analysis result of " + run);
        } finally {
            if (work != null) {
                try {
                    Util.deleteRecursive(work.toFile());
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING, "Could not delete a temporary copy of a log", e);
                }
            }
        }
    }

    /** Returns null if the process wrote the end of its run log itself, or else a message for the user. */
    private static String runProcess(Run<?, ?> run, Path directory, Path work)
            throws IOException, InterruptedException {
        ModelConfiguration configuration = ModelConfiguration.get();
        if (configuration.getUrl() == null || configuration.getModel() == null) {
            return "AI Log Analyzer is not configured. "
                    + "An administrator must set its URL and model under Manage Jenkins > System.";
        }
        Path logs = Files.createDirectory(work.resolve("logs"));
        try (Reader reader = run.getLogText().readAll()) {
            copyLog(reader, Files.createDirectory(logs.resolve("console")));
        }
        String collection = NOTHING_COLLECTED;
        if (Files.exists(directory.resolve(LogCollector.COLLECTION))) { // written last, when all files are there
            collection = Files.readString(directory.resolve(LogCollector.COLLECTION));
            copyFiles(directory.resolve(LogCollector.LOGS), logs);
        }
        JSONObject settings = new JSONObject()
                .element("logs", logs.toString())
                .element("collection", JSONObject.fromObject(collection))
                .element("report", directory.resolve(REPORT).toString())
                .element("result", String.valueOf(run.getResult()))
                .element("url", configuration.getUrl())
                .element("model", configuration.getModel())
                .element("apiKey", Secret.toString(configuration.getApiKey()).trim())
                .element("proxy", proxyFor(configuration.getUrl()))
                .element("mcpUrl", Util.fixNull(configuration.getMcpUrl()))
                .element("mcpToken", Secret.toString(configuration.getMcpToken()).trim())
                .element("mcpProxy", proxyFor(configuration.getMcpUrl()));

        Path errors = work.resolve("stderr");
        ProcessBuilder builder = new ProcessBuilder(
                        System.getenv().getOrDefault("LOG_ANALYSIS_PYTHON", "python3"), "-s", "-B", script())
                .directory(work.toFile())
                .redirectOutput(ProcessBuilder.Redirect.appendTo(
                        directory.resolve(RUN_LOG).toFile()))
                .redirectError(errors.toFile());
        builder.environment().keySet().retainAll(Set.of("PATH", "LOG_ANALYSIS_SRT", "LOG_ANALYSIS_NODE"));
        builder.environment().put("HOME", work.toString());

        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            return "Python could not be started: " + e.getMessage();
        }
        // The process ends when its stdin closes, so stdin stays open until then, and closes if Jenkins dies.
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write((settings + "\n").getBytes(StandardCharsets.UTF_8));
            stdin.flush();
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                return "The analysis did not finish within " + TIMEOUT_SECONDS + " seconds.";
            }
        } catch (IOException e) {
            // it ended before it read its settings, and stderr says why
        } finally {
            // stdin is closed now, on which the process stops its sandbox, cleans up and ends
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor();
            }
        }
        String output = Files.readString(errors);
        if (!output.isBlank()) {
            LOGGER.warning(() -> "Analysis of " + run + ": " + output);
        }
        return process.exitValue() == 0
                ? null
                : "The analysis process stopped with exit code " + process.exitValue()
                        + ". The Jenkins system log may have the reason.";
    }

    private static String script() throws IOException {
        PluginWrapper plugin = Jenkins.get().getPluginManager().getPlugin("ai-log-analyzer");
        if (plugin == null) {
            throw new IOException("The plugin's own files were not found");
        }
        try {
            return Path.of(plugin.baseResourceURL.toURI())
                    .resolve("WEB-INF/harness/analyze.py")
                    .toString();
        } catch (URISyntaxException e) {
            throw new IOException(e);
        }
    }

    /** The Jenkins proxy as a URL, or an empty string if the target is reached without it. */
    private static String proxyFor(String target) {
        ProxyConfiguration proxy = Jenkins.get().getProxy();
        if (proxy == null || target == null) {
            return "";
        }
        String host = URI.create(target).getHost();
        if (host == null || proxy.createProxy(host) == Proxy.NO_PROXY) {
            return "";
        }
        String login = Util.fixEmpty(proxy.getUserName()) == null
                ? ""
                : Util.rawEncode(proxy.getUserName()) + ":"
                        + Util.rawEncode(Secret.toString(proxy.getSecretPassword())) + "@";
        return "http://" + login + proxy.getName() + ":" + proxy.getPort();
    }

    /** Copies collected files as plain text, under the same paths and with the same times. */
    static void copyFiles(Path source, Path target) throws IOException {
        if (!Files.exists(source)) {
            return;
        }
        try (Stream<Path> files = Files.walk(source)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                Path copy = target.resolve(source.relativize(file));
                Files.createDirectories(copy.getParent());
                try (Reader reader = new InputStreamReader(Files.newInputStream(file), StandardCharsets.UTF_8)) {
                    copyLog(reader, Long.MAX_VALUE, number -> copy);
                }
                Files.setLastModifiedTime(copy, Files.getLastModifiedTime(file));
            }
        }
    }

    /** Copies a console log as plain text into numbered files. */
    static void copyLog(Reader source, Path directory) throws IOException {
        copyLog(source, MAX_FILE, number -> directory.resolve(String.format("console-%03d.log", number)));
    }

    /**
     * Every line ends with '\n', also those that progress output ends with '\r' alone, because search_logs takes only
     * '\n' as the end of a line.
     */
    private static void copyLog(Reader source, long maxFile, IntFunction<Path> names) throws IOException {
        Reader reader = new BufferedReader(source);
        StringBuilder line = new StringBuilder();
        int previous = 0;
        int c = reader.read();
        for (int number = 1; c != -1; number++) {
            Path file = names.apply(number);
            try (Writer writer = new BufferedWriter(
                    new OutputStreamWriter(Files.newOutputStream(file), StandardCharsets.UTF_8))) {
                for (long size = 0; c != -1 && size < maxFile; previous = c, c = reader.read()) {
                    boolean end = c == '\n' || c == '\r';
                    if (c == '\n' && previous == '\r') {
                        continue;
                    }
                    if (!end) {
                        line.append(c == 0 ? ' ' : (char) c); // a NUL would make the file binary to search_logs
                    }
                    if (end || line.length() == MAX_LINE) {
                        size += write(line, writer);
                    }
                }
                if (c == -1 && line.length() > 0) {
                    write(line, writer);
                }
            }
        }
    }

    private static int write(StringBuilder line, Writer writer) throws IOException {
        String text = ANSI_COLOR.matcher(ConsoleNote.removeNotes(line.toString())).replaceAll("");
        writer.write(text);
        writer.write('\n');
        line.setLength(0);
        return text.length() + 1;
    }

    private static void record(Path runLog, String event, Map<String, String> fields) throws IOException {
        JSONObject record = new JSONObject()
                .element("time", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString())
                .element("event", event);
        record.putAll(fields);
        Files.writeString(runLog, record + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }
}
