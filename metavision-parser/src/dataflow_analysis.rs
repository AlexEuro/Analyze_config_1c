//! CFG, reaching definitions, and liveness analysis.

use crate::analysis_workspace::{relative_path, LoadedWorkspace};
use anyhow::Result;
use base_db::{FileIdInput, SourceDatabase};
use hir::{DefDatabase, MethodId, MethodIdInput, ModItem, ModuleId};
use ide_db::{liveness_analysis_query, reaching_definitions_query, RootDatabase, RootDatabaseImpl};
use serde::Serialize;

#[derive(Debug, Serialize)]
pub struct DataflowRecord {
    pub file_path: String,
    pub method_name: String,
    pub analysis_kind: String,
    pub block_count: usize,
    pub detail: String,
}

#[derive(Debug, Serialize)]
pub struct DataflowAnalysisResult {
    pub files_analyzed: usize,
    pub records: Vec<DataflowRecord>,
}

pub fn analyze_dataflow(workspace: &LoadedWorkspace) -> Result<DataflowAnalysisResult> {
    let db: &RootDatabaseImpl = &workspace.db;
    let mut records = Vec::new();

    for (file_id, path) in &workspace.bsl_files {
        let module_id = ModuleId::new(*file_id);
        let item_tree = db.item_tree(*file_id);
        let file_input = FileIdInput::new(db, *file_id);
        let module_cfgs = db.module_cfgs(file_input);

        for (idx, item) in item_tree.top_level_items().iter().enumerate() {
            let method_name = match item {
                ModItem::Procedure(p) => item_tree.procedure(*p).name.to_string(),
                ModItem::Function(f) => item_tree.function(*f).name.to_string(),
                _ => continue,
            };
            let local_id = idx as u32;
            let method_id = MethodId { module: module_id, local_id };
            let method_input = MethodIdInput::new(db, method_id);

            if let Some(cfg) = module_cfgs.get(local_id) {
                records.push(DataflowRecord {
                    file_path: relative_path(workspace, path),
                    method_name: method_name.clone(),
                    analysis_kind: "cfg".to_string(),
                    block_count: cfg.vertices().count(),
                    detail: format!("edges={}", cfg.edge_count()),
                });
            }

            if reaching_definitions_query(db, method_input).is_some() {
                records.push(DataflowRecord {
                    file_path: relative_path(workspace, path),
                    method_name: method_name.clone(),
                    analysis_kind: "reaching_defs".to_string(),
                    block_count: 0,
                    detail: "computed".to_string(),
                });
            }

            if let Some(liveness) = liveness_analysis_query(db, method_input) {
                let block_count = liveness.blocks().count();
                records.push(DataflowRecord {
                    file_path: relative_path(workspace, path),
                    method_name,
                    analysis_kind: "liveness".to_string(),
                    block_count,
                    detail: "computed".to_string(),
                });
            }
        }
    }

    Ok(DataflowAnalysisResult {
        files_analyzed: workspace.bsl_files.len(),
        records,
    })
}
