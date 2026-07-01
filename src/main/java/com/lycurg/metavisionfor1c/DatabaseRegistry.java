package com.lycurg.metavisionfor1c;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class DatabaseRegistry {
    private static final String DATABASE_HEADER = "X-MetaVision-Database";
    private static final String DEFAULT_SLUG = "main";
    private static final ThreadLocal<String> CURRENT_SLUG = new ThreadLocal<>();
    private static final Map<String, DbEntry> ENTRIES = new LinkedHashMap<>();
    private static final Map<String, HikariDataSource> DATA_SOURCES = new ConcurrentHashMap<>();
    private static String defaultSlug = DEFAULT_SLUG;
    private static HikariDataSource registryDataSource;
    private static final Object INIT_LOCK = new Object();
    private static volatile boolean initialized;

    private DatabaseRegistry() {
    }

    public static void setCurrentSlug(String slug) {
        ensureInitialized();
        if (slug == null || slug.isBlank()) {
            CURRENT_SLUG.remove();
            return;
        }
        CURRENT_SLUG.set(slug.trim());
    }

    public static void clearCurrentSlug() {
        CURRENT_SLUG.remove();
    }

    public static String getCurrentSlugOrDefault() {
        ensureInitialized();
        String slug = CURRENT_SLUG.get();
        if (slug != null && !slug.isBlank() && ENTRIES.containsKey(slug)) {
            return slug;
        }
        return defaultSlug;
    }

    public static String resolveSlug(String requestedSlug) {
        ensureInitialized();
        if (requestedSlug == null || requestedSlug.isBlank()) {
            return getCurrentSlugOrDefault();
        }
        String slug = requestedSlug.trim();
        if (!ENTRIES.containsKey(slug)) {
            throw new IllegalArgumentException("Неизвестная база: " + slug);
        }
        return slug;
    }

    public static String databaseHeaderName() {
        return DATABASE_HEADER;
    }

    public static String getDefaultSlug() {
        ensureInitialized();
        return defaultSlug;
    }

    public static DbEntry entry(String slug) {
        ensureInitialized();
        DbEntry entry = ENTRIES.get(resolveSlug(slug));
        if (entry == null) {
            throw new IllegalArgumentException("Неизвестная база: " + slug);
        }
        return entry;
    }

    public static List<DbEntry> list() {
        ensureInitialized();
        return new ArrayList<>(ENTRIES.values());
    }

    public static JSONArray listPublicJson() {
        JSONArray result = new JSONArray();
        for (DbEntry entry : list()) {
            result.put(toPublicJson(entry));
        }
        return result;
    }

    public static JSONObject addDatabase(JSONObject payload) throws SQLException {
        ensureInitialized();
        String name = requiredString(payload, "name").trim();
        String prefix = firstNonBlank(payload.optString("prefix", ""), payload.optString("slug", "")).trim();
        if (prefix.isBlank()) {
            throw new IllegalArgumentException("prefix is required");
        }
        String normalizedPrefix = normalizePrefix(prefix);
        if (normalizedPrefix.isBlank()) {
            throw new IllegalArgumentException("Некорректный prefix");
        }
        DbEntry template = entry(defaultSlug);
        String slug = normalizedPrefix;
        String jdbcUrlRaw = firstNonBlank(payload.optString("jdbcUrl", ""),
                appendSuffixToDbUrl(template.jdbcUrl(), normalizedPrefix));
        String parserDbUrl = firstNonBlank(payload.optString("parserDbUrl", ""),
                appendSuffixToDbUrl(template.parserDbUrl(), normalizedPrefix));
        String graph = firstNonBlank(payload.optString("graph", ""),
                appendSuffixToGraph(template.graph(), normalizedPrefix));
        boolean makeDefault = payload.optBoolean("default", false);

        DbCredentials credentials = normalizeDbConfig(jdbcUrlRaw);
        DbCredentials defaults = defaultRegistryConfig();
        String dbUser = firstNonBlank(
                payload.optString("dbUser", ""),
                credentials.user(),
                template.dbUser(),
                defaults.user());
        String dbPassword = firstNonBlank(
                payload.optString("dbPassword", ""),
                credentials.password(),
                template.dbPassword(),
                defaults.password());
        String description = payload.optString("description", "");
        String sourcePath = firstNonBlank(payload.optString("sourcePath", ""), payload.optString("source", ""),
                joinPath(projectsDir(), name));

        try (Connection conn = registryConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO analysis_databases
                         (slug, display_name, jdbc_url, db_user, db_password, parser_db_url, falkordb_graph,
                          is_default, description, source_path)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                     ON CONFLICT (slug) DO UPDATE SET
                         display_name = excluded.display_name,
                         jdbc_url = excluded.jdbc_url,
                         db_user = excluded.db_user,
                         db_password = excluded.db_password,
                         parser_db_url = excluded.parser_db_url,
                         falkordb_graph = excluded.falkordb_graph,
                         is_default = excluded.is_default,
                         description = excluded.description,
                         source_path = excluded.source_path,
                         updated_at = NOW()
                     """)) {
            conn.setAutoCommit(false);
            if (makeDefault) {
                try (PreparedStatement resetDefault = conn.prepareStatement("UPDATE analysis_databases SET is_default = FALSE")) {
                    resetDefault.executeUpdate();
                }
            }
            ps.setString(1, slug);
            ps.setString(2, name);
            ps.setString(3, credentials.jdbcUrl());
            ps.setString(4, dbUser);
            ps.setString(5, dbPassword);
            ps.setString(6, parserDbUrl);
            ps.setString(7, graph);
            ps.setBoolean(8, makeDefault);
            ps.setString(9, description);
            ps.setString(10, sourcePath);
            ps.executeUpdate();
            conn.commit();
        }
        reload();
        DbEntry entry = entry(slug);
        ensureAnalysisTables(entry.slug());
        return toPublicJson(entry);
    }

    public static void deleteDatabase(String slug) throws SQLException {
        ensureInitialized();
        String normalized = resolveSlug(slug);
        if (ENTRIES.size() <= 1) {
            throw new IllegalArgumentException("Нельзя удалить единственную базу");
        }
        if (normalized.equals(defaultSlug)) {
            throw new IllegalArgumentException("Нельзя удалить базу по умолчанию. Сначала выберите другую базу по умолчанию");
        }
        try (Connection conn = registryConnection();
             PreparedStatement ps = conn.prepareStatement("DELETE FROM analysis_databases WHERE slug = ?")) {
            ps.setString(1, normalized);
            ps.executeUpdate();
        }
        closeDataSource(normalized);
        reload();
    }

    public static JSONObject setDefaultDatabase(String slug) throws SQLException {
        ensureInitialized();
        String normalized = resolveSlug(slug);
        try (Connection conn = registryConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement reset = conn.prepareStatement("UPDATE analysis_databases SET is_default = FALSE")) {
                reset.executeUpdate();
            }
            try (PreparedStatement set = conn.prepareStatement("UPDATE analysis_databases SET is_default = TRUE WHERE slug = ?")) {
                set.setString(1, normalized);
                set.executeUpdate();
            }
            conn.commit();
        }
        reload();
        return toPublicJson(entry(normalized));
    }

    public static Connection getConnection(String slug) throws SQLException {
        ensureInitialized();
        String normalized = resolveSlug(slug);
        HikariDataSource dataSource = DATA_SOURCES.computeIfAbsent(normalized, key -> createDataSource(entry(key)));
        return dataSource.getConnection();
    }

    public static void closeAll() {
        for (String slug : new ArrayList<>(DATA_SOURCES.keySet())) {
            closeDataSource(slug);
        }
        if (registryDataSource != null && !registryDataSource.isClosed()) {
            registryDataSource.close();
        }
        registryDataSource = null;
        initialized = false;
    }

    private static void ensureInitialized() {
        if (initialized) {
            return;
        }
        synchronized (INIT_LOCK) {
            if (initialized) {
                return;
            }
            DbCredentials registryCfg = defaultRegistryConfig();
            registryDataSource = createDataSource("metavision-registry", registryCfg.jdbcUrl(), registryCfg.user(), registryCfg.password());
            ensureRegistrySchema();
            try {
                loadEntriesFromRegistry();
                if (ENTRIES.isEmpty()) {
                    insertFallbackEntry();
                    loadEntriesFromRegistry();
                }
            } catch (SQLException e) {
                throw new IllegalStateException("Не удалось загрузить список баз: " + e.getMessage(), e);
            }
            Runtime.getRuntime().addShutdownHook(new Thread(DatabaseRegistry::closeAll, "metavision-db-registry-shutdown"));
            initialized = true;
        }
    }

    private static void reload() throws SQLException {
        ensureInitialized();
        loadEntriesFromRegistry();
    }

    private static void ensureRegistrySchema() {
        try (Connection conn = registryConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS analysis_databases (
                        slug           TEXT PRIMARY KEY,
                        display_name   TEXT NOT NULL,
                        jdbc_url       TEXT NOT NULL,
                        db_user        TEXT,
                        db_password    TEXT,
                        parser_db_url  TEXT NOT NULL,
                        falkordb_graph TEXT NOT NULL,
                        is_default     BOOLEAN NOT NULL DEFAULT FALSE,
                        description    TEXT,
                        source_path    TEXT,
                        created_at     TIMESTAMPTZ DEFAULT NOW(),
                        updated_at     TIMESTAMPTZ DEFAULT NOW()
                    )
                    """);
            // Миграция существующих реестров: добавляем новые колонки, если их ещё нет.
            stmt.execute("ALTER TABLE analysis_databases ADD COLUMN IF NOT EXISTS description TEXT");
            stmt.execute("ALTER TABLE analysis_databases ADD COLUMN IF NOT EXISTS source_path TEXT");
        } catch (SQLException e) {
            throw new IllegalStateException("Не удалось создать таблицу analysis_databases: " + e.getMessage(), e);
        }
    }

    private static void loadEntriesFromRegistry() throws SQLException {
        ENTRIES.clear();
        defaultSlug = DEFAULT_SLUG;
        String detectedDefault = null;
        try (Connection conn = registryConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     SELECT slug, display_name, jdbc_url, db_user, db_password, parser_db_url, falkordb_graph,
                            is_default, description, source_path
                     FROM analysis_databases
                     ORDER BY created_at, slug
                     """);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String slug = rs.getString("slug");
                DbEntry entry = new DbEntry(
                        slug,
                        rs.getString("display_name"),
                        rs.getString("jdbc_url"),
                        firstNonBlank(rs.getString("db_user"), ""),
                        firstNonBlank(rs.getString("db_password"), ""),
                        rs.getString("parser_db_url"),
                        rs.getString("falkordb_graph"),
                        rs.getBoolean("is_default"),
                        rs.getString("description"),
                        rs.getString("source_path")
                );
                ENTRIES.put(slug, entry);
                if (entry.defaultEntry()) {
                    detectedDefault = slug;
                }
            }
        }
        if (!ENTRIES.isEmpty()) {
            if (detectedDefault != null) {
                defaultSlug = detectedDefault;
            } else {
                defaultSlug = ENTRIES.keySet().iterator().next();
            }
        }
        for (String slug : new ArrayList<>(DATA_SOURCES.keySet())) {
            if (!ENTRIES.containsKey(slug)) {
                closeDataSource(slug);
            }
        }
    }

    private static void insertFallbackEntry() throws SQLException {
        DbCredentials dbConfig = defaultRegistryConfig();
        String parserDbUrl = firstNonBlank(envOrProperty("METAVISION_PARSER_DB_URL"), dbConfig.rawUrl());
        String graph = firstNonBlank(envOrProperty("FALKORDB_GRAPH"), "metavision");
        String sourcePath = firstNonBlank(envOrProperty("METAVISION_CONFIG_DIR"), "/config");
        try (Connection conn = registryConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO analysis_databases
                         (slug, display_name, jdbc_url, db_user, db_password, parser_db_url, falkordb_graph,
                          is_default, description, source_path)
                     VALUES (?, ?, ?, ?, ?, ?, ?, TRUE, ?, ?)
                     ON CONFLICT (slug) DO NOTHING
                     """)) {
            ps.setString(1, DEFAULT_SLUG);
            ps.setString(2, "Основная база");
            ps.setString(3, dbConfig.jdbcUrl());
            ps.setString(4, firstNonBlank(envOrProperty("METAVISION_DB_USER"), dbConfig.user()));
            ps.setString(5, firstNonBlank(envOrProperty("METAVISION_DB_PASSWORD"), dbConfig.password()));
            ps.setString(6, parserDbUrl);
            ps.setString(7, graph);
            ps.setString(8, "");
            ps.setString(9, sourcePath);
            ps.executeUpdate();
        }
    }

    /**
     * Сканирует общую папку выгрузок ({@link #projectsDir()}): каждая подпапка с
     * {@code Configuration.xml} регистрируется как отдельный проект (база).
     * Имя подпапки используется и как отображаемое имя, и как префикс (slug).
     */
    public static JSONArray scanProjects() throws SQLException {
        ensureInitialized();
        String root = projectsDir();
        File dir = new File(root);
        if (!dir.isDirectory()) {
            throw new IllegalArgumentException("Папка выгрузок не найдена: " + root);
        }
        File[] subdirs = dir.listFiles(File::isDirectory);
        JSONArray scanned = new JSONArray();
        if (subdirs == null) {
            return scanned;
        }
        java.util.Arrays.sort(subdirs, java.util.Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
        for (File sub : subdirs) {
            if (!new File(sub, "Configuration.xml").isFile()) {
                continue;
            }
            String folderName = sub.getName();
            if (normalizePrefix(folderName).isBlank()) {
                continue;
            }
            JSONObject payload = new JSONObject()
                    .put("name", folderName)
                    .put("prefix", folderName)
                    .put("sourcePath", sub.getAbsolutePath())
                    .put("default", false);
            scanned.put(addDatabase(payload));
        }
        return scanned;
    }

    /** Обновляет изменяемые поля проекта: имя, описание, путь к выгрузке, признак default. */
    public static JSONObject updateDatabase(String slug, JSONObject payload) throws SQLException {
        ensureInitialized();
        String normalized = resolveSlug(slug);
        DbEntry current = entry(normalized);
        String name = firstNonBlank(payload.optString("name", ""), current.name());
        String description = payload.has("description")
                ? payload.optString("description", "")
                : (current.description() == null ? "" : current.description());
        String sourcePath = firstNonBlank(payload.optString("sourcePath", ""), payload.optString("source", ""),
                current.sourcePath() == null ? "" : current.sourcePath());
        boolean makeDefault = payload.optBoolean("default", false);

        try (Connection conn = registryConnection()) {
            conn.setAutoCommit(false);
            if (makeDefault) {
                try (PreparedStatement reset = conn.prepareStatement("UPDATE analysis_databases SET is_default = FALSE")) {
                    reset.executeUpdate();
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("""
                    UPDATE analysis_databases
                       SET display_name = ?, description = ?, source_path = ?,
                           is_default = CASE WHEN ? THEN TRUE ELSE is_default END,
                           updated_at = NOW()
                     WHERE slug = ?
                    """)) {
                ps.setString(1, name);
                ps.setString(2, description);
                ps.setString(3, sourcePath);
                ps.setBoolean(4, makeDefault);
                ps.setString(5, normalized);
                ps.executeUpdate();
            }
            conn.commit();
        }
        reload();
        return toPublicJson(entry(normalized));
    }

    private static String joinPath(String base, String child) {
        if (base == null || base.isBlank()) {
            return child;
        }
        String trimmed = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        return trimmed + "/" + child;
    }

    private static void ensureAnalysisTables(String slug) {
        String previous = CURRENT_SLUG.get();
        try {
            CURRENT_SLUG.set(slug);
            ensurePhysicalDatabase(slug);
            MetadataDbManager.initializeMetadataTables();
        } catch (SQLException e) {
            throw new IllegalStateException("Не удалось инициализировать таблицы базы " + slug + ": " + e.getMessage(), e);
        } finally {
            if (previous == null || previous.isBlank()) {
                CURRENT_SLUG.remove();
            } else {
                CURRENT_SLUG.set(previous);
            }
        }
    }

    /**
     * Гарантирует существование физической БД PostgreSQL для проекта (slug).
     * Имена БД формируются добавлением суффикса к шаблону, поэтому при первом
     * добавлении проекта саму базу нужно создать (CREATE DATABASE).
     * Создаются обе целевые БД: для Java (jdbc_url) и для Rust-парсера (parser_db_url),
     * если их имена различаются.
     */
    public static void ensurePhysicalDatabase(String slug) {
        ensureInitialized();
        DbEntry e = entry(slug);
        DbCredentials resolved = resolveEntryCredentials(e.jdbcUrl(), e.dbUser(), e.dbPassword());
        createDbIfMissing(resolved.jdbcUrl(), resolved.user(), resolved.password());
        DbCredentials parser = normalizeDbConfig(e.parserDbUrl());
        createDbIfMissing(parser.jdbcUrl(),
                firstNonBlank(parser.user(), resolved.user()),
                firstNonBlank(parser.password(), resolved.password()));
    }

    private static void createDbIfMissing(String jdbcUrl, String user, String password) {
        if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:postgresql://")) {
            return;
        }
        int queryIndex = jdbcUrl.indexOf('?');
        String base = queryIndex >= 0 ? jdbcUrl.substring(0, queryIndex) : jdbcUrl;
        String query = queryIndex >= 0 ? jdbcUrl.substring(queryIndex) : "";
        int slash = base.lastIndexOf('/');
        if (slash <= "jdbc:postgresql://".length() - 1) {
            return;
        }
        String dbName = base.substring(slash + 1);
        if (dbName.isBlank() || "postgres".equalsIgnoreCase(dbName)) {
            return;
        }
        String adminUrl = base.substring(0, slash + 1) + "postgres" + query;
        try {
            DriverManager.setLoginTimeout(10);
            try (Connection conn = DriverManager.getConnection(adminUrl, blankToNull(user), blankToNull(password))) {
                boolean exists;
                try (PreparedStatement check = conn.prepareStatement("SELECT 1 FROM pg_database WHERE datname = ?")) {
                    check.setString(1, dbName);
                    try (ResultSet rs = check.executeQuery()) {
                        exists = rs.next();
                    }
                }
                if (!exists) {
                    try (Statement create = conn.createStatement()) {
                        create.execute("CREATE DATABASE \"" + dbName.replace("\"", "\"\"") + "\"");
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Не удалось создать базу PostgreSQL '" + dbName + "': " + e.getMessage(), e);
        }
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value;
    }

    private static HikariDataSource createDataSource(DbEntry entry) {
        DbCredentials resolved = resolveEntryCredentials(entry.jdbcUrl(), entry.dbUser(), entry.dbPassword());
        return createDataSource("metavision-postgres-" + entry.slug(), resolved.jdbcUrl(), resolved.user(), resolved.password());
    }

    /** Учётные данные проекта: из реестра, иначе METAVISION_DB_USER / METAVISION_DB_PASSWORD. */
    private static DbCredentials resolveEntryCredentials(String jdbcUrl, String storedUser, String storedPassword) {
        DbCredentials defaults = defaultRegistryConfig();
        String user = firstNonBlank(storedUser, defaults.user());
        String password = firstNonBlank(storedPassword, defaults.password());
        return new DbCredentials(jdbcUrl, user, password, jdbcUrl);
    }

    private static HikariDataSource createDataSource(String poolName, String jdbcUrl, String user, String password) {
        HikariConfig config = new HikariConfig();
        config.setPoolName(poolName);
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(parsePositiveInt(envOrProperty("METAVISION_DB_POOL_SIZE"), 20));
        config.setMinimumIdle(parsePositiveInt(envOrProperty("METAVISION_DB_POOL_MIN_IDLE"), 2));
        config.setConnectionTimeout(parsePositiveLong(envOrProperty("METAVISION_DB_CONNECTION_TIMEOUT_MS"), 10_000L));
        config.setIdleTimeout(parsePositiveLong(envOrProperty("METAVISION_DB_IDLE_TIMEOUT_MS"), 300_000L));
        config.setMaxLifetime(parsePositiveLong(envOrProperty("METAVISION_DB_MAX_LIFETIME_MS"), 600_000L));
        config.setInitializationFailTimeout(parseLong(envOrProperty("METAVISION_DB_INITIALIZATION_FAIL_TIMEOUT_MS"), -1L));
        return new HikariDataSource(config);
    }

    private static void closeDataSource(String slug) {
        HikariDataSource ds = DATA_SOURCES.remove(slug);
        if (ds != null && !ds.isClosed()) {
            ds.close();
        }
    }

    private static Connection registryConnection() throws SQLException {
        if (registryDataSource == null) {
            throw new SQLException("Registry datasource is not initialized");
        }
        return registryDataSource.getConnection();
    }

    private static DbCredentials defaultRegistryConfig() {
        String configuredUrl = envOrProperty("METAVISION_DB_URL");
        if (configuredUrl == null || configuredUrl.isBlank()) {
            throw new IllegalStateException("METAVISION_DB_URL is required");
        }
        DbCredentials dbConfig = normalizeDbConfig(configuredUrl);
        String user = firstNonBlank(envOrProperty("METAVISION_DB_USER"), dbConfig.user());
        String password = firstNonBlank(envOrProperty("METAVISION_DB_PASSWORD"), dbConfig.password());
        return new DbCredentials(dbConfig.jdbcUrl(), user, password, configuredUrl);
    }

    private static JSONObject toPublicJson(DbEntry entry) {
        return new JSONObject()
                .put("slug", entry.slug())
                .put("name", entry.name())
                .put("jdbcUrl", entry.jdbcUrl())
                .put("parserDbUrl", entry.parserDbUrl())
                .put("graph", entry.graph())
                .put("default", entry.defaultEntry())
                .put("description", entry.description() == null ? "" : entry.description())
                .put("sourcePath", entry.sourcePath() == null ? "" : entry.sourcePath());
    }

    /** Корневая папка общих выгрузок 1С: в её подпапках лежат отдельные проекты. */
    public static String projectsDir() {
        String value = envOrProperty("METAVISION_PROJECTS_DIR");
        return (value == null || value.isBlank()) ? "/exports" : value.trim();
    }

    private static String requiredString(JSONObject payload, String field) {
        String value = payload.optString(field, "").trim();
        if (value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value;
    }

    private static String normalizePrefix(String raw) {
        return transliterate(raw).toLowerCase()
                .replaceAll("[^a-z0-9_\\-]", "_")
                .replaceAll("_+", "_")
                .replaceAll("^_+", "")
                .replaceAll("_+$", "");
    }

    /** Транслитерация кириллицы в латиницу, чтобы имена папок (часто русские) давали валидный slug. */
    private static String transliterate(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length() * 2);
        for (char ch : input.toCharArray()) {
            sb.append(transliterateChar(ch));
        }
        return sb.toString();
    }

    private static String transliterateChar(char ch) {
        switch (ch) {
            case 'а': return "a";  case 'б': return "b";  case 'в': return "v";
            case 'г': return "g";  case 'д': return "d";  case 'е': return "e";
            case 'ё': return "e";  case 'ж': return "zh"; case 'з': return "z";
            case 'и': return "i";  case 'й': return "y";  case 'к': return "k";
            case 'л': return "l";  case 'м': return "m";  case 'н': return "n";
            case 'о': return "o";  case 'п': return "p";  case 'р': return "r";
            case 'с': return "s";  case 'т': return "t";  case 'у': return "u";
            case 'ф': return "f";  case 'х': return "h";  case 'ц': return "ts";
            case 'ч': return "ch"; case 'ш': return "sh"; case 'щ': return "sch";
            case 'ъ': return "";   case 'ы': return "y";  case 'ь': return "";
            case 'э': return "e";  case 'ю': return "yu"; case 'я': return "ya";
            case 'А': return "A";  case 'Б': return "B";  case 'В': return "V";
            case 'Г': return "G";  case 'Д': return "D";  case 'Е': return "E";
            case 'Ё': return "E";  case 'Ж': return "Zh"; case 'З': return "Z";
            case 'И': return "I";  case 'Й': return "Y";  case 'К': return "K";
            case 'Л': return "L";  case 'М': return "M";  case 'Н': return "N";
            case 'О': return "O";  case 'П': return "P";  case 'Р': return "R";
            case 'С': return "S";  case 'Т': return "T";  case 'У': return "U";
            case 'Ф': return "F";  case 'Х': return "H";  case 'Ц': return "Ts";
            case 'Ч': return "Ch"; case 'Ш': return "Sh"; case 'Щ': return "Sch";
            case 'Ъ': return "";   case 'Ы': return "Y";  case 'Ь': return "";
            case 'Э': return "E";  case 'Ю': return "Yu"; case 'Я': return "Ya";
            default:  return String.valueOf(ch);
        }
    }

    private static String appendSuffixToDbUrl(String url, String suffix) {
        if (url == null || url.isBlank()) {
            return url;
        }
        if (url.startsWith("jdbc:")) {
            int queryIndex = url.indexOf('?');
            String base = queryIndex >= 0 ? url.substring(0, queryIndex) : url;
            String query = queryIndex >= 0 ? url.substring(queryIndex) : "";
            int slash = base.lastIndexOf('/');
            if (slash <= 0) {
                return url;
            }
            String dbName = base.substring(slash + 1);
            return base.substring(0, slash + 1) + withSuffix(dbName, suffix) + query;
        }
        try {
            URI uri = URI.create(url);
            String path = uri.getPath();
            if (path == null || path.isBlank() || "/".equals(path)) {
                return url;
            }
            int slash = path.lastIndexOf('/');
            String dbName = slash >= 0 ? path.substring(slash + 1) : path;
            String newPath = (slash >= 0 ? path.substring(0, slash + 1) : "/") + withSuffix(dbName, suffix);
            URI updated = new URI(
                    uri.getScheme(),
                    uri.getRawUserInfo(),
                    uri.getHost(),
                    uri.getPort(),
                    newPath,
                    uri.getRawQuery(),
                    uri.getRawFragment()
            );
            return updated.toString();
        } catch (Exception ignored) {
            return url;
        }
    }

    private static String appendSuffixToGraph(String graph, String suffix) {
        if (graph == null || graph.isBlank()) {
            return "mv_" + suffix;
        }
        return withSuffix(graph, suffix);
    }

    private static String withSuffix(String base, String suffix) {
        if (base == null || base.isBlank()) {
            return suffix;
        }
        String normalized = base.replaceAll("[\\s]+", "_");
        if (normalized.endsWith("_" + suffix) || normalized.endsWith("-" + suffix)) {
            return normalized;
        }
        return normalized + "_" + suffix;
    }

    private static String envOrProperty(String envKey) {
        String value = System.getenv(envKey);
        if (value == null || value.isBlank()) {
            value = System.getProperty(envKey.toLowerCase().replace('_', '.'));
        }
        return value;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private static DbCredentials normalizeDbConfig(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank() || rawUrl.startsWith("jdbc:")) {
            return new DbCredentials(rawUrl, null, null, rawUrl);
        }
        URI uri = URI.create(rawUrl);
        String scheme = uri.getScheme();
        if (!"postgresql+asyncpg".equalsIgnoreCase(scheme)
                && !"postgresql".equalsIgnoreCase(scheme)
                && !"postgres".equalsIgnoreCase(scheme)) {
            return new DbCredentials(rawUrl, null, null, rawUrl);
        }

        String dbName = uri.getPath();
        if (dbName == null || dbName.isBlank() || "/".equals(dbName)) {
            dbName = "/metavision";
        }
        String host = uri.getHost() == null ? "localhost" : uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 5432;
        String query = uri.getRawQuery() == null || uri.getRawQuery().isBlank() ? "" : "?" + uri.getRawQuery();
        String jdbcUrl = "jdbc:postgresql://" + host + ":" + port + dbName + query;

        String user = null;
        String password = null;
        String userInfo = uri.getRawUserInfo();
        if (userInfo != null && !userInfo.isBlank()) {
            int separator = userInfo.indexOf(':');
            if (separator >= 0) {
                user = decode(userInfo.substring(0, separator));
                password = decode(userInfo.substring(separator + 1));
            } else {
                user = decode(userInfo);
            }
        }
        return new DbCredentials(jdbcUrl, user, password, rawUrl);
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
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

    private static long parsePositiveLong(String value, long defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static long parseLong(String value, long defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private record DbCredentials(String jdbcUrl, String user, String password, String rawUrl) {
    }

    public record DbEntry(
            String slug,
            String name,
            String jdbcUrl,
            String dbUser,
            String dbPassword,
            String parserDbUrl,
            String graph,
            boolean defaultEntry,
            String description,
            String sourcePath
    ) {
    }
}
