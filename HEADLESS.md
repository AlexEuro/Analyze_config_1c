# MetaVision Headless

Минимальный режим для использования MetaVision как движка анализа XML/BSL без JavaFX.

## CLI

```powershell
$env:JAVA_HOME='C:\Program Files\Zulu\zulu-17'
$env:GRADLE_USER_HOME='F:\пг\MetaVision\.gradle-home'
.\gradlew.bat --no-daemon exportAnalysis --args="--source F:\path\to\config --out F:\пг\out\analysis.json"
```

С текстами функций для RAG:

```powershell
.\gradlew.bat --no-daemon exportAnalysis --args="--source F:\path\to\config --out F:\пг\out\analysis.json --include-code"
```

Источник должен быть папкой выгрузки 1С с `Configuration.xml` и каталогами `Catalogs`, `Documents`, `CommonModules` и т.п.

## Web UI

```powershell
$env:JAVA_HOME='C:\Program Files\Zulu\zulu-17'
$env:GRADLE_USER_HOME='F:\пг\MetaVision\.gradle-home'
.\gradlew.bat --no-daemon webAnalysis --args="--port 8080"
```

Открыть: `http://localhost:8080`.

## Docker

Web UI:

```powershell
docker build -t metavision-headless .
docker run --rm -p 8080:8080 `
  -v F:\path\to\config:/config:ro `
  -v F:\пг\out:/out `
  metavision-headless
```

CLI:

```powershell
docker run --rm `
  -v F:\path\to\config:/config:ro `
  -v F:\пг\out:/out `
  metavision-headless `
  com.lycurg.metavisionfor1c.AnalysisExportCli `
  --source /config --out /out/analysis.json --include-code
```

`docker-compose.yml` содержит пример локального запуска. Замените `./sample-config` на реальную папку выгрузки или передайте volume вручную через `docker run`.

## Next.js UI

В проект добавлен отдельный интерфейс `frontend`. Он обращается к Java backend через:

- `POST /api/analyze`
- `GET /api/status`
- `GET /api/analysis`

Локальный запуск backend:

```powershell
$env:JAVA_HOME='C:\Program Files\Zulu\zulu-17'
$env:GRADLE_USER_HOME='F:\пг\MetaVision\.gradle-home'
.\gradlew.bat --no-daemon webAnalysis --args="--port 8080"
```

Локальный запуск frontend:

```powershell
cd F:\пг\MetaVision\frontend
npm install
npm run dev
```

Открыть: `http://localhost:3000`.

Docker Compose для связки Java backend + Next.js:

```powershell
docker compose -f docker-compose.next.yml up --build
```

Перед запуском замените volume `./sample-config:/config:ro` в `docker-compose.next.yml` на реальную папку выгрузки 1С.
