use crate::models::{CodeElementRecord, FunctionRecord};
use syntax::ast::{AstNode, FunctionDef, ProcedureDef};
use syntax::{SyntaxKind, SyntaxNode, SyntaxToken, TextRange};

pub struct ParsedModule {
    pub functions: Vec<FunctionRecord>,
    pub elements: Vec<RawElement>,
}

pub struct RawElement {
    pub function_index: usize,
    pub element_name: String,
    pub element_type: String,
    pub start_line: i64,
    pub end_line: Option<i64>,
    pub element_text: Option<String>,
    pub owner_name: Option<String>,
    pub owner_type: Option<String>,
}

struct FunctionSpan {
    range: TextRange,
}

struct OwnerFrame {
    name: String,
    kind: String,
    range: TextRange,
}

pub fn analyze(module_id: i64, source: &str) -> ParsedModule {
    let parse = parser::parse_with_shared_cache(source);
    let root = parse.syntax_node();
    let line_index = LineIndex::new(source);

    let mut functions: Vec<FunctionRecord> = Vec::new();
    let mut elements: Vec<RawElement> = Vec::new();
    let mut spans: Vec<FunctionSpan> = Vec::new();

    for node in root.children() {
        match node.kind() {
            SyntaxKind::PROCEDURE_DEF => {
                if let Some(proc_def) = ProcedureDef::cast(node.clone()) {
                    push_ast_function(
                        &mut functions,
                        &mut spans,
                        module_id,
                        source,
                        &line_index,
                        proc_def.syntax(),
                        proc_def.name_or_keyword(),
                        "Процедура",
                    );
                }
            }
            SyntaxKind::FUNCTION_DEF => {
                if let Some(func_def) = FunctionDef::cast(node.clone()) {
                    push_ast_function(
                        &mut functions,
                        &mut spans,
                        module_id,
                        source,
                        &line_index,
                        func_def.syntax(),
                        func_def.name_or_keyword(),
                        "Функция",
                    );
                }
            }
            _ => {}
        }
    }

    for (function_index, span) in spans.iter().enumerate() {
        if let Some(function_node) = covering_node(&root, span.range) {
            collect_elements(
                &function_node,
                function_index,
                source,
                &line_index,
                &mut elements,
            );
        }
    }

    ParsedModule {
        functions,
        elements,
    }
}

fn push_ast_function(
    functions: &mut Vec<FunctionRecord>,
    spans: &mut Vec<FunctionSpan>,
    module_id: i64,
    source: &str,
    line_index: &LineIndex,
    node: &SyntaxNode,
    name: Option<SyntaxToken>,
    function_type: &str,
) {
    let Some(name) = name else {
        return;
    };
    let range = node.text_range();
    let start = usize::from(range.start());
    let end = usize::from(range.end()).min(source.len());
    if start >= end || !source.is_char_boundary(start) || !source.is_char_boundary(end) {
        return;
    }

    functions.push(FunctionRecord {
        module_id,
        function_type: function_type.to_string(),
        function_name: name.text().to_string(),
        function_text: source[start..end].to_string(),
        start_line: line_index.line_1based(start),
        end_line: line_index.line_1based(end.saturating_sub(1)),
    });
    spans.push(FunctionSpan { range });
}

fn covering_node(root: &SyntaxNode, range: TextRange) -> Option<SyntaxNode> {
    root.children().find(|node| node.text_range() == range)
}

fn collect_elements(
    function_node: &SyntaxNode,
    function_index: usize,
    source: &str,
    line_index: &LineIndex,
    elements: &mut Vec<RawElement>,
) {
    let mut owners: Vec<OwnerFrame> = Vec::new();

    for event in function_node.preorder() {
        match event {
            syntax::WalkEvent::Enter(node) => match node.kind() {
                SyntaxKind::FOR_STMT | SyntaxKind::FOR_EACH_STMT | SyntaxKind::WHILE_STMT => {
                    let element_type = loop_element_type(&node);
                    let name = format!(
                        "Цикл{}",
                        owners.iter().filter(|o| o.kind.starts_with("Цикл")).count() + 1
                    );
                    push_structural_element(
                        elements,
                        function_index,
                        &node,
                        source,
                        line_index,
                        &name,
                        &element_type,
                        owners.last(),
                    );
                    owners.push(OwnerFrame {
                        name,
                        kind: element_type,
                        range: node.text_range(),
                    });
                }
                SyntaxKind::TRY_STMT => {
                    let name = format!(
                        "Транзакция{}",
                        owners.iter().filter(|o| o.kind == "Транзакция").count() + 1
                    );
                    owners.push(OwnerFrame {
                        name,
                        kind: "Транзакция".to_string(),
                        range: node.text_range(),
                    });
                }
                SyntaxKind::CALL_EXPR => {
                    if let Some(call_name) = call_name(&node) {
                        if !is_keyword(&call_name) {
                            elements.push(RawElement {
                                function_index,
                                element_name: call_name,
                                element_type: "ВызовФункции".to_string(),
                                start_line: line_index
                                    .line_1based(usize::from(node.text_range().start())),
                                end_line: None,
                                element_text: line_index
                                    .line_text(source, usize::from(node.text_range().start()))
                                    .map(str::trim)
                                    .map(str::to_string),
                                owner_name: owners.last().map(|o| o.name.clone()),
                                owner_type: owners.last().map(|o| o.kind.clone()),
                            });
                        }
                    }
                }
                SyntaxKind::NEW_EXPR => {
                    if is_new_query(&node) {
                        let name = "Запрос".to_string();
                        push_structural_element(
                            elements,
                            function_index,
                            &node,
                            source,
                            line_index,
                            &name,
                            "Запрос",
                            owners.last(),
                        );
                    } else if is_new_data_lock(&node) {
                        let name = "Блокировка".to_string();
                        push_structural_element(
                            elements,
                            function_index,
                            &node,
                            source,
                            line_index,
                            &name,
                            "Блокировка",
                            owners.last(),
                        );
                    }
                }
                _ => {}
            },
            syntax::WalkEvent::Leave(node) => {
                if matches!(
                    node.kind(),
                    SyntaxKind::FOR_STMT
                        | SyntaxKind::FOR_EACH_STMT
                        | SyntaxKind::WHILE_STMT
                        | SyntaxKind::TRY_STMT
                ) {
                    if owners
                        .last()
                        .is_some_and(|owner| owner.range == node.text_range())
                    {
                        owners.pop();
                    }
                }
            }
        }
    }
}

fn push_structural_element(
    elements: &mut Vec<RawElement>,
    function_index: usize,
    node: &SyntaxNode,
    source: &str,
    line_index: &LineIndex,
    name: &str,
    element_type: &str,
    owner: Option<&OwnerFrame>,
) {
    let range = node.text_range();
    let start = usize::from(range.start());
    let end = usize::from(range.end()).saturating_sub(1);
    elements.push(RawElement {
        function_index,
        element_name: name.to_string(),
        element_type: element_type.to_string(),
        start_line: line_index.line_1based(start),
        end_line: Some(line_index.line_1based(end)),
        element_text: line_index
            .line_text(source, start)
            .map(str::trim)
            .map(str::to_string),
        owner_name: owner.map(|o| o.name.clone()),
        owner_type: owner.map(|o| o.kind.clone()),
    });
}

fn loop_element_type(node: &SyntaxNode) -> String {
    if node.kind() == SyntaxKind::WHILE_STMT {
        let text = node.text().to_string().to_lowercase();
        if text.contains(".следующий(") || text.contains(".next(") {
            return "ЦиклЗапроса".to_string();
        }
    }
    "ЦиклНезависимый".to_string()
}

fn call_name(node: &SyntaxNode) -> Option<String> {
    let callee = node
        .children()
        .find(|child| child.kind() != SyntaxKind::ARG_LIST)?;

    callee
        .descendants_with_tokens()
        .filter_map(|it| it.into_token())
        .filter(|token| token.kind().is_name_token())
        .last()
        .map(|token| token.text().to_string())
}

fn is_new_query(node: &SyntaxNode) -> bool {
    new_expr_type_name(node).is_some_and(|name| {
        matches!(
            name.to_lowercase().as_str(),
            "запрос" | "query" | "схемазапроса" | "queryschema"
        )
    })
}

fn is_new_data_lock(node: &SyntaxNode) -> bool {
    new_expr_type_name(node).is_some_and(|name| {
        matches!(
            name.to_lowercase().as_str(),
            "блокировкаданных" | "datalock"
        )
    })
}

fn new_expr_type_name(node: &SyntaxNode) -> Option<String> {
    node.children_with_tokens()
        .filter_map(|it| it.into_token())
        .filter(|token| token.kind().is_name_token())
        .nth(1)
        .map(|token| token.text().to_string())
}

fn is_keyword(name: &str) -> bool {
    matches!(
        name.to_lowercase().as_str(),
        "если"
            | "иначе"
            | "иначеесли"
            | "конецесли"
            | "пока"
            | "конецпока"
            | "для"
            | "конецикла"
            | "попытка"
            | "исключение"
            | "конецпопытки"
            | "возврат"
            | "перейти"
            | "прервать"
            | "продолжить"
            | "новый"
            | "не"
            | "и"
            | "или"
            | "if"
            | "else"
            | "elsif"
            | "endif"
            | "while"
            | "endwhile"
            | "for"
            | "enddo"
            | "try"
            | "except"
            | "endtry"
            | "return"
            | "break"
            | "continue"
            | "new"
            | "not"
            | "and"
            | "or"
    )
}

struct LineIndex {
    starts: Vec<usize>,
}

impl LineIndex {
    fn new(source: &str) -> Self {
        let mut starts = vec![0];
        for (idx, byte) in source.bytes().enumerate() {
            if byte == b'\n' {
                starts.push(idx + 1);
            }
        }
        Self { starts }
    }

    fn line_1based(&self, offset: usize) -> i64 {
        let idx = match self.starts.binary_search(&offset) {
            Ok(idx) => idx,
            Err(idx) => idx.saturating_sub(1),
        };
        (idx + 1) as i64
    }

    fn line_text<'a>(&self, source: &'a str, offset: usize) -> Option<&'a str> {
        let idx = match self.starts.binary_search(&offset) {
            Ok(idx) => idx,
            Err(idx) => idx.checked_sub(1)?,
        };
        let start = *self.starts.get(idx)?;
        let end = self.starts.get(idx + 1).copied().unwrap_or(source.len());
        source
            .get(start..end)
            .map(|line| line.trim_end_matches(['\r', '\n']))
    }
}

pub fn to_code_elements(
    raw: &[RawElement],
    function_db_ids: &[i64],
    module_id: i64,
) -> Vec<CodeElementRecord> {
    raw.iter()
        .filter_map(|e| {
            let func_id = *function_db_ids.get(e.function_index)?;
            let func_name_placeholder = format!("func_{}", func_id);
            Some(CodeElementRecord {
                module_id,
                function_id: func_id,
                function_name: func_name_placeholder,
                element_name: e.element_name.clone(),
                element_type: e.element_type.clone(),
                owner_name: e.owner_name.clone(),
                owner_type: e.owner_type.clone(),
                start_line: e.start_line,
                end_line: e.end_line,
                element_text: e.element_text.clone(),
                called_function_id: None,
            })
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ast_parser_extracts_functions_calls_and_loops() {
        let source = r#"
Процедура Тест()
    Для Каждого Строка Из Таблица Цикл
        Результат = Справочники.Номенклатура.НайтиПоКоду(Строка.Код);
    КонецЦикла;
КонецПроцедуры
"#;

        let parsed = analyze(1, source);

        assert_eq!(parsed.functions.len(), 1);
        assert_eq!(parsed.functions[0].function_name, "Тест");
        assert_eq!(parsed.functions[0].function_type, "Процедура");

        assert!(parsed
            .elements
            .iter()
            .any(|e| e.element_type == "ЦиклНезависимый"));
        assert!(parsed.elements.iter().any(|e| {
            e.element_type == "ВызовФункции" && e.element_name == "НайтиПоКоду"
        }));
    }

    #[test]
    fn ast_parser_ignores_calls_in_comments() {
        let source = r#"
Функция Тест()
    // ЛожныйВызов()
    Возврат Истинно;
КонецФункции
"#;

        let parsed = analyze(1, source);

        assert_eq!(parsed.functions.len(), 1);
        assert!(!parsed
            .elements
            .iter()
            .any(|e| e.element_name == "ЛожныйВызов"));
    }
}
