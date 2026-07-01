//! Type inference and narrowing analysis.

use crate::analysis_workspace::{relative_path, LoadedWorkspace};
use anyhow::Result;
use hir::{DefDatabase, DefWithBodyId, HirDatabase, ModItem};
use ide_db::{RootDatabase, RootDatabaseImpl};
use serde::Serialize;
use std::collections::HashMap;

#[derive(Debug, Serialize)]
pub struct TypeInfoRecord {
    pub file_path: String,
    pub owner_name: String,
    pub symbol_kind: String,
    pub symbol_id: u32,
    pub type_name: String,
    pub narrowed: bool,
}

#[derive(Debug, Serialize)]
pub struct TypesAnalysisResult {
    pub files_analyzed: usize,
    pub types: Vec<TypeInfoRecord>,
}

pub fn analyze_types(workspace: &LoadedWorkspace) -> Result<TypesAnalysisResult> {
    let db: &RootDatabaseImpl = &workspace.db;
    let mut types = Vec::new();
    let mut owner_names: HashMap<DefWithBodyId, String> = HashMap::new();

    for (file_id, path) in &workspace.bsl_files {
        let item_tree = db.item_tree(*file_id);
        for (idx, item) in item_tree.top_level_items().iter().enumerate() {
            let name = match item {
                ModItem::Procedure(p) => item_tree.procedure(*p).name.clone(),
                ModItem::Function(f) => item_tree.function(*f).name.clone(),
                _ => continue,
            };
            let owner = DefWithBodyId::Method(idx as u32);
            owner_names.insert(owner, name.to_string());
        }
        owner_names.insert(DefWithBodyId::ModuleCode, "<module_code>".to_string());

        let inference = db.infer(*file_id);
        for (owner, expr_map) in &inference.expr_types_by_body {
            let owner_name = owner_names
                .get(owner)
                .cloned()
                .unwrap_or_else(|| format!("owner_{:?}", owner));
            for (expr_id, type_id) in expr_map {
                types.push(TypeInfoRecord {
                    file_path: relative_path(workspace, path),
                    owner_name: owner_name.clone(),
                    symbol_kind: "expr".to_string(),
                    symbol_id: u32::from(expr_id.into_raw()),
                    type_name: format!("{:?}", type_id),
                    narrowed: false,
                });
            }
        }
        for (owner, binding_map) in &inference.binding_types_by_body {
            let owner_name = owner_names
                .get(owner)
                .cloned()
                .unwrap_or_else(|| format!("owner_{:?}", owner));
            for (binding_id, type_id) in binding_map {
                types.push(TypeInfoRecord {
                    file_path: relative_path(workspace, path),
                    owner_name: owner_name.clone(),
                    symbol_kind: "binding".to_string(),
                    symbol_id: u32::from(binding_id.into_raw()),
                    type_name: format!("{:?}", type_id),
                    narrowed: false,
                });
            }
        }

        for owner in owner_names.keys().copied() {
            if let Some(narrow_result) = db.narrow(*file_id, owner) {
                let owner_name = owner_names
                    .get(&owner)
                    .cloned()
                    .unwrap_or_else(|| format!("owner_{:?}", owner));
                let narrowed_bindings: usize = narrow_result
                    .blocks()
                    .map(|(_, state, _)| state.len())
                    .sum();
                if narrowed_bindings > 0 {
                    types.push(TypeInfoRecord {
                        file_path: relative_path(workspace, path),
                        owner_name,
                        symbol_kind: "narrow_summary".to_string(),
                        symbol_id: narrowed_bindings as u32,
                        type_name: "narrowed".to_string(),
                        narrowed: true,
                    });
                }
            }
        }
    }

    Ok(TypesAnalysisResult {
        files_analyzed: workspace.bsl_files.len(),
        types,
    })
}
