use crate::models::{MetadataDependencyRecord, MetadataFieldRecord, ObjectRecord};
use anyhow::Result;
use encoding_rs::WINDOWS_1251;
use quick_xml::events::{BytesStart, Event};
use quick_xml::Reader;
use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::time::Instant;

const OBJECT_TYPES: &[(&str, &str)] = &[
    ("Documents", "Документ"),
    ("Catalogs", "Справочник"),
    ("InformationRegisters", "РегистрСведений"),
    ("AccumulationRegisters", "РегистрНакопления"),
    ("AccountingRegisters", "РегистрБухгалтерии"),
    ("CalculationRegisters", "РегистрРасчетов"),
    ("Reports", "Отчет"),
    ("DataProcessors", "Обработка"),
    ("Enums", "Перечисление"),
    ("Constants", "Константа"),
    ("ExchangePlans", "ПланОбмена"),
    ("DocumentJournals", "ЖурналДокументов"),
    ("SettingsStorages", "ХранилищеНастроек"),
    ("WebServices", "ВебСервис"),
    ("HTTPServices", "HTTPService"),
    ("CommonModules", "ОбщийМодуль"),
    ("CommonForms", "ОбщаяФорма"),
    ("CommonCommands", "ОбщаяКоманда"),
    ("CommonAttributes", "ОбщийРеквизит"),
    ("DefinedTypes", "ОпределяемыйТип"),
    ("ChartsOfAccounts", "ПланСчетов"),
    ("ChartsOfCharacteristicTypes", "ПланВидовХарактеристик"),
    ("ChartsOfCalculationTypes", "ПланВидовРасчета"),
    ("BusinessProcesses", "БизнесПроцесс"),
    ("Tasks", "Задача"),
    ("FilterCriteria", "КритерийОтбора"),
];

const BIN_ADDRESS_BLOCK_1: usize = 18;
const BIN_ADDRESS_BLOCK_3: usize = 624;
const BIN_ADDRESS_BLOCK_4: usize = 691;
const BIN_OFFSET_END_ADDRESS: usize = 722;
const BIN_HEX_SIZE: usize = 8;
const BIN_SPECIAL_HEX: &str = "7fffffff";

pub struct LoadedObject {
    pub record: ObjectRecord,
    pub modules: Vec<PartialModule>,
    pub object_dir: PathBuf,
}

pub struct PartialModule {
    pub module_type: String,
    pub module_name: Option<String>,
    pub file_path: String,
    pub source_code: String,
}

struct ScanQueueEntry {
    type_folder: &'static str,
    obj_dir: PathBuf,
    full_name: String,
}

pub fn scan_configuration(config_dir: &str) -> Result<Vec<LoadedObject>> {
    let started_at = Instant::now();
    let base = Path::new(config_dir);
    let mut result = Vec::new();
    let mut queue = Vec::new();

    for (type_folder, ru_prefix) in OBJECT_TYPES {
        let type_dir = base.join(type_folder);
        if !type_dir.exists() {
            continue;
        }

        let entries = fs::read_dir(&type_dir)?;
        for entry in entries.flatten() {
            let obj_dir = entry.path();
            if !obj_dir.is_dir() {
                continue;
            }

            let obj_name = obj_dir
                .file_name()
                .unwrap_or_default()
                .to_string_lossy()
                .to_string();

            let full_name = format!("{}.{}", ru_prefix, obj_name);
            queue.push(ScanQueueEntry {
                type_folder: *type_folder,
                obj_dir,
                full_name,
            });
        }
    }

    emit_file_queue("scan_configuration", started_at, &queue, 0);

    for (idx, entry) in queue.iter().enumerate() {
        let obj_name = entry
            .obj_dir
            .file_name()
            .unwrap_or_default()
            .to_string_lossy()
            .to_string();
        let record = ObjectRecord {
            object_type: entry.type_folder.to_string(),
            object_name: obj_name.clone(),
            full_name: entry.full_name.clone(),
            config_version: None,
            uuid: None,
        };

        let modules = collect_modules(&entry.obj_dir, entry.type_folder);

        result.push(LoadedObject {
            record,
            modules,
            object_dir: entry.obj_dir.clone(),
        });

        let processed = idx + 1;
        if processed % 50 == 0 || processed == queue.len() {
            emit_file_queue("scan_configuration", started_at, &queue, processed);
            println!(
                "log=Сканирование конфигурации: {}/{} объектов, прошло {}",
                processed,
                queue.len(),
                format_elapsed(started_at.elapsed().as_millis() as u64)
            );
        }
    }

    Ok(result)
}

pub fn scan_object(config_dir: &str, object_full_name: &str) -> Result<Option<LoadedObject>> {
    let Some((type_folder, ru_prefix, obj_name)) = object_path_parts(object_full_name) else {
        return Ok(None);
    };

    let obj_dir = Path::new(config_dir).join(type_folder).join(obj_name);
    if !obj_dir.is_dir() {
        return Ok(None);
    }

    let record = ObjectRecord {
        object_type: type_folder.to_string(),
        object_name: obj_name.to_string(),
        full_name: format!("{}.{}", ru_prefix, obj_name),
        config_version: None,
        uuid: None,
    };
    let modules = collect_modules(&obj_dir, type_folder);
    Ok(Some(LoadedObject {
        record,
        modules,
        object_dir: obj_dir,
    }))
}

fn object_path_parts(object_full_name: &str) -> Option<(&'static str, &'static str, &str)> {
    let (prefix, obj_name) = object_full_name.split_once('.')?;
    if obj_name.is_empty() {
        return None;
    }
    OBJECT_TYPES
        .iter()
        .find(|(_, ru_prefix)| *ru_prefix == prefix)
        .map(|(type_folder, ru_prefix)| (*type_folder, *ru_prefix, obj_name))
}

#[derive(Debug, Default)]
pub struct MetadataStructure {
    pub fields: Vec<MetadataFieldRecord>,
    pub dependencies: Vec<MetadataDependencyRecord>,
}

#[derive(Debug, Default)]
pub struct MetadataFormRecord {
    pub form_name: String,
    pub handlers_json: String,
    pub elements: Vec<FormElementRecord>,
}

#[derive(Debug, Clone)]
pub struct FormElementRecord {
    pub element_name: String,
    pub element_type: String,
    pub data_path: Option<String>,
    pub parent_name: Option<String>,
}

#[derive(Debug, Clone)]
pub struct EnumValueRecord {
    pub value_name: String,
    pub uuid: Option<String>,
}

#[derive(Debug, Clone)]
pub struct PredefinedItemRecord {
    pub item_name: String,
    pub uuid: Option<String>,
}

#[derive(Debug, Clone)]
pub struct HttpUrlTemplateRecord {
    pub template_name: String,
    pub template_path: Option<String>,
    pub uuid: Option<String>,
    pub methods: Vec<HttpMethodRecord>,
}

#[derive(Debug, Clone)]
pub struct HttpMethodRecord {
    pub method_name: String,
    pub http_method: Option<String>,
    pub handler: Option<String>,
    pub uuid: Option<String>,
}

const MDO_ROOT_TAGS: &[&str] = &[
    "Document", "Catalog", "Enum", "InformationRegister", "AccumulationRegister",
    "AccountingRegister", "CalculationRegister", "Report", "DataProcessor", "Constant",
    "ExchangePlan", "DocumentJournal", "SettingsStorage", "WebService", "HTTPService",
    "CommonModule", "CommonForm", "CommonCommand", "CommonAttribute", "DefinedType",
    "ChartOfAccounts", "ChartOfCharacteristicTypes", "ChartOfCalculationTypes",
    "BusinessProcess", "Task", "FilterCriterion",
];

#[derive(Debug, Default)]
pub struct EventSubscriptionRecord {
    pub name: String,
    pub event: String,
    pub handler_module: String,
    pub handler_proc: String,
    pub sources_json: String,
}

pub struct RoleRecord {
    pub name: String,
    pub synonym: Option<String>,
    pub comment: Option<String>,
    pub set_for_new_objects: bool,
    pub set_for_attributes_by_default: bool,
    pub independent_rights_of_child_objects: bool,
    pub rights: Vec<RoleRightRecord>,
}

pub struct RoleRightRecord {
    pub object_name: String,
    pub object_full_name_ru: Option<String>,
    pub right_name: String,
    pub value: bool,
    pub restriction: Option<String>,
}

// Английский класс (ед. число) в Rights.xml -> префикс full_name в metadata_objects.
// Значения должны совпадать с OBJECT_TYPES (источник истины для full_name).
const RIGHT_OBJECT_CLASS_RU: &[(&str, &str)] = &[
    ("Catalog", "Справочник"),
    ("Document", "Документ"),
    ("InformationRegister", "РегистрСведений"),
    ("AccumulationRegister", "РегистрНакопления"),
    ("AccountingRegister", "РегистрБухгалтерии"),
    ("CalculationRegister", "РегистрРасчетов"),
    ("Report", "Отчет"),
    ("DataProcessor", "Обработка"),
    ("Enum", "Перечисление"),
    ("Constant", "Константа"),
    ("ExchangePlan", "ПланОбмена"),
    ("DocumentJournal", "ЖурналДокументов"),
    ("SettingsStorage", "ХранилищеНастроек"),
    ("WebService", "ВебСервис"),
    ("HTTPService", "HTTPService"),
    ("ChartOfAccounts", "ПланСчетов"),
    ("ChartOfCharacteristicTypes", "ПланВидовХарактеристик"),
    ("ChartOfCalculationTypes", "ПланВидовРасчета"),
    ("BusinessProcess", "БизнесПроцесс"),
    ("Task", "Задача"),
    ("CommonAttribute", "ОбщийРеквизит"),
    ("FilterCriterion", "КритерийОтбора"),
    ("DefinedType", "ОпределяемыйТип"),
];

#[derive(Debug, Default)]
struct XmlNode {
    name: String,
    text: String,
    children: Vec<XmlNode>,
    attrs: HashMap<String, String>,
}

pub fn extract_metadata_structure(
    object_dir: &Path,
    object_id: i64,
    object_full_name: &str,
) -> Result<MetadataStructure> {
    let xml_path = object_dir
        .parent()
        .unwrap_or_else(|| Path::new(""))
        .join(format!(
            "{}.xml",
            object_dir.file_name().unwrap_or_default().to_string_lossy()
        ));
    if !xml_path.is_file() {
        return Ok(MetadataStructure::default());
    }

    let content = fs::read_to_string(xml_path)?;
    let Some(root) = parse_xml_tree(&content)? else {
        return Ok(MetadataStructure::default());
    };
    let Some(child_objects) = first_direct_child(&root, "ChildObjects")
        .or_else(|| first_descendant(&root, "ChildObjects"))
    else {
        return Ok(MetadataStructure::default());
    };

    let mut structure = MetadataStructure::default();
    parse_child_objects(
        child_objects,
        object_id,
        object_full_name,
        None,
        &mut structure,
    );
    Ok(structure)
}

pub fn extract_metadata_forms(
    object_dir: &Path,
    _object_id: i64,
    _object_full_name: &str,
) -> Result<Vec<MetadataFormRecord>> {
    let forms_dir = object_dir.join("Forms");
    if !forms_dir.is_dir() {
        return Ok(Vec::new());
    }
    let mut result = Vec::new();
    for entry in fs::read_dir(forms_dir)?.flatten() {
        let form_dir = entry.path();
        if !form_dir.is_dir() {
            continue;
        }
        let form_name = form_dir
            .file_name()
            .unwrap_or_default()
            .to_string_lossy()
            .to_string();
        let mut xml_path = form_dir
            .parent()
            .unwrap_or_else(|| Path::new(""))
            .join(format!("{form_name}.xml"));
        if !xml_path.is_file() {
            xml_path = form_dir.join("Ext").join("Form.xml");
        }
        if !xml_path.is_file() {
            continue;
        }
        let content = fs::read_to_string(xml_path)?;
        let Some(root) = parse_xml_tree(&content)? else {
            continue;
        };
        let mut handlers = Vec::new();
        collect_form_handlers(&root, &mut handlers);
        let mut elements = Vec::new();
        collect_form_elements(&root, None, &mut elements);
        result.push(MetadataFormRecord {
            form_name,
            handlers_json: json_array(&handlers),
            elements,
        });
    }
    Ok(result)
}

pub fn extract_event_subscriptions(config_dir: &str) -> Result<Vec<EventSubscriptionRecord>> {
    let subscriptions_dir = Path::new(config_dir).join("EventSubscriptions");
    if !subscriptions_dir.is_dir() {
        return Ok(Vec::new());
    }
    let mut result = Vec::new();
    for entry in fs::read_dir(subscriptions_dir)?.flatten() {
        let path = entry.path();
        if !path.is_file() || path.extension().and_then(|e| e.to_str()) != Some("xml") {
            continue;
        }
        let content = fs::read_to_string(&path)?;
        let Some(root) = parse_xml_tree(&content)? else {
            continue;
        };
        let name = first_text_by_name(&root, "Name").unwrap_or_else(|| {
            path.file_stem()
                .unwrap_or_default()
                .to_string_lossy()
                .to_string()
        });
        let event = first_text_containing(&root, "Event").unwrap_or_else(|| "unknown".to_string());
        let handler = first_text_containing(&root, "Handler").unwrap_or_default();
        let (handler_module, handler_proc) = split_handler(&handler);
        if handler_module.is_empty() || handler_proc.is_empty() {
            continue;
        }
        let mut sources = Vec::new();
        collect_sources(&root, &mut sources);
        result.push(EventSubscriptionRecord {
            name,
            event,
            handler_module,
            handler_proc,
            sources_json: json_array(&sources),
        });
    }
    Ok(result)
}

pub fn extract_roles(config_dir: &str) -> Result<Vec<RoleRecord>> {
    let roles_dir = Path::new(config_dir).join("Roles");
    if !roles_dir.is_dir() {
        return Ok(Vec::new());
    }
    let mut result = Vec::new();
    for entry in fs::read_dir(&roles_dir)?.flatten() {
        let path = entry.path();
        if !path.is_file() || path.extension().and_then(|e| e.to_str()) != Some("xml") {
            continue;
        }
        let stem = path
            .file_stem()
            .unwrap_or_default()
            .to_string_lossy()
            .to_string();
        let content = fs::read_to_string(&path)?;
        let Some(root) = parse_xml_tree(&content)? else {
            continue;
        };

        let name = first_text_by_name(&root, "Name").unwrap_or_else(|| stem.clone());
        let synonym = first_descendant(&root, "Synonym").and_then(|syn| {
            first_text_by_name(syn, "content").or_else(|| non_empty(&syn.text))
        });
        let comment = first_text_by_name(&root, "Comment").and_then(|c| non_empty(&c));

        let mut role = RoleRecord {
            name,
            synonym,
            comment,
            set_for_new_objects: false,
            set_for_attributes_by_default: false,
            independent_rights_of_child_objects: false,
            rights: Vec::new(),
        };

        let rights_path = roles_dir.join(&stem).join("Ext").join("Rights.xml");
        if rights_path.is_file() {
            let rights_content = fs::read_to_string(&rights_path)?;
            if let Some(rights_root) = parse_xml_tree(&rights_content)? {
                role.set_for_new_objects = bool_text(&rights_root, "setForNewObjects");
                role.set_for_attributes_by_default =
                    bool_text(&rights_root, "setForAttributesByDefault");
                role.independent_rights_of_child_objects =
                    bool_text(&rights_root, "independentRightsOfChildObjects");

                for object_node in rights_root.children.iter().filter(|c| c.name == "object") {
                    let Some(object_name) = direct_text(object_node, "name") else {
                        continue;
                    };
                    let object_name = object_name.trim().to_string();
                    if object_name.is_empty() {
                        continue;
                    }
                    let object_full_name_ru = normalize_object_name_to_ru(&object_name);

                    for right_node in object_node.children.iter().filter(|c| c.name == "right") {
                        let Some(right_name) = direct_text(right_node, "name") else {
                            continue;
                        };
                        let right_name = right_name.trim().to_string();
                        if right_name.is_empty() {
                            continue;
                        }
                        let value = direct_text(right_node, "value")
                            .map(|v| v.trim().eq_ignore_ascii_case("true"))
                            .unwrap_or(false);
                        let restriction = first_direct_child(right_node, "restrictionByCondition")
                            .and_then(|r| {
                                direct_text(r, "condition").or_else(|| non_empty(&r.text))
                            });
                        role.rights.push(RoleRightRecord {
                            object_name: object_name.clone(),
                            object_full_name_ru: object_full_name_ru.clone(),
                            right_name,
                            value,
                            restriction,
                        });
                    }
                }
            }
        }
        result.push(role);
        if result.len() % 25 == 0 {
            println!("log=Извлечено ролей из XML: {}", result.len());
        }
    }
    Ok(result)
}

pub fn extract_object_uuid(object_dir: &Path) -> Result<Option<String>> {
    let xml_path = object_xml_path(object_dir);
    let Some(path) = xml_path else {
        return Ok(None);
    };
    let content = fs::read_to_string(path)?;
    let Some(root) = parse_xml_tree(&content)? else {
        return Ok(None);
    };
    Ok(extract_uuid_from_mdo_root(&root))
}

pub fn extract_enum_values(object_dir: &Path, object_id: i64, object_full_name: &str) -> Result<Vec<EnumValueRecord>> {
    let _ = (object_id, object_full_name);
    let Some(path) = object_xml_path(object_dir) else {
        return Ok(Vec::new());
    };
    let content = fs::read_to_string(path)?;
    let Some(root) = parse_xml_tree(&content)? else {
        return Ok(Vec::new());
    };
    let Some(child_objects) = first_direct_child(&root, "ChildObjects")
        .or_else(|| first_descendant(&root, "ChildObjects"))
    else {
        return Ok(Vec::new());
    };
    let mut values = Vec::new();
    for child in child_objects.children.iter().filter(|c| c.name == "EnumValue") {
        let Some(props) = first_direct_child(child, "Properties") else {
            continue;
        };
        let value_name = direct_text(props, "Name").unwrap_or_default();
        if value_name.is_empty() {
            continue;
        }
        values.push(EnumValueRecord {
            value_name,
            uuid: node_attr(child, "uuid").map(str::to_string),
        });
    }
    Ok(values)
}

pub fn extract_predefined_items(object_dir: &Path) -> Result<Vec<PredefinedItemRecord>> {
    let path = object_dir.join("Ext").join("Predefined.xml");
    if !path.is_file() {
        return Ok(Vec::new());
    }
    let content = fs::read_to_string(path)?;
    let Some(root) = parse_xml_tree(&content)? else {
        return Ok(Vec::new());
    };
    let mut items = Vec::new();
    collect_predefined_items(&root, &mut items);
    Ok(items)
}

pub fn extract_http_service(object_dir: &Path) -> Result<Vec<HttpUrlTemplateRecord>> {
    let Some(path) = object_xml_path(object_dir) else {
        return Ok(Vec::new());
    };
    let content = fs::read_to_string(path)?;
    let Some(root) = parse_xml_tree(&content)? else {
        return Ok(Vec::new());
    };
    let Some(mdo) = find_mdo_root(&root) else {
        return Ok(Vec::new());
    };
    let Some(child_objects) = first_direct_child(mdo, "ChildObjects") else {
        return Ok(Vec::new());
    };
    let mut templates = Vec::new();
    for template_node in child_objects.children.iter().filter(|c| c.name == "URLTemplate") {
        let Some(props) = first_direct_child(template_node, "Properties") else {
            continue;
        };
        let template_name = direct_text(props, "Name").unwrap_or_default();
        if template_name.is_empty() {
            continue;
        }
        let template_path = direct_text(props, "Template");
        let mut methods = Vec::new();
        if let Some(method_container) = first_direct_child(template_node, "ChildObjects") {
            for method_node in method_container.children.iter().filter(|c| c.name == "Method") {
                let Some(mprops) = first_direct_child(method_node, "Properties") else {
                    continue;
                };
                let method_name = direct_text(mprops, "Name").unwrap_or_default();
                if method_name.is_empty() {
                    continue;
                }
                methods.push(HttpMethodRecord {
                    method_name,
                    http_method: direct_text(mprops, "HTTPMethod"),
                    handler: direct_text(mprops, "Handler").filter(|h| !h.is_empty()),
                    uuid: node_attr(method_node, "uuid").map(str::to_string),
                });
            }
        }
        templates.push(HttpUrlTemplateRecord {
            template_name,
            template_path,
            uuid: node_attr(template_node, "uuid").map(str::to_string),
            methods,
        });
    }
    Ok(templates)
}

fn object_xml_path(object_dir: &Path) -> Option<PathBuf> {
    let parent = object_dir.parent()?;
    let name = object_dir.file_name()?.to_string_lossy();
    let path = parent.join(format!("{name}.xml"));
    path.is_file().then_some(path)
}

fn extract_uuid_from_mdo_root(root: &XmlNode) -> Option<String> {
    for child in &root.children {
        if MDO_ROOT_TAGS.contains(&child.name.as_str()) {
            return node_attr(child, "uuid").map(str::to_string);
        }
    }
    None
}

fn find_mdo_root(root: &XmlNode) -> Option<&XmlNode> {
    root.children
        .iter()
        .find(|c| MDO_ROOT_TAGS.contains(&c.name.as_str()))
}

fn collect_predefined_items(node: &XmlNode, items: &mut Vec<PredefinedItemRecord>) {
    for child in &node.children {
        if child.name == "Item" {
            let item_name = direct_text(child, "Name").unwrap_or_default();
            if !item_name.is_empty() {
                items.push(PredefinedItemRecord {
                    item_name,
                    uuid: node_attr(child, "id")
                        .or_else(|| node_attr(child, "uuid"))
                        .map(str::to_string),
                });
            }
        }
        collect_predefined_items(child, items);
    }
}

fn collect_form_elements(node: &XmlNode, parent_name: Option<&str>, elements: &mut Vec<FormElementRecord>) {
    let name = node_attr(node, "name");
    let id = node_attr(node, "id");
    if let (Some(name), Some(id)) = (name, id) {
        if !name.is_empty() && !id.is_empty() && node.name != "Form" {
            let data_path = direct_text(node, "DataPath");
            elements.push(FormElementRecord {
                element_name: name.to_string(),
                element_type: node.name.clone(),
                data_path,
                parent_name: parent_name.map(str::to_string),
            });
        }
    }
    let next_parent = node_attr(node, "name").map(str::to_string);
    for child in &node.children {
        collect_form_elements(child, next_parent.as_deref().or(parent_name), elements);
    }
}

fn normalize_object_name_to_ru(object_name: &str) -> Option<String> {
    let (class_en, rest) = object_name.split_once('.')?;
    if rest.is_empty() {
        return None;
    }
    RIGHT_OBJECT_CLASS_RU
        .iter()
        .find(|(en, _)| *en == class_en)
        .map(|(_, ru)| format!("{ru}.{rest}"))
}

fn bool_text(node: &XmlNode, name: &str) -> bool {
    direct_text(node, name)
        .map(|v| v.trim().eq_ignore_ascii_case("true"))
        .unwrap_or(false)
}

fn non_empty(value: &str) -> Option<String> {
    let trimmed = value.trim();
    if trimmed.is_empty() {
        None
    } else {
        Some(trimmed.to_string())
    }
}

fn parse_xml_tree(content: &str) -> Result<Option<XmlNode>> {
    let mut reader = Reader::from_str(content);
    reader.config_mut().trim_text(true);
    let mut buf = Vec::new();
    let mut stack: Vec<XmlNode> = Vec::new();
    let mut root: Option<XmlNode> = None;

    loop {
        match reader.read_event_into(&mut buf)? {
            Event::Start(e) => {
                stack.push(XmlNode {
                    name: local_name(e.name().as_ref()),
                    text: String::new(),
                    children: Vec::new(),
                    attrs: collect_attrs(&e),
                });
            }
            Event::Empty(e) => {
                let node = XmlNode {
                    name: local_name(e.name().as_ref()),
                    text: String::new(),
                    children: Vec::new(),
                    attrs: collect_attrs(&e),
                };
                if let Some(parent) = stack.last_mut() {
                    parent.children.push(node);
                } else {
                    root = Some(node);
                }
            }
            Event::Text(e) => {
                if let Some(current) = stack.last_mut() {
                    let text = e.unescape().map(|s| s.into_owned()).unwrap_or_default();
                    if !text.trim().is_empty() {
                        if !current.text.is_empty() {
                            current.text.push(' ');
                        }
                        current.text.push_str(text.trim());
                    }
                }
            }
            Event::End(_) => {
                if let Some(node) = stack.pop() {
                    if let Some(parent) = stack.last_mut() {
                        parent.children.push(node);
                    } else {
                        root = Some(node);
                    }
                }
            }
            Event::Eof => break,
            _ => {}
        }
        buf.clear();
    }

    Ok(root)
}

fn parse_child_objects(
    child_objects: &XmlNode,
    object_id: i64,
    object_full_name: &str,
    container_path: Option<&str>,
    structure: &mut MetadataStructure,
) {
    for child in &child_objects.children {
        match child.name.as_str() {
            "Attribute" => save_typed_field(
                child,
                object_id,
                object_full_name,
                container_path,
                "Реквизит",
                structure,
            ),
            "Dimension" => save_typed_field(
                child,
                object_id,
                object_full_name,
                container_path,
                "Измерение",
                structure,
            ),
            "Resource" => save_typed_field(
                child,
                object_id,
                object_full_name,
                container_path,
                "Ресурс",
                structure,
            ),
            "TabularSection" => save_tabular_section(child, object_id, object_full_name, structure),
            _ => {}
        }
    }
}

fn save_tabular_section(
    tabular_section: &XmlNode,
    object_id: i64,
    object_full_name: &str,
    structure: &mut MetadataStructure,
) {
    let Some(name) = field_name(tabular_section) else {
        return;
    };
    if name.is_empty() {
        return;
    }

    structure.fields.push(MetadataFieldRecord {
        object_id,
        object_full_name: object_full_name.to_string(),
        container_path: None,
        field_kind: "ТабличнаяЧасть".to_string(),
        field_name: name.clone(),
        full_path: name.clone(),
        type_name: None,
        target_full_name: None,
    });

    if let Some(child_objects) = first_direct_child(tabular_section, "ChildObjects") {
        parse_child_objects(
            child_objects,
            object_id,
            object_full_name,
            Some(&name),
            structure,
        );
    }
}

fn save_typed_field(
    field: &XmlNode,
    object_id: i64,
    object_full_name: &str,
    container_path: Option<&str>,
    field_kind: &str,
    structure: &mut MetadataStructure,
) {
    let Some(name) = field_name(field) else {
        return;
    };
    if name.is_empty() {
        return;
    }

    let full_path = field_path(container_path, &name);
    let type_names = type_names(field);
    if type_names.is_empty() {
        structure.fields.push(MetadataFieldRecord {
            object_id,
            object_full_name: object_full_name.to_string(),
            container_path: container_path.map(str::to_string),
            field_kind: field_kind.to_string(),
            field_name: name,
            full_path,
            type_name: None,
            target_full_name: None,
        });
        return;
    }

    for type_name in type_names {
        let target_full_name = target_full_name(&type_name);
        structure.fields.push(MetadataFieldRecord {
            object_id,
            object_full_name: object_full_name.to_string(),
            container_path: container_path.map(str::to_string),
            field_kind: field_kind.to_string(),
            field_name: name.clone(),
            full_path: full_path.clone(),
            type_name: Some(type_name.clone()),
            target_full_name: target_full_name.clone(),
        });
        if let Some(target) = target_full_name {
            structure.dependencies.push(MetadataDependencyRecord {
                source_object_id: object_id,
                source_full_name: object_full_name.to_string(),
                target_full_name: target,
                relation_kind: relation_kind(field_kind, container_path),
                source_path: full_path.clone(),
                type_name: Some(type_name),
            });
        }
    }
}

fn relation_kind(field_kind: &str, container_path: Option<&str>) -> String {
    match container_path {
        Some(path) if !path.is_empty() => format!("ТЧ.{}", path),
        _ => field_kind.to_string(),
    }
}

fn field_path(container_path: Option<&str>, field_name: &str) -> String {
    match container_path {
        Some(path) if !path.is_empty() => format!("{}.{}", path, field_name),
        _ => field_name.to_string(),
    }
}

fn field_name(field: &XmlNode) -> Option<String> {
    let properties = first_direct_child(field, "Properties")?;
    let value = direct_text(properties, "Name")?;
    Some(value.trim().to_string())
}

fn type_names(field: &XmlNode) -> Vec<String> {
    let Some(properties) = first_direct_child(field, "Properties") else {
        return Vec::new();
    };
    let Some(type_node) = first_direct_child(properties, "Type") else {
        return Vec::new();
    };
    let mut result = Vec::new();
    collect_type_tags(type_node, &mut result);
    result.sort();
    result.dedup();
    result
}

fn collect_type_tags(root: &XmlNode, result: &mut Vec<String>) {
    for child in &root.children {
        if child.name == "Type" || child.name == "TypeSet" {
            let value = child.text.trim();
            if !value.is_empty() {
                result.push(value.to_string());
            }
        } else {
            collect_type_tags(child, result);
        }
    }
}

fn target_full_name(type_name: &str) -> Option<String> {
    let value = type_name
        .trim()
        .strip_prefix("cfg:")
        .unwrap_or(type_name.trim());
    let (prefix, object_name) = value.split_once('.')?;
    if object_name.is_empty() {
        return None;
    }
    let ru_type = match prefix {
        "CatalogRef" => "Справочник",
        "DocumentRef" => "Документ",
        "EnumRef" => "Перечисление",
        "InformationRegisterRecord" | "InformationRegisterRecordSet" => "РегистрСведений",
        "AccumulationRegisterRecordSet" => "РегистрНакопления",
        "AccountingRegisterRecordSet" => "РегистрБухгалтерии",
        "CalculationRegisterRecordSet" => "РегистрРасчетов",
        "ChartOfAccountsRef" => "ПланСчетов",
        "ChartOfCharacteristicTypesRef" => "ПланВидовХарактеристик",
        "ChartOfCalculationTypesRef" => "ПланВидовРасчета",
        "BusinessProcessRef" => "БизнесПроцесс",
        "TaskRef" => "Задача",
        "ExchangePlanRef" => "ПланОбмена",
        "DefinedType" => "ОпределяемыйТип",
        _ => return None,
    };
    Some(format!("{}.{}", ru_type, object_name))
}

fn first_direct_child<'a>(parent: &'a XmlNode, name: &str) -> Option<&'a XmlNode> {
    parent.children.iter().find(|child| child.name == name)
}

fn first_descendant<'a>(parent: &'a XmlNode, name: &str) -> Option<&'a XmlNode> {
    for child in &parent.children {
        if child.name == name {
            return Some(child);
        }
        if let Some(found) = first_descendant(child, name) {
            return Some(found);
        }
    }
    None
}

fn direct_text(parent: &XmlNode, name: &str) -> Option<String> {
    first_direct_child(parent, name).map(|child| child.text.clone())
}

fn first_text_by_name(parent: &XmlNode, name: &str) -> Option<String> {
    for child in &parent.children {
        if child.name == name && !child.text.trim().is_empty() {
            return Some(child.text.trim().to_string());
        }
        if let Some(value) = first_text_by_name(child, name) {
            return Some(value);
        }
    }
    None
}

fn first_text_containing(parent: &XmlNode, token: &str) -> Option<String> {
    let token = token.to_lowercase();
    for child in &parent.children {
        if child.name.to_lowercase().contains(&token) && !child.text.trim().is_empty() {
            return Some(child.text.trim().to_string());
        }
        if let Some(value) = first_text_containing(child, &token) {
            return Some(value);
        }
    }
    None
}

fn collect_form_handlers(parent: &XmlNode, handlers: &mut Vec<String>) {
    if parent.name.to_lowercase().contains("handler") && !parent.text.trim().is_empty() {
        handlers.push(format!(
            "{{\"event\":\"{}\",\"handler\":\"{}\"}}",
            json_escape(&parent.name),
            json_escape(parent.text.trim()),
        ));
    }
    for child in &parent.children {
        collect_form_handlers(child, handlers);
    }
}

fn collect_sources(parent: &XmlNode, sources: &mut Vec<String>) {
    if parent.name.to_lowercase().contains("source") && !parent.text.trim().is_empty() {
        sources.push(parent.text.trim().to_string());
    }
    for child in &parent.children {
        collect_sources(child, sources);
    }
}

fn split_handler(handler: &str) -> (String, String) {
    let normalized = handler
        .trim()
        .strip_prefix("cfg:")
        .unwrap_or(handler.trim());
    if let Some((module, proc_name)) = normalized.rsplit_once('.') {
        (module.to_string(), proc_name.to_string())
    } else {
        (String::new(), normalized.to_string())
    }
}

fn json_array(items: &[String]) -> String {
    if items
        .iter()
        .all(|item| item.starts_with('{') && item.ends_with('}'))
    {
        format!("[{}]", items.join(","))
    } else {
        let escaped = items
            .iter()
            .map(|item| format!("\"{}\"", json_escape(item)))
            .collect::<Vec<_>>();
        format!("[{}]", escaped.join(","))
    }
}

fn json_escape(value: &str) -> String {
    value
        .replace('\\', "\\\\")
        .replace('"', "\\\"")
        .replace('\n', "\\n")
        .replace('\r', "\\r")
}

fn emit_file_queue(stage: &str, started_at: Instant, queue: &[ScanQueueEntry], processed: usize) {
    const PAGE_SIZE: usize = 20;
    let total = queue.len();
    let page = if total == 0 {
        0
    } else {
        processed.min(total.saturating_sub(1)) / PAGE_SIZE
    };
    let start = page * PAGE_SIZE;
    let end = (start + PAGE_SIZE).min(total);
    let items = queue[start..end]
        .iter()
        .map(|entry| format!("\"{}\"", json_escape(&entry.full_name)))
        .collect::<Vec<_>>()
        .join(",");
    let elapsed_ms = started_at.elapsed().as_millis();
    println!(
        "file_queue={{\"stage\":\"{}\",\"elapsedMs\":{},\"elapsed\":\"{}\",\"processed\":{},\"total\":{},\"page\":{},\"pageSize\":{},\"items\":[{}]}}",
        json_escape(stage),
        elapsed_ms,
        json_escape(&format_elapsed(elapsed_ms as u64)),
        processed,
        total,
        page + 1,
        PAGE_SIZE,
        items
    );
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

fn collect_attrs(e: &BytesStart<'_>) -> HashMap<String, String> {
    let mut attrs = HashMap::new();
    for attr in e.attributes().flatten() {
        let key = local_name(attr.key.as_ref());
        let value = attr
            .unescape_value()
            .map(|v| v.into_owned())
            .unwrap_or_default();
        if !key.is_empty() && !value.is_empty() {
            attrs.insert(key, value);
        }
    }
    attrs
}

fn node_attr<'a>(node: &'a XmlNode, key: &str) -> Option<&'a str> {
    node.attrs.get(key).map(String::as_str)
}

fn local_name(name: &[u8]) -> String {
    let value = String::from_utf8_lossy(name);
    value
        .rsplit_once(':')
        .map(|(_, local)| local.to_string())
        .unwrap_or_else(|| value.to_string())
}

fn collect_modules(obj_dir: &Path, object_type: &str) -> Vec<PartialModule> {
    let mut modules = Vec::new();

    match object_type {
        "Documents"
        | "Catalogs"
        | "ExchangePlans"
        | "ChartsOfAccounts"
        | "ChartsOfCharacteristicTypes"
        | "ChartsOfCalculationTypes"
        | "BusinessProcesses"
        | "Tasks" => {
            push_module_if_exists(
                &mut modules,
                obj_dir,
                "Manager",
                None,
                &[
                    "Ext/ManagerModule.bsl",
                    "ManagerModule.bsl",
                    "Ext/ManagerModule.bin",
                    "ManagerModule.bin",
                ],
            );
            push_module_if_exists(
                &mut modules,
                obj_dir,
                "Object",
                None,
                &[
                    "Ext/ObjectModule.bsl",
                    "ObjectModule.bsl",
                    "Ext/ObjectModule.bin",
                    "ObjectModule.bin",
                ],
            );
        }
        "InformationRegisters"
        | "AccumulationRegisters"
        | "AccountingRegisters"
        | "CalculationRegisters"
        | "DocumentJournals"
        | "FilterCriteria"
        | "SettingsStorages" => {
            push_module_if_exists(
                &mut modules,
                obj_dir,
                "Manager",
                None,
                &[
                    "Ext/ManagerModule.bsl",
                    "ManagerModule.bsl",
                    "Ext/ManagerModule.bin",
                    "ManagerModule.bin",
                ],
            );
            push_module_if_exists(
                &mut modules,
                obj_dir,
                "RecordSet",
                None,
                &[
                    "Ext/RecordSetModule.bsl",
                    "RecordSetModule.bsl",
                    "Ext/RecordSetModule.bin",
                    "RecordSetModule.bin",
                ],
            );
        }
        "Reports" | "DataProcessors" => {
            push_module_if_exists(
                &mut modules,
                obj_dir,
                "Manager",
                None,
                &[
                    "Ext/ManagerModule.bsl",
                    "ManagerModule.bsl",
                    "Ext/ManagerModule.bin",
                    "ManagerModule.bin",
                ],
            );
            push_module_if_exists(
                &mut modules,
                obj_dir,
                "Module",
                None,
                &[
                    "Ext/Module.bsl",
                    "Module.bsl",
                    "Ext/Module.bin",
                    "Module.bin",
                ],
            );
        }
        "WebServices" | "HTTPServices" | "CommonModules" => {
            push_module_if_exists(
                &mut modules,
                obj_dir,
                "Module",
                None,
                &[
                    "Ext/Module.bsl",
                    "Module.bsl",
                    "Ext/Module.bin",
                    "Module.bin",
                ],
            );
        }
        "CommonForms" => {
            push_module_if_exists(
                &mut modules,
                obj_dir,
                "Module",
                None,
                &[
                    "Ext/Form/Module.bsl",
                    "Ext/Module.bsl",
                    "Module.bsl",
                    "Ext/Form.bin",
                ],
            );
        }
        "CommonCommands" => {
            push_module_if_exists(
                &mut modules,
                obj_dir,
                "Module",
                None,
                &[
                    "Ext/CommandModule.bsl",
                    "CommandModule.bsl",
                    "Ext/CommandModule.bin",
                    "CommandModule.bin",
                ],
            );
        }
        _ => {}
    }

    let forms_dir = obj_dir.join("Forms");
    if forms_dir.exists() {
        if let Ok(entries) = fs::read_dir(&forms_dir) {
            for entry in entries.flatten() {
                let form_dir = entry.path();
                if !form_dir.is_dir() {
                    continue;
                }
                let form_name = form_dir
                    .file_name()
                    .unwrap_or_default()
                    .to_string_lossy()
                    .to_string();
                push_module_if_exists(
                    &mut modules,
                    &form_dir,
                    "Form",
                    Some(form_name),
                    &[
                        "Ext/Form/Module.bsl",
                        "Ext/Module.bsl",
                        "Module.bsl",
                        "Ext/Form.bin",
                    ],
                );
            }
        }
    }

    let commands_dir = obj_dir.join("Commands");
    if commands_dir.exists() {
        if let Ok(entries) = fs::read_dir(&commands_dir) {
            for entry in entries.flatten() {
                let command_dir = entry.path();
                if !command_dir.is_dir() {
                    continue;
                }
                let command_name = command_dir
                    .file_name()
                    .unwrap_or_default()
                    .to_string_lossy()
                    .to_string();
                push_module_if_exists(
                    &mut modules,
                    &command_dir,
                    "Command",
                    Some(command_name),
                    &[
                        "Ext/CommandModule.bsl",
                        "CommandModule.bsl",
                        "Ext/CommandModule.bin",
                        "CommandModule.bin",
                    ],
                );
            }
        }
    }

    modules
}

fn push_module_if_exists(
    modules: &mut Vec<PartialModule>,
    base_dir: &Path,
    module_type: &str,
    module_name: Option<String>,
    relative_paths: &[&str],
) {
    for relative_path in relative_paths {
        let bsl_path = base_dir.join(relative_path);
        if !bsl_path.is_file() {
            continue;
        }
        if let Ok(source) = read_module_source(&bsl_path) {
            modules.push(PartialModule {
                module_type: module_type.to_string(),
                module_name: module_name.clone(),
                file_path: bsl_path.to_string_lossy().to_string(),
                source_code: source,
            });
        }
        return;
    }
}

fn read_module_source(path: &Path) -> Result<String, std::io::Error> {
    if path
        .extension()
        .and_then(|ext| ext.to_str())
        .is_some_and(|ext| ext.eq_ignore_ascii_case("bin"))
    {
        extract_module_text_from_bin(path)
    } else {
        fs::read_to_string(path)
    }
}

fn extract_module_text_from_bin(path: &Path) -> Result<String, std::io::Error> {
    let buffer = fs::read(path)?;
    if buffer.len() <= BIN_OFFSET_END_ADDRESS {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "Form.bin is too small",
        ));
    }

    let check = read_hex(
        &buffer,
        BIN_ADDRESS_BLOCK_1 + BIN_HEX_SIZE * 2 + 2,
        BIN_HEX_SIZE,
    );
    if check != BIN_SPECIAL_HEX {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "BSL block marker not found",
        ));
    }

    let last_block3 = read_hex(
        &buffer,
        BIN_ADDRESS_BLOCK_3 + BIN_HEX_SIZE * 2 + 2,
        BIN_HEX_SIZE,
    );
    let (start, end) = if last_block3 == BIN_SPECIAL_HEX {
        let start = BIN_ADDRESS_BLOCK_4 + BIN_HEX_SIZE * 3 + 2;
        let hex_value = read_hex(
            &buffer,
            BIN_ADDRESS_BLOCK_4 + BIN_HEX_SIZE + 1,
            BIN_HEX_SIZE,
        );
        let end = usize::from_str_radix(&hex_value, 16).unwrap_or(0) + BIN_OFFSET_END_ADDRESS;
        (start, end)
    } else {
        let hex_value = read_hex(
            &buffer,
            BIN_ADDRESS_BLOCK_3 + BIN_HEX_SIZE + 1,
            BIN_HEX_SIZE,
        );
        let start = usize::from_str_radix(&hex_value, 16).unwrap_or(0)
            + BIN_OFFSET_END_ADDRESS
            + BIN_HEX_SIZE * 3
            + 2;
        let end = usize::from_str_radix(&last_block3, 16).unwrap_or(0);
        (start, end)
    };

    if start >= end || end > buffer.len() {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "Invalid BSL block range",
        ));
    }

    let bytes = &buffer[start..end];
    let utf8 = String::from_utf8_lossy(bytes).into_owned();
    let decoded = if looks_like_mojibake(&utf8) {
        let (text, _, _) = WINDOWS_1251.decode(bytes);
        text.into_owned()
    } else {
        utf8
    };
    Ok(decoded.replace('\u{FEFF}', "").replace('\0', ""))
}

fn read_hex(buffer: &[u8], offset: usize, length: usize) -> String {
    if offset + length > buffer.len() {
        return String::new();
    }
    String::from_utf8_lossy(&buffer[offset..offset + length]).to_lowercase()
}

fn looks_like_mojibake(text: &str) -> bool {
    let mut cyrillic = 0;
    let mut cjk = 0;
    let mut replacement = 0;
    for ch in text.chars() {
        if ('\u{0400}'..='\u{04FF}').contains(&ch) {
            cyrillic += 1;
        }
        if ('\u{4E00}'..='\u{9FFF}').contains(&ch) {
            cjk += 1;
        }
        if ch == '\u{FFFD}' {
            replacement += 1;
        }
    }
    replacement > 0 || cjk > cyrillic
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::Path;

    #[test]
    fn extract_http_service_from_fixture() {
        let fixture = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../vendor/bsl-analyzer/crates/bsl-metadata/fixtures/designer/HTTPServices/HTTPСервис1");
        let templates = extract_http_service(&fixture).expect("http parse");
        assert!(!templates.is_empty());
        assert_eq!(templates[0].template_name, "URLTemplate1");
        assert!(!templates[0].methods.is_empty());
    }

    #[test]
    fn extract_object_uuid_from_document_fixture() {
        let fixture = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../vendor/bsl-analyzer/crates/bsl-metadata/fixtures/designer/Documents/Документ1");
        let uuid = extract_object_uuid(&fixture).expect("uuid");
        assert!(uuid.is_some());
        assert!(uuid.unwrap().contains('-'));
    }

    #[test]
    fn extract_form_elements_from_fixture() {
        let form_path = Path::new(env!("CARGO_MANIFEST_DIR")).join(
            "../vendor/bsl-analyzer/crates/bsl-metadata/fixtures/designer/Documents/Документ1/Forms/ФормаДокумента/Ext/Form.xml",
        );
        let content = fs::read_to_string(form_path).expect("read form");
        let root = parse_xml_tree(&content).expect("parse").expect("root");
        let mut elements = Vec::new();
        collect_form_elements(&root, None, &mut elements);
        assert!(elements.iter().any(|e| e.element_name == "Номер"));
        assert!(elements.iter().any(|e| e.data_path.as_deref() == Some("Объект.Number")));
    }
}
