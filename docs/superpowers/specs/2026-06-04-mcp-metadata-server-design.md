# MCP-сервер метаданных 1С для MetaVision — дизайн

- **Дата:** 2026-06-04
- **Статус:** черновик на согласовании
- **Автор:** дизайн-сессия (brainstorming)
- **Область:** добавление в проект MetaVision возможности выступать MCP-сервером для анализа метаданных и кода конфигураций 1С

---

## 1. Цель

Дать MetaVision возможность работать как **MCP-сервер**, предоставляющий AI-агентам (Cursor, Claude и др.) три инструмента для анализа метаданных и BSL-кода конфигураций 1С:

1. `search_metadata` — структурный поиск по графу метаданных (Cypher).
2. `search_metadata_by_description` — семантический поиск объектов по описаниям (fulltext/hybrid).
3. `search_code` — семантический поиск процедур/функций и получение их исходного кода.

Сервер должен поддерживать три режима работы (Template / LLM / Combined) и два режима поиска по описаниям (Fulltext / Hybrid), управляемые переменными окружения — в соответствии с исходной спецификацией.

### Критерии успеха

- AI-агент по сети (HTTP/SSE) подключается к серверу, видит 3 инструмента и получает корректные ответы.
- В Template Mode выполняются точные шаблонные операции против графа/БД без LLM.
- В Combined/LLM Mode запрос на естественном языке преобразуется в безопасный read-only Cypher.
- Семантический поиск работает как минимум в fulltext-режиме, с опциональным гибридным (векторным) режимом.
- Сервер не модифицирует данные (read-only) и не нарушает существующий пайплайн MetaVision.

---

## 2. Контекст существующего проекта

MetaVision — Java 17 + JavaFX десктоп и headless-бэкенд `AnalysisWebServer` (`com.sun.net.httpserver`) с REST API.

**Пайплайн данных:**

```
Выгрузка 1С (XML/BSL)
   │  Rust-парсер (metavision-parser)
   ▼
PostgreSQL  (metadata_objects, metadata_fields, metadata_dependencies,
             metadata_forms, event_subscriptions, proc_call_graph,
             metadata_functions, code_elements, function_descriptions, …)
   │  GraphSyncService (Java)
   ▼
FalkorDB    (граф метаданных, Cypher через GRAPH.QUERY)
```

**Текущая схема графа FalkorDB:**

- Узлы: `MetaObject`, `MetadataField`, `Form`, `EventSubscription`, `Function`.
- Связи: `HAS_FIELD`, `FIELD_REF`, `HAS_FORM`, `DECLARES`, `DEPENDS_ON`, `CALLS`, `HANDLES_WITH`, `SUBSCRIBES_TO`, `HAS_HANDLER`, `WRITES_MOVEMENT`.

**Поиск:** сейчас полнотекстовый через PostgreSQL `to_tsvector('russian', …)`. Векторных эмбеддингов для поиска нет. Ollama используется для генерации описаний функций (есть `/v1/embeddings`, можно переиспользовать).

**Вывод:** инфраструктура (граф + Cypher + PostgreSQL + LLM) под MCP-сервер уже есть. Требуется добавить слой протокола MCP, библиотеку Cypher-шаблонов, NL→Cypher, гибридный поиск и расширить парсер/граф под недостающие сущности.

---

## 3. Архитектура

Новый контейнер **`mcp-server`** (Python, FastMCP) в `docker-compose.yml`, рядом с `falkordb` и Postgres. Он **read-only** и не зависит от Java-бэкенда — читает данные напрямую.

```
AI-агент (Cursor/Claude)
      │  MCP over Streamable HTTP  (endpoint /mcp)
      ▼
┌──────────────────────────────┐
│  mcp-server (Python/FastMCP)  │
│  ├─ MCP-слой: 3 tools         │
│  ├─ Template engine           │  JSON-операция → параметризованный Cypher/SQL
│  ├─ NL→Cypher (LLM-клиент)    │  OpenAI-совместимый API
│  ├─ Hybrid search             │  fulltext + векторный, RRF-объединение
│  ├─ FalkorDB-клиент (redis)   │  GRAPH.QUERY (RO-запросы)
│  └─ Postgres-клиент (psycopg) │  SQL (RO)
└──────┬───────────────┬────────┘
       ▼               ▼
   FalkorDB         PostgreSQL
```

### Принципы

- **Read-only сайдкар.** Наполнение графа/БД — задача существующего пайплайна MetaVision. MCP-сервер только читает.
- **Faithful к спецификации.** Структурные запросы (`search_metadata`) идут в граф (Cypher). Семантические — гибрид Postgres fulltext + векторный индекс.
- **Без нового состояния.** Сервер не держит собственной БД; кэш — только в памяти/опционально.
- **Изоляция модулей.** Чёткие границы: `transport` (MCP), `tools` (3 инструмента), `templates` (операции), `cypher`/`sql` (доступ к данным), `nl2cypher` (LLM), `search` (гибрид).

### Выбор графа конфигурации (multi-tenant)

Сервер серверный/многопользовательский. Имя графа FalkorDB и/или подключение к Postgres выбирается через:
- переменную окружения `FALKORDB_GRAPH` (по умолчанию) — фиксированная конфигурация на инстанс, **или**
- параметр инструмента (например, `graph`/`database`) — если нужно несколько конфигураций на один сервер.

Решение по умолчанию: **один граф на инстанс через `FALKORDB_GRAPH`**, с возможностью переопределить параметром инструмента (опционально, фаза ≥1).

---

## 4. Режимы работы (env)

### Режимы обработки запросов

| Режим | `TEMPLATE_MODE_ENABLED` | `TEMPLATE_MODE_ONLY` | LLM (`OPENAI_*`) |
|---|---|---|---|
| Template Mode Only (по умолчанию) | `true` | `true` | не нужен |
| LLM Mode Only | `false` | `false` | обязателен |
| Combined Mode | `true` | `false` | обязателен |

LLM-переменные: `OPENAI_API_KEY`, `OPENAI_API_BASE`, `OPENAI_MODEL`.

### Режимы поиска по описаниям

| Режим | Условие активации |
|---|---|
| Fulltext-only (по умолчанию) | `EMBEDDING_API_BASE` не задан, или соответствующий `ENABLE_*_EMBEDDING=false` |
| Hybrid | заданы `EMBEDDING_API_BASE`, `EMBEDDING_API_KEY`, `EMBEDDING_MODEL` и `ENABLE_*_EMBEDDING=true` |

Флаги: `ENABLE_ROUTINE_DESCRIPTION_EMBEDDING`, `ENABLE_METADATA_DESCRIPTION_EMBEDDING`.

Эмбеддинги могут считаться через уже имеющийся Ollama (`/v1/embeddings`) или внешний OpenAI-совместимый сервис.

### Переменные подключения

`FALKORDB_URL`, `FALKORDB_GRAPH`, `METAVISION_DB_URL`/`METAVISION_DB_USER`/`METAVISION_DB_PASSWORD` (read-only пользователь желателен), `MCP_HTTP_HOST`, `MCP_HTTP_PORT`, `MCP_AUTH_TOKEN` (опционально).

---

## 5. Инструменты MCP

### 5.1 `search_metadata`

Структурный поиск по графу. Принимает либо естественный язык (LLM/Combined), либо шаблонный JSON: `{ "operation": "...", "params": { ... } }`.

Категории операций (полный целевой список, реализуется по фазам):

- Структура: `list_attributes`, `list_tabular_parts`, `list_resources`, `list_dimensions`, `object_structure`
- Связи: `find_objects_using_object`, `find_usages_of_object`, `find_documents_making_movements_into_register`
- Формы: `list_forms`, `get_default_forms`, `list_form_controls`, `list_form_events`, `list_form_commands`, `list_form_bindings`, `list_form_attributes`, `list_form_event_handlers`
- Команды/макеты: `list_commands`, `list_layouts`, `find_objects_by_command`, `find_objects_by_layout`
- Типы: `get_attribute_type`, `get_tabular_attribute_type`, `list_attributes_with_type`, `get_resource_type`, `get_dimension_type`
- Перечисления/предопределённые: `list_enum_values`, `list_predefined_of_object`, `find_predefined_by_name_in_object`, `find_predefined_by_flag`
- HTTP-сервисы: `list_http_services`, `list_url_templates_of_service`, `list_url_methods_of_template`
- Права: `list_roles_with_access_to_target`, `list_access_targets_of_role`, `get_access_of_role_to_target`
- События: `list_event_subscriptions`, `list_event_subscriptions_of_object`, `get_event_subscription_sources`
- Поиск/навигация: `list_objects_by_category`, `list_objects_by_name`, `resolve_qn`, `find_by_guid`
- Граф вызовов BSL: `list_callees_of_routine`, `list_callers_of_routine`, `call_graph_subtree`, `find_calls_between_owners`, `find_unused_routines`, `list_exported_routines`
- Модули/процедуры: `list_modules_of_owner`, `list_module_routines`, `list_common_module_routines`, `find_routines_by_name`, `find_routines_by_signature`, `list_routine_handled_events`, `list_event_subscription_handlers`

### 5.2 `search_metadata_by_description`

Полнотекстовый/векторный поиск по полям `Справка`, `Синоним`, `Комментарий`, `Описание`, `Наименование`. Фильтр по категории. Операция: `search_metadata_by_description`.

### 5.3 `search_code`

Семантический поиск процедур/функций по описанию (комментарий перед процедурой) + получение исходного кода.
Операции: `find_routines_by_description`, `get_routine_body` (по ID, имени+владельцу или сигнатуре). Фильтры: тип, экспортность, директива, владелец. Особый режим БСП (фильтр по области `ПрограммныйИнтерфейс`).

---

## 6. Анализ пробелов в данных

| Сущность | Сейчас | Действие |
|---|---|---|
| Реквизиты/ТЧ/ресурсы/измерения, типы, связи | ✅ Postgres+граф | переиспользовать |
| Формы, обработчики событий форм | ✅ частично (`handlers_json`) | спроецировать в граф |
| Граф вызовов BSL (callers/callees) | ✅ `proc_call_graph` + `CALLS` | переиспользовать |
| Подписки на события | ✅ | переиспользовать |
| Роли и права (RLS-условия) | ❌ | парсер + таблицы + узлы графа |
| Значения перечислений | ❌ (только объект) | парсер + граф |
| HTTP-сервисы: шаблоны URL, методы | ❌ (только объект) | парсер + граф |
| Предопределённые элементы | ❌ | парсер + граф |
| Журналы документов и графы | ❌ (только объект) | парсер + граф |
| Элементы управления форм, иерархия, привязки команд | ❌ | парсер форм + граф |
| Команды объектов, макеты | ⚠️ частично | парсер + граф |
| Поиск по GUID/UUID | ❌ нет колонки | uuid в парсер/БД/граф |

---

## 7. Дорожная карта (под-проекты)

Каждая фаза — отдельный цикл spec → plan → реализация.

- **Фаза 0 — Каркас MCP.** Контейнер `mcp-server`, MCP по Streamable HTTP, 3 инструмента-заглушки, клиенты FalkorDB и Postgres, режимы через env, healthcheck в compose. Опциональная авторизация по токену.
- **Фаза 1 — Template Mode на текущих данных.** ~25–30 операций, покрываемых текущим графом+Postgres (структура, связи, формы, граф вызовов, подписки, типы) + `search_metadata_by_description` и `search_code`/`get_routine_body` на fulltext.
- **Фаза 2 — Combined Mode (NL→Cypher).** Передача схемы графа в промпт, генерация Cypher из NL, валидация/санитайз (только чтение), фолбэк на шаблоны.
- **Фаза 3 — Права/роли.** Парсер ролей (Rights.xml) с RLS → Postgres → граф (`Role`, связь `ACCESSES` с условиями) → шаблоны прав.
- **Фаза 4 — Перечисления, HTTP-сервисы, предопределённые, журналы, GUID.** Допарсинг внутренностей + узлы/связи + шаблоны (`list_enum_values`, `list_url_*`, `find_predefined_*`, `find_by_guid`).
- **Фаза 5 — Элементы управления форм и привязки + макеты/команды.** Парсинг дерева контролов и привязок → граф → шаблоны форм/команд/макетов.
- **Фаза 6 — Гибридный (векторный) поиск.** Векторная индексация описаний (FalkorDB vector index или pgvector), RRF-объединение с fulltext, `ENABLE_*_EMBEDDING`.

Фазы 0–2 дают рабочий MCP-сервер; 3–6 наращивают полноту до спецификации.

---

## 8. Обработка ошибок

- Неизвестная операция шаблона → структурированная ошибка с перечнем поддерживаемых операций.
- Недоступен FalkorDB/Postgres → понятное сообщение, healthcheck `unhealthy`.
- LLM сгенерировал не-read-only/некорректный Cypher → запрос отклоняется, фолбэк или ошибка.
- Пустой результат → валидный пустой ответ, не ошибка.
- Таймауты подключения настраиваются через env.

---

## 9. Безопасность

- Сервер **read-only**: разрешены только `MATCH`/`RETURN`-подобные Cypher и `SELECT` SQL. Запрещены `CREATE/MERGE/SET/DELETE/DROP/CALL db.*` на запись. Для NL→Cypher — обязательная валидация перед выполнением.
- Желателен отдельный read-only пользователь PostgreSQL.
- Опциональная авторизация HTTP по токену (`MCP_AUTH_TOKEN`).
- Никаких исходников конфигурации наружу, кроме явно запрошенного кода процедур через `get_routine_body`.

---

## 10. Тестирование

- Юнит-тесты движка шаблонов: операция → ожидаемый Cypher/SQL (с параметрами).
- Контрактные тесты MCP: `initialize`, `tools/list`, `tools/call` для каждого инструмента.
- Интеграционные тесты против тестового FalkorDB+Postgres с маленькой эталонной конфигурацией (можно `sample-config`).
- Тест валидатора read-only для NL→Cypher (попытки записи отклоняются).
- Smoke-тест гибридного поиска при включённых эмбеддингах.

---

## 11. Открытые вопросы / решения по умолчанию

- **Имя графа/конфигурации:** по умолчанию один граф на инстанс (`FALKORDB_GRAPH`); параметр инструмента — опционально.
- **Провайдер эмбеддингов:** по умолчанию — переиспользовать Ollama (`/v1/embeddings`); внешний через `EMBEDDING_API_BASE`.
- **Хранилище векторов:** решается в фазе 6 (FalkorDB vector index vs pgvector) — выбор в spec фазы 6.
- **Транспорт:** Streamable HTTP (SSE). stdio — не в объёме (можно добавить позже).
