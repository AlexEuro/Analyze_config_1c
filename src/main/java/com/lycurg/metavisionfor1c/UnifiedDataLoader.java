package com.lycurg.metavisionfor1c;

import javafx.scene.control.TreeItem;
import java.io.File;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

//# Загрузка метаданных и модулей конфигурации 1С в базу данных.
public class UnifiedDataLoader {
    private static final int OBJECT_TYPE_LOAD_THREADS = Math.max(1,
            Math.min(4, Runtime.getRuntime().availableProcessors() / 2));

    // PG допускает параллельную запись; семафор сериализует запись
    private final Semaphore dbWritePermit = new Semaphore(1);

    private String configDir;
    private ModuleLoader_Version versionReader;
    private Consumer<String> messageConsumer;
    private Consumer<Double> progressCallback;
    private boolean analyzeCode = true;
    private final String checkpointSource;
    private final String checkpointEngine = "java";

    public UnifiedDataLoader(String configDir) {
        this.configDir = configDir;
        this.checkpointSource = new File(configDir).getAbsolutePath();
        this.messageConsumer = System.out::println;
    }

    public void setMessageConsumer(Consumer<String> messageConsumer) {
        this.messageConsumer = messageConsumer;
    }

    public void setProgressCallback(Consumer<Double> progressCallback) {
        this.progressCallback = progressCallback;
    }

    public void setAnalyzeCode(boolean analyzeCode) {
        this.analyzeCode = analyzeCode;
    }

    private void addMessage(String message) {
        messageConsumer.accept(message);
    }

    private void updateProgress(double progress) {
        if (progressCallback != null) progressCallback.accept(progress);
    }

    public void loadAllData() throws SQLException {
        addMessage("=== ЗАГРУЗКА КОНФИГУРАЦИИ ===");
        updateProgress(0.01);

        try {



            addMessage("📊 Оптимизация базы данных...");
            MetadataDbManager.disableIndexes();  // ← выключаем индексы
            updateProgress(0.05);

            addMessage("📊 Инициализация таблиц...");
            MetadataDbManager.initializeMetadataTables();
            updateProgress(0.08);

            if (beginStage("config_tree", "Дерево конфигурации")) {
                try {
                    addMessage("🌲 Сохранение дерева конфигурации...");
                    TreeItem<String> configTree = new ConfigTreeManager().buildConfigTree(configDir + "/Configuration.xml");
                    SaveInKonfig.save(configTree);
                    completeStage("config_tree", "Дерево конфигурации сохранено");
                    addMessage("✅ Дерево конфигурации сохранено");
                } catch (Exception e) {
                    failStage("config_tree", "Дерево конфигурации", e);
                    throw e;
                }
            }
            updateProgress(0.12);

            addMessage("📦 Загрузка объектов и модулей...");
            loadAllObjectsAndModules();  // ← загружаем БЕЗ индексов
            updateProgress(0.70);

            if (beginStage("link_metadata_dependencies", "Связывание зависимостей метаданных")) {
                try {
                    linkMetadataDependencies();
                    completeStage("link_metadata_dependencies", "Связывание зависимостей метаданных");
                } catch (Exception e) {
                    failStage("link_metadata_dependencies", "Связывание зависимостей метаданных", e);
                    throw e;
                }
            }

            if (beginStage("event_subscriptions", "Подписки на события")) {
                try {
                    loadEventSubscriptions();
                    completeStage("event_subscriptions", "Подписки на события");
                } catch (Exception e) {
                    failStage("event_subscriptions", "Подписки на события", e);
                    throw e;
                }
            }

            if (beginStage("roles", "Роли и права")) {
                try {
                    loadRoles();
                    completeStage("roles", "Роли и права");
                } catch (Exception e) {
                    failStage("roles", "Роли и права", e);
                    throw e;
                }
            }

            if (beginStage("optimize_database", "Индексы и оптимизация БД")) {
                try {
                    addMessage("🔧 Включаем индексы...");
                    MetadataDbManager.enableIndexes();  // ← включаем ПОСЛЕ загрузки

                    addMessage("🔧 Оптимизация БД...");
                    MetadataDbManager.optimizeDatabase();
                    MetadataDbManager.vacuumDatabase();
                    completeStage("optimize_database", "База данных оптимизирована");
                    addMessage("✅ База данных оптимизирована");
                } catch (Exception e) {
                    failStage("optimize_database", "Индексы и оптимизация БД", e);
                    throw e;
                }
            }
            updateProgress(0.80);

            if (analyzeCode) {
                addMessage("🔍 Запуск анализа кода и детекции рекурсий...");
                analyzeFunctionsAndElements();  // ← анализ с индексами
            } else {
                addMessage("⏭️ Анализ BSL-кода пропущен: загружены только метаданные и модули");
            }


            updateProgress(1.0);
            addMessage("✅ ВСЕ ЭТАПЫ ЗАВЕРШЕНЫ УСПЕШНО");

        } catch (Exception e) {
            addMessage("❌ ОШИБКА: " + e.getMessage());
            try { MetadataDbManager.enableIndexes(); } catch (SQLException ex) { /* ignore */ }
            throw new SQLException(e.getMessage(), e);
        } finally {
            cleanupResources();
        }
    }

    private boolean beginStage(String stage, String detail) throws SQLException {
        if (MetadataDbManager.isAnalysisStageDone(checkpointSource, checkpointEngine, stage)) {
            addMessage("↪️ Этап уже завершен, пропускаем: " + detail);
            return false;
        }
        MetadataDbManager.markAnalysisStageRunning(checkpointSource, checkpointEngine, stage, detail);
        return true;
    }

    private void completeStage(String stage, String detail) throws SQLException {
        MetadataDbManager.markAnalysisStageDone(checkpointSource, checkpointEngine, stage, detail);
    }

    private void failStage(String stage, String detail, Exception e) {
        try {
            MetadataDbManager.markAnalysisStageFailed(
                    checkpointSource, checkpointEngine, stage, detail, e.getMessage());
        } catch (SQLException ignored) {
        }
    }

    // ============================================================================
    // 📦 ЗАГРУЗКА ОБЪЕКТОВ И МОДУЛЕЙ
    // ============================================================================

    private void loadAllObjectsAndModules() {
        String[] allObjectTypes = {
                "Documents", "Catalogs", "InformationRegisters", "AccumulationRegisters",
                "AccountingRegisters", "CalculationRegisters",          // ← добавить
                "Reports", "DataProcessors", "Enums", "Constants",
                "ExchangePlans", "DocumentJournals", "SettingsStorages",
                "WebServices", "HTTPServices", "CommonModules", "CommonForms", "CommonCommands",
                "CommonAttributes", "DefinedTypes",
                "FilterCriteria", "ChartsOfAccounts", "ChartsOfCharacteristicTypes",
                "ChartsOfCalculationTypes",                             // ← добавить
                "BusinessProcesses", "Tasks"
        };

        int totalSuccess = 0;
        int totalErrors = 0;
        int threadCount = Math.min(OBJECT_TYPE_LOAD_THREADS, allObjectTypes.length);
        addMessage("⚙️ Параллельная загрузка типов объектов: потоков " + threadCount);

        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        List<Callable<ObjectLoadResult>> tasks = new ArrayList<>();
        for (String objectType : allObjectTypes) {
            tasks.add(() -> {
                String stage = "objects:" + objectType;
                ObjectLoadResult result = new ObjectLoadResult();
                result.objectType = objectType;
                if (MetadataDbManager.isAnalysisStageDone(checkpointSource, checkpointEngine, stage)) {
                    result.skipped = true;
                    return result;
                }
                MetadataDbManager.markAnalysisStageRunning(checkpointSource, checkpointEngine, stage, objectType);
                try {
                    result = loadObjectsByType(objectType);
                    result.objectType = objectType;
                    if (result.errorCount == 0) {
                        MetadataDbManager.markAnalysisStageDone(checkpointSource, checkpointEngine, stage,
                                objectType + ": " + result.successCount);
                    } else {
                        MetadataDbManager.markAnalysisStageFailed(checkpointSource, checkpointEngine, stage,
                                objectType, "Ошибок: " + result.errorCount);
                    }
                } catch (Exception e) {
                    result.errorCount++;
                    MetadataDbManager.markAnalysisStageFailed(checkpointSource, checkpointEngine, stage,
                            objectType, e.getMessage());
                    throw e;
                }
                return result;
            });
        }

        try {
            List<Future<ObjectLoadResult>> futures = executor.invokeAll(tasks);
            for (int i = 0; i < futures.size(); i++) {
                String objectType = allObjectTypes[i];
                ObjectLoadResult result;
                try {
                    result = futures.get(i).get();
                } catch (ExecutionException e) {
                    result = new ObjectLoadResult();
                    result.objectType = objectType;
                    result.errorCount = 1;
                    addMessage("❌ Ошибка загрузки типа " + objectType + ": " + e.getCause().getMessage());
                }

                totalSuccess += result.successCount;
                totalErrors += result.errorCount;
                if (result.skipped) {
                    addMessage("↪️ " + result.objectType + " — уже загружено, пропускаем");
                } else if (result.successCount > 0 || result.errorCount > 0) {
                    addMessage("✅ " + result.objectType + " — успешно: " + result.successCount
                            + ", ошибок: " + result.errorCount);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            addMessage("❌ Загрузка типов объектов прервана");
        } finally {
            executor.shutdownNow();
        }
        addMessage("=== ИТОГО: " + totalSuccess + " объектов, ошибок: " + totalErrors + " ===");
    }

    // Загружает все объекты одного типа в одной транзакции через одно соединение.
    private ObjectLoadResult loadObjectsByType(String objectType) {
        ObjectLoadResult result = new ObjectLoadResult();
        List<File> objectDirs = getObjectDirectories(objectType, configDir);

        if (objectDirs.isEmpty()) return result;

        // Сканирование файлов — параллельно; запись в БД — сериализована семафором
        Map<String, String> versionsMap = preloadVersionsForType(objectType, objectDirs);

        dbWritePermit.acquireUninterruptibly();
        try (Connection conn = DBPathHelper.getConnection()) {
            applyFastPragmas(conn);
            conn.setAutoCommit(false);

            try {
                for (File objectDir : objectDirs) {
                    try {
                        processSingleObject(objectType, objectDir, versionsMap, conn);
                        result.successCount++;
                    } catch (Exception e) {
                        result.errorCount++;
                        System.err.println("❌ Ошибка " + objectDir.getName() + ": " + e.getMessage());
                    }
                }
                conn.commit();
            } catch (Exception e) {
                try { conn.rollback(); } catch (SQLException ex) { /* ignore */ }
                addMessage("❌ Ошибка загрузки типа " + objectType + ": " + e.getMessage());
            }

        } catch (SQLException e) {
            addMessage("❌ Не удалось открыть соединение для " + objectType + ": " + e.getMessage());
        } finally {
            dbWritePermit.release();
        }

        return result;
    }

    private void processSingleObject(String objectType, File objectDir,
                                     Map<String, String> versionsMap, Connection conn) throws SQLException {
        String objectName  = objectDir.getName();
        String fullNameRu  = translateObjectTypeToRussian(objectType) + "." + objectName;
        String configVersion = versionsMap.get(fullNameRu);

        int objectId = MetadataDbManager.saveObject(conn, objectType, objectName, fullNameRu, configVersion);

        if (objectDir.exists() && objectDir.isDirectory()) {
            ModuleLoader_bsl.saveObjectModules(objectId, fullNameRu, objectDir, objectType, conn);
            MetadataStructureLoader.saveObjectStructure(objectId, fullNameRu, objectDir, conn);
        }
    }

    private void linkMetadataDependencies() {
        try (Connection conn = DBPathHelper.getConnection()) {
            int linked = MetadataStructureLoader.linkTargets(conn);
            addMessage("🔗 Полей метаданных: " + scalarLong(conn, "SELECT COUNT(*) FROM metadata_fields")
                    + ", зависимостей: " + scalarLong(conn, "SELECT COUNT(*) FROM metadata_dependencies")
                    + ", дозаполнено ссылок: " + linked);
        } catch (SQLException e) {
            addMessage("⚠️ Не удалось связать зависимости метаданных: " + e.getMessage());
        }
    }

    private void loadEventSubscriptions() {
        try (Connection conn = DBPathHelper.getConnection()) {
            int saved = EventSubscriptionLoader.saveEventSubscriptions(new File(configDir), conn);
            addMessage("🔔 Подписок на события загружено: " + saved);
        } catch (SQLException e) {
            addMessage("⚠️ Не удалось загрузить подписки на события: " + e.getMessage());
        }
    }

    private void loadRoles() {
        try (Connection conn = DBPathHelper.getConnection()) {
            int saved = RoleRightsLoader.saveRoles(new File(configDir), conn);
            addMessage("🛡️ Ролей загружено: " + saved);
        } catch (SQLException e) {
            addMessage("⚠️ Не удалось загрузить роли: " + e.getMessage());
        }
    }

    private long scalarLong(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0;
        }
    }

    private static void applyFastPragmas(Connection conn) throws SQLException {
    }

    private List<File> getObjectDirectories(String objectType, String configDir) {
        List<File> objectEntries = new ArrayList<>();
        File typeDir = new File(configDir + "/" + objectType);
        if (!typeDir.exists()) return objectEntries;

        File[] children = typeDir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) objectEntries.add(child);
            }
        }
        return objectEntries;
    }

    private Map<String, String> preloadVersionsForType(String objectType, List<File> objectDirs) {
        if (versionReader == null) return Collections.emptyMap();

        List<String> allObjectNames = new ArrayList<>();
        for (File objectDir : objectDirs) {
            allObjectNames.add(translateObjectTypeToRussian(objectType) + "." + objectDir.getName());
        }
        return versionReader.getVersionsForObjects(allObjectNames);
    }

    private String translateObjectTypeToRussian(String objectType) {
        Map<String, String> typeMap = Map.ofEntries(
                Map.entry("Documents",                   "Документ"),
                Map.entry("Catalogs",                    "Справочник"),
                Map.entry("InformationRegisters",        "РегистрСведений"),
                Map.entry("AccumulationRegisters",       "РегистрНакопления"),
                Map.entry("AccountingRegisters",         "РегистрБухгалтерии"),
                Map.entry("DocumentJournals",            "ЖурналДокументов"),
                Map.entry("ExchangePlans",               "ПланОбмена"),
                Map.entry("SettingsStorages",            "ХранилищеНастроек"),
                Map.entry("WebServices",                 "ВебСервис"),
                Map.entry("HTTPServices",                "HTTPService"),
                Map.entry("Enums",                       "Перечисление"),
                Map.entry("Constants",                   "Константа"),
                Map.entry("Reports",                     "Отчет"),
                Map.entry("DataProcessors",              "Обработка"),
                Map.entry("CommonModules",               "ОбщийМодуль"),
                Map.entry("CommonForms",                 "ОбщаяФорма"),
                Map.entry("CommonCommands",              "ОбщаяКоманда"),
                Map.entry("CommonAttributes",            "ОбщийРеквизит"),
                Map.entry("DefinedTypes",                "ОпределяемыйТип"),

                Map.entry("CalculationRegisters",        "РегистрРасчетов"),
                Map.entry("ChartsOfCalculationTypes",    "ПланВидовРасчета"),
                Map.entry("BusinessProcesses",           "БизнесПроцесс"),
                Map.entry("Tasks",                       "Задача"),
                Map.entry("FilterCriteria",              "КритерийОтбора")

        );
        return typeMap.getOrDefault(objectType, objectType);
    }

    // ============================================================================
    // 🔍 АНАЛИЗ КОДА И ДЕТЕКЦИЯ РЕКУРСИЙ
    // ============================================================================

    private void analyzeFunctionsAndElements() {
        addMessage("🔍 Запуск анализа кода...");

        CodeAnalysisEngine_base engine = new CodeAnalysisEngine_base();
        Runtime runtime = Runtime.getRuntime();
        long memoryBefore = runtime.totalMemory() - runtime.freeMemory();

        try {
            List<Integer> moduleIds = getAllModuleIdsFromDatabase();
            if (moduleIds.isEmpty()) {
                addMessage("⚠️ Модули не найдены в БД!");
                return;
            }

            addMessage("📊 Найдено модулей для анализа: " + moduleIds.size());

            if (beginStage("analyze_functions", "Анализ функций и элементов BSL")) {
                try {
                    try (Connection conn = DBPathHelper.getConnection()) {
                        MetadataDbManager.clearFileIndexForEngine(conn, "java", "bsl");
                    }
                    engine.analyzeAllModulesWithGuarantee(moduleIds);
                    completeStage("analyze_functions", "Анализ функций и элементов BSL");
                    addMessage("✅ Анализ кода завершен!");
                } catch (Exception e) {
                    failStage("analyze_functions", "Анализ функций и элементов BSL", e);
                    throw e;
                }
            }

            // 🔥 ПОСТ-СВЯЗЫВАНИЕ
            if (beginStage("post_link_function_calls", "Пост-связывание вызовов функций")) {
                addMessage("🔗 Пост-связывание вызовов функций...");
                try {
                    engine.postLinkFunctionCalls();
                    try (Connection conn = DBPathHelper.getConnection()) {
                        MetadataDbManager.rebuildProcCallGraph(conn);
                        MetadataDbManager.rebuildFtsIndexes(conn);
                    }
                    completeStage("post_link_function_calls", "Пост-связывание вызовов функций");
                    addMessage("✅ Пост-связывание завершено!");
                } catch (SQLException e) {
                    failStage("post_link_function_calls", "Пост-связывание вызовов функций", e);
                    addMessage("❌ SQL ошибка: " + e.getMessage());
                    e.printStackTrace();
                    throw e;
                } catch (Exception e) {
                    failStage("post_link_function_calls", "Пост-связывание вызовов функций", e);
                    addMessage("❌ Ошибка: " + e.getClass().getSimpleName() + " - " + e.getMessage());
                    e.printStackTrace();
                    throw e;
                }
            }

            if (beginStage("detect_recursive_functions", "Детекция рекурсивных функций")) {
                addMessage("🔁 Детекция рекурсивных функций...");
                try {
                    detectRecursiveFunctions();
                    completeStage("detect_recursive_functions", "Детекция рекурсивных функций");
                    addMessage("✅ Детекция рекурсий завершена!");
                } catch (SQLException e) {
                    failStage("detect_recursive_functions", "Детекция рекурсивных функций", e);
                    addMessage("❌ Ошибка детекции рекурсий: " + e.getMessage());
                    e.printStackTrace();
                    throw e;
                }
            }

            if (beginStage("reindex_after_linking", "Переиндексация после связывания")) {
                addMessage("🔧 Переиндексация после связывания...");
                try {
                    MetadataDbManager.reindexAfterLinking();
                    completeStage("reindex_after_linking", "Переиндексация после связывания");
                    addMessage("✅ Переиндексация завершена!");
                } catch (SQLException e) {
                    failStage("reindex_after_linking", "Переиндексация после связывания", e);
                    addMessage("❌ Ошибка переиндексации: " + e.getMessage());
                    e.printStackTrace();
                    throw e;
                }
            }

        } catch (Exception e) {
            addMessage("❌ Ошибка анализа кода: " + e.getMessage());
            e.printStackTrace();
        } finally {
            engine.cleanup();
            long memoryAfter = runtime.totalMemory() - runtime.freeMemory();
            addMessage("🧠 Использовано памяти: " + ((memoryAfter - memoryBefore) / 1024 / 1024) + "MB");
        }
    }

    private List<Integer> getAllModuleIdsFromDatabase() {
        List<Integer> moduleIds = new ArrayList<>();
        String sql = "SELECT id FROM metadata_modules ORDER BY id";

        try (Connection conn = DBPathHelper.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) moduleIds.add(rs.getInt("id"));
        } catch (SQLException e) {
            System.err.println("❌ Ошибка получения модулей: " + e.getMessage());
        }
        return moduleIds;
    }

    // ============================================================================
    // 🔁 ДЕТЕКЦИЯ РЕКУРСИВНЫХ ФУНКЦИЙ
    // ============================================================================

    //находим рекурсивные функии.
    private void detectRecursiveFunctions() throws SQLException {
        addMessage("  🔁 Детекция рекурсивных функций...");
        long startTime = System.currentTimeMillis();

        try (Connection conn = DBPathHelper.getConnection()) {
            // Шаг 1: Прямая рекурсия (быстро)
            addMessage("    📍 Шаг 1: Прямая рекурсия...");
            int directCount = 0;
            try (Statement stmt = conn.createStatement()) {
                directCount = stmt.executeUpdate("""
                INSERT INTO recursive_functions
                    (function_id, function_name, module_id, object_full_name,
                     recursion_type, recursion_chain)
                SELECT DISTINCT
                    f.id, f.function_name, f.module_id, m.object_full_name,
                    'DIRECT', f.function_name
                FROM code_elements ce
                JOIN metadata_functions f ON ce.function_id = f.id
                JOIN metadata_modules m ON f.module_id = m.id
                WHERE ce.element_type = 'ВызовФункции'
                  AND ce.called_function_id = ce.function_id
                  AND ce.called_function_id IS NOT NULL
                ON CONFLICT (function_id) DO NOTHING
                """);
            }
            addMessage("      ✅ Прямая рекурсия: " + directCount);

            // Шаг 2: Косвенная рекурсия через Tarjan (только если есть вызовы)
            addMessage("    📍 Шаг 2: Косвенная рекурсия...");

            // Загружаем граф вызовов ТОЛЬКО для функций, у которых есть вызовы
            Map<Integer, String> functionNames = new HashMap<>();
            Map<Integer, Set<Integer>> callGraph = new HashMap<>();
            Set<Integer> allFunctions = new HashSet<>();

            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT DISTINCT ce.function_id, ce.called_function_id, f.function_name "
                                 + "FROM code_elements ce "
                                 + "JOIN metadata_functions f ON ce.function_id = f.id "
                                 + "WHERE ce.element_type = 'ВызовФункции' "
                                 + "AND ce.called_function_id IS NOT NULL "
                                 + "AND ce.function_id != ce.called_function_id")) {
                while (rs.next()) {
                    int caller = rs.getInt("function_id");
                    int callee = rs.getInt("called_function_id");
                    String funcName = rs.getString("function_name");

                    allFunctions.add(caller);
                    allFunctions.add(callee);
                    functionNames.putIfAbsent(caller, funcName);
                    functionNames.putIfAbsent(callee, "");
                    callGraph.computeIfAbsent(caller, k -> new HashSet<>()).add(callee);
                }
            }

            if (callGraph.isEmpty()) {
                addMessage("      ✅ Нет вызовов для анализа косвенной рекурсии");
                return;
            }

            addMessage("      📊 Граф вызовов: " + callGraph.size() + " функций");

            // Поиск SCC (циклов)
            List<Set<Integer>> sccs = findSccsTarjan(callGraph, allFunctions);

            // Сохраняем косвенную рекурсию
            int indirectCount = 0;
            try (PreparedStatement ps = conn.prepareStatement("""
            INSERT INTO recursive_functions
                (function_id, function_name, module_id, object_full_name,
                 recursion_type, recursion_chain)
            SELECT f.id, f.function_name, f.module_id, m.object_full_name,
                   'INDIRECT', ?
            FROM metadata_functions f
            JOIN metadata_modules m ON f.module_id = m.id
            WHERE f.id = ?
            ON CONFLICT (function_id) DO NOTHING
            """)) {

                conn.setAutoCommit(false);
                for (Set<Integer> scc : sccs) {
                    if (scc.size() <= 1) continue;

                    // Строим цепочку для цикла
                    String chain = buildCycleString(scc, functionNames);

                    for (int funcId : scc) {
                        // Проверяем, нет ли уже прямой рекурсии
                        try (Statement st = conn.createStatement();
                             ResultSet rs = st.executeQuery(
                                     "SELECT id FROM recursive_functions WHERE function_id = " + funcId)) {
                            if (rs.next()) continue;
                        }

                        ps.setString(1, chain);
                        ps.setInt(2, funcId);
                        ps.addBatch();
                        indirectCount++;

                        if (indirectCount % 500 == 0) {
                            ps.executeBatch();
                            conn.commit();
                        }
                    }
                }
                ps.executeBatch();
                conn.commit();
            }

            addMessage("      ✅ Косвенная рекурсия: " + indirectCount);

        } catch (SQLException e) {
            addMessage("    ❌ Ошибка детекции рекурсий: " + e.getMessage());
            throw e;
        }

        long endTime = System.currentTimeMillis();
        addMessage("  ✅ Детекция рекурсий завершена за " + (endTime - startTime) + "ms");
    }

    private String buildCycleString(Set<Integer> scc, Map<Integer, String> functionNames) {
        StringBuilder sb = new StringBuilder();
        List<Integer> sorted = new ArrayList<>(scc);
        Collections.sort(sorted);
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) sb.append(" → ");
            String name = functionNames.getOrDefault(sorted.get(i), "func_" + sorted.get(i));
            sb.append(name);
        }
        if (sb.length() > 500) {
            return sb.substring(0, 497) + "...";
        }
        return sb.toString();
    }

    private List<Set<Integer>> findSccsTarjan(Map<Integer, Set<Integer>> graph, Set<Integer> allNodes) {
        List<Set<Integer>> result = new ArrayList<>();
        Map<Integer, Integer> index = new HashMap<>();
        Map<Integer, Integer> lowlink = new HashMap<>();
        Set<Integer> onStack = new HashSet<>();
        Deque<Integer> stack = new ArrayDeque<>();
        int[] counter = new int[1];

        for (int node : allNodes) {
            if (!index.containsKey(node)) {
                strongConnect(node, graph, index, lowlink, onStack, stack, counter, result);
            }
        }

        return result;
    }

    private void strongConnect(int v, Map<Integer, Set<Integer>> graph,
                               Map<Integer, Integer> index, Map<Integer, Integer> lowlink,
                               Set<Integer> onStack, Deque<Integer> stack, int[] counter,
                               List<Set<Integer>> result) {
        index.put(v, counter[0]);
        lowlink.put(v, counter[0]);
        counter[0]++;
        stack.push(v);
        onStack.add(v);

        for (int w : graph.getOrDefault(v, Collections.emptySet())) {
            if (!index.containsKey(w)) {
                strongConnect(w, graph, index, lowlink, onStack, stack, counter, result);
                lowlink.put(v, Math.min(lowlink.get(v), lowlink.get(w)));
            } else if (onStack.contains(w)) {
                lowlink.put(v, Math.min(lowlink.get(v), index.get(w)));
            }
        }

        if (lowlink.get(v).equals(index.get(v))) {
            Set<Integer> scc = new HashSet<>();
            int w;
            do {
                w = stack.pop();
                onStack.remove(w);
                scc.add(w);
            } while (w != v);
            if (scc.size() > 1) {
                result.add(scc);
            }
        }
    }


    // ============================================================================
    // 🧹 ОЧИСТКА РЕСУРСОВ
    // ============================================================================

    private void cleanupResources() {
        if (versionReader != null) {
            versionReader.dispose();
            versionReader = null;
        }
    }

    private static class ObjectLoadResult {
        String objectType = "";
        int successCount = 0;
        int errorCount   = 0;
        boolean skipped = false;
    }
}
