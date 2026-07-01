# Текущая задача

## Описание
Диагностика и исправление проблем ленивой загрузки в UI MetaVision (недогрузка модулей/структуры/вызовов на больших данных), включая унификацию пагинации API и frontend-догрузки.

## План
- [completed] Добавить контракт пагинации (`limit/offset/hasMore/nextOffset`) для крупных endpoint backend
- [completed] Перевести frontend-загрузчики модулей/структуры/вызовов на `fetchAllItems`
- [completed] Добавить диагностику «тихой» недогрузки и проверить отсутствие ошибок линтера

## Хронология
- 2026-04-28: Начата диагностика ошибки 500 по endpoint metadata-dependencies.
- 2026-04-28: Подтверждена ошибка SQLite `circular reference: dep_tree` для `direction=both`.
- 2026-04-28: Исправлен SQL в `AnalysisWebServer`: рекурсия разделена на `outgoing_tree` и `incoming_tree` с последующим `UNION ALL`.
- 2026-04-28: Полная проверка сборкой временно заблокирована из-за неверного `JAVA_HOME` (`...\\zulu-17\\bin` вместо корня JDK).
- 2026-04-28: Обнаружено, что `/api/summary` отвечает ~45 сек, `/api/function-calls` ~29+ сек на большой БД (~3.3 GB), что провоцирует `ECONNRESET` в Next.js proxy.
- 2026-04-28: Добавлены backend-правки для кэша summary и ограничения обхода графа вызовов, но пересборка контейнера `metavision` блокируется сетевой ошибкой TLS/EOF при скачивании зависимостей Maven/registry.
- 2026-04-28: Временный обход применён в frontend (убраны авто-запросы summary и тяжёлого function-calls), frontend контейнер успешно пересобран и перезапущен.
- 2026-04-28: Для `/api/modules`, `/api/metadata-fields`, `/api/metadata-dependencies`, `/api/function-calls` добавлены `limit/offset` и унифицированный ответ c `hasMore/nextOffset`.
- 2026-04-28: В `frontend/app/page.tsx` загрузчики `loadModules`, `loadObjectStructure`, `loadFunctionDetails` переведены на `fetchAllItems`.
- 2026-04-28: В `fetchAllItems` добавлена диагностика: если endpoint возвращает страницу размера `limit` без `hasMore/nextOffset`, выбрасывается явная ошибка недогрузки.
- 2026-04-28: После ошибок `ECONNRESET` на `/api/function-calls` добавлена ранняя остановка обхода графа по целевому объёму страницы (`offset + limit + 1`) и уменьшен page size вызовов на frontend до 200.
- 2026-05-05: Ускорено раскрытие дерева метаданных в `frontend/app/page.tsx`: простое раскрытие объекта теперь грузит только модули, а тяжёлая структура реквизитов/зависимостей загружается лениво при открытии страницы «Реквизиты». Добавлены in-flight guards для модулей и структуры, чтобы параллельные эффекты не запускали дублирующие запросы.
- 2026-05-05: Сужены зависимости `useMemo` для дерева/модулей/функций, чтобы пересчёт дерева не происходил из-за нерелевантных изменений `analysis` (например, загрузки вызовов или элементов кода).
- 2026-05-05: Добавлена кнопка «Обработать объект» для выбранного объекта в web UI. Backend `POST /api/reprocess-object` перечитывает объект из файлов конфигурации, очищая старые модули, функции, реквизиты, зависимости и формы; frontend подменяет свежие модули/реквизиты/зависимости без перезагрузки страницы.
- 2026-05-05: После сообщения `Method not allowed` endpoint `/api/reprocess-object` расширен: теперь принимает и `POST`, и `GET ?objectId=...`; query-параметр `analyzeCode=0/false` отключает анализ BSL при ручном вызове.
- 2026-05-05: Выполнены шаги отказа от Java-анализатора для повторной обработки объекта: в Rust parser добавлен параметр `--object-full-name`, реализован `engine::run_object`, добавлена очистка модулей объекта в Rust DB-layer. Java endpoint `/api/reprocess-object` теперь запускает Rust parser как subprocess и больше не вызывает Java loaders/analyzer.
- 2026-05-05: Реализован первый пакет оптимизаций из `PERFORMANCE_OPTIMIZATION.md`: Java `DBPathHelper` переведён с `DriverManager` на HikariCP с env-настройками пула, из Java-загрузчика/анализатора убраны явные `System.gc()`, `BATCH_SIZE` Java-анализатора увеличен до 2000, Rust-запись функций/элементов переведена на chunk-транзакции с batch helper'ами `insert_functions_batch` / `insert_code_elements_batch`.
- 2026-05-05: Проверки после оптимизаций: `cargo build --release` успешно (остались только старые warning'и о `open`/`migrate_tables`/`source_code`), `.\gradlew.bat --no-daemon compileJava -PskipRust` успешно при разрешённом loopback для Gradle.
- 2026-05-05: Добавлены безопасные follow-up оптимизации: frontend polling `/api/status` теперь включается только при `running=true`, а Rust parser выполняет PostgreSQL `ANALYZE` после полной загрузки и после повторной обработки одного объекта. Проверки: `cargo build --release`, `tsc --noEmit`, `next build` успешно.
- 2026-05-05: Для долгого Rust-этапа `Сканирование конфигурации...` добавлена наблюдаемость: `xml_loader::scan_configuration` теперь периодически печатает `file_queue={...}` с elapsed/processed/total/page/items и логирует elapsed каждые 50 объектов; `AnalysisWebServer /api/status` отдаёт `fileQueue`, а frontend показывает отдельную панель «Очередь файлов».
- 2026-05-05: `/api/summary` переведён на materialized snapshot `analysis_summary`: Rust создаёт таблицу, Java endpoint читает готовые значения из БД/памяти, тяжёлый пересчёт `COUNT(*)` выполняется после анализа, после `reprocess-object` или явно через `?refresh=1`. Кнопка «Обновить статистику» теперь вызывает refresh. Проверки: `cargo build --release`, `compileJava -PskipRust`, `tsc --noEmit`, `next build`.
- 2026-05-05: Убрано новое заполнение `function_text_find`: Rust `insert_functions_batch` и Java `CodeAnalysisEngine_base` больше не пишут lowercase-дубликат полного текста функции; `Scanner_Security`, `FunctionTextSearcher_poiskovik` и field usage в `AnalysisWebServer` переведены на `function_text`. Колонка оставлена в DDL только для совместимости со старыми БД. Проверки: `cargo build --release`, `compileJava -PskipRust`, `tsc --noEmit`, `next build`.
- 2026-05-05: По `REVIEW_VISUAL.md` закрыт первый визуальный пакет frontend: responsive layout на 900/390px больше не обрезает контент, вкладки переведены с emoji на `lucide-react`, добавлены базовые `aria-label`/roles/focus-visible. Проверки: `next build`, Playwright screenshots desktop/tablet/mobile.
- 2026-05-05: По `REVIEW_VISUAL.md` закрыт второй визуальный пакет frontend: добавлена keyboard-навигация дерева стрелками/Home/End, раскрытие/сворачивание через ArrowRight/ArrowLeft, единый стартовый hint рабочей области и центрированный graph empty state. Проверки: `next build`, Docker rebuild frontend, Playwright keyboard smoke на `localhost:3000`.
- 2026-05-05: По `REVIEW_VISUAL.md` закрыт третий визуальный пакет frontend: добавлен light/dark theme toggle с сохранением в `localStorage`, учётом `prefers-color-scheme` и semantic CSS variables для ключевых зон UI. Проверки: `next build`, Docker rebuild frontend, Playwright screenshots light/dark на `localhost:3000`.
- 2026-05-05: По `REVIEW_VISUAL.md` закрыта виртуализация дерева frontend без внешних зависимостей: видимые узлы собираются в плоский `TreeVirtualRow` список, рендерится viewport+overscan через spacer; keyboard-навигация адаптирована через `data-row-index`. Проверки: Docker rebuild frontend, Playwright на desktop/tablet/mobile показал 45/44/27 DOM-строк вместо 486 при раскрытой группе `Справочники`.
