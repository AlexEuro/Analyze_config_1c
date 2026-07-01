# Оптимизация скорости загрузки MetaVision

## Статус на 2026-05-05

### Выполнено

- ✅ Java connection pool: `DBPathHelper.getConnection()` переведён на HikariCP, добавлена зависимость `com.zaxxer:HikariCP:5.1.0`.
- ✅ Убраны явные `System.gc()` из `CodeAnalysisEngine_base.java` и `UnifiedDataLoader.java`.
- ✅ `CodeAnalysisEngine_base.BATCH_SIZE` увеличен с `500` до `2000`.
- ✅ Rust-запись функций и элементов переведена на chunk-транзакции: добавлены `insert_functions_batch`, `insert_code_elements_batch`, `upsert_file_index_tx`.
- ✅ Добавлен `ANALYZE` после завершения Rust-загрузки/повторной обработки объекта.
- ✅ Frontend polling `/api/status` теперь работает только во время `running=true` и останавливается в idle.
- ✅ Для долгого этапа Rust `Сканирование конфигурации...` добавлены elapsed-логи и панель `fileQueue` в `/api/status` / frontend.
- ✅ `/api/summary` переведён на materialized snapshot `analysis_summary`; тяжёлые `COUNT(*)` выполняются после анализа/перечитывания или по `?refresh=1`.
- ✅ Новые Java/Rust-записи больше не заполняют `function_text_find`; поиски переведены на `function_text`. Колонка оставлена только для совместимости со старыми БД.
- ✅ Проверки: `cargo build --release` и `.\gradlew.bat --no-daemon compileJava -PskipRust` проходят.
- ✅ Дополнительные проверки: `tsc --noEmit` и `next build` проходят.

### Осталось

- ⏳ Разделить индексы Rust/DB на минимальные индексы для `ON CONFLICT` и тяжёлые поисковые GIN/FTS индексы; поисковые строить после массовой загрузки.
- ⏳ Ускорить Rust bulk-write дальше через `COPY` или `UNNEST`, если chunk-транзакций окажется недостаточно.
- ⏳ Перевести большие API-страницы с `OFFSET` на keyset pagination.
- ⏳ Добавить виртуализацию дерева/списков во frontend для больших конфигураций.
- ⏳ Java batch INSERT для legacy Java engine оставить вторым эшелоном: основной повторный анализ уже идёт через Rust parser.

## Приоритет 1: Connection Pool (HikariCP) — прирост 2–5x

**Статус:** ✅ выполнено.

`DBPathHelper.getConnection()` создаёт новое TCP-соединение к PostgreSQL на каждый вызов.
При загрузке 5000+ модулей это тысячи соединений в секунду.

### build.gradle

```gradle
implementation 'com.zaxxer:HikariCP:5.1.0'
```

### DBPathHelper.java

```java
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

public class DBPathHelper {

    private static final HikariDataSource dataSource;

    static {
        String configuredUrl = envOrProperty("METAVISION_DB_URL");
        if (configuredUrl == null || configuredUrl.isBlank()) {
            throw new IllegalStateException("METAVISION_DB_URL is required");
        }
        DbConfig normalized = normalizeDbConfig(configuredUrl);
        String url = normalized.jdbcUrl();
        String user = firstNonBlank(envOrProperty("METAVISION_DB_USER"), normalized.user());
        String password = firstNonBlank(envOrProperty("METAVISION_DB_PASSWORD"), normalized.password());

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(20);
        config.setMinimumIdle(2);
        config.setConnectionTimeout(10000);
        config.setIdleTimeout(300000);
        config.setMaxLifetime(600000);
        dataSource = new HikariDataSource(config);
    }

    public static Connection getConnection() throws SQLException {
        return dataSource.getConnection();
    }

    // ... остальное без изменений
}
```

---

## Приоритет 2: Убрать System.gc() — прирост 1.5–2x

**Статус:** ✅ выполнено.

System.gc() останавливает все потоки на 100–500ms.

### CodeAnalysisEngine_base.java

Удалить строки:
- строка ~97: `System.gc();`
- строка ~104: `System.gc();`

### UnifiedDataLoader.java

Удалить строки:
- строка ~483: `System.gc();`
- строка ~702: `System.gc();`

---

## Приоритет 3: Batch INSERT в Java — прирост 2–3x на запись

**Статус:** ⏳ осталось, но приоритет снижен. Основной сценарий повторной обработки объекта уже использует Rust parser; Java batch нужен для legacy Java engine.

Сейчас MetadataDbManager.saveObject(), saveModule() делают по одному INSERT.

### MetadataDbManager.java — добавить батчевые методы

```java
public static void saveModulesBatch(Connection conn, List<ModuleBatchEntry> entries) throws SQLException {
    if (entries.isEmpty()) return;
    String sql = """
        INSERT INTO metadata_modules
        (object_id, object_full_name, module_type, module_name, file_path)
        VALUES (?, ?, ?, ?, ?)
        ON CONFLICT(object_id, module_type, module_name) DO UPDATE SET
            file_path = excluded.file_path,
            object_full_name = excluded.object_full_name,
            created_at = CURRENT_TIMESTAMP
        RETURNING id
        """;
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
        for (ModuleBatchEntry e : entries) {
            ps.setInt(1, e.objectId);
            ps.setString(2, e.objectFullName);
            ps.setString(3, e.moduleType);
            ps.setString(4, emptyIfBlank(e.moduleName));
            ps.setString(5, e.filePath);
            ps.addBatch();
        }
        ps.executeBatch();
    }
}
```

---

## Приоритет 4: Batch INSERT в Rust engine — прирост 2–3x

**Статус:** ✅ частично выполнено. Реализованы chunk-транзакции и batch helper'ы для функций/элементов. Дальнейшее ускорение: `COPY`/`UNNEST`.

engine.rs строки 253–281 — функции и элементы пишутся по одной строке.

### db.rs — добавить батчевую вставку

```rust
pub fn insert_functions_batch(
    client: &mut Client,
    functions: &[(i64, &FunctionRecord)],
) -> Result<Vec<i64>> {
    let mut tx = client.transaction()?;
    let mut ids = Vec::with_capacity(functions.len());
    for (module_id, f) in functions {
        let text_find = f.function_text.to_lowercase();
        let row = tx.query_one(
            "INSERT INTO metadata_functions
             (module_id, function_type, function_name, function_text, function_text_find, start_line, end_line)
             VALUES ($1,$2,$3,$4,$5,$6,$7)
             RETURNING id",
            &[module_id, &f.function_type, &f.function_name,
              &f.function_text, &text_find, &f.start_line, &f.end_line],
        )?;
        ids.push(row.get::<_, i64>(0));
    }
    tx.commit()?;
    Ok(ids)
}

pub fn insert_code_elements_batch(
    client: &mut Client,
    elements: &[CodeElementRecord],
) -> Result<()> {
    let mut tx = client.transaction()?;
    {
        let stmt = tx.prepare(
            "INSERT INTO code_elements
             (module_id, function_id, function_name, element_name, element_type,
              owner_name, owner_type, start_line, end_line, element_text, called_function_id)
             VALUES ($1,$2,$3,$4,$5,$6,$7,$8,$9,$10,$11)"
        )?;
        for e in elements {
            tx.execute(&stmt, &[&e.module_id, &e.function_id, &e.function_name,
                &e.element_name, &e.element_type, &e.owner_name, &e.owner_type,
                &e.start_line, &e.end_line, &e.element_text, &e.called_function_id])?;
        }
    }
    tx.commit()?;
    Ok(())
}
```

### engine.rs — использовать батчи

```rust
fn analyze_modules(
    client: &mut postgres::Client,
    modules_to_analyze: Vec<AnalyzableModule>,
    progress_from: f64,
    progress_to: f64,
) -> Result<()> {
    if modules_to_analyze.is_empty() { return Ok(()); }

    log(&format!("Анализ BSL-кода ({} модулей, параллельно)...", modules_to_analyze.len()));
    let count = modules_to_analyze.len();

    let parsed: Vec<(i64, FileFingerprint, bsl_analyzer::ParsedModule)> = modules_to_analyze
        .into_par_iter()
        .map(|m| {
            let parsed = bsl_analyzer::analyze(m.module_id, &m.source_code);
            (m.module_id, m.fingerprint, parsed)
        })
        .collect();

    log(&format!("Анализ завершён, батчевая запись {} результатов...", parsed.len()));

    let batch_size = 100;
    for (i, chunk) in parsed.chunks(batch_size).enumerate() {
        let mut all_elements: Vec<CodeElementRecord> = Vec::new();

        for (module_id, fingerprint, parsed) in chunk {
            let func_records: Vec<(i64, &FunctionRecord)> = parsed.functions.iter()
                .map(|f| (*module_id, f))
                .collect();
            let func_ids = db::insert_functions_batch(client, &func_records)?;

            let code_elements = bsl_analyzer::to_code_elements(&parsed.elements, &func_ids, *module_id);
            all_elements.extend(code_elements);

            db::upsert_file_index(client, &fingerprint.path, &fingerprint.content_hash,
                None, fingerprint.mtime, fingerprint.file_size, "bsl", "rust")?;
        }

        db::insert_code_elements_batch(client, &all_elements)?;

        let span = progress_to - progress_from;
        let p = progress_from + ((i * batch_size) as f64 / count as f64) * span;
        progress(p);
        log(&format!("Записано модулей: {}/{}", (i + 1) * batch_size.min(count), count));
    }

    db::rebuild_proc_call_graph(client)?;
    db::rebuild_fts_indexes(client)?;
    Ok(())
}
```

---

## Приоритет 5: Предзагрузка module paths — прирост 1.5x

**Статус:** ⏳ осталось для legacy Java engine.

CodeAnalysisEngine_base.parseModuleFunctions() вызывает DBPathHelper.getConnection()
для каждого модуля, чтобы получить путь файла.

### CodeAnalysisEngine_base.java — предзагрузить пути один раз

```java
public void analyzeAllModulesWithGuarantee(List<Integer> allModuleIds) {
    // Предзагрузить все пути модулей за один запрос
    Map<Integer, String> modulePaths = preloadModulePaths(allModuleIds);

    // ... остальной код, но передать modulePaths в parseModuleFunctions
}

private Map<Integer, String> preloadModulePaths(List<Integer> moduleIds) {
    Map<Integer, String> paths = new HashMap<>();
    if (moduleIds.isEmpty()) return paths;
    try (Connection conn = DBPathHelper.getConnection();
         PreparedStatement ps = conn.prepareStatement("SELECT id, file_path FROM metadata_modules")) {
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                paths.put(rs.getInt("id"), rs.getString("file_path"));
            }
        }
    } catch (SQLException e) {
        System.err.println("Не удалось предзагрузить пути модулей: " + e.getMessage());
    }
    return paths;
}

private List<FunctionData> parseModuleFunctions(int moduleId, Map<Integer, String> modulePaths) {
    String modulePath = modulePaths.get(moduleId);
    // ... остальной код без getModulePathFromDB()
}
```

---

## Приоритет 6: Настройка PostgreSQL — прирост 1.5x на индексы

**Статус:** ✅ частично выполнено. Безопасный `ANALYZE` после Rust-загрузки добавлен. Рискованные настройки вроде `synchronous_commit = off` включать только через явный env-флаг.

### DBPathHelper.java — добавить в static блок или в applyFastPragmas

```java
private static void applyFastPragmas(Connection conn) throws SQLException {
    try (Statement stmt = conn.createStatement()) {
        stmt.execute("SET maintenance_work_mem = '512MB'");
        stmt.execute("SET work_mem = '64MB'");
        stmt.execute("SET synchronous_commit = off");
    }
}
```

Вызвать один раз при старте загрузки в UnifiedDataLoader.loadAllData().

---

## Приоритет 7: Перенос create_indexes в конец (Rust)

**Статус:** ⏳ осталось. Нужна аккуратная декомпозиция: уникальные/служебные индексы оставить до загрузки, тяжёлые GIN/FTS строить после.

engine.rs вызывает db::create_indexes() в середине процесса (строка 121).
Все последующие INSERT проходят через индексы — медленнее.

### engine.rs — перенести после analyze_modules

```rust
pub fn run(...) -> Result<()> {
    // ... загрузка объектов и модулей ...

    // УБРАТЬ отсюда:
    // db::create_indexes(&mut client)?;

    analyze_modules(&mut client, modules_to_analyze, 0.67, 0.95)?;

    // Создать индексы ОДИН раз в самом конце
    db::create_indexes(&mut client)?;

    progress(1.0);
    log("Rust engine завершён");
    Ok(())
}
```

---

## Приоритет 8: Увеличить BATCH_SIZE

**Статус:** ✅ выполнено для Java-анализатора: `500 -> 2000`.

CodeAnalysisEngine_base.java строка 18:

```java
private final int BATCH_SIZE = 500;
```

Увеличить до 2000–5000 при использовании PostgreSQL:
```java
private final int BATCH_SIZE = 2000;
```

---

## Приоритет 9: Pipeline-параллелизм (продвинутый)

**Статус:** ⏳ осталось. Делать после измерений, если batch/индексы не дадут достаточный эффект.

Сейчас конвейер Java-движка строго последовательный:
1. Парсинг функций → 2. Запись функций → 3. Анализ элементов → 4. Запись элементов

Можно делать pipeline: пока один chunk записывается в БД, следующий уже парсится.

```java
ExecutorService writeExecutor = Executors.newSingleThreadExecutor();

for (int chunkIdx = 0; chunkIdx < totalChunks; chunkIdx++) {
    List<Integer> chunkIds = ...;
    List<FunctionData> functions = parseAllFunctions(chunkIds);

    // Записываем предыдущий chunk в фоне
    Future<?> writeFuture = writeExecutor.submit(() -> {
        saveAllFunctionsToDatabase(prevFunctions);
        List<CodeElementData> elements = analyzeAllElements(prevFunctions);
        saveAllElementsToDatabase(elements);
    });

    prevFunctions = functions;
    writeFuture.get(); // ждать завершения записи предыдущего chunk
}
```

---

## Сводка

| Оптимизация | Сложность | Прирост |
|---|---|---|
| HikariCP connection pool | Низкая | 2–5x |
| Убрать System.gc() | Низкая | 1.5–2x |
| Batch INSERT (Java) | Средняя | 2–3x на запись |
| Batch INSERT (Rust) | Средняя | 2–3x на запись |
| Предзагрузка module paths | Низкая | 1.5x |
| PostgreSQL work_mem | Низкая | 1.5x на индексы |
| Перенос create_indexes (Rust) | Низкая | 1.3x |
| Увеличить BATCH_SIZE | Низкая | 1.2–1.5x |
| Pipeline-параллелизм | Высокая | 1.5–2x |

Суммарно: **5–15x** ускорение при реализации всех оптимизаций.
Минимальный набор (HikariCP + убрать gc + batch INSERT): **3–5x**.
