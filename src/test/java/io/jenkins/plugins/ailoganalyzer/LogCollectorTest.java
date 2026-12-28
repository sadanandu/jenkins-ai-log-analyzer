package io.jenkins.plugins.ailoganalyzer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.FilePath;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LogCollectorTest {

    private static final long STARTED = 1_800_000_000_000L;
    private static final String[] PATTERNS = {"**/*.log", "**/*.out", "**/*.txt", "**/logs/**"};

    @TempDir
    Path directory;

    private Path workspace;
    private Path target;

    @BeforeEach
    void setUp() throws IOException {
        workspace = Files.createDirectory(directory.resolve("job"));
        target = directory.resolve("build");
    }

    private static Path write(Path root, String path, String text) throws IOException {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
        return Files.setLastModifiedTime(file, FileTime.fromMillis(STARTED));
    }

    private JSONObject collect(Path... workspaces) throws InterruptedException {
        Map<String, FilePath> paths = new LinkedHashMap<>();
        for (Path path : workspaces) {
            paths.put(path.toString(), new FilePath(path.toFile()));
        }
        return LogCollector.collect(paths, STARTED, PATTERNS, target);
    }

    /** The stored files, which must be the ones that the result names. */
    private Set<String> stored(JSONObject collection) throws IOException {
        Set<String> named = new TreeSet<>();
        for (Object item : collection.getJSONArray("collected")) {
            named.add(((JSONObject) item).getString("path"));
        }
        if (Files.exists(target)) {
            try (Stream<Path> files = Files.walk(target)) {
                assertEquals(
                        named,
                        files.filter(Files::isRegularFile)
                                .map(file -> target.relativize(file).toString())
                                .collect(Collectors.toCollection(TreeSet::new)));
            }
        }
        return named;
    }

    private static Map<String, String> skipped(JSONObject collection) {
        Map<String, String> skipped = new TreeMap<>();
        for (Object item : collection.getJSONArray("skippedFiles")) {
            skipped.put(((JSONObject) item).getString("path"), ((JSONObject) item).getString("reason"));
        }
        return skipped;
    }

    @Test
    void collectsFilesFromNestedAndSiblingFolders() throws Exception {
        write(workspace, "top.log", "top");
        write(workspace, "one/two/three/deep.txt", "deep");
        write(workspace, "sibling/logs/part/no-extension", "part");
        write(workspace, ".cache/hidden.log", "hidden");
        write(workspace, "UPPER.LOG", "upper");
        write(workspace, "one/Main.java", "class Main {}");

        JSONObject collection = collect(workspace);
        assertEquals(
                Set.of(
                        "workspace/top.log",
                        "workspace/one/two/three/deep.txt",
                        "workspace/sibling/logs/part/no-extension",
                        "workspace/.cache/hidden.log",
                        "workspace/UPPER.LOG"),
                stored(collection));
        assertEquals(Map.of(), skipped(collection));
        Path deep = target.resolve("workspace/one/two/three/deep.txt");
        assertEquals("deep", Files.readString(deep));
        assertEquals(STARTED, Files.getLastModifiedTime(deep).toMillis());
    }

    @Test
    void skipsAndListsWhatMustNotBeCollected() throws Exception {
        write(workspace, "good.log", "good");
        Files.setLastModifiedTime(write(workspace, "old.log", "old"), FileTime.fromMillis(STARTED - 1));
        write(workspace, "empty.log", "");
        write(workspace, "program.out", "\u007fELF\0\0");
        write(workspace, ".env", "TOKEN=x");
        write(workspace, "logs/.env.local", "TOKEN=x");
        write(workspace, ".ssh/any.log", "x");
        write(workspace, "one/.GIT/any.log", "x");
        write(workspace, "one@tmp/secretFiles/any.txt", "x");
        write(workspace, "certificates/server.pem", "x");
        write(workspace, "logs/id_ed25519", "x");
        write(workspace, "logs/named-like-a-log.log", "-----BEGIN RSA PRIVATE KEY-----\nx");
        write(workspace, "two\nlines.log", "x");
        Path outside = write(directory, "outside/secret.log", "secret");
        Files.createSymbolicLink(workspace.resolve("out.log"), outside);
        Files.createSymbolicLink(workspace.resolve("in.log"), workspace.resolve("good.log"));
        Files.createSymbolicLink(workspace.resolve("out-folder"), outside.getParent());
        Files.createSymbolicLink(workspace.resolve("in-folder"), workspace.resolve("logs"));
        Files.createSymbolicLink(workspace.resolve("source.c"), outside);

        JSONObject collection = collect(workspace);
        assertEquals(Set.of("workspace/good.log"), stored(collection));
        Map<String, String> expected = new TreeMap<>();
        expected.put("workspace/old.log", "not modified since the build started");
        expected.put("workspace/empty.log", "empty");
        expected.put("workspace/program.out", "binary");
        for (String path : List.of(".env", "logs/.env.local", ".ssh", "one/.GIT", "one@tmp")) {
            expected.put("workspace/" + path, "excluded name");
        }
        for (String path : List.of("certificates/server.pem", "logs/id_ed25519", "logs/named-like-a-log.log")) {
            expected.put("workspace/" + path, "key or certificate");
        }
        expected.put("workspace/two\nlines.log", "unsupported name");
        for (String path : List.of("out.log", "in.log", "out-folder", "in-folder")) {
            expected.put("workspace/" + path, "symbolic link");
        }
        assertEquals(expected, skipped(collection));
        assertEquals(4, collection.getJSONObject("skipped").getInt("symbolic link"));
    }

    @Test
    void folderReplacedByLinkAfterTheSearchIsNotRead() throws Exception {
        write(directory, "outside/x.log", "secret");
        Files.createSymbolicLink(workspace.resolve("folder"), directory.resolve("outside"));
        LogCollector.Content content = new LogCollector.Fetch("folder/x.log", 100).invoke(workspace.toFile(), null);
        assertEquals("symbolic link", content.skipped());
        assertEquals(null, content.data());
    }

    @Test
    void largeFileKeepsItsStartAndEnd() throws Exception {
        String line = "0123456789abcde\n";
        long size = write(workspace, "large.log", "first\n" + line.repeat(1_000_000) + "last\n")
                .toFile()
                .length();

        JSONObject file = collect(workspace).getJSONArray("collected").getJSONObject(0);
        String copy = Files.readString(target.resolve("workspace/large.log"));
        assertEquals(size, file.getLong("size"));
        assertEquals(copy.length(), file.getInt("kept"));
        assertTrue(copy.startsWith("first\n0123") && copy.endsWith("abcde\nlast\n"));
        assertTrue(copy.contains("left out " + (size - LogCollector.MAX_FILE_BYTES) + " bytes"));
        assertTrue(copy.length() < LogCollector.MAX_FILE_BYTES + 200);
    }

    @Test
    void newestFilesWinIfThereAreTooMany() throws Exception {
        for (int i = 0; i < LogCollector.MAX_FILES + 2; i++) {
            Files.setLastModifiedTime(write(workspace, i + ".log", "x"), FileTime.fromMillis(STARTED + i));
        }
        JSONObject collection = collect(workspace);
        assertEquals(LogCollector.MAX_FILES, stored(collection).size());
        assertEquals(Set.of("workspace/0.log", "workspace/1.log"), skipped(collection).keySet());
    }

    @Test
    void largeFilesAreShortenedSoThatAllFilesFit() throws Exception {
        String line = "0123456789abcde\n";
        for (int i = 0; i < 6; i++) {
            write(workspace, i + ".log", line.repeat(LogCollector.MAX_FILE_BYTES / line.length()));
        }
        Files.setLastModifiedTime(write(workspace, "small.log", "older"), FileTime.fromMillis(STARTED));
        JSONObject collection = collect(workspace);
        assertEquals(7, stored(collection).size());
        assertEquals("older", Files.readString(target.resolve("workspace/small.log")));
        long total = 0;
        for (Object file : collection.getJSONArray("collected")) {
            total += ((JSONObject) file).getLong("kept");
        }
        assertTrue(total > LogCollector.MAX_BUILD_BYTES - 100 && total < LogCollector.MAX_BUILD_BYTES + 2_000);

        assertEquals(LogCollector.MAX_FILE_BYTES, LogCollector.limitPerFile(new long[] {}));
        assertEquals(LogCollector.MAX_FILE_BYTES, LogCollector.limitPerFile(new long[] {1L << 40, 5}));
        assertEquals((int) (LogCollector.MAX_BUILD_BYTES / 200), LogCollector.limitPerFile(manyLarge()));
    }

    private static long[] manyLarge() {
        long[] sizes = new long[200];
        Arrays.fill(sizes, 1L << 40);
        return sizes;
    }

    @Test
    void eachWorkspaceHasItsOwnFolder() throws Exception {
        write(workspace, "x.log", "1");
        Path second = directory.resolve("job@2");
        write(second, "x.log", "2");
        Path sameName = directory.resolve("other-agent/job");
        write(sameName, "x.log", "3");

        JSONObject collection = collect(workspace, second, sameName, directory.resolve("gone"));
        assertEquals(Set.of("workspace/job/x.log", "workspace/job@2/x.log", "workspace/job_/x.log"), stored(collection));
        assertEquals("3", Files.readString(target.resolve("workspace/job_/x.log")));
        assertTrue(collection.getJSONArray("problems").getString(0).contains("no longer exists"));

        Map<String, FilePath> unreachable = new LinkedHashMap<>();
        unreachable.put("job on agent a", null);
        assertEquals(
                "[\"No files were collected from job on agent a, which was out of reach.\"]",
                LogCollector.collect(unreachable, STARTED, PATTERNS, target).getString("problems"));
    }

    @Test
    void excludedNamesAreThoseOfTheTools() throws Exception {
        String tools = Files.readString(Path.of("src/main/webapp/WEB-INF/harness/tools.py"));
        Matcher names = Pattern.compile("PRIVATE_NAMES = frozenset\\(\\{(.*?)\\}\\)", Pattern.DOTALL)
                .matcher(tools);
        assertTrue(names.find());
        assertEquals(
                LogCollector.PRIVATE_NAMES,
                Pattern.compile("\"(.*?)\"")
                        .matcher(names.group(1))
                        .results()
                        .map(name -> name.group(1))
                        .collect(Collectors.toSet()));
    }
}
