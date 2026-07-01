# Заметки по проекту MetaVision

- MetaVision содержит JavaFX/Java backend и Next.js frontend в `frontend/`.
- Web UI дерева метаданных реализован в `frontend/app/page.tsx`.
- Backend отдаёт данные дерева через `/api/object-types`, `/api/objects`, `/api/modules`, `/api/metadata-fields`, `/api/metadata-dependencies`.
- **bsl-analyzer 0.2.48** завендорен в `vendor/bsl-analyzer/` (скрипт `scripts/sync-vendor-bsl-analyzer.ps1`). `metavision-parser` использует features `analysis/dataflow/callgraph/search/full` и CLI: `analyze-types`, `analyze-dataflow`, `analyze-diagnostics`, `analyze-callgraph`, `index-search`, `search-query`, `--sarif`. Диагностик: **190** (ide-diagnostics 0.2.48).
- Rust engine по умолчанию (`engine=rust`) после ingest запускает семантический анализ через `RustSemanticAnalysis` + dual-run `RustDiagnosticDualRun` (включая weaving-коды: `WeavingSignatureMismatch`, `WeavingAnnotationNotApplicable`, `TypeMismatchByDocComment`).
- Новые таблицы PG: `type_info`, `diagnostics_results`, `dataflow_results`, `call_graph_enhanced`, `call_graph_enhanced_edges`, `call_graph_events`, `semantic_search_index`.
- API (Java `AnalysisWebServer`, frontend через `/api/metavision/*` rewrite): `/api/diagnostics`, `/api/diagnostics/sarif`, `/api/dataflow`, `/api/callgraph-centrality`, `/api/callgraph-events`, `/api/type-info`, `/api/search/hybrid`.
- MCP: крейт `metavision-mcp` (bsl-analyzer MCP + HTTP tools на :8090), сервис `metavision-mcp` в docker-compose; шаблон `config/bsl-analyzer.metavision.toml` с `[search.baseline]` на PostgreSQL (`METAVISION_PARSER_DB_URL`).
- `analysis_workspace.rs` автогенерирует `bsl-analyzer.toml` в корне выгрузки при отсутствии файла (CFE extensions, sqlite baseline).
- Frontend панель диагностик: фильтры weaving/error, секции Types/Dataflow/Event handlers, счётчик client→server рёбер на графе.
- Для больших баз критично не грузить `/api/metadata-fields` и `/api/metadata-dependencies` при простом раскрытии дерева: эти endpoint могут быть тяжёлыми. Структуру объекта лучше загружать лениво только при открытии страницы/панели «Реквизиты».
- Ручная повторная обработка выбранного объекта реализована через `/api/reprocess-object` (`POST` из UI и `GET ?objectId=...` для ручной проверки): Java web endpoint запускает Rust `metavision-parser --object-full-name ...`, а затем возвращает свежие модули/реквизиты/зависимости из БД. Анализ объекта больше не использует Java `ModuleLoader_bsl`, `MetadataStructureLoader` и `CodeAnalysisEngine_base`.
- В sandbox системный `npm` может быть нерабочим из-за отсутствующего `C:\Users\Alex.Ponomarenko\AppData\Roaming\npm\node_modules\npm\bin\npm-cli.js`; для проверки frontend можно запускать bundled Node из Codex runtime напрямую.
