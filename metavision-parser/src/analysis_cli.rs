//! CLI handlers for semantic analysis subcommands.

use crate::analysis_workspace::load_workspace;
use crate::call_graph::analyze_call_graph;
use crate::dataflow_analysis::analyze_dataflow;
use crate::analysis_db;
use crate::diagnostics::{analyze_diagnostics, analyze_diagnostics_sarif};
use crate::hir_analysis::analyze_types;
use anyhow::Result;
use serde::Serialize;
use std::path::Path;

pub fn run_analyze_types(source: &str, db_url: Option<&str>, json_only: bool) -> Result<()> {
    let workspace = load_workspace(Path::new(source))?;
    let result = analyze_types(&workspace)?;
    if let Some(url) = db_url {
        analysis_db::store_type_info(url, &result)?;
    }
    emit_result("analyze-types", &result, json_only)
}

pub fn run_analyze_dataflow(source: &str, db_url: Option<&str>, json_only: bool) -> Result<()> {
    let workspace = load_workspace(Path::new(source))?;
    let result = analyze_dataflow(&workspace)?;
    if let Some(url) = db_url {
        analysis_db::store_dataflow_results(url, &result)?;
    }
    emit_result("analyze-dataflow", &result, json_only)
}

pub fn run_analyze_diagnostics(
    source: &str,
    db_url: Option<&str>,
    json_only: bool,
    sarif: bool,
) -> Result<()> {
    let workspace = load_workspace(Path::new(source))?;
    if sarif {
        let sarif_json = analyze_diagnostics_sarif(&workspace)?;
        if json_only {
            println!("{sarif_json}");
        } else {
            println!("log=Analysis command 'analyze-diagnostics' completed (SARIF)");
            println!("result={sarif_json}");
        }
        return Ok(());
    }
    let result = analyze_diagnostics(&workspace)?;
    if let Some(url) = db_url {
        analysis_db::store_diagnostics_results(url, &result)?;
    }
    emit_result("analyze-diagnostics", &result, json_only)
}

pub fn run_analyze_callgraph(source: &str, db_url: Option<&str>, json_only: bool) -> Result<()> {
    let workspace = load_workspace(Path::new(source))?;
    let result = analyze_call_graph(&workspace)?;
    if let Some(url) = db_url {
        analysis_db::store_call_graph_enhanced(url, &result)?;
    }
    emit_result("analyze-callgraph", &result, json_only)
}

#[cfg(feature = "search")]
pub fn run_index_search(source: &str, index_path: &str, json_only: bool) -> Result<()> {
    let indexed = crate::semantic_search::run_index_search(source, index_path)?;
    let result = serde_json::json!({ "indexed_files": indexed, "index_path": index_path });
    emit_result("index-search", &result, json_only)
}

#[cfg(feature = "search")]
pub fn run_search_query(
    query: &str,
    index_path: &str,
    limit: usize,
    db_url: Option<&str>,
    json_only: bool,
) -> Result<()> {
    let result = crate::semantic_search::run_search_query(query, index_path, limit)?;
    if let Some(url) = db_url {
        analysis_db::store_semantic_search_hits(url, &result)?;
    }
    emit_result("search-query", &result, json_only)
}

fn emit_result<T: Serialize>(command: &str, result: &T, json_only: bool) -> Result<()> {
    let json = serde_json::to_string(result)?;
    if json_only {
        println!("{json}");
    } else {
        println!("log=Analysis command '{command}' completed");
        println!("result={json}");
    }
    Ok(())
}
