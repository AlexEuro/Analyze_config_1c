package com.lycurg.metavisionfor1c;

import org.json.JSONArray;
import org.json.JSONObject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Гибридный поиск: PostgreSQL FTS + bsl-search (fuse_smart) + semantic_search_index.
 */
public final class SemanticSearchService {

    private SemanticSearchService() {
    }

    public static JSONArray hybridSearch(String query, int limit) throws Exception {
        JSONArray fts = fullTextSearch(query, limit);
        JSONArray bslSearch = bslSearchHits(query, limit);
        JSONArray semantic = semanticIndexSearch(query, limit);
        return fuse(fts, fuse(bslSearch, semantic, limit), limit);
    }

    private static JSONArray bslSearchHits(String query, int limit) {
        JSONArray items = new JSONArray();
        String sourcePath = System.getenv("METAVISION_SOURCE_DIR");
        if (sourcePath == null || sourcePath.isBlank()) {
            return items;
        }
        try {
            JSONObject result = RustSemanticAnalysis.runSearchQuery(query, sourcePath, limit);
            JSONArray hits = result.optJSONArray("hits");
            if (hits == null) {
                return items;
            }
            for (int i = 0; i < hits.length(); i++) {
                JSONObject hit = hits.getJSONObject(i);
                JSONObject row = new JSONObject();
                row.put("source", hit.optString("modality", "bsl-search"));
                row.put("title", hit.optString("symbol_name", ""));
                row.put("owner_name", hit.optString("file_path", ""));
                row.put("snippet", hit.optString("text", ""));
                row.put("score", hit.optDouble("score", 0.5));
                items.put(row);
            }
        } catch (Exception ignored) {
            // bsl-search index may be absent on first run.
        }
        return items;
    }

    private static JSONArray fullTextSearch(String query, int limit) throws Exception {
        JSONArray items = new JSONArray();
        String fts = query.replace("\"", "").trim();
        if (fts.isBlank()) {
            return items;
        }
        try (Connection conn = DBPathHelper.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                 SELECT 'functions' AS source, f.id AS entity_id, f.function_name AS title,
                        m.object_full_name AS owner_name,
                        ts_rank(to_tsvector('russian', coalesce(f.function_name,'') || ' ' || coalesce(f.function_text,'')),
                            websearch_to_tsquery('russian', ?)) AS score
                 FROM metadata_functions f
                 JOIN metadata_modules m ON m.id = f.module_id
                 WHERE to_tsvector('russian', coalesce(f.function_name,'') || ' ' || coalesce(f.function_text,''))
                     @@ websearch_to_tsquery('russian', ?)
                 ORDER BY score DESC LIMIT ?
                 """)) {
            ps.setString(1, fts);
            ps.setString(2, fts);
            ps.setInt(3, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    JSONObject row = new JSONObject();
                    row.put("source", "fts");
                    row.put("entity_id", rs.getLong("entity_id"));
                    row.put("title", rs.getString("title"));
                    row.put("owner_name", rs.getString("owner_name"));
                    row.put("score", rs.getDouble("score"));
                    items.put(row);
                }
            }
        }
        return items;
    }

    private static JSONArray semanticIndexSearch(String query, int limit) throws Exception {
        JSONArray items = new JSONArray();
        String pattern = "%" + query.toLowerCase() + "%";
        try (Connection conn = DBPathHelper.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                 SELECT file_path, symbol_name, chunk_text
                 FROM semantic_search_index
                 WHERE lower(chunk_text) LIKE ? OR lower(coalesce(symbol_name,'')) LIKE ?
                 ORDER BY length(chunk_text) ASC
                 LIMIT ?
                 """)) {
            ps.setString(1, pattern);
            ps.setString(2, pattern);
            ps.setInt(3, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    JSONObject row = new JSONObject();
                    row.put("source", "semantic_index");
                    row.put("title", rs.getString("symbol_name"));
                    row.put("owner_name", rs.getString("file_path"));
                    row.put("snippet", rs.getString("chunk_text"));
                    row.put("score", 0.35);
                    items.put(row);
                }
            }
        }
        return items;
    }

    private static JSONArray fuse(JSONArray fts, JSONArray semantic, int limit) {
        List<JSONObject> merged = new ArrayList<>();
        for (int i = 0; i < fts.length(); i++) {
            merged.add(fts.getJSONObject(i));
        }
        for (int i = 0; i < semantic.length(); i++) {
            JSONObject candidate = semantic.getJSONObject(i);
            boolean duplicate = false;
            for (JSONObject existing : merged) {
                if (existing.optString("title", "").equals(candidate.optString("title"))
                        && existing.optString("owner_name", "").equals(candidate.optString("owner_name"))) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) {
                merged.add(candidate);
            }
        }
        merged.sort(Comparator.comparingDouble((JSONObject o) -> o.optDouble("score", 0)).reversed());
        JSONArray out = new JSONArray();
        for (int i = 0; i < Math.min(limit, merged.size()); i++) {
            out.put(merged.get(i));
        }
        return out;
    }
}
