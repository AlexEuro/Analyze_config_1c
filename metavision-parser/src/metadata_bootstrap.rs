//! Bootstrap metadata structure listings for ide-db (MDO / registers / common modules).

use anyhow::Result;
use base_db::{read_disk_text, SourceDatabase, SourceRoot, METADATA_SOURCE_ROOT};
use bsl_metadata::{
    discover_common_module_structure, discover_defined_type_structure,
    discover_metadata_structure, discover_register_structure,
};
use ide::RootDatabaseImpl;
use ide_db::metadata::{CommonModuleEntry, DefinedTypeEntry, MdoEntry};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use vfs::{FileId, VfsPath};

struct MetaFile {
    file_id: FileId,
    revision: u64,
}

/// Discover metadata XML structure per config root and register in the database.
pub fn bootstrap_metadata_substrate(
    db: &mut RootDatabaseImpl,
    config_paths: &[(Option<String>, PathBuf)],
    bsl_path_to_file_id: &HashMap<PathBuf, FileId>,
    next_file_id: &mut u32,
) -> Result<()> {
    db.set_workspace_load_complete(true);

    let mut metadata_file_set = vfs::FileSet::new();
    let mut meta_files: Vec<MetaFile> = Vec::new();
    let mut listings: Vec<(String, Vec<MdoEntry>, Vec<DefinedTypeEntry>, Vec<CommonModuleEntry>)> =
        Vec::new();

    for (_, root_path) in config_paths {
        if !root_path.is_dir() {
            continue;
        }
        let root_string = root_path.to_string_lossy().to_string();

        let mut mdos = discover_metadata_structure(root_path);
        mdos.extend(discover_register_structure(root_path));
        let defined_discovered = discover_defined_type_structure(root_path);
        let common_discovered = discover_common_module_structure(root_path);

        let mut to_read: Vec<PathBuf> = Vec::new();
        for m in &mdos {
            to_read.push(m.main.clone());
            if let Some(p) = &m.predefined {
                to_read.push(p.clone());
            }
        }
        to_read.extend(defined_discovered.iter().map(|t| t.main.clone()));
        to_read.extend(common_discovered.iter().map(|c| c.main.clone()));

        let revisions_by_path: HashMap<PathBuf, u64> = to_read
            .iter()
            .filter_map(|path| {
                let text = read_disk_text(path).ok()?;
                Some((path.clone(), base_db::content_revision(&text)))
            })
            .collect();

        let mut entries = Vec::new();
        for m in mdos {
            let Some(main) = intern_metadata_file(
                &m.main,
                &revisions_by_path,
                &mut metadata_file_set,
                next_file_id,
                &mut meta_files,
            ) else {
                continue;
            };
            let predefined = m.predefined.as_ref().and_then(|p| {
                intern_metadata_file(p, &revisions_by_path, &mut metadata_file_set, next_file_id, &mut meta_files)
            });
            entries.push(MdoEntry {
                kind: m.mdo_type,
                name: m.name,
                main,
                predefined,
            });
        }

        let mut defined_types = Vec::new();
        for t in defined_discovered {
            let Some(main) = intern_metadata_file(
                &t.main,
                &revisions_by_path,
                &mut metadata_file_set,
                next_file_id,
                &mut meta_files,
            ) else {
                continue;
            };
            defined_types.push(DefinedTypeEntry { name: t.name, main });
        }

        let mut common_modules = Vec::new();
        for c in common_discovered {
            let Some(main) = intern_metadata_file(
                &c.main,
                &revisions_by_path,
                &mut metadata_file_set,
                next_file_id,
                &mut meta_files,
            ) else {
                continue;
            };
            let module_file = c
                .module_file
                .as_ref()
                .and_then(|p| bsl_path_to_file_id.get(p).copied());
            common_modules.push(CommonModuleEntry {
                name: c.name,
                main,
                module_file,
            });
        }

        listings.push((root_string, entries, defined_types, common_modules));
    }

    db.set_source_root(METADATA_SOURCE_ROOT, SourceRoot::new_local(metadata_file_set));
    for mf in &meta_files {
        db.set_file_source_root(mf.file_id, METADATA_SOURCE_ROOT);
        db.set_file_revision_from_disk(mf.file_id, mf.revision);
    }

    for (root, entries, defined_types, common_modules) in listings {
        db.set_metadata_listing(&root, entries, defined_types, common_modules);
    }

    Ok(())
}

fn intern_metadata_file(
    path: &Path,
    revisions_by_path: &HashMap<PathBuf, u64>,
    file_set: &mut vfs::FileSet,
    next_file_id: &mut u32,
    meta_files: &mut Vec<MetaFile>,
) -> Option<FileId> {
    let revision = *revisions_by_path.get(path)?;
    let file_id = FileId(*next_file_id);
    *next_file_id += 1;
    file_set.insert(file_id, VfsPath::new(path.to_path_buf()));
    meta_files.push(MetaFile { file_id, revision });
    Some(file_id)
}
