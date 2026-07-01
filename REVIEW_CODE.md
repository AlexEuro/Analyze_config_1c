# MetaVision — Comprehensive Code Review

**Reviewer:** Automated Code Review  
**Date:** 2026-05-05  
**Scope:** All source files — Java backend, Rust parser, Next.js frontend, Docker/infra  
**Total files reviewed:** 75+ source files

---

## Summary

| Severity | Count |
|----------|-------|
| CRITICAL | 8     |
| HIGH     | 10    |
| MEDIUM   | 12    |
| LOW      | 10    |

---

## CRITICAL Findings

### C-01: Plaintext Database Credentials Committed to Git
- **File:** `.env:3`
- **Severity:** CRITICAL
- The `.env` file contains real database credentials and is tracked in git:
  ```
  METAVISION_DB_PASSWORD=751480
  METAVISION_DB_USER=alex
  METAVISION_PARSER_DB_URL=postgres://alex:751480@192.168.0.116:5432/metavision
  ```
- **Fix:** Add `.env` to `.gitignore` immediately. Rotate all exposed credentials. Use `.env.example` only for documentation. Consider using Docker secrets or a vault.

### C-02: Authentication Disabled by Default
- **File:** `AnalysisWebServer.java:44,2076`
- **Severity:** CRITICAL
- `API_TOKEN` defaults to empty string. `authorizeDestructiveRequest()` returns `true` when token is blank, meaning **all destructive endpoints** (`/api/analyze`, `/api/reprocess-object`) are completely unauthenticated by default:
  ```java
  private static final String API_TOKEN = envOrDefault("METAVISION_API_TOKEN", "");
  // ...
  if (API_TOKEN.isBlank()) {
      return true; // AUTH BYPASSED
  }
  ```
- In production Docker, if `METAVISION_API_TOKEN` is not set, anyone with network access can trigger analysis, reprocess objects, or modify the database.
- **Fix:** Generate a secure random token by default. Require explicit opt-out with `METAVISION_API_TOKEN=disabled` if auth is intentionally disabled.

### C-03: Hardcoded Internal IP Address for Ollama
- **File:** `AnalysisWebServer.java:41`
- **Severity:** CRITICAL
- ```java
  private static final String DEEP_ANALYSIS_OLLAMA_URL = "http://192.168.1.116:11434";
  ```
- This is a hardcoded internal IP that leaks network topology. If deployed elsewhere, deep analysis will silently fail or hit the wrong host.
- **Fix:** Use only environment variables with no hardcoded fallback IP: `envOrDefault("OLLAMA_DEEP_BASE_URL", "http://localhost:11434")`.

### C-04: Path Traversal in Analysis Source Parameter
- **File:** `AnalysisWebServer.java:164,211`
- **Severity:** CRITICAL
- The `source` parameter from both the form POST and JSON API is passed directly to `runAnalysis()` which creates `new File(source)` and walks the filesystem. An attacker could provide `source=../../etc` to read arbitrary directories:
  ```java
  String source = request.optString("source", "/config");
  // ...
  File sourceDir = new File(source);
  ```
- The only validation is checking for `Configuration.xml` existence, but the attacker controls the entire path.
- **Fix:** Validate that `source` is within an allowed base directory (e.g., `/config`). Use `file.getCanonicalPath().startsWith(allowedBase)`.

### C-05: XSS via Unsanitized Ollama Response
- **File:** `AnalysisWebServer.java:1594-1657` (rendered in `page.tsx:960-1001`)
- **Severity:** CRITICAL
- The Ollama LLM response is stored verbatim in the database and returned to the frontend. The frontend renders the `description` field as text content, but the LLM prompt explicitly requests "Markdown" output (`buildDeepAnalysisPrompt`), which could contain `<script>` tags or `javascript:` URIs if the model is manipulated. The `ts_headline` in full-text search wraps matches in `<mark>` tags which are rendered raw in the frontend search results.
- **Fix:** Sanitize the LLM response before storing. On the frontend, use a Markdown renderer with XSS sanitization (e.g., `dompurify` + `react-markdown`) instead of raw text rendering.

### C-06: CORS Allows Single Origin but No OPTIONS Handling
- **File:** `AnalysisWebServer.java:2061-2063`
- **Severity:** CRITICAL
- CORS headers are set on `send()`, but there is **no OPTIONS preflight handler**. The `HttpServer` context handlers only check for GET/POST methods. A browser making a cross-origin request with `Content-Type: application/json` will send an OPTIONS preflight, which gets no CORS headers and returns 405, **blocking all API calls from the frontend** in cross-origin setups.
- **Fix:** Add a preflight handler or filter that responds to OPTIONS requests with proper CORS headers and 204 status.

### C-07: ThreadLocal Connection Leak in CodeAnalysisEngine_base
- **File:** `CodeAnalysisEngine_base.java:24-33`
- **Severity:** CRITICAL
- `ThreadLocal<Connection>` is used for the thread pool, but connections are created per-thread and only closed in `closeThreadConnection()` which is called once in `finally`. If the thread pool creates new threads (which it does — `Executors.newFixedThreadPool`), threads that are recycled get new connections, but the old connections from `parseModuleFunctions` (line 544) which calls `DBPathHelper.getConnection()` directly are **never closed**:
  ```java
  private List<FunctionData> parseModuleFunctions(int moduleId) {
      // ...
      try (Connection conn = DBPathHelper.getConnection()) {  // NEW connection per call
          // ...
      }
  }
  ```
- Each call to `parseModuleFunctions` opens a new connection from the pool thread. With 1000+ modules and 4-8 threads, this creates thousands of connections that may exhaust the PostgreSQL `max_connections` limit.
- **Fix:** Use a proper connection pool (HikariCP) instead of `DriverManager.getConnection()`. Remove ThreadLocal pattern.

### C-08: No Connection Pooling — Every Request Opens a New Connection
- **File:** `DBPathHelper.java:116-118`, `AnalysisWebServer.java:1779-1805`
- **Severity:** CRITICAL
- Every HTTP request handler calls `queryRows()` which calls `DBPathHelper.getConnection()` → `DriverManager.getConnection()`. Under concurrent load, this will:
  1. Exhaust PostgreSQL connections (`max_connections` default is 100)
  2. Slow down every request due to TCP handshake + SSL + auth per connection
  3. Cause connection failures during analysis when background threads also open connections
- **Fix:** Use HikariCP connection pool. Add the dependency to `build.gradle`:
  ```java
  HikariDataSource ds = new HikariDataSource();
  ds.setJdbcUrl(dbUrl);
  ds.setMaximumPoolSize(20);
  ```

---

## HIGH Findings

### H-01: N+1 Queries in Scanner_Performance
- **File:** `Scanner_Performance.java:108-117,181-257`
- For each `QueryElement` found (could be thousands), `analyzeCallChain()` calls `findAllCallersWithElementInfo()` and `countCyclesOnCallPath()` in a loop up to `MAX_CALL_CHAIN_DEPTH=100`. Each of these opens a new SQL query. This is an N+1+N pattern that will make the scanner extremely slow.
- **Fix:** Batch-load callers and cycle counts. Pre-load all call relationships into memory maps before iterating.

### H-02: Race Condition on `running` Flag
- **File:** `AnalysisWebServer.java:53,156-162,178,194-208`
- `running` is `volatile` but the check-then-set pattern (`if (running) { ... } running = true;`) is not atomic. Two concurrent `/api/analyze` requests could both see `running == false` and both set it to `true`, starting two analyses simultaneously:
  ```java
  if (running) {  // Thread A sees false, Thread B sees false
      sendJson(exchange, 409, ...);
      return;
  }
  running = true;  // Both threads set it to true
  ```
- **Fix:** Use `AtomicBoolean.compareAndSet(false, true)` for the guard.

### H-03: `handleDownload` Reads Entire File Into Memory
- **File:** `AnalysisWebServer.java:1712`
- ```java
  byte[] body = Files.readAllBytes(output.toPath());
  ```
- For large configurations, `analysis.json` can be hundreds of MB or even GB. This will cause `OutOfMemoryError`.
- **Fix:** Use streaming: `Files.copy(output.toPath(), exchange.getResponseBody())` with `sendResponseHeaders(200, output.length())`.

### H-04: FNV-1a Hash for Content Fingerprinting — High Collision Risk
- **File:** `engine.rs:333-340`
- ```rust
  fn fnv_hash(bytes: &[u8]) -> String {
      let mut hash: u64 = 0xcbf29ce484222325;
      // ...
  }
  ```
- FNV-1a 64-bit is used for content hashing. With only 64 bits and no collision resistance, two different BSL files could have the same hash, causing the incremental analysis to incorrectly skip changed files.
- **Fix:** Use SHA-256 (the Java side already does). In Rust, add `sha2` crate.

### H-05: Docker-Compose Hardcodes Local Path
- **File:** `docker-compose.yml:36`
- ```yaml
  - F:/пг/1c-src2:/config:ro
  ```
- This is a developer's local Windows path. It will not work on any other machine or OS.
- **Fix:** Use a relative path or environment variable: `${CONFIG_PATH:-./data/config}:/config:ro`

### H-06: Frontend Sends API Token Over Query String
- **File:** `page.tsx:969-972`
- ```typescript
  const response = await fetch(
    `/api/metavision/function-description?functionId=${functionId}&generate=1`,
    { cache: "no-store" }
  );
  ```
- The deep analysis endpoint (`page.tsx:992`) uses `browserBackend` directly instead of the `/api/metavision` proxy, which means:
  1. The token is not sent
  2. CORS issues in production
  3. The backend URL is exposed to the browser
- **Fix:** Route all requests through the Next.js proxy (`/api/metavision/...`). Add auth headers.

### H-07: No Input Validation for SQL LIKE Patterns
- **File:** `AnalysisWebServer.java:510-511,1099,1105`
- User input is directly used in LIKE patterns without escaping SQL wildcards:
  ```java
  params.add("%" + search + "%");
  ```
- A user searching for `%` or `_` will get unintended results. While not SQL injection (parameterized), it's a logical injection.
- **Fix:** Escape LIKE wildcards: `search.replace("%", "\\%").replace("_", "\\_")`.

### H-08: `System.gc()` Calls in Production Code
- **File:** `CodeAnalysisEngine.java:97,103,694`, `UnifiedDataLoader.java:483,702`
- Multiple explicit `System.gc()` calls. These are hints to the JVM, not commands, and can cause unnecessary full GC pauses that freeze the application.
- **Fix:** Remove all `System.gc()` calls. Let the JVM manage GC.

### H-09: Recursive `strongConnect` May Stack Overflow
- **File:** `UnifiedDataLoader.java:659-690`
- The Tarjan SCC algorithm uses recursion. For a deeply recursive call graph (depth > ~5000), this will cause a `StackOverflowError`.
- **Fix:** Convert to iterative implementation using an explicit stack.

### H-10: Unprotected Ollama Endpoint Exposes LLM to Abuse
- **File:** `AnalysisWebServer.java:1594-1657`
- The `/api/function-description` endpoint forwards user-controlled text (entire function source code) to an Ollama instance. If the Ollama URL is publicly accessible, anyone can use this as a free LLM proxy by crafting malicious function descriptions.
- **Fix:** Rate-limit the endpoint. Validate the function exists before calling Ollama. Consider requiring auth for generation.

---

## MEDIUM Findings

### M-01: God Class — AnalysisWebServer (2100+ lines)
- **File:** `AnalysisWebServer.java`
- 2134 lines with 30+ handler methods, SQL queries, HTML generation, auth, caching, and Ollama integration all in one class.
- **Fix:** Split into: `StatusHandler`, `ObjectApiHandler`, `FunctionApiHandler`, `SearchApiHandler`, `DescriptionService`, `SummaryCache`, `CorsHelper`.

### M-02: Duplicated Code Between Java and Rust DB Layers
- **Files:** `MetadataDbManager.java`, `db.rs`
- Table creation SQL, upsert logic, index creation are duplicated between Java and Rust. Schema changes must be applied in both places, risking divergence.
- **Fix:** Define schema in a single source of truth (e.g., SQL migration files). Both engines apply the same migrations.

### M-03: `MetadataDbManager.initializeMetadataTables()` Indentation Bug
- **File:** `MetadataDbManager.java:16-228`
- The `synchronized` block's closing brace is at line 228, but the code inside is indented inconsistently. The `metadataTablesInitialized = true` assignment at line 227 is inside the `try` block's scope, meaning if the table creation throws, the flag stays `false` (correct), but the `synchronized` block includes print statements at lines 20-22 that shouldn't be synchronized.
- **Fix:** Restructure for clarity. Move the initialization flag assignment to after the try-catch.

### M-04: `readJsonRequest` Reads Body Twice
- **File:** `AnalysisWebServer.java:1933-1934`
- ```java
  String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
  ```
- The `getRequestBody()` InputStream can only be read once. If called twice (e.g., in error handling), it will return empty.
- **Fix:** Cache the body after first read, or use a helper that wraps the stream.

### M-05: Frontend State Management — Entire Analysis Object Rebuilt on Every Update
- **File:** `page.tsx:312-321,332-341,363-375,397-412,483-494,503-516`
- Every data loading function rebuilds the entire `analysis` state object with spread operators, even when only one field changes. With thousands of objects, this creates excessive re-renders.
- **Fix:** Use separate state variables for each entity type, or use a state management library (Zustand, Jotai).

### M-06: `function_text_find` Duplicates Entire Function Text
- **File:** `CodeAnalysisEngine_base.java:360`, `db.rs:255`
- `function_text_find` stores the entire function text in lowercase, doubling storage for every function:
  ```java
  ps.setString(5, func.functionText != null ? func.functionText.toLowerCase() : "");
  ```
- For 100K functions averaging 2KB each, this wastes ~200MB of database storage.
- **Fix:** Use PostgreSQL `LOWER()` in queries or a functional index on `LOWER(function_text)` instead of duplicating the column.

### M-07: No Request Body Size Limit
- **File:** `AnalysisWebServer.java:1933`
- `readAllBytes()` reads the entire request body with no size limit. An attacker could send a multi-GB request body to trigger OOM.
- **Fix:** Check `Content-Length` header first and reject requests larger than a configured limit (e.g., 1MB).

### M-08: Rust `postgres` Crate Uses Synchronous Client
- **File:** `db.rs:2`, `engine.rs:231`
- ```rust
  use postgres::{Client, NoTls};
  ```
- The `postgres` crate provides a synchronous blocking client. While analysis is parallelized with Rayon, all DB writes go through a single `Client` sequentially (since `Client` is `&mut` — exclusive reference). This means the DB write phase is single-threaded.
- **Fix:** Use `tokio-postgres` for async writes, or batch inserts using `COPY` protocol for bulk data.

### M-09: `RustAnalysisEngine` Deletes Temp File Only on JVM Exit
- **File:** `RustAnalysisEngine.java:235`
- ```java
  out.deleteOnExit();
  ```
- `deleteOnExit()` only deletes when the JVM shuts down cleanly. If the process is killed, temp files accumulate.
- **Fix:** Track extracted files and delete on re-extraction. Use a shutdown hook as backup.

### M-10: `Json_escape` in Rust Is Hand-Rolled and Incomplete
- **File:** `xml_loader.rs:618-624`
- ```rust
  fn json_escape(value: &str) -> String {
      value.replace('\\', "\\\\").replace('"', "\\\"")
           .replace('\n', "\\n").replace('\r', "\\r")
  }
  ```
- Missing: tab (`\t`), backspace (`\b`), form feed (`\f`), and control characters (U+0000 through U+001F). This can produce invalid JSON.
- **Fix:** Use `serde_json` for proper JSON serialization.

### M-11: No Database Transaction Isolation for Analysis Pipeline
- **File:** `UnifiedDataLoader.java:52-141`
- The analysis pipeline runs multiple stages (load objects, load modules, link dependencies, analyze code) each with separate connections. If the process crashes mid-pipeline, the database is in an inconsistent state. The checkpoint system helps but doesn't wrap everything in a transaction.
- **Fix:** Wrap the entire pipeline in a serializable transaction, or use database-level savepoints.

### M-12: Frontend Polls Status Every 3 Seconds Unconditionally
- **File:** `page.tsx:549`
- ```typescript
  const timer = window.setInterval(() => refreshStatus().catch(() => undefined), 3000);
  ```
- This creates continuous network traffic even when idle. With multiple browser tabs open, this multiplies.
- **Fix:** Use WebSocket or SSE for status updates. At minimum, stop polling when analysis is not running.

---

## LOW Findings

### L-01: Inconsistent Naming Conventions
- **Files:** Multiple Java files
- Mix of Russian comments, English method names, Russian database column values, and Russian error messages. E.g., `Scanner_Security` scans for Russian-language BSL patterns but class names are English.
- **Fix:** Adopt consistent naming. Consider English-only for code, Russian only in user-facing strings.

### L-02: Deprecated Methods Not Removed
- **File:** `DBPathHelper.java:124-141`
- Three `@Deprecated` methods (`getDbPath`, `applyCommonPragmas`, `getSqliteJournalMode`, `isWalJournalMode`) still exist and are called in `MetadataDbManager.java:9,461-462`.
- **Fix:** Remove dead code. These appear to be SQLite migration artifacts.

### L-03: Magic Numbers
- **Files:** `AnalysisWebServer.java:39-46`, `CodeAnalysisEngine_base.java:17-21`
- `24000`, `80000`, `220`, `4000`, `120_000L`, `500`, `1000` — no explanation of why these specific values.
- **Fix:** Extract to named constants with comments explaining the choice.

### L-04: No API Versioning
- **File:** `AnalysisWebServer.java:71-95`
- All endpoints are unversioned (`/api/objects`, `/api/functions`). Any breaking change will break existing clients.
- **Fix:** Prefix with version: `/api/v1/objects`.

### L-05: Emoji in Log Messages
- **Files:** Multiple Java files
- Extensive use of emoji in `System.out.println` (e.g., `"🔴 НАЧАЛО АНАЛИЗА"`, `"✅ Готово"`). This makes log parsing and monitoring harder.
- **Fix:** Use structured logging (SLF4J) with log levels instead of emoji-prefixed println.

### L-06: No Health Check Endpoint
- The web server has no `/health` or `/ready` endpoint for container orchestration (Kubernetes liveness/readiness probes).
- **Fix:** Add `/health` returning 200 when the server is up and DB is reachable.

### L-07: Frontend `page.tsx` Is 2000+ Lines
- **File:** `page.tsx`
- A single React component file with ~2000 lines containing multiple sub-components, API helpers, and UI logic.
- **Fix:** Extract into separate files: `hooks/useApi.ts`, `components/AnalyzerTab.tsx`, `components/WorkbenchTab.tsx`, etc.

### L-08: No Unit Tests for Java Backend
- No test directory or test files found for the Java backend. The critical analysis pipeline, SQL generation, and security scanning have zero test coverage.
- **Fix:** Add JUnit 5 tests for core logic, especially `Scanner_Security`, `CodeAnalysisEngine_base`, and API request parsing.

### L-09: Rust Tests Only Cover Happy Path
- **File:** `bsl_analyzer.rs:360-399`
- Only two tests exist, both testing basic parsing. No tests for edge cases: empty modules, deeply nested structures, malformed source, or binary content.
- **Fix:** Add property-based tests and edge case coverage.

### L-10: `build.gradle` Not Reviewed
- The `build.gradle` file was not available for review in the provided path. This may contain dependency vulnerabilities or misconfigurations.
- **Fix:** Run `./gradlew dependencyCheckAnalyze` to check for known CVEs in dependencies.

---

## Architecture Observations

### Positive Aspects
1. **Dual-engine design** (Java + Rust) is well-structured with clean `AnalysisEngine` interface
2. **Incremental analysis** via file fingerprinting avoids redundant work
3. **Tarjan's algorithm** for recursive function detection is correct
4. **Docker multi-stage build** is properly done (Rust → Java → JRE)
5. **Cascading truncation** for recursive dependency queries prevents runaway queries
6. **Checkpoint/resume system** allows partial analysis restart

### Architectural Concerns
1. **No dependency injection** — all services use static methods and mutable static state. This makes testing impossible and creates hidden coupling.
2. **Single-process architecture** — the web server, analysis engine, and DB are tightly coupled. Scaling requires rearchitecting.
3. **No async I/O** — Java's `com.sun.net.httpserver` is synchronous. Each request blocks a thread. Under load, the 4-thread pool will queue requests.
4. **Schema evolution** — no migration framework. Schema changes are applied via `CREATE TABLE IF NOT EXISTS` which can't handle column modifications.
5. **Full-text search uses GIN indexes** but the search API doesn't leverage PostgreSQL's full capabilities (no faceting, no highlighting context limits per scope).

---

## Priority Remediation Plan

| Priority | Finding | Effort | Impact |
|----------|---------|--------|--------|
| P0 | Rotate exposed credentials (.env) | 1h | Prevents active exploitation |
| P0 | Add HikariCP connection pool (C-08) | 4h | Prevents production outages |
| P0 | Fix auth bypass (C-02) | 2h | Prevents unauthorized access |
| P0 | Fix path traversal (C-04) | 2h | Prevents filesystem access |
| P1 | Add OPTIONS CORS handler (C-06) | 2h | Fixes frontend-backend communication |
| P1 | Fix ThreadLocal connection leak (C-07) | 3h | Prevents connection exhaustion |
| P1 | Remove hardcoded IP (C-03) | 30min | Fixes deployment portability |
| P1 | Fix race condition on `running` (H-02) | 1h | Prevents double-analysis |
| P2 | Add request body size limit (M-07) | 1h | Prevents OOM attacks |
| P2 | Fix download streaming (H-03) | 1h | Prevents OOM on large exports |
| P2 | Add `/health` endpoint (L-06) | 30min | Enables container orchestration |
| P3 | Refactor god class (M-01) | 2-3 days | Long-term maintainability |
| P3 | Add connection pool to Rust (M-08) | 1 day | Improves write throughput |
