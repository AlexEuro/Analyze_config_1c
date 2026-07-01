//! Minimal SARIF 2.1.0 export for diagnostics results.

use crate::diagnostics::{DiagnosticRecord, DiagnosticsAnalysisResult};
use serde::Serialize;

#[derive(Serialize)]
struct SarifDocument<'a> {
    #[serde(rename = "$schema")]
    schema: &'static str,
    version: &'static str,
    runs: Vec<SarifRun<'a>>,
}

#[derive(Serialize)]
struct SarifRun<'a> {
    tool: SarifTool,
    results: &'a [SarifResult<'a>],
}

#[derive(Serialize)]
struct SarifTool {
    driver: SarifDriver,
}

#[derive(Serialize)]
struct SarifDriver {
    name: &'static str,
    version: &'static str,
    rules: Vec<SarifRule>,
}

#[derive(Serialize)]
struct SarifRule {
    id: String,
    name: String,
    short_description: SarifText,
}

#[derive(Serialize)]
struct SarifText {
    text: String,
}

#[derive(Serialize)]
struct SarifResult<'a> {
    rule_id: &'a str,
    level: &'a str,
    message: SarifText,
    locations: Vec<SarifLocation<'a>>,
}

#[derive(Serialize)]
struct SarifLocation<'a> {
    physical_location: SarifPhysicalLocation<'a>,
}

#[derive(Serialize)]
struct SarifPhysicalLocation<'a> {
    artifact_location: SarifArtifactLocation<'a>,
    region: SarifRegion,
}

#[derive(Serialize)]
struct SarifArtifactLocation<'a> {
    uri: &'a str,
}

#[derive(Serialize)]
struct SarifRegion {
    start_line: u32,
    start_column: u32,
    end_line: u32,
    end_column: u32,
}

fn severity_to_level(severity: &str) -> &'static str {
    if severity.contains("Error") {
        "error"
    } else if severity.contains("Warning") {
        "warning"
    } else {
        "note"
    }
}

pub fn diagnostics_to_sarif(result: &DiagnosticsAnalysisResult) -> String {
    let mut rule_ids: Vec<String> = result
        .diagnostics
        .iter()
        .map(|d| d.code.clone())
        .collect::<std::collections::BTreeSet<_>>()
        .into_iter()
        .collect();

    let rules: Vec<SarifRule> = rule_ids
        .drain(..)
        .map(|id| SarifRule {
            name: id.clone(),
            short_description: SarifText { text: id.clone() },
            id,
        })
        .collect();

    let sarif_results: Vec<SarifResult<'_>> = result
        .diagnostics
        .iter()
        .map(|d| diagnostic_record_to_sarif(d))
        .collect();

    let doc = SarifDocument {
        schema: "https://json.schemastore.org/sarif-2.1.0.json",
        version: "2.1.0",
        runs: vec![SarifRun {
            tool: SarifTool {
                driver: SarifDriver {
                    name: "bsl-analyzer",
                    version: "0.2.48",
                    rules,
                },
            },
            results: &sarif_results,
        }],
    };

    serde_json::to_string_pretty(&doc).unwrap_or_else(|_| "{}".to_owned())
}

fn diagnostic_record_to_sarif(d: &DiagnosticRecord) -> SarifResult<'_> {
    SarifResult {
        rule_id: &d.code,
        level: severity_to_level(&d.severity),
        message: SarifText {
            text: d.message.clone(),
        },
        locations: vec![SarifLocation {
            physical_location: SarifPhysicalLocation {
                artifact_location: SarifArtifactLocation {
                    uri: &d.file_path,
                },
                region: SarifRegion {
                    start_line: d.start_line,
                    start_column: d.start_col,
                    end_line: d.end_line,
                    end_column: d.end_col,
                },
            },
        }],
    }
}
