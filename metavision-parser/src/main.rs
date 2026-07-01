mod bsl_analyzer;
mod db;
mod engine;
mod models;
mod xml_loader;

#[cfg(feature = "analysis")]
mod analysis_cli;
#[cfg(feature = "analysis")]
mod analysis_db;
#[cfg(feature = "analysis")]
mod analysis_workspace;
#[cfg(feature = "analysis")]
mod call_graph;
#[cfg(feature = "analysis")]
mod dataflow_analysis;
#[cfg(feature = "analysis")]
mod diagnostics;
#[cfg(feature = "analysis")]
mod hir_analysis;
#[cfg(feature = "analysis")]
mod metadata_bootstrap;
#[cfg(feature = "analysis")]
mod sarif;
#[cfg(feature = "search")]
mod semantic_search;

use anyhow::Result;
use std::env;

fn main() -> Result<()> {
    let args: Vec<String> = env::args().collect();
    if args.len() > 1 {
        match args[1].as_str() {
            #[cfg(feature = "analysis")]
            "analyze-types" => {
                let source = get_arg(&args, "--source")?;
                let db_url = get_optional_arg(&args, "--db");
                let json_only = has_flag(&args, "--json");
                return analysis_cli::run_analyze_types(&source, db_url.as_deref(), json_only);
            }
            #[cfg(feature = "analysis")]
            "analyze-dataflow" => {
                let source = get_arg(&args, "--source")?;
                let db_url = get_optional_arg(&args, "--db");
                let json_only = has_flag(&args, "--json");
                return analysis_cli::run_analyze_dataflow(&source, db_url.as_deref(), json_only);
            }
            #[cfg(feature = "analysis")]
            "analyze-diagnostics" => {
                let source = get_arg(&args, "--source")?;
                let db_url = get_optional_arg(&args, "--db");
                let json_only = has_flag(&args, "--json");
                let sarif = has_flag(&args, "--sarif");
                return analysis_cli::run_analyze_diagnostics(
                    &source,
                    db_url.as_deref(),
                    json_only,
                    sarif,
                );
            }
            #[cfg(feature = "search")]
            "index-search" => {
                let source = get_arg(&args, "--source")?;
                let index_path = get_arg(&args, "--index")?;
                let json_only = has_flag(&args, "--json");
                return analysis_cli::run_index_search(&source, &index_path, json_only);
            }
            #[cfg(feature = "search")]
            "search-query" => {
                let query = get_arg(&args, "--query")?;
                let index_path = get_arg(&args, "--index")?;
                let limit = get_optional_arg(&args, "--limit")
                    .and_then(|v| v.parse().ok())
                    .unwrap_or(20);
                let db_url = get_optional_arg(&args, "--db");
                let json_only = has_flag(&args, "--json");
                return analysis_cli::run_search_query(
                    &query,
                    &index_path,
                    limit,
                    db_url.as_deref(),
                    json_only,
                );
            }
            #[cfg(feature = "analysis")]
            "analyze-callgraph" => {
                let source = get_arg(&args, "--source")?;
                let db_url = get_optional_arg(&args, "--db");
                let json_only = has_flag(&args, "--json");
                return analysis_cli::run_analyze_callgraph(&source, db_url.as_deref(), json_only);
            }
            _ => {}
        }
    }

    let source_path = get_arg(&args, "--source")?;
    let db_url = get_arg(&args, "--db").or_else(|_| {
        env::var("METAVISION_PARSER_DB_URL")
            .map_err(|_| anyhow::anyhow!("Missing argument: --db or METAVISION_PARSER_DB_URL"))
    })?;
    let analyze_code = get_arg(&args, "--analyze-code").unwrap_or_else(|_| "true".to_string());
    let do_analyze = analyze_code.to_lowercase() != "false";
    let object_full_name = get_arg(&args, "--object-full-name").ok();

    if let Some(full_name) = object_full_name {
        engine::run_object(&source_path, &db_url, do_analyze, &full_name)?;
    } else {
        engine::run(&source_path, &db_url, do_analyze)?;
    }
    Ok(())
}

fn get_arg(args: &[String], flag: &str) -> Result<String> {
    let pos = args
        .iter()
        .position(|a| a == flag)
        .ok_or_else(|| anyhow::anyhow!("Missing argument: {}", flag))?;
    args.get(pos + 1)
        .cloned()
        .ok_or_else(|| anyhow::anyhow!("Missing value for: {}", flag))
}

fn get_optional_arg(args: &[String], flag: &str) -> Option<String> {
    get_arg(args, flag).ok()
}

fn has_flag(args: &[String], flag: &str) -> bool {
    args.iter().any(|a| a == flag)
}
