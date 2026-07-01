package com.lycurg.metavisionfor1c;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Minimal local web UI for the headless MetaVision analyzer.
 */
public class AnalysisWebServer {

    private static final Queue<String> LOG = new ArrayDeque<>();
    private static final Object LOCK = new Object();
    private static final String DEFAULT_OUTPUT_PATH = "/out/analysis.json";
    private static final int METHOD_SUMMARY_MAX_CHARS = 24000;
    private static final int METHOD_DEEP_ANALYSIS_MAX_CHARS = 80000;
    private static final String DEEP_ANALYSIS_OLLAMA_MODEL = "qwen3.6:27b";
    private static final String ALLOWED_ORIGIN = envOrDefault("METAVISION_ALLOWED_ORIGIN", "http://localhost:3000");
    private static final String CONFIGURED_API_TOKEN = envOrDefault("METAVISION_API_TOKEN", "");
    private static final boolean AUTH_DISABLED = "disabled".equalsIgnoreCase(CONFIGURED_API_TOKEN);
    private static final String API_TOKEN = AUTH_DISABLED
            ? ""
            : (CONFIGURED_API_TOKEN.isBlank() ? UUID.randomUUID().toString() : CONFIGURED_API_TOKEN);
    private static final boolean API_TOKEN_GENERATED = !AUTH_DISABLED && CONFIGURED_API_TOKEN.isBlank();
    private static final String ALLOWED_SOURCE_BASE = envOrDefault("METAVISION_ALLOWED_SOURCE_BASE", "/exports,/config");
    private static final String ALLOWED_OUTPUT_BASE = envOrDefault("METAVISION_ALLOWED_OUTPUT_BASE", "/out");
    private static final int REQUEST_BODY_MAX_BYTES = 1_048_576;
    private static final int METADATA_INIT_MAX_ATTEMPTS =
            parsePositiveInt(envOrDefault("METAVISION_METADATA_INIT_MAX_ATTEMPTS", "6"), 6);
    private static final int METADATA_INIT_RETRY_DELAY_MS =
            parsePositiveInt(envOrDefault("METAVISION_METADATA_INIT_RETRY_DELAY_MS", "2000"), 2000);
    private static final int FUNCTION_CALLS_MAX_EXPANDED_FUNCTIONS = 220;
    private static final int FUNCTION_CALLS_MAX_RESULT_ROWS = 4000;
    private static final String[] SUMMARY_KEYS = {
            "objects", "modules", "metadataFields", "metadataDependencies", "functions",
            "codeElements", "calls", "recursiveFunctions", "indexedFiles", "ftsFunctions",
            "formHandlers", "eventSubscriptions", "typedCalls"
    };
    private static final ExecutorService BACKGROUND_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "metavision-background");
        thread.setDaemon(true);
        return thread;
    });
    private static final AtomicBoolean running = new AtomicBoolean(false);
    private static volatile String lastStatus = "Готов к запуску";
    private static volatile String lastOutputPath;
    private static volatile JSONObject summaryCache;
    private static volatile long summaryCacheUpdatedAtMs;
    private static volatile boolean summaryRefreshInProgress;
    private static volatile String lastSourcePath;
    private static volatile JSONObject fileQueueStatus = new JSONObject();

    public static void main(String[] args) throws Exception {
        int port = parsePort(args);
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        ExecutorService executor = Executors.newFixedThreadPool(4);
        server.setExecutor(executor);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            BACKGROUND_EXECUTOR.shutdown();
            executor.shutdown();
        }, "metavision-shutdown"));

        createContext(server, "/", AnalysisWebServer::handleIndex);
        createContext(server, "/graph", AnalysisWebServer::handleGraphViewer);
        createContext(server, "/analyze", AnalysisWebServer::handleAnalyze);
        createContext(server, "/status", AnalysisWebServer::handleStatus);
        createContext(server, "/health", AnalysisWebServer::handleHealth);
        createContext(server, "/download", AnalysisWebServer::handleDownload);
        createContext(server, "/api/status", AnalysisWebServer::handleApiStatus);
        createContext(server, "/api/analyze", AnalysisWebServer::handleApiAnalyze);
        createContext(server, "/api/reprocess-object", AnalysisWebServer::handleApiReprocessObject);
        createContext(server, "/api/analysis", AnalysisWebServer::handleApiAnalysis);
        createContext(server, "/api/summary", AnalysisWebServer::handleApiSummary);
        createContext(server, "/api/object-types", AnalysisWebServer::handleApiObjectTypes);
        createContext(server, "/api/objects", AnalysisWebServer::handleApiObjects);
        createContext(server, "/api/modules", AnalysisWebServer::handleApiModules);
        createContext(server, "/api/metadata-fields", AnalysisWebServer::handleApiMetadataFields);
        createContext(server, "/api/field-usages", AnalysisWebServer::handleApiFieldUsages);
        createContext(server, "/api/metadata-dependencies", AnalysisWebServer::handleApiMetadataDependencies);
        createContext(server, "/api/functions", AnalysisWebServer::handleApiFunctions);
        createContext(server, "/api/function", AnalysisWebServer::handleApiFunction);
        createContext(server, "/api/function-calls", AnalysisWebServer::handleApiFunctionCalls);
        createContext(server, "/api/function-path", AnalysisWebServer::handleApiFunctionPath);
        createContext(server, "/api/graph/status", AnalysisWebServer::handleApiGraphStatus);
        createContext(server, "/api/graph/sync", AnalysisWebServer::handleApiGraphSync);
        createContext(server, "/api/graph/neighborhood", AnalysisWebServer::handleApiGraphNeighborhood);
        createContext(server, "/api/graph/path", AnalysisWebServer::handleApiGraphPath);
        createContext(server, "/api/search/fulltext", AnalysisWebServer::handleApiFullTextSearch);
        createContext(server, "/api/search/suggest", AnalysisWebServer::handleApiSearchSuggest);
        createContext(server, "/api/object-extensions", AnalysisWebServer::handleApiObjectExtensions);
        createContext(server, "/api/function-description", AnalysisWebServer::handleApiFunctionDescription);
        createContext(server, "/api/diagnostic/metadata-resolution", AnalysisWebServer::handleApiDiagnosticMetadataResolution);
        createContext(server, "/api/databases/scan", AnalysisWebServer::handleApiDatabasesScan);
        createContext(server, "/api/databases", AnalysisWebServer::handleApiDatabases);
        createContext(server, "/api/diagnostics", AnalysisWebServer::handleApiDiagnostics);
        createContext(server, "/api/diagnostics/sarif", AnalysisWebServer::handleApiDiagnosticsSarif);
        createContext(server, "/api/dataflow", AnalysisWebServer::handleApiDataflow);
        createContext(server, "/api/type-info", AnalysisWebServer::handleApiTypeInfo);
        createContext(server, "/api/callgraph-centrality", AnalysisWebServer::handleApiCallgraphCentrality);
        createContext(server, "/api/callgraph-events", AnalysisWebServer::handleApiCallgraphEvents);
        createContext(server, "/api/search/hybrid", AnalysisWebServer::handleApiHybridSearch);

        addLog("MetaVision Web started at http://localhost:" + port);
        if (AUTH_DISABLED) {
            addLog("API auth disabled explicitly by METAVISION_API_TOKEN=disabled");
        } else if (API_TOKEN_GENERATED) {
            addLog("Generated API token for this process: " + API_TOKEN);
        }
        server.start();
        executor.execute(AnalysisWebServer::ensureMetadataTables);
    }

    private static void createContext(HttpServer server, String path,
                                      com.sun.net.httpserver.HttpHandler handler) {
        server.createContext(path, exchange -> {
            addCorsHeaders(exchange);
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            Map<String, String> query = parseQuery(exchange);
            String requestedSlug = firstNonBlank(
                    query.get("database"),
                    exchange.getRequestHeaders().getFirst(DatabaseRegistry.databaseHeaderName()));
            try {
                if ("/api/databases".equals(path)) {
                    DatabaseRegistry.setCurrentSlug(DatabaseRegistry.getDefaultSlug());
                } else {
                    DatabaseRegistry.setCurrentSlug(DatabaseRegistry.resolveSlug(requestedSlug));
                }
                handler.handle(exchange);
            } catch (IllegalArgumentException e) {
                sendJson(exchange, 400, new JSONObject().put("error", e.getMessage()));
            } finally {
                DatabaseRegistry.clearCurrentSlug();
            }
        });
    }

    private static void handleHealth(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, "text/plain; charset=utf-8", "Method not allowed");
            return;
        }
        try (java.sql.Connection ignored = DBPathHelper.getConnection()) {
            sendJson(exchange, 200, new JSONObject()
                    .put("status", "ok")
                    .put("database", "ok"));
        } catch (SQLException e) {
            sendJson(exchange, 503, new JSONObject()
                    .put("status", "degraded")
                    .put("database", "error")
                    .put("error", e.getMessage()));
        }
    }

    private static void handleIndex(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, "text/plain; charset=utf-8", "Method not allowed");
            return;
        }

        String html = """
                <!doctype html>
                <html lang="ru">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1">
                  <title>MetaVision Analysis</title>
                  <style>
                    body { font-family: system-ui, sans-serif; margin: 32px; max-width: 980px; color: #1f2937; }
                    label { display: block; margin: 16px 0 6px; font-weight: 600; }
                    input[type=text], select { width: 100%; box-sizing: border-box; padding: 10px; border: 1px solid #cbd5e1; border-radius: 6px; }
                    button { margin-top: 18px; padding: 10px 16px; border: 0; border-radius: 6px; background: #2563eb; color: white; font-weight: 600; cursor: pointer; }
                    a { color: #2563eb; }
                    .panel { margin-top: 24px; padding: 16px; border: 1px solid #e5e7eb; border-radius: 8px; background: #f8fafc; }
                    code { background: #eef2ff; padding: 2px 5px; border-radius: 4px; }
                  </style>
                </head>
                <body>
                  <h1>MetaVision Analysis</h1>
                  <form method="post" action="/analyze">
                    <label>Папка выгрузки 1С</label>
                    <input type="text" name="source" value="/config">
                    <label>Файл результата JSON</label>
                    <input type="text" name="out" value="/out/analysis.json">
                    <label>Движок анализа</label>
                    <select name="engine">
                      <option value="java" selected>Java (совместимый)</option>
                      <option value="rust">Rust (быстрый)</option>
                    </select>
                    <label>API token</label>
                    <input type="text" name="token" value="">
                    <label><input type="checkbox" name="analyzeCode" checked> анализировать BSL-код</label>
                    <label><input type="checkbox" name="includeCode"> включить тексты функций в JSON</label>
                    <label><input type="checkbox" name="noReset"> не очищать БД перед анализом</label>
                    <button type="submit">Запустить анализ</button>
                  </form>
                  <div class="panel">
                    <p>Для Docker обычно монтируют конфигурацию в <code>/config</code>, а результат в <code>/out</code>.</p>
                    <p><a href="/status">Статус анализа</a></p>
                    <p><a href="/graph">Граф FalkorDB</a> — откройте из дерева MetaVision или найдите объект по имени.</p>
                  </div>
                </body>
                </html>
                """;
        send(exchange, 200, "text/html; charset=utf-8", html);
    }

    private static void handleGraphViewer(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, "text/plain; charset=utf-8", "Method not allowed");
            return;
        }

        String html = """
                <!doctype html>
                <html lang="ru">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1">
                  <title>MetaVision Graph</title>
                  <style>
                    :root {
                      color-scheme: light;
                      --bg: #f7f8fb;
                      --panel: #ffffff;
                      --ink: #172033;
                      --muted: #667085;
                      --line: #c8d0dd;
                      --accent: #2563eb;
                      --object: #1f77b4;
                      --function: #7c3aed;
                      --field: #0f9f7a;
                      --form: #d97706;
                      --subscription: #dc2626;
                    }
                    * { box-sizing: border-box; }
                    body {
                      margin: 0;
                      height: 100vh;
                      display: grid;
                      grid-template-rows: auto 1fr;
                      background: var(--bg);
                      color: var(--ink);
                      font-family: system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif;
                    }
                    header {
                      display: grid;
                      grid-template-columns: 1fr auto;
                      gap: 16px;
                      align-items: end;
                      padding: 14px 18px;
                      border-bottom: 1px solid #e3e8f0;
                      background: var(--panel);
                    }
                    h1 {
                      margin: 0;
                      font-size: 18px;
                      font-weight: 750;
                      letter-spacing: 0;
                    }
                    .status {
                      margin-top: 4px;
                      color: var(--muted);
                      font-size: 12px;
                    }
                    form {
                      display: flex;
                      flex-wrap: wrap;
                      gap: 8px;
                      justify-content: flex-end;
                      align-items: end;
                    }
                    label {
                      display: grid;
                      gap: 3px;
                      color: var(--muted);
                      font-size: 11px;
                      font-weight: 650;
                      text-transform: uppercase;
                    }
                    input, select, button {
                      height: 34px;
                      border-radius: 6px;
                      font: inherit;
                      font-size: 13px;
                    }
                    input, select {
                      min-width: 92px;
                      padding: 0 10px;
                      border: 1px solid #cfd7e3;
                      background: #fff;
                      color: var(--ink);
                    }
                    button {
                      padding: 0 14px;
                      border: 0;
                      background: var(--accent);
                      color: #fff;
                      font-weight: 720;
                      cursor: pointer;
                    }
                    main {
                      position: relative;
                      min-height: 0;
                      overflow: hidden;
                    }
                    svg {
                      width: 100%;
                      height: 100%;
                      display: block;
                      background:
                        linear-gradient(#edf1f7 1px, transparent 1px),
                        linear-gradient(90deg, #edf1f7 1px, transparent 1px);
                      background-size: 32px 32px;
                    }
                    .edge {
                      stroke: var(--line);
                      stroke-width: 1.5;
                      opacity: .76;
                    }
                    .edge-label {
                      fill: #475467;
                      font-size: 10px;
                      paint-order: stroke;
                      stroke: #fff;
                      stroke-width: 4px;
                      stroke-linejoin: round;
                    }
                    .node circle {
                      stroke: #fff;
                      stroke-width: 2.5;
                      filter: drop-shadow(0 3px 8px rgb(15 23 42 / .16));
                    }
                    .node text {
                      fill: #101828;
                      font-size: 11px;
                      font-weight: 700;
                      paint-order: stroke;
                      stroke: #fff;
                      stroke-width: 4px;
                      stroke-linejoin: round;
                    }
                    .kind-object circle { fill: var(--object); }
                    .kind-function circle { fill: var(--function); }
                    .kind-field circle, .kind-metadataField circle { fill: var(--field); }
                    .kind-form circle { fill: var(--form); }
                    .kind-eventSubscription circle { fill: var(--subscription); }
                    .kind-unknown circle { fill: #64748b; }
                    .empty {
                      position: absolute;
                      inset: 0;
                      display: grid;
                      place-items: center;
                      color: var(--muted);
                      font-size: 14px;
                      text-align: center;
                      padding: 24px;
                    }
                    @media (max-width: 760px) {
                      body { height: auto; min-height: 100vh; }
                      header { grid-template-columns: 1fr; }
                      form { justify-content: stretch; }
                      label, button { flex: 1 1 130px; }
                      main { min-height: 70vh; }
                    }
                    .search-field {
                      position: relative;
                      min-width: min(420px, 100%);
                    }
                    .search-field input[name="search"] {
                      min-width: min(420px, 100%);
                    }
                    .suggestions {
                      position: absolute;
                      top: calc(100% + 4px);
                      left: 0;
                      right: 0;
                      z-index: 20;
                      max-height: 280px;
                      overflow: auto;
                      border: 1px solid #cfd7e3;
                      border-radius: 8px;
                      background: #fff;
                      box-shadow: 0 10px 30px rgb(15 23 42 / 12%);
                    }
                    .suggestions button {
                      display: block;
                      width: 100%;
                      height: auto;
                      min-height: 36px;
                      padding: 8px 10px;
                      border: 0;
                      border-bottom: 1px solid #eef2f7;
                      border-radius: 0;
                      background: #fff;
                      color: var(--ink);
                      text-align: left;
                      font-weight: 500;
                      cursor: pointer;
                    }
                    .suggestions button:hover,
                    .suggestions button:focus-visible {
                      background: #eff6ff;
                      outline: none;
                    }
                    .hint {
                      margin-top: 4px;
                      color: var(--muted);
                      font-size: 11px;
                      font-weight: 500;
                      text-transform: none;
                    }
                  </style>
                </head>
                <body>
                  <header>
                    <div>
                      <h1>MetaVision Graph</h1>
                      <div class="status" id="status">Загрузка...</div>
                    </div>
                    <form id="controls">
                      <label class="search-field">Объект
                        <input name="search" id="objectSearch" autocomplete="off" placeholder="Начните вводить имя, напр. Контрагенты">
                        <input type="hidden" name="objectId" id="objectId">
                        <div class="suggestions" id="suggestions" hidden></div>
                        <span class="hint">Поиск по имени и полному имени. Можно открыть из дерева MetaVision.</span>
                      </label>
                      <label>Режим
                        <select name="mode">
                          <option value="full" selected>Все связи</option>
                          <option value="objects">Только объекты (DEPENDS_ON)</option>
                        </select>
                      </label>
                      <label>Depth <input name="depth" inputmode="numeric" value="2"></label>
                      <label>Limit <input name="limit" inputmode="numeric" value="1000"></label>
                      <button type="submit">Показать</button>
                    </form>
                  </header>
                  <main>
                    <svg id="graph" aria-label="Граф FalkorDB"></svg>
                    <div class="empty" id="empty" hidden></div>
                  </main>
                  <script>
                    const svg = document.getElementById("graph");
                    const empty = document.getElementById("empty");
                    const status = document.getElementById("status");
                    const controls = document.getElementById("controls");
                    const objectSearch = document.getElementById("objectSearch");
                    const objectIdInput = document.getElementById("objectId");
                    const suggestions = document.getElementById("suggestions");
                    let searchTimer = null;

                    function paramsFromLocation() {
                      return new URLSearchParams(location.search);
                    }

                    function hasSeed(params) {
                      return params.get("objectId") || params.get("key") || params.get("fullName")
                        || (params.get("type") && params.get("id"));
                    }

                    function syncControls(params) {
                      for (const element of controls.elements) {
                        if (element.name && element.name !== "search" && params.has(element.name)) {
                          element.value = params.get(element.name);
                        }
                      }
                      if (params.get("objectId")) objectIdInput.value = params.get("objectId");
                    }

                    async function hydrateSearchLabel(params) {
                      const objectId = params.get("objectId");
                      if (!objectId) return;
                      try {
                        const response = await fetch("/api/objects?search=&limit=1&offset=0", { cache: "no-store" });
                      } catch (_) {}
                      try {
                        const response = await fetch("/api/objects?limit=5000", { cache: "no-store" });
                        if (!response.ok) return;
                        const data = await response.json();
                        const match = (data.items || []).find((item) => String(item.id) === String(objectId));
                        if (match) objectSearch.value = match.full_name || match.object_name || "";
                      } catch (_) {}
                    }

                    function buildParamsFromControls() {
                      const params = new URLSearchParams();
                      const objectId = objectIdInput.value.trim();
                      if (objectId) params.set("objectId", objectId);
                      params.set("mode", controls.elements.mode.value || "full");
                      params.set("depth", controls.elements.depth.value || "2");
                      params.set("limit", controls.elements.limit.value || "1000");
                      return params;
                    }

                    function keyToParams(key, node) {
                      const separator = String(key || "").indexOf(":");
                      if (separator <= 0) return null;
                      const kind = key.slice(0, separator);
                      const id = key.slice(separator + 1);
                      if (!id) return null;
                      const params = new URLSearchParams({
                        mode: controls.elements.mode.value || "full",
                        depth: controls.elements.depth.value || "2",
                        limit: controls.elements.limit.value || "1000",
                      });
                      if (kind === "object") {
                        params.set("objectId", id);
                      } else {
                        params.set("type", kind);
                        params.set("id", id);
                      }
                      return params;
                    }

                    function showSuggestions(items) {
                      suggestions.replaceChildren();
                      if (!items.length) {
                        suggestions.hidden = true;
                        return;
                      }
                      for (const item of items) {
                        const button = document.createElement("button");
                        button.type = "button";
                        button.textContent = item.full_name || item.object_name;
                        button.addEventListener("click", () => {
                          objectIdInput.value = String(item.id);
                          objectSearch.value = item.full_name || item.object_name || "";
                          suggestions.hidden = true;
                          const params = buildParamsFromControls();
                          history.pushState(null, "", "/graph?" + params.toString());
                          load();
                        });
                        suggestions.append(button);
                      }
                      suggestions.hidden = false;
                    }

                    async function searchObjects(query) {
                      const q = query.trim();
                      if (q.length < 2) {
                        suggestions.hidden = true;
                        return;
                      }
                      const response = await fetch("/api/objects?search=" + encodeURIComponent(q) + "&limit=20", { cache: "no-store" });
                      if (!response.ok) return;
                      const data = await response.json();
                      showSuggestions(data.items || []);
                    }

                    objectSearch.addEventListener("input", () => {
                      objectIdInput.value = "";
                      clearTimeout(searchTimer);
                      searchTimer = setTimeout(() => searchObjects(objectSearch.value), 250);
                    });

                    document.addEventListener("click", (event) => {
                      if (!controls.contains(event.target)) suggestions.hidden = true;
                    });

                    function shortLabel(value) {
                      const text = String(value || "");
                      return text.length > 34 ? text.slice(0, 16) + "..." + text.slice(-14) : text;
                    }

                    function nodeClass(kind) {
                      return "node kind-" + String(kind || "unknown").replace(/[^a-zA-Z0-9_-]/g, "");
                    }

                    function render(data) {
                      svg.replaceChildren();
                      empty.hidden = true;
                      const nodes = (data.nodes || []).map((node) => ({ ...node }));
                      const edges = (data.edges || []).filter((edge) => edge.source && edge.target);
                      const modeLabel = data.mode === "objects" ? "только объекты" : "все связи";
                      const seedLabel = data.seedLabel || data.seed || "";
                      status.textContent = `${nodes.length} вершин, ${edges.length} ребер, ${modeLabel}, ${seedLabel}. Клик по узлу — перейти.`;
                      if (nodes.length === 0) {
                        empty.textContent = "Связи не найдены. Попробуйте режим «Все связи» или выполните POST /api/graph/sync.";
                        empty.hidden = false;
                        return;
                      }

                      const width = svg.clientWidth || 1200;
                      const height = svg.clientHeight || 760;
                      svg.setAttribute("viewBox", `0 0 ${width} ${height}`);
                      const byKey = new Map(nodes.map((node) => [node.key, node]));
                      const seed = byKey.get(data.seed) || nodes[0];
                      const centerX = width / 2;
                      const centerY = height / 2;
                      const radius = Math.max(120, Math.min(width, height) * 0.36);
                      nodes.forEach((node, index) => {
                        const angle = (Math.PI * 2 * index) / Math.max(1, nodes.length - 1);
                        node.x = node === seed ? centerX : centerX + Math.cos(angle) * radius * (0.72 + (index % 4) * 0.08);
                        node.y = node === seed ? centerY : centerY + Math.sin(angle) * radius * (0.72 + (index % 3) * 0.1);
                        node.vx = 0;
                        node.vy = 0;
                      });

                      const edgeLayer = document.createElementNS("http://www.w3.org/2000/svg", "g");
                      const nodeLayer = document.createElementNS("http://www.w3.org/2000/svg", "g");
                      svg.append(edgeLayer, nodeLayer);

                      const edgeEls = edges.map((edge) => {
                        const line = document.createElementNS("http://www.w3.org/2000/svg", "line");
                        line.setAttribute("class", "edge");
                        const title = document.createElementNS("http://www.w3.org/2000/svg", "title");
                        title.textContent = edge.type || "RELATED";
                        line.append(title);
                        edgeLayer.append(line);

                        const label = document.createElementNS("http://www.w3.org/2000/svg", "text");
                        label.setAttribute("class", "edge-label");
                        label.textContent = edge.type || "";
                        edgeLayer.append(label);
                        return { edge, line, label };
                      });

                      const nodeEls = nodes.map((node) => {
                        const group = document.createElementNS("http://www.w3.org/2000/svg", "g");
                        group.setAttribute("class", nodeClass(node.kind));
                        const title = document.createElementNS("http://www.w3.org/2000/svg", "title");
                        title.textContent = `${node.key}\\n${node.fullName || node.name || ""}`;
                        const circle = document.createElementNS("http://www.w3.org/2000/svg", "circle");
                        circle.setAttribute("r", node === seed ? "13" : "9");
                        const text = document.createElementNS("http://www.w3.org/2000/svg", "text");
                        text.setAttribute("x", "13");
                        text.setAttribute("y", "4");
                        text.textContent = shortLabel(node.name || node.fullName || node.key);
                        group.style.cursor = "pointer";
                        group.addEventListener("click", () => {
                          const next = keyToParams(node.key, node);
                          if (!next) return;
                          history.pushState(null, "", "/graph?" + next.toString());
                          syncControls(next);
                          if (next.get("objectId")) objectIdInput.value = next.get("objectId");
                          load();
                        });
                        group.append(title, circle, text);
                        nodeLayer.append(group);
                        return { node, group };
                      });

                      for (let tick = 0; tick < 180; tick++) {
                        for (let i = 0; i < nodes.length; i++) {
                          for (let j = i + 1; j < nodes.length; j++) {
                            const a = nodes[i];
                            const b = nodes[j];
                            let dx = b.x - a.x;
                            let dy = b.y - a.y;
                            let d2 = Math.max(90, dx * dx + dy * dy);
                            let force = 900 / d2;
                            a.vx -= dx * force;
                            a.vy -= dy * force;
                            b.vx += dx * force;
                            b.vy += dy * force;
                          }
                        }
                        for (const edge of edges) {
                          const a = byKey.get(edge.source);
                          const b = byKey.get(edge.target);
                          if (!a || !b) continue;
                          const dx = b.x - a.x;
                          const dy = b.y - a.y;
                          const dist = Math.max(1, Math.hypot(dx, dy));
                          const force = (dist - 145) * 0.004;
                          a.vx += dx * force;
                          a.vy += dy * force;
                          b.vx -= dx * force;
                          b.vy -= dy * force;
                        }
                        for (const node of nodes) {
                          if (node === seed) {
                            node.x += (centerX - node.x) * 0.18;
                            node.y += (centerY - node.y) * 0.18;
                          } else {
                            node.vx += (centerX - node.x) * 0.0009;
                            node.vy += (centerY - node.y) * 0.0009;
                            node.x = Math.max(30, Math.min(width - 180, node.x + node.vx));
                            node.y = Math.max(26, Math.min(height - 30, node.y + node.vy));
                            node.vx *= 0.82;
                            node.vy *= 0.82;
                          }
                        }
                      }

                      edgeEls.forEach(({ edge, line, label }) => {
                        const a = byKey.get(edge.source);
                        const b = byKey.get(edge.target);
                        if (!a || !b) return;
                        line.setAttribute("x1", a.x);
                        line.setAttribute("y1", a.y);
                        line.setAttribute("x2", b.x);
                        line.setAttribute("y2", b.y);
                        label.setAttribute("x", (a.x + b.x) / 2);
                        label.setAttribute("y", (a.y + b.y) / 2 - 4);
                      });
                      nodeEls.forEach(({ node, group }) => {
                        group.setAttribute("transform", `translate(${node.x}, ${node.y})`);
                      });
                    }

                    async function load() {
                      const params = paramsFromLocation();
                      syncControls(params);
                      if (!hasSeed(params)) {
                        svg.replaceChildren();
                        empty.textContent = "Найдите объект по имени в поле поиска или откройте граф из дерева MetaVision.";
                        empty.hidden = false;
                        status.textContent = "Объект не выбран";
                        return;
                      }
                      await hydrateSearchLabel(params);
                      history.replaceState(null, "", "/graph?" + params.toString());
                      status.textContent = "Загрузка...";
                      try {
                        const response = await fetch("/api/graph/neighborhood?" + params.toString(), { cache: "no-store" });
                        const payload = await response.json();
                        if (!response.ok) throw new Error(payload.error || `HTTP ${response.status}`);
                        render(payload);
                      } catch (error) {
                        svg.replaceChildren();
                        empty.textContent = "Не удалось загрузить граф: " + error.message;
                        empty.hidden = false;
                        status.textContent = "Ошибка";
                      }
                    }

                    controls.addEventListener("submit", (event) => {
                      event.preventDefault();
                      const params = buildParamsFromControls();
                      if (!params.get("objectId")) {
                        status.textContent = "Выберите объект из подсказок поиска";
                        return;
                      }
                      history.pushState(null, "", "/graph?" + params.toString());
                      load();
                    });
                    addEventListener("resize", () => load());
                    load();
                  </script>
                </body>
                </html>
                """;
        send(exchange, 200, "text/html; charset=utf-8", html);
    }

    private static void handleAnalyze(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            send(exchange, 405, "text/plain; charset=utf-8", "Method not allowed");
            return;
        }
        Map<String, String> form = parseForm(exchange);
        if (!authorizeProvidedToken(form.get("token"))) {
            send(exchange, 401, "text/plain; charset=utf-8", "Unauthorized");
            return;
        }

        File sourceDir;
        File outFile;
        try {
            sourceDir = validateSourceDirectory(firstNonBlank(form.get("source"), defaultSourceForCurrentSlug()));
            outFile = validateOutputFile(form.getOrDefault("out", DEFAULT_OUTPUT_PATH));
        } catch (IllegalArgumentException e) {
            send(exchange, 400, "text/plain; charset=utf-8", e.getMessage());
            return;
        }

        if (!running.compareAndSet(false, true)) {
            sendJson(exchange, 409, new JSONObject()
                    .put("running", true)
                    .put("status", lastStatus)
                    .put("error", "Анализ уже выполняется"));
            return;
        }

        String source = sourceDir.getAbsolutePath();
        String out = outFile.getAbsolutePath();
        boolean includeCode = form.containsKey("includeCode");
        boolean analyzeCode = form.containsKey("analyzeCode");
        boolean reset = !form.containsKey("noReset");
        EngineType engine;
        try {
            engine = EngineType.fromString(form.getOrDefault("engine", "java"));
        } catch (IllegalArgumentException e) {
            running.set(false);
            send(exchange, 400, "text/plain; charset=utf-8", e.getMessage());
            return;
        }

        lastStatus = "Анализ запущен";
        lastOutputPath = out;
        lastSourcePath = source;
        summaryCache = null;
        summaryCacheUpdatedAtMs = 0;
        fileQueueStatus = new JSONObject();
        clearLog();
        addLog("Start: " + Instant.now());
        addLog("Source: " + source);
        addLog("Output: " + out);
        addLog("Engine: " + engine.cliName());

        String databaseSlug = DatabaseRegistry.getCurrentSlugOrDefault();
        addLog("Database: " + databaseSlug);
        BACKGROUND_EXECUTOR.submit(() -> runAnalysis(source, out, includeCode, reset, analyzeCode, engine, databaseSlug));
        redirect(exchange, "/status");
    }

    private static void handleApiAnalyze(HttpExchange exchange) throws IOException {
        if (!authorizeDestructiveRequest(exchange)) {
            sendJson(exchange, 401, new JSONObject().put("error", "Unauthorized"));
            return;
        }
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        JSONObject request = readJsonRequest(exchange);
        File sourceDir;
        File outFile;
        try {
            sourceDir = validateSourceDirectory(request.optString("source", defaultSourceForCurrentSlug()));
            outFile = validateOutputFile(request.optString("out", DEFAULT_OUTPUT_PATH));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, new JSONObject().put("error", e.getMessage()));
            return;
        }
        String source = sourceDir.getAbsolutePath();
        String out = outFile.getAbsolutePath();
        boolean includeCode = request.optBoolean("includeCode", false);
        boolean reset = request.optBoolean("reset", true);
        boolean analyzeCode = request.optBoolean("analyzeCode", true);
        EngineType engine;
        try {
            engine = EngineType.fromString(request.optString("engine", "java"));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, new JSONObject().put("error", e.getMessage()));
            return;
        }
        if (!running.compareAndSet(false, true)) {
            sendJson(exchange, 409, new JSONObject()
                    .put("running", true)
                    .put("status", lastStatus));
            return;
        }

        lastStatus = "Анализ запущен";
        lastOutputPath = out;
        lastSourcePath = source;
        summaryCache = null;
        summaryCacheUpdatedAtMs = 0;
        fileQueueStatus = new JSONObject();
        clearLog();
        addLog("Start: " + Instant.now());
        addLog("Source: " + source);
        addLog("Output: " + out);
        addLog("Engine: " + engine.cliName());

        String databaseSlug = DatabaseRegistry.getCurrentSlugOrDefault();
        addLog("Database: " + databaseSlug);
        BACKGROUND_EXECUTOR.submit(() -> runAnalysis(source, out, includeCode, reset, analyzeCode, engine, databaseSlug));
        sendJson(exchange, 202, new JSONObject()
                .put("running", true)
                .put("status", lastStatus)
                .put("outputPath", out)
                .put("engine", engine.cliName())
                .put("database", databaseSlug));
    }

    private static void handleApiReprocessObject(HttpExchange exchange) throws IOException {
        if (!authorizeDestructiveRequest(exchange)) {
            sendJson(exchange, 401, new JSONObject().put("error", "Unauthorized"));
            return;
        }
        boolean isPost = "POST".equalsIgnoreCase(exchange.getRequestMethod());
        boolean isGet = "GET".equalsIgnoreCase(exchange.getRequestMethod());
        if (!isPost && !isGet) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        if (running.get()) {
            sendJson(exchange, 409, new JSONObject()
                    .put("running", true)
                    .put("status", lastStatus)
                    .put("error", "Анализ уже выполняется"));
            return;
        }

        JSONObject request = isPost ? readJsonRequest(exchange) : new JSONObject(parseQuery(exchange));
        int objectId = parseOptionalInt(request.opt("objectId"), 0);
        if (objectId <= 0) {
            sendJson(exchange, 400, new JSONObject().put("error", "objectId is required"));
            return;
        }

        File sourceDir;
        try {
            sourceDir = validateSourceDirectory(request.optString("source", defaultSourceForCurrentSlug()));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, new JSONObject().put("error", e.getMessage()));
            return;
        }
        String source = sourceDir.getAbsolutePath();
        boolean analyzeCode = parseOptionalBoolean(request.opt("analyzeCode"), true);
        String databaseSlug = DatabaseRegistry.getCurrentSlugOrDefault();
        try {
            JSONObject result = reprocessObjectFromFiles(objectId, source, analyzeCode, databaseSlug);
            sendJson(exchange, 200, result);
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, new JSONObject().put("error", e.getMessage()));
        } catch (Exception e) {
            addLog("❌ Повторная обработка объекта: " + e.getMessage());
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static JSONObject reprocessObjectFromFiles(int objectId, String source, boolean analyzeCode, String databaseSlug)
            throws Exception {
        File sourceDir = validateSourceDirectory(source);

        JSONObject object = findMetadataObject(objectId);
        String objectFullName = object.getString("full_name");

        fileQueueStatus = new JSONObject();
        addLog("🔄 Rust: повторная обработка объекта: " + objectFullName);
        RustAnalysisEngine.runParser(
                sourceDir.getAbsolutePath(),
                objectFullName,
                DatabaseRegistry.entry(databaseSlug).parserDbUrl(),
                analyzeCode,
                AnalysisWebServer::addLog,
                progress -> addLog(String.format("reprocess.progress=%.2f", progress)));

        summaryCache = null;
        summaryCacheUpdatedAtMs = 0;
        lastSourcePath = source;
        addLog("✅ Объект перечитан: " + objectFullName);
        triggerSummaryRefresh();

        JSONArray modules = queryRows("""
                SELECT id, object_id, object_full_name, module_type, module_name, file_path,
                       %s AS owner_name,
                       %s AS title, created_at
                FROM metadata_modules
                WHERE object_id = ?
                ORDER BY CASE module_type
                    WHEN 'Object' THEN 10 WHEN 'Manager' THEN 20 WHEN 'Module' THEN 30
                    WHEN 'RecordSet' THEN 40 WHEN 'Form' THEN 50 WHEN 'Command' THEN 60 ELSE 90 END,
                    module_name
                LIMIT 5000 OFFSET 0
                """.formatted(moduleOwnerExpression("metadata_modules"), moduleTitleExpression("metadata_modules")), objectId);

        return new JSONObject()
                .put("object", object)
                .put("modules", modules)
                .put("metadataFields", queryRows("""
                        SELECT id, object_id, object_full_name, container_path, field_kind, field_name,
                               full_path, type_name, target_full_name, target_object_id
                        FROM metadata_fields
                        WHERE object_id = ?
                        ORDER BY CASE field_kind
                            WHEN 'Реквизит' THEN 10 WHEN 'ТабличнаяЧасть' THEN 20
                            WHEN 'Измерение' THEN 30 WHEN 'Ресурс' THEN 40 ELSE 90 END,
                            full_path, type_name
                        LIMIT 5000 OFFSET 0
                        """, objectId))
                .put("metadataDependencies", queryRows("""
                        SELECT id, source_object_id, source_full_name, target_object_id, target_full_name,
                               relation_kind, source_path, type_name, 1 AS depth, 'outgoing' AS traversal_direction,
                               ? AS root_object_id
                        FROM metadata_dependencies
                        WHERE source_object_id = ?
                        ORDER BY source_full_name, source_path, target_full_name
                        LIMIT 5000 OFFSET 0
                        """, objectId, objectId))
                .put("analyzedModules", modules.length());
    }

    private static JSONObject findMetadataObject(int objectId) throws SQLException {
        JSONArray rows = queryRows("""
                SELECT id, object_type, object_name, full_name, config_version, created_at
                FROM metadata_objects
                WHERE id = ?
                LIMIT 1
                """, objectId);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("Объект метаданных не найден: " + objectId);
        }
        return rows.getJSONObject(0);
    }

    private static void runAnalysis(String source, String out, boolean includeCode, boolean reset,
                                    boolean analyzeCode, EngineType engineType, String databaseSlug) {
        DatabaseRegistry.setCurrentSlug(databaseSlug);
        try {
            File sourceDir = validateSourceDirectory(source);
            File outputFile = validateOutputFile(out);

            if (reset) {
                addLog("Reset database");
                AnalysisExportCli.resetDatabaseFiles();
            } else {
                addLog("Resume mode: existing database and completed checkpoints will be reused");
            }

            AnalysisEngine engine = EngineFactory.create(engineType, sourceDir.getAbsolutePath());
            engine.setMessageConsumer(AnalysisWebServer::addLog);
            engine.setProgressCallback(progress -> addLog(String.format("progress=%.2f", progress)));
            engine.setAnalyzeCode(analyzeCode);
            engine.loadAllData();

            JSONObject export = AnalysisExportCli.exportAnalysis(sourceDir, includeCode);
            AnalysisExportCli.writeJson(outputFile, export);

            lastStatus = "Готово: " + outputFile.getAbsolutePath();
            addLog(lastStatus);
            triggerSummaryRefresh();
        } catch (Exception e) {
            lastStatus = "Ошибка: " + e.getMessage();
            addLog(lastStatus);
            e.printStackTrace();
        } finally {
            running.set(false);
            DatabaseRegistry.clearCurrentSlug();
        }
    }

    private static void handleStatus(HttpExchange exchange) throws IOException {
        File output = resolveOutputFile();
        String download = output != null
                ? "<p><a href=\"/download\">Скачать analysis.json</a></p>"
                : "";
        String html = """
                <!doctype html>
                <html lang="ru">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1">
                  <meta http-equiv="refresh" content="3">
                  <title>MetaVision Status</title>
                  <style>
                    body { font-family: system-ui, sans-serif; margin: 32px; max-width: 1100px; color: #1f2937; }
                    pre { white-space: pre-wrap; background: #111827; color: #e5e7eb; padding: 16px; border-radius: 8px; overflow: auto; }
                    a { color: #2563eb; }
                  </style>
                </head>
                <body>
                  <h1>Статус</h1>
                  <p>%s</p>
                  %s
                  <p><a href="/">Новый запуск</a></p>
                  <pre>%s</pre>
                </body>
                </html>
                """.formatted(escapeHtml(lastStatus), download, escapeHtml(currentLog()));
        send(exchange, 200, "text/html; charset=utf-8", html);
    }

    private static void handleApiStatus(HttpExchange exchange) throws IOException {
        File output = resolveOutputFile();
        JSONObject response = new JSONObject()
                .put("running", running.get())
                .put("status", lastStatus)
                .put("outputPath", output == null ? JSONObject.NULL : output.getPath())
                .put("hasOutput", output != null)
                .put("fileQueue", fileQueueStatus)
                .put("log", currentLog())
                .put("authRequired", !AUTH_DISABLED);
        if (!AUTH_DISABLED && API_TOKEN_GENERATED) {
            response.put("apiToken", API_TOKEN);
        }
        sendJson(exchange, 200, response);
    }

    private static void handleApiAnalysis(HttpExchange exchange) throws IOException {
        File output = resolveOutputFile();
        if (output == null) {
            sendJson(exchange, 404, new JSONObject().put("error", "No output file"));
            return;
        }
        String body = Files.readString(output.toPath(), StandardCharsets.UTF_8);
        send(exchange, 200, "application/json; charset=utf-8", body);
    }

    private static void handleApiSummary(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        boolean refresh = parseOptionalBoolean(query.get("refresh"), false);
        JSONObject cached = summaryCache;
        long ageMs = cached == null ? Long.MAX_VALUE : System.currentTimeMillis() - summaryCacheUpdatedAtMs;
        if (!refresh && cached != null) {
            sendJson(exchange, 200, new JSONObject(cached.toString())
                    .put("_cached", true)
                    .put("_cacheAgeMs", ageMs));
            return;
        }

        if (!refresh) {
            try {
                JSONObject persisted = readPersistedSummary();
                if (persisted != null) {
                    summaryCache = persisted;
                    summaryCacheUpdatedAtMs = System.currentTimeMillis();
                    sendJson(exchange, 200, new JSONObject(persisted.toString())
                            .put("_cached", true)
                            .put("_materialized", true)
                            .put("_cacheAgeMs", 0));
                    return;
                }
            } catch (Exception e) {
                addLog("⚠️ Summary snapshot read failed: " + errorMessage(e));
            }
        }

        triggerSummaryRefresh();
        if (cached != null) {
            sendJson(exchange, 200, new JSONObject(cached.toString())
                    .put("_cached", true)
                    .put("_stale", true)
                    .put("_cacheAgeMs", ageMs));
            return;
        }
        sendJson(exchange, 202, new JSONObject()
                .put("status", "summary_building")
                .put("_cached", false));
    }

    private static void handleApiObjectTypes(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        String sql = """
                SELECT object_type, COUNT(*) AS count
                FROM metadata_objects
                GROUP BY object_type
                ORDER BY object_type
                """;
        try {
            sendJson(exchange, 200, new JSONObject().put("items", queryRows(sql)));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiObjects(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        String search = query.getOrDefault("search", "").trim();
        String objectType = query.getOrDefault("type", "").trim();
        int limit = Math.min(parsePositiveInt(query.get("limit"), 1000), 5000);
        int offset = Math.max(0, parsePositiveInt(query.get("offset"), 0));
        boolean keyset = parseOptionalBoolean(query.get("keyset"), false);
        int afterId = Math.max(0, parsePositiveInt(query.get("afterId"), 0));
        List<String> conditions = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        if (!objectType.isEmpty()) {
            conditions.add("object_type = ?");
            params.add(objectType);
        }
        if (!search.isEmpty()) {
            conditions.add("(object_name || ' ' || full_name || ' ' || object_type) ILIKE ?");
            params.add("%" + search + "%");
        }
        if (keyset && afterId > 0) {
            conditions.add("id > ?");
            params.add(afterId);
        }
        String where = conditions.isEmpty() ? "" : "WHERE " + String.join(" AND ", conditions) + " ";
        String sql = "SELECT id, object_type, object_name, full_name, config_version, created_at "
                + "FROM metadata_objects " + where
                + (keyset ? "ORDER BY id LIMIT ?" : "ORDER BY object_type, object_name LIMIT ? OFFSET ?");
        try {
            List<Object> rowParams = new ArrayList<>(params);
            rowParams.add(limit + 1);
            if (!keyset) {
                rowParams.add(offset);
            }
            org.json.JSONArray rows = queryRows(sql, rowParams.toArray());
            sendJson(exchange, 200, keyset
                    ? keysetItemsResponse(rows, limit, afterId)
                    : pagedItemsResponse(rows, limit, offset));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiModules(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        String objectId = query.get("objectId");
        if (objectId == null || objectId.isBlank()) {
            sendJson(exchange, 400, new JSONObject().put("error", "objectId is required"));
            return;
        }
        int limit = parsePageLimit(query, 1000, 5000);
        int offset = parsePageOffset(query);
        boolean keyset = parseOptionalBoolean(query.get("keyset"), false);
        int afterId = Math.max(0, parsePositiveInt(query.get("afterId"), 0));
        String sql = "SELECT id, object_id, object_full_name, module_type, module_name, file_path, "
                + moduleOwnerExpression("metadata_modules") + " AS owner_name, "
                + moduleTitleExpression("metadata_modules") + " AS title, created_at "
                + "FROM metadata_modules WHERE object_id = ? "
                + (keyset && afterId > 0 ? "AND id > ? " : "")
                + (keyset ? "ORDER BY id "
                : "ORDER BY CASE module_type "
                + "WHEN 'Object' THEN 10 WHEN 'Manager' THEN 20 WHEN 'Module' THEN 30 "
                + "WHEN 'RecordSet' THEN 40 WHEN 'Form' THEN 50 WHEN 'Command' THEN 60 ELSE 90 END, "
                + "module_name ")
                + (keyset ? "LIMIT ?" : "LIMIT ? OFFSET ?");
        try {
            org.json.JSONArray rows = keyset && afterId > 0
                    ? queryRows(sql, Integer.parseInt(objectId), afterId, limit + 1)
                    : keyset
                    ? queryRows(sql, Integer.parseInt(objectId), limit + 1)
                    : queryRows(sql, Integer.parseInt(objectId), limit + 1, offset);
            sendJson(exchange, 200, keyset
                    ? keysetItemsResponse(rows, limit, afterId)
                    : pagedItemsResponse(rows, limit, offset));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiMetadataFields(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        String objectId = query.get("objectId");
        if (objectId == null || objectId.isBlank()) {
            sendJson(exchange, 400, new JSONObject().put("error", "objectId is required"));
            return;
        }
        int limit = parsePageLimit(query, 1000, 5000);
        int offset = parsePageOffset(query);
        boolean keyset = parseOptionalBoolean(query.get("keyset"), false);
        int afterId = Math.max(0, parsePositiveInt(query.get("afterId"), 0));
        String sql = "SELECT id, object_id, object_full_name, container_path, field_kind, field_name, "
                + "full_path, type_name, target_full_name, target_object_id "
                + "FROM metadata_fields WHERE object_id = ? "
                + (keyset && afterId > 0 ? "AND id > ? " : "")
                + (keyset ? "ORDER BY id "
                : "ORDER BY CASE field_kind "
                + "WHEN 'Реквизит' THEN 10 WHEN 'ТабличнаяЧасть' THEN 20 "
                + "WHEN 'Измерение' THEN 30 WHEN 'Ресурс' THEN 40 ELSE 90 END, full_path, type_name "
                + "LIMIT ? OFFSET ?")
                + (keyset ? "LIMIT ?" : "");
        try {
            org.json.JSONArray rows = keyset && afterId > 0
                    ? queryRows(sql, Integer.parseInt(objectId), afterId, limit + 1)
                    : keyset
                    ? queryRows(sql, Integer.parseInt(objectId), limit + 1)
                    : queryRows(sql, Integer.parseInt(objectId), limit + 1, offset);
            sendJson(exchange, 200, keyset
                    ? keysetItemsResponse(rows, limit, afterId)
                    : pagedItemsResponse(rows, limit, offset));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiFieldUsages(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        int fieldId;
        try {
            fieldId = parseRequiredInt(firstNonBlank(query.get("fieldId"), query.get("id")), "fieldId");
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, new JSONObject().put("error", e.getMessage()));
            return;
        }

        try {
            JSONArray fields = queryRows("""
                SELECT id, object_id, object_full_name, field_kind, field_name, full_path,
                       type_name, target_full_name
                FROM metadata_fields
                WHERE id = ? LIMIT 1
                """, fieldId);
            if (fields.isEmpty()) {
                sendJson(exchange, 404, new JSONObject().put("error", "Field not found"));
                return;
            }

            JSONObject field = fields.getJSONObject(0);
            String fieldName = field.optString("field_name", "");
            String fullPath = field.optString("full_path", fieldName);
            int objectId = field.optInt("object_id");
            String objectFullName = field.optString("object_full_name", "");

            JSONArray codeUsages = findFieldCodeUsages(fieldName, fullPath, objectFullName);
            JSONArray formUsages = queryRows("""
                SELECT id, object_id, owner_full_name, form_name, handlers_json
                FROM metadata_forms
                WHERE object_id = ?
                  AND (
                    lower(COALESCE(handlers_json, '')) LIKE lower(?)
                    OR lower(form_name) LIKE lower(?)
                  )
                ORDER BY form_name
                LIMIT 100
                """, objectId, "%" + fieldName + "%", "%" + fieldName + "%");

            sendJson(exchange, 200, new JSONObject()
                    .put("field", field)
                    .put("codeUsages", codeUsages)
                    .put("formUsages", formUsages));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static JSONArray findFieldCodeUsages(String fieldName, String fullPath, String objectFullName) throws SQLException {
        JSONArray result = new JSONArray();
        String shortName = fieldName == null ? "" : fieldName.trim();
        String fullName = fullPath == null ? "" : fullPath.trim();
        if (shortName.isBlank() && fullName.isBlank()) return result;

        String pattern = shortName.isBlank() ? fullName : shortName;
        JSONArray functions = queryRows("""
            SELECT f.id, f.module_id, f.function_name, f.function_text, f.start_line, f.end_line,
                   m.object_full_name, m.module_type, m.module_name,
                   %s AS owner_name,
                   %s || '.' || f.function_name AS qualified_name
            FROM metadata_functions f
            JOIN metadata_modules m ON m.id = f.module_id
            WHERE lower(f.function_text) LIKE lower(?)
            ORDER BY CASE WHEN m.object_full_name = ? THEN 0 ELSE 1 END,
                     m.object_full_name, f.start_line
            LIMIT 200
            """.formatted(moduleOwnerExpression("m"), moduleOwnerExpression("m")),
                "%" + pattern.toLowerCase() + "%", objectFullName);

        for (int i = 0; i < functions.length() && result.length() < 160; i++) {
            JSONObject function = functions.getJSONObject(i);
            String text = function.optString("function_text", "");
            String[] lines = text.split("\\R", -1);
            int startLine = function.optInt("start_line", 1);
            for (int lineIndex = 0; lineIndex < lines.length && result.length() < 160; lineIndex++) {
                String line = lines[lineIndex];
                if (containsIgnoreCase(line, shortName) || containsIgnoreCase(line, fullName)) {
                    result.put(new JSONObject()
                            .put("function_id", function.optInt("id"))
                            .put("module_id", function.optInt("module_id"))
                            .put("function_name", function.optString("function_name"))
                            .put("qualified_name", function.optString("qualified_name"))
                            .put("owner_name", function.optString("owner_name"))
                            .put("line", startLine + lineIndex)
                            .put("text", line.trim()));
                }
            }
        }
        return result;
    }

    private static boolean containsIgnoreCase(String text, String fragment) {
        if (text == null || fragment == null || fragment.isBlank()) return false;
        return text.toLowerCase().contains(fragment.toLowerCase());
    }

    private static void handleApiMetadataDependencies(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        String objectId = query.get("objectId");
        if (objectId == null || objectId.isBlank()) {
            sendJson(exchange, 400, new JSONObject().put("error", "objectId is required"));
            return;
        }
        int depth = Math.min(parsePositiveInt(query.get("depth"), 1), 5);
        int limit = parsePageLimit(query, 1000, 5000);
        int offset = parsePageOffset(query);
        String direction = query.getOrDefault("direction", "outgoing").trim().toLowerCase();
        boolean includeIncoming = "both".equals(direction) || "incoming".equals(direction);
        boolean includeOutgoing = !"incoming".equals(direction);
        String sqlBase = includeIncoming && includeOutgoing ? """
                WITH RECURSIVE
                outgoing_tree(
                    id, source_object_id, source_full_name, target_object_id, target_full_name,
                    relation_kind, source_path, type_name, depth, path
                ) AS (
                    SELECT id, source_object_id, source_full_name, target_object_id, target_full_name,
                           relation_kind, source_path, type_name, 1,
                           '>' || source_object_id::text || '>'
                    FROM metadata_dependencies
                    WHERE source_object_id = ?
                    UNION ALL
                    SELECT d.id, d.source_object_id, d.source_full_name, d.target_object_id, d.target_full_name,
                           d.relation_kind, d.source_path, d.type_name, outgoing_tree.depth + 1,
                           outgoing_tree.path || '>' || COALESCE(d.source_object_id, 0)::text
                    FROM metadata_dependencies d
                    JOIN outgoing_tree ON d.source_object_id = outgoing_tree.target_object_id
                    WHERE outgoing_tree.depth < ?
                      AND d.target_object_id IS NOT NULL
                      AND position('>' || d.source_object_id::text || '>' in outgoing_tree.path) = 0
                ),
                incoming_tree(
                    id, source_object_id, source_full_name, target_object_id, target_full_name,
                    relation_kind, source_path, type_name, depth, path
                ) AS (
                    SELECT id, source_object_id, source_full_name, target_object_id, target_full_name,
                           relation_kind, source_path, type_name, 1,
                           '>' || target_object_id::text || '>'
                    FROM metadata_dependencies
                    WHERE target_object_id = ?
                    UNION ALL
                    SELECT d.id, d.source_object_id, d.source_full_name, d.target_object_id, d.target_full_name,
                           d.relation_kind, d.source_path, d.type_name, incoming_tree.depth + 1,
                           incoming_tree.path || '>' || COALESCE(d.target_object_id, 0)::text
                    FROM metadata_dependencies d
                    JOIN incoming_tree ON d.target_object_id = incoming_tree.source_object_id
                    WHERE incoming_tree.depth < ?
                      AND d.source_object_id IS NOT NULL
                      AND position('>' || d.target_object_id::text || '>' in incoming_tree.path) = 0
                )
                SELECT id, source_object_id, source_full_name, target_object_id, target_full_name,
                       relation_kind, source_path, type_name, depth, 'outgoing' AS traversal_direction
                FROM outgoing_tree
                UNION ALL
                SELECT id, source_object_id, source_full_name, target_object_id, target_full_name,
                       relation_kind, source_path, type_name, depth, 'incoming' AS traversal_direction
                FROM incoming_tree
                ORDER BY depth, traversal_direction, source_full_name, source_path, target_full_name
                """ : """
                WITH RECURSIVE dep_tree(
                    id, source_object_id, source_full_name, target_object_id, target_full_name,
                    relation_kind, source_path, type_name, depth, path, traversal_direction
                ) AS (
                    SELECT id, source_object_id, source_full_name, target_object_id, target_full_name,
                           relation_kind, source_path, type_name, 1,
                           '>' || (CASE WHEN ? = 'incoming' THEN target_object_id ELSE source_object_id END)::text || '>',
                           ?
                    FROM metadata_dependencies
                    WHERE (? = 'incoming' AND target_object_id = ?)
                       OR (? <> 'incoming' AND source_object_id = ?)
                    UNION ALL
                    SELECT d.id, d.source_object_id, d.source_full_name, d.target_object_id, d.target_full_name,
                           d.relation_kind, d.source_path, d.type_name, dep_tree.depth + 1,
                           dep_tree.path || '>' || COALESCE(CASE WHEN dep_tree.traversal_direction = 'incoming'
                               THEN d.target_object_id ELSE d.source_object_id END, 0)::text,
                           dep_tree.traversal_direction
                    FROM metadata_dependencies d
                    JOIN dep_tree ON (
                        dep_tree.traversal_direction = 'incoming'
                        AND d.target_object_id = dep_tree.source_object_id
                    ) OR (
                        dep_tree.traversal_direction <> 'incoming'
                        AND d.source_object_id = dep_tree.target_object_id
                    )
                    WHERE dep_tree.depth < ?
                      AND d.target_object_id IS NOT NULL
                      AND position('>' || (CASE WHEN dep_tree.traversal_direction = 'incoming'
                          THEN d.target_object_id ELSE d.source_object_id END)::text || '>' in dep_tree.path) = 0
                )
                SELECT id, source_object_id, source_full_name, target_object_id, target_full_name,
                       relation_kind, source_path, type_name, depth, traversal_direction
                FROM dep_tree
                ORDER BY depth, source_full_name, source_path, target_full_name
                """;
        String sql = sqlBase + " LIMIT ? OFFSET ?";
        try {
            int rootObjectId = Integer.parseInt(objectId);
            org.json.JSONArray rows = includeIncoming && includeOutgoing
                    ? queryRows(sql, rootObjectId, depth, rootObjectId, depth, limit + 1, offset)
                    : queryRows(sql, direction, direction, direction, rootObjectId, direction, rootObjectId, depth, limit + 1, offset);
            for (int i = 0; i < rows.length(); i++) {
                rows.getJSONObject(i).put("root_object_id", rootObjectId);
            }
            sendJson(exchange, 200, pagedItemsResponse(rows, limit, offset));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiFunctions(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        String moduleId = query.get("moduleId");
        if (moduleId == null || moduleId.isBlank()) {
            sendJson(exchange, 400, new JSONObject().put("error", "moduleId is required"));
            return;
        }
        String sql = "SELECT f.id, f.module_id, f.function_type, f.function_name, f.start_line, f.end_line, "
                + "(f.end_line - f.start_line + 1) AS line_count, "
                + moduleOwnerExpression("m") + " AS owner_name, "
                + moduleOwnerExpression("m") + " || '.' || f.function_name AS qualified_name "
                + "FROM metadata_functions f "
                + "JOIN metadata_modules m ON f.module_id = m.id "
                + "WHERE f.module_id = ? ORDER BY f.start_line";
        try {
            sendJson(exchange, 200, new JSONObject().put("items", queryRows(sql, Integer.parseInt(moduleId))));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiFunction(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        String id = firstNonBlank(query.get("id"), query.get("functionId"));
        if (id == null || id.isBlank()) {
            sendJson(exchange, 400, new JSONObject().put("error", "id is required"));
            return;
        }
        String sql = "SELECT f.id, f.module_id, f.function_type, f.function_name, f.function_text, "
                + "f.start_line, f.end_line, (f.end_line - f.start_line + 1) AS line_count, "
                + "m.object_full_name, m.module_type, m.module_name, m.file_path, "
                + moduleOwnerExpression("m") + " AS owner_name, "
                + moduleOwnerExpression("m") + " || '.' || f.function_name AS qualified_name "
                + "FROM metadata_functions f "
                + "JOIN metadata_modules m ON f.module_id = m.id "
                + "WHERE f.id = ? LIMIT 1";
        try {
            var rows = queryRows(sql, Integer.parseInt(id));
            if (rows.isEmpty()) {
                sendJson(exchange, 404, new JSONObject().put("error", "Function not found"));
                return;
            }
            sendJson(exchange, 200, rows.getJSONObject(0));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiFunctionCalls(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        String id = firstNonBlank(query.get("id"), query.get("functionId"));
        if (id == null || id.isBlank()) {
            sendJson(exchange, 400, new JSONObject().put("error", "id is required"));
            return;
        }
        int rootFunctionId;
        try {
            rootFunctionId = Integer.parseInt(id);
        } catch (NumberFormatException e) {
            sendJson(exchange, 400, new JSONObject().put("error", "id must be numeric"));
            return;
        }
        int maxDepth = Math.min(parsePositiveInt(query.get("depth"), 1), 4);
        int limit = parsePageLimit(query, 1000, 5000);
        int offset = parsePageOffset(query);
        int pageTargetRows = computePageTargetRows(offset, limit, FUNCTION_CALLS_MAX_RESULT_ROWS);
        String sql = "SELECT ? AS root_function_id, ? AS depth, "
                + "ce.id AS element_id, ce.function_id AS caller_function_id, ce.element_name, "
                + "ce.called_function_id AS callee_function_id, caller.function_name AS caller_name, "
                + "callee.function_name AS callee_name, caller.module_id AS caller_module_id, "
                + "callee.module_id AS callee_module_id, "
                + moduleOwnerExpression("caller_module") + " AS caller_owner_name, "
                + moduleOwnerExpression("callee_module") + " AS callee_owner_name, "
                + moduleOwnerExpression("caller_module") + " || '.' || caller.function_name AS caller_qualified_name, "
                + "CASE WHEN callee.id IS NULL THEN NULL ELSE "
                + moduleOwnerExpression("callee_module") + " || '.' || callee.function_name END AS callee_qualified_name, "
                + "ce.element_text, 'direct' AS call_type, ce.start_line, ce.end_line "
                + "FROM code_elements ce "
                + "JOIN metadata_functions caller ON caller.id = ce.function_id "
                + "JOIN metadata_modules caller_module ON caller.module_id = caller_module.id "
                + "LEFT JOIN metadata_functions callee ON callee.id = ce.called_function_id "
                + "LEFT JOIN metadata_modules callee_module ON callee.module_id = callee_module.id "
                + "WHERE ce.function_id = ? AND ce.element_type = 'ВызовФункции' "
                + "ORDER BY ce.start_line";
        try {
            org.json.JSONArray result = new org.json.JSONArray();
            Queue<Integer> queue = new ArrayDeque<>();
            Map<Integer, Integer> depthByFunction = new HashMap<>();
            Map<Integer, Boolean> seenFunctions = new HashMap<>();
            Map<Integer, Boolean> seenElements = new HashMap<>();
            Map<String, JSONObject> resolvedCallCache = new HashMap<>();
            boolean truncated = false;
            String truncateReason = null;

            queue.add(rootFunctionId);
            depthByFunction.put(rootFunctionId, 0);
            seenFunctions.put(rootFunctionId, true);

            while (!queue.isEmpty()) {
                if (seenFunctions.size() > FUNCTION_CALLS_MAX_EXPANDED_FUNCTIONS) {
                    truncated = true;
                    truncateReason = "max_functions";
                    break;
                }
                if (result.length() >= pageTargetRows) {
                    truncated = true;
                    truncateReason = "page_limit";
                    break;
                }
                int callerId = queue.poll();
                int depth = depthByFunction.getOrDefault(callerId, 0);
                if (depth >= maxDepth) continue;

                org.json.JSONArray rows = queryRows(sql, rootFunctionId, depth + 1, callerId);
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.getJSONObject(i);
                    resolveCallRow(row, resolvedCallCache);
                    int elementId = row.optInt("element_id", 0);
                    if (elementId != 0 && !seenElements.containsKey(elementId)) {
                        result.put(row);
                        seenElements.put(elementId, true);
                        if (result.length() >= pageTargetRows) {
                            truncated = true;
                            truncateReason = "page_limit";
                            break;
                        }
                    }

                    if (!row.isNull("callee_function_id")) {
                        int calleeId = row.optInt("callee_function_id", 0);
                        if (calleeId != 0 && !seenFunctions.containsKey(calleeId)) {
                            seenFunctions.put(calleeId, true);
                            depthByFunction.put(calleeId, depth + 1);
                            queue.add(calleeId);
                            if (seenFunctions.size() > FUNCTION_CALLS_MAX_EXPANDED_FUNCTIONS) {
                                truncated = true;
                                truncateReason = "max_functions";
                                break;
                            }
                        }
                    }
                }
                if (truncated) {
                    break;
                }
            }

            JSONArray paged = sliceItems(result, offset, limit + 1);
            JSONObject response = pagedItemsResponse(paged, limit, offset)
                    .put("truncated", truncated)
                    .put("truncateReason", truncated ? truncateReason : JSONObject.NULL)
                    .put("maxExpandedFunctions", FUNCTION_CALLS_MAX_EXPANDED_FUNCTIONS)
                    .put("maxRows", FUNCTION_CALLS_MAX_RESULT_ROWS)
                    .put("pageTargetRows", pageTargetRows)
                    .put("totalDiscovered", result.length());
            sendJson(exchange, 200, response);
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiFullTextSearch(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        String text = query.getOrDefault("query", "").trim();
        String scope = query.getOrDefault("scope", "all").trim();
        if (text.isBlank()) {
            sendJson(exchange, 200, new JSONObject().put("items", new JSONArray()));
            return;
        }
        String fts = ftsQuery(text);
        JSONArray items = new JSONArray();
        try {
            if (scope.equals("all") || scope.equals("functions")) {
                appendRows(items, queryRows("""
                    SELECT 'functions' AS scope, f.id AS entity_id, f.module_id,
                           f.function_name AS title,
                           %s AS owner_name,
                           ts_headline('russian', f.function_text, websearch_to_tsquery('russian', ?),
                               'StartSel=<mark>, StopSel=</mark>, MaxWords=18, MinWords=5') AS snippet,
                           ts_rank(to_tsvector('russian', coalesce(f.function_name,'') || ' ' || coalesce(f.function_text,'')),
                               websearch_to_tsquery('russian', ?)) AS rank
                    FROM metadata_functions f
                    JOIN metadata_modules m ON m.id = f.module_id
                    WHERE to_tsvector('russian', coalesce(f.function_name,'') || ' ' || coalesce(f.function_text,''))
                        @@ websearch_to_tsquery('russian', ?)
                    ORDER BY rank DESC LIMIT 80
                    """.formatted(moduleOwnerExpression("m")), fts, fts, fts));
            }
            if (scope.equals("all") || scope.equals("objects")) {
                appendRows(items, queryRows("""
                    SELECT 'objects' AS scope, o.id AS entity_id, NULL AS module_id,
                           o.full_name AS title, o.object_type AS owner_name,
                           ts_headline('russian', o.object_name || ' ' || o.full_name, websearch_to_tsquery('russian', ?),
                               'StartSel=<mark>, StopSel=</mark>, MaxWords=18, MinWords=5') AS snippet,
                           ts_rank(to_tsvector('russian', coalesce(o.object_name,'') || ' ' || coalesce(o.full_name,'') || ' ' || coalesce(o.object_type,'')),
                               websearch_to_tsquery('russian', ?)) AS rank
                    FROM metadata_objects o
                    WHERE to_tsvector('russian', coalesce(o.object_name,'') || ' ' || coalesce(o.full_name,'') || ' ' || coalesce(o.object_type,''))
                        @@ websearch_to_tsquery('russian', ?)
                    ORDER BY rank DESC LIMIT 80
                    """, fts, fts, fts));
            }
            if (scope.equals("all") || scope.equals("fields")) {
                appendRows(items, queryRows("""
                    SELECT 'fields' AS scope, mf.id AS entity_id, NULL AS module_id,
                           mf.full_path AS title, mf.object_full_name AS owner_name,
                           ts_headline('russian', mf.full_path || ' ' || mf.field_name, websearch_to_tsquery('russian', ?),
                               'StartSel=<mark>, StopSel=</mark>, MaxWords=18, MinWords=5') AS snippet,
                           ts_rank(to_tsvector('russian', coalesce(mf.full_path,'') || ' ' || coalesce(mf.field_name,'') || ' ' || coalesce(mf.type_name,'') || ' ' || coalesce(mf.target_full_name,'')),
                               websearch_to_tsquery('russian', ?)) AS rank
                    FROM metadata_fields mf
                    WHERE to_tsvector('russian', coalesce(mf.full_path,'') || ' ' || coalesce(mf.field_name,'') || ' ' || coalesce(mf.type_name,'') || ' ' || coalesce(mf.target_full_name,''))
                        @@ websearch_to_tsquery('russian', ?)
                    ORDER BY rank DESC LIMIT 80
                    """, fts, fts, fts));
            }
            if (scope.equals("all") || scope.equals("dependencies")) {
                appendRows(items, queryRows("""
                    SELECT 'dependencies' AS scope, md.id AS entity_id, NULL AS module_id,
                           md.source_path AS title, md.source_full_name AS owner_name,
                           ts_headline('russian', md.source_full_name || ' ' || md.source_path || ' ' || md.target_full_name,
                               websearch_to_tsquery('russian', ?),
                               'StartSel=<mark>, StopSel=</mark>, MaxWords=18, MinWords=5') AS snippet,
                           ts_rank(to_tsvector('russian', coalesce(md.source_full_name,'') || ' ' || coalesce(md.source_path,'') || ' ' || coalesce(md.target_full_name,'') || ' ' || coalesce(md.type_name,'')),
                               websearch_to_tsquery('russian', ?)) AS rank
                    FROM metadata_dependencies md
                    WHERE to_tsvector('russian', coalesce(md.source_full_name,'') || ' ' || coalesce(md.source_path,'') || ' ' || coalesce(md.target_full_name,'') || ' ' || coalesce(md.type_name,''))
                        @@ websearch_to_tsquery('russian', ?)
                    ORDER BY rank DESC LIMIT 80
                    """, fts, fts, fts));
            }
            if (scope.equals("all") || scope.equals("descriptions")) {
                appendRows(items, queryRows("""
                    SELECT 'descriptions' AS scope, fd.function_id AS entity_id, f.module_id,
                           f.function_name AS title,
                           %s AS owner_name,
                           ts_headline('russian', fd.description, websearch_to_tsquery('russian', ?),
                               'StartSel=<mark>, StopSel=</mark>, MaxWords=18, MinWords=5') AS snippet,
                           ts_rank(to_tsvector('russian', coalesce(fd.description,'')),
                               websearch_to_tsquery('russian', ?)) AS rank
                    FROM function_descriptions fd
                    JOIN metadata_functions f ON f.id = fd.function_id
                    JOIN metadata_modules m ON m.id = f.module_id
                    WHERE to_tsvector('russian', coalesce(fd.description,''))
                        @@ websearch_to_tsquery('russian', ?)
                    ORDER BY rank DESC LIMIT 80
                    """.formatted(moduleOwnerExpression("m")), fts, fts, fts));
            }
            sendJson(exchange, 200, new JSONObject().put("items", items));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiSearchSuggest(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        String text = parseQuery(exchange).getOrDefault("query", "").trim().toLowerCase();
        if (text.isBlank()) {
            sendJson(exchange, 200, new JSONObject().put("items", new JSONArray()));
            return;
        }
        try {
            JSONArray rows = queryRows("""
                SELECT 'function' AS scope, f.id AS entity_id,
                       %s || '.' || f.function_name AS label
                FROM metadata_functions f
                JOIN metadata_modules m ON m.id = f.module_id
                WHERE lower(f.function_name) LIKE ?
                UNION ALL
                SELECT 'object' AS scope, o.id AS entity_id, o.full_name AS label
                FROM metadata_objects o
                WHERE lower(o.full_name) LIKE ?
                ORDER BY label LIMIT 30
                """.formatted(moduleOwnerExpression("m")), "%" + text + "%", "%" + text + "%");
            sendJson(exchange, 200, new JSONObject().put("items", rows));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void resolveCallRow(JSONObject row, Map<String, JSONObject> cache) throws SQLException {
        if (!row.isNull("callee_function_id")) {
            return;
        }
        String elementName = row.optString("element_name", "").trim();
        String elementText = row.optString("element_text", "").trim();
        if (elementName.isEmpty() || elementText.isEmpty()) {
            return;
        }

        String qualifier = extractCallQualifier(elementText, elementName);
        if (qualifier == null || qualifier.isBlank()) {
            return;
        }

        String cacheKey = qualifier.toLowerCase(Locale.ROOT) + "\u0000" + elementName.toLowerCase(Locale.ROOT);
        if (!cache.containsKey(cacheKey)) {
            cache.put(cacheKey, findFunctionByQualifier(qualifier, elementName));
        }

        JSONObject target = cache.get(cacheKey);
        if (target == null) {
            return;
        }

        row.put("callee_function_id", target.optInt("id"));
        row.put("callee_name", target.optString("function_name"));
        row.put("callee_module_id", target.optInt("module_id"));
        row.put("callee_owner_name", target.optString("owner_name"));
        row.put("callee_qualified_name", target.optString("qualified_name"));
        row.put("call_type", "direct-resolved");
    }

    private static JSONObject findFunctionByQualifier(String qualifier, String functionName) throws SQLException {
        String ownerExpr = moduleOwnerExpression("m");
        JSONArray rows = queryRows("""
            SELECT f.id, f.function_name, f.module_id,
                   %s AS owner_name,
                   %s || '.' || f.function_name AS qualified_name
            FROM metadata_functions f
            JOIN metadata_modules m ON f.module_id = m.id
            WHERE lower(f.function_name) = lower(?)
              AND (
                lower(%s) = lower(?)
                OR lower(m.object_full_name) = lower(?)
                OR lower(m.object_full_name) LIKE lower(?)
              )
            ORDER BY CASE
                WHEN lower(m.object_full_name) = lower(?) THEN 0
                WHEN lower(m.object_full_name) LIKE lower(?) THEN 1
                ELSE 2
            END,
            m.object_full_name,
            f.start_line
            LIMIT 1
            """.formatted(ownerExpr, ownerExpr, ownerExpr),
                functionName,
                qualifier,
                qualifier,
                "%." + qualifier,
                "ОбщийМодуль." + qualifier,
                "%." + qualifier);
        return rows.isEmpty() ? null : rows.getJSONObject(0);
    }

    private static String extractCallQualifier(String elementText, String elementName) {
        String normalized = elementText.replaceAll("\\s*\\.\\s*", ".");
        String pattern = "." + elementName + "(";
        int idx = normalized.indexOf(pattern);
        if (idx <= 0) {
            return null;
        }
        String before = normalized.substring(0, idx).trim();
        String[] parts = before.split("[^А-ЯЁа-яёA-Za-z0-9_]");
        if (parts.length == 0) {
            return null;
        }
        String qualifier = parts[parts.length - 1];
        return qualifier == null || qualifier.isBlank() ? null : qualifier;
    }

    private static void handleApiObjectExtensions(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        int objectId;
        try {
            objectId = parseRequiredInt(firstNonBlank(query.get("objectId"), query.get("id")), "objectId");
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, new JSONObject().put("error", e.getMessage()));
            return;
        }
        try {
            JSONArray forms = queryRows("""
                SELECT id, object_id, owner_full_name, form_name, handlers_json
                FROM metadata_forms
                WHERE object_id = ?
                ORDER BY form_name
                """, objectId);
            JSONArray subscriptions = queryRows("""
                SELECT es.id, es.name, es.event, es.handler_module, es.handler_proc, es.sources_json
                FROM event_subscriptions es
                JOIN metadata_objects o ON o.id = ?
                WHERE es.handler_module = o.full_name
                   OR es.handler_module = o.object_name
                   OR ('ОбщийМодуль.' || es.handler_module) = o.full_name
                ORDER BY es.name
                """, objectId);
            sendJson(exchange, 200, new JSONObject()
                    .put("forms", forms)
                    .put("eventSubscriptions", subscriptions));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiFunctionPath(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        try {
            int from = parseRequiredInt(query.get("from"), "from");
            int to = parseRequiredInt(query.get("to"), "to");
            int maxDepth = Math.min(parsePositiveInt(query.get("maxDepth"), 8), 20);
            JSONArray rows = queryRows("""
                WITH RECURSIVE path(depth, caller_function_id, callee_function_id, route, call_types, ids) AS (
                    SELECT 1,
                           caller_function_id,
                           callee_function_id,
                           caller_name || ' -> ' || callee_name,
                           call_type,
                           ',' || caller_function_id::text || ',' || callee_function_id::text || ','
                    FROM proc_call_graph
                    WHERE caller_function_id = ?
                      AND callee_function_id IS NOT NULL
                    UNION ALL
                    SELECT path.depth + 1,
                           g.caller_function_id,
                           g.callee_function_id,
                           path.route || ' -> ' || g.callee_name,
                           path.call_types || ',' || g.call_type,
                           path.ids || g.callee_function_id::text || ','
                    FROM path
                    JOIN proc_call_graph g ON g.caller_function_id = path.callee_function_id
                    WHERE path.depth < ?
                      AND g.callee_function_id IS NOT NULL
                      AND position(',' || g.callee_function_id::text || ',' in path.ids) = 0
                )
                SELECT depth, route, call_types
                FROM path
                WHERE callee_function_id = ?
                ORDER BY depth
                LIMIT 1
                """, from, maxDepth, to);
            sendJson(exchange, 200, new JSONObject()
                    .put("found", !rows.isEmpty())
                    .put("path", rows.isEmpty() ? JSONObject.NULL : rows.getJSONObject(0)));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiGraphStatus(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        String databaseSlug = DatabaseRegistry.getCurrentSlugOrDefault();
        sendJson(exchange, 200, GraphSyncService.status(databaseSlug));
    }

    private static void handleApiGraphSync(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        if (!authorizeDestructiveRequest(exchange)) {
            sendJson(exchange, 401, new JSONObject().put("error", "Unauthorized"));
            return;
        }
        try {
            String databaseSlug = DatabaseRegistry.getCurrentSlugOrDefault();
            sendJson(exchange, 200, GraphSyncService.syncFromPostgres(databaseSlug));
        } catch (IllegalStateException e) {
            sendJson(exchange, 503, new JSONObject().put("error", e.getMessage()));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiGraphNeighborhood(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        try {
            int depth = Math.min(parsePositiveInt(query.get("depth"), 2), 4);
            int limit = Math.min(parsePositiveInt(query.get("limit"), 1000), 2000);
            String mode = firstNonBlank(query.get("mode"));
            if (mode == null) {
                mode = "full";
            }
            String key = resolveGraphSeedKey(query);
            String databaseSlug = DatabaseRegistry.getCurrentSlugOrDefault();
            sendJson(exchange, 200, GraphSyncService.neighborhood(databaseSlug, key, depth, limit, mode));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, new JSONObject().put("error", e.getMessage()));
        } catch (IllegalStateException e) {
            sendJson(exchange, 503, new JSONObject().put("error", e.getMessage()));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiGraphPath(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        try {
            String from = graphKey(query, "from", "fromType", "fromId");
            String to = graphKey(query, "to", "toType", "toId");
            int maxDepth = Math.min(parsePositiveInt(query.get("maxDepth"), 8), 12);
            String databaseSlug = DatabaseRegistry.getCurrentSlugOrDefault();
            sendJson(exchange, 200, GraphSyncService.path(databaseSlug, from, to, maxDepth));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, new JSONObject().put("error", e.getMessage()));
        } catch (IllegalStateException e) {
            sendJson(exchange, 503, new JSONObject().put("error", e.getMessage()));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void appendRows(JSONArray target, JSONArray rows) {
        for (int i = 0; i < rows.length(); i++) {
            target.put(rows.getJSONObject(i));
        }
    }

    private static void handleApiDatabases(HttpExchange exchange) throws IOException {
        try {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 200, new JSONObject().put("items", DatabaseRegistry.listPublicJson()));
                return;
            }
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (!authorizeDestructiveRequest(exchange)) {
                    sendJson(exchange, 401, new JSONObject().put("error", "Unauthorized"));
                    return;
                }
                JSONObject request = readJsonRequest(exchange);
                sendJson(exchange, 200, new JSONObject()
                        .put("item", DatabaseRegistry.addDatabase(request))
                        .put("items", DatabaseRegistry.listPublicJson()));
                return;
            }
            if ("PATCH".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (!authorizeDestructiveRequest(exchange)) {
                    sendJson(exchange, 401, new JSONObject().put("error", "Unauthorized"));
                    return;
                }
                JSONObject request = readJsonRequest(exchange);
                String slug = request.optString("slug", "").trim();
                if (slug.isBlank()) {
                    sendJson(exchange, 400, new JSONObject().put("error", "slug is required"));
                    return;
                }
                boolean hasFieldUpdate = request.has("description") || request.has("name")
                        || request.has("sourcePath") || request.has("source");
                JSONObject item = hasFieldUpdate
                        ? DatabaseRegistry.updateDatabase(slug, request)
                        : DatabaseRegistry.setDefaultDatabase(slug);
                sendJson(exchange, 200, new JSONObject()
                        .put("item", item)
                        .put("items", DatabaseRegistry.listPublicJson()));
                return;
            }
            if ("DELETE".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (!authorizeDestructiveRequest(exchange)) {
                    sendJson(exchange, 401, new JSONObject().put("error", "Unauthorized"));
                    return;
                }
                Map<String, String> query = parseQuery(exchange);
                String slug = firstNonBlank(query.get("slug"));
                if (slug == null || slug.isBlank()) {
                    JSONObject request = readJsonRequest(exchange);
                    slug = request.optString("slug", "").trim();
                }
                if (slug == null || slug.isBlank()) {
                    sendJson(exchange, 400, new JSONObject().put("error", "slug is required"));
                    return;
                }
                DatabaseRegistry.deleteDatabase(slug);
                sendJson(exchange, 200, new JSONObject().put("items", DatabaseRegistry.listPublicJson()));
                return;
            }
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, new JSONObject().put("error", e.getMessage()));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiDatabasesScan(HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
                return;
            }
            if (!authorizeDestructiveRequest(exchange)) {
                sendJson(exchange, 401, new JSONObject().put("error", "Unauthorized"));
                return;
            }
            JSONArray scanned = DatabaseRegistry.scanProjects();
            sendJson(exchange, 200, new JSONObject()
                    .put("scanned", scanned)
                    .put("items", DatabaseRegistry.listPublicJson()));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, new JSONObject().put("error", e.getMessage()));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static String ftsQuery(String text) {
        return text.trim();
    }

    private static void handleApiDiagnosticMetadataResolution(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> q = parseQuery(exchange);
        try {
            JSONObject result = new JSONObject();

            result.put("global", buildGlobalDiagnostic());

            String objectIdStr = q.get("objectId");
            if (objectIdStr != null && !objectIdStr.isBlank()) {
                int objectId = Integer.parseInt(objectIdStr);
                result.put("object", buildObjectDiagnostic(objectId));
            }

            sendJson(exchange, 200, result);
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static JSONObject buildGlobalDiagnostic() throws SQLException {
        JSONObject g = new JSONObject();

        org.json.JSONArray unresolvedDeps = queryRows("""
            SELECT COUNT(*) AS total_deps,
                   SUM(CASE WHEN target_object_id IS NOT NULL THEN 1 ELSE 0 END) AS resolved_deps,
                   SUM(CASE WHEN target_object_id IS NULL AND target_full_name IS NOT NULL THEN 1 ELSE 0 END) AS unresolved_deps
            FROM metadata_dependencies
            """);
        g.put("dependencies", unresolvedDeps.length() > 0 ? unresolvedDeps.getJSONObject(0) : new JSONObject());

        org.json.JSONArray unresolvedFields = queryRows("""
            SELECT COUNT(*) AS total_fields,
                   SUM(CASE WHEN target_full_name IS NOT NULL THEN 1 ELSE 0 END) AS reference_fields,
                   SUM(CASE WHEN target_object_id IS NOT NULL THEN 1 ELSE 0 END) AS resolved_fields,
                   SUM(CASE WHEN target_object_id IS NULL AND target_full_name IS NOT NULL THEN 1 ELSE 0 END) AS unresolved_fields
            FROM metadata_fields
            """);
        g.put("fields", unresolvedFields.length() > 0 ? unresolvedFields.getJSONObject(0) : new JSONObject());

        org.json.JSONArray danglingTargets = queryRows("""
            SELECT d.target_full_name,
                   COUNT(*) AS ref_count,
                   CASE WHEN mo.id IS NOT NULL THEN 'object_exists_id=' || mo.id ELSE 'MISSING_FROM_METADATA_OBJECTS' END AS status
            FROM metadata_dependencies d
            LEFT JOIN metadata_objects mo ON mo.full_name = d.target_full_name
            WHERE d.target_object_id IS NULL AND d.target_full_name IS NOT NULL
            GROUP BY d.target_full_name, mo.id
            ORDER BY ref_count DESC
            LIMIT 30
            """);
        g.put("unresolved_dependency_targets", danglingTargets);

        org.json.JSONArray danglingFieldTargets = queryRows("""
            SELECT f.target_full_name,
                   COUNT(*) AS ref_count,
                   CASE WHEN mo.id IS NOT NULL THEN 'object_exists_id=' || mo.id ELSE 'MISSING_FROM_METADATA_OBJECTS' END AS status
            FROM metadata_fields f
            LEFT JOIN metadata_objects mo ON mo.full_name = f.target_full_name
            WHERE f.target_object_id IS NULL AND f.target_full_name IS NOT NULL
            GROUP BY f.target_full_name, mo.id
            ORDER BY ref_count DESC
            LIMIT 30
            """);
        g.put("unresolved_field_targets", danglingFieldTargets);

        return g;
    }

    private static JSONObject buildObjectDiagnostic(int objectId) throws SQLException {
        JSONObject o = new JSONObject();
        o.put("object_id", objectId);

        org.json.JSONArray objectInfo = queryRows(
            "SELECT id, full_name, object_type FROM metadata_objects WHERE id = ?", objectId);
        if (objectInfo.length() > 0) {
            o.put("object_info", objectInfo.getJSONObject(0));
        } else {
            o.put("object_info", "NOT_FOUND");
            return o;
        }

        String fullName = objectInfo.getJSONObject(0).optString("full_name", "");

        org.json.JSONArray fieldStats = queryRows("""
            SELECT COUNT(*) AS total_fields,
                   SUM(CASE WHEN target_full_name IS NOT NULL THEN 1 ELSE 0 END) AS reference_fields,
                   SUM(CASE WHEN target_object_id IS NOT NULL THEN 1 ELSE 0 END) AS resolved_fields,
                   SUM(CASE WHEN target_full_name IS NULL THEN 1 ELSE 0 END) AS primitive_fields
            FROM metadata_fields WHERE object_id = ?
            """, objectId);
        o.put("fields", fieldStats.length() > 0 ? fieldStats.getJSONObject(0) : new JSONObject());

        org.json.JSONArray fieldKinds = queryRows("""
            SELECT field_kind, COUNT(*) AS cnt,
                   SUM(CASE WHEN target_full_name IS NOT NULL THEN 1 ELSE 0 END) AS with_target
            FROM metadata_fields WHERE object_id = ?
            GROUP BY field_kind
            """, objectId);
        o.put("fields_by_kind", fieldKinds);

        org.json.JSONArray depSourceStats = queryRows("""
            SELECT COUNT(*) AS total_as_source,
                   SUM(CASE WHEN target_object_id IS NOT NULL THEN 1 ELSE 0 END) AS resolved_as_source
            FROM metadata_dependencies WHERE source_object_id = ?
            """, objectId);
        o.put("dependencies_as_source", depSourceStats.length() > 0 ? depSourceStats.getJSONObject(0) : new JSONObject());

        org.json.JSONArray depTargetResolved = queryRows(
            "SELECT COUNT(*) AS incoming_resolved FROM metadata_dependencies WHERE target_object_id = ?", objectId);
        o.put("incoming_dependencies_resolved", depTargetResolved.length() > 0 ? depTargetResolved.getJSONObject(0) : new JSONObject());

        org.json.JSONArray depTargetUnresolved = queryRows(
            "SELECT COUNT(*) AS incoming_unresolved FROM metadata_dependencies WHERE target_full_name = ? AND target_object_id IS NULL",
            fullName);
        o.put("incoming_dependencies_unresolved",
            depTargetUnresolved.length() > 0 ? depTargetUnresolved.getJSONObject(0) : new JSONObject());

        org.json.JSONArray outgoingDeps = queryRows("""
            SELECT target_full_name, target_object_id, relation_kind, source_path
            FROM metadata_dependencies WHERE source_object_id = ?
            ORDER BY target_full_name, source_path
            LIMIT 30
            """, objectId);
        o.put("outgoing_dependencies_sample", outgoingDeps);

        org.json.JSONArray incomingDeps = queryRows("""
            SELECT source_full_name, source_object_id, relation_kind, source_path
            FROM metadata_dependencies WHERE target_full_name = ? AND target_object_id IS NULL
            ORDER BY source_full_name, source_path
            LIMIT 30
            """, fullName);
        o.put("incoming_unresolved_sample", incomingDeps);

        return o;
    }

    private static void handleApiFunctionDescription(HttpExchange exchange) throws IOException {
        try {
            if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                Map<String, String> query = parseQuery(exchange);
                boolean generate = "1".equals(query.get("generate"))
                        || "true".equalsIgnoreCase(query.get("generate"));
                if (generate && !authorizeDestructiveRequest(exchange)) {
                    sendJson(exchange, 401, new JSONObject().put("error", "Unauthorized"));
                    return;
                }
                handleGetFunctionDescription(exchange);
                return;
            }
            if ("POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                if (!authorizeDestructiveRequest(exchange)) {
                    sendJson(exchange, 401, new JSONObject().put("error", "Unauthorized"));
                    return;
                }
                handleGenerateFunctionDescription(exchange);
                return;
            }
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleGetFunctionDescription(HttpExchange exchange)
            throws IOException, SQLException, InterruptedException {
        Map<String, String> query = parseQuery(exchange);
        int functionId = parseRequiredInt(firstNonBlank(query.get("functionId"), query.get("id")), "functionId");
        boolean deep = isDeepAnalysisMode(query.get("mode"));
        if ("1".equals(query.get("generate")) || "true".equalsIgnoreCase(query.get("generate"))) {
            sendJson(exchange, 200, generateFunctionDescription(functionId, deep));
            return;
        }
        JSONObject description = deep ? readFunctionDeepDescription(functionId) : readFunctionDescription(functionId);
        if (description == null) {
            sendJson(exchange, 200, new JSONObject()
                    .put("function_id", functionId)
                    .put("description", JSONObject.NULL)
                    .put("model", JSONObject.NULL)
                    .put("updated_at", JSONObject.NULL)
                    .put("mode", deep ? "deep" : "summary"));
            return;
        }
        sendJson(exchange, 200, description);
    }

    private static void handleGenerateFunctionDescription(HttpExchange exchange)
            throws IOException, SQLException, InterruptedException {
        JSONObject request = readJsonRequest(exchange);
        int functionId = parseRequiredInt(firstNonBlank(
                request.opt("functionId") == null ? null : String.valueOf(request.opt("functionId")),
                request.opt("id") == null ? null : String.valueOf(request.opt("id"))), "functionId");
        boolean deep = isDeepAnalysisMode(request.optString("mode", ""));
        sendJson(exchange, 200, generateFunctionDescription(functionId, deep));
    }

    private static JSONObject generateFunctionDescription(int functionId, boolean deep)
            throws IOException, SQLException, InterruptedException {
        JSONObject function = readFunctionForSummary(functionId);
        if (function == null) {
            throw new IllegalArgumentException("Function not found");
        }

        String code = function.optString("function_text", "");
        int maxChars = deep ? METHOD_DEEP_ANALYSIS_MAX_CHARS : METHOD_SUMMARY_MAX_CHARS;
        if (code.length() > maxChars) {
            code = code.substring(0, maxChars)
                    + "\n\n// Текст метода обрезан для " + (deep ? "глубокого анализа" : "краткого описания") + ".";
        }

        String model = deep
                ? envOrDefault("OLLAMA_DEEP_MODEL", DEEP_ANALYSIS_OLLAMA_MODEL)
                : envOrDefault("OLLAMA_MODEL", "qwen3:0.6b");
        String baseUrl = deep
                ? envOrDefault("OLLAMA_DEEP_BASE_URL", "http://localhost:11434")
                : envOrDefault("OLLAMA_BASE_URL", "http://localhost:11434");
        String description = requestOllamaFunctionDescription(baseUrl, model, function, code, deep);
        if (deep) {
            saveFunctionDeepDescription(functionId, description, model);
        } else {
            saveFunctionDescription(functionId, description, model);
        }
        return new JSONObject()
                .put("function_id", functionId)
                .put("description", description)
                .put("model", model)
                .put("updated_at", Instant.now().toString())
                .put("mode", deep ? "deep" : "summary");
    }

    private static JSONObject readFunctionForSummary(int functionId) throws SQLException {
        String sql = "SELECT f.id, f.module_id, f.function_type, f.function_name, f.function_text, "
                + "f.start_line, f.end_line, m.object_full_name, m.module_type, m.module_name, m.file_path, "
                + moduleOwnerExpression("m") + " AS owner_name, "
                + moduleTitleExpression("m") + " AS module_title, "
                + moduleOwnerExpression("m") + " || '.' || f.function_name AS qualified_name "
                + "FROM metadata_functions f "
                + "JOIN metadata_modules m ON f.module_id = m.id "
                + "WHERE f.id = ? LIMIT 1";
        org.json.JSONArray rows = queryRows(sql, functionId);
        return rows.isEmpty() ? null : rows.getJSONObject(0);
    }

    private static JSONObject readFunctionDeepDescription(int functionId) throws SQLException {
        ensureFunctionDeepDescriptionsTable();
        String sql = "SELECT function_id, description, model, updated_at, 'deep' AS mode "
                + "FROM function_deep_descriptions WHERE function_id = ? LIMIT 1";
        org.json.JSONArray rows = queryRows(sql, functionId);
        return rows.isEmpty() ? null : rows.getJSONObject(0);
    }

    private static JSONObject readFunctionDescription(int functionId) throws SQLException {
        String sql = "SELECT function_id, description, model, updated_at "
                + "FROM function_descriptions WHERE function_id = ? LIMIT 1";
        org.json.JSONArray rows = queryRows(sql, functionId);
        return rows.isEmpty() ? null : rows.getJSONObject(0);
    }

    private static void saveFunctionDescription(int functionId, String description, String model) throws SQLException {
        String sql = """
                INSERT INTO function_descriptions(function_id, description, model, updated_at)
                VALUES (?, ?, ?, CURRENT_TIMESTAMP)
                ON CONFLICT(function_id) DO UPDATE SET
                    description = excluded.description,
                    model = excluded.model,
                    updated_at = CURRENT_TIMESTAMP
                """;
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, functionId);
            ps.setString(2, description);
            ps.setString(3, model);
            ps.executeUpdate();
        }
    }

    private static void saveFunctionDeepDescription(int functionId, String description, String model) throws SQLException {
        ensureFunctionDeepDescriptionsTable();
        String sql = """
                INSERT INTO function_deep_descriptions(function_id, description, model, updated_at)
                VALUES (?, ?, ?, CURRENT_TIMESTAMP)
                ON CONFLICT(function_id) DO UPDATE SET
                    description = excluded.description,
                    model = excluded.model,
                    updated_at = CURRENT_TIMESTAMP
                """;
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, functionId);
            ps.setString(2, description);
            ps.setString(3, model);
            ps.executeUpdate();
        }
    }

    private static void ensureFunctionDeepDescriptionsTable() throws SQLException {
        String sql = """
                CREATE TABLE IF NOT EXISTS function_deep_descriptions (
                    function_id BIGINT PRIMARY KEY,
                    description TEXT NOT NULL,
                    model       TEXT,
                    updated_at  TIMESTAMPTZ DEFAULT NOW()
                )
                """;
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             java.sql.Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static boolean isDeepAnalysisMode(String mode) {
        return "deep".equalsIgnoreCase(mode) || "full".equalsIgnoreCase(mode);
    }

    private static String requestOllamaFunctionDescription(String baseUrl, String model, JSONObject function, String code, boolean deep)
            throws IOException, InterruptedException {
        baseUrl = baseUrl.replaceAll("/+$", "");
        String prompt = deep ? buildDeepAnalysisPrompt(function, code) : """
                Ты анализируешь отдельный метод 1С BSL для аналитика.
                Дай краткое описание метода на русском языке: 4-7 предложений.
                Опиши назначение, входную/выходную логику, важные вызовы и возможные риски.
                Не пересказывай каждую строку. Не используй Markdown-таблицы.

                Метод: %s
                Тип метода: %s
                Модуль: %s
                Файл: %s
                Строки: %s-%s

                Код:
                ```bsl
                %s
                ```
                """.formatted(
                function.optString("qualified_name", function.optString("function_name")),
                function.optString("function_type"),
                function.optString("module_title", function.optString("module_type")),
                function.optString("file_path"),
                function.opt("start_line"),
                function.opt("end_line"),
                code);
        JSONObject body = new JSONObject()
                .put("model", model)
                .put("stream", false)
                .put("messages", new org.json.JSONArray()
                        .put(new JSONObject()
                                .put("role", "user")
                                .put("content", prompt)));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/chat"))
                .timeout(java.time.Duration.ofSeconds(deep ? 300 : 120))
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response;
        try {
            response = HttpClient.newHttpClient()
                    .send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.ConnectException e) {
            throw new IOException("Не удалось подключиться к Ollama по адресу " + baseUrl
                    + ". Проверьте, что сервис Ollama запущен и URL доступен из backend MetaVision.", e);
        } catch (java.net.http.HttpTimeoutException e) {
            throw new IOException("Ollama не ответила за " + (deep ? 300 : 120) + " секунд по адресу " + baseUrl, e);
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("Ollama вернула HTTP " + response.statusCode() + ": " + response.body());
        }
        JSONObject json = new JSONObject(response.body());
        String content = json.optJSONObject("message") != null
                ? json.getJSONObject("message").optString("content", "")
                : json.optString("response", "");
        content = content.replaceAll("(?s)<think>.*?</think>", "").trim();
        if (content.isBlank()) {
            throw new IOException("Ollama вернула пустое описание");
        }
        return content;
    }

    private static String buildDeepAnalysisPrompt(JSONObject function, String code) {
        return """
                Ты старший аналитик и разработчик 1С. Выполни глубокий анализ одного метода BSL на русском языке.

                Требования к ответу:
                - пиши развернуто, но по делу;
                - используй Markdown с короткими разделами;
                - отдельно и подробно разбери логику каждого запроса 1С, если запросы есть;
                - объясняй бизнес-смысл условий, параметров, виртуальных таблиц, соединений, группировок и временных таблиц;
                - если текст запроса собирается динамически, явно укажи, какие части видны, а какие нельзя доказать из кода;
                - отделяй факты из кода от предположений;
                - не выдумывай объекты и поля, которых нет в коде.

                Структура:
                1. Назначение метода.
                2. Входные данные и возвращаемый результат.
                3. Пошаговая логика выполнения.
                4. Анализ запросов:
                   - источник данных;
                   - параметры и отборы;
                   - что выбирается;
                   - как результат используется в BSL;
                   - возможные риски производительности или корректности.
                5. Внешние вызовы и зависимости.
                6. Побочные эффекты и изменение данных.
                7. Риски, граничные случаи и что проверить при доработке.

                Метод: %s
                Тип метода: %s
                Модуль: %s
                Файл: %s
                Строки: %s-%s

                Код:
                ```bsl
                %s
                ```
                """.formatted(
                function.optString("qualified_name", function.optString("function_name")),
                function.optString("function_type"),
                function.optString("module_title", function.optString("module_type")),
                function.optString("file_path"),
                function.opt("start_line"),
                function.opt("end_line"),
                code);
    }

    private static void handleDownload(HttpExchange exchange) throws IOException {
        File output = resolveOutputFile();
        if (output == null) {
            send(exchange, 404, "text/plain; charset=utf-8", "No output file");
            return;
        }
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().add("Content-Disposition", "attachment; filename=\"analysis.json\"");
        exchange.sendResponseHeaders(200, output.length());
        try (OutputStream os = exchange.getResponseBody()) {
            Files.copy(output.toPath(), os);
        }
    }

    private static File resolveOutputFile() {
        File explicit = fileIfExists(lastOutputPath);
        if (explicit != null) {
            return explicit;
        }

        String envOutput = System.getenv("METAVISION_OUTPUT");
        File fromEnv = fileIfExists(envOutput);
        if (fromEnv != null) {
            lastOutputPath = fromEnv.getPath();
            return fromEnv;
        }

        File defaultOutput = fileIfExists(DEFAULT_OUTPUT_PATH);
        if (defaultOutput != null) {
            lastOutputPath = defaultOutput.getPath();
            return defaultOutput;
        }

        return null;
    }

    private static File fileIfExists(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        File file = new File(path);
        return file.isFile() ? file : null;
    }

    /** Путь к выгрузке по умолчанию для текущего проекта (база): берём source_path проекта. */
    private static String defaultSourceForCurrentSlug() {
        try {
            String slug = DatabaseRegistry.getCurrentSlugOrDefault();
            String sourcePath = DatabaseRegistry.entry(slug).sourcePath();
            if (sourcePath != null && !sourcePath.isBlank()) {
                return sourcePath;
            }
        } catch (RuntimeException ignored) {
            // нет проекта/реестра — используем общие значения по умолчанию
        }
        return firstNonBlank(lastSourcePath, DatabaseRegistry.projectsDir());
    }

    private static File validateSourceDirectory(String source) {
        File sourceDir = validatePathInsideAnyBase(source, ALLOWED_SOURCE_BASE, "source");
        File configurationXml = new File(sourceDir, "Configuration.xml");
        if (!sourceDir.isDirectory() || !configurationXml.isFile()) {
            throw new IllegalArgumentException("Не найдена папка выгрузки с Configuration.xml: "
                    + sourceDir.getAbsolutePath());
        }
        return sourceDir;
    }

    private static File validateOutputFile(String out) {
        File output = validatePathInsideBase(out, ALLOWED_OUTPUT_BASE, "out");
        File parent = output.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) {
            throw new IllegalArgumentException("Не удалось подготовить папку результата: "
                    + (parent == null ? output.getAbsolutePath() : parent.getAbsolutePath()));
        }
        return output;
    }

    /** Проверяет, что путь находится внутри одной из разрешённых базовых папок (CSV в baseValue). */
    private static File validatePathInsideAnyBase(String value, String baseValue, String parameterName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(parameterName + " is required");
        }
        List<String> bases = new ArrayList<>();
        for (String part : baseValue.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                bases.add(trimmed);
            }
        }
        if (bases.isEmpty()) {
            bases.add(baseValue);
        }
        try {
            File target = new File(value).getCanonicalFile();
            Path targetPath = target.toPath().toAbsolutePath().normalize();
            for (String base : bases) {
                File baseFile = new File(base).getCanonicalFile();
                Path basePath = baseFile.toPath().toAbsolutePath().normalize();
                if (targetPath.startsWith(basePath)) {
                    return target;
                }
            }
            throw new IllegalArgumentException(parameterName + " должен находиться внутри одной из папок ["
                    + baseValue + "]: " + target.getAbsolutePath());
        } catch (IOException e) {
            throw new IllegalArgumentException("Не удалось проверить путь " + parameterName + ": " + e.getMessage(), e);
        }
    }

    private static File validatePathInsideBase(String value, String baseValue, String parameterName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(parameterName + " is required");
        }
        try {
            File base = new File(baseValue).getCanonicalFile();
            File target = new File(value).getCanonicalFile();
            Path basePath = base.toPath().toAbsolutePath().normalize();
            Path targetPath = target.toPath().toAbsolutePath().normalize();
            if (!targetPath.startsWith(basePath)) {
                throw new IllegalArgumentException(parameterName + " должен находиться внутри "
                        + base.getAbsolutePath() + ": " + target.getAbsolutePath());
            }
            return target;
        } catch (IOException e) {
            throw new IllegalArgumentException("Не удалось проверить путь " + parameterName + ": " + e.getMessage(), e);
        }
    }

    private static Map<String, String> parseForm(HttpExchange exchange) throws IOException {
        String body = readRequestBody(exchange);
        Map<String, String> result = new HashMap<>();
        if (body.isBlank()) return result;
        for (String pair : body.split("&")) {
            int idx = pair.indexOf('=');
            String key = idx >= 0 ? pair.substring(0, idx) : pair;
            String value = idx >= 0 ? pair.substring(idx + 1) : "";
            result.put(urlDecode(key), urlDecode(value));
        }
        return result;
    }

    private static Map<String, String> parseQuery(HttpExchange exchange) {
        Map<String, String> result = new HashMap<>();
        String rawQuery = exchange.getRequestURI().getRawQuery();
        if (rawQuery == null || rawQuery.isBlank()) {
            return result;
        }
        for (String pair : rawQuery.split("&")) {
            int idx = pair.indexOf('=');
            String key = idx >= 0 ? pair.substring(0, idx) : pair;
            String value = idx >= 0 ? pair.substring(idx + 1) : "";
            result.put(urlDecode(key), urlDecode(value));
        }
        return result;
    }

    private static org.json.JSONArray queryRows(String sql, Object... params) throws SQLException {
        org.json.JSONArray rows = new org.json.JSONArray();
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                java.sql.ResultSetMetaData meta = rs.getMetaData();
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
            if (isMissingTable(e)) {
                return rows;
            }
            throw e;
        }
        return rows;
    }

    private static long queryLong(String sql, Object... params) throws SQLException {
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0;
            }
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                return 0;
            }
            throw e;
        }
    }

    private static JSONObject readSummary() throws SQLException {
        JSONObject summary = new JSONObject();
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             java.sql.Statement statement = conn.createStatement()) {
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

    private static JSONObject readPersistedSummary() throws SQLException {
        ensureAnalysisSummaryTable();
        JSONObject summary = new JSONObject();
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             java.sql.PreparedStatement ps = conn.prepareStatement(
                     "SELECT metric, value FROM analysis_summary");
             java.sql.ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                summary.put(rs.getString("metric"), rs.getLong("value"));
            }
        }
        for (String key : SUMMARY_KEYS) {
            if (!summary.has(key)) {
                return null;
            }
        }
        return summary;
    }

    private static void savePersistedSummary(JSONObject summary) throws SQLException {
        ensureAnalysisSummaryTable();
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             java.sql.PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO analysis_summary(metric, value, updated_at)
                     VALUES (?, ?, CURRENT_TIMESTAMP)
                     ON CONFLICT(metric) DO UPDATE SET
                         value = excluded.value,
                         updated_at = CURRENT_TIMESTAMP
                     """)) {
            conn.setAutoCommit(false);
            for (String key : SUMMARY_KEYS) {
                ps.setString(1, key);
                ps.setLong(2, summary.optLong(key, 0));
                ps.addBatch();
            }
            ps.executeBatch();
            conn.commit();
        }
    }

    private static void ensureAnalysisSummaryTable() throws SQLException {
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             java.sql.Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS analysis_summary (
                        metric     TEXT PRIMARY KEY,
                        value      BIGINT NOT NULL,
                        updated_at TIMESTAMPTZ DEFAULT NOW()
                    )
                    """);
        }
    }

    private static void triggerSummaryRefresh() {
        synchronized (LOCK) {
            if (summaryRefreshInProgress) {
                return;
            }
            summaryRefreshInProgress = true;
        }
        BACKGROUND_EXECUTOR.submit(() -> {
            try {
                JSONObject summary = readSummary();
                savePersistedSummary(summary);
                summaryCache = summary;
                summaryCacheUpdatedAtMs = System.currentTimeMillis();
            } catch (Exception e) {
                addLog("⚠️ Summary refresh failed: " + errorMessage(e));
            } finally {
                synchronized (LOCK) {
                    summaryRefreshInProgress = false;
                }
            }
        });
    }

    private static long scalarLong(java.sql.Statement statement, String sql) throws SQLException {
        try (java.sql.ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (SQLException e) {
            if (isMissingTable(e)) {
                return 0;
            }
            throw e;
        }
    }

    private static void ensureMetadataTables() {
        SQLException lastError = null;
        for (int attempt = 1; attempt <= METADATA_INIT_MAX_ATTEMPTS; attempt++) {
            try {
                DatabaseRegistry.ensurePhysicalDatabase(DatabaseRegistry.getDefaultSlug());
                MetadataDbManager.initializeMetadataTables();
                addLog("✅ Таблицы БД инициализированы");
                return;
            } catch (RuntimeException e) {
                lastError = new SQLException(e.getMessage(), e);
                if (attempt >= METADATA_INIT_MAX_ATTEMPTS) {
                    break;
                }
                addLog("⚠️ Не удалось инициализировать таблицы, попытка "
                        + attempt + "/" + METADATA_INIT_MAX_ATTEMPTS + ": "
                        + errorMessage(e) + ". Повтор через "
                        + METADATA_INIT_RETRY_DELAY_MS + " мс.");
                try {
                    Thread.sleep(METADATA_INIT_RETRY_DELAY_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    addLog("⚠️ Инициализация таблиц прервана");
                    return;
                }
            } catch (SQLException e) {
                lastError = e;
                if (attempt >= METADATA_INIT_MAX_ATTEMPTS) {
                    break;
                }
                addLog("⚠️ Не удалось инициализировать таблицы, попытка "
                        + attempt + "/" + METADATA_INIT_MAX_ATTEMPTS + ": "
                        + errorMessage(e) + ". Повтор через "
                        + METADATA_INIT_RETRY_DELAY_MS + " мс.");
                try {
                    Thread.sleep(METADATA_INIT_RETRY_DELAY_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    addLog("⚠️ Инициализация таблиц прервана");
                    return;
                }
            }
        }
        if (lastError != null) {
            addLog("⚠️ Не удалось инициализировать таблицы после "
                    + METADATA_INIT_MAX_ATTEMPTS + " попыток: " + errorMessage(lastError));
        }
    }

    private static void ensureInteractiveIndexes() throws SQLException {
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             java.sql.Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_objects_type_name ON metadata_objects(object_type, object_name)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_objects_full_name ON metadata_objects(full_name)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_modules_object_id ON metadata_modules(object_id)");
        }
    }

    private static boolean isMissingTable(SQLException e) {
        String message = e.getMessage();
        return message != null && (message.toLowerCase().contains("no such table")
                || message.toLowerCase().contains("does not exist")
                || message.toLowerCase().contains("relation"));
    }

    private static String errorMessage(Exception e) {
        String message = e.getMessage();
        if (message != null && !message.isBlank()) {
            return message;
        }
        return e.getClass().getSimpleName();
    }

    private static String moduleOwnerExpression(String alias) {
        return "CASE WHEN " + alias + ".module_type = 'Form' "
                + "AND COALESCE(" + alias + ".module_name, '') <> '' "
                + "THEN " + alias + ".object_full_name || '.' || " + alias + ".module_name "
                + "WHEN " + alias + ".module_type = 'Command' "
                + "AND COALESCE(" + alias + ".module_name, '') <> '' "
                + "THEN " + alias + ".object_full_name || '.' || " + alias + ".module_name "
                + "ELSE " + alias + ".object_full_name END";
    }

    private static String moduleTitleExpression(String alias) {
        return "CASE " + alias + ".module_type "
                + "WHEN 'Object' THEN 'Модуль объекта' "
                + "WHEN 'Manager' THEN 'Модуль менеджера' "
                + "WHEN 'Module' THEN 'Модуль' "
                + "WHEN 'RecordSet' THEN 'Модуль набора записей' "
                + "WHEN 'Form' THEN 'Форма: ' || COALESCE(" + alias + ".module_name, 'Без имени') "
                + "WHEN 'Command' THEN 'Команда: ' || COALESCE(" + alias + ".module_name, 'Без имени') "
                + "ELSE " + alias + ".module_type END";
    }

    private static JSONObject readJsonRequest(HttpExchange exchange) throws IOException {
        String body = readRequestBody(exchange);
        if (body.isBlank()) {
            return new JSONObject();
        }
        return new JSONObject(body);
    }

    private static String readRequestBody(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readNBytes(REQUEST_BODY_MAX_BYTES + 1);
        if (body.length > REQUEST_BODY_MAX_BYTES) {
            throw new IOException("Request body exceeds " + REQUEST_BODY_MAX_BYTES + " bytes");
        }
        return new String(body, StandardCharsets.UTF_8);
    }

    private static String urlDecode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static int parsePositiveInt(String value, int defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value);
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static int parsePageLimit(Map<String, String> query, int defaultValue, int maxValue) {
        return Math.min(parsePositiveInt(query.get("limit"), defaultValue), maxValue);
    }

    private static int parsePageOffset(Map<String, String> query) {
        return Math.max(0, parsePositiveInt(query.get("offset"), 0));
    }

    private static int parseOptionalInt(Object value, int defaultValue) {
        if (value == null || value == JSONObject.NULL) {
            return defaultValue;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        return parsePositiveInt(String.valueOf(value), defaultValue);
    }

    private static boolean parseOptionalBoolean(Object value, boolean defaultValue) {
        if (value == null || value == JSONObject.NULL) {
            return defaultValue;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        String text = String.valueOf(value).trim();
        if (text.isBlank()) {
            return defaultValue;
        }
        if ("1".equals(text) || "true".equalsIgnoreCase(text) || "yes".equalsIgnoreCase(text)) {
            return true;
        }
        if ("0".equals(text) || "false".equalsIgnoreCase(text) || "no".equalsIgnoreCase(text)) {
            return false;
        }
        return defaultValue;
    }

    private static int computePageTargetRows(int offset, int limit, int maxRows) {
        long rawTarget = (long) offset + limit + 1L;
        long bounded = Math.max(1L, Math.min(rawTarget, maxRows));
        return (int) bounded;
    }

    private static JSONObject pagedItemsResponse(JSONArray rows, int limit, int offset) {
        boolean hasMore = rows.length() > limit;
        if (hasMore) {
            rows.remove(rows.length() - 1);
        }
        int nextOffset = offset + rows.length();
        return new JSONObject()
                .put("items", rows)
                .put("limit", limit)
                .put("offset", offset)
                .put("hasMore", hasMore)
                .put("nextOffset", hasMore ? nextOffset : JSONObject.NULL);
    }

    private static JSONObject keysetItemsResponse(JSONArray rows, int limit, int afterId) {
        boolean hasMore = rows.length() > limit;
        if (hasMore) {
            rows.remove(rows.length() - 1);
        }
        int nextAfterId = afterId;
        if (!rows.isEmpty()) {
            nextAfterId = rows.getJSONObject(rows.length() - 1).optInt("id", afterId);
        }
        return new JSONObject()
                .put("items", rows)
                .put("limit", limit)
                .put("afterId", afterId)
                .put("hasMore", hasMore)
                .put("nextOffset", JSONObject.NULL)
                .put("nextAfterId", hasMore ? nextAfterId : JSONObject.NULL);
    }

    private static JSONArray sliceItems(JSONArray source, int offset, int length) {
        JSONArray result = new JSONArray();
        if (offset >= source.length() || length <= 0) {
            return result;
        }
        int to = Math.min(source.length(), offset + length);
        for (int i = offset; i < to; i++) {
            result.put(source.get(i));
        }
        return result;
    }

    private static int parseRequiredInt(String value, String name) {
        if (value == null || value.isBlank() || "null".equalsIgnoreCase(value)) {
            throw new IllegalArgumentException(name + " is required");
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be numeric");
        }
    }

    private static String graphKey(Map<String, String> query, String keyParam, String typeParam, String idParam) {
        String directKey = firstNonBlank(query.get(keyParam));
        if (directKey != null) {
            return directKey;
        }
        String type = firstNonBlank(query.get(typeParam));
        String id = firstNonBlank(query.get(idParam));
        if (type == null || id == null) {
            throw new IllegalArgumentException(keyParam + " or " + typeParam + "/" + idParam + " is required");
        }
        String normalizedType = type.toLowerCase(Locale.ROOT);
        if (!Set.of("object", "function", "field", "form", "subscription").contains(normalizedType)) {
            throw new IllegalArgumentException(typeParam + " must be object, function, field, form or subscription");
        }
        try {
            long numericId = Long.parseLong(id);
            return normalizedType + ":" + numericId;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(idParam + " must be numeric");
        }
    }

    private static String resolveGraphSeedKey(Map<String, String> query) {
        String directKey = firstNonBlank(query.get("key"), query.get("seed"));
        if (directKey != null) {
            return directKey;
        }
        String objectId = firstNonBlank(query.get("objectId"), query.get("id"));
        if (objectId != null) {
            try {
                return "object:" + Long.parseLong(objectId);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("objectId must be numeric");
            }
        }
        return graphKey(query, "key", "seedType", "seedId");
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank() && !"null".equalsIgnoreCase(value)
                    && !"undefined".equalsIgnoreCase(value)) {
                return value;
            }
        }
        return null;
    }

    private static String envOrDefault(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static void redirect(HttpExchange exchange, String location) throws IOException {
        addCorsHeaders(exchange);
        exchange.getResponseHeaders().add("Location", location);
        exchange.sendResponseHeaders(303, -1);
        exchange.close();
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        addCorsHeaders(exchange);
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void sendJson(HttpExchange exchange, int status, JSONObject body) throws IOException {
        send(exchange, status, "application/json; charset=utf-8", body.toString(2));
    }

    private static void addCorsHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", ALLOWED_ORIGIN);
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type, Authorization, X-MetaVision-Token");
    }

    private static boolean authorizeDestructiveRequest(HttpExchange exchange) {
        String headerToken = firstNonBlank(
                exchange.getRequestHeaders().getFirst("X-MetaVision-Token"),
                bearerToken(exchange.getRequestHeaders().getFirst("Authorization")));
        return authorizeProvidedToken(headerToken);
    }

    private static boolean authorizeProvidedToken(String providedToken) {
        if (AUTH_DISABLED) {
            return true;
        }
        if (API_TOKEN.isBlank()) {
            return false;
        }
        String token = providedToken == null ? "" : providedToken.trim();
        if (token.isBlank()) {
            return false;
        }
        return API_TOKEN.equals(token);
    }

    private static String bearerToken(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            return "";
        }
        String prefix = "Bearer ";
        return authorization.regionMatches(true, 0, prefix, 0, prefix.length())
                ? authorization.substring(prefix.length()).trim()
                : "";
    }

    private static void addLog(String message) {
        if (message != null && message.startsWith("file_queue=")) {
            updateFileQueueStatus(message.substring("file_queue=".length()));
            return;
        }
        synchronized (LOCK) {
            LOG.add(message);
            while (LOG.size() > 400) {
                LOG.poll();
            }
        }
    }

    private static void updateFileQueueStatus(String rawJson) {
        try {
            fileQueueStatus = new JSONObject(rawJson);
        } catch (Exception e) {
            synchronized (LOCK) {
                LOG.add("file_queue parse error: " + e.getMessage());
            }
        }
    }

    private static void clearLog() {
        synchronized (LOCK) {
            LOG.clear();
        }
    }

    private static String currentLog() {
        synchronized (LOCK) {
            return String.join(System.lineSeparator(), LOG);
        }
    }

    private static String escapeHtml(String value) {
        if (value == null) return "";
        return value
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static int parsePort(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) {
                return Integer.parseInt(args[i + 1]);
            }
        }
        String envPort = System.getenv("PORT");
        return envPort == null || envPort.isBlank() ? 8080 : Integer.parseInt(envPort);
    }

    private static void handleApiDiagnostics(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        String file = query.getOrDefault("file", "").trim();
        String code = query.getOrDefault("code", "").trim();
        String severity = query.getOrDefault("severity", "").trim();
        StringBuilder sql = new StringBuilder("""
            SELECT file_path, code, message, severity, start_line, start_col, end_line, end_col
            FROM diagnostics_results WHERE 1=1
            """);
        List<Object> params = new ArrayList<>();
        if (!file.isBlank()) {
            sql.append(" AND file_path ILIKE ?");
            params.add("%" + file + "%");
        }
        if (!code.isBlank()) {
            sql.append(" AND code = ?");
            params.add(code);
        }
        if (!severity.isBlank()) {
            sql.append(" AND severity ILIKE ?");
            params.add("%" + severity + "%");
        }
        sql.append(" ORDER BY severity, file_path, start_line LIMIT 500");
        try {
            sendJson(exchange, 200, new JSONObject().put("items", queryRows(sql.toString(), params.toArray())));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiDataflow(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        String file = query.getOrDefault("file", "").trim();
        String method = query.getOrDefault("method", "").trim();
        try {
            if (file.isBlank()) {
                sendJson(exchange, 200, new JSONObject().put("items", queryRows(
                        "SELECT file_path, method_name, analysis_kind, block_count, detail FROM dataflow_results ORDER BY file_path, method_name LIMIT 500")));
                return;
            }
            sendJson(exchange, 200, new JSONObject().put("items", queryRows("""
                SELECT file_path, method_name, analysis_kind, block_count, detail
                FROM dataflow_results
                WHERE file_path ILIKE ? AND ($2 = '' OR method_name ILIKE $2)
                ORDER BY analysis_kind
                """, "%" + file + "%", "%" + method + "%")));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiCallgraphCentrality(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        JSONObject payload = new JSONObject();
        try {
            payload.put("nodes", queryRows("""
                SELECT node_id, in_degree, out_degree, betweenness, centrality_score
                FROM call_graph_enhanced ORDER BY centrality_score DESC LIMIT 1000
                """));
            payload.put("edges", queryRows("""
                SELECT from_id, to_id, kind, crosses_client_to_server
                FROM call_graph_enhanced_edges LIMIT 3000
                """));
            sendJson(exchange, 200, payload);
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiCallgraphEvents(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        String kind = query.getOrDefault("kind", "").trim();
        StringBuilder sql = new StringBuilder("""
            SELECT file_path, event_kind, handler_name, target_name, detail
            FROM call_graph_events WHERE 1=1
            """);
        List<Object> params = new ArrayList<>();
        if (!kind.isBlank()) {
            sql.append(" AND event_kind = ?");
            params.add(kind);
        }
        sql.append(" ORDER BY file_path, event_kind LIMIT 500");
        try {
            sendJson(exchange, 200, new JSONObject().put("items", queryRows(sql.toString(), params.toArray())));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiTypeInfo(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        String file = query.getOrDefault("file", "").trim();
        String owner = query.getOrDefault("owner", "").trim();
        StringBuilder sql = new StringBuilder("""
            SELECT file_path, owner_name, symbol_kind, symbol_id, type_name, narrowed
            FROM type_info WHERE 1=1
            """);
        List<Object> params = new ArrayList<>();
        if (!file.isBlank()) {
            sql.append(" AND file_path ILIKE ?");
            params.add("%" + file + "%");
        }
        if (!owner.isBlank()) {
            sql.append(" AND owner_name ILIKE ?");
            params.add("%" + owner + "%");
        }
        sql.append(" ORDER BY file_path, owner_name LIMIT 500");
        try {
            sendJson(exchange, 200, new JSONObject().put("items", queryRows(sql.toString(), params.toArray())));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiDiagnosticsSarif(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        String sourcePath = System.getenv("METAVISION_SOURCE_DIR");
        if (sourcePath == null || sourcePath.isBlank()) {
            sendJson(exchange, 400, new JSONObject().put("error", "METAVISION_SOURCE_DIR is not set"));
            return;
        }
        try {
            String sarif = RustSemanticAnalysis.runDiagnosticsSarif(sourcePath);
            exchange.getResponseHeaders().set("Content-Type", "application/sarif+json; charset=utf-8");
            byte[] body = sarif.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (var os = exchange.getResponseBody()) {
                os.write(body);
            }
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }

    private static void handleApiHybridSearch(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, new JSONObject().put("error", "Method not allowed"));
            return;
        }
        Map<String, String> query = parseQuery(exchange);
        String text = query.getOrDefault("query", "").trim();
        int limit = 40;
        try {
            limit = Integer.parseInt(query.getOrDefault("limit", "40"));
        } catch (NumberFormatException ignored) {
        }
        try {
            sendJson(exchange, 200, new JSONObject().put("items", SemanticSearchService.hybridSearch(text, limit)));
        } catch (Exception e) {
            sendJson(exchange, 500, new JSONObject().put("error", e.getMessage()));
        }
    }
}
