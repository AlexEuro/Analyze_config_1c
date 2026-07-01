package com.lycurg.metavisionfor1c;

import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

public class RustAnalysisEngine implements AnalysisEngine {
    private final String sourcePath;
    private Consumer<String> messageConsumer = System.out::println;
    private Consumer<Double> progressCallback;
    private boolean analyzeCode = true;

    /** Распакованный из JAR бинарник (один на процесс JVM). */
    private static volatile File extractedFromClasspath;

    public RustAnalysisEngine(String sourcePath) {
        this.sourcePath = sourcePath;
    }

    @Override
    public void loadAllData() throws Exception {
        runParser(sourcePath, null, analyzeCode, messageConsumer, progressCallback);
        if (analyzeCode) {
            try {
                messageConsumer.accept("log=Запуск семантического анализа bsl-analyzer (types/dataflow/diagnostics/callgraph)...");
                RustSemanticAnalysis.runFullSemanticAnalysis(sourcePath, messageConsumer, progressCallback);
                JSONObject dual = RustDiagnosticDualRun.compareCoverage(sourcePath);
                messageConsumer.accept("log=Dual-run diagnostics: rust_rules="
                        + dual.optInt("rust_rules_triggered")
                        + ", rust_total=" + dual.optInt("rust_total"));
            } catch (Exception e) {
                messageConsumer.accept("log=Предупреждение: семантический анализ не выполнен: " + e.getMessage());
            }
        }
    }

    public static void runParser(String sourcePath, String objectFullName, boolean analyzeCode,
                                 Consumer<String> messageConsumer,
                                 Consumer<Double> progressCallback) throws Exception {
        String parserDbUrl = System.getenv("METAVISION_PARSER_DB_URL");
        if (parserDbUrl == null || parserDbUrl.isBlank()) {
            throw new IllegalStateException("METAVISION_PARSER_DB_URL is required");
        }
        runParser(sourcePath, objectFullName, parserDbUrl, analyzeCode, messageConsumer, progressCallback);
    }

    public static void runParser(String sourcePath, String objectFullName, String parserDbUrl, boolean analyzeCode,
                                 Consumer<String> messageConsumer,
                                 Consumer<Double> progressCallback) throws Exception {
        File binary = findParserBinary();
        if (binary == null) {
            throw new IllegalStateException(
                    "Rust engine is selected, but metavision-parser binary was not found. "
                            + "Options: (1) run `cargo build --release` in metavision-parser; "
                            + "(2) set env METAVISION_PARSER or system property metavision.parser to the full path; "
                            + "(3) build the headless JAR so native/metavision-parser is embedded; "
                            + "(4) use engine=java.");
        }

        List<String> command = new ArrayList<>();
        command.add(binary.getAbsolutePath());
        command.add("--source");
        command.add(sourcePath);
        command.add("--db");
        if (parserDbUrl == null || parserDbUrl.isBlank()) {
            throw new IllegalStateException("parserDbUrl is required");
        }
        command.add(parserDbUrl);
        command.add("--analyze-code");
        command.add(Boolean.toString(analyzeCode));
        if (objectFullName != null && !objectFullName.isBlank()) {
            command.add("--object-full-name");
            command.add(objectFullName);
        }

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        Process process = builder.start();

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                handleOutputLine(line, messageConsumer, progressCallback);
            }
        }

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IllegalStateException("Rust engine exited with code " + exitCode);
        }
    }

    @Override
    public void setMessageConsumer(Consumer<String> consumer) {
        this.messageConsumer = consumer == null ? System.out::println : consumer;
    }

    @Override
    public void setProgressCallback(Consumer<Double> callback) {
        this.progressCallback = callback;
    }

    @Override
    public void setAnalyzeCode(boolean analyzeCode) {
        this.analyzeCode = analyzeCode;
    }

    private static void handleOutputLine(String line, Consumer<String> messageConsumer, Consumer<Double> progressCallback) {
        Consumer<String> out = messageConsumer == null ? System.out::println : messageConsumer;
        if (line.startsWith("progress=")) {
            try {
                double progress = Double.parseDouble(line.substring("progress=".length()).trim());
                if (progressCallback != null) {
                    progressCallback.accept(progress);
                }
            } catch (NumberFormatException e) {
                out.accept(line);
            }
        } else if (line.startsWith("log=")) {
            out.accept(line.substring("log=".length()));
        } else {
            out.accept(line);
        }
    }

    public static File findParserBinary() throws Exception {
        String executable = isWindows() ? "metavision-parser.exe" : "metavision-parser";

        String fromProperty = firstNonBlank(
                System.getProperty("metavision.parser"),
                System.getProperty("METAVISION_PARSER"));
        if (fromProperty != null) {
            File file = new File(fromProperty);
            if (isRunnableBinary(file)) {
                return file;
            }
        }

        String configured = System.getenv("METAVISION_PARSER");
        if (configured != null && !configured.isBlank()) {
            File file = new File(configured);
            if (isRunnableBinary(file)) {
                return file;
            }
        }

        Set<String> seen = new LinkedHashSet<>();
        for (File candidate : collectCandidateFiles(executable)) {
            String key = candidate.getAbsolutePath();
            if (!seen.add(key)) {
                continue;
            }
            if (isRunnableBinary(candidate)) {
                return candidate;
            }
        }

        File fromClasspath = extractFromClasspathIfPresent(executable);
        if (fromClasspath != null && isRunnableBinary(fromClasspath)) {
            return fromClasspath;
        }

        return null;
    }

    private static List<File> collectCandidateFiles(String executable) {
        List<File> out = new ArrayList<>();
        String userDir = System.getProperty("user.dir", ".");
        File cwd = new File(userDir);

        out.add(new File(executable));
        out.add(new File("native", executable));
        out.add(new File(cwd, executable));
        out.add(new File(cwd, "native/" + executable));
        out.add(new File(cwd, "metavision-parser/target/release/" + executable));
        out.add(new File(cwd, "metavision-parser/target/debug/" + executable));
        out.add(new File(cwd, "build/resources/main/native/" + executable));

        File jarDir = resolveJarOrClassesDirectory();
        if (jarDir != null) {
            out.add(new File(jarDir, executable));
            out.add(new File(jarDir, "native/" + executable));
            out.add(new File(jarDir.getParentFile(), "native/" + executable));
        }

        walkParentsForRustTarget(cwd, executable, out, 8);
        return out;
    }

    private static void walkParentsForRustTarget(File start, String executable, List<File> out, int maxDepth) {
        File dir = start;
        for (int depth = 0; depth < maxDepth && dir != null; depth++) {
            out.add(new File(dir, "metavision-parser/target/release/" + executable));
            out.add(new File(dir, "metavision-parser/target/debug/" + executable));
            dir = dir.getParentFile();
        }
    }

    private static File resolveJarOrClassesDirectory() {
        try {
            URL url = RustAnalysisEngine.class.getProtectionDomain().getCodeSource().getLocation();
            if (url == null) {
                return null;
            }
            URI uri = url.toURI();
            File file = new File(uri);
            if (file.isFile()) {
                return file.getParentFile();
            }
            if (file.isDirectory()) {
                return file;
            }
        } catch (URISyntaxException | SecurityException ignored) {
            // ignore
        }
        return null;
    }

    private static File extractFromClasspathIfPresent(String executable) throws Exception {
        File cached = extractedFromClasspath;
        if (cached != null && cached.isFile()) {
            return cached;
        }
        synchronized (RustAnalysisEngine.class) {
            cached = extractedFromClasspath;
            if (cached != null && cached.isFile()) {
                return cached;
            }
            String resourcePath = "/native/" + executable;
            try (InputStream in = RustAnalysisEngine.class.getResourceAsStream(resourcePath)) {
                if (in == null) {
                    return null;
                }
                String suffix = executable.contains(".") ? executable.substring(executable.lastIndexOf('.')) : "";
                Path temp = Files.createTempFile("metavision-parser-", suffix.isEmpty() ? "" : suffix);
                Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
                File out = temp.toFile();
                out.setExecutable(true);
                out.deleteOnExit();
                try {
                    if (!isWindows()) {
                        Files.setPosixFilePermissions(temp, EnumSet.of(
                                PosixFilePermission.OWNER_READ,
                                PosixFilePermission.OWNER_WRITE,
                                PosixFilePermission.OWNER_EXECUTE));
                    }
                } catch (UnsupportedOperationException ignored) {
                    // non-POSIX FS
                }
                extractedFromClasspath = out;
                return out;
            }
        }
    }

    private static boolean isRunnableBinary(File file) {
        if (file == null || !file.isFile()) {
            return false;
        }
        if (isWindows()) {
            return file.getName().toLowerCase(Locale.ROOT).endsWith(".exe") || file.canExecute();
        }
        return file.canExecute();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "")
                .toLowerCase(Locale.ROOT)
                .contains("win");
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        if (b != null && !b.isBlank()) {
            return b;
        }
        return null;
    }
}
