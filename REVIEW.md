---
phase: repository-wide-review
reviewed: 2026-05-05T09:45:00Z
depth: deep
files_reviewed: 13
files_reviewed_list:
  - Dockerfile
  - docker-compose.yml
  - build.gradle
  - src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java
  - src/main/java/com/lycurg/metavisionfor1c/DBPathHelper.java
  - src/main/java/com/lycurg/metavisionfor1c/RustAnalysisEngine.java
  - src/main/java/com/lycurg/metavisionfor1c/ConfigTreeManager.java
  - src/main/java/com/lycurg/metavisionfor1c/DependencyCodeAnalyzer.java
  - src/main/java/com/lycurg/metavisionfor1c/UpdateChecker.java
  - frontend/app/page.tsx
  - frontend/next.config.mjs
  - metavision-parser/src/main.rs
  - metavision-parser/src/db.rs
findings:
  critical: 1
  high: 4
  medium: 3
  low: 2
  total: 10
status: issues_found
---

# Code Review Report (Whole Repository)

**Reviewed:** 2026-05-05  
**Scope:** backend (Java/Gradle), frontend (Next.js/TS), docker/compose, parser (Rust)  
**Status:** issues_found

## Summary

Проверены ключевые runtime-модули и инфраструктурные файлы всего репозитория. Найдены реальные риски по безопасности, стабильности и качеству: один `critical`, четыре `high`, три `medium`, два `low`. Основные проблемы связаны с захардкоженными секретами, отсутствием аутентификации на чувствительных API, утечкой потоков в backend и немыми обработчиками ошибок.

## Critical

### CR-01: Захардкоженные production credentials в коде и инфраструктуре

**File:** `src/main/java/com/lycurg/metavisionfor1c/DBPathHelper.java:20-23`, `src/main/java/com/lycurg/metavisionfor1c/RustAnalysisEngine.java:61`, `metavision-parser/src/main.rs:16`, `docker-compose.yml:27-30`, `Dockerfile:41-44`  
**Issue:** В репозитории зафиксированы реальные логин/пароль БД (`alex/751480`) и адреса инфраструктуры. Это прямой риск компрометации БД и lateral movement при утечке кода, логов или образов.  
**Fix:** Убрать все дефолтные секреты из кода/compose/dockerfile. Передавать только через окружение/secret-store.

```text
# Пример безопасного шаблона
METAVISION_DB_URL=${METAVISION_DB_URL}
METAVISION_DB_USER=${METAVISION_DB_USER}
METAVISION_DB_PASSWORD=${METAVISION_DB_PASSWORD}
```

## High

### HI-01: Нет аутентификации на destructive API и включён CORS `*`

**File:** `src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java:56-83`, `src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java:183-261`, `src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java:2042-2044`  
**Issue:** Сервер слушает `0.0.0.0`, открывает endpoints запуска анализа/перечтения объекта (`/api/analyze`, `/api/reprocess-object`) без auth, при этом CORS разрешён для любого origin. Это даёт возможность удалённого запуска тяжёлых операций и изменения состояния из недоверенной среды.  
**Fix:** Ввести обязательную authn/authz (token/API key), ограничить bind/interface и CORS whitelist.

### HI-02: Утечка потоков из-за `newSingleThreadExecutor()` без shutdown

**File:** `src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java:179`, `src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java:221`, `src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java:1835`  
**Issue:** На каждый запуск анализа и refresh summary создаётся новый executor, но не закрывается. При длительной работе это ведёт к накоплению idle thread'ов и деградации/исчерпанию ресурсов.  
**Fix:** Использовать один shared `ExecutorService` (или `ScheduledExecutorService`) на процесс и закрывать его при shutdown.

### HI-03: Неполная атомарность очистки объекта в parser DB-layer

**File:** `metavision-parser/src/db.rs:412-471`  
**Issue:** Серия `DELETE` при `clear_object_modules` выполняется вне явной транзакции. При ошибке в середине объект остаётся в частично очищенном состоянии (несогласованные данные между таблицами).  
**Fix:** Обернуть каскад очистки в транзакцию (`BEGIN ... COMMIT/ROLLBACK`) с единым rollback на ошибке.

### HI-04: Потенциальный stored XSS в web UI через `dangerouslySetInnerHTML`

**File:** `frontend/app/page.tsx:1933`, `src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java:987-1056`  
**Issue:** В UI рендерится HTML-сниппет из backend без клиентской санитизации. Если в индексируемом тексте появится вредоносная разметка, она попадёт в DOM.  
**Fix:** Либо отдавать plain text + offsets, либо санитизировать HTML (на backend и/или frontend), разрешая только `<mark>`.

## Medium

### ME-01: Проглатывание исключений скрывает сбои и ломает диагностику

**File:** `src/main/java/com/lycurg/metavisionfor1c/DependencyCodeAnalyzer.java:366,382,542,732`, `src/main/java/com/lycurg/metavisionfor1c/ConfigTreeManager.java:535`, `src/main/java/com/lycurg/metavisionfor1c/UpdateChecker.java:430,449`  
**Issue:** Множественные `catch (...) {}` без логирования/реакции маскируют реальные ошибки и приводят к «тихой» деградации поведения.  
**Fix:** Логировать исключение с контекстом, для критичных веток — пробрасывать дальше или выставлять явный статус ошибки.

### ME-02: Возврат внутренних текстов ошибок клиенту

**File:** `src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java:257-260`, `src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java:1060`, `src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java:1255`  
**Issue:** В API-ответы напрямую попадает `e.getMessage()`. Это может раскрывать детали SQL/инфраструктуры и упрощать атаки reconnaissance.  
**Fix:** Отдавать клиенту стандартизированную ошибку/код, подробности писать только в серверный лог.

### ME-03: Нешифрованное соединение с PostgreSQL

**File:** `metavision-parser/src/db.rs:9,16`  
**Issue:** `postgres::Client::connect(..., NoTls)` отключает TLS. Для удалённого хоста это риск перехвата данных/credentials в сети.  
**Fix:** Включить TLS (`postgres-native-tls`/rustls), добавить режимы `require/verify-full` через env-конфиг.

## Low

### LO-01: Шумные `printStackTrace()` в production-коде

**File:** `src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java:372` (и ряд других классов)  
**Issue:** Неконтролируемый stack trace в stdout засоряет логи и может унести чувствительный контекст в агрегаторы.  
**Fix:** Перейти на структурированный logger с уровнями и редактированием чувствительных полей.

### LO-02: Неконсистентное управление инфраструктурными параметрами

**File:** `frontend/next.config.mjs:1-10`, `docker-compose.yml:27-31`, `Dockerfile:41-44`  
**Issue:** Параметры backend/DB размазаны между несколькими слоями (frontend rewrite, compose, Dockerfile) с разными дефолтами. Это повышает риск misconfiguration и сложность сопровождения.  
**Fix:** Централизовать конфиг через `.env.example` + единый набор env-переменных без секретов в репозитории.

---

_Reviewer: gsd-code-reviewer_  
_Depth: deep_  
