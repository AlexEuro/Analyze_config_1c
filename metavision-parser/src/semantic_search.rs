//! bsl-search integration: FTS index + optional semantic (Ollama) + fuse_smart.

use anyhow::{Context, Result};
use bsl_search::{fuse_smart, EmbedderConfig, SearchConfig, SearchEngine};
use serde::Serialize;
use std::path::{Path, PathBuf};

#[derive(Debug, Serialize)]
pub struct SearchHitRecord {
    pub file_path: String,
    pub symbol_name: String,
    pub kind: String,
    pub text: String,
    pub score: f32,
    pub modality: String,
}

#[derive(Debug, Serialize)]
pub struct SearchAnalysisResult {
    pub query: String,
    pub hit_count: usize,
    pub semantic_enabled: bool,
    pub hits: Vec<SearchHitRecord>,
}

pub fn run_index_search(source: &str, index_path: &str) -> Result<usize> {
    let source_path = Path::new(source);
    let index = PathBuf::from(index_path);
    if let Some(parent) = index.parent() {
        std::fs::create_dir_all(parent)?;
    }

    let mut fts_engine =
        SearchEngine::fts_only(&index).context("failed to open FTS search index")?;
    let indexed = fts_engine.index_directory_fts(source_path)?;

    if embedder_available() {
        let config = SearchConfig {
            embedder: embedder_config_from_env(),
            ..Default::default()
        };
        if let Ok(mut engine) = SearchEngine::new(&index, config) {
            let _ = engine.index_directory(source_path, None);
        }
    }

    Ok(indexed)
}

pub fn run_search_query(query: &str, index_path: &str, limit: usize) -> Result<SearchAnalysisResult> {
    let index = Path::new(index_path);
    let semantic_enabled = embedder_available();

    let hits = if semantic_enabled {
        let config = SearchConfig {
            embedder: embedder_config_from_env(),
            ..Default::default()
        };
        match SearchEngine::new(index, config) {
            Ok(engine) => hybrid_search(&engine, query, limit)?,
            Err(_) => fts_search(index, query, limit)?,
        }
    } else {
        fts_search(index, query, limit)?
    };

    Ok(SearchAnalysisResult {
        query: query.to_owned(),
        hit_count: hits.len(),
        semantic_enabled,
        hits,
    })
}

fn hybrid_search(engine: &SearchEngine, query: &str, limit: usize) -> Result<Vec<SearchHitRecord>> {
    let lexical = engine
        .text_search(query, limit * 3, Some("code"))
        .unwrap_or_default();
    let semantic = engine.search(query, limit * 3, Some("code")).unwrap_or_default();
    let fused = fuse_smart(&lexical, &semantic, query, limit);
    Ok(fused
        .into_iter()
        .map(|f| SearchHitRecord {
            file_path: f.hit.file_path,
            symbol_name: f.hit.symbol_name,
            kind: f.hit.kind,
            text: f.hit.text,
            score: f.hit.score,
            modality: format!("{:?}", f.modality),
        })
        .collect())
}

fn fts_search(index: &Path, query: &str, limit: usize) -> Result<Vec<SearchHitRecord>> {
    let engine = SearchEngine::fts_only(index)?;
    let hits = engine.text_search(query, limit, Some("code"))?;
    Ok(hits
        .into_iter()
        .map(|h| SearchHitRecord {
            file_path: h.file_path,
            symbol_name: h.symbol_name,
            kind: h.kind,
            text: h.text,
            score: h.score,
            modality: "lexical".to_owned(),
        })
        .collect())
}

fn embedder_available() -> bool {
    std::env::var("EMBEDDING_URL")
        .or_else(|_| std::env::var("OLLAMA_HOST"))
        .is_ok()
}

fn embedder_config_from_env() -> EmbedderConfig {
    let base_url = std::env::var("EMBEDDING_URL")
        .or_else(|_| std::env::var("OLLAMA_HOST").map(|h| format!("{h}/v1")))
        .unwrap_or_else(|_| "http://localhost:11434/v1".to_owned());
    let model = std::env::var("EMBEDDING_MODEL").unwrap_or_else(|_| "qwen3-embedding".to_owned());
    EmbedderConfig {
        base_url,
        model,
        dim: Some(1024),
        api_key: std::env::var("EMBEDDING_API_KEY").ok(),
        provider: std::env::var("EMBEDDING_PROVIDER").ok(),
    }
}
