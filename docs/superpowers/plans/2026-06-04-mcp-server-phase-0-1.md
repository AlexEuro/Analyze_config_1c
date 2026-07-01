# MCP-сервер метаданных 1С — Фазы 0+1 (план реализации)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Поднять read-only MCP-сервер (Python/FastMCP) в docker-compose, который по Streamable HTTP отдаёт 3 инструмента и в Template Mode выполняет структурные операции по графу FalkorDB и семантический fulltext-поиск по PostgreSQL.

**Architecture:** Отдельный контейнер `mcp-server`, читает FalkorDB (`GRAPH.QUERY`) и PostgreSQL (`SELECT`). Слои: `config` → `clients` (falkor/pg) → `templates` (операция→Cypher/SQL) и `search` (fulltext) → `tools` (3 инструмента) → `server` (FastMCP HTTP). LLM и эмбеддинги в этих фазах не используются (Template/Fulltext only).

**Tech Stack:** Python 3.12, FastMCP (`mcp` SDK), `redis` (FalkorDB через RESP), `psycopg[binary]` 3.x, `pytest`, Docker.

Спецификация: `docs/superpowers/specs/2026-06-04-mcp-metadata-server-design.md`.

---

## Структура файлов

```
mcp-server/
  pyproject.toml
  Dockerfile
  .env.example
  src/metavision_mcp/
    __init__.py
    config.py            # парсинг env, режимы
    falkor_client.py     # клиент FalkorDB GRAPH.QUERY (read-only)
    pg_client.py         # пул psycopg, read-only SELECT
    errors.py            # типы ошибок MCP
    cypher_guard.py      # проверка read-only Cypher
    templates/
      __init__.py
      registry.py        # реестр операция -> билдер Cypher
      params.py          # валидация параметров операций
    search/
      __init__.py
      code_search.py     # find_routines_by_description, get_routine_body
      metadata_search.py # search_metadata_by_description (fulltext)
    tools.py             # регистрация 3 инструментов FastMCP
    server.py            # сборка FastMCP-приложения + HTTP entrypoint
  tests/
    conftest.py
    test_config.py
    test_cypher_guard.py
    test_templates_registry.py
    test_code_search.py
    test_metadata_search.py
    test_tools_contract.py
    test_integration_falkor.py   # @pytest.mark.integration
```

**Ответственность модулей:**
- `config.py` — единая точка чтения окружения и определения режимов; чистые функции, без I/O.
- `falkor_client.py` / `pg_client.py` — только доступ к данным; знают про соединения, ничего про MCP.
- `templates/registry.py` — чистое преобразование `(operation, params) -> (cypher_text, cypher_params)`; не выполняет запросы.
- `search/*` — fulltext-логика поверх Postgres.
- `tools.py` — связывает запрос инструмента с registry/search и клиентами.
- `server.py` — транспорт и запуск.

---

## Task 0: Каркас Python-проекта

**Files:**
- Create: `mcp-server/pyproject.toml`
- Create: `mcp-server/src/metavision_mcp/__init__.py`
- Create: `mcp-server/tests/conftest.py`

- [ ] **Step 1: Создать `pyproject.toml`**

```toml
[project]
name = "metavision-mcp"
version = "0.1.0"
description = "MCP server for 1C metadata graph (MetaVision)"
requires-python = ">=3.12"
dependencies = [
    "mcp>=1.2.0",
    "redis>=5.0.0",
    "psycopg[binary]>=3.2.0",
]

[project.optional-dependencies]
dev = ["pytest>=8.0.0", "pytest-asyncio>=0.23.0"]

[project.scripts]
metavision-mcp = "metavision_mcp.server:main"

[build-system]
requires = ["hatchling"]
build-backend = "hatchling.build"

[tool.pytest.ini_options]
markers = ["integration: requires running FalkorDB and PostgreSQL"]
addopts = "-m 'not integration'"
asyncio_mode = "auto"
```

- [ ] **Step 2: Создать пустой пакет**

`mcp-server/src/metavision_mcp/__init__.py`:

```python
__version__ = "0.1.0"
```

- [ ] **Step 3: Создать `conftest.py` с путём к src**

`mcp-server/tests/conftest.py`:

```python
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))
```

- [ ] **Step 4: Установить зависимости и проверить импорт**

Run (в каталоге `mcp-server`): `python -m venv .venv && .venv\Scripts\pip install -e ".[dev]"`
Expected: установка без ошибок.

- [ ] **Step 5: Commit**

```bash
git add mcp-server/pyproject.toml mcp-server/src/metavision_mcp/__init__.py mcp-server/tests/conftest.py
git commit -m "chore(mcp): scaffold python project for metavision mcp server"
```

---

## Task 1: Конфигурация и режимы (`config.py`)

**Files:**
- Create: `mcp-server/src/metavision_mcp/config.py`
- Test: `mcp-server/tests/test_config.py`

- [ ] **Step 1: Написать падающий тест**

`mcp-server/tests/test_config.py`:

```python
from metavision_mcp.config import Config, ProcessingMode


def test_default_is_template_only():
    cfg = Config.from_env({})
    assert cfg.mode == ProcessingMode.TEMPLATE_ONLY
    assert cfg.template_enabled is True
    assert cfg.llm_enabled is False


def test_combined_mode_requires_openai():
    env = {
        "TEMPLATE_MODE_ENABLED": "true",
        "TEMPLATE_MODE_ONLY": "false",
        "OPENAI_API_KEY": "k",
        "OPENAI_API_BASE": "http://llm",
        "OPENAI_MODEL": "m",
    }
    cfg = Config.from_env(env)
    assert cfg.mode == ProcessingMode.COMBINED
    assert cfg.llm_enabled is True


def test_falkor_defaults():
    cfg = Config.from_env({})
    assert cfg.falkor_url == "redis://falkordb:6379"
    assert cfg.falkor_graph == "metavision"
```

- [ ] **Step 2: Запустить тест — убедиться, что падает**

Run: `pytest tests/test_config.py -v`
Expected: FAIL (`ModuleNotFoundError: metavision_mcp.config`).

- [ ] **Step 3: Реализовать `config.py`**

```python
from __future__ import annotations

import os
from dataclasses import dataclass
from enum import Enum


class ProcessingMode(str, Enum):
    TEMPLATE_ONLY = "template_only"
    LLM_ONLY = "llm_only"
    COMBINED = "combined"


def _bool(env: dict[str, str], key: str, default: bool) -> bool:
    raw = env.get(key)
    if raw is None or raw.strip() == "":
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


@dataclass(frozen=True)
class Config:
    mode: ProcessingMode
    template_enabled: bool
    llm_enabled: bool
    openai_api_key: str | None
    openai_api_base: str | None
    openai_model: str | None
    falkor_url: str
    falkor_graph: str
    pg_url: str | None
    pg_user: str | None
    pg_password: str | None
    routine_embedding: bool
    metadata_embedding: bool
    embedding_api_base: str | None
    http_host: str
    http_port: int
    auth_token: str | None

    @staticmethod
    def from_env(env: dict[str, str] | None = None) -> "Config":
        env = dict(os.environ if env is None else env)
        template_enabled = _bool(env, "TEMPLATE_MODE_ENABLED", True)
        template_only = _bool(env, "TEMPLATE_MODE_ONLY", True)
        if template_enabled and template_only:
            mode = ProcessingMode.TEMPLATE_ONLY
        elif template_enabled and not template_only:
            mode = ProcessingMode.COMBINED
        else:
            mode = ProcessingMode.LLM_ONLY
        llm_enabled = mode in (ProcessingMode.COMBINED, ProcessingMode.LLM_ONLY)
        embedding_api_base = env.get("EMBEDDING_API_BASE") or None
        return Config(
            mode=mode,
            template_enabled=template_enabled,
            llm_enabled=llm_enabled,
            openai_api_key=env.get("OPENAI_API_KEY") or None,
            openai_api_base=env.get("OPENAI_API_BASE") or None,
            openai_model=env.get("OPENAI_MODEL") or None,
            falkor_url=env.get("FALKORDB_URL") or "redis://falkordb:6379",
            falkor_graph=env.get("FALKORDB_GRAPH") or "metavision",
            pg_url=env.get("METAVISION_DB_URL") or None,
            pg_user=env.get("METAVISION_DB_USER") or None,
            pg_password=env.get("METAVISION_DB_PASSWORD") or None,
            routine_embedding=_bool(env, "ENABLE_ROUTINE_DESCRIPTION_EMBEDDING", False)
            and embedding_api_base is not None,
            metadata_embedding=_bool(env, "ENABLE_METADATA_DESCRIPTION_EMBEDDING", False)
            and embedding_api_base is not None,
            embedding_api_base=embedding_api_base,
            http_host=env.get("MCP_HTTP_HOST") or "0.0.0.0",
            http_port=int(env.get("MCP_HTTP_PORT") or "8090"),
            auth_token=env.get("MCP_AUTH_TOKEN") or None,
        )
```

- [ ] **Step 4: Запустить тест — должен пройти**

Run: `pytest tests/test_config.py -v`
Expected: PASS (3 теста).

- [ ] **Step 5: Commit**

```bash
git add mcp-server/src/metavision_mcp/config.py mcp-server/tests/test_config.py
git commit -m "feat(mcp): add env-driven config with processing modes"
```

---

## Task 2: Read-only валидатор Cypher (`cypher_guard.py`)

Используется уже в Template Mode как страховка (шаблоны статичны, но валидатор гарантирует read-only) и понадобится в фазе 2.

**Files:**
- Create: `mcp-server/src/metavision_mcp/cypher_guard.py`
- Create: `mcp-server/src/metavision_mcp/errors.py`
- Test: `mcp-server/tests/test_cypher_guard.py`

- [ ] **Step 1: Написать падающий тест**

`mcp-server/tests/test_cypher_guard.py`:

```python
import pytest

from metavision_mcp.cypher_guard import assert_read_only
from metavision_mcp.errors import UnsafeQueryError


def test_allows_match_return():
    assert_read_only("MATCH (n:MetaObject) RETURN n LIMIT 10")


@pytest.mark.parametrize("query", [
    "MATCH (n) DELETE n",
    "CREATE (n:Foo)",
    "MATCH (n) SET n.x = 1",
    "MERGE (n:Bar {k:1})",
    "MATCH (n) REMOVE n.x",
    "CALL db.idx.fulltext.drop('x')",
])
def test_rejects_writes(query):
    with pytest.raises(UnsafeQueryError):
        assert_read_only(query)
```

- [ ] **Step 2: Запустить — падает**

Run: `pytest tests/test_cypher_guard.py -v`
Expected: FAIL (модуль отсутствует).

- [ ] **Step 3: Реализовать `errors.py`**

```python
class McpToolError(Exception):
    """Base error returned to MCP client."""


class UnsafeQueryError(McpToolError):
    """Cypher contains write operations."""


class UnknownOperationError(McpToolError):
    """Template operation is not registered."""


class InvalidParamsError(McpToolError):
    """Operation parameters are missing or invalid."""


class DataSourceError(McpToolError):
    """FalkorDB or PostgreSQL is unavailable or returned an error."""
```

- [ ] **Step 4: Реализовать `cypher_guard.py`**

```python
import re

from .errors import UnsafeQueryError

_FORBIDDEN = re.compile(
    r"\b(CREATE|MERGE|DELETE|DETACH|SET|REMOVE|DROP|FOREACH|LOAD\s+CSV)\b",
    re.IGNORECASE,
)
_FORBIDDEN_CALL = re.compile(r"\bCALL\b", re.IGNORECASE)


def assert_read_only(cypher: str) -> None:
    text = cypher.strip()
    if _FORBIDDEN.search(text):
        raise UnsafeQueryError(f"Write operation detected in Cypher: {cypher!r}")
    if _FORBIDDEN_CALL.search(text):
        raise UnsafeQueryError(f"CALL is not allowed in read-only mode: {cypher!r}")
```

- [ ] **Step 5: Запустить — проходит**

Run: `pytest tests/test_cypher_guard.py -v`
Expected: PASS (7 кейсов).

- [ ] **Step 6: Commit**

```bash
git add mcp-server/src/metavision_mcp/cypher_guard.py mcp-server/src/metavision_mcp/errors.py mcp-server/tests/test_cypher_guard.py
git commit -m "feat(mcp): add read-only cypher guard and error types"
```

---

## Task 3: Реестр шаблонных операций (`templates/registry.py`)

Чистая функция: `build(operation, params) -> (cypher, cypher_params)`. Покрывает операции Фазы 1, выполнимые по текущему графу. Параметры подставляются как Cypher-параметры `$name` (FalkorDB поддерживает параметры в `GRAPH.QUERY ... params`).

**Files:**
- Create: `mcp-server/src/metavision_mcp/templates/__init__.py`
- Create: `mcp-server/src/metavision_mcp/templates/registry.py`
- Test: `mcp-server/tests/test_templates_registry.py`

- [ ] **Step 1: Написать падающий тест**

`mcp-server/tests/test_templates_registry.py`:

```python
import pytest

from metavision_mcp.templates.registry import build, OPERATIONS
from metavision_mcp.errors import UnknownOperationError, InvalidParamsError
from metavision_mcp.cypher_guard import assert_read_only


def test_unknown_operation():
    with pytest.raises(UnknownOperationError):
        build("nope", {})


def test_missing_param():
    with pytest.raises(InvalidParamsError):
        build("list_attributes", {})


def test_list_attributes_builds_param_cypher():
    cypher, params = build("list_attributes", {"object": "Справочник.Контрагенты"})
    assert "HAS_FIELD" in cypher
    assert params == {"object": "Справочник.Контрагенты"}
    assert_read_only(cypher)


def test_all_operations_are_read_only():
    sample = {
        "object": "Справочник.Контрагенты",
        "target": "Справочник.Контрагенты",
        "routine": "ПередЗаписью",
        "owner": "Справочник.Контрагенты",
        "name": "Контрагент",
        "category": "Справочник",
        "type_name": "Справочник.Контрагенты",
        "depth": 2,
    }
    for op in OPERATIONS:
        cypher, _ = build(op, sample)
        assert_read_only(cypher)
```

- [ ] **Step 2: Запустить — падает**

Run: `pytest tests/test_templates_registry.py -v`
Expected: FAIL (модуль отсутствует).

- [ ] **Step 3: Реализовать `templates/__init__.py`**

```python
```

(пустой файл-маркер пакета)

- [ ] **Step 4: Реализовать `templates/registry.py`**

```python
from __future__ import annotations

from collections.abc import Callable

from ..errors import InvalidParamsError, UnknownOperationError

# Каждая запись: (требуемые параметры, функция -> cypher)
Builder = Callable[[dict], str]


def _require(params: dict, *names: str) -> None:
    missing = [n for n in names if not params.get(n)]
    if missing:
        raise InvalidParamsError(f"Missing required params: {', '.join(missing)}")


def _depth(params: dict, default: int = 1) -> int:
    try:
        d = int(params.get("depth", default))
    except (TypeError, ValueError):
        raise InvalidParamsError("depth must be an integer")
    return max(1, min(d, 5))


# --- Структура объекта ---
def _list_attributes(p: dict) -> str:
    _require(p, "object")
    return (
        "MATCH (o:MetaObject {fullName:$object})-[r:HAS_FIELD]->(f:MetadataField) "
        "WHERE r.fieldKind = 'Реквизит' "
        "RETURN f.name AS name, f.typeName AS type, f.fullPath AS path "
        "ORDER BY name"
    )


def _list_tabular_parts(p: dict) -> str:
    _require(p, "object")
    return (
        "MATCH (o:MetaObject {fullName:$object})-[r:HAS_FIELD]->(f:MetadataField) "
        "WHERE r.fieldKind = 'ТабличнаяЧасть' "
        "RETURN DISTINCT f.name AS name, f.fullPath AS path ORDER BY name"
    )


def _list_resources(p: dict) -> str:
    _require(p, "object")
    return (
        "MATCH (o:MetaObject {fullName:$object})-[r:HAS_FIELD]->(f:MetadataField) "
        "WHERE r.fieldKind = 'Ресурс' "
        "RETURN f.name AS name, f.typeName AS type ORDER BY name"
    )


def _list_dimensions(p: dict) -> str:
    _require(p, "object")
    return (
        "MATCH (o:MetaObject {fullName:$object})-[r:HAS_FIELD]->(f:MetadataField) "
        "WHERE r.fieldKind = 'Измерение' "
        "RETURN f.name AS name, f.typeName AS type ORDER BY name"
    )


def _object_structure(p: dict) -> str:
    _require(p, "object")
    return (
        "MATCH (o:MetaObject {fullName:$object})-[r:HAS_FIELD]->(f:MetadataField) "
        "RETURN r.fieldKind AS kind, f.name AS name, f.typeName AS type, "
        "f.fullPath AS path ORDER BY kind, name"
    )


def _get_attribute_type(p: dict) -> str:
    _require(p, "object", "name")
    return (
        "MATCH (o:MetaObject {fullName:$object})-[r:HAS_FIELD]->(f:MetadataField) "
        "WHERE f.name = $name "
        "RETURN f.name AS name, f.typeName AS type, r.fieldKind AS kind"
    )


def _list_attributes_with_type(p: dict) -> str:
    _require(p, "type_name")
    return (
        "MATCH (o:MetaObject)-[r:HAS_FIELD]->(f:MetadataField) "
        "WHERE f.typeName = $type_name "
        "RETURN o.fullName AS object, f.name AS name, r.fieldKind AS kind "
        "ORDER BY object, name"
    )


# --- Связи и зависимости ---
def _find_objects_using_object(p: dict) -> str:
    _require(p, "target")
    return (
        "MATCH (f:MetadataField)-[r:FIELD_REF]->(t:MetaObject {fullName:$target}) "
        "MATCH (o:MetaObject)-[:HAS_FIELD]->(f) "
        "RETURN DISTINCT o.fullName AS object, f.fullPath AS via_field, "
        "r.fieldKind AS kind ORDER BY object"
    )


def _find_usages_of_object(p: dict) -> str:
    _require(p, "target")
    return (
        "MATCH (s:MetaObject)-[r:DEPENDS_ON]->(t:MetaObject {fullName:$target}) "
        "RETURN DISTINCT s.fullName AS object, r.kind AS kind, r.typeName AS type "
        "ORDER BY object"
    )


def _find_documents_making_movements_into_register(p: dict) -> str:
    _require(p, "target")
    return (
        "MATCH (fn:Function)-[:WRITES_MOVEMENT]->(reg:MetaObject {fullName:$target}) "
        "RETURN DISTINCT fn.owner AS document, fn.name AS routine ORDER BY document"
    )


# --- Формы ---
def _list_forms(p: dict) -> str:
    _require(p, "object")
    return (
        "MATCH (o:MetaObject {fullName:$object})-[:HAS_FORM]->(f:Form) "
        "RETURN f.name AS name, f.fullName AS fullName ORDER BY name"
    )


def _list_form_event_handlers(p: dict) -> str:
    _require(p, "object")
    return (
        "MATCH (o:MetaObject {fullName:$object})-[:HAS_FORM]->(f:Form)"
        "-[h:HAS_HANDLER]->(fn:Function) "
        "RETURN f.name AS form, h.event AS event, h.handlerName AS handler, "
        "fn.name AS routine ORDER BY form, event"
    )


# --- Подписки на события ---
def _list_event_subscriptions(p: dict) -> str:
    return (
        "MATCH (s:EventSubscription) "
        "RETURN s.name AS name, s.event AS event, s.handlerModule AS module, "
        "s.handlerProc AS handler ORDER BY name"
    )


def _list_event_subscriptions_of_object(p: dict) -> str:
    _require(p, "object")
    return (
        "MATCH (s:EventSubscription)-[:SUBSCRIBES_TO]->(o:MetaObject {fullName:$object}) "
        "RETURN s.name AS name, s.event AS event, s.handlerModule AS module, "
        "s.handlerProc AS handler ORDER BY name"
    )


def _list_event_subscription_handlers(p: dict) -> str:
    return (
        "MATCH (s:EventSubscription)-[h:HANDLES_WITH]->(fn:Function) "
        "RETURN s.name AS subscription, h.event AS event, fn.owner AS owner, "
        "fn.name AS routine ORDER BY subscription"
    )


# --- Поиск / навигация ---
def _list_objects_by_category(p: dict) -> str:
    _require(p, "category")
    return (
        "MATCH (o:MetaObject) WHERE o.objectType = $category "
        "RETURN o.fullName AS object, o.name AS name ORDER BY name"
    )


def _list_objects_by_name(p: dict) -> str:
    _require(p, "name")
    return (
        "MATCH (o:MetaObject) WHERE toLower(o.name) CONTAINS toLower($name) "
        "RETURN o.fullName AS object, o.objectType AS type ORDER BY object"
    )


def _resolve_qn(p: dict) -> str:
    _require(p, "object")
    return (
        "MATCH (o:MetaObject {fullName:$object}) "
        "RETURN o.fullName AS object, o.objectType AS type, o.name AS name, "
        "o.objectId AS id"
    )


# --- Граф вызовов BSL ---
def _list_callees_of_routine(p: dict) -> str:
    _require(p, "owner", "routine")
    return (
        "MATCH (caller:Function {owner:$owner, name:$routine})-[c:CALLS]->(callee:Function) "
        "RETURN DISTINCT callee.owner AS owner, callee.name AS routine, "
        "c.callType AS callType ORDER BY owner, routine"
    )


def _list_callers_of_routine(p: dict) -> str:
    _require(p, "owner", "routine")
    return (
        "MATCH (caller:Function)-[c:CALLS]->(callee:Function {owner:$owner, name:$routine}) "
        "RETURN DISTINCT caller.owner AS owner, caller.name AS routine, "
        "c.callType AS callType ORDER BY owner, routine"
    )


def _call_graph_subtree(p: dict) -> str:
    _require(p, "owner", "routine")
    depth = _depth(p, 2)
    return (
        f"MATCH path = (root:Function {{owner:$owner, name:$routine}})"
        f"-[:CALLS*1..{depth}]->(callee:Function) "
        "RETURN DISTINCT callee.owner AS owner, callee.name AS routine, "
        "length(path) AS depth ORDER BY depth, owner, routine"
    )


def _find_calls_between_owners(p: dict) -> str:
    _require(p, "owner", "target")
    return (
        "MATCH (a:Function {owner:$owner})-[c:CALLS]->(b:Function {owner:$target}) "
        "RETURN a.name AS from_routine, b.name AS to_routine, c.callType AS callType "
        "ORDER BY from_routine, to_routine"
    )


def _find_unused_routines(p: dict) -> str:
    return (
        "MATCH (fn:Function) WHERE NOT ()-[:CALLS]->(fn) "
        "AND NOT (:Form)-[:HAS_HANDLER]->(fn) "
        "AND NOT (:EventSubscription)-[:HANDLES_WITH]->(fn) "
        "RETURN fn.owner AS owner, fn.name AS routine, fn.functionType AS type "
        "ORDER BY owner, routine"
    )


def _list_exported_routines(p: dict) -> str:
    _require(p, "owner")
    return (
        "MATCH (o:MetaObject {fullName:$owner})-[:DECLARES]->(fn:Function) "
        "RETURN fn.name AS routine, fn.functionType AS type, fn.moduleType AS module "
        "ORDER BY routine"
    )


def _list_module_routines(p: dict) -> str:
    _require(p, "owner")
    return (
        "MATCH (fn:Function {owner:$owner}) "
        "RETURN fn.name AS routine, fn.functionType AS type, fn.moduleType AS module, "
        "fn.startLine AS startLine, fn.endLine AS endLine ORDER BY routine"
    )


def _find_routines_by_name(p: dict) -> str:
    _require(p, "routine")
    return (
        "MATCH (fn:Function) WHERE toLower(fn.name) CONTAINS toLower($routine) "
        "RETURN fn.owner AS owner, fn.name AS routine, fn.functionType AS type "
        "ORDER BY owner, routine"
    )


OPERATIONS: dict[str, Builder] = {
    "list_attributes": _list_attributes,
    "list_tabular_parts": _list_tabular_parts,
    "list_resources": _list_resources,
    "list_dimensions": _list_dimensions,
    "object_structure": _object_structure,
    "get_attribute_type": _get_attribute_type,
    "list_attributes_with_type": _list_attributes_with_type,
    "find_objects_using_object": _find_objects_using_object,
    "find_usages_of_object": _find_usages_of_object,
    "find_documents_making_movements_into_register": _find_documents_making_movements_into_register,
    "list_forms": _list_forms,
    "list_form_event_handlers": _list_form_event_handlers,
    "list_event_subscriptions": _list_event_subscriptions,
    "list_event_subscriptions_of_object": _list_event_subscriptions_of_object,
    "list_event_subscription_handlers": _list_event_subscription_handlers,
    "list_objects_by_category": _list_objects_by_category,
    "list_objects_by_name": _list_objects_by_name,
    "resolve_qn": _resolve_qn,
    "list_callees_of_routine": _list_callees_of_routine,
    "list_callers_of_routine": _list_callers_of_routine,
    "call_graph_subtree": _call_graph_subtree,
    "find_calls_between_owners": _find_calls_between_owners,
    "find_unused_routines": _find_unused_routines,
    "list_exported_routines": _list_exported_routines,
    "list_module_routines": _list_module_routines,
    "find_routines_by_name": _find_routines_by_name,
}


def build(operation: str, params: dict) -> tuple[str, dict]:
    builder = OPERATIONS.get(operation)
    if builder is None:
        raise UnknownOperationError(
            f"Unknown operation '{operation}'. Supported: {sorted(OPERATIONS)}"
        )
    cypher = builder(params or {})
    return cypher, dict(params or {})
```

- [ ] **Step 5: Запустить — проходит**

Run: `pytest tests/test_templates_registry.py -v`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add mcp-server/src/metavision_mcp/templates/
git add mcp-server/tests/test_templates_registry.py
git commit -m "feat(mcp): add template operation registry for current graph schema"
```

---

## Task 4: Клиент FalkorDB (`falkor_client.py`)

**Files:**
- Create: `mcp-server/src/metavision_mcp/falkor_client.py`
- Test: интеграционный в Task 9 (юнит здесь — только парсинг ответа)
- Test: `mcp-server/tests/test_templates_registry.py` (уже есть; добавим парсер-тест отдельно)

- [ ] **Step 1: Написать падающий тест парсинга строк**

Создать `mcp-server/tests/test_falkor_parse.py`:

```python
from metavision_mcp.falkor_client import rows_to_dicts


def test_rows_to_dicts():
    # Формат ответа FalkorDB GRAPH.QUERY: [header, rows, stats]
    raw = [
        [[1, "name"], [1, "type"]],
        [["Контрагент", "СправочникСсылка"], ["ИНН", "Строка"]],
        ["Query internal..."],
    ]
    result = rows_to_dicts(raw)
    assert result == [
        {"name": "Контрагент", "type": "СправочникСсылка"},
        {"name": "ИНН", "type": "Строка"},
    ]


def test_rows_to_dicts_empty():
    assert rows_to_dicts([[], [], ["stats"]]) == []
```

- [ ] **Step 2: Запустить — падает**

Run: `pytest tests/test_falkor_parse.py -v`
Expected: FAIL (модуль отсутствует).

- [ ] **Step 3: Реализовать `falkor_client.py`**

```python
from __future__ import annotations

import redis

from .cypher_guard import assert_read_only
from .errors import DataSourceError


def rows_to_dicts(raw: list) -> list[dict]:
    """Преобразует ответ GRAPH.QUERY [header, rows, stats] в список словарей.

    Header — список пар [type, name]; берём name (второй элемент).
    """
    if not raw or len(raw) < 2 or not raw[0]:
        return []
    header = []
    for col in raw[0]:
        header.append(col[1] if isinstance(col, (list, tuple)) and len(col) > 1 else col)
    result: list[dict] = []
    for row in raw[1]:
        item = {}
        for i, name in enumerate(header):
            item[name if isinstance(name, str) else name.decode()] = (
                row[i] if i < len(row) else None
            )
        result.append(item)
    return result


class FalkorClient:
    def __init__(self, url: str, graph: str):
        self._pool = redis.from_url(url, decode_responses=True)
        self._graph = graph

    def query(self, cypher: str, params: dict | None = None) -> list[dict]:
        assert_read_only(cypher)
        args = ["GRAPH.QUERY", self._graph]
        if params:
            prefix = " ".join(f"{k}={_lit(v)}" for k, v in params.items())
            args.append(f"CYPHER {prefix} {cypher}")
        else:
            args.append(cypher)
        args.append("--read-only")
        try:
            raw = self._pool.execute_command(*args)
        except redis.RedisError as exc:
            raise DataSourceError(f"FalkorDB query failed: {exc}") from exc
        return rows_to_dicts(raw)

    def ping(self) -> bool:
        try:
            return bool(self._pool.ping())
        except redis.RedisError as exc:
            raise DataSourceError(f"FalkorDB unavailable: {exc}") from exc


def _lit(value) -> str:
    if isinstance(value, (int, float)):
        return str(value)
    escaped = str(value).replace("\\", "\\\\").replace("'", "\\'")
    return f"'{escaped}'"
```

- [ ] **Step 4: Запустить — проходит**

Run: `pytest tests/test_falkor_parse.py -v`
Expected: PASS (2 теста).

- [ ] **Step 5: Commit**

```bash
git add mcp-server/src/metavision_mcp/falkor_client.py mcp-server/tests/test_falkor_parse.py
git commit -m "feat(mcp): add read-only FalkorDB client with result parsing"
```

---

## Task 5: Клиент PostgreSQL (`pg_client.py`)

**Files:**
- Create: `mcp-server/src/metavision_mcp/pg_client.py`
- Test: `mcp-server/tests/test_pg_client.py` (юнит — построение DSN)

- [ ] **Step 1: Написать падающий тест построения DSN**

`mcp-server/tests/test_pg_client.py`:

```python
from metavision_mcp.pg_client import jdbc_to_dsn


def test_jdbc_to_dsn():
    dsn = jdbc_to_dsn(
        "jdbc:postgresql://host.docker.internal:5432/metavision",
        user="metavision",
        password="secret",
    )
    assert dsn == (
        "host=host.docker.internal port=5432 dbname=metavision "
        "user=metavision password=secret"
    )


def test_jdbc_to_dsn_no_password():
    dsn = jdbc_to_dsn(
        "jdbc:postgresql://db:5432/mv", user="mv", password=None
    )
    assert dsn == "host=db port=5432 dbname=mv user=mv"
```

- [ ] **Step 2: Запустить — падает**

Run: `pytest tests/test_pg_client.py -v`
Expected: FAIL (модуль отсутствует).

- [ ] **Step 3: Реализовать `pg_client.py`**

```python
from __future__ import annotations

import re

import psycopg
from psycopg.rows import dict_row

from .errors import DataSourceError

_JDBC_RE = re.compile(
    r"^jdbc:postgresql://(?P<host>[^:/]+)(?::(?P<port>\d+))?/(?P<db>[^?]+)"
)


def jdbc_to_dsn(jdbc_url: str, user: str | None, password: str | None) -> str:
    m = _JDBC_RE.match(jdbc_url)
    if not m:
        raise DataSourceError(f"Unsupported JDBC URL: {jdbc_url}")
    parts = [
        f"host={m.group('host')}",
        f"port={m.group('port') or '5432'}",
        f"dbname={m.group('db')}",
    ]
    if user:
        parts.append(f"user={user}")
    if password:
        parts.append(f"password={password}")
    return " ".join(parts)


class PgClient:
    def __init__(self, jdbc_url: str, user: str | None, password: str | None):
        self._dsn = jdbc_to_dsn(jdbc_url, user, password)

    def query(self, sql: str, params: dict | None = None) -> list[dict]:
        try:
            with psycopg.connect(self._dsn, row_factory=dict_row) as conn:
                with conn.cursor() as cur:
                    cur.execute(sql, params or {})
                    return cur.fetchall()
        except psycopg.Error as exc:
            raise DataSourceError(f"PostgreSQL query failed: {exc}") from exc

    def ping(self) -> bool:
        try:
            with psycopg.connect(self._dsn) as conn:
                with conn.cursor() as cur:
                    cur.execute("SELECT 1")
                    cur.fetchone()
            return True
        except psycopg.Error as exc:
            raise DataSourceError(f"PostgreSQL unavailable: {exc}") from exc
```

- [ ] **Step 4: Запустить — проходит**

Run: `pytest tests/test_pg_client.py -v`
Expected: PASS (2 теста).

- [ ] **Step 5: Commit**

```bash
git add mcp-server/src/metavision_mcp/pg_client.py mcp-server/tests/test_pg_client.py
git commit -m "feat(mcp): add read-only PostgreSQL client and jdbc->dsn conversion"
```

---

## Task 6: Поиск по коду (`search/code_search.py`)

`find_routines_by_description` (fulltext по `function_descriptions.description`) и `get_routine_body` (тело из `metadata_functions.function_text`).

**Files:**
- Create: `mcp-server/src/metavision_mcp/search/__init__.py`
- Create: `mcp-server/src/metavision_mcp/search/code_search.py`
- Test: `mcp-server/tests/test_code_search.py`

- [ ] **Step 1: Написать падающий тест (на построение SQL, с фейковым клиентом)**

`mcp-server/tests/test_code_search.py`:

```python
from metavision_mcp.search.code_search import find_routines_by_description, get_routine_body


class FakePg:
    def __init__(self):
        self.calls = []

    def query(self, sql, params=None):
        self.calls.append((sql, params))
        return [{"function_id": 1, "function_name": "ПередЗаписью"}]


def test_find_routines_by_description_uses_fulltext():
    pg = FakePg()
    rows = find_routines_by_description(pg, "запись документа", limit=5)
    sql, params = pg.calls[0]
    assert "to_tsvector" in sql
    assert "function_descriptions" in sql
    assert params["q"] == "запись документа"
    assert params["lim"] == 5
    assert rows[0]["function_name"] == "ПередЗаписью"


def test_get_routine_body_by_id():
    pg = FakePg()
    get_routine_body(pg, routine_id=1)
    sql, params = pg.calls[0]
    assert "function_text" in sql
    assert params["fid"] == 1


def test_get_routine_body_by_name_owner():
    pg = FakePg()
    get_routine_body(pg, name="ПередЗаписью", owner="Документ.Счет")
    sql, params = pg.calls[0]
    assert "object_full_name" in sql
    assert params["name"] == "ПередЗаписью"
    assert params["owner"] == "Документ.Счет"
```

- [ ] **Step 2: Запустить — падает**

Run: `pytest tests/test_code_search.py -v`
Expected: FAIL (модуль отсутствует).

- [ ] **Step 3: Реализовать `search/__init__.py`** (пустой)

```python
```

- [ ] **Step 4: Реализовать `search/code_search.py`**

```python
from __future__ import annotations

from ..errors import InvalidParamsError

_FIND_SQL = """
    SELECT fd.function_id,
           f.function_name,
           f.function_type,
           m.object_full_name AS owner,
           m.module_type,
           fd.description,
           ts_rank(
               to_tsvector('russian', coalesce(fd.description, '')),
               plainto_tsquery('russian', %(q)s)
           ) AS rank
    FROM function_descriptions fd
    JOIN metadata_functions f ON f.id = fd.function_id
    JOIN metadata_modules m ON m.id = f.module_id
    WHERE to_tsvector('russian', coalesce(fd.description, ''))
          @@ plainto_tsquery('russian', %(q)s)
    ORDER BY rank DESC
    LIMIT %(lim)s
"""


def find_routines_by_description(pg, query: str, limit: int = 10) -> list[dict]:
    if not query or not query.strip():
        raise InvalidParamsError("query is required")
    return pg.query(_FIND_SQL, {"q": query, "lim": int(limit)})


def get_routine_body(
    pg,
    routine_id: int | None = None,
    name: str | None = None,
    owner: str | None = None,
) -> list[dict]:
    if routine_id is not None:
        sql = """
            SELECT f.id AS function_id, f.function_name, f.function_type,
                   m.object_full_name AS owner, m.module_type, m.module_name,
                   m.file_path, f.start_line, f.end_line, f.function_text
            FROM metadata_functions f
            JOIN metadata_modules m ON m.id = f.module_id
            WHERE f.id = %(fid)s
        """
        return pg.query(sql, {"fid": int(routine_id)})
    if name and owner:
        sql = """
            SELECT f.id AS function_id, f.function_name, f.function_type,
                   m.object_full_name AS owner, m.module_type, m.module_name,
                   m.file_path, f.start_line, f.end_line, f.function_text
            FROM metadata_functions f
            JOIN metadata_modules m ON m.id = f.module_id
            WHERE f.function_name = %(name)s AND m.object_full_name = %(owner)s
            ORDER BY f.id
        """
        return pg.query(sql, {"name": name, "owner": owner})
    raise InvalidParamsError("Provide routine_id, or name+owner")
```

- [ ] **Step 5: Запустить — проходит**

Run: `pytest tests/test_code_search.py -v`
Expected: PASS (3 теста).

- [ ] **Step 6: Commit**

```bash
git add mcp-server/src/metavision_mcp/search/
git add mcp-server/tests/test_code_search.py
git commit -m "feat(mcp): add fulltext code search and routine body retrieval"
```

---

## Task 7: Семантический поиск метаданных (`search/metadata_search.py`)

`search_metadata_by_description` — fulltext по `metadata_objects` (имя/полное имя/тип). Описаний/синонимов в текущей схеме нет, поэтому ищем по доступным полям объекта.

**Files:**
- Create: `mcp-server/src/metavision_mcp/search/metadata_search.py`
- Test: `mcp-server/tests/test_metadata_search.py`

- [ ] **Step 1: Написать падающий тест**

`mcp-server/tests/test_metadata_search.py`:

```python
from metavision_mcp.search.metadata_search import search_metadata_by_description


class FakePg:
    def __init__(self):
        self.calls = []

    def query(self, sql, params=None):
        self.calls.append((sql, params))
        return [{"full_name": "Справочник.Контрагенты"}]


def test_search_metadata_fulltext():
    pg = FakePg()
    rows = search_metadata_by_description(pg, "контрагенты", limit=7)
    sql, params = pg.calls[0]
    assert "to_tsvector" in sql
    assert "metadata_objects" in sql
    assert params["q"] == "контрагенты"
    assert params["lim"] == 7
    assert rows[0]["full_name"] == "Справочник.Контрагенты"


def test_search_metadata_with_category_filter():
    pg = FakePg()
    search_metadata_by_description(pg, "счет", category="Документ")
    sql, params = pg.calls[0]
    assert "object_type = %(category)s" in sql
    assert params["category"] == "Документ"
```

- [ ] **Step 2: Запустить — падает**

Run: `pytest tests/test_metadata_search.py -v`
Expected: FAIL.

- [ ] **Step 3: Реализовать `search/metadata_search.py`**

```python
from __future__ import annotations

from ..errors import InvalidParamsError

_BASE_SQL = """
    SELECT o.full_name,
           o.object_name,
           o.object_type,
           ts_rank(
               to_tsvector('russian',
                   coalesce(o.object_name, '') || ' ' ||
                   coalesce(o.full_name, '') || ' ' ||
                   coalesce(o.object_type, '')),
               plainto_tsquery('russian', %(q)s)
           ) AS rank
    FROM metadata_objects o
    WHERE to_tsvector('russian',
              coalesce(o.object_name, '') || ' ' ||
              coalesce(o.full_name, '') || ' ' ||
              coalesce(o.object_type, ''))
          @@ plainto_tsquery('russian', %(q)s)
"""


def search_metadata_by_description(
    pg, query: str, category: str | None = None, limit: int = 10
) -> list[dict]:
    if not query or not query.strip():
        raise InvalidParamsError("query is required")
    sql = _BASE_SQL
    params: dict = {"q": query, "lim": int(limit)}
    if category:
        sql += " AND o.object_type = %(category)s"
        params["category"] = category
    sql += " ORDER BY rank DESC LIMIT %(lim)s"
    return pg.query(sql, params)
```

- [ ] **Step 4: Запустить — проходит**

Run: `pytest tests/test_metadata_search.py -v`
Expected: PASS (2 теста).

- [ ] **Step 5: Commit**

```bash
git add mcp-server/src/metavision_mcp/search/metadata_search.py
git add mcp-server/tests/test_metadata_search.py
git commit -m "feat(mcp): add fulltext metadata description search"
```

---

## Task 8: MCP-инструменты и сервер (`tools.py`, `server.py`)

Связываем всё в FastMCP. Три инструмента; в Template Mode ожидают шаблонный JSON. NL-вход в фазах 0–1 не обрабатывается LLM — если пришёл `query` без `operation`, возвращаем понятную ошибку.

**Files:**
- Create: `mcp-server/src/metavision_mcp/tools.py`
- Create: `mcp-server/src/metavision_mcp/server.py`
- Test: `mcp-server/tests/test_tools_contract.py`

- [ ] **Step 1: Написать падающий тест диспетчеризации инструментов**

`mcp-server/tests/test_tools_contract.py`:

```python
import pytest

from metavision_mcp.tools import ToolHandlers
from metavision_mcp.errors import UnknownOperationError, InvalidParamsError


class FakeFalkor:
    def __init__(self):
        self.last = None

    def query(self, cypher, params=None):
        self.last = (cypher, params)
        return [{"name": "Контрагент"}]


class FakePg:
    def query(self, sql, params=None):
        return [{"function_id": 1}]


def make_handlers():
    return ToolHandlers(falkor=FakeFalkor(), pg=FakePg())


def test_search_metadata_template_op():
    h = make_handlers()
    out = h.search_metadata({"operation": "list_attributes",
                             "params": {"object": "Справочник.Контрагенты"}})
    assert out["rows"][0]["name"] == "Контрагент"
    assert "HAS_FIELD" in h.falkor.last[0]


def test_search_metadata_unknown_op():
    h = make_handlers()
    with pytest.raises(UnknownOperationError):
        h.search_metadata({"operation": "nope", "params": {}})


def test_search_metadata_nl_without_llm():
    h = make_handlers()
    with pytest.raises(InvalidParamsError):
        h.search_metadata({"query": "какие реквизиты у Контрагентов"})


def test_search_code_get_body():
    h = make_handlers()
    out = h.search_code({"operation": "get_routine_body", "params": {"routine_id": 1}})
    assert out["rows"][0]["function_id"] == 1
```

- [ ] **Step 2: Запустить — падает**

Run: `pytest tests/test_tools_contract.py -v`
Expected: FAIL.

- [ ] **Step 3: Реализовать `tools.py`**

```python
from __future__ import annotations

from .errors import InvalidParamsError
from .search.code_search import find_routines_by_description, get_routine_body
from .search.metadata_search import search_metadata_by_description
from .templates.registry import build


class ToolHandlers:
    """Чистая бизнес-логика инструментов; не зависит от транспорта MCP."""

    def __init__(self, falkor, pg):
        self.falkor = falkor
        self.pg = pg

    def search_metadata(self, args: dict) -> dict:
        operation = args.get("operation")
        if not operation:
            if args.get("query"):
                raise InvalidParamsError(
                    "Natural-language 'query' requires LLM mode (Combined/LLM), "
                    "which is not enabled. Use 'operation' + 'params' (Template Mode)."
                )
            raise InvalidParamsError("Provide 'operation' and 'params'.")
        cypher, params = build(operation, args.get("params") or {})
        rows = self.falkor.query(cypher, params)
        return {"operation": operation, "cypher": cypher, "rows": rows}

    def search_metadata_by_description(self, args: dict) -> dict:
        params = args.get("params") or {}
        query = args.get("query") or params.get("query")
        rows = search_metadata_by_description(
            self.pg,
            query,
            category=params.get("category"),
            limit=params.get("limit", 10),
        )
        return {"rows": rows}

    def search_code(self, args: dict) -> dict:
        operation = args.get("operation") or "find_routines_by_description"
        params = args.get("params") or {}
        if operation == "find_routines_by_description":
            query = args.get("query") or params.get("query")
            rows = find_routines_by_description(
                self.pg, query, limit=params.get("limit", 10)
            )
        elif operation == "get_routine_body":
            rows = get_routine_body(
                self.pg,
                routine_id=params.get("routine_id"),
                name=params.get("name"),
                owner=params.get("owner"),
            )
        else:
            raise InvalidParamsError(
                "search_code supports 'find_routines_by_description' or 'get_routine_body'."
            )
        return {"operation": operation, "rows": rows}
```

- [ ] **Step 4: Запустить — проходит**

Run: `pytest tests/test_tools_contract.py -v`
Expected: PASS (4 теста).

- [ ] **Step 5: Реализовать `server.py` (FastMCP + Streamable HTTP)**

```python
from __future__ import annotations

import json

from mcp.server.fastmcp import FastMCP

from .config import Config
from .falkor_client import FalkorClient
from .pg_client import PgClient
from .errors import McpToolError
from .tools import ToolHandlers


def build_app(config: Config) -> FastMCP:
    falkor = FalkorClient(config.falkor_url, config.falkor_graph)
    pg = PgClient(config.pg_url, config.pg_user, config.pg_password) if config.pg_url else None
    handlers = ToolHandlers(falkor=falkor, pg=pg)

    mcp = FastMCP("metavision-1c", host=config.http_host, port=config.http_port)

    @mcp.tool()
    def search_metadata(operation: str | None = None,
                        params: dict | None = None,
                        query: str | None = None) -> str:
        """Структурный поиск по графу метаданных 1С (Template Mode: operation+params)."""
        return _run(lambda: handlers.search_metadata(
            {"operation": operation, "params": params, "query": query}))

    @mcp.tool()
    def search_metadata_by_description(query: str,
                                       category: str | None = None,
                                       limit: int = 10) -> str:
        """Семантический (fulltext) поиск объектов метаданных по описанию/имени."""
        return _run(lambda: handlers.search_metadata_by_description(
            {"query": query, "params": {"category": category, "limit": limit}}))

    @mcp.tool()
    def search_code(operation: str | None = None,
                    params: dict | None = None,
                    query: str | None = None) -> str:
        """Поиск процедур/функций по описанию и получение исходного BSL-кода."""
        return _run(lambda: handlers.search_code(
            {"operation": operation, "params": params, "query": query}))

    return mcp


def _run(fn) -> str:
    try:
        return json.dumps(fn(), ensure_ascii=False, default=str)
    except McpToolError as exc:
        return json.dumps({"error": type(exc).__name__, "message": str(exc)},
                          ensure_ascii=False)


def main() -> None:
    config = Config.from_env()
    app = build_app(config)
    app.run(transport="streamable-http")


if __name__ == "__main__":
    main()
```

- [ ] **Step 6: Запустить весь набор юнит-тестов**

Run: `pytest -v`
Expected: PASS, интеграционные пропущены (`-m 'not integration'`).

- [ ] **Step 7: Commit**

```bash
git add mcp-server/src/metavision_mcp/tools.py mcp-server/src/metavision_mcp/server.py
git add mcp-server/tests/test_tools_contract.py
git commit -m "feat(mcp): wire 3 MCP tools and streamable-http server"
```

---

## Task 9: Docker и docker-compose

**Files:**
- Create: `mcp-server/Dockerfile`
- Create: `mcp-server/.env.example`
- Modify: `docker-compose.yml` (добавить сервис `mcp-server`)
- Modify: `.env.example` (добавить MCP-переменные)

- [ ] **Step 1: Создать `mcp-server/Dockerfile`**

```dockerfile
FROM python:3.12-slim
WORKDIR /app
COPY pyproject.toml ./
COPY src ./src
RUN pip install --no-cache-dir .
EXPOSE 8090
ENV MCP_HTTP_HOST=0.0.0.0 MCP_HTTP_PORT=8090
CMD ["metavision-mcp"]
```

- [ ] **Step 2: Создать `mcp-server/.env.example`**

```env
# Режимы обработки
TEMPLATE_MODE_ENABLED=true
TEMPLATE_MODE_ONLY=true
# OPENAI_API_KEY=
# OPENAI_API_BASE=
# OPENAI_MODEL=

# Источники данных
FALKORDB_URL=redis://falkordb:6379
FALKORDB_GRAPH=metavision
METAVISION_DB_URL=jdbc:postgresql://host.docker.internal:5432/metavision
METAVISION_DB_USER=metavision
METAVISION_DB_PASSWORD=

# HTTP
MCP_HTTP_HOST=0.0.0.0
MCP_HTTP_PORT=8090
# MCP_AUTH_TOKEN=

# Эмбеддинги (фаза 6, по умолчанию выключено)
ENABLE_ROUTINE_DESCRIPTION_EMBEDDING=false
ENABLE_METADATA_DESCRIPTION_EMBEDDING=false
# EMBEDDING_API_BASE=
# EMBEDDING_API_KEY=
# EMBEDDING_MODEL=
```

- [ ] **Step 3: Добавить сервис в `docker-compose.yml`**

Добавить в раздел `services:` (после `frontend`):

```yaml
  mcp-server:
    build: ./mcp-server
    environment:
      TEMPLATE_MODE_ENABLED: ${TEMPLATE_MODE_ENABLED:-true}
      TEMPLATE_MODE_ONLY: ${TEMPLATE_MODE_ONLY:-true}
      OPENAI_API_KEY: ${OPENAI_API_KEY:-}
      OPENAI_API_BASE: ${OPENAI_API_BASE:-}
      OPENAI_MODEL: ${OPENAI_MODEL:-}
      FALKORDB_URL: ${FALKORDB_URL:-redis://falkordb:6379}
      FALKORDB_GRAPH: ${FALKORDB_GRAPH:-metavision}
      METAVISION_DB_URL: ${METAVISION_DB_URL:?METAVISION_DB_URL is required}
      METAVISION_DB_USER: ${METAVISION_DB_USER:-}
      METAVISION_DB_PASSWORD: ${METAVISION_DB_PASSWORD:-}
      MCP_HTTP_HOST: 0.0.0.0
      MCP_HTTP_PORT: 8090
      MCP_AUTH_TOKEN: ${MCP_AUTH_TOKEN:-}
    ports:
      - "8090:8090"
    depends_on:
      falkordb:
        condition: service_healthy
```

- [ ] **Step 4: Дополнить корневой `.env.example`**

Добавить в конец файла `.env.example`:

```env
# MCP-сервер
TEMPLATE_MODE_ENABLED=true
TEMPLATE_MODE_ONLY=true
MCP_HTTP_PORT=8090
MCP_AUTH_TOKEN=
```

- [ ] **Step 5: Собрать образ — проверка сборки**

Run: `docker build -t metavision-mcp ./mcp-server`
Expected: образ собирается без ошибок.

- [ ] **Step 6: Commit**

```bash
git add mcp-server/Dockerfile mcp-server/.env.example docker-compose.yml .env.example
git commit -m "feat(mcp): add docker image and compose service for mcp-server"
```

---

## Task 10: Интеграционный тест против реального графа

**Files:**
- Create: `mcp-server/tests/test_integration_falkor.py`

- [ ] **Step 1: Написать интеграционный тест (маркер `integration`)**

`mcp-server/tests/test_integration_falkor.py`:

```python
import os
import pytest

from metavision_mcp.falkor_client import FalkorClient
from metavision_mcp.templates.registry import build

pytestmark = pytest.mark.integration


def _client():
    return FalkorClient(
        os.environ.get("FALKORDB_URL", "redis://localhost:6379"),
        os.environ.get("FALKORDB_GRAPH", "metavision"),
    )


def test_ping():
    assert _client().ping() is True


def test_list_objects_by_category_documents():
    cypher, params = build("list_objects_by_category", {"category": "Документ"})
    rows = _client().query(cypher, params)
    assert isinstance(rows, list)
    for row in rows:
        assert "object" in row


def test_list_attributes_shape():
    # Берём первый объект-справочник и проверяем форму ответа.
    cypher, params = build("list_objects_by_category", {"category": "Справочник"})
    objects = _client().query(cypher, params)
    if not objects:
        pytest.skip("no Справочник objects in test graph")
    obj = objects[0]["object"]
    cypher, params = build("list_attributes", {"object": obj})
    rows = _client().query(cypher, params)
    assert isinstance(rows, list)
```

- [ ] **Step 2: Запустить против поднятого FalkorDB**

Run: `docker compose up -d falkordb` затем (после загрузки графа в MetaVision)
`pytest tests/test_integration_falkor.py -m integration -v`
Expected: PASS или `skip`, если граф пуст. Не FAIL по подключению.

- [ ] **Step 3: Commit**

```bash
git add mcp-server/tests/test_integration_falkor.py
git commit -m "test(mcp): add integration tests against FalkorDB graph"
```

---

## Task 11: Документация и проверка end-to-end

**Files:**
- Create: `mcp-server/README.md`

- [ ] **Step 1: Написать `mcp-server/README.md`**

Содержимое: назначение, запуск через docker-compose, переменные окружения, примеры вызовов 3 инструментов в Template Mode (JSON `operation`+`params`), как подключить из Cursor/Claude по Streamable HTTP (`http://localhost:8090/mcp`), список поддержанных операций Фазы 1.

- [ ] **Step 2: Поднять стек и проверить MCP вручную**

Run: `docker compose up -d falkordb mcp-server`
Затем проверить инициализацию MCP (например, через MCP-инспектор или клиент Cursor): инструменты `search_metadata`, `search_metadata_by_description`, `search_code` видны; вызов `search_metadata` с `{"operation":"list_objects_by_category","params":{"category":"Документ"}}` возвращает строки.
Expected: 3 инструмента в списке, ответы без ошибок.

- [ ] **Step 3: Commit**

```bash
git add mcp-server/README.md
git commit -m "docs(mcp): add usage guide for metavision mcp server"
```

---

## Self-Review (покрытие спецификации Фазами 0+1)

- **Транспорт HTTP/SSE (раздел 3 спеки):** Task 8 (`transport="streamable-http"`), Task 9 (порт/compose). ✅
- **Режимы через env (раздел 4):** Task 1 (`Config`). LLM-режимы парсятся, но NL-вход в этих фазах отклоняется с понятной ошибкой (Task 8). ✅ (полноценный Combined — фаза 2).
- **`search_metadata` Template Mode (раздел 5.1):** Task 3 (реестр), Task 8 (диспетчеризация). Подмножество операций Фазы 1. ✅
- **`search_metadata_by_description` (раздел 5.2):** Task 7. Fulltext по доступным полям; описаний/синонимов в текущей схеме нет — отражено как ограничение, расширяется в фазах 4/6. ✅
- **`search_code` (раздел 5.3):** Task 6 (`find_routines_by_description`, `get_routine_body`). Фильтр БСП/директивы — позже (нет данных в схеме). ✅ для Фазы 1.
- **Fulltext-режим (раздел «Режимы поиска»):** Task 6/7 на `to_tsvector('russian', …)`. Hybrid — фаза 6. ✅
- **Read-only безопасность (раздел 9):** Task 2 (`cypher_guard`), Task 4 (`--read-only`), только `SELECT` в Postgres. ✅
- **Обработка ошибок (раздел 8):** Task 2 (типы ошибок), Task 8 (`_run` оборачивает в JSON `error/message`). ✅
- **Тестирование (раздел 10):** юнит — Tasks 1–8; контракт — Task 8; интеграция — Task 10. ✅

**Согласованность типов/имён:** `ToolHandlers(falkor=..., pg=...)`, `build(operation, params) -> (cypher, params)`, `FalkorClient.query(cypher, params)`, `PgClient.query(sql, params)` — единообразны во всех задачах. Параметры операций: `object`, `target`, `owner`, `routine`, `name`, `category`, `type_name`, `depth` — согласованы между Task 3 и Task 8.

**Ограничения, осознанно вынесенные за рамки Фаз 0+1:** роли/права, перечисления, HTTP-сервисы, предопределённые, журналы, элементы управления форм, GUID, NL→Cypher, эмбеддинги — это фазы 2–6 (см. раздел 7 спеки).
