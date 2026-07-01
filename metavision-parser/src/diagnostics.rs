//! ide-diagnostics integration (190 rules) with extension/weaving merge.

use crate::analysis_workspace::{relative_path, LoadedWorkspace};
use crate::sarif::diagnostics_to_sarif;
use anyhow::Result;
use base_db::SourceDatabase;
use ide::{
    apply_extension_merge, compute_diagnostics, DiagnosticsConfig, DiagnosticsContext,
};
use ide_db::{configuration_path_for_file, RootDatabaseImpl, SalsaProvider};
use serde::Serialize;
use std::sync::Arc;

#[derive(Debug, Serialize)]
pub struct DiagnosticRecord {
    pub file_path: String,
    pub code: String,
    pub message: String,
    pub severity: String,
    pub start_line: u32,
    pub start_col: u32,
    pub end_line: u32,
    pub end_col: u32,
}

#[derive(Debug, Serialize)]
pub struct DiagnosticsAnalysisResult {
    pub files_analyzed: usize,
    pub total_diagnostics: usize,
    pub rules_triggered: usize,
    pub extension_roots: usize,
    pub diagnostics: Vec<DiagnosticRecord>,
}

fn offset_to_line_col(source: &str, offset: u32) -> (u32, u32) {
    let mut line = 1u32;
    let mut col = 0u32;
    for (idx, ch) in source.char_indices() {
        if idx as u32 >= offset {
            break;
        }
        if ch == '\n' {
            line += 1;
            col = 0;
        } else {
            col += 1;
        }
    }
    (line, col)
}

fn record_diagnostic(
    workspace: &LoadedWorkspace,
    path: &std::path::Path,
    source: &str,
    diag: &ide::Diagnostic,
    out: &mut Vec<DiagnosticRecord>,
    rules: &mut std::collections::HashSet<String>,
) {
    rules.insert(format!("{}", diag.code));
    let start = diag.range.start().into();
    let end = diag.range.end().into();
    let (start_line, start_col) = offset_to_line_col(source, start);
    let (end_line, end_col) = offset_to_line_col(source, end);
    out.push(DiagnosticRecord {
        file_path: relative_path(workspace, path),
        code: format!("{}", diag.code),
        message: diag.message.clone(),
        severity: format!("{:?}", diag.severity),
        start_line,
        start_col,
        end_line,
        end_col,
    });
}

pub fn analyze_diagnostics(workspace: &LoadedWorkspace) -> Result<DiagnosticsAnalysisResult> {
    let db: &RootDatabaseImpl = &workspace.db;
    let config = Arc::new(DiagnosticsConfig::default());
    let file_set = workspace.file_set();
    let config_path_input = workspace.config_path_input();
    let mut diagnostics = Vec::new();
    let mut rules = std::collections::HashSet::new();

    for (file_id, path) in &workspace.bsl_files {
        let source = db.file_text(*file_id).to_string();
        let per_file_config = configuration_path_for_file(db, *file_id);
        let provider = SalsaProvider::with_file_set(db, per_file_config, Some(file_set));
        let ctx = DiagnosticsContext::new(&config, *file_id, &provider);
        let standalone = compute_diagnostics(&ctx);
        let file_diags = apply_extension_merge(
            db,
            *file_id,
            &config,
            config_path_input,
            Some(file_set),
            standalone,
        );

        for diag in file_diags {
            record_diagnostic(workspace, path, &source, &diag, &mut diagnostics, &mut rules);
        }
    }

    let total = diagnostics.len();
    Ok(DiagnosticsAnalysisResult {
        files_analyzed: workspace.bsl_files.len(),
        total_diagnostics: total,
        rules_triggered: rules.len(),
        extension_roots: workspace.extension_roots.len(),
        diagnostics,
    })
}

pub fn analyze_diagnostics_sarif(workspace: &LoadedWorkspace) -> Result<String> {
    let result = analyze_diagnostics(workspace)?;
    Ok(diagnostics_to_sarif(&result))
}
