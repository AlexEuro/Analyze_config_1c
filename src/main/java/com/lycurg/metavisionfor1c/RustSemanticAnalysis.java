package com.lycurg.metavisionfor1c;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Запускает subprocess-команды metavision-parser для семантического анализа BSL.
 */
public final class RustSemanticAnalysis {

    private RustSemanticAnalysis() {
    }

    public static void runFullSemanticAnalysis(String sourcePath,
                                               Consumer<String> messageConsumer,
                                               Consumer<Double> progressCallback) throws Exception {
        String parserDbUrl = System.getenv("METAVISION_PARSER_DB_URL");
        if (parserDbUrl == null || parserDbUrl.isBlank()) {
            throw new IllegalStateException("METAVISION_PARSER_DB_URL is required");
        }
        runCommand("analyze-types", sourcePath, parserDbUrl, messageConsumer);
        runCommand("analyze-dataflow", sourcePath, parserDbUrl, messageConsumer);
        runCommand("analyze-diagnostics", sourcePath, parserDbUrl, messageConsumer);
        runCommand("analyze-callgraph", sourcePath, parserDbUrl, messageConsumer);
        runIndexSearch(sourcePath, messageConsumer);
        if (progressCallback != null) {
            progressCallback.accept(1.0);
        }
    }

    public static JSONObject runCommandJson(String command, String sourcePath, String parserDbUrl) throws Exception {
        String json = runCommand(command, sourcePath, parserDbUrl, null);
        int idx = json.indexOf("result=");
        if (idx >= 0) {
            return new JSONObject(json.substring(idx + "result=".length()));
        }
        return new JSONObject(json);
    }

    public static String runDiagnosticsSarif(String sourcePath) throws Exception {
        File binary = RustAnalysisEngine.findParserBinary();
        if (binary == null) {
            throw new IllegalStateException("metavision-parser binary not found");
        }
        List<String> args = List.of(
                binary.getAbsolutePath(),
                "analyze-diagnostics",
                "--source", sourcePath,
                "--json",
                "--sarif"
        );
        ProcessBuilder builder = new ProcessBuilder(args);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        StringBuilder captured = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("result=")) {
                    captured.append(line.substring("result=".length()));
                } else if (line.startsWith("{")) {
                    captured.append(line);
                }
            }
        }
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IllegalStateException("analyze-diagnostics --sarif exited with code " + exitCode);
        }
        return captured.length() > 0 ? captured.toString() : "{}";
    }

    public static JSONObject runSearchQuery(String query, String sourcePath, int limit) throws Exception {
        String parserDbUrl = System.getenv("METAVISION_PARSER_DB_URL");
        String indexPath = resolveSearchIndexPath(sourcePath);
        File binary = RustAnalysisEngine.findParserBinary();
        if (binary == null) {
            throw new IllegalStateException("metavision-parser binary not found");
        }
        List<String> args = new ArrayList<>();
        args.add(binary.getAbsolutePath());
        args.add("search-query");
        args.add("--query");
        args.add(query);
        args.add("--index");
        args.add(indexPath);
        args.add("--limit");
        args.add(String.valueOf(limit));
        args.add("--json");
        if (parserDbUrl != null && !parserDbUrl.isBlank()) {
            args.add("--db");
            args.add(parserDbUrl);
        }
        ProcessBuilder builder = new ProcessBuilder(args);
        builder.redirectErrorStream(true);
        Process process = builder.start();
        StringBuilder captured = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("result=")) {
                    captured.append(line.substring("result=".length()));
                }
            }
        }
        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IllegalStateException("search-query exited with code " + exitCode);
        }
        String json = captured.toString();
        if (json.isBlank()) {
            return new JSONObject().put("hits", new org.json.JSONArray());
        }
        return new JSONObject(json);
    }

    private static void runIndexSearch(String sourcePath, Consumer<String> messageConsumer) {
        try {
            String indexPath = resolveSearchIndexPath(sourcePath);
            File binary = RustAnalysisEngine.findParserBinary();
            if (binary == null) {
                return;
            }
            List<String> args = List.of(
                    binary.getAbsolutePath(),
                    "index-search",
                    "--source", sourcePath,
                    "--index", indexPath,
                    "--json"
            );
            ProcessBuilder builder = new ProcessBuilder(args);
            builder.redirectErrorStream(true);
            Process process = builder.start();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (messageConsumer != null) {
                        messageConsumer.accept(line);
                    }
                }
            }
            process.waitFor();
        } catch (Exception ignored) {
            // Индекс поиска опционален — FTS в PG остаётся fallback.
        }
    }

    static String resolveSearchIndexPath(String sourcePath) {
        String env = System.getenv("METAVISION_SEARCH_INDEX");
        if (env != null && !env.isBlank()) {
            return env;
        }
        Path base = Path.of(sourcePath).toAbsolutePath().getParent();
        if (base == null) {
            base = Path.of(".");
        }
        return base.resolve(".metavision").resolve("bsl-search.sqlite").toString();
    }

    private static String runCommand(String command,
                                     String sourcePath,
                                     String parserDbUrl,
                                     Consumer<String> messageConsumer) throws Exception {
        File binary = RustAnalysisEngine.findParserBinary();
        if (binary == null) {
            throw new IllegalStateException("metavision-parser binary not found");
        }

        List<String> args = new ArrayList<>();
        args.add(binary.getAbsolutePath());
        args.add(command);
        args.add("--source");
        args.add(sourcePath);
        args.add("--db");
        args.add(parserDbUrl);
        args.add("--json");

        ProcessBuilder builder = new ProcessBuilder(args);
        builder.redirectErrorStream(true);
        Process process = builder.start();

        StringBuilder captured = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("result=")) {
                    captured.append(line.substring("result=".length()));
                } else if (messageConsumer != null) {
                    messageConsumer.accept(line);
                }
            }
        }

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new IllegalStateException(command + " exited with code " + exitCode);
        }
        return captured.toString();
    }
}
