package com.lycurg.metavisionfor1c;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileWriter;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Headless export for using MetaVision as a data extraction engine.
 */
public class AnalysisExportCli {

    public static void main(String[] args) throws Exception {
        CliOptions options = CliOptions.parse(args);
        if (options.help) {
            printUsage();
            return;
        }

        if (options.sourcePath == null || options.outputPath == null) {
            printUsage();
            System.exit(2);
            return;
        }

        File sourceDir = new File(options.sourcePath);
        File configurationXml = new File(sourceDir, "Configuration.xml");
        if (!sourceDir.isDirectory() || !configurationXml.isFile()) {
            throw new IllegalArgumentException(
                    "Source must be a 1C XML/EDT export directory with Configuration.xml: "
                            + sourceDir.getAbsolutePath());
        }

        if (options.resetDatabase) {
            resetDatabaseFiles();
        }

        AnalysisEngine engine = EngineFactory.create(options.engineType, sourceDir.getAbsolutePath());
        engine.setMessageConsumer(System.out::println);
        engine.setProgressCallback(progress ->
                System.out.printf("progress=%.2f%n", progress));
        engine.loadAllData();

        JSONObject export = exportAnalysis(sourceDir, options.includeCode);
        writeJson(new File(options.outputPath), export);
        System.out.println("Export written: " + new File(options.outputPath).getAbsolutePath());
    }

    public static JSONObject exportAnalysis(File sourceDir, boolean includeCode) throws SQLException {
        JSONObject root = new JSONObject();
        root.put("exportedAt", Instant.now().toString());
        root.put("sourcePath", sourceDir.getAbsolutePath());
        root.put("databaseUrl", DBPathHelper.getDbUrl());
        root.put("summary", readSummary());
        root.put("configurationTree", readTable("Konfiguratsia",
                "SELECT id, parent_id, name, icon_key FROM Konfiguratsia ORDER BY id"));
        root.put("objects", readTable("metadata_objects",
                "SELECT id, object_type, object_name, full_name, config_version, created_at "
                        + "FROM metadata_objects ORDER BY object_type, object_name"));
        root.put("modules", readTable("metadata_modules",
                "SELECT id, object_id, object_full_name, module_type, module_name, file_path, created_at "
                        + "FROM metadata_modules ORDER BY object_full_name, module_type, module_name"));
        root.put("metadataFields", readTable("metadata_fields",
                "SELECT id, object_id, object_full_name, container_path, field_kind, field_name, "
                        + "full_path, type_name, target_full_name, target_object_id, created_at "
                        + "FROM metadata_fields ORDER BY object_full_name, full_path, field_kind"));
        root.put("metadataDependencies", readTable("metadata_dependencies",
                "SELECT id, source_object_id, source_full_name, target_object_id, target_full_name, "
                        + "relation_kind, source_path, type_name, created_at "
                        + "FROM metadata_dependencies ORDER BY source_full_name, source_path, target_full_name"));

        String functionTextColumn = includeCode ? ", f.function_text" : "";
        root.put("functions", readTable("metadata_functions",
                "SELECT f.id, f.module_id, m.object_full_name, m.module_type, m.module_name, "
                        + ownerExpression("m") + " AS owner_name, "
                        + ownerExpression("m") + " || '.' || f.function_name AS qualified_name, "
                        + "f.function_type, f.function_name, f.start_line, f.end_line, "
                        + "(f.end_line - f.start_line + 1) AS line_count, f.created_at"
                        + functionTextColumn
                        + " FROM metadata_functions f "
                        + "JOIN metadata_modules m ON f.module_id = m.id "
                        + "ORDER BY m.object_full_name, m.module_type, m.module_name, f.start_line"));

        root.put("codeElements", readTable("code_elements",
                "SELECT id, module_id, function_id, function_name, element_name, element_type, "
                        + "owner_name, owner_type, owner_id, start_line, end_line, element_text, "
                        + "called_function_id, created_at "
                        + "FROM code_elements ORDER BY module_id, function_id, start_line"));
        root.put("calls", readTable("calls",
                "SELECT ce.id AS element_id, ce.function_id AS caller_function_id, "
                        + "ce.called_function_id AS callee_function_id, "
                        + "caller.function_name AS caller_name, callee.function_name AS callee_name, "
                        + "caller.module_id AS caller_module_id, callee.module_id AS callee_module_id, "
                        + ownerExpression("caller_module") + " AS caller_owner_name, "
                        + ownerExpression("callee_module") + " AS callee_owner_name, "
                        + ownerExpression("caller_module") + " || '.' || caller.function_name AS caller_qualified_name, "
                        + "CASE WHEN callee.id IS NULL THEN NULL ELSE "
                        + ownerExpression("callee_module") + " || '.' || callee.function_name END AS callee_qualified_name, "
                        + "ce.element_text, ce.start_line, ce.end_line "
                        + "FROM code_elements ce "
                        + "JOIN metadata_functions caller ON caller.id = ce.function_id "
                        + "JOIN metadata_modules caller_module ON caller.module_id = caller_module.id "
                        + "LEFT JOIN metadata_functions callee ON callee.id = ce.called_function_id "
                        + "LEFT JOIN metadata_modules callee_module ON callee.module_id = callee_module.id "
                        + "WHERE ce.element_type = 'ВызовФункции' "
                        + "ORDER BY caller.module_id, caller.start_line, ce.start_line"));
        root.put("recursiveFunctions", readTable("recursive_functions",
                "SELECT id, function_id, function_name, module_id, object_full_name, "
                        + "recursion_type, recursion_chain, detected_at "
                        + "FROM recursive_functions ORDER BY object_full_name, function_name"));
        return root;
    }

    private static String ownerExpression(String moduleAlias) {
        return "CASE WHEN " + moduleAlias + ".module_type = 'Form' "
                + "AND COALESCE(" + moduleAlias + ".module_name, '') <> '' "
                + "THEN " + moduleAlias + ".object_full_name || '.' || " + moduleAlias + ".module_name "
                + "ELSE " + moduleAlias + ".object_full_name END";
    }

    private static JSONObject readSummary() throws SQLException {
        JSONObject summary = new JSONObject();
        try (Connection conn = DBPathHelper.getConnection();
             Statement statement = conn.createStatement()) {
            configureExportConnection(statement);
            summary.put("objects", scalarLong(statement, "SELECT COUNT(*) FROM metadata_objects"));
            summary.put("modules", scalarLong(statement, "SELECT COUNT(*) FROM metadata_modules"));
            summary.put("metadataFields", scalarLong(statement, "SELECT COUNT(*) FROM metadata_fields"));
            summary.put("metadataDependencies", scalarLong(statement, "SELECT COUNT(*) FROM metadata_dependencies"));
            summary.put("functions", scalarLong(statement, "SELECT COUNT(*) FROM metadata_functions"));
            summary.put("codeElements", scalarLong(statement, "SELECT COUNT(*) FROM code_elements"));
            summary.put("calls", scalarLong(statement,
                    "SELECT COUNT(*) FROM code_elements WHERE element_type = 'ВызовФункции'"));
            summary.put("recursiveFunctions", scalarLong(statement,
                    "SELECT COUNT(*) FROM recursive_functions"));
            summary.put("indexedFiles", scalarLong(statement, "SELECT COUNT(*) FROM file_index"));
            summary.put("ftsFunctions", scalarLong(statement, "SELECT COUNT(*) FROM metadata_functions"));
            summary.put("formHandlers", scalarLong(statement, "SELECT COUNT(*) FROM metadata_forms"));
            summary.put("eventSubscriptions", scalarLong(statement, "SELECT COUNT(*) FROM event_subscriptions"));
            summary.put("typedCalls", scalarLong(statement, "SELECT COUNT(*) FROM proc_call_graph"));
        }
        return summary;
    }

    private static long scalarLong(Statement statement, String sql) throws SQLException {
        try (ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    private static JSONArray readTable(String name, String sql) throws SQLException {
        JSONArray rows = new JSONArray();
        try (Connection conn = DBPathHelper.getConnection();
             Statement setup = conn.createStatement()) {
            configureExportConnection(setup);
            try (PreparedStatement ps = conn.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                ResultSetMetaData meta = rs.getMetaData();
                int columnCount = meta.getColumnCount();
                while (rs.next()) {
                    JSONObject row = new JSONObject();
                    for (int i = 1; i <= columnCount; i++) {
                        Object value = rs.getObject(i);
                        row.put(meta.getColumnLabel(i), value == null ? JSONObject.NULL : value);
                    }
                    rows.put(row);
                }
            }
        } catch (SQLException e) {
            throw new SQLException("Failed to export " + name + ": " + e.getMessage(), e);
        }
        return rows;
    }

    private static void configureExportConnection(Statement statement) throws SQLException {
        statement.execute("SET max_parallel_workers_per_gather = 0");
    }

    public static void writeJson(File outputFile, JSONObject export) throws Exception {
        File parent = outputFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IllegalStateException("Cannot create output directory: " + parent.getAbsolutePath());
        }
        try (FileWriter writer = new FileWriter(outputFile, StandardCharsets.UTF_8)) {
            writer.write(export.toString(2));
            writer.write(System.lineSeparator());
        }
    }

    public static void resetDatabaseFiles() {
        try {
            MetadataDbManager.resetAnalysisData();
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot reset analysis database: " + e.getMessage(), e);
        }
    }

    private static void printUsage() {
        System.out.println("""
                Usage:
                  gradlew exportAnalysis --args="--source <config-dir> --out <analysis.json> [--engine java|rust] [--include-code] [--no-reset]"

                Source directory must contain Configuration.xml and metadata folders
                such as Catalogs, Documents, CommonModules.
                """);
    }

    private static final class CliOptions {
        private String sourcePath;
        private String outputPath;
        private boolean includeCode;
        private boolean resetDatabase = true;
        private EngineType engineType = EngineType.JAVA;
        private boolean help;

        private static CliOptions parse(String[] args) {
            CliOptions options = new CliOptions();
            Map<String, String> values = new LinkedHashMap<>();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                if ("--help".equals(arg) || "-h".equals(arg)) {
                    options.help = true;
                } else if ("--include-code".equals(arg)) {
                    options.includeCode = true;
                } else if ("--no-reset".equals(arg)) {
                    options.resetDatabase = false;
                } else if (arg.startsWith("--")) {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("Missing value for " + arg);
                    }
                    values.put(arg, args[++i]);
                } else {
                    throw new IllegalArgumentException("Unknown argument: " + arg);
                }
            }
            options.sourcePath = values.get("--source");
            options.outputPath = values.get("--out");
            options.engineType = EngineType.fromString(values.get("--engine"));
            return options;
        }
    }
}
