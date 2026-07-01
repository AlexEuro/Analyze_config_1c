package com.lycurg.metavisionfor1c;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

public class GraphSyncService {
    private static final String GRAPH_NAME = envOrDefault("FALKORDB_GRAPH", "metavision");
    private static final ThreadLocal<String> CURRENT_GRAPH = new ThreadLocal<>();
    private static final int SYNC_BATCH_SIZE =
            parsePositiveInt(envOrDefault("FALKORDB_SYNC_BATCH_SIZE", "500"), 500);
    private static volatile JSONObject lastSync = new JSONObject()
            .put("status", "never")
            .put("graph", GRAPH_NAME);

    private GraphSyncService() {
    }

    private static String currentGraph() {
        String value = CURRENT_GRAPH.get();
        return (value == null || value.isBlank()) ? GRAPH_NAME : value;
    }

    public static JSONObject status(String slug) {
        String graph = DatabaseRegistry.entry(slug).graph();
        String previous = CURRENT_GRAPH.get();
        CURRENT_GRAPH.set(graph);
        try {
            return status();
        } finally {
            if (previous == null || previous.isBlank()) {
                CURRENT_GRAPH.remove();
            } else {
                CURRENT_GRAPH.set(previous);
            }
        }
    }

    public static JSONObject status() {
        FalkorDbClient client = FalkorDbClient.fromEnv();
        JSONObject status = new JSONObject()
                .put("enabled", client != null)
                .put("graph", currentGraph())
                .put("lastSync", lastSync);
        if (client == null) {
            return status;
        }
        status.put("connection", client.info());
        try {
            status.put("ping", client.ping());
            status.put("available", true);
        } catch (IOException e) {
            status.put("available", false);
            status.put("error", e.getMessage());
        }
        return status;
    }

    public static JSONObject syncFromPostgres() throws SQLException, IOException {
        FalkorDbClient client = requireClient();
        JSONObject counts = new JSONObject()
                .put("objects", 0)
                .put("metadataFields", 0)
                .put("fieldReferences", 0)
                .put("forms", 0)
                .put("eventSubscriptions", 0)
                .put("functions", 0)
                .put("declares", 0)
                .put("metadataDependencies", 0)
                .put("eventSubscriptionHandlers", 0)
                .put("eventSubscriptionSources", 0)
                .put("formHandlers", 0)
                .put("movementWrites", 0)
                .put("functionCalls", 0);

        try {
            client.graphQuery(currentGraph(), "MATCH (n) DETACH DELETE n");
        } catch (IOException ignored) {
            // A missing graph is fine on first sync.
        }
        ensureIndexes(client);

        try (Connection conn = DBPathHelper.getConnection()) {
            counts.put("objects", syncObjects(conn, client));
            counts.put("metadataFields", syncMetadataFields(conn, client));
            counts.put("fieldReferences", syncFieldReferences(conn, client));
            counts.put("forms", syncForms(conn, client));
            counts.put("eventSubscriptions", syncEventSubscriptions(conn, client));
            counts.put("roles", syncRoles(conn, client));
            counts.put("functions", syncFunctions(conn, client));
            counts.put("declares", syncDeclares(conn, client));
            counts.put("metadataDependencies", syncMetadataDependencies(conn, client));
            counts.put("eventSubscriptionHandlers", syncEventSubscriptionHandlers(conn, client));
            counts.put("eventSubscriptionSources", syncEventSubscriptionSources(conn, client));
            counts.put("roleGrants", syncRoleGrants(conn, client));
            counts.put("enumValues", syncEnumValues(conn, client));
            counts.put("predefinedItems", syncPredefinedItems(conn, client));
            counts.put("httpTemplates", syncHttpUrlTemplates(conn, client));
            counts.put("httpMethods", syncHttpMethods(conn, client));
            counts.put("formElements", syncFormElements(conn, client));
            counts.put("formHandlers", syncFormHandlers(conn, client));
            counts.put("movementWrites", syncMovementWrites(conn, client));
            counts.put("functionCalls", syncFunctionCalls(conn, client));
        }

        lastSync = new JSONObject()
                .put("status", "ok")
                .put("graph", currentGraph())
                .put("counts", counts)
                .put("updatedAt", java.time.Instant.now().toString());
        return new JSONObject(lastSync.toString());
    }

    public static JSONObject syncFromPostgres(String slug) throws SQLException, IOException {
        String graph = DatabaseRegistry.entry(slug).graph();
        String previous = CURRENT_GRAPH.get();
        CURRENT_GRAPH.set(graph);
        try {
            return syncFromPostgres();
        } finally {
            if (previous == null || previous.isBlank()) {
                CURRENT_GRAPH.remove();
            } else {
                CURRENT_GRAPH.set(previous);
            }
        }
    }

    private static void ensureIndexes(FalkorDbClient client) throws IOException {
        createIndexIfNeeded(client, "CREATE INDEX FOR (n:MetaObject) ON (n.key)");
        createIndexIfNeeded(client, "CREATE INDEX FOR (n:MetadataField) ON (n.key)");
        createIndexIfNeeded(client, "CREATE INDEX FOR (n:Form) ON (n.key)");
        createIndexIfNeeded(client, "CREATE INDEX FOR (n:EventSubscription) ON (n.key)");
        createIndexIfNeeded(client, "CREATE INDEX FOR (n:Role) ON (n.key)");
        createIndexIfNeeded(client, "CREATE INDEX FOR (n:Function) ON (n.key)");
    }

    private static void createIndexIfNeeded(FalkorDbClient client, String query) throws IOException {
        try {
            client.graphQuery(currentGraph(), query);
        } catch (IOException e) {
            String message = e.getMessage();
            if (message == null || !message.toLowerCase().contains("already indexed")) {
                throw e;
            }
        }
    }

    public static JSONObject neighborhood(String seedKey, int depth, int limit) throws IOException {
        return neighborhood(seedKey, depth, limit, "full");
    }

    public static JSONObject neighborhood(String seedKey, int depth, int limit, String mode) throws IOException {
        FalkorDbClient client = requireClient();
        int maxDepth = Math.max(1, Math.min(depth, 4));
        int maxItems = Math.max(1, Math.min(limit, 1000));
        boolean objectsOnly = "objects".equalsIgnoreCase(mode);
        Map<String, JSONObject> nodes = new LinkedHashMap<>();
        Map<String, JSONObject> edges = new LinkedHashMap<>();
        Set<String> visited = new HashSet<>();
        Queue<NodeDepth> queue = new ArrayDeque<>();
        queue.add(new NodeDepth(seedKey, 0));
        visited.add(seedKey);
        loadSeedNode(client, nodes, seedKey, objectsOnly);

        while (!queue.isEmpty() && nodes.size() + edges.size() < maxItems) {
            NodeDepth current = queue.poll();
            if (current.depth >= maxDepth) {
                continue;
            }
            String query = objectsOnly
                    ? """
                    MATCH (n:MetaObject {key:'%s'})-[r:DEPENDS_ON]-(m:MetaObject)
                    RETURN n.key, n.kind, n.name, n.fullName, type(r), m.key, m.kind, m.name, m.fullName
                    LIMIT %d
                    """.formatted(cypherString(seedKey(current.key)), maxItems)
                    : """
                    MATCH (n {key:'%s'})-[r]-(m)
                    RETURN n.key, n.kind, n.name, n.fullName, type(r), m.key, m.kind, m.name, m.fullName
                    LIMIT %d
                    """.formatted(cypherString(seedKey(current.key)), maxItems);
            JSONArray rows = client.graphQueryRows(currentGraph(), query);
            for (int i = 0; i < rows.length() && nodes.size() + edges.size() < maxItems; i++) {
                JSONObject row = rows.getJSONObject(i);
                String fromKey = row.optString("n.key", current.key);
                String toKey = row.optString("m.key", "");
                putNode(nodes, fromKey, row.optString("n.kind", ""), row.optString("n.name", ""),
                        row.optString("n.fullName", ""));
                putNode(nodes, toKey, row.optString("m.kind", ""), row.optString("m.name", ""),
                        row.optString("m.fullName", ""));
                String relation = row.optString("type(r)", "RELATED");
                String edgeKey = fromKey + "|" + relation + "|" + toKey;
                edges.putIfAbsent(edgeKey, new JSONObject()
                        .put("source", fromKey)
                        .put("target", toKey)
                        .put("type", relation));
                if (current.depth < maxDepth && !toKey.isBlank() && !visited.contains(toKey)) {
                    visited.add(toKey);
                    queue.add(new NodeDepth(toKey, current.depth + 1));
                }
            }
        }
        return graphResponse(nodes, edges)
                .put("seed", seedKey)
                .put("seedLabel", nodes.containsKey(seedKey)
                        ? nodes.get(seedKey).optString("fullName", nodes.get(seedKey).optString("name", seedKey))
                        : seedKey)
                .put("depth", maxDepth)
                .put("mode", objectsOnly ? "objects" : "full");
    }

    public static JSONObject neighborhood(String slug, String seedKey, int depth, int limit, String mode) throws IOException {
        String graph = DatabaseRegistry.entry(slug).graph();
        String previous = CURRENT_GRAPH.get();
        CURRENT_GRAPH.set(graph);
        try {
            return neighborhood(seedKey, depth, limit, mode);
        } finally {
            if (previous == null || previous.isBlank()) {
                CURRENT_GRAPH.remove();
            } else {
                CURRENT_GRAPH.set(previous);
            }
        }
    }

    private static void loadSeedNode(FalkorDbClient client, Map<String, JSONObject> nodes, String seedKey,
            boolean objectsOnly) throws IOException {
        String labelFilter = objectsOnly ? ":MetaObject" : "";
        JSONArray rows = client.graphQueryRows(currentGraph(), """
                MATCH (n%s {key:'%s'})
                RETURN n.key, n.kind, n.name, n.fullName
                LIMIT 1
                """.formatted(labelFilter, cypherString(seedKey(seedKey))));
        if (rows.length() == 0) {
            return;
        }
        JSONObject row = rows.getJSONObject(0);
        putNode(nodes, row.optString("n.key", seedKey), row.optString("n.kind", ""),
                row.optString("n.name", ""), row.optString("n.fullName", ""));
    }

    public static JSONObject path(String fromKey, String toKey, int maxDepth) throws IOException {
        FalkorDbClient client = requireClient();
        int depthLimit = Math.max(1, Math.min(maxDepth, 12));
        Queue<String> queue = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        Map<String, Step> previous = new HashMap<>();
        queue.add(fromKey);
        visited.add(fromKey);

        for (int depth = 0; depth < depthLimit && !queue.isEmpty(); depth++) {
            int levelSize = queue.size();
            for (int i = 0; i < levelSize; i++) {
                String current = queue.poll();
                JSONArray rows = client.graphQueryRows(currentGraph(), """
                        MATCH (n {key:'%s'})-[r]-(m)
                        RETURN m.key, type(r)
                        LIMIT 1000
                        """.formatted(cypherString(seedKey(current))));
                for (int rowIndex = 0; rowIndex < rows.length(); rowIndex++) {
                    JSONObject row = rows.getJSONObject(rowIndex);
                    String next = row.optString("m.key", "");
                    if (next.isBlank() || visited.contains(next)) {
                        continue;
                    }
                    visited.add(next);
                    previous.put(next, new Step(current, row.optString("type(r)", "RELATED")));
                    if (toKey.equals(next)) {
                        return buildPath(fromKey, toKey, previous);
                    }
                    queue.add(next);
                }
            }
        }
        return new JSONObject()
                .put("found", false)
                .put("from", fromKey)
                .put("to", toKey)
                .put("maxDepth", depthLimit);
    }

    public static JSONObject path(String slug, String fromKey, String toKey, int maxDepth) throws IOException {
        String graph = DatabaseRegistry.entry(slug).graph();
        String previous = CURRENT_GRAPH.get();
        CURRENT_GRAPH.set(graph);
        try {
            return path(fromKey, toKey, maxDepth);
        } finally {
            if (previous == null || previous.isBlank()) {
                CURRENT_GRAPH.remove();
            } else {
                CURRENT_GRAPH.set(previous);
            }
        }
    }

    private static int syncObjects(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, object_type, object_name, full_name, uuid
                FROM metadata_objects
                ORDER BY id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MERGE (n:MetaObject {key:row.key})
                        SET n.kind = 'object', n.objectId = row.id, n.objectType = row.objectType,
                            n.name = row.name, n.fullName = row.fullName, n.uuid = row.uuid
                        """, cypherMap(
                        "key", "object:" + rs.getLong("id"),
                        "id", rs.getLong("id"),
                        "objectType", rs.getString("object_type"),
                        "name", rs.getString("object_name"),
                        "fullName", rs.getString("full_name"),
                        "uuid", rs.getString("uuid")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MERGE (n:MetaObject {key:row.key})
                SET n.kind = 'object', n.objectId = row.id, n.objectType = row.objectType,
                    n.name = row.name, n.fullName = row.fullName, n.uuid = row.uuid
                """);
        return count;
    }

    private static int syncMetadataFields(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, object_id, object_full_name, container_path, field_kind, field_name,
                       full_path, type_name, target_full_name
                FROM metadata_fields
                ORDER BY id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MERGE (f:MetadataField {key:row.key})
                        SET f.kind = 'field', f.fieldId = row.id, f.objectId = row.objectId,
                            f.fieldKind = row.fieldKind, f.name = row.name, f.fullPath = row.fullPath,
                            f.fullName = row.fullName, f.containerPath = row.containerPath,
                            f.typeName = row.typeName, f.targetFullName = row.targetFullName
                        WITH f, row
                        MATCH (o:MetaObject {key:row.objectKey})
                        MERGE (o)-[r:HAS_FIELD {fieldKind:row.fieldKind, fullPath:row.fullPath}]->(f)
                        """, cypherMap(
                        "key", "field:" + rs.getLong("id"),
                        "id", rs.getLong("id"),
                        "objectId", rs.getLong("object_id"),
                        "objectKey", "object:" + rs.getLong("object_id"),
                        "fieldKind", rs.getString("field_kind"),
                        "name", rs.getString("field_name"),
                        "fullPath", rs.getString("full_path"),
                        "fullName", rs.getString("object_full_name") + "." + rs.getString("full_path"),
                        "containerPath", rs.getString("container_path"),
                        "typeName", rs.getString("type_name"),
                        "targetFullName", rs.getString("target_full_name")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MERGE (f:MetadataField {key:row.key})
                SET f.kind = 'field', f.fieldId = row.id, f.objectId = row.objectId,
                    f.fieldKind = row.fieldKind, f.name = row.name, f.fullPath = row.fullPath,
                    f.fullName = row.fullName, f.containerPath = row.containerPath,
                    f.typeName = row.typeName, f.targetFullName = row.targetFullName
                WITH f, row
                MATCH (o:MetaObject {key:row.objectKey})
                MERGE (o)-[r:HAS_FIELD {fieldKind:row.fieldKind, fullPath:row.fullPath}]->(f)
                """);
        return count;
    }

    private static int syncFieldReferences(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, target_object_id, field_kind, full_path, type_name
                FROM metadata_fields
                WHERE target_object_id IS NOT NULL
                ORDER BY id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MATCH (f:MetadataField {key:row.fieldKey}), (target:MetaObject {key:row.targetKey})
                        MERGE (f)-[r:FIELD_REF {fieldKind:row.fieldKind, fullPath:row.fullPath, typeName:row.typeName}]->(target)
                        """, cypherMap(
                        "fieldKey", "field:" + rs.getLong("id"),
                        "targetKey", "object:" + rs.getLong("target_object_id"),
                        "fieldKind", rs.getString("field_kind"),
                        "fullPath", rs.getString("full_path"),
                        "typeName", rs.getString("type_name")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MATCH (f:MetadataField {key:row.fieldKey}), (target:MetaObject {key:row.targetKey})
                MERGE (f)-[r:FIELD_REF {fieldKind:row.fieldKind, fullPath:row.fullPath, typeName:row.typeName}]->(target)
                """);
        return count;
    }

    private static int syncForms(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, object_id, owner_full_name, form_name
                FROM metadata_forms
                ORDER BY id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MERGE (f:Form {key:row.key})
                        SET f.kind = 'form', f.formId = row.id, f.objectId = row.objectId,
                            f.name = row.name, f.fullName = row.fullName, f.owner = row.owner
                        WITH f, row
                        MATCH (o:MetaObject {key:row.objectKey})
                        MERGE (o)-[:HAS_FORM]->(f)
                        """, cypherMap(
                        "key", "form:" + rs.getLong("id"),
                        "id", rs.getLong("id"),
                        "objectId", rs.getLong("object_id"),
                        "objectKey", "object:" + rs.getLong("object_id"),
                        "name", rs.getString("form_name"),
                        "owner", rs.getString("owner_full_name"),
                        "fullName", rs.getString("owner_full_name") + "." + rs.getString("form_name")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MERGE (f:Form {key:row.key})
                SET f.kind = 'form', f.formId = row.id, f.objectId = row.objectId,
                    f.name = row.name, f.fullName = row.fullName, f.owner = row.owner
                WITH f, row
                MATCH (o:MetaObject {key:row.objectKey})
                MERGE (o)-[:HAS_FORM]->(f)
                """);
        return count;
    }

    private static int syncEventSubscriptions(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, name, event, handler_module, handler_proc
                FROM event_subscriptions
                ORDER BY id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MERGE (s:EventSubscription {key:row.key})
                        SET s.kind = 'eventSubscription', s.subscriptionId = row.id, s.name = row.name,
                            s.fullName = row.name, s.event = row.event, s.handlerModule = row.handlerModule,
                            s.handlerProc = row.handlerProc
                        """, cypherMap(
                        "key", "subscription:" + rs.getLong("id"),
                        "id", rs.getLong("id"),
                        "name", rs.getString("name"),
                        "event", rs.getString("event"),
                        "handlerModule", rs.getString("handler_module"),
                        "handlerProc", rs.getString("handler_proc")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MERGE (s:EventSubscription {key:row.key})
                SET s.kind = 'eventSubscription', s.subscriptionId = row.id, s.name = row.name,
                    s.fullName = row.name, s.event = row.event, s.handlerModule = row.handlerModule,
                    s.handlerProc = row.handlerProc
                """);
        return count;
    }

    private static int syncFunctions(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT f.id, f.function_name, f.function_type, f.start_line, f.end_line,
                       m.object_full_name, m.module_type, m.module_name
                FROM metadata_functions f
                JOIN metadata_modules m ON m.id = f.module_id
                ORDER BY f.id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MERGE (n:Function {key:row.key})
                        SET n.kind = 'function', n.functionId = row.id, n.name = row.name,
                            n.functionType = row.functionType, n.owner = row.owner,
                            n.fullName = row.owner,
                            n.moduleType = row.moduleType, n.moduleName = row.moduleName,
                            n.startLine = row.startLine, n.endLine = row.endLine
                        """, cypherMap(
                        "key", "function:" + rs.getLong("id"),
                        "id", rs.getLong("id"),
                        "name", rs.getString("function_name"),
                        "functionType", rs.getString("function_type"),
                        "owner", rs.getString("object_full_name"),
                        "moduleType", rs.getString("module_type"),
                        "moduleName", rs.getString("module_name"),
                        "startLine", rs.getLong("start_line"),
                        "endLine", rs.getLong("end_line")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MERGE (n:Function {key:row.key})
                SET n.kind = 'function', n.functionId = row.id, n.name = row.name,
                    n.functionType = row.functionType, n.owner = row.owner,
                    n.fullName = row.owner,
                    n.moduleType = row.moduleType, n.moduleName = row.moduleName,
                    n.startLine = row.startLine, n.endLine = row.endLine
                """);
        return count;
    }

    private static int syncDeclares(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT DISTINCT m.object_id, f.id AS function_id
                FROM metadata_functions f
                JOIN metadata_modules m ON m.id = f.module_id
                WHERE m.object_id IS NOT NULL
                ORDER BY m.object_id, f.id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MATCH (o:MetaObject {key:row.objectKey}), (f:Function {key:row.functionKey})
                        MERGE (o)-[:DECLARES]->(f)
                        """, cypherMap(
                        "objectKey", "object:" + rs.getLong("object_id"),
                        "functionKey", "function:" + rs.getLong("function_id")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MATCH (o:MetaObject {key:row.objectKey}), (f:Function {key:row.functionKey})
                MERGE (o)-[:DECLARES]->(f)
                """);
        return count;
    }

    private static int syncMetadataDependencies(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT source_object_id, target_object_id, relation_kind, source_path, type_name
                FROM metadata_dependencies
                WHERE target_object_id IS NOT NULL
                ORDER BY source_object_id, target_object_id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MATCH (source:MetaObject {key:row.sourceKey}), (target:MetaObject {key:row.targetKey})
                        MERGE (source)-[r:DEPENDS_ON {kind:row.kind, sourcePath:row.sourcePath, typeName:row.typeName}]->(target)
                        """, cypherMap(
                        "sourceKey", "object:" + rs.getLong("source_object_id"),
                        "targetKey", "object:" + rs.getLong("target_object_id"),
                        "kind", rs.getString("relation_kind"),
                        "sourcePath", rs.getString("source_path"),
                        "typeName", rs.getString("type_name")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MATCH (source:MetaObject {key:row.sourceKey}), (target:MetaObject {key:row.targetKey})
                MERGE (source)-[r:DEPENDS_ON {kind:row.kind, sourcePath:row.sourcePath, typeName:row.typeName}]->(target)
                """);
        return count;
    }

    private static int syncEventSubscriptionHandlers(Connection conn, FalkorDbClient client)
            throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT es.id AS subscription_id, f.id AS function_id, es.event, es.handler_module, es.handler_proc
                FROM event_subscriptions es
                JOIN metadata_modules m ON m.object_full_name =
                    CASE
                        WHEN es.handler_module LIKE 'CommonModule.%'
                            THEN 'ОбщийМодуль.' || substring(es.handler_module from position('.' in es.handler_module) + 1)
                        WHEN es.handler_module LIKE 'ОбщийМодуль.%'
                            THEN es.handler_module
                        WHEN position('.' in es.handler_module) > 0
                            THEN es.handler_module
                        ELSE 'ОбщийМодуль.' || es.handler_module
                    END
                JOIN metadata_functions f ON f.module_id = m.id AND f.function_name = es.handler_proc
                ORDER BY es.id, f.id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MATCH (s:EventSubscription {key:row.subscriptionKey}), (f:Function {key:row.functionKey})
                        MERGE (s)-[r:HANDLES_WITH {event:row.event, handlerModule:row.handlerModule, handlerProc:row.handlerProc}]->(f)
                        """, cypherMap(
                        "subscriptionKey", "subscription:" + rs.getLong("subscription_id"),
                        "functionKey", "function:" + rs.getLong("function_id"),
                        "event", rs.getString("event"),
                        "handlerModule", rs.getString("handler_module"),
                        "handlerProc", rs.getString("handler_proc")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MATCH (s:EventSubscription {key:row.subscriptionKey}), (f:Function {key:row.functionKey})
                MERGE (s)-[r:HANDLES_WITH {event:row.event, handlerModule:row.handlerModule, handlerProc:row.handlerProc}]->(f)
                """);
        return count;
    }

    private static int syncEventSubscriptionSources(Connection conn, FalkorDbClient client)
            throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT es.id AS subscription_id, mo.id AS object_id, source.value AS source_name
                FROM event_subscriptions es
                JOIN LATERAL jsonb_array_elements_text(coalesce(nullif(es.sources_json,''),'[]')::jsonb) AS source(value)
                    ON true
                JOIN metadata_objects mo ON mo.full_name = source.value OR mo.object_name = source.value
                ORDER BY es.id, mo.id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MATCH (s:EventSubscription {key:row.subscriptionKey}), (o:MetaObject {key:row.objectKey})
                        MERGE (s)-[r:SUBSCRIBES_TO {sourceName:row.sourceName}]->(o)
                        """, cypherMap(
                        "subscriptionKey", "subscription:" + rs.getLong("subscription_id"),
                        "objectKey", "object:" + rs.getLong("object_id"),
                        "sourceName", rs.getString("source_name")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MATCH (s:EventSubscription {key:row.subscriptionKey}), (o:MetaObject {key:row.objectKey})
                MERGE (s)-[r:SUBSCRIBES_TO {sourceName:row.sourceName}]->(o)
                """);
        return count;
    }

    private static int syncRoles(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT id, name, synonym, uuid
                FROM roles
                ORDER BY id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MERGE (r:Role {key:row.key})
                        SET r.kind = 'role', r.roleId = row.id, r.name = row.name,
                            r.fullName = row.name, r.synonym = row.synonym, r.uuid = row.uuid
                        """, cypherMap(
                        "key", "role:" + rs.getLong("id"),
                        "id", rs.getLong("id"),
                        "name", rs.getString("name"),
                        "synonym", rs.getString("synonym"),
                        "uuid", rs.getString("uuid")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MERGE (r:Role {key:row.key})
                SET r.kind = 'role', r.roleId = row.id, r.name = row.name,
                    r.fullName = row.name, r.synonym = row.synonym, r.uuid = row.uuid
                """);
        return count;
    }

    private static int syncRoleGrants(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT rr.role_id, rr.right_name, rr.right_value, rr.has_restriction, mo.id AS object_id
                FROM role_rights rr
                JOIN metadata_objects mo ON mo.full_name = rr.object_full_name_ru
                WHERE rr.object_full_name_ru IS NOT NULL
                ORDER BY rr.role_id, mo.id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MATCH (r:Role {key:row.roleKey}), (o:MetaObject {key:row.objectKey})
                        MERGE (r)-[g:GRANTS {right:row.right}]->(o)
                        SET g.value = row.value, g.hasRestriction = row.hasRestriction
                        """, cypherMap(
                        "roleKey", "role:" + rs.getLong("role_id"),
                        "objectKey", "object:" + rs.getLong("object_id"),
                        "right", rs.getString("right_name"),
                        "value", rs.getBoolean("right_value"),
                        "hasRestriction", rs.getBoolean("has_restriction")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MATCH (r:Role {key:row.roleKey}), (o:MetaObject {key:row.objectKey})
                MERGE (r)-[g:GRANTS {right:row.right}]->(o)
                SET g.value = row.value, g.hasRestriction = row.hasRestriction
                """);
        return count;
    }

    private static int syncEnumValues(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT ev.id, ev.object_id, ev.value_name, ev.uuid
                FROM enum_values ev
                ORDER BY ev.id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MERGE (v:EnumValue {key:row.key})
                        SET v.kind = 'enumValue', v.enumValueId = row.id, v.name = row.name, v.uuid = row.uuid
                        WITH v, row
                        MATCH (o:MetaObject {key:row.objectKey})
                        MERGE (o)-[r:HAS_ENUM_VALUE]->(v)
                        """, cypherMap(
                        "key", "enumValue:" + rs.getLong("id"),
                        "id", rs.getLong("id"),
                        "name", rs.getString("value_name"),
                        "uuid", rs.getString("uuid"),
                        "objectKey", "object:" + rs.getLong("object_id")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MERGE (v:EnumValue {key:row.key})
                SET v.kind = 'enumValue', v.enumValueId = row.id, v.name = row.name, v.uuid = row.uuid
                WITH v, row
                MATCH (o:MetaObject {key:row.objectKey})
                MERGE (o)-[r:HAS_ENUM_VALUE]->(v)
                """);
        return count;
    }

    private static int syncPredefinedItems(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT pi.id, pi.object_id, pi.item_name, pi.uuid
                FROM predefined_items pi
                ORDER BY pi.id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MERGE (p:PredefinedItem {key:row.key})
                        SET p.kind = 'predefinedItem', p.predefinedId = row.id, p.name = row.name, p.uuid = row.uuid
                        WITH p, row
                        MATCH (o:MetaObject {key:row.objectKey})
                        MERGE (o)-[r:HAS_PREDEFINED]->(p)
                        """, cypherMap(
                        "key", "predefined:" + rs.getLong("id"),
                        "id", rs.getLong("id"),
                        "name", rs.getString("item_name"),
                        "uuid", rs.getString("uuid"),
                        "objectKey", "object:" + rs.getLong("object_id")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MERGE (p:PredefinedItem {key:row.key})
                SET p.kind = 'predefinedItem', p.predefinedId = row.id, p.name = row.name, p.uuid = row.uuid
                WITH p, row
                MATCH (o:MetaObject {key:row.objectKey})
                MERGE (o)-[r:HAS_PREDEFINED]->(p)
                """);
        return count;
    }

    private static int syncHttpUrlTemplates(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT t.id, t.object_id, t.template_name, t.template_path, t.uuid
                FROM http_url_templates t
                ORDER BY t.id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MERGE (t:HttpUrlTemplate {key:row.key})
                        SET t.kind = 'httpUrlTemplate', t.templateId = row.id, t.name = row.name,
                            t.templatePath = row.templatePath, t.uuid = row.uuid
                        WITH t, row
                        MATCH (o:MetaObject {key:row.objectKey})
                        MERGE (o)-[r:HAS_URL_TEMPLATE]->(t)
                        """, cypherMap(
                        "key", "httpTemplate:" + rs.getLong("id"),
                        "id", rs.getLong("id"),
                        "name", rs.getString("template_name"),
                        "templatePath", rs.getString("template_path"),
                        "uuid", rs.getString("uuid"),
                        "objectKey", "object:" + rs.getLong("object_id")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MERGE (t:HttpUrlTemplate {key:row.key})
                SET t.kind = 'httpUrlTemplate', t.templateId = row.id, t.name = row.name,
                    t.templatePath = row.templatePath, t.uuid = row.uuid
                WITH t, row
                MATCH (o:MetaObject {key:row.objectKey})
                MERGE (o)-[r:HAS_URL_TEMPLATE]->(t)
                """);
        return count;
    }

    private static int syncHttpMethods(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT m.id, m.template_id, m.method_name, m.http_method, m.handler, m.uuid
                FROM http_methods m
                ORDER BY m.id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MATCH (t:HttpUrlTemplate {key:row.templateKey})
                        MERGE (m:HttpMethod {key:row.key})
                        SET m.kind = 'httpMethod', m.methodId = row.id, m.name = row.name,
                            m.httpMethod = row.httpMethod, m.handler = row.handler, m.uuid = row.uuid
                        MERGE (t)-[r:HAS_METHOD {httpMethod:row.httpMethod}]->(m)
                        """, cypherMap(
                        "key", "httpMethod:" + rs.getLong("id"),
                        "id", rs.getLong("id"),
                        "name", rs.getString("method_name"),
                        "httpMethod", rs.getString("http_method"),
                        "handler", rs.getString("handler"),
                        "uuid", rs.getString("uuid"),
                        "templateKey", "httpTemplate:" + rs.getLong("template_id")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MATCH (t:HttpUrlTemplate {key:row.templateKey})
                MERGE (m:HttpMethod {key:row.key})
                SET m.kind = 'httpMethod', m.methodId = row.id, m.name = row.name,
                    m.httpMethod = row.httpMethod, m.handler = row.handler, m.uuid = row.uuid
                MERGE (t)-[r:HAS_METHOD {httpMethod:row.httpMethod}]->(m)
                """);
        return count;
    }

    private static int syncFormElements(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT fe.id, fe.form_id, fe.element_name, fe.element_type, fe.data_path, fe.parent_name,
                       mf.object_id, mf.form_name
                FROM form_elements fe
                JOIN metadata_forms mf ON mf.id = fe.form_id
                ORDER BY fe.id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MATCH (f:Form {key:row.formKey})
                        MERGE (e:FormElement {key:row.key})
                        SET e.kind = 'formElement', e.elementId = row.id, e.name = row.name,
                            e.elementType = row.elementType, e.dataPath = row.dataPath,
                            e.parentName = row.parentName
                        MERGE (f)-[r:HAS_ELEMENT {name:row.name}]->(e)
                        """, cypherMap(
                        "key", "formElement:" + rs.getLong("id"),
                        "id", rs.getLong("id"),
                        "name", rs.getString("element_name"),
                        "elementType", rs.getString("element_type"),
                        "dataPath", rs.getString("data_path"),
                        "parentName", rs.getString("parent_name"),
                        "formKey", "form:" + rs.getLong("form_id")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MATCH (f:Form {key:row.formKey})
                MERGE (e:FormElement {key:row.key})
                SET e.kind = 'formElement', e.elementId = row.id, e.name = row.name,
                    e.elementType = row.elementType, e.dataPath = row.dataPath,
                    e.parentName = row.parentName
                MERGE (f)-[r:HAS_ELEMENT {name:row.name}]->(e)
                """);
        return count;
    }

    private static int syncFormHandlers(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT mf.id AS form_id,
                       handler.value->>'event' AS event_name,
                       handler.value->>'handler' AS handler_name,
                       f.id AS function_id
                FROM metadata_forms mf
                JOIN LATERAL jsonb_array_elements(coalesce(nullif(mf.handlers_json,''),'[]')::jsonb) AS handler(value)
                    ON true
                JOIN metadata_modules m ON m.object_id = mf.object_id
                    AND m.module_type = 'Form'
                    AND m.module_name = mf.form_name
                JOIN metadata_functions f ON f.module_id = m.id
                    AND f.function_name = COALESCE(handler.value->>'handler', handler.value->>'procedure', handler.value->>'proc')
                ORDER BY mf.id, f.id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MATCH (form:Form {key:row.formKey}), (handler:Function {key:row.functionKey})
                        MERGE (form)-[r:HAS_HANDLER {event:row.eventName, handlerName:row.handlerName}]->(handler)
                        """, cypherMap(
                        "formKey", "form:" + rs.getLong("form_id"),
                        "functionKey", "function:" + rs.getLong("function_id"),
                        "eventName", rs.getString("event_name"),
                        "handlerName", rs.getString("handler_name")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MATCH (form:Form {key:row.formKey}), (handler:Function {key:row.functionKey})
                MERGE (form)-[r:HAS_HANDLER {event:row.eventName, handlerName:row.handlerName}]->(handler)
                """);
        return count;
    }

    private static int syncMovementWrites(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT DISTINCT ce.id AS code_element_id,
                       ce.function_id,
                       mo.id AS register_object_id,
                       trim(substring(ce.element_text from 'Движения\\.([А-Яа-яA-Za-z0-9_]+)')) AS register_name,
                       ce.element_name AS operation,
                       ce.start_line
                FROM code_elements ce
                JOIN metadata_objects mo ON mo.object_name =
                    trim(substring(ce.element_text from 'Движения\\.([А-Яа-яA-Za-z0-9_]+)'))
                   AND mo.object_type IN ('InformationRegisters', 'AccumulationRegisters',
                                          'AccountingRegisters', 'CalculationRegisters')
                WHERE ce.element_text LIKE '%Движения.%'
                ORDER BY ce.id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MATCH (f:Function {key:row.functionKey}), (register:MetaObject {key:row.registerKey})
                        MERGE (f)-[r:WRITES_MOVEMENT {codeElementId:row.codeElementId}]->(register)
                        SET r.registerName = row.registerName, r.operation = row.operation, r.startLine = row.startLine
                        """, cypherMap(
                        "functionKey", "function:" + rs.getLong("function_id"),
                        "registerKey", "object:" + rs.getLong("register_object_id"),
                        "codeElementId", rs.getLong("code_element_id"),
                        "registerName", rs.getString("register_name"),
                        "operation", rs.getString("operation"),
                        "startLine", rs.getLong("start_line")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MATCH (f:Function {key:row.functionKey}), (register:MetaObject {key:row.registerKey})
                MERGE (f)-[r:WRITES_MOVEMENT {codeElementId:row.codeElementId}]->(register)
                SET r.registerName = row.registerName, r.operation = row.operation, r.startLine = row.startLine
                """);
        return count;
    }

    private static int syncFunctionCalls(Connection conn, FalkorDbClient client) throws SQLException, IOException {
        int count = 0;
        List<String> batch = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("""
                SELECT caller_function_id, callee_function_id, call_type, source_ref
                FROM proc_call_graph
                WHERE caller_function_id IS NOT NULL AND callee_function_id IS NOT NULL
                ORDER BY caller_function_id, callee_function_id
                """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                addBatchRow(client, batch, """
                        UNWIND [%s] AS row
                        MATCH (caller:Function {key:row.callerKey}), (callee:Function {key:row.calleeKey})
                        MERGE (caller)-[r:CALLS {callType:row.callType, sourceRef:row.sourceRef}]->(callee)
                        """, cypherMap(
                        "callerKey", "function:" + rs.getLong("caller_function_id"),
                        "calleeKey", "function:" + rs.getLong("callee_function_id"),
                        "callType", rs.getString("call_type"),
                        "sourceRef", rs.getString("source_ref")));
                count++;
            }
        }
        flushBatch(client, batch, """
                UNWIND [%s] AS row
                MATCH (caller:Function {key:row.callerKey}), (callee:Function {key:row.calleeKey})
                MERGE (caller)-[r:CALLS {callType:row.callType, sourceRef:row.sourceRef}]->(callee)
                """);
        return count;
    }

    private static void addBatchRow(FalkorDbClient client, List<String> batch, String queryTemplate, String row)
            throws IOException {
        batch.add(row);
        if (batch.size() >= SYNC_BATCH_SIZE) {
            flushBatch(client, batch, queryTemplate);
        }
    }

    private static void flushBatch(FalkorDbClient client, List<String> batch, String queryTemplate) throws IOException {
        if (batch.isEmpty()) {
            return;
        }
        client.graphQuery(currentGraph(), queryTemplate.formatted(String.join(",", batch)));
        batch.clear();
    }

    private static String cypherMap(Object... pairs) {
        StringBuilder builder = new StringBuilder("{");
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(pairs[i]).append(':').append(cypherValue(pairs[i + 1]));
        }
        return builder.append('}').toString();
    }

    private static String cypherValue(Object value) {
        if (value == null) {
            return "''";
        }
        if (value instanceof Number number) {
            return String.valueOf(number);
        }
        if (value instanceof Boolean bool) {
            return bool ? "true" : "false";
        }
        return "'" + cypherString(String.valueOf(value)) + "'";
    }

    private static JSONObject buildPath(String fromKey, String toKey, Map<String, Step> previous) {
        ArrayDeque<String> nodes = new ArrayDeque<>();
        ArrayDeque<JSONObject> edges = new ArrayDeque<>();
        String current = toKey;
        nodes.addFirst(current);
        while (!fromKey.equals(current)) {
            Step step = previous.get(current);
            if (step == null) {
                break;
            }
            edges.addFirst(new JSONObject()
                    .put("source", step.previousKey)
                    .put("target", current)
                    .put("type", step.relation));
            current = step.previousKey;
            nodes.addFirst(current);
        }
        return new JSONObject()
                .put("found", true)
                .put("from", fromKey)
                .put("to", toKey)
                .put("nodes", new JSONArray(nodes))
                .put("edges", new JSONArray(edges))
                .put("depth", Math.max(0, nodes.size() - 1));
    }

    private static void putNode(Map<String, JSONObject> nodes, String key, String kind, String name, String fullName) {
        if (key == null || key.isBlank()) {
            return;
        }
        nodes.putIfAbsent(key, new JSONObject()
                .put("key", key)
                .put("kind", kind)
                .put("name", name == null || name.isBlank() ? fullName : name)
                .put("fullName", fullName == null ? "" : fullName));
    }

    private static JSONObject graphResponse(Map<String, JSONObject> nodes, Map<String, JSONObject> edges) {
        return new JSONObject()
                .put("nodes", new JSONArray(nodes.values()))
                .put("edges", new JSONArray(edges.values()));
    }

    private static FalkorDbClient requireClient() {
        FalkorDbClient client = FalkorDbClient.fromEnv();
        if (client == null) {
            throw new IllegalStateException("FALKORDB_URL is not configured");
        }
        return client;
    }

    private static String seedKey(String value) {
        return value == null ? "" : value.trim();
    }

    private static String cypherString(String value) {
        if (value == null) {
            return "";
        }
        return value
                .replace("\\", "\\\\")
                .replace("'", "\\'")
                .replace("\r", "\\r")
                .replace("\n", "\\n");
    }

    private static String envOrDefault(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static int parsePositiveInt(String value, int defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private record NodeDepth(String key, int depth) {
    }

    private record Step(String previousKey, String relation) {
    }
}
