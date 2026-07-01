# Projects, Extensions, and Role Graph Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add selected PRO-style capabilities without importing the JAR: registry-backed project management, 1C extension source merging, and roles/rights graph analysis.

**Architecture:** Keep the existing desktop/headless/web code intact and add new focused services behind feature flags. Project metadata lives in the current Java registry/database layer, but the Rust parser remains the source of truth for metadata/module/role extraction. Java passes a project manifest to Rust; Rust performs extension-aware scanning and role/right loading; JavaFX/UI layers only query rendered data.

**Tech Stack:** Java 17, Gradle, PostgreSQL/HikariCP via `DatabaseRegistry`, Rust parser (`metavision-parser`), quick-xml, serde/serde_json, existing JavaFX graph views, JUnit 5 and Rust unit tests.

---

## File Structure

- Modify `build.gradle`: add JUnit 5 and configure `test`.
- Modify `src/main/java/com/lycurg/metavisionfor1c/DatabaseRegistry.java`: add project/source registry tables and APIs, or delegate to a new service while keeping connection ownership here.
- Create `src/main/java/com/lycurg/metavisionfor1c/ProjectRegistryService.java`: registry-backed replacement for PRO `ProjectManager`.
- Create `src/main/java/com/lycurg/metavisionfor1c/ProjectSource.java`: immutable source descriptor for base configs and extensions.
- Create `src/main/java/com/lycurg/metavisionfor1c/ProjectRecord.java`: immutable project descriptor with ordered sources.
- Create `src/main/java/com/lycurg/metavisionfor1c/ProjectManifestWriter.java`: writes ordered project sources to a temporary JSON manifest for Rust.
- Create `src/main/java/com/lycurg/metavisionfor1c/RoleGraphService.java`: query model for role/object graph data.
- Modify `src/main/java/com/lycurg/metavisionfor1c/DependencyController.java`: wire a role graph tab only when feature flag is enabled.
- Modify or create `src/main/java/com/lycurg/metavisionfor1c/DependencyRoles.java`: make UI use `RoleGraphService` instead of direct SQL.
- Modify or create `src/main/java/com/lycurg/metavisionfor1c/RolesGraphView.java`: render role/object/right graph from service DTOs.
- Modify `src/main/java/com/lycurg/metavisionfor1c/RustAnalysisEngine.java`: pass `--project-manifest` when project mode is enabled.
- Modify `metavision-parser/Cargo.toml`: add `serde`/`serde_json` if not present.
- Create `metavision-parser/src/project_manifest.rs`: reads base and extension source definitions.
- Create `metavision-parser/src/extension_intercept.rs`: parses 1C extension intercept annotations/suffixes.
- Create `metavision-parser/src/extension_merger.rs`: merges extension module text before BSL analysis.
- Modify `metavision-parser/src/xml_loader.rs`: scan base plus extension sources and return merged modules.
- Modify `metavision-parser/src/engine.rs`: use project manifest path, keep single-source path behavior unchanged.
- Modify `metavision-parser/src/main.rs`: accept `--project-manifest`.
- Create tests under `src/test/java/com/lycurg/metavisionfor1c/`.
- Create Rust tests under `metavision-parser/src/*` using `#[cfg(test)]`.

## Feature Flags

- `METAVISION_ENABLE_PROJECTS=true`: enables project registry APIs/UI.
- `METAVISION_ENABLE_EXTENSION_MERGE=true`: enables extension-aware module loading.
- `METAVISION_ENABLE_ROLE_GRAPH=true`: enables roles tab and graph rendering.

Default behavior when flags are missing: existing app behavior remains unchanged.

---

## Task 1: Test Infrastructure

**Files:**
- Modify: `build.gradle`

- [ ] **Step 1: Add JUnit 5 dependencies**

Add inside `dependencies`:

```gradle
testImplementation 'org.junit.jupiter:junit-jupiter-api:5.10.3'
testRuntimeOnly 'org.junit.jupiter:junit-jupiter-engine:5.10.3'
```

Add after dependencies:

```gradle
tasks.named('test') {
  useJUnitPlatform()
}
```

- [ ] **Step 2: Verify tests run**

Run:

```powershell
.\gradlew.bat --no-daemon test -PskipRust
```

Expected: Gradle test task succeeds even if there are no tests yet.

- [ ] **Step 3: Commit**

```powershell
git add build.gradle
git commit -m "test: enable junit platform"
```

---

## Task 2: Project Data Contracts

**Files:**
- Create: `src/main/java/com/lycurg/metavisionfor1c/ProjectSource.java`
- Create: `src/main/java/com/lycurg/metavisionfor1c/ProjectRecord.java`
- Test: `src/test/java/com/lycurg/metavisionfor1c/ProjectRecordTest.java`

- [ ] **Step 1: Write failing tests**

```java
package com.lycurg.metavisionfor1c;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ProjectRecordTest {
    @Test
    void ordersSourcesBySortOrder() {
        ProjectSource ext = new ProjectSource(2, 10, ProjectSource.Kind.EXTENSION,
                Path.of("F:/ext"), "Ext", "patch", 20);
        ProjectSource base = new ProjectSource(1, 10, ProjectSource.Kind.BASE,
                Path.of("F:/base"), "Base", "", 10);

        ProjectRecord project = new ProjectRecord(10, "ERP Audit", "erp-audit", List.of(ext, base));

        assertEquals(List.of(base, ext), project.orderedSources());
    }

    @Test
    void rejectsProjectWithoutBaseSource() {
        ProjectSource ext = new ProjectSource(2, 10, ProjectSource.Kind.EXTENSION,
                Path.of("F:/ext"), "Ext", "patch", 10);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new ProjectRecord(10, "ERP Audit", "erp-audit", List.of(ext)));

        assertEquals("Project must contain one BASE source", error.getMessage());
    }
}
```

- [ ] **Step 2: Implement `ProjectSource`**

```java
package com.lycurg.metavisionfor1c;

import java.nio.file.Path;
import java.util.Objects;

public record ProjectSource(
        int id,
        int projectId,
        Kind kind,
        Path path,
        String name,
        String extensionType,
        int sortOrder
) {
    public enum Kind {
        BASE,
        EXTENSION
    }

    public ProjectSource {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(path, "path");
        name = name == null ? "" : name.trim();
        extensionType = extensionType == null ? "" : extensionType.trim();
    }
}
```

- [ ] **Step 3: Implement `ProjectRecord`**

```java
package com.lycurg.metavisionfor1c;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

public record ProjectRecord(
        int id,
        String name,
        String databaseSlug,
        List<ProjectSource> sources
) {
    public ProjectRecord {
        name = Objects.requireNonNull(name, "name").trim();
        databaseSlug = Objects.requireNonNull(databaseSlug, "databaseSlug").trim();
        sources = List.copyOf(Objects.requireNonNull(sources, "sources"));
        long baseCount = sources.stream().filter(s -> s.kind() == ProjectSource.Kind.BASE).count();
        if (baseCount != 1) {
            throw new IllegalArgumentException("Project must contain one BASE source");
        }
    }

    public List<ProjectSource> orderedSources() {
        return sources.stream()
                .sorted(Comparator.comparingInt(ProjectSource::sortOrder).thenComparing(ProjectSource::id))
                .toList();
    }
}
```

- [ ] **Step 4: Run tests**

```powershell
.\gradlew.bat --no-daemon test --tests com.lycurg.metavisionfor1c.ProjectRecordTest -PskipRust
```

Expected: both tests pass.

- [ ] **Step 5: Commit**

```powershell
git add src/main/java/com/lycurg/metavisionfor1c/ProjectSource.java src/main/java/com/lycurg/metavisionfor1c/ProjectRecord.java src/test/java/com/lycurg/metavisionfor1c/ProjectRecordTest.java
git commit -m "feat: add project source contracts"
```

---

## Task 3: Registry-Backed ProjectManager Replacement

**Files:**
- Create: `src/main/java/com/lycurg/metavisionfor1c/ProjectRegistryService.java`
- Modify: `src/main/java/com/lycurg/metavisionfor1c/DatabaseRegistry.java`
- Test: `src/test/java/com/lycurg/metavisionfor1c/ProjectRegistryServiceTest.java`

- [ ] **Step 1: Add registry schema**

Add these registry tables in the same initialization path that creates the database registry:

```sql
CREATE TABLE IF NOT EXISTS projects (
    id INTEGER PRIMARY KEY GENERATED BY DEFAULT AS IDENTITY,
    name TEXT NOT NULL,
    database_slug TEXT NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    last_opened_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(name, database_slug)
);

CREATE TABLE IF NOT EXISTS project_sources (
    id INTEGER PRIMARY KEY GENERATED BY DEFAULT AS IDENTITY,
    project_id INTEGER NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    source_kind TEXT NOT NULL CHECK (source_kind IN ('BASE', 'EXTENSION')),
    path TEXT NOT NULL,
    name TEXT NOT NULL,
    extension_type TEXT NOT NULL DEFAULT '',
    sort_order INTEGER NOT NULL DEFAULT 0
);
```

- [ ] **Step 2: Write service API**

```java
package com.lycurg.metavisionfor1c;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

public interface ProjectRegistryService {
    int createProject(String name, String databaseSlug, Path basePath) throws SQLException;
    ProjectRecord getProject(int id) throws SQLException;
    List<ProjectRecord> listProjects() throws SQLException;
    int addExtensionSource(int projectId, Path path, String name, String extensionType, int sortOrder) throws SQLException;
    void reorderSource(int sourceId, int sortOrder) throws SQLException;
    void deleteSource(int sourceId) throws SQLException;
    void deleteProject(int projectId) throws SQLException;
    void touchProject(int projectId) throws SQLException;
}
```

- [ ] **Step 3: Implement service using `DatabaseRegistry` connection ownership**

Create `DefaultProjectRegistryService` as a package-private class in the same file or a separate file if the implementation exceeds 250 lines. It must use registry connections from `DatabaseRegistry`, never `DriverManager` and never SQLite paths.

Key SQL:

```sql
INSERT INTO projects (name, database_slug) VALUES (?, ?) RETURNING id
```

```sql
INSERT INTO project_sources (project_id, source_kind, path, name, extension_type, sort_order)
VALUES (?, ?, ?, ?, ?, ?)
RETURNING id
```

```sql
SELECT p.id, p.name, p.database_slug,
       s.id AS source_id, s.source_kind, s.path, s.name AS source_name, s.extension_type, s.sort_order
FROM projects p
LEFT JOIN project_sources s ON s.project_id = p.id
WHERE p.id = ?
ORDER BY s.sort_order, s.id
```

- [ ] **Step 4: Add tests with an isolated temporary registry database**

Use a temp PostgreSQL database if CI has PostgreSQL. If not, mark integration tests with `@EnabledIfEnvironmentVariable(named = "METAVISION_TEST_DB_URL", matches = ".+")` and use `METAVISION_TEST_DB_URL`.

Test cases:

```java
@Test
void createsProjectWithBaseSource() throws Exception {
    ProjectRegistryService service = testService();

    int id = service.createProject("ERP Audit", "erp", Path.of("F:/configs/erp"));

    ProjectRecord project = service.getProject(id);
    assertEquals("ERP Audit", project.name());
    assertEquals("erp", project.databaseSlug());
    assertEquals(ProjectSource.Kind.BASE, project.orderedSources().get(0).kind());
}

@Test
void addsExtensionsAfterBaseBySortOrder() throws Exception {
    ProjectRegistryService service = testService();
    int id = service.createProject("ERP Audit", "erp", Path.of("F:/configs/erp"));

    service.addExtensionSource(id, Path.of("F:/configs/ext"), "Audit Ext", "patch", 20);

    ProjectRecord project = service.getProject(id);
    assertEquals(List.of(ProjectSource.Kind.BASE, ProjectSource.Kind.EXTENSION),
            project.orderedSources().stream().map(ProjectSource::kind).toList());
}
```

- [ ] **Step 5: Run verification**

```powershell
.\gradlew.bat --no-daemon compileJava test -PskipRust
```

Expected: compile passes; integration tests run only when `METAVISION_TEST_DB_URL` is set.

- [ ] **Step 6: Commit**

```powershell
git add build.gradle src/main/java/com/lycurg/metavisionfor1c/DatabaseRegistry.java src/main/java/com/lycurg/metavisionfor1c/ProjectRegistryService.java src/test/java/com/lycurg/metavisionfor1c/ProjectRegistryServiceTest.java
git commit -m "feat: add registry backed project manager"
```

---

## Task 4: Extension Intercept Parser

**Files:**
- Create: `metavision-parser/src/extension_intercept.rs`
- Modify: `metavision-parser/src/main.rs`

- [ ] **Step 1: Write tests**

```rust
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_annotation_before() {
        let source = "&Перед(\"Провести\")\nПроцедура Расш1_ПровестиПеред()\nКонецПроцедуры";

        let intercept = ExtensionIntercept::from_function(source, "Расш1_");

        assert_eq!(InterceptMode::Before, intercept.mode);
        assert_eq!("Провести", intercept.target_name);
    }

    #[test]
    fn parses_suffix_instead() {
        let source = "Процедура Расш1_ПровестиВместо()\nКонецПроцедуры";

        let intercept = ExtensionIntercept::from_function(source, "Расш1_");

        assert_eq!(InterceptMode::Instead, intercept.mode);
        assert_eq!("Провести", intercept.target_name);
    }
}
```

- [ ] **Step 2: Implement parser**

```rust
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum InterceptMode {
    Before,
    After,
    Instead,
    None,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ExtensionIntercept {
    pub mode: InterceptMode,
    pub target_name: String,
}

impl ExtensionIntercept {
    pub fn from_function(function_text: &str, extension_prefix: &str) -> Self {
        if let Some(parsed) = parse_annotation(function_text) {
            return parsed;
        }
        let Some(name) = parse_declaration_name(function_text) else {
            return Self { mode: InterceptMode::None, target_name: String::new() };
        };
        let stripped = name.strip_prefix(extension_prefix).unwrap_or(&name);
        for (suffix, mode) in [
            ("Перед", InterceptMode::Before),
            ("После", InterceptMode::After),
            ("Вместо", InterceptMode::Instead),
        ] {
            if let Some(target) = stripped.strip_suffix(suffix) {
                return Self { mode, target_name: target.to_string() };
            }
        }
        Self { mode: InterceptMode::None, target_name: stripped.to_string() }
    }
}
```

- [ ] **Step 3: Run tests and commit**

```powershell
cd metavision-parser
cargo test extension_intercept
git add metavision-parser/src/extension_intercept.rs metavision-parser/src/main.rs
git commit -m "feat: parse 1c extension intercepts in rust"
```

---

## Task 5: Rust Project Manifest and Extension Merger

**Files:**
- Create: `src/main/java/com/lycurg/metavisionfor1c/ProjectManifestWriter.java`
- Modify: `src/main/java/com/lycurg/metavisionfor1c/RustAnalysisEngine.java`
- Modify: `metavision-parser/Cargo.toml`
- Create: `metavision-parser/src/project_manifest.rs`
- Create: `metavision-parser/src/extension_merger.rs`
- Modify: `metavision-parser/src/xml_loader.rs`
- Modify: `metavision-parser/src/engine.rs`
- Modify: `metavision-parser/src/main.rs`

- [ ] **Step 1: Write merge tests**

```rust
#[test]
fn applies_before_and_after_around_target() {
    let base = "Процедура Провести()\n    Сообщить(\"base\");\nКонецПроцедуры\n";
    let ext = "&Перед(\"Провести\")\nПроцедура Расш1_ПровестиПеред()\n    Сообщить(\"before\");\nКонецПроцедуры\n\
               &После(\"Провести\")\nПроцедура Расш1_ПровестиПосле()\n    Сообщить(\"after\");\nКонецПроцедуры\n";

    let merged = merge_module_text(base, &[ext.to_string()], "Расш1_");

    assert!(merged.find("before").unwrap() < merged.find("base").unwrap());
    assert!(merged.find("base").unwrap() < merged.find("after").unwrap());
}

#[test]
fn instead_replaces_target_body() {
    let base = "Процедура Провести()\n    Сообщить(\"base\");\nКонецПроцедуры\n";
    let ext = "&Вместо(\"Провести\")\nПроцедура Расш1_ПровестиВместо()\n    Сообщить(\"instead\");\nКонецПроцедуры\n";

    let merged = merge_module_text(base, &[ext.to_string()], "Расш1_");

    assert!(!merged.contains("\"base\""));
    assert!(merged.contains("\"instead\""));
}
```

- [ ] **Step 2: Implement project manifest**

Java manifest writer output:

```json
{
  "projectId": 1,
  "databaseSlug": "erp",
  "sources": [
    {"kind": "BASE", "path": "F:/configs/erp", "name": "ERP", "extensionType": "", "sortOrder": 10},
    {"kind": "EXTENSION", "path": "F:/configs/ext", "name": "Audit Ext", "extensionType": "patch", "sortOrder": 20}
  ]
}
```

Rust structs:

```rust
#[derive(Debug, Clone, serde::Deserialize)]
pub struct ProjectManifest {
    pub project_id: i64,
    pub database_slug: String,
    pub sources: Vec<ProjectSourceManifest>,
}

#[derive(Debug, Clone, serde::Deserialize)]
pub struct ProjectSourceManifest {
    pub kind: SourceKind,
    pub path: String,
    pub name: String,
    #[serde(default)]
    pub extension_type: String,
    pub sort_order: i32,
}

#[derive(Debug, Clone, serde::Deserialize, PartialEq, Eq)]
#[serde(rename_all = "UPPERCASE")]
pub enum SourceKind {
    Base,
    Extension,
}
```

- [ ] **Step 3: Implement Rust merge API**

```rust
pub fn merge_module_text(base_text: &str, extension_texts: &[String], extension_prefix: &str) -> String;
pub fn extension_module_candidates(base_module_path: &std::path::Path, manifest: &ProjectManifest) -> Vec<std::path::PathBuf>;
```

Implementation rules:

- Parse procedures/functions with a balanced block scanner, not naive `find("КонецПроцедуры")`.
- Preserve base module text when no matching extension exists.
- `Before`: insert extension body at start of target function body.
- `After`: insert extension body before target function end marker.
- `Instead`: replace target function body with extension body.
- Keep `PartialModule.file_path` as a stable synthetic path: `<base path>#merged`.
- Store merged source in `PartialModule.source_code`, so existing `bsl_analyzer` remains unchanged.

- [ ] **Step 4: Connect Rust parser CLI**

`main.rs` accepts:

```text
--project-manifest <path>
```

Behavior:

- If `--project-manifest` is present, Rust reads the manifest and uses the BASE source as `source_path`.
- If absent, current `--source` behavior is unchanged.
- Extension merge is active only when manifest contains extension sources and Java passed the manifest because `METAVISION_ENABLE_EXTENSION_MERGE=true`.

- [ ] **Step 5: Connect Java to Rust**

Modify `RustAnalysisEngine.runParser` to accept optional `projectManifestPath`. Add:

```java
if (projectManifestPath != null && !projectManifestPath.isBlank()) {
    command.add("--project-manifest");
    command.add(projectManifestPath);
}
```

- [ ] **Step 6: Run tests**

```powershell
cd metavision-parser
cargo test
```

Expected: merge ordering and replacement tests pass.

- [ ] **Step 7: Commit**

```powershell
git add src/main/java/com/lycurg/metavisionfor1c/ProjectManifestWriter.java src/main/java/com/lycurg/metavisionfor1c/RustAnalysisEngine.java metavision-parser/Cargo.toml metavision-parser/src/project_manifest.rs metavision-parser/src/extension_merger.rs metavision-parser/src/xml_loader.rs metavision-parser/src/engine.rs metavision-parser/src/main.rs
git commit -m "feat: add rust project manifest and extension merge"
```

---

## Task 6: Rust Roles/Rights Across Project Sources

**Files:**
- Modify: `metavision-parser/src/xml_loader.rs`
- Modify: `metavision-parser/src/models.rs`
- Modify: `metavision-parser/src/db.rs`
- Modify: `metavision-parser/src/engine.rs`

- [ ] **Step 1: Extend Rust role models with source metadata**

```rust
pub struct RoleRecord {
    pub name: String,
    pub synonym: Option<String>,
    pub comment: Option<String>,
    pub source_name: String,
    pub source_kind: String,
    pub rights: Vec<RoleRightRecord>,
}
```

- [ ] **Step 2: Add Rust XML parsing test**

```rust
#[test]
fn parses_role_right_with_source() {
    let xml = r#"
    <Role>
      <name>Manager</name>
      <Rights>
        <Right>
          <object>Catalogs.Номенклатура</object>
          <right>Read</right>
          <value>true</value>
        </Right>
      </Rights>
    </Role>
    "#;

    let role = parse_role_xml(xml.as_bytes(), "base", "BASE").unwrap();

    assert_eq!("Manager", role.name);
    assert_eq!("base", role.source_name);
    assert_eq!("Read", role.rights[0].right_name);
    assert!(role.rights[0].value);
}
```

- [ ] **Step 3: Load roles from all project sources in Rust**

Database tables remain in active analysis DB, but Rust writes them:

```sql
CREATE TABLE IF NOT EXISTS metadata_roles (
    id BIGSERIAL PRIMARY KEY,
    role_name TEXT NOT NULL,
    source_name TEXT NOT NULL,
    UNIQUE(role_name, source_name)
);

CREATE TABLE IF NOT EXISTS metadata_role_grants (
    id BIGSERIAL PRIMARY KEY,
    role_id BIGINT NOT NULL REFERENCES metadata_roles(id) ON DELETE CASCADE,
    object_full_name TEXT NOT NULL,
    right_name TEXT NOT NULL,
    allowed BOOLEAN NOT NULL,
    source_name TEXT NOT NULL,
    UNIQUE(role_id, object_full_name, right_name, source_name)
);
```

Rust loading behavior:

- Single-source mode: `extract_roles(source_path)` works exactly as it does now.
- Project mode: `extract_project_roles(manifest)` loads BASE roles first, then extension roles by `sort_order`.
- Store `source_name`/`source_kind` for every role and right.
- If an extension redefines a role/right, do not delete base grants; write both rows with source metadata so the UI can show override provenance.

- [ ] **Step 4: Run Rust tests**

```powershell
cd metavision-parser
cargo test role
```

Expected: XML parsing tests pass.

- [ ] **Step 5: Commit**

```powershell
git add metavision-parser/src/xml_loader.rs metavision-parser/src/models.rs metavision-parser/src/db.rs metavision-parser/src/engine.rs
git commit -m "feat: load role rights from project sources in rust"
```

---

## Task 7: Role Graph Query Service

**Files:**
- Create: `src/main/java/com/lycurg/metavisionfor1c/RoleGraphService.java`
- Test: `src/test/java/com/lycurg/metavisionfor1c/RoleGraphServiceTest.java`

- [ ] **Step 1: Define graph DTOs**

```java
public record RoleGraphNode(String id, String label, String type) {}
public record RoleGraphEdge(String fromId, String toId, String rightName, boolean allowed) {}
public record RoleGraphData(List<RoleGraphNode> nodes, List<RoleGraphEdge> edges) {}
```

- [ ] **Step 2: Implement query API**

```java
public class RoleGraphService {
    public RoleGraphData graphForRoles(String databaseSlug, Set<String> roleNames, Set<String> objectNames) throws SQLException;
    public List<String> listRoles(String databaseSlug) throws SQLException;
    public List<String> listObjectsWithRights(String databaseSlug) throws SQLException;
}
```

Core query:

```sql
SELECT r.role_name, g.object_full_name, g.right_name, g.allowed
FROM metadata_roles r
JOIN metadata_role_grants g ON g.role_id = r.id
WHERE (? = true OR r.role_name = ANY (?))
  AND (? = true OR g.object_full_name = ANY (?))
ORDER BY r.role_name, g.object_full_name, g.right_name
```

- [ ] **Step 3: Add tests for deterministic graph output**

```java
@Test
void collapsesDuplicateRightsIntoOneEdgePerRight() {
    RoleGraphData data = serviceFromRows(List.of(
            row("Manager", "Catalogs.Номенклатура", "Чтение", true),
            row("Manager", "Catalogs.Номенклатура", "Чтение", true)
    )).graphForRoles("test", Set.of("Manager"), Set.of("Catalogs.Номенклатура"));

    assertEquals(2, data.nodes().size());
    assertEquals(1, data.edges().size());
}
```

- [ ] **Step 4: Commit**

```powershell
git add src/main/java/com/lycurg/metavisionfor1c/RoleGraphService.java src/test/java/com/lycurg/metavisionfor1c/RoleGraphServiceTest.java
git commit -m "feat: add role graph query service"
```

---

## Task 8: JavaFX Role Graph UI Integration

**Files:**
- Modify: `src/main/java/com/lycurg/metavisionfor1c/DependencyController.java`
- Modify/Create: `src/main/java/com/lycurg/metavisionfor1c/DependencyRoles.java`
- Modify/Create: `src/main/java/com/lycurg/metavisionfor1c/RolesGraphView.java`

- [ ] **Step 1: Guard UI with feature flag**

In the tab creation path:

```java
private static boolean roleGraphEnabled() {
    return Boolean.parseBoolean(System.getenv().getOrDefault("METAVISION_ENABLE_ROLE_GRAPH", "false"));
}
```

Only add the role graph tab when `roleGraphEnabled()` returns `true`.

- [ ] **Step 2: Make `DependencyRoles` service-backed**

Constructor should accept:

```java
public DependencyRoles(DependencyController mainController, RoleGraphService roleGraphService) {
    this.mainController = mainController;
    this.roleGraphService = roleGraphService;
}
```

When roles or objects are selected:

```java
RoleGraphData data = roleGraphService.graphForRoles(databaseSlug, selectedRoleNames, selectedObjectNames);
rolesGraphView.render(data);
```

- [ ] **Step 3: Render graph data**

`RolesGraphView` should expose one public render method:

```java
public void render(RoleGraphData data) {
    clearAll();
    for (RoleGraphNode node : data.nodes()) {
        addNode(node);
    }
    for (RoleGraphEdge edge : data.edges()) {
        addEdge(edge);
    }
}
```

Use deterministic colors:

- allowed read/view: green band
- allowed change/delete/posting: amber band
- forbidden: red band
- other allowed: blue band

- [ ] **Step 4: Manual desktop verification**

Run:

```powershell
$env:METAVISION_ENABLE_ROLE_GRAPH='true'
.\gradlew.bat --no-daemon run -PskipRust
```

Expected: app starts; role graph tab appears; disabling the env var removes the tab.

- [ ] **Step 5: Commit**

```powershell
git add src/main/java/com/lycurg/metavisionfor1c/DependencyController.java src/main/java/com/lycurg/metavisionfor1c/DependencyRoles.java src/main/java/com/lycurg/metavisionfor1c/RolesGraphView.java
git commit -m "feat: add feature flagged role graph ui"
```

---

## Task 9: End-to-End Project Source Pipeline

**Files:**
- Modify: `src/main/java/com/lycurg/metavisionfor1c/UnifiedDataLoader.java`
- Modify: `src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java`
- Modify: `src/main/java/com/lycurg/metavisionfor1c/AnalysisExportCli.java`
- Docs: `HEADLESS.md`

- [ ] **Step 1: Add project-aware analysis option**

CLI accepts:

```text
--project-id <id>
```

When present:

```java
ProjectRecord project = projectRegistryService.getProject(projectId);
Path basePath = project.orderedSources().stream()
        .filter(s -> s.kind() == ProjectSource.Kind.BASE)
        .findFirst()
        .orElseThrow()
        .path();
```

- [ ] **Step 2: Trigger Rust project manifest mode**

When `--project-id` is present and projects are enabled:

```java
ProjectRecord project = projectRegistryService.getProject(projectId);
Path manifest = projectManifestWriter.writeTempManifest(project);
RustAnalysisEngine.runParser(basePath.toString(), null, parserDbUrl, true, messages, progress, manifest.toString());
```

Rust handles extension-aware module text and role/right extraction. Java must not duplicate parsing.

- [ ] **Step 3: Add web endpoint for selecting project**

Add read-only endpoint:

```text
GET /api/projects
```

Response:

```json
{
  "projects": [
    {
      "id": 1,
      "name": "ERP Audit",
      "databaseSlug": "erp",
      "sources": [
        {"kind": "BASE", "path": "F:/configs/erp", "name": "ERP"},
        {"kind": "EXTENSION", "path": "F:/configs/ext", "name": "Audit Ext"}
      ]
    }
  ]
}
```

- [ ] **Step 4: Document flags and CLI**

Add to `HEADLESS.md`:

```markdown
## Project Mode

Set:

```powershell
$env:METAVISION_ENABLE_PROJECTS='true'
$env:METAVISION_ENABLE_EXTENSION_MERGE='true'
$env:METAVISION_ENABLE_ROLE_GRAPH='true'
```

Run:

```powershell
.\gradlew.bat --no-daemon exportAnalysis --args="--project-id 1 --out F:\пг\out\analysis.json"
```
```

- [ ] **Step 5: Verification**

```powershell
.\gradlew.bat --no-daemon compileJava test -PskipRust
```

Expected: compile and tests pass.

- [ ] **Step 6: Commit**

```powershell
git add src/main/java/com/lycurg/metavisionfor1c/UnifiedDataLoader.java src/main/java/com/lycurg/metavisionfor1c/AnalysisWebServer.java src/main/java/com/lycurg/metavisionfor1c/AnalysisExportCli.java HEADLESS.md
git commit -m "feat: wire project sources into analysis pipeline"
```

---

## Task 10: Final Verification and Risk Checks

**Files:**
- No new files unless verification exposes a defect.

- [ ] **Step 1: Compile Java**

```powershell
.\gradlew.bat --no-daemon compileJava -PskipRust
```

Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 2: Run tests**

```powershell
.\gradlew.bat --no-daemon test -PskipRust
```

Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 3: Verify defaults preserve existing behavior**

Run without feature flags:

```powershell
.\gradlew.bat --no-daemon exportAnalysis --args="--source F:\path\to\config --out F:\пг\out\analysis.json" -PskipRust
```

Expected: no project registry, extension merge, or role graph path is required.

- [ ] **Step 4: Verify feature flags**

Run with flags:

```powershell
$env:METAVISION_ENABLE_PROJECTS='true'
$env:METAVISION_ENABLE_EXTENSION_MERGE='true'
$env:METAVISION_ENABLE_ROLE_GRAPH='true'
.\gradlew.bat --no-daemon compileJava -PskipRust
```

Expected: compile succeeds and feature-flagged paths are available.

- [ ] **Step 5: Final commit**

```powershell
git status --short
git commit -m "feat: add project extension and role graph workflow"
```

Only commit if all previous task commits were intentionally squashed or this task fixed final defects.

---

## Self-Review

- Spec coverage: includes registry-backed ProjectManager, extension merge service, roles/rights loading, role graph query/rendering, feature flags, CLI/web pipeline, and verification.
- Risk control: defaults preserve current behavior; no JAR is added as a dependency; no SQLite-only project manager is introduced.
- Highest-risk items: extension function boundary parsing, role XML variants across 1C versions, and UI graph performance on large configurations. These require real fixture coverage before enabling by default.
