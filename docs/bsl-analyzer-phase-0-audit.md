# BSL Analyzer Integration Phase 0 Audit

Date: 2026-06-11

## Goal

Prepare MetaVision for upgrading and integrating the newer `bsl-analyzer` analysis stack without breaking the existing Rust parser path.

Phase 0 is intentionally read-only for production code. It records the current baseline, version gap, integration contracts, risks, and acceptance criteria for Phase 1.

## Current Baseline

### MetaVision Rust Entry Point

Current Rust integration is a CLI process, not JNI.

- Java entry point: `src/main/java/com/lycurg/metavisionfor1c/RustAnalysisEngine.java`
- Engine switch: `src/main/java/com/lycurg/metavisionfor1c/EngineFactory.java`
- Engine enum: `src/main/java/com/lycurg/metavisionfor1c/EngineType.java`
- Rust binary: `metavision-parser`
- Rust manifest: `metavision-parser/Cargo.toml`

`RustAnalysisEngine` locates `metavision-parser`, passes `--source`, `--db`, `--analyze-code`, and optional `--object-full-name`, then consumes stdout lines for logs and progress.

The current Rust parser depends only on:

- `parser = { path = "../vendor/bsl-analyzer/crates/parser" }`
- `syntax = { path = "../vendor/bsl-analyzer/crates/syntax" }`

The current Rust parser extracts:

- procedures/functions;
- function calls;
- loops;
- query/object construction markers;
- line ranges and owner nesting.

Relevant implementation: `metavision-parser/src/bsl_analyzer.rs`.

### Existing Storage

The current schema already has tables that overlap with future analysis output:

- `metadata_functions`
- `code_elements`
- `proc_call_graph`
- `recursive_functions`
- `analysis_checkpoints`

Do not add replacement graph tables before deciding whether existing `proc_call_graph` can be extended or should be versioned into a new schema.

### Current Build Status

Baseline command:

```powershell
cargo check --manifest-path F:\пг\MetaVision\metavision-parser\Cargo.toml
```

Result:

- PASS
- 3 warnings:
  - unused `db::open`
  - unused `save_role_right`
  - unread `ModuleRecord::source_code`

This is the pre-upgrade baseline. Phase 1 must preserve a passing `cargo check` before adding new analysis behavior.

## Version Audit

### Vendored Snapshot

Path: `F:\пг\MetaVision\vendor\bsl-analyzer`

- Version: `v0.1.171`
- Commit: `a68275643b000cc60d1550923f269769035d943c`
- Cargo workspace package version: `0.1.171`

### Candidate Upstream Snapshot

Path: `F:\пг\bsl-analyzer`

- Version: `v0.2.27`
- Commit: `ced4160b6ef9b58140f1642c0b160e80f438d9b9`
- Cargo workspace package version: `0.2.27`

### Version Gap Summary

The update from `v0.1.171` to `v0.2.27` is large:

- about 817 changed files in `crates/`, `Cargo.toml`, and `Cargo.lock`;
- about 98k insertions and 65k deletions;
- major changes in `hir`, `hir-def`, `hir-ty`, `ide-db`, `ide`, `ide-diagnostics`, `dataflow`, `bsl-search`, `mcp-server`, `bsl-metadata`, and `bsl-platform`;
- `salsa` changes from `0.26` to `0.27`;
- newer workspace adds `rusqlite` at workspace level;
- newer workspace adds `elsa`;
- newer workspace adds or exposes new crates listed below.

New crates present in `v0.2.27` but absent from the current vendored snapshot:

- `bsl-config`
- `bsl-types`
- `code-chunk`
- `ide-host-core`
- `parser-error`

## Diagnostics Reality Check

The current vendored `ide-diagnostics` crate states that it implements 180 diagnostics.

Handler file count:

- current vendor `v0.1.171`: 184 handler files;
- candidate `v0.2.27`: 186 handler files.

Do not market this as "187+ rules" until the runtime diagnostic catalog is queried from the actual crate version used by MetaVision.

Recommended product wording after integration:

> Diagnostics powered by the bundled bsl-analyzer ruleset. Exact rule count is shown from the active engine version.

## Licensing Audit

`vendor/bsl-analyzer/LICENSING.md` identifies two license tiers.

Tier A: `MIT OR Apache-2.0`

- `syntax`
- `base-db`
- `vfs`, `vfs-notify`
- `project-model`
- `cfg`, `cfg-types`, `dataflow`
- `hir-def`, `hir-ty`, `hir`
- `ide-db`, `ide-assists`, `ide`
- `bsl-metadata`
- `bsl-platform`
- `bsl-search`, `symbol-info`
- `mcp-server`
- support crates

Tier B: `LGPL-3.0-or-later`

- `parser`
- `lexer`
- `sdbl-hir`
- `ide-diagnostics`
- top-level `bsl-analyzer` binary

MetaVision already statically links `parser` through `metavision-parser`, so distribution obligations for LGPL-tier crates are already relevant today. Phase 1 must not make this worse silently. Before distributing a release that embeds the Rust binary, record:

- exact vendored commit;
- corresponding license files;
- whether object files, source, or relink instructions must be shipped;
- any third-party fixture/data obligations, especially `bsl-platform/data/platform_data.json`.

## Architecture Decision

Use CLI/JSON as the first integration boundary.

Do not start Phase 1 with JNI. The current process boundary is already implemented, easier to debug, easier to sandbox, and safer if Rust analysis panics. JNI can be revisited only after the CLI integration is stable and measured.

Target flow:

```text
Java UI / Web / CLI
  -> RustAnalysisEngine
    -> metavision-parser CLI
      -> MetaVision Rust analysis facade
        -> vendored bsl-analyzer crates
          -> PostgreSQL
```

The future MCP server should reuse the same Rust analysis facade or the same persisted analysis data. It should not implement a second analysis path with different results.

## Required Contracts Before Phase 1

### CLI Contract

Current command must keep working:

```text
metavision-parser --source <path> --db <url> --analyze-code <true|false> [--object-full-name <name>]
```

Phase 1 may add subcommands later, but must preserve this compatibility path until Java is migrated.

### Output Contract

Existing Java expects stdout lines:

- `progress=<number>`
- `log=<message>`
- other lines as user-visible messages

Any JSON/JSONL output for new analysis commands must be opt-in and must not break the existing loader path.

### Storage Contract

New analysis tables should be versioned by analysis run.

Required shared fields for future tables:

- `run_id`
- `module_id`
- `source_hash`
- `engine_name`
- `engine_version`
- `ruleset_version`
- `created_at`

This applies to diagnostics, type facts, dataflow facts, and enhanced call graph facts.

### Compatibility Contract

Before replacing Java scanners, run both engines on the same corpus and generate a diff.

Do not delete or bypass existing scanners until Rust diagnostics coverage is measured.

## Recommended Phase 1 Scope

Phase 1 should be renamed from "add vendored crates" to:

> Update vendored bsl-analyzer to v0.2.27 and restore current MetaVision parser behavior.

Phase 1 tasks:

1. Copy/update `vendor/bsl-analyzer` from `F:\пг\bsl-analyzer` at commit `ced4160b6ef9b58140f1642c0b160e80f438d9b9`.
2. Preserve or regenerate `Cargo.lock` consistently.
3. Update `metavision-parser/Cargo.toml` only as needed for the existing parser path.
4. Fix breaking API changes in `metavision-parser/src/bsl_analyzer.rs`.
5. Run `cargo check --manifest-path metavision-parser/Cargo.toml`.
6. Run current Rust unit tests in `metavision-parser`.
7. Run one Java path using `--engine rust` if a database URL is available.
8. Record the exact vendored version in `vendor/bsl-analyzer/VENDORED_VERSION.md`.

Explicitly out of scope for Phase 1:

- diagnostics UI;
- dataflow storage;
- semantic search;
- MCP container;
- JNI.

## Risk Register

| Risk | Impact | Mitigation |
|---|---:|---|
| Breaking changes in `parser`/`syntax` APIs | High | Keep Phase 1 focused on restoring existing extraction behavior first. |
| Salsa `0.26 -> 0.27` upgrade changes downstream APIs | Medium | Do not add `ide-db`/HIR dependencies until parser-only baseline passes. |
| LGPL-tier crates are already linked into `metavision-parser` | High | Track exact source and license obligations before release packaging. |
| New diagnostics require full project metadata context | High | Build diagnostics as project-level analysis, not isolated file scanning. |
| Existing Java scanners contain MetaVision-specific rules | Medium | Use dual-run coverage reports before replacement. |
| MCP server duplicates CLI analysis logic | Medium | Route MCP through shared Rust facade or persisted DB results. |
| Semantic search introduces external API/privacy concerns | High | Keep search in a later phase with offline and opt-in embedding modes. |
| Huge vendor update masks MetaVision changes | Medium | Commit vendor update separately from integration changes. |

## Acceptance Criteria For Phase 0

- Current MetaVision Rust integration path is documented.
- Current and candidate bsl-analyzer versions are documented.
- Missing/new crates between snapshots are documented.
- Baseline `cargo check` result is recorded.
- License risks are documented.
- Decision to start with CLI/JSON, not JNI, is documented.
- Phase 1 scope is constrained to vendor update plus parser behavior restoration.

## Phase 0 Result

Phase 0 is complete when this document is committed or otherwise accepted as the checkpoint for Phase 1.
