//! Workspace call graph with centrality and event-handler edges.

use crate::analysis_workspace::{relative_path, LoadedWorkspace};
use anyhow::Result;
use hir::call_graph::{GraphNode, WorkspaceCallEdge};
use hir::{ConfigsDatabase, DefDatabase, ModuleId};
use ide_db::RootDatabaseImpl;
use serde::Serialize;
use std::collections::HashMap;

#[derive(Debug, Serialize)]
pub struct CallGraphNodeRecord {
    pub node_id: String,
    pub in_degree: usize,
    pub out_degree: usize,
    pub betweenness: f64,
    pub centrality_score: f64,
}

#[derive(Debug, Serialize)]
pub struct CallGraphEdgeRecord {
    pub from_id: String,
    pub to_id: String,
    pub kind: String,
    pub crosses_client_to_server: bool,
}

#[derive(Debug, Serialize)]
pub struct CallGraphEventRecord {
    pub file_path: String,
    pub event_kind: String,
    pub handler_name: String,
    pub target_name: String,
    pub detail: String,
}

#[derive(Debug, Serialize)]
pub struct CallGraphAnalysisResult {
    pub edge_count: usize,
    pub node_count: usize,
    pub event_count: usize,
    pub nodes: Vec<CallGraphNodeRecord>,
    pub edges: Vec<CallGraphEdgeRecord>,
    pub events: Vec<CallGraphEventRecord>,
}

fn node_label(node: &GraphNode) -> String {
    format!("{node:?}")
}

fn compute_betweenness(
    nodes: &[GraphNode],
    forward: &HashMap<String, Vec<String>>,
) -> HashMap<String, f64> {
    let mut scores: HashMap<String, f64> = nodes.iter().map(|n| (node_label(n), 0.0)).collect();
    let labels: Vec<String> = nodes.iter().map(node_label).collect();

    for source in &labels {
        let mut stack = Vec::new();
        let mut pred: HashMap<String, Vec<String>> = HashMap::new();
        let mut sigma: HashMap<String, f64> = HashMap::new();
        let mut dist: HashMap<String, i32> = HashMap::new();
        let mut delta: HashMap<String, f64> = HashMap::new();

        for label in &labels {
            pred.insert(label.clone(), Vec::new());
            sigma.insert(label.clone(), 0.0);
            dist.insert(label.clone(), -1);
            delta.insert(label.clone(), 0.0);
        }
        sigma.insert(source.clone(), 1.0);
        dist.insert(source.clone(), 0);

        let mut queue = std::collections::VecDeque::new();
        queue.push_back(source.clone());

        while let Some(v) = queue.pop_front() {
            stack.push(v.clone());
            if let Some(neighbors) = forward.get(&v) {
                for w in neighbors {
                    if dist[w] < 0 {
                        dist.insert(w.clone(), dist[&v] + 1);
                        queue.push_back(w.clone());
                    }
                    if dist[w] == dist[&v] + 1 {
                        *sigma.get_mut(w).unwrap_or(&mut 0.0) += sigma[&v];
                        pred.get_mut(w).unwrap().push(v.clone());
                    }
                }
            }
        }

        while let Some(w) = stack.pop() {
            for v in pred.get(&w).cloned().unwrap_or_default() {
                let coeff = (sigma[&v] / sigma[&w]) * (1.0 + delta[&w]);
                *delta.get_mut(&v).unwrap_or(&mut 0.0) += coeff;
            }
            if w != *source {
                *scores.get_mut(&w).unwrap_or(&mut 0.0) += delta[&w];
            }
        }
    }

    scores
}

pub fn analyze_call_graph(workspace: &LoadedWorkspace) -> Result<CallGraphAnalysisResult> {
    let db: &RootDatabaseImpl = &workspace.db;
    let graph = db.workspace_call_graph(workspace.source_root_id);

    let nodes: Vec<GraphNode> = graph.nodes().collect();
    let mut forward: HashMap<String, Vec<String>> = HashMap::new();

    let edges: Vec<CallGraphEdgeRecord> = graph
        .edges()
        .map(|edge: &WorkspaceCallEdge| {
            let from = node_label(&edge.from);
            let to = node_label(&edge.to);
            forward.entry(from.clone()).or_default().push(to.clone());
            CallGraphEdgeRecord {
                from_id: from,
                to_id: to,
                kind: format!("{:?}", edge.kind),
                crosses_client_to_server: edge.crosses_client_to_server,
            }
        })
        .collect();

    let mut events = Vec::new();
    for (file_id, path) in &workspace.bsl_files {
        let summary = db.module_call_summary(ModuleId::new(*file_id));
        let file_path = relative_path(workspace, path);

        for reg in &summary.notify_regs {
            events.push(CallGraphEventRecord {
                file_path: file_path.clone(),
                event_kind: "notify".to_owned(),
                handler_name: reg.callback_name.to_string(),
                target_name: format!("{:?}", reg.target),
                detail: format!("{:?}", reg.caller),
            });
        }
        for reg in &summary.idle_handler_regs {
            events.push(CallGraphEventRecord {
                file_path: file_path.clone(),
                event_kind: "idle_handler".to_owned(),
                handler_name: reg.handler_name.to_string(),
                target_name: String::new(),
                detail: format!("one_shot={}", reg.one_shot),
            });
        }
        for reg in &summary.set_action_regs {
            events.push(CallGraphEventRecord {
                file_path: file_path.clone(),
                event_kind: "set_action".to_owned(),
                handler_name: reg.handler_name.to_string(),
                target_name: String::new(),
                detail: String::new(),
            });
        }
        for entry in &summary.form_entries {
            events.push(CallGraphEventRecord {
                file_path: file_path.clone(),
                event_kind: "form_event".to_owned(),
                handler_name: entry.handler_name.to_string(),
                target_name: entry.event_type.clone(),
                detail: String::new(),
            });
        }
    }

    let betweenness = compute_betweenness(&nodes, &forward);

    let node_records: Vec<CallGraphNodeRecord> = nodes
        .iter()
        .map(|node| {
            let id = node_label(node);
            let in_degree = graph.in_degree(node);
            let out_degree = graph.callees(node).len();
            let betweenness_score = betweenness.get(&id).copied().unwrap_or(0.0);
            let centrality_score =
                in_degree as f64 + out_degree as f64 + betweenness_score * 10.0;
            CallGraphNodeRecord {
                node_id: id,
                in_degree,
                out_degree,
                betweenness: betweenness_score,
                centrality_score,
            }
        })
        .collect();

    Ok(CallGraphAnalysisResult {
        edge_count: graph.edge_count(),
        node_count: node_records.len(),
        event_count: events.len(),
        nodes: node_records,
        edges,
        events,
    })
}
