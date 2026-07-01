//! Persist semantic analysis results into PostgreSQL.

use crate::call_graph::CallGraphAnalysisResult;
use crate::dataflow_analysis::DataflowAnalysisResult;
use crate::diagnostics::DiagnosticsAnalysisResult;
use crate::hir_analysis::TypesAnalysisResult;
use anyhow::Result;
use postgres::{Client, NoTls};

fn open_client(db_url: &str) -> Result<Client> {
    crate::db::open(db_url)?;
    Ok(Client::connect(db_url, NoTls)?)
}

pub fn store_type_info(db_url: &str, result: &TypesAnalysisResult) -> Result<()> {
    let mut client = open_client(db_url)?;
    let mut tx = client.transaction()?;
    tx.execute("DELETE FROM type_info", &[])?;
    for row in &result.types {
        tx.execute(
            "INSERT INTO type_info (file_path, owner_name, symbol_kind, symbol_id, type_name, narrowed)
             VALUES ($1, $2, $3, $4, $5, $6)",
            &[
                &row.file_path,
                &row.owner_name,
                &row.symbol_kind,
                &(row.symbol_id as i32),
                &row.type_name,
                &row.narrowed,
            ],
        )?;
    }
    tx.commit()?;
    Ok(())
}

pub fn store_diagnostics_results(db_url: &str, result: &DiagnosticsAnalysisResult) -> Result<()> {
    let mut client = open_client(db_url)?;
    let mut tx = client.transaction()?;
    tx.execute("DELETE FROM diagnostics_results", &[])?;
    for row in &result.diagnostics {
        tx.execute(
            "INSERT INTO diagnostics_results
             (file_path, code, message, severity, start_line, start_col, end_line, end_col)
             VALUES ($1, $2, $3, $4, $5, $6, $7, $8)",
            &[
                &row.file_path,
                &row.code,
                &row.message,
                &row.severity,
                &(row.start_line as i32),
                &(row.start_col as i32),
                &(row.end_line as i32),
                &(row.end_col as i32),
            ],
        )?;
    }
    tx.commit()?;
    Ok(())
}

pub fn store_dataflow_results(db_url: &str, result: &DataflowAnalysisResult) -> Result<()> {
    let mut client = open_client(db_url)?;
    let mut tx = client.transaction()?;
    tx.execute("DELETE FROM dataflow_results", &[])?;
    for row in &result.records {
        tx.execute(
            "INSERT INTO dataflow_results (file_path, method_name, analysis_kind, block_count, detail)
             VALUES ($1, $2, $3, $4, $5)",
            &[
                &row.file_path,
                &row.method_name,
                &row.analysis_kind,
                &(row.block_count as i32),
                &row.detail,
            ],
        )?;
    }
    tx.commit()?;
    Ok(())
}

pub fn store_call_graph_enhanced(db_url: &str, result: &CallGraphAnalysisResult) -> Result<()> {
    let mut client = open_client(db_url)?;
    let mut tx = client.transaction()?;
    tx.execute("DELETE FROM call_graph_enhanced_edges", &[])?;
    tx.execute("DELETE FROM call_graph_enhanced", &[])?;
    for node in &result.nodes {
        tx.execute(
            "INSERT INTO call_graph_enhanced (node_id, in_degree, out_degree, betweenness, centrality_score)
             VALUES ($1, $2, $3, $4, $5)
             ON CONFLICT (node_id) DO UPDATE SET
               in_degree = excluded.in_degree,
               out_degree = excluded.out_degree,
               betweenness = excluded.betweenness,
               centrality_score = excluded.centrality_score",
            &[
                &node.node_id,
                &(node.in_degree as i32),
                &(node.out_degree as i32),
                &node.betweenness,
                &node.centrality_score,
            ],
        )?;
    }
    for edge in &result.edges {
        tx.execute(
            "INSERT INTO call_graph_enhanced_edges (from_id, to_id, kind, crosses_client_to_server)
             VALUES ($1, $2, $3, $4)",
            &[
                &edge.from_id,
                &edge.to_id,
                &edge.kind,
                &edge.crosses_client_to_server,
            ],
        )?;
    }
    tx.execute("DELETE FROM call_graph_events", &[])?;
    for event in &result.events {
        tx.execute(
            "INSERT INTO call_graph_events (file_path, event_kind, handler_name, target_name, detail)
             VALUES ($1, $2, $3, $4, $5)",
            &[
                &event.file_path,
                &event.event_kind,
                &event.handler_name,
                &event.target_name,
                &event.detail,
            ],
        )?;
    }
    tx.commit()?;
    Ok(())
}

#[cfg(feature = "search")]
pub fn store_semantic_search_hits(
    db_url: &str,
    result: &crate::semantic_search::SearchAnalysisResult,
) -> Result<()> {
    let mut client = open_client(db_url)?;
    let mut tx = client.transaction()?;
    tx.execute("DELETE FROM semantic_search_index WHERE content_hash LIKE 'query:%'", &[])?;
    for hit in &result.hits {
        let hash = format!("query:{}:{}", result.query, hit.file_path);
        tx.execute(
            "INSERT INTO semantic_search_index (file_path, symbol_name, chunk_text, content_hash)
             VALUES ($1, $2, $3, $4)
             ON CONFLICT (file_path, content_hash) DO UPDATE SET chunk_text = excluded.chunk_text",
            &[&hit.file_path, &hit.symbol_name, &hit.text, &hash],
        )?;
    }
    tx.commit()?;
    Ok(())
}
