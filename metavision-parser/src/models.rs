#[derive(Debug, Clone)]
pub struct ObjectRecord {
    pub object_type: String,
    pub object_name: String,
    pub full_name: String,
    pub config_version: Option<String>,
    pub uuid: Option<String>,
}

#[derive(Debug, Clone)]
pub struct ModuleRecord {
    pub object_id: i64,
    pub object_full_name: String,
    pub module_type: String,
    pub module_name: Option<String>,
    pub file_path: String,
    pub source_code: String,
}

#[derive(Debug)]
pub struct FunctionRecord {
    pub module_id: i64,
    pub function_type: String,
    pub function_name: String,
    pub function_text: String,
    pub start_line: i64,
    pub end_line: i64,
}

#[derive(Debug)]
pub struct CodeElementRecord {
    pub module_id: i64,
    pub function_id: i64,
    pub function_name: String,
    pub element_name: String,
    pub element_type: String,
    pub owner_name: Option<String>,
    pub owner_type: Option<String>,
    pub start_line: i64,
    pub end_line: Option<i64>,
    pub element_text: Option<String>,
    pub called_function_id: Option<i64>,
}

#[derive(Debug)]
pub struct MetadataFieldRecord {
    pub object_id: i64,
    pub object_full_name: String,
    pub container_path: Option<String>,
    pub field_kind: String,
    pub field_name: String,
    pub full_path: String,
    pub type_name: Option<String>,
    pub target_full_name: Option<String>,
}

#[derive(Debug)]
pub struct MetadataDependencyRecord {
    pub source_object_id: i64,
    pub source_full_name: String,
    pub target_full_name: String,
    pub relation_kind: String,
    pub source_path: String,
    pub type_name: Option<String>,
}
