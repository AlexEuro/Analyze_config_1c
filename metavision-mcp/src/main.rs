mod metavision_tools;
mod pg_http;

use anyhow::Result;
use std::env;
use std::io::IsTerminal;
use std::path::PathBuf;
use tracing_subscriber::EnvFilter;

#[tokio::main]
async fn main() -> Result<()> {
    tracing_subscriber::fmt()
        .with_env_filter(EnvFilter::from_default_env().add_directive("info".parse()?))
        .init();

    let http_port: u16 = env::var("METAVISION_MCP_HTTP_PORT")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(8090);

    let pg_url = env::var("METAVISION_PARSER_DB_URL").ok();
    let http_only = env::var("METAVISION_MCP_HTTP_ONLY")
        .map(|v| v == "1" || v.eq_ignore_ascii_case("true"))
        .unwrap_or(false)
        || !std::io::stdin().is_terminal();

    if let Some(url) = pg_url.clone() {
        let port = http_port;
        tokio::spawn(async move {
            if let Err(err) = pg_http::serve(&url, port).await {
                tracing::error!(%err, "MetaVision HTTP tools stopped");
            }
        });
    } else if http_only {
        tracing::warn!("METAVISION_PARSER_DB_URL not set — HTTP MetaVision tools disabled");
    }

    let source_dir = resolve_source_dir()?;
    if let Some(source_dir) = source_dir {
        if http_only {
            tracing::info!(
                path = %source_dir.display(),
                "HTTP-only mode: stdio MCP disabled (use METAVISION_MCP_HTTP_ONLY=0 on a TTY for full MCP)"
            );
            tokio::signal::ctrl_c().await?;
            return Ok(());
        }
        tracing::info!(path = %source_dir.display(), "Starting bsl-analyzer MCP workspace server");
        let state = mcp_server::SharedState::workspace(source_dir);
        let server = mcp_server::McpServer::new(mcp_server::McpProfile::Workspace, state);
        mcp_server::serve_stdio(server).await?;
    } else {
        tracing::warn!("METAVISION_SOURCE_DIR not set — only HTTP MetaVision tools are available");
        tokio::signal::ctrl_c().await?;
    }
    Ok(())
}

fn resolve_source_dir() -> Result<Option<PathBuf>> {
    if let Ok(path) = env::var("METAVISION_SOURCE_DIR") {
        if !path.is_blank() {
            return Ok(Some(PathBuf::from(path)));
        }
    }
    if let Ok(projects) = env::var("METAVISION_PROJECTS_DIR") {
        let root = PathBuf::from(projects);
        if root.is_dir() {
            if let Ok(entries) = std::fs::read_dir(&root) {
                for entry in entries.flatten() {
                    if entry.path().is_dir() {
                        return Ok(Some(entry.path()));
                    }
                }
            }
        }
    }
    Ok(None)
}

trait BlankExt {
    fn is_blank(&self) -> bool;
}

impl BlankExt for str {
    fn is_blank(&self) -> bool {
        self.trim().is_empty()
    }
}
