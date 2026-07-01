package com.lycurg.metavisionfor1c;

import org.json.JSONArray;
import org.json.JSONObject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Dual-run: сравнивает покрытие Java regex-сканеров и Rust diagnostics (190 правил).
 */
public final class RustDiagnosticDualRun {

    private static final Map<String, String> SCANNER_TO_RUST_CODES = new LinkedHashMap<>();

    static {
        SCANNER_TO_RUST_CODES.put("Scanner_LoopQueries", "QueryInLoop");
        SCANNER_TO_RUST_CODES.put("Scanner_Security", "ExecuteExternalCode");
        SCANNER_TO_RUST_CODES.put("Scanner_Performance", "FunctionOutParameter");
        SCANNER_TO_RUST_CODES.put("Scanner_Transactions", "BeginTransactionBeforeExternalCall");
        SCANNER_TO_RUST_CODES.put("Scanner_Locks", "LockInLoop");
        SCANNER_TO_RUST_CODES.put("Scanner_BadVariableNames", "BadWords");
        SCANNER_TO_RUST_CODES.put("Scanner_NestedElements", "NestedFunctionInParameters");
        SCANNER_TO_RUST_CODES.put("Scanner_BackgroundJobs", "ScheduledJobHandler");
        SCANNER_TO_RUST_CODES.put("Scanner_Weaving", "WeavingSignatureMismatch");
        SCANNER_TO_RUST_CODES.put("Scanner_WeavingAnnotation", "WeavingAnnotationNotApplicable");
        SCANNER_TO_RUST_CODES.put("Scanner_DocCommentTypes", "TypeMismatchByDocComment");
    }

    private RustDiagnosticDualRun() {
    }

    public static JSONObject compareCoverage(String sourcePath) throws Exception {
        JSONObject rust = RustSemanticAnalysis.runCommandJson(
                "analyze-diagnostics", sourcePath, System.getenv("METAVISION_PARSER_DB_URL"));

        Map<String, Integer> rustByCode = new LinkedHashMap<>();
        JSONArray diags = rust.optJSONArray("diagnostics");
        if (diags != null) {
            for (int i = 0; i < diags.length(); i++) {
                JSONObject item = diags.getJSONObject(i);
                String code = item.optString("code", "unknown");
                rustByCode.merge(code, 1, Integer::sum);
            }
        }

        JSONObject report = new JSONObject();
        report.put("rust_total", rust.optInt("total_diagnostics", 0));
        report.put("rust_rules_triggered", rust.optInt("rules_triggered", 0));
        report.put("java_scanner_mapping", new JSONObject(SCANNER_TO_RUST_CODES));

        JSONArray comparisons = new JSONArray();
        for (Map.Entry<String, String> entry : SCANNER_TO_RUST_CODES.entrySet()) {
            JSONObject row = new JSONObject();
            row.put("java_scanner", entry.getKey());
            row.put("rust_code", entry.getValue());
            row.put("rust_hits", rustByCode.getOrDefault(entry.getValue(), 0));
            row.put("java_hits", countJavaScannerHits(entry.getKey()));
            comparisons.put(row);
        }
        report.put("comparisons", comparisons);
        return report;
    }

    private static int countJavaScannerHits(String scannerName) {
        try (Connection conn = DBPathHelper.getConnection()) {
            String sql = switch (scannerName) {
                case "Scanner_LoopQueries" -> "SELECT COUNT(*) FROM code_elements WHERE element_type = 'query_in_loop'";
                case "Scanner_Security" -> "SELECT COUNT(*) FROM code_elements WHERE element_type IN ('code_execution','com_object','sql_injection')";
                default -> "SELECT COUNT(*) FROM diagnostics_results WHERE code = ?";
            };
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                if (sql.contains("?")) {
                    ps.setString(1, SCANNER_TO_RUST_CODES.getOrDefault(scannerName, scannerName));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        } catch (Exception e) {
            return 0;
        }
    }
}
