package io.jenkins.plugins.ailoganalyzer;

import hudson.Extension;
import hudson.FilePath;
import hudson.model.AbstractBuild;
import hudson.model.Computer;
import hudson.model.Node;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.model.listeners.RunListener;
import hudson.remoting.VirtualChannel;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Serializable;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import jenkins.MasterToSlaveFileCallable;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.apache.tools.ant.types.selectors.SelectorUtils;

/**
 * Copies the log files that a build wrote in its workspaces into the build's directory when the build ends. Later they
 * could be overwritten, cleaned up, or out of reach with their agent. Unit tests: LogCollectorTest.
 */
@Extension
public final class LogCollector extends RunListener<Run<?, ?>> {

    /** What was collected, and what was not and why. */
    static final String COLLECTION = "collection.json";
    /** The collected files, under the paths that the model sees. */
    static final String LOGS = "logs";

    static final int MAX_FILES = 200;
    static final int MAX_FILE_BYTES = 10 * 1024 * 1024;
    static final long MAX_BUILD_BYTES = 50 * 1024 * 1024;
    /** How many skipped files are named. The others are only counted. */
    static final int MAX_LISTED = 1_000;
    /** Limits on looking for files in a workspace and on copying them, because the build does not end before that. */
    private static final int MAX_FOUND = 100_000;

    private static final long MAX_NANOS = 60_000_000_000L;
    private static final int TEXT_CHECK_BYTES = 8_000;

    /** The same names as PRIVATE_NAMES in tools.py. */
    static final Set<String> PRIVATE_NAMES = Set.of(
            ".git", ".ssh", ".aws", ".codex", ".log-analysis-harness", ".api_key", ".netrc", ".npmrc", ".env");

    private static final Pattern KEY_NAME = Pattern.compile(
            "id_(rsa|dsa|ecdsa|ed25519).*|.*\\.(pem|key|p8|p12|pfx|jks|keystore|ppk|gpg|kdbx|crt|cer|der)");
    private static final Pattern KEY_TEXT = Pattern.compile("\\s*-----BEGIN [A-Z0-9 ]*(KEY|CERTIFICATE)");
    /** Characters that could pass for another path or line in a list of files. */
    private static final Pattern UNSAFE_NAME = Pattern.compile("[\\p{C}\\p{Zl}\\p{Zp}\\\\]");

    private static final Logger LOGGER = Logger.getLogger(LogCollector.class.getName());

    @Override
    public void onCompleted(Run<?, ?> run, TaskListener listener) {
        ModelConfiguration configuration = ModelConfiguration.get();
        if (!configuration.isCollectFiles()) {
            return;
        }
        try {
            Path directory = Files.createDirectories(LogAnalysis.directory(run));
            JSONObject collection = collect(
                    workspaces(run),
                    run.getStartTimeInMillis(),
                    configuration.getFilePatterns().split("\\s*,\\s*"),
                    directory.resolve(LOGS));
            Files.writeString(directory.resolve(COLLECTION), collection.toString(2));
        } catch (IOException | InterruptedException | RuntimeException | LinkageError e) {
            LOGGER.log(Level.WARNING, e, () -> "Could not collect the log files of " + run);
        } finally {
            // If someone aborts the build only now, that ends the collection, but Jenkins must still save the build.
            Thread.interrupted();
        }
    }

    /** The workspaces of a build by name. The value is null if the agent cannot be reached any more. */
    private static Map<String, FilePath> workspaces(Run<?, ?> run) {
        if (run instanceof AbstractBuild<?, ?> build) {
            Map<String, FilePath> workspaces = new LinkedHashMap<>();
            workspaces.put("the workspace", build.getWorkspace());
            return workspaces;
        }
        // Only that class may refer to Pipeline classes, so that this one also loads without them.
        return Jenkins.get().getPlugin("workflow-api") == null ? Map.of() : PipelineWorkspaces.of(run);
    }

    /** Copies the newest matching files to target/workspace and returns what was collected, skipped and not possible. */
    static JSONObject collect(Map<String, FilePath> workspaces, long started, String[] patterns, Path target)
            throws InterruptedException {
        record Candidate(FilePath workspace, String prefix, Found file) {}

        List<Candidate> candidates = new ArrayList<>();
        List<JSONObject> collected = new ArrayList<>();
        Skipped skipped = new Skipped();
        List<String> problems = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (Map.Entry<String, FilePath> entry : workspaces.entrySet()) {
            FilePath workspace = entry.getValue();
            if (workspace == null) {
                problems.add("No files were collected from " + entry.getKey() + ", which was out of reach.");
                continue;
            }
            String prefix = "workspace/";
            if (workspaces.size() > 1) {
                String name = UNSAFE_NAME.matcher(workspace.getName()).replaceAll("_");
                while (!names.add(name)) { // the same path on another agent
                    name += "_";
                }
                prefix += name + "/";
            }
            try {
                if (!workspace.isDirectory()) {
                    problems.add("No files were collected from " + entry.getKey() + ", which no longer exists.");
                    continue;
                }
                for (Found file : workspace.act(new Find(patterns, started - clockDifference(workspace)))) {
                    if (file.skipped == null) {
                        candidates.add(new Candidate(workspace, prefix, file));
                    } else {
                        skipped.add(prefix + file.path, file.skipped);
                    }
                }
            } catch (IOException | RuntimeException e) {
                LOGGER.log(Level.WARNING, e, () -> "Could not look for log files in " + workspace);
                problems.add("No files were collected from " + entry.getKey() + " because of an error.");
            }
        }

        // If not all files fit, the ones written last say most about how the build ended.
        candidates.sort(Comparator.comparingLong((Candidate candidate) -> candidate.file.modified)
                .reversed());
        long[] sizes = candidates.stream()
                .limit(MAX_FILES)
                .mapToLong(candidate -> candidate.file.size)
                .toArray();
        int limit = limitPerFile(sizes);
        long deadline = System.nanoTime() + MAX_NANOS;
        for (Candidate candidate : candidates) {
            String path = candidate.prefix + candidate.file.path;
            String reason;
            if (!isSafe(path)) { // the list comes from an agent, which must not choose where to write
                reason = "unsupported name";
            } else if (collected.size() == MAX_FILES) {
                reason = "over the limit of " + MAX_FILES + " files";
            } else if (System.nanoTime() > deadline) {
                reason = "over the time limit";
            } else {
                try {
                    Content content = candidate.workspace.act(new Fetch(candidate.file.path, limit));
                    reason = content.skipped;
                    if (reason == null) {
                        Path copy = target.resolve(path);
                        Files.createDirectories(copy.getParent());
                        Files.write(copy, content.data, StandardOpenOption.CREATE_NEW);
                        Files.setLastModifiedTime(copy, FileTime.fromMillis(candidate.file.modified));
                        collected.add(new JSONObject()
                                .element("path", path)
                                .element("size", content.size)
                                .element("kept", content.data.length));
                    }
                } catch (IOException | RuntimeException e) {
                    LOGGER.log(Level.FINE, e, () -> "Could not copy " + path);
                    reason = "could not be copied";
                }
            }
            if (reason != null) {
                skipped.add(path, reason);
            }
        }
        return new JSONObject()
                .element("collected", collected)
                .element("skipped", skipped.counts)
                .element("skippedFiles", skipped.files)
                .element("problems", problems);
    }

    /** The most bytes to keep of each file, so that all fit into a build. Large files give way, and small ones stay whole. */
    static int limitPerFile(long[] sizes) {
        Arrays.sort(sizes);
        long left = MAX_BUILD_BYTES;
        for (int i = 0; i < sizes.length; i++) {
            long share = left / (sizes.length - i);
            if (sizes[i] > share) {
                return (int) Math.min(share, MAX_FILE_BYTES);
            }
            left -= sizes[i];
        }
        return MAX_FILE_BYTES;
    }

    /** The number of skipped files for each reason, and the first of them by name. */
    private static final class Skipped {
        final Map<String, Integer> counts = new TreeMap<>();
        final List<JSONObject> files = new ArrayList<>();

        void add(String path, String reason) {
            counts.merge(reason, 1, Integer::sum);
            if (files.size() < MAX_LISTED) {
                files.add(new JSONObject().element("path", path).element("reason", reason));
            }
        }
    }

    /** How far the clock of a workspace's agent is behind the one of Jenkins, in milliseconds. */
    private static long clockDifference(FilePath workspace) throws IOException, InterruptedException {
        Computer computer = workspace.toComputer();
        Node node = computer == null ? null : computer.getNode();
        return node == null ? 0 : node.getClockDifference().diff;
    }

    private static boolean isSafe(String path) {
        if (UNSAFE_NAME.matcher(path).find()) {
            return false;
        }
        for (String name : path.split("/", -1)) {
            if (name.isEmpty() || name.equals(".") || name.equals("..") || isPrivate(name)) {
                return false;
            }
        }
        return true;
    }

    /** Jenkins itself puts temporary secrets and scripts next to a directory, in one whose name ends with @tmp. */
    private static boolean isPrivate(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return PRIVATE_NAMES.contains(lower) || lower.startsWith(".env.") || lower.endsWith("@tmp");
    }

    /** A file to collect, or one that is skipped for a reason. */
    private record Found(String path, long size, long modified, String skipped) implements Serializable {}

    /** The bytes to keep of a file and its full size, or the reason why it is skipped. */
    record Content(byte[] data, long size, String skipped) implements Serializable {}

    /** Lists the matching files of a workspace, on its agent. It does not follow symbolic links. */
    private static final class Find extends MasterToSlaveFileCallable<ArrayList<Found>> {
        private static final long serialVersionUID = 1;

        private final String[] patterns;
        private final long since;

        Find(String[] patterns, long since) {
            this.patterns = patterns;
            this.since = since;
        }

        @Override
        public ArrayList<Found> invoke(File workspace, VirtualChannel channel) throws IOException {
            Path root = workspace.toPath().toRealPath();
            ArrayList<Found> found = new ArrayList<>();
            long deadline = System.nanoTime() + MAX_NANOS;
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                    if (directory.equals(root)
                            || !isPrivate(directory.getFileName().toString())) {
                        return FileVisitResult.CONTINUE;
                    }
                    add(directory, attributes, "excluded name");
                    return FileVisitResult.SKIP_SUBTREE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    if (found.size() >= MAX_FOUND || System.nanoTime() > deadline) {
                        add(file, attributes, "the search for files reached its limit here");
                        return FileVisitResult.TERMINATE;
                    }
                    String name = file.getFileName().toString();
                    boolean link = attributes.isSymbolicLink();
                    String reason;
                    if (isPrivate(name)) {
                        reason = "excluded name";
                    } else if (KEY_NAME.matcher(name.toLowerCase(Locale.ROOT)).matches()) {
                        reason = "key or certificate";
                    } else if (!matches(root.relativize(file).toString()) && !(link && Files.isDirectory(file))) {
                        return FileVisitResult.CONTINUE;
                    } else if (link) {
                        reason = "symbolic link";
                    } else if (!attributes.isRegularFile()) {
                        reason = "not a regular file";
                    } else if (attributes.lastModifiedTime().toMillis() < since) {
                        reason = "not modified since the build started";
                    } else if (attributes.size() == 0) {
                        reason = "empty";
                    } else {
                        reason = checkText(file);
                    }
                    add(file, attributes, reason);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    found.add(new Found(path(file), 0, 0, "unreadable"));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException e) {
                    return FileVisitResult.CONTINUE; // also if the directory could not be read to its end
                }

                private void add(Path file, BasicFileAttributes attributes, String reason) {
                    long modified = attributes.lastModifiedTime().toMillis();
                    found.add(new Found(path(file), attributes.size(), modified, reason));
                }

                private String path(Path file) {
                    return root.relativize(file).toString().replace(File.separatorChar, '/');
                }
            });
            return found;
        }

        /** Why the start of a file shows that it is no log, or null. */
        private static String checkText(Path file) {
            String start;
            try (InputStream source = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                start = new String(source.readNBytes(TEXT_CHECK_BYTES), StandardCharsets.ISO_8859_1);
            } catch (IOException e) {
                return "unreadable";
            }
            return start.indexOf(0) >= 0 ? "binary" : KEY_TEXT.matcher(start).lookingAt() ? "key or certificate" : null;
        }

        private boolean matches(String path) {
            for (String pattern : patterns) {
                String local = pattern.replace('/', File.separatorChar).replace('\\', File.separatorChar);
                if (SelectorUtils.matchPath(local, path, false)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Reads one file on the agent. It checks the path again, because the workspace can have changed since the search. */
    static final class Fetch extends MasterToSlaveFileCallable<Content> {
        private static final long serialVersionUID = 1;

        private final String path;
        private final int limit;

        Fetch(String path, int limit) {
            this.path = path;
            this.limit = limit;
        }

        @Override
        public Content invoke(File workspace, VirtualChannel channel) throws IOException {
            Path root = workspace.toPath().toRealPath();
            Path file = root.resolve(path);
            if (!file.toRealPath().equals(file)) {
                return new Content(null, 0, "symbolic link");
            }
            if (!Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                    .isRegularFile()) {
                return new Content(null, 0, "not a regular file");
            }
            try (SeekableByteChannel source =
                    Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                long size = source.size();
                if (size <= limit) {
                    return new Content(Channels.newInputStream(source).readNBytes(limit), size, null);
                }
                byte[] start = Channels.newInputStream(source).readNBytes(limit / 2);
                source.position(size - limit / 2);
                byte[] end = Channels.newInputStream(source).readNBytes(limit / 2);
                byte[] cut = ("\n[AI Log Analyzer left out " + (size - start.length - end.length)
                                + " bytes here. Line numbers below are those of this shortened copy.]\n")
                        .getBytes(StandardCharsets.UTF_8);
                return new Content(
                        ByteBuffer.allocate(start.length + cut.length + end.length)
                                .put(start)
                                .put(cut)
                                .put(end)
                                .array(),
                        size,
                        null);
            }
        }
    }
}
