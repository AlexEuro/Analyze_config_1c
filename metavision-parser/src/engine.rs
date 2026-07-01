use anyhow::Result;
use rayon::prelude::*;
use std::fs;
use std::path::Path;
use std::time::{Instant, UNIX_EPOCH};

use crate::models::ModuleRecord;
use crate::{bsl_analyzer, db, xml_loader};

struct AnalyzableModule {
    module_id: i64,
    source_code: String,
    fingerprint: FileFingerprint,
}

pub fn run(source_path: &str, db_url: &str, analyze_code: bool) -> Result<()> {
    progress(0.01);
    log("=== MetaVision Rust Engine ===");

    let mut client = db::open_existing(db_url)?;
    progress(0.03);

    log("Сканирование конфигурации...");
    let scan_started_at = Instant::now();
    let objects = xml_loader::scan_configuration(source_path)?;
    log(&format!(
        "Найдено объектов: {} за {}",
        objects.len(),
        format_elapsed(scan_started_at.elapsed().as_millis() as u64)
    ));
    progress(0.10);

    log("Запись объектов в БД...");
    let total = objects.len() as f64;
    let mut modules_to_analyze: Vec<AnalyzableModule> = Vec::new();

    for (i, loaded) in objects.iter().enumerate() {
        let object_uuid = xml_loader::extract_object_uuid(&loaded.object_dir).ok().flatten();
        let mut record = loaded.record.clone();
        record.uuid = object_uuid;
        let obj_id = db::upsert_object(&mut client, &record)?;

        if let Some(xml_path) = object_xml_path(&loaded.object_dir) {
            let fp = fingerprint_path(&xml_path)?;
            let current = db::is_file_index_current(
                &mut client,
                &fp.path,
                &fp.content_hash,
                fp.mtime,
                fp.file_size,
                "rust",
            )?;
            if !(current && db::object_has_metadata_structure(&mut client, obj_id)?) {
                let structure = xml_loader::extract_metadata_structure(
                    &loaded.object_dir,
                    obj_id,
                    &loaded.record.full_name,
                )?;
                db::clear_object_metadata_structure(&mut client, obj_id)?;
                db::clear_object_extensions(&mut client, obj_id)?;
                for field in &structure.fields {
                    db::save_metadata_field(&mut client, field)?;
                }
                for dependency in &structure.dependencies {
                    db::save_metadata_dependency(&mut client, dependency)?;
                }
                let forms = xml_loader::extract_metadata_forms(
                    &loaded.object_dir,
                    obj_id,
                    &loaded.record.full_name,
                )?;
                for form in &forms {
                    let form_id = db::save_metadata_form(
                        &mut client,
                        obj_id,
                        &record.full_name,
                        &form.form_name,
                        Some(&form.handlers_json),
                    )?;
                    for element in &form.elements {
                        db::save_form_element(
                            &mut client,
                            form_id,
                            &element.element_name,
                            &element.element_type,
                            element.data_path.as_deref(),
                            element.parent_name.as_deref(),
                        )?;
                    }
                }
                save_type_extensions(
                    &mut client,
                    obj_id,
                    &record.full_name,
                    &loaded.object_dir,
                    &record.object_type,
                )?;
                db::upsert_file_index(
                    &mut client,
                    &fp.path,
                    &fp.content_hash,
                    None,
                    fp.mtime,
                    fp.file_size,
                    "xml",
                    "rust",
                )?;
            }
        }

        for pm in &loaded.modules {
            let m = ModuleRecord {
                object_id: obj_id,
                object_full_name: loaded.record.full_name.clone(),
                module_type: pm.module_type.clone(),
                module_name: pm.module_name.clone(),
                file_path: pm.file_path.clone(),
                source_code: pm.source_code.clone(),
            };
            let module_id = db::upsert_module(&mut client, &m)?;
            if analyze_code {
                let fp = fingerprint_content(&pm.file_path, &pm.source_code);
                let current = db::is_file_index_current(
                    &mut client,
                    &fp.path,
                    &fp.content_hash,
                    fp.mtime,
                    fp.file_size,
                    "rust",
                )?;
                if current && db::module_has_functions(&mut client, module_id)? {
                    continue;
                }
                db::clear_module_analysis(&mut client, module_id)?;
                modules_to_analyze.push(AnalyzableModule {
                    module_id,
                    source_code: pm.source_code.clone(),
                    fingerprint: fp,
                });
            }
        }

        if i % 100 == 0 {
            let p = 0.10 + (i as f64 / total) * 0.50;
            progress(p);
            log(&format!("Обработано объектов: {}/{}", i, objects.len()));
        }
    }

    progress(0.62);

    log("Создание индексов...");
    let linked = db::link_metadata_dependency_targets(&mut client)?;
    log(&format!("Связано зависимостей метаданных: {}", linked));
    db::create_indexes(&mut client)?;
    progress(0.67);

    log("Загрузка подписок на события...");
    let subscriptions = xml_loader::extract_event_subscriptions(source_path)?;
    db::clear_event_subscriptions(&mut client)?;
    for subscription in &subscriptions {
        db::save_event_subscription(
            &mut client,
            &subscription.name,
            &subscription.event,
            &subscription.handler_module,
            &subscription.handler_proc,
            Some(&subscription.sources_json),
        )?;
    }
    log(&format!("Подписок на события: {}", subscriptions.len()));
    progress(0.68);

    log("Извлечение ролей и прав из XML (для крупных конфигураций может занять несколько минут)...");
    let roles_started = Instant::now();
    let roles = xml_loader::extract_roles(source_path)?;
    log(&format!(
        "Извлечено ролей: {} за {}",
        roles.len(),
        format_elapsed(roles_started.elapsed().as_millis() as u64)
    ));
    progress(0.69);

    log("Запись ролей и прав в БД...");
    db::clear_roles(&mut client)?;
    let mut role_rights_total = 0usize;
    for (idx, role) in roles.iter().enumerate() {
        let role_id = db::save_role(
            &mut client,
            &role.name,
            role.synonym.as_deref(),
            role.comment.as_deref(),
            role.set_for_new_objects,
            role.set_for_attributes_by_default,
            role.independent_rights_of_child_objects,
        )?;
        role_rights_total += role.rights.len();
        db::save_role_rights_batch(&mut client, role_id, &role.rights)?;
        let done = idx + 1;
        if done % 10 == 0 || done == roles.len() {
            let p = 0.69 + (done as f64 / roles.len().max(1) as f64) * 0.03;
            progress(p);
            log(&format!(
                "Записано ролей: {}/{} (прав: {})",
                done,
                roles.len(),
                role_rights_total
            ));
        }
    }
    log(&format!(
        "Ролей: {}, прав: {}",
        roles.len(),
        role_rights_total
    ));
    progress(0.72);

    analyze_modules(&mut client, modules_to_analyze, 0.72, 0.95)?;

    log("Создание поисковых индексов...");
    db::create_search_indexes(&mut client)?;

    log("Обновление статистики PostgreSQL...");
    db::analyze_database(&mut client)?;

    progress(1.0);
    log("Rust engine завершён");
    Ok(())
}

pub fn run_object(
    source_path: &str,
    db_url: &str,
    analyze_code: bool,
    object_full_name: &str,
) -> Result<()> {
    progress(0.01);
    log("=== MetaVision Rust Engine: один объект ===");

    let mut client = db::open_existing(db_url)?;
    progress(0.05);

    log("Сканирование конфигурации...");
    let scan_started_at = Instant::now();
    let Some(loaded) = xml_loader::scan_object(source_path, object_full_name)? else {
        anyhow::bail!(
            "Объект не найден в файлах конфигурации: {}",
            object_full_name
        );
    };
    log(&format!(
        "Объект найден за {}",
        format_elapsed(scan_started_at.elapsed().as_millis() as u64)
    ));
    progress(0.20);

    log(&format!(
        "Повторная обработка объекта: {}",
        loaded.record.full_name
    ));
    let object_uuid = xml_loader::extract_object_uuid(&loaded.object_dir).ok().flatten();
    let mut record = loaded.record.clone();
    record.uuid = object_uuid;
    let obj_id = db::upsert_object(&mut client, &record)?;
    db::create_indexes(&mut client)?;
    db::clear_object_modules(&mut client, obj_id)?;
    db::clear_object_metadata_structure(&mut client, obj_id)?;
    db::clear_object_extensions(&mut client, obj_id)?;

    if let Some(xml_path) = object_xml_path(&loaded.object_dir) {
        let fp = fingerprint_path(&xml_path)?;
        let structure = xml_loader::extract_metadata_structure(
            &loaded.object_dir,
            obj_id,
            &record.full_name,
        )?;
        for field in &structure.fields {
            db::save_metadata_field(&mut client, field)?;
        }
        for dependency in &structure.dependencies {
            db::save_metadata_dependency(&mut client, dependency)?;
        }
        let forms = xml_loader::extract_metadata_forms(
            &loaded.object_dir,
            obj_id,
            &record.full_name,
        )?;
        for form in &forms {
            let form_id = db::save_metadata_form(
                &mut client,
                obj_id,
                &record.full_name,
                &form.form_name,
                Some(&form.handlers_json),
            )?;
            for element in &form.elements {
                db::save_form_element(
                    &mut client,
                    form_id,
                    &element.element_name,
                    &element.element_type,
                    element.data_path.as_deref(),
                    element.parent_name.as_deref(),
                )?;
            }
        }
        save_type_extensions(
            &mut client,
            obj_id,
            &record.full_name,
            &loaded.object_dir,
            &record.object_type,
        )?;
        db::upsert_file_index(
            &mut client,
            &fp.path,
            &fp.content_hash,
            None,
            fp.mtime,
            fp.file_size,
            "xml",
            "rust",
        )?;
    }
    progress(0.45);

    let mut modules_to_analyze: Vec<AnalyzableModule> = Vec::new();
    for pm in &loaded.modules {
        let m = ModuleRecord {
            object_id: obj_id,
            object_full_name: loaded.record.full_name.clone(),
            module_type: pm.module_type.clone(),
            module_name: pm.module_name.clone(),
            file_path: pm.file_path.clone(),
            source_code: pm.source_code.clone(),
        };
        let module_id = db::upsert_module(&mut client, &m)?;
        if analyze_code {
            let fp = fingerprint_content(&pm.file_path, &pm.source_code);
            db::clear_module_analysis(&mut client, module_id)?;
            modules_to_analyze.push(AnalyzableModule {
                module_id,
                source_code: pm.source_code.clone(),
                fingerprint: fp,
            });
        }
    }
    progress(0.60);

    let linked = db::link_metadata_dependency_targets(&mut client)?;
    log(&format!("Связано зависимостей метаданных: {}", linked));
    db::create_indexes(&mut client)?;
    progress(0.65);

    analyze_modules(&mut client, modules_to_analyze, 0.65, 0.95)?;

    log("Создание поисковых индексов...");
    db::create_search_indexes(&mut client)?;

    log("Обновление статистики PostgreSQL...");
    db::analyze_database(&mut client)?;

    progress(1.0);
    log("Rust engine: объект перечитан");
    Ok(())
}

fn analyze_modules(
    client: &mut postgres::Client,
    modules_to_analyze: Vec<AnalyzableModule>,
    progress_from: f64,
    progress_to: f64,
) -> Result<()> {
    if modules_to_analyze.is_empty() {
        log("Анализ BSL-кода: все модули актуальны, пропуск");
        return Ok(());
    }

    let count = modules_to_analyze.len();
    log(&format!(
        "Анализ BSL-кода ({} модулей, пакетами по 32, параллельно внутри пакета)...",
        count
    ));
    let analyze_started = Instant::now();
    const PARALLEL_CHUNK: usize = 32;
    const DB_BATCH: usize = 100;

    for (chunk_idx, chunk) in modules_to_analyze.chunks(PARALLEL_CHUNK).enumerate() {
        let parsed: Vec<(i64, FileFingerprint, bsl_analyzer::ParsedModule)> = chunk
            .par_iter()
            .map(|m| {
                let parsed = bsl_analyzer::analyze(m.module_id, &m.source_code);
                (m.module_id, m.fingerprint.clone(), parsed)
            })
            .collect();

        for db_chunk in parsed.chunks(DB_BATCH) {
            let mut tx = client.transaction()?;
            for (module_id, fingerprint, parsed_module) in db_chunk {
                let function_refs: Vec<&crate::models::FunctionRecord> =
                    parsed_module.functions.iter().collect();
                let func_ids = db::insert_functions_batch(&mut tx, &function_refs)?;
                let code_elements =
                    bsl_analyzer::to_code_elements(&parsed_module.elements, &func_ids, *module_id);
                db::insert_code_elements_batch(&mut tx, &code_elements)?;
                db::upsert_file_index_tx(
                    &mut tx,
                    &fingerprint.path,
                    &fingerprint.content_hash,
                    None,
                    fingerprint.mtime,
                    fingerprint.file_size,
                    "bsl",
                    "rust",
                )?;
            }
            tx.commit()?;
        }

        let written_total = ((chunk_idx + 1) * PARALLEL_CHUNK).min(count);
        let span = progress_to - progress_from;
        let p = progress_from + (written_total as f64 / count as f64) * span;
        progress(p);
        log(&format!(
            "BSL: проанализировано и записано {}/{} модулей ({})",
            written_total,
            count,
            format_elapsed(analyze_started.elapsed().as_millis() as u64)
        ));
    }

    log("Построение графа вызовов процедур...");
    db::rebuild_proc_call_graph(client)?;
    db::rebuild_fts_indexes(client)?;
    Ok(())
}

#[derive(Clone)]
struct FileFingerprint {
    path: String,
    content_hash: String,
    mtime: i64,
    file_size: i64,
}

fn object_xml_path(object_dir: &Path) -> Option<std::path::PathBuf> {
    let parent = object_dir.parent()?;
    let name = object_dir.file_name()?.to_string_lossy();
    let path = parent.join(format!("{name}.xml"));
    path.is_file().then_some(path)
}

fn fingerprint_path(path: &Path) -> Result<FileFingerprint> {
    let content = fs::read(path)?;
    let metadata = fs::metadata(path)?;
    let mtime = metadata
        .modified()
        .ok()
        .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
        .map(|duration| duration.as_millis() as i64)
        .unwrap_or_default();
    Ok(FileFingerprint {
        path: path.to_string_lossy().to_string(),
        content_hash: fnv_hash(&content),
        mtime,
        file_size: metadata.len() as i64,
    })
}

fn fingerprint_content(path: &str, content: &str) -> FileFingerprint {
    let metadata = fs::metadata(path).ok();
    let mtime = metadata
        .as_ref()
        .and_then(|m| m.modified().ok())
        .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
        .map(|duration| duration.as_millis() as i64)
        .unwrap_or_default();
    FileFingerprint {
        path: path.to_string(),
        content_hash: fnv_hash(content.as_bytes()),
        mtime,
        file_size: metadata
            .map(|m| m.len() as i64)
            .unwrap_or(content.len() as i64),
    }
}

fn fnv_hash(bytes: &[u8]) -> String {
    let mut hash: u64 = 0xcbf29ce484222325;
    for byte in bytes {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x100000001b3);
    }
    format!("{hash:016x}")
}

fn progress(value: f64) {
    println!("progress={:.3}", value);
}

fn log(msg: &str) {
    println!("log={}", msg);
}

fn save_type_extensions(
    client: &mut postgres::Client,
    object_id: i64,
    object_full_name: &str,
    object_dir: &std::path::Path,
    object_type: &str,
) -> anyhow::Result<()> {
    if object_type == "Enums" {
        let values = xml_loader::extract_enum_values(object_dir, object_id, object_full_name)?;
        for value in values {
            db::save_enum_value(
                client,
                object_id,
                object_full_name,
                &value.value_name,
                value.uuid.as_deref(),
            )?;
        }
    }

    let predefined = xml_loader::extract_predefined_items(object_dir)?;
    for item in predefined {
        db::save_predefined_item(
            client,
            object_id,
            object_full_name,
            &item.item_name,
            item.uuid.as_deref(),
        )?;
    }

    if object_type == "HTTPServices" || object_type == "WebServices" {
        let templates = xml_loader::extract_http_service(object_dir)?;
        for template in templates {
            let template_id = db::save_http_url_template(
                client,
                object_id,
                object_full_name,
                &template.template_name,
                template.template_path.as_deref(),
                template.uuid.as_deref(),
            )?;
            for method in template.methods {
                db::save_http_method(
                    client,
                    template_id,
                    &method.method_name,
                    method.http_method.as_deref(),
                    method.handler.as_deref(),
                    method.uuid.as_deref(),
                )?;
            }
        }
    }
    Ok(())
}

fn format_elapsed(ms: u64) -> String {
    let total_seconds = ms / 1000;
    let minutes = total_seconds / 60;
    let seconds = total_seconds % 60;
    if minutes > 0 {
        format!("{minutes}м {seconds:02}с")
    } else {
        format!("{seconds}с")
    }
}
