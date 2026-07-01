//! HTTP endpoints for MetaVision PostgreSQL tools (search_code, call graph).

use anyhow::Result;
use postgres::{Client, NoTls};
use serde_json::json;
use std::net::SocketAddr;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;

pub async fn serve(db_url: &str, port: u16) -> Result<()> {
    let addr = SocketAddr::from(([0, 0, 0, 0], port));
    let listener = TcpListener::bind(addr).await?;
    tracing::info!(%addr, "MetaVision MCP HTTP tools listening");

    loop {
        let (mut socket, _) = listener.accept().await?;
        let db_url = db_url.to_string();
        tokio::spawn(async move {
            if let Err(err) = handle_connection(&mut socket, &db_url).await {
                tracing::debug!(%err, "HTTP connection error");
            }
        });
    }
}

async fn handle_connection(socket: &mut tokio::net::TcpStream, db_url: &str) -> Result<()> {
    let mut buffer = vec![0u8; 8192];
    let n = socket.read(&mut buffer).await?;
    if n == 0 {
        return Ok(());
    }
    let request = String::from_utf8_lossy(&buffer[..n]);
    let first_line = request.lines().next().unwrap_or("");
    let parts: Vec<&str> = first_line.split_whitespace().collect();
    if parts.len() < 2 {
        return write_response(socket, 400, json!({"error": "bad request"})).await;
    }

    let path = parts[1];
    let body = match path {
        p if p.starts_with("/search_code") => search_code(db_url, p)?,
        p if p.starts_with("/get_call_graph") => get_call_graph(db_url)?,
        "/health" => json!({"status": "ok"}),
        _ => json!({"error": "not found"}),
    };
    let status = if body.get("error").is_some() { 404 } else { 200 };
    write_response(socket, status, body).await
}

fn search_code(db_url: &str, path: &str) -> Result<serde_json::Value> {
    let query = path
        .split('?')
        .nth(1)
        .and_then(|q| q.split('&').find_map(|pair| pair.strip_prefix("q=")))
        .unwrap_or("");
    let query = urlencoding::decode(query).unwrap_or_default();
    if query.is_empty() {
        return Ok(json!({"items": []}));
    }

    let mut client = Client::connect(db_url, NoTls)?;
    let rows = client.query(
        "SELECT file_path, code, message, severity, start_line
         FROM diagnostics_results
         WHERE message ILIKE $1 OR file_path ILIKE $1 OR code ILIKE $1
         ORDER BY id DESC LIMIT 100",
        &[&format!("%{query}%")],
    )?;

    let items: Vec<_> = rows
        .iter()
        .map(|row| {
            json!({
                "file_path": row.get::<_, String>(0),
                "code": row.get::<_, String>(1),
                "message": row.get::<_, String>(2),
                "severity": row.get::<_, String>(3),
                "start_line": row.get::<_, Option<i32>>(4),
            })
        })
        .collect();
    Ok(json!({"items": items}))
}

fn get_call_graph(db_url: &str) -> Result<serde_json::Value> {
    let mut client = Client::connect(db_url, NoTls)?;
    let nodes = client.query(
        "SELECT node_id, in_degree, out_degree, betweenness, centrality_score
         FROM call_graph_enhanced ORDER BY centrality_score DESC LIMIT 500",
        &[],
    )?;
    let edges = client.query(
        "SELECT from_id, to_id, kind, crosses_client_to_server
         FROM call_graph_enhanced_edges LIMIT 2000",
        &[],
    )?;

    Ok(json!({
        "nodes": nodes.iter().map(|r| json!({
            "node_id": r.get::<_, String>(0),
            "in_degree": r.get::<_, i32>(1),
            "out_degree": r.get::<_, i32>(2),
            "betweenness": r.get::<_, f64>(3),
            "centrality_score": r.get::<_, f64>(4),
        })).collect::<Vec<_>>(),
        "edges": edges.iter().map(|r| json!({
            "from_id": r.get::<_, String>(0),
            "to_id": r.get::<_, String>(1),
            "kind": r.get::<_, String>(2),
            "crosses_client_to_server": r.get::<_, bool>(3),
        })).collect::<Vec<_>>(),
    }))
}

async fn write_response(
    socket: &mut tokio::net::TcpStream,
    status: u16,
    body: serde_json::Value,
) -> Result<()> {
    let status_text = match status {
        200 => "OK",
        400 => "Bad Request",
        _ => "Not Found",
    };
    let payload = body.to_string();
    let response = format!(
        "HTTP/1.1 {status} {status_text}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{payload}",
        payload.len()
    );
    socket.write_all(response.as_bytes()).await?;
    Ok(())
}
