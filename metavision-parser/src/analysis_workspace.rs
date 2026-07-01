//! Load a 1C configuration export into ide-db for semantic analysis.

use crate::metadata_bootstrap::bootstrap_metadata_substrate;
use anyhow::{Context, Result};
use base_db::SourceDatabase;
use ide::RootDatabaseImpl;
use ide_host_core::{build_source_root, register_files_disk_backed};
use project_model::{Project, ProjectConfig};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use vfs::FileId;
use walkdir::WalkDir;

pub struct LoadedWorkspace {
    pub db: RootDatabaseImpl,
    pub source_dir: PathBuf,
    pub source_root_id: base_db::SourceRootId,
    pub bsl_files: Vec<(FileId, PathBuf)>,
    file_set: Arc<vfs::FileSet>,
    pub configuration_path: Option<PathBuf>,
    pub extension_roots: Vec<(String, PathBuf)>,
}

impl LoadedWorkspace {
    pub fn file_set(&self) -> &vfs::FileSet {
        &self.file_set
    }

    pub fn config_path_input(&self) -> Option<ide_db::metadata::ConfigurationPathInput<'_>> {
        self.configuration_path.as_ref().map(|path| {
            ide_db::metadata::intern_configuration_path(&self.db, &path.to_string_lossy(), 0)
        })
    }
}

pub fn load_workspace(source_dir: &Path) -> Result<LoadedWorkspace> {
    let source_dir = source_dir
        .canonicalize()
        .with_context(|| format!("source path not found: {}", source_dir.display()))?;

    ensure_bsl_analyzer_toml(&source_dir)?;

    let proj_config = ProjectConfig::load(&source_dir).unwrap_or_default();
    let _metadata = proj_config.load_metadata(&source_dir);
    let configuration_path = proj_config.configuration_path(&source_dir);
    let project = Project::with_config(&source_dir, proj_config);
    let source_roots = project.source_roots();
    let extension_roots: Vec<(String, PathBuf)> = project.extension_paths().to_vec();

    let mut bsl_paths = Vec::new();
    let mut seen = std::collections::HashSet::new();
    for root in &source_roots {
        for entry in WalkDir::new(root).follow_links(true) {
            let entry = entry?;
            if entry.file_type().is_file()
                && entry.path().extension().is_some_and(|ext| ext == "bsl")
            {
                let path = entry.path().to_path_buf();
                if seen.insert(path.clone()) {
                    bsl_paths.push(path);
                }
            }
        }
    }

    let mut db = RootDatabaseImpl::default();

    let mut config_paths: Vec<(Option<String>, PathBuf)> =
        vec![(None, project.source_path().to_path_buf())];
    for (name, ext_path) in &extension_roots {
        config_paths.push((Some(name.clone()), ext_path.clone()));
    }
    db.set_all_config_paths(config_paths.clone());

    let mut file_set = vfs::FileSet::new();
    let mut all_file_ids: Vec<(FileId, PathBuf)> = Vec::new();
    let mut bsl_path_to_file_id = HashMap::new();

    for (idx, path) in bsl_paths.iter().enumerate() {
        let file_id = FileId(idx as u32);
        file_set.insert(file_id, vfs::VfsPath::new(path.clone()));
        all_file_ids.push((file_id, path.clone()));
        bsl_path_to_file_id.insert(path.clone(), file_id);
    }

    let source_root_id = base_db::SourceRootId(0);
    let source_root = build_source_root(&all_file_ids);
    db.set_source_root(source_root_id, source_root);

    let unreadable = register_files_disk_backed(&mut db, source_root_id, &all_file_ids);
    if let Some((path, err)) = unreadable.into_iter().next() {
        anyhow::bail!("failed to read BSL file {}: {err}", path.display());
    }

    let mut next_meta_id = all_file_ids.len() as u32;
    bootstrap_metadata_substrate(&mut db, &config_paths, &bsl_path_to_file_id, &mut next_meta_id)?;

    Ok(LoadedWorkspace {
        db,
        source_dir,
        source_root_id,
        bsl_files: all_file_ids,
        file_set: Arc::new(file_set),
        configuration_path,
        extension_roots,
    })
}

pub fn relative_path(workspace: &LoadedWorkspace, path: &Path) -> String {
    path.strip_prefix(&workspace.source_dir)
        .unwrap_or(path)
        .to_string_lossy()
        .replace('\\', "/")
}

fn ensure_bsl_analyzer_toml(source_dir: &Path) -> Result<()> {
    let toml_path = source_dir.join("bsl-analyzer.toml");
    if toml_path.exists() {
        return Ok(());
    }
    let extensions_glob = if source_dir.join("src/cfe").is_dir() {
        r#"
extensions = ["src/cfe/*"]
"#
    } else {
        ""
    };
    let content = format!(
        r#"# MetaVision-generated bsl-analyzer project config
[source]
root = "src/cf"
{extensions_glob}
[diagnostics]
# locale = "ru"

[search.baseline]
backend = "sqlite"
"#
    );
    std::fs::write(&toml_path, content)?;
    Ok(())
}
