"use client";

import { type KeyboardEvent, useEffect, useMemo, useRef, useState } from "react";
import {
  BarChart3,
  ChevronDown,
  ChevronUp,
  Database,
  FolderOpen,
  HelpCircle,
  Loader2,
  LockKeyhole,
  Moon,
  Search,
  Settings,
  Sun,
  Trash2,
  Wrench
} from "lucide-react";
import { extractApiTokenFromLog, metaVisionFetch, rememberMetaVisionApiToken } from "../lib/metavision-auth";

type Status = {
  running: boolean;
  status: string;
  outputPath: string | null;
  hasOutput: boolean;
  authRequired?: boolean;
  apiToken?: string | null;
  fileQueue?: FileQueueStatus;
  log: string;
};

type FileQueueStatus = {
  stage?: string;
  elapsed?: string;
  elapsedMs?: number;
  processed?: number;
  total?: number;
  page?: number;
  pageSize?: number;
  items?: string[];
};

type Analysis = {
  summary?: Record<string, number>;
  objects?: MetadataObject[];
  modules?: ModuleInfo[];
  metadataFields?: MetadataField[];
  metadataDependencies?: MetadataDependency[];
  functions?: FunctionInfo[];
  calls?: CallInfo[];
  codeElements?: CodeElement[];
};

type ItemsResponse<T> = {
  items: T[];
  total?: number;
  hasMore?: boolean;
  nextOffset?: number | null;
  nextAfterId?: number | null;
};

type DatabaseOption = {
  slug: string;
  name: string;
  jdbcUrl?: string;
  parserDbUrl?: string;
  graph?: string;
  default?: boolean;
  description?: string;
  sourcePath?: string;
};

type ReprocessObjectResponse = {
  object: MetadataObject;
  modules: ModuleInfo[];
  metadataFields: MetadataField[];
  metadataDependencies: MetadataDependency[];
  analyzedModules: number;
};

type MetadataObject = {
  id: number;
  object_type: string;
  object_name: string;
  full_name: string;
};

type ObjectTypeInfo = {
  object_type: string;
  count: number;
};

type ModuleInfo = {
  id: number;
  object_id: number;
  object_full_name: string;
  module_type: string;
  module_name: string | null;
  file_path: string;
};

type FunctionDescription = {
  function_id: number;
  description: string | null;
  model: string | null;
  updated_at: string | null;
  mode?: "summary" | "deep";
};

type FunctionInfo = {
  id: number;
  module_id: number;
  object_full_name?: string;
  module_type?: string;
  module_name?: string | null;
  owner_name?: string;
  qualified_name?: string;
  function_type: string;
  function_name: string;
  start_line: number;
  end_line: number;
  line_count: number;
  function_text?: string;
};

type MetadataField = {
  id: number;
  object_id: number;
  object_full_name: string;
  container_path: string | null;
  field_kind: string;
  field_name: string;
  full_path: string;
  type_name: string | null;
  target_full_name: string | null;
  target_object_id: number | null;
};

type FieldCodeUsage = {
  function_id: number;
  module_id: number;
  function_name: string;
  qualified_name: string;
  owner_name: string;
  line: number;
  text: string;
};

type FieldUsageResponse = {
  field: MetadataField;
  codeUsages: FieldCodeUsage[];
  formUsages: MetadataFormInfo[];
};

type MetadataDependency = {
  id: number;
  root_object_id?: number;
  source_object_id: number;
  source_full_name: string;
  target_object_id: number | null;
  target_full_name: string;
  relation_kind: string;
  source_path: string;
  type_name: string | null;
  depth: number;
  traversal_direction?: "incoming" | "outgoing";
};

type CallInfo = {
  root_function_id?: number;
  depth?: number;
  element_id: number;
  caller_function_id: number;
  callee_function_id: number | null;
  caller_name: string;
  callee_name: string | null;
  caller_module_id: number;
  callee_module_id: number | null;
  caller_owner_name?: string;
  callee_owner_name?: string | null;
  caller_qualified_name?: string;
  callee_qualified_name?: string | null;
  element_text: string;
  call_type?: string;
  start_line?: number;
};

type FullTextSearchResult = {
  scope: string;
  entity_id: number;
  module_id: number | null;
  title: string;
  owner_name: string | null;
  snippet: string | null;
  rank: number;
};

type ObjectExtensions = {
  forms: MetadataFormInfo[];
  eventSubscriptions: EventSubscriptionInfo[];
};

type MetadataFormInfo = {
  id: number;
  object_id: number;
  owner_full_name: string;
  form_name: string;
  handlers_json: string | null;
};

type EventSubscriptionInfo = {
  id: number;
  name: string;
  event: string;
  handler_module: string;
  handler_proc: string;
  sources_json: string | null;
};

type CodeElement = {
  id: number;
  function_id: number;
  module_id: number;
  function_name: string;
  element_name: string;
  element_type: string;
  owner_name: string | null;
  start_line: number;
  end_line: number;
  element_text: string;
  called_function_id: number | null;
};

type ModuleTreeItem = ModuleInfo;

type ObjectTreeItem = MetadataObject & {
  modules: ModuleTreeItem[];
};

type TreeVirtualRow =
  | { kind: "group"; key: string; group: string; items: ObjectTreeItem[] }
  | { kind: "group-loading"; key: string }
  | { kind: "object"; key: string; item: ObjectTreeItem }
  | { kind: "fields"; key: string; item: ObjectTreeItem }
  | { kind: "message"; key: string; text: string; className?: string }
  | { kind: "module"; key: string; item: ObjectTreeItem; module: ModuleInfo };

type FunctionGraphNode = {
  id: string;
  functionId: number | null;
  label: string;
  subtitle: string;
  title: string;
  callText?: string;
  focusLine?: number;
  x: number;
  y: number;
  width: number;
  height: number;
  kind: "root" | "resolved" | "unresolved";
  centralityScore?: number;
};

type DiagnosticItem = {
  file_path: string;
  code: string;
  message: string;
  severity: string;
  start_line?: number;
  start_col?: number;
  end_line?: number;
  end_col?: number;
};

type DataflowItem = {
  file_path: string;
  method_name: string;
  analysis_kind: string;
  block_count?: number;
  detail?: string;
};

type TypeInfoItem = {
  file_path: string;
  owner_name: string;
  symbol_kind: string;
  symbol_id: number;
  type_name: string;
  narrowed: boolean;
};

type CallGraphEventItem = {
  file_path: string;
  event_kind: string;
  handler_name: string;
  target_name: string;
  detail?: string;
};

type FunctionGraphEdge = {
  id: string;
  from: string;
  to: string;
  count: number;
  line?: number;
  callType: string;
  unresolved: boolean;
};

type MetadataGraphNode = {
  id: string;
  objectId: number | null;
  fullName: string;
  label: string;
  subtitle: string;
  x: number;
  y: number;
  width: number;
  height: number;
  kind: "root" | "incoming" | "outgoing" | "unresolved";
};

type MetadataGraphEdge = {
  id: string;
  from: string;
  to: string;
  label: string;
  title: string;
  direction: "incoming" | "outgoing";
};

const tabs = [
  { label: "Анализ функций", icon: BarChart3 },
  { label: "Верстак 1С", icon: Wrench },
  { label: "Глобальный поиск", icon: Search },
  { label: "Аудит кода", icon: LockKeyhole },
  { label: "Настройки", icon: Settings }
];

const browserBackend = process.env.NEXT_PUBLIC_METAVISION_BACKEND ?? "http://localhost:8080";
let activeDatabaseSlug = "";

function withDatabase(url: string): string {
  if (typeof window === "undefined") {
    return url;
  }
  const selected = activeDatabaseSlug || window.localStorage.getItem("metavision.database") || "";
  const parsed = new URL(url, window.location.origin);
  if (selected && !parsed.searchParams.has("database")) {
    parsed.searchParams.set("database", selected);
  }
  return `${parsed.pathname}${parsed.search}`;
}

export default function Home() {
  const [source, setSource] = useState("/config");
  const [out, setOut] = useState("/out/analysis.json");
  const [includeCode, setIncludeCode] = useState(false);
  const [analyzeCode, setAnalyzeCode] = useState(true);
  const [reset, setReset] = useState(false);
  const [engine, setEngine] = useState<"java" | "rust">("rust");
  const [status, setStatus] = useState<Status | null>(null);
  const [analysis, setAnalysis] = useState<Analysis | null>(null);
  const [objectTypes, setObjectTypes] = useState<ObjectTypeInfo[]>([]);
  const [loadedObjectTypes, setLoadedObjectTypes] = useState<string[]>([]);
  const [summary, setSummary] = useState<Record<string, number>>({});
  const [loadedObjectIds, setLoadedObjectIds] = useState<number[]>([]);
  const [loadedStructureObjectIds, setLoadedStructureObjectIds] = useState<number[]>([]);
  const [loadingObjectIds, setLoadingObjectIds] = useState<number[]>([]);
  const [loadingStructureObjectIds, setLoadingStructureObjectIds] = useState<number[]>([]);
  const [failedObjectIds, setFailedObjectIds] = useState<number[]>([]);
  const [failedStructureObjectIds, setFailedStructureObjectIds] = useState<number[]>([]);
  const [loadedModuleIds, setLoadedModuleIds] = useState<number[]>([]);
  const [loadedFunctionIds, setLoadedFunctionIds] = useState<number[]>([]);
  const moduleRequestIds = useRef(new Set<number>());
  const structureRequestIds = useRef(new Set<number>());
  const [search, setSearch] = useState("");
  const [expandedGroups, setExpandedGroups] = useState<string[]>([]);
  const [expandedObjects, setExpandedObjects] = useState<number[]>([]);
  const [selectedObject, setSelectedObject] = useState<string>("");
  const [selectedObjectId, setSelectedObjectId] = useState<number | null>(null);
  const [selectedModuleId, setSelectedModuleId] = useState<number | null>(null);
  const [selectedFunctionId, setSelectedFunctionId] = useState<number | null>(null);
  const [reprocessingObjectIds, setReprocessingObjectIds] = useState<number[]>([]);
  const [activeTab, setActiveTab] = useState(0);
  const [error, setError] = useState<string | null>(null);
  const [theme, setTheme] = useState<"light" | "dark">("light");
  const [databases, setDatabases] = useState<DatabaseOption[]>([]);
  const [selectedDatabase, setSelectedDatabase] = useState("");
  const [databaseBusy, setDatabaseBusy] = useState(false);

  useEffect(() => {
    const saved = window.localStorage.getItem("metavision-theme");
    if (saved === "light" || saved === "dark") {
      setTheme(saved);
      return;
    }
    if (window.matchMedia?.("(prefers-color-scheme: dark)").matches) {
      setTheme("dark");
    }
  }, []);

  useEffect(() => {
    window.localStorage.setItem("metavision-theme", theme);
  }, [theme]);

  useEffect(() => {
    const stored = window.localStorage.getItem("metavision.database");
    if (stored) {
      setSelectedDatabase(stored);
      activeDatabaseSlug = stored;
    }
  }, []);

  useEffect(() => {
    activeDatabaseSlug = selectedDatabase;
    if (selectedDatabase) {
      window.localStorage.setItem("metavision.database", selectedDatabase);
      setAnalysis({ objects: [], modules: [], functions: [], calls: [], codeElements: [] });
      setObjectTypes([]);
      setLoadedObjectTypes([]);
      setLoadedObjectIds([]);
      setLoadedStructureObjectIds([]);
      setLoadedModuleIds([]);
      setLoadedFunctionIds([]);
      setSelectedObject("");
      setSelectedObjectId(null);
      setSelectedModuleId(null);
      setSelectedFunctionId(null);
      loadSummary(true).catch(() => undefined);
      refreshStatus().catch(() => undefined);
      loadAnalysis().catch(() => undefined);
    }
  }, [selectedDatabase]);

  async function refreshStatus() {
    try {
      const response = await fetch(withDatabase("/api/metavision/status"), { cache: "no-store" });
      const data = (await response.json()) as Status;
      rememberMetaVisionApiToken(data.apiToken ?? extractApiTokenFromLog(data.log));
      setStatus(data);
      return data;
    } catch (e) {
      console.error("Status fetch failed", e);
    }
  }

  async function loadAnalysis() {
    setError(null);
    await loadObjectTypes();
    setAnalysis((current) => ({
      ...current,
      objects: current?.objects ?? [],
      modules: current?.modules ?? [],
      metadataFields: current?.metadataFields ?? [],
      metadataDependencies: current?.metadataDependencies ?? [],
      functions: current?.functions ?? [],
      calls: current?.calls ?? [],
      codeElements: current?.codeElements ?? []
    }));
  }

  async function loadObjectTypes() {
    await loadDatabases();
    const data = await fetchItems<ObjectTypeInfo>("/api/metavision/object-types");
    setObjectTypes(data);
  }

  async function loadDatabases() {
    const response = await metaVisionFetch("/api/metavision/databases", { cache: "no-store" });
    const data = await readJsonResponse<ItemsResponse<DatabaseOption>>(response, "Не удалось получить список баз");
    const items = data.items ?? [];
    setDatabases(items);
    if (!items.length) {
      return;
    }
    if (!selectedDatabase) {
      const fallback = window.localStorage.getItem("metavision.database");
      const preferred = items.find((item) => item.slug === fallback)
        ?? items.find((item) => item.default)
        ?? items[0];
      if (preferred) {
        setSelectedDatabase(preferred.slug);
      }
      return;
    }
    if (!items.some((item) => item.slug === selectedDatabase)) {
      const preferred = items.find((item) => item.default) ?? items[0];
      setSelectedDatabase(preferred.slug);
    }
  }

  async function createDatabase(payload: {
    name: string;
    prefix: string;
    makeDefault: boolean;
    description?: string;
  }) {
    setDatabaseBusy(true);
    setError(null);
    try {
      const response = await metaVisionFetch("/api/metavision/databases", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          name: payload.name,
          prefix: payload.prefix,
          default: payload.makeDefault,
          description: payload.description ?? ""
        })
      });
      const data = await readJsonResponse<{ items: DatabaseOption[] }>(response, "Не удалось сохранить базу");
      setDatabases(data.items ?? []);
      const preferred = (data.items ?? []).find((item) => item.default)
        ?? (data.items ?? []).find((item) => item.slug === payload.prefix)
        ?? (data.items ?? [])[0];
      if (preferred) {
        setSelectedDatabase(preferred.slug);
      }
    } finally {
      setDatabaseBusy(false);
    }
  }

  async function scanProjects() {
    setDatabaseBusy(true);
    setError(null);
    try {
      const response = await metaVisionFetch("/api/metavision/databases/scan", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: "{}"
      });
      const data = await readJsonResponse<{ items: DatabaseOption[] }>(response, "Не удалось просканировать папку выгрузок");
      setDatabases(data.items ?? []);
    } finally {
      setDatabaseBusy(false);
    }
  }

  async function updateDatabaseDescription(slug: string, description: string) {
    setDatabaseBusy(true);
    setError(null);
    try {
      const response = await metaVisionFetch("/api/metavision/databases", {
        method: "PATCH",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ slug, description })
      });
      const data = await readJsonResponse<{ items: DatabaseOption[] }>(response, "Не удалось сохранить описание");
      setDatabases(data.items ?? []);
    } finally {
      setDatabaseBusy(false);
    }
  }

  async function deleteDatabase(slug: string) {
    setDatabaseBusy(true);
    setError(null);
    try {
      const response = await metaVisionFetch(`/api/metavision/databases?slug=${encodeURIComponent(slug)}`, {
        method: "DELETE",
        cache: "no-store"
      });
      const data = await readJsonResponse<{ items: DatabaseOption[] }>(response, "Не удалось удалить базу");
      setDatabases(data.items ?? []);
      if (!data.items?.some((item) => item.slug === selectedDatabase)) {
        const preferred = (data.items ?? []).find((item) => item.default) ?? (data.items ?? [])[0];
        if (preferred) {
          setSelectedDatabase(preferred.slug);
        }
      }
    } finally {
      setDatabaseBusy(false);
    }
  }

  async function setDefaultDatabase(slug: string) {
    setDatabaseBusy(true);
    setError(null);
    try {
      const response = await metaVisionFetch("/api/metavision/databases", {
        method: "PATCH",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ slug })
      });
      const data = await readJsonResponse<{ items: DatabaseOption[] }>(response, "Не удалось выбрать базу по умолчанию");
      setDatabases(data.items ?? []);
      setSelectedDatabase(slug);
    } finally {
      setDatabaseBusy(false);
    }
  }

  async function loadObjectsByType(objectType: string) {
    setError(null);
    const data = await fetchAllItems<MetadataObject>(`/api/metavision/objects?type=${encodeURIComponent(objectType)}`, 1000);
    setAnalysis((current) => ({
      ...current,
      objects: mergeById(current?.objects ?? [], data),
      modules: current?.modules ?? [],
      metadataFields: current?.metadataFields ?? [],
      metadataDependencies: current?.metadataDependencies ?? [],
      functions: current?.functions ?? [],
      calls: current?.calls ?? [],
      codeElements: current?.codeElements ?? []
    }));
    setLoadedObjectTypes((current) => (current.includes(objectType) ? current : [...current, objectType]));
    const first = data[0];
    if (selectedObjectId === null && !selectedObject && first) {
      setSelectedObject(first.full_name);
      setSelectedObjectId(first.id);
    }
  }

  async function loadSummary(refresh = false) {
    const data = await fetchJson<Record<string, number>>(`/api/metavision/summary${refresh ? "?refresh=1" : ""}`);
    setSummary(data);
  }

  async function loadModules(objectId: number) {
    if (moduleRequestIds.current.has(objectId)) return;
    moduleRequestIds.current.add(objectId);
    setError(null);
    setFailedObjectIds((current) => current.filter((id) => id !== objectId));
    setLoadingObjectIds((current) => (current.includes(objectId) ? current : [...current, objectId]));
    try {
      const data = await fetchAllItems<ModuleInfo>(`/api/metavision/modules?objectId=${objectId}`, 1000);
      setAnalysis((current) => ({
        ...current,
        objects: current?.objects ?? [],
        modules: mergeById(
          (current?.modules ?? []).filter((module) => module.object_id !== objectId),
          data
        ),
        metadataFields: current?.metadataFields ?? [],
        metadataDependencies: current?.metadataDependencies ?? [],
        functions: current?.functions ?? [],
        calls: current?.calls ?? [],
        codeElements: current?.codeElements ?? []
      }));
      setLoadedObjectIds((current) => (current.includes(objectId) ? current : [...current, objectId]));
    } catch (err) {
      setFailedObjectIds((current) => (current.includes(objectId) ? current : [...current, objectId]));
      throw err;
    } finally {
      setLoadingObjectIds((current) => current.filter((id) => id !== objectId));
      moduleRequestIds.current.delete(objectId);
    }
  }

  async function loadObjectStructure(objectId: number) {
    if (structureRequestIds.current.has(objectId)) return;
    structureRequestIds.current.add(objectId);
    setError(null);
    setFailedStructureObjectIds((current) => current.filter((id) => id !== objectId));
    setLoadingStructureObjectIds((current) => (current.includes(objectId) ? current : [...current, objectId]));
    try {
      const [fields, dependencies] = await Promise.all([
        fetchAllItems<MetadataField>(`/api/metavision/metadata-fields?objectId=${objectId}`, 1000),
        fetchAllItems<MetadataDependency>(`/api/metavision/metadata-dependencies?objectId=${objectId}&depth=3&direction=both`, 1000)
      ]);
      setAnalysis((current) => ({
        ...current,
        objects: current?.objects ?? [],
        modules: current?.modules ?? [],
        metadataFields: mergeById(
          (current?.metadataFields ?? []).filter((field) => field.object_id !== objectId),
          fields
        ),
        metadataDependencies: mergeById(
          (current?.metadataDependencies ?? []).filter((dep) => (dep.root_object_id ?? dep.source_object_id) !== objectId),
          dependencies
        ),
        functions: current?.functions ?? [],
        calls: current?.calls ?? [],
        codeElements: current?.codeElements ?? []
      }));
      setLoadedStructureObjectIds((current) => (current.includes(objectId) ? current : [...current, objectId]));
    } catch (err) {
      setFailedStructureObjectIds((current) => (current.includes(objectId) ? current : [...current, objectId]));
      throw err;
    } finally {
      setLoadingStructureObjectIds((current) => current.filter((id) => id !== objectId));
      structureRequestIds.current.delete(objectId);
    }
  }

  async function reprocessObject(objectId: number) {
    setError(null);
    setReprocessingObjectIds((current) => (current.includes(objectId) ? current : [...current, objectId]));
    try {
      const response = await metaVisionFetch(withDatabase("/api/metavision/reprocess-object"), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ objectId, source, analyzeCode })
      });
      const data = await readJsonResponse<ReprocessObjectResponse>(response, "Не удалось перечитать объект");
      const reloadedModuleIds = new Set([
        ...(analysis?.modules ?? [])
          .filter((module) => module.object_id === objectId)
          .map((module) => module.id),
        ...(data.modules ?? []).map((module) => module.id)
      ]);
      setAnalysis((current) => {
        const oldModuleIds = new Set(
          (current?.modules ?? [])
            .filter((module) => module.object_id === objectId)
            .map((module) => module.id)
        );
        return {
          ...current,
          objects: mergeById(current?.objects ?? [], [data.object]),
          modules: mergeById(
            (current?.modules ?? []).filter((module) => module.object_id !== objectId),
            data.modules ?? []
          ),
          metadataFields: mergeById(
            (current?.metadataFields ?? []).filter((field) => field.object_id !== objectId),
            data.metadataFields ?? []
          ),
          metadataDependencies: mergeById(
            (current?.metadataDependencies ?? []).filter((dep) => (dep.root_object_id ?? dep.source_object_id) !== objectId),
            data.metadataDependencies ?? []
          ),
          functions: (current?.functions ?? []).filter((fn) => !oldModuleIds.has(fn.module_id)),
          calls: current?.calls ?? [],
          codeElements: current?.codeElements ?? []
        };
      });
      setLoadedObjectIds((current) => (current.includes(objectId) ? current : [...current, objectId]));
      setLoadedStructureObjectIds((current) => (current.includes(objectId) ? current : [...current, objectId]));
      setFailedObjectIds((current) => current.filter((id) => id !== objectId));
      setFailedStructureObjectIds((current) => current.filter((id) => id !== objectId));
      setLoadedModuleIds((current) => current.filter((id) => !reloadedModuleIds.has(id)));
      setSelectedModuleId(null);
      setSelectedFunctionId(null);
    } catch (err) {
      setError(err instanceof Error ? err.message : "Не удалось перечитать объект");
      throw err;
    } finally {
      setReprocessingObjectIds((current) => current.filter((id) => id !== objectId));
    }
  }

  async function loadFunctions(moduleId: number) {
    setError(null);
    const data = await fetchItems<FunctionInfo>(`/api/metavision/functions?moduleId=${moduleId}`);
    setAnalysis((current) => ({
      ...current,
      objects: current?.objects ?? [],
      modules: current?.modules ?? [],
      metadataFields: current?.metadataFields ?? [],
      metadataDependencies: current?.metadataDependencies ?? [],
      functions: mergeById(current?.functions ?? [], data),
      calls: current?.calls ?? [],
      codeElements: current?.codeElements ?? []
    }));
    setLoadedModuleIds((current) => (current.includes(moduleId) ? current : [...current, moduleId]));
  }

  async function loadFunctionDetails(functionId: number) {
    if (!Number.isFinite(functionId)) return;
    setError(null);
    const [fn, callRows] = await Promise.all([
      fetchJson<FunctionInfo>(`/api/metavision/function?id=${functionId}`),
      fetchAllItems<CallInfo>(`/api/metavision/function-calls?id=${functionId}&depth=4`, 200)
    ]);
    setAnalysis((current) => ({
      ...current,
      objects: current?.objects ?? [],
      modules: current?.modules ?? [],
      metadataFields: current?.metadataFields ?? [],
      metadataDependencies: current?.metadataDependencies ?? [],
      functions: mergeById(current?.functions ?? [], [fn]),
      calls: mergeByKey(
        (current?.calls ?? []).filter((call) => (call.root_function_id ?? call.caller_function_id) !== functionId),
        callRows,
        (call) => call.element_id
      ),
      codeElements: current?.codeElements ?? []
    }));
    setLoadedFunctionIds((current) => (current.includes(functionId) ? current : [...current, functionId]));
  }

  async function runAnalysis() {
    setError(null);
    try {
      const response = await metaVisionFetch(withDatabase("/api/metavision/analyze"), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ source, out, includeCode, reset, analyzeCode, engine })
      });
      if (!response.ok && response.status !== 202) {
        const data = await readResponseBody<{ error?: string }>(response, "Не удалось запустить анализ");
        setError(data.error ?? "Не удалось запустить анализ");
        return;
      }
      setAnalysis({ objects: [], modules: [], functions: [], calls: [], codeElements: [] });
      setObjectTypes([]);
      setLoadedObjectTypes([]);
      setLoadedObjectIds([]);
      setLoadedStructureObjectIds([]);
      setLoadedModuleIds([]);
      setLoadedFunctionIds([]);
      setSelectedObject("");
      setSelectedObjectId(null);
      setSelectedModuleId(null);
      setSelectedFunctionId(null);
      await refreshStatus();
    } catch (err) {
      setError(err instanceof Error ? err.message : "Не удалось запустить анализ");
    }
  }

  useEffect(() => {
    loadDatabases().catch(() => undefined);
    refreshStatus().catch(() => setError("Backend MetaVision недоступен"));
    loadAnalysis().catch(() => undefined);
  }, []);

  useEffect(() => {
    if (!selectedDatabase) return;
    const current = databases.find((item) => item.slug === selectedDatabase);
    if (current?.sourcePath) {
      setSource(current.sourcePath);
    }
  }, [selectedDatabase, databases]);

  useEffect(() => {
    if (!status?.running) return;
    const timer = window.setInterval(() => refreshStatus().catch(() => undefined), 3000);
    return () => window.clearInterval(timer);
  }, [status?.running]);

  useEffect(() => {
    if (status?.hasOutput && !status.running && !objectTypes.length) {
      loadAnalysis().catch(() => undefined);
    }
  }, [status, objectTypes]);

  useEffect(() => {
    const q = search.trim();
    if (!q) return;
    const timer = window.setTimeout(() => {
      fetchAllItems<MetadataObject>(`/api/metavision/objects?search=${encodeURIComponent(q)}`, 1000)
        .then((data) => {
          setAnalysis((current) => ({
            ...current,
            objects: mergeById(current?.objects ?? [], data),
            modules: current?.modules ?? [],
            metadataFields: current?.metadataFields ?? [],
            metadataDependencies: current?.metadataDependencies ?? [],
            functions: current?.functions ?? [],
            calls: current?.calls ?? [],
            codeElements: current?.codeElements ?? []
          }));
        })
        .catch((err) => setError(err.message));
    }, 300);
    return () => window.clearTimeout(timer);
  }, [search]);

  const filteredObjects = useMemo(() => {
    const q = search.toLowerCase();
    const modules = analysis?.modules ?? [];
    if (!q) return analysis?.objects ?? [];

    const matchingModuleObjectIds = new Set(
      modules
        .filter((module) => moduleSearchText(module).toLowerCase().includes(q))
        .map((module) => module.object_id)
    );

    return (analysis?.objects ?? []).filter((item) =>
      `${item.full_name} ${item.object_type}`.toLowerCase().includes(q) ||
      matchingModuleObjectIds.has(item.id)
    );
  }, [analysis?.objects, analysis?.modules, search]);

  const modulesById = useMemo(
    () => new Map((analysis?.modules ?? []).map((module) => [module.id, module])),
    [analysis?.modules]
  );

  const functionsByModule = useMemo(() => {
    const map = new Map<number, FunctionInfo[]>();
    for (const fn of analysis?.functions ?? []) {
      const bucket = map.get(fn.module_id) ?? [];
      bucket.push(fn);
      map.set(fn.module_id, bucket);
    }
    for (const bucket of map.values()) {
      bucket.sort((left, right) => left.start_line - right.start_line);
    }
    return map;
  }, [analysis?.functions]);

  const modules = useMemo(
    () => (analysis?.modules ?? []).filter((item) => item.object_full_name === selectedObject),
    [analysis?.modules, selectedObject]
  );

  const selectedObjectInfo = useMemo(
    () =>
      (analysis?.objects ?? []).find((item) => selectedObjectId !== null && item.id === selectedObjectId)
      ?? (analysis?.objects ?? []).find((item) => item.full_name === selectedObject)
      ?? null,
    [analysis?.objects, selectedObjectId, selectedObject]
  );

  function selectObjectInfo(object: MetadataObject) {
    setSelectedObject(object.full_name);
    setSelectedObjectId(object.id);
    setSelectedModuleId(null);
    setSelectedFunctionId(null);
  }

  function selectObjectByFullName(fullName: string) {
    const object = (analysis?.objects ?? []).find((item) => item.full_name === fullName);
    if (object) {
      selectObjectInfo(object);
      return;
    }
    setSelectedObject(fullName);
    setSelectedObjectId(null);
    setSelectedModuleId(null);
    setSelectedFunctionId(null);
  }

  useEffect(() => {
    if (
      selectedObjectInfo &&
      !loadedObjectIds.includes(selectedObjectInfo.id) &&
      !loadingObjectIds.includes(selectedObjectInfo.id) &&
      !failedObjectIds.includes(selectedObjectInfo.id)
    ) {
      loadModules(selectedObjectInfo.id).catch((err) => setError(err.message));
    }
  }, [selectedObjectInfo, loadedObjectIds, loadingObjectIds, failedObjectIds]);

  useEffect(() => {
    if (!modules.length) {
      setSelectedModuleId(null);
      setSelectedFunctionId(null);
      return;
    }
    if (selectedModuleId === null || !modules.some((module) => module.id === selectedModuleId)) {
      setSelectedModuleId(modules[0].id);
      setSelectedFunctionId(null);
    }
  }, [modules, selectedModuleId]);

  const functions = useMemo(
    () => (selectedModuleId === null ? [] : functionsByModule.get(selectedModuleId) ?? []),
    [functionsByModule, selectedModuleId]
  );

  useEffect(() => {
    if (selectedModuleId !== null && !loadedModuleIds.includes(selectedModuleId)) {
      loadFunctions(selectedModuleId).catch((err) => setError(err.message));
    }
  }, [selectedModuleId, loadedModuleIds]);

  const selectedFunction = useMemo(() => {
    if (selectedFunctionId === null) return functions[0] ?? null;
    return functions.find((fn) => fn.id === selectedFunctionId) ?? functions[0] ?? null;
  }, [functions, selectedFunctionId]);

  const elements = useMemo(
    () => (analysis?.codeElements ?? []).filter((item) => item.function_id === selectedFunction?.id),
    [analysis, selectedFunction]
  );

  const calls = useMemo(
    () => (analysis?.calls ?? []).filter((call) =>
      call.caller_function_id === selectedFunction?.id
      && (call.root_function_id === undefined || call.root_function_id === selectedFunction?.id)
    ),
    [analysis, selectedFunction]
  );

  const graphCalls = useMemo(
    () => (analysis?.calls ?? []).filter((call) => (call.root_function_id ?? call.caller_function_id) === selectedFunction?.id),
    [analysis, selectedFunction]
  );

  const metadataFields = useMemo(
    () => (analysis?.metadataFields ?? []).filter((field) => field.object_id === selectedObjectInfo?.id),
    [analysis, selectedObjectInfo]
  );

  const metadataDependencies = useMemo(
    () => (analysis?.metadataDependencies ?? []).filter((dep) =>
      dep.root_object_id === selectedObjectInfo?.id || dep.source_object_id === selectedObjectInfo?.id
    ),
    [analysis, selectedObjectInfo]
  );

  useEffect(() => {
    if (selectedFunction && Number.isFinite(selectedFunction.id) && !loadedFunctionIds.includes(selectedFunction.id)) {
      loadFunctionDetails(selectedFunction.id).catch((err) => setError(err.message));
    }
  }, [selectedFunction, loadedFunctionIds]);

  const treeGroups = useMemo(
    () => groupObjects(filteredObjects, analysis?.modules ?? [], search, objectTypes),
    [filteredObjects, analysis?.modules, search, objectTypes]
  );

  const objectTypeCounts = useMemo(
    () => new Map(objectTypes.map((item) => [item.object_type, item.count])),
    [objectTypes]
  );

  const selectedModule = selectedModuleId === null ? null : modulesById.get(selectedModuleId) ?? null;

  useEffect(() => {
    setExpandedGroups((current) => {
      const next = Array.from(treeGroups.keys());
      return current.filter((item) => next.includes(item));
    });
  }, [treeGroups]);

  useEffect(() => {
    if (selectedObjectInfo) {
      setExpandedObjects((current) => current.includes(selectedObjectInfo.id) ? current : [...current, selectedObjectInfo.id]);
    }
  }, [selectedObjectInfo]);

  useEffect(() => {
    for (const objectId of expandedObjects) {
      if (!loadedObjectIds.includes(objectId) && !loadingObjectIds.includes(objectId) && !failedObjectIds.includes(objectId)) {
        loadModules(objectId).catch((err) => setError(err.message));
      }
    }
  }, [expandedObjects, loadedObjectIds, loadingObjectIds, failedObjectIds]);

  return (
    <main className="mv-root" data-theme={theme}>
      {error && <div className="error">{error}</div>}

      <section className="main-split">
        <div className="tabs" role="tablist" aria-label="Разделы MetaVision">
          <div className="tab-strip">
            {tabs.map((tab, index) => {
              const Icon = tab.icon;
              return (
                <button
                  aria-controls={`metavision-tabpanel-${index}`}
                  aria-selected={activeTab === index}
                  className={activeTab === index ? "tab active" : "tab"}
                  id={`metavision-tab-${index}`}
                  key={tab.label}
                  onClick={() => setActiveTab(index)}
                  role="tab"
                  type="button"
                >
                  <Icon aria-hidden="true" size={15} strokeWidth={2} />
                  <span>{tab.label}</span>
                </button>
              );
            })}
          </div>
          <button
            aria-label={theme === "dark" ? "Включить светлую тему" : "Включить тёмную тему"}
            className="theme-toggle"
            onClick={() => setTheme((current) => current === "dark" ? "light" : "dark")}
            title={theme === "dark" ? "Светлая тема" : "Тёмная тема"}
            type="button"
          >
            {theme === "dark" ? <Sun aria-hidden="true" size={16} /> : <Moon aria-hidden="true" size={16} />}
          </button>
        </div>

        <div
          aria-labelledby={`metavision-tab-${activeTab}`}
          className="tab-body"
          id={`metavision-tabpanel-${activeTab}`}
          role="tabpanel"
        >
          {activeTab === 0 && (
            <AnalyzerTab
              search={search}
              setSearch={setSearch}
              treeGroups={treeGroups}
              objectTypeCounts={objectTypeCounts}
              expandedGroups={expandedGroups}
              expandedObjects={expandedObjects}
              setExpandedGroups={setExpandedGroups}
              setExpandedObjects={setExpandedObjects}
              objects={filteredObjects}
              selectedObjectInfo={selectedObjectInfo}
              selectedObject={selectedObject}
              selectObject={selectObjectInfo}
              setSelectedObject={selectObjectByFullName}
              selectedModuleId={selectedModuleId}
              setSelectedModuleId={(value) => {
                setSelectedModuleId(value);
                setSelectedFunctionId(null);
              }}
              functions={functions}
              selectedModule={selectedModule}
              selectedFunction={selectedFunction}
              setSelectedFunctionId={setSelectedFunctionId}
              elements={elements}
              calls={calls}
              graphCalls={graphCalls}
              metadataFields={metadataFields}
              metadataDependencies={metadataDependencies}
              modulesById={modulesById}
              loadedObjectTypes={loadedObjectTypes}
              loadedObjectIds={loadedObjectIds}
              loadedStructureObjectIds={loadedStructureObjectIds}
              loadingObjectIds={loadingObjectIds}
              loadingStructureObjectIds={loadingStructureObjectIds}
              failedObjectIds={failedObjectIds}
              failedStructureObjectIds={failedStructureObjectIds}
              reprocessingObjectIds={reprocessingObjectIds}
              loadObjectsByType={loadObjectsByType}
              loadModules={loadModules}
              loadObjectStructure={loadObjectStructure}
              reprocessObject={reprocessObject}
            />
          )}
          {activeTab === 1 && <WorkbenchTab selectedFunction={selectedFunction} selectedModule={selectedModule} />}
          {activeTab === 2 && <SearchTab modulesById={modulesById} />}
          {activeTab === 3 && <ProblemsTab analysis={analysis} modulesById={modulesById} />}
          {activeTab === 4 && (
            <AdminTab
              source={source}
              setSource={setSource}
              out={out}
              setOut={setOut}
              includeCode={includeCode}
              setIncludeCode={setIncludeCode}
              analyzeCode={analyzeCode}
              setAnalyzeCode={setAnalyzeCode}
              reset={reset}
              setReset={setReset}
              engine={engine}
              setEngine={setEngine}
              status={status}
              summary={summary}
              runAnalysis={runAnalysis}
              refreshSummary={() => loadSummary(true).catch((err) => setError(err.message))}
              databases={databases}
              selectedDatabase={selectedDatabase}
              setSelectedDatabase={setSelectedDatabase}
              createDatabase={createDatabase}
              deleteDatabase={deleteDatabase}
              setDefaultDatabase={setDefaultDatabase}
              scanProjects={scanProjects}
              updateDatabaseDescription={updateDatabaseDescription}
              databaseBusy={databaseBusy}
            />
          )}
        </div>
      </section>
    </main>
  );
}

function AnalyzerTab({
  search,
  setSearch,
  treeGroups,
  objectTypeCounts,
  expandedGroups,
  expandedObjects,
  setExpandedGroups,
  setExpandedObjects,
  selectedObjectInfo,
  selectedObject,
  selectObject,
  setSelectedObject,
  selectedModuleId,
  setSelectedModuleId,
  functions,
  selectedModule,
  selectedFunction,
  setSelectedFunctionId,
  elements,
  calls,
  graphCalls,
  metadataFields,
  metadataDependencies,
  modulesById,
  loadedObjectTypes,
  loadedObjectIds,
  loadedStructureObjectIds,
  loadingObjectIds,
  loadingStructureObjectIds,
  failedObjectIds,
  failedStructureObjectIds,
  reprocessingObjectIds,
  loadObjectsByType,
  loadObjectStructure,
  loadModules,
  reprocessObject
}: {
  search: string;
  setSearch: (value: string) => void;
  treeGroups: Map<string, ObjectTreeItem[]>;
  objectTypeCounts: Map<string, number>;
  expandedGroups: string[];
  expandedObjects: number[];
  setExpandedGroups: (value: string[] | ((current: string[]) => string[])) => void;
  setExpandedObjects: (value: number[] | ((current: number[]) => number[])) => void;
  objects: MetadataObject[];
  selectedObjectInfo: MetadataObject | null;
  selectedObject: string;
  selectObject: (object: MetadataObject) => void;
  setSelectedObject: (value: string) => void;
  selectedModuleId: number | null;
  setSelectedModuleId: (value: number) => void;
  functions: FunctionInfo[];
  selectedModule: ModuleInfo | null;
  selectedFunction: FunctionInfo | null;
  setSelectedFunctionId: (value: number) => void;
  elements: CodeElement[];
  calls: CallInfo[];
  graphCalls: CallInfo[];
  metadataFields: MetadataField[];
  metadataDependencies: MetadataDependency[];
  modulesById: Map<number, ModuleInfo>;
  loadedObjectTypes: string[];
  loadedObjectIds: number[];
  loadedStructureObjectIds: number[];
  loadingObjectIds: number[];
  loadingStructureObjectIds: number[];
  failedObjectIds: number[];
  failedStructureObjectIds: number[];
  reprocessingObjectIds: number[];
  loadObjectsByType: (objectType: string) => Promise<void>;
  loadObjectStructure: (objectId: number) => Promise<void>;
  loadModules: (objectId: number) => Promise<void>;
  reprocessObject: (objectId: number) => Promise<void>;
}) {
  const selectedOwner = selectedFunction ? qualifiedFunctionName(selectedFunction, selectedModule) : "";
  const [workspacePage, setWorkspacePage] = useState<"methods" | "fields">("methods");
  const [functionDescription, setFunctionDescription] = useState<FunctionDescription | null>(null);
  const [deepFunctionDescription, setDeepFunctionDescription] = useState<FunctionDescription | null>(null);
  const [descriptionLoading, setDescriptionLoading] = useState(false);
  const [deepDescriptionLoading, setDeepDescriptionLoading] = useState(false);
  const [descriptionError, setDescriptionError] = useState<string | null>(null);
  const [deepDescriptionError, setDeepDescriptionError] = useState<string | null>(null);
  const [focusedCodeLine, setFocusedCodeLine] = useState<number | null>(null);
  const [graphZoom, setGraphZoom] = useState(1);
  const [diagnostics, setDiagnostics] = useState<DiagnosticItem[]>([]);
  const [dataflowRows, setDataflowRows] = useState<DataflowItem[]>([]);
  const [typeInfoRows, setTypeInfoRows] = useState<TypeInfoItem[]>([]);
  const [callGraphEvents, setCallGraphEvents] = useState<CallGraphEventItem[]>([]);
  const [clientServerEdgeCount, setClientServerEdgeCount] = useState(0);
  const [centralityByLabel, setCentralityByLabel] = useState<Record<string, number>>({});
  const [diagnosticsFilter, setDiagnosticsFilter] = useState("");
  const [selectedFieldId, setSelectedFieldId] = useState<number | null>(null);
  const [fieldUsages, setFieldUsages] = useState<FieldUsageResponse | null>(null);
  const [fieldUsageError, setFieldUsageError] = useState<string | null>(null);
  const [objectExtensions, setObjectExtensions] = useState<ObjectExtensions>({ forms: [], eventSubscriptions: [] });
  const treeViewRef = useRef<HTMLDivElement | null>(null);
  const [treeScrollTop, setTreeScrollTop] = useState(0);
  const [treeViewportHeight, setTreeViewportHeight] = useState(0);
  const selectedObjectId = selectedObjectInfo?.id;
  const reprocessingSelectedObject = selectedObjectId !== undefined && reprocessingObjectIds.includes(selectedObjectId);
  const treeRowHeight = 24;
  const treeOverscan = 8;
  const focusCodeLine = (line?: number) => {
    setFocusedCodeLine(lineInSelectedFunction(line, selectedFunction) ? line ?? null : null);
  };

  useEffect(() => {
    let cancelled = false;
    const loadSemanticPanels = async () => {
      try {
        const [diagRes, flowRes, graphRes, typeRes, eventsRes] = await Promise.all([
          fetchJson<{ items: DiagnosticItem[] }>("/api/metavision/diagnostics?limit=500"),
          fetchJson<{ items: DataflowItem[] }>("/api/metavision/dataflow"),
          fetchJson<{ nodes: Array<{ node_id: string; centrality_score: number }>; edges?: Array<{ crosses_client_to_server: boolean }> }>("/api/metavision/callgraph-centrality"),
          fetchJson<{ items: TypeInfoItem[] }>("/api/metavision/type-info"),
          fetchJson<{ items: CallGraphEventItem[] }>("/api/metavision/callgraph-events")
        ]);
        if (cancelled) return;
        setDiagnostics(diagRes.items ?? []);
        setDataflowRows(flowRes.items ?? []);
        setTypeInfoRows(typeRes.items ?? []);
        setCallGraphEvents(eventsRes.items ?? []);
        const map: Record<string, number> = {};
        for (const node of graphRes.nodes ?? []) {
          map[node.node_id] = node.centrality_score;
        }
        setCentralityByLabel(map);
        setClientServerEdgeCount(
          (graphRes.edges ?? []).filter((edge) => edge.crosses_client_to_server).length
        );
      } catch {
        if (!cancelled) {
          setDiagnostics([]);
          setDataflowRows([]);
          setTypeInfoRows([]);
          setCallGraphEvents([]);
          setClientServerEdgeCount(0);
          setCentralityByLabel({});
        }
      }
    };
    loadSemanticPanels();
    return () => {
      cancelled = true;
    };
  }, []);
  const handleTreeKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    const tree = event.currentTarget;
    const current = document.activeElement as HTMLElement | null;
    const targets = Array.from(tree.querySelectorAll<HTMLElement>(".tree-focus-target"))
      .filter((element) => !element.hasAttribute("disabled") && element.offsetParent !== null);
    const currentIndex = current ? targets.indexOf(current) : -1;
    const currentRowIndex = Number(current?.dataset.rowIndex ?? currentIndex);
    const focusAt = (index: number) => {
      targets[Math.max(0, Math.min(targets.length - 1, index))]?.focus();
    };
    const focusRowAt = (rowIndex: number) => {
      const nextIndex = Math.max(0, Math.min(treeRows.length - 1, rowIndex));
      tree.scrollTop = nextIndex * treeRowHeight;
      requestAnimationFrame(() => {
        const next = tree.querySelector<HTMLElement>(`.tree-focus-target[data-row-index="${nextIndex}"]`);
        if (next) {
          next.focus();
        } else {
          focusAt(nextIndex > currentRowIndex ? targets.length - 1 : 0);
        }
      });
    };

    if (event.key === "ArrowDown") {
      event.preventDefault();
      if (currentIndex === targets.length - 1 && currentRowIndex < treeRows.length - 1) {
        focusRowAt(currentRowIndex + 1);
      } else {
        focusAt(currentIndex < 0 ? 0 : currentIndex + 1);
      }
      return;
    }
    if (event.key === "ArrowUp") {
      event.preventDefault();
      if (currentIndex === 0 && currentRowIndex > 0) {
        focusRowAt(currentRowIndex - 1);
      } else {
        focusAt(currentIndex < 0 ? targets.length - 1 : currentIndex - 1);
      }
      return;
    }
    if (event.key === "Home") {
      event.preventDefault();
      focusRowAt(0);
      return;
    }
    if (event.key === "End") {
      event.preventDefault();
      focusRowAt(treeRows.length - 1);
      return;
    }
    if (event.key === "ArrowRight" || event.key === "ArrowLeft") {
      if (!current) return;
      const control = current.classList.contains("tree-group-title")
        ? current
        : current.closest(".tree-row")?.querySelector<HTMLElement>(".tree-toggle");
      const expanded = control?.getAttribute("aria-expanded");
      if (!control || expanded === null) return;
      const shouldExpand = event.key === "ArrowRight" && expanded === "false";
      const shouldCollapse = event.key === "ArrowLeft" && expanded === "true";
      if (shouldExpand || shouldCollapse) {
        event.preventDefault();
        control.click();
      }
    }
  };
  const toggleGroup = (group: string) => {
    setExpandedGroups((current) => toggleInList(current, group));
    if (!search.trim() && !loadedObjectTypes.includes(group)) {
      loadObjectsByType(group).catch(() => undefined);
    }
  };
  const toggleObject = (object: ObjectTreeItem) => {
    setExpandedObjects((current) => toggleInList(current, object.id));
    selectObject(object);
  };

  useEffect(() => {
    const element = treeViewRef.current;
    if (!element) return;
    const updateHeight = () => setTreeViewportHeight(element.clientHeight);
    updateHeight();
    const observer = new ResizeObserver(updateHeight);
    observer.observe(element);
    return () => observer.disconnect();
  }, []);

  const treeRows = useMemo<TreeVirtualRow[]>(() => {
    const rows: TreeVirtualRow[] = [];
    for (const [group, items] of treeGroups.entries()) {
      rows.push({ kind: "group", key: `group:${group}`, group, items });
      if (!expandedGroups.includes(group)) continue;
      if (!loadedObjectTypes.includes(group) && !search.trim()) {
        rows.push({ kind: "group-loading", key: `group-loading:${group}` });
      }
      for (const item of items) {
        rows.push({ kind: "object", key: `object:${item.id}`, item });
        if (!expandedObjects.includes(item.id)) continue;
        rows.push({ kind: "fields", key: `fields:${item.id}`, item });
        if (loadingStructureObjectIds.includes(item.id)) {
          rows.push({ kind: "message", key: `fields-loading:${item.id}`, text: "Загрузка реквизитов...", className: "nested" });
        }
        if (failedStructureObjectIds.includes(item.id)) {
          rows.push({ kind: "message", key: `fields-error:${item.id}`, text: "Ошибка загрузки реквизитов", className: "nested error-text" });
        }
        if (loadingObjectIds.includes(item.id) && item.modules.length === 0) {
          rows.push({ kind: "message", key: `modules-loading:${item.id}`, text: "Загрузка модулей...", className: "nested" });
        }
        if (failedObjectIds.includes(item.id) && item.modules.length === 0) {
          rows.push({ kind: "message", key: `modules-error:${item.id}`, text: "Ошибка загрузки модулей", className: "nested error-text" });
        }
        if (loadedObjectIds.includes(item.id) && item.modules.length === 0) {
          rows.push({ kind: "message", key: `modules-empty:${item.id}`, text: "Модулей нет", className: "nested" });
        }
        for (const module of item.modules) {
          rows.push({ kind: "module", key: `module:${module.id}`, item, module });
        }
      }
    }
    return rows;
  }, [
    treeGroups,
    expandedGroups,
    expandedObjects,
    loadedObjectTypes,
    loadedObjectIds,
    loadingObjectIds,
    loadingStructureObjectIds,
    failedObjectIds,
    failedStructureObjectIds,
    search
  ]);

  const treeStartIndex = Math.max(0, Math.floor(treeScrollTop / treeRowHeight) - treeOverscan);
  const treeVisibleCount = Math.ceil((treeViewportHeight || 420) / treeRowHeight) + treeOverscan * 2;
  const treeEndIndex = Math.min(treeRows.length, treeStartIndex + treeVisibleCount);
  const visibleTreeRows = treeRows.slice(treeStartIndex, treeEndIndex);
  const treeTotalHeight = treeRows.length * treeRowHeight;
  async function loadFunctionDescription(functionId: number) {
    if (!Number.isFinite(functionId)) return;
    const data = await fetchJson<FunctionDescription>(`/api/metavision/function-description?functionId=${functionId}`);
    setFunctionDescription(data);
  }

  async function loadDeepFunctionDescription(functionId: number) {
    if (!Number.isFinite(functionId)) return;
    const data = await fetchJson<FunctionDescription>(`/api/metavision/function-description?functionId=${functionId}&mode=deep`);
    setDeepFunctionDescription(data);
  }

  async function generateFunctionDescription() {
    const functionId = selectedFunction?.id;
    if (!Number.isFinite(functionId)) {
      setDescriptionError("Выберите метод перед построением описания");
      return;
    }
    setDescriptionLoading(true);
    setDescriptionError(null);
    try {
      const response = await metaVisionFetch(
        withDatabase(`/api/metavision/function-description?functionId=${functionId}&generate=1`),
        { cache: "no-store" }
      );
      const data = await readJsonResponse<FunctionDescription>(response, "Не удалось получить описание метода");
      setFunctionDescription(data as FunctionDescription);
    } catch (err) {
      setDescriptionError(err instanceof Error ? err.message : "Не удалось получить описание метода");
    } finally {
      setDescriptionLoading(false);
    }
  }

  async function generateDeepFunctionDescription() {
    const functionId = selectedFunction?.id;
    if (!Number.isFinite(functionId)) {
      setDeepDescriptionError("Выберите метод перед глубоким анализом");
      return;
    }
    setDeepDescriptionLoading(true);
    setDeepDescriptionError(null);
    try {
      const response = await fetch(
        `${browserBackend}/api/function-description?functionId=${functionId}&generate=1&mode=deep`,
        { cache: "no-store" }
      );
      const data = await readJsonResponse<FunctionDescription>(response, "Не удалось выполнить глубокий анализ метода");
      setDeepFunctionDescription(data as FunctionDescription);
    } catch (err) {
      setDeepDescriptionError(err instanceof Error ? err.message : "Не удалось выполнить глубокий анализ метода");
    } finally {
      setDeepDescriptionLoading(false);
    }
  }

  useEffect(() => {
    setFunctionDescription(null);
    setDeepFunctionDescription(null);
    setDescriptionError(null);
    setDeepDescriptionError(null);
    setFocusedCodeLine(null);
    if (selectedFunction?.id !== undefined && Number.isFinite(selectedFunction.id)) {
      loadFunctionDescription(selectedFunction.id).catch(() => undefined);
      loadDeepFunctionDescription(selectedFunction.id).catch(() => undefined);
    }
  }, [selectedFunction?.id]);

  useEffect(() => {
    if (!selectedObjectInfo?.id) {
      setObjectExtensions({ forms: [], eventSubscriptions: [] });
      return;
    }
    fetchJson<ObjectExtensions>(`/api/metavision/object-extensions?objectId=${selectedObjectInfo.id}`)
      .then(setObjectExtensions)
      .catch(() => setObjectExtensions({ forms: [], eventSubscriptions: [] }));
  }, [selectedObjectInfo?.id]);

  useEffect(() => {
    setSelectedFieldId(null);
    setFieldUsages(null);
    setFieldUsageError(null);
  }, [selectedObjectInfo?.id]);

  useEffect(() => {
    const objectId = selectedObjectInfo?.id;
    if (
      workspacePage === "fields" &&
      objectId !== undefined &&
      !loadedStructureObjectIds.includes(objectId) &&
      !loadingStructureObjectIds.includes(objectId) &&
      !failedStructureObjectIds.includes(objectId)
    ) {
      loadObjectStructure(objectId).catch(() => undefined);
    }
  }, [
    workspacePage,
    selectedObjectInfo?.id,
    loadedStructureObjectIds,
    loadingStructureObjectIds,
    failedStructureObjectIds
  ]);

  useEffect(() => {
    if (selectedFieldId === null) return;
    setFieldUsages(null);
    setFieldUsageError(null);
    fetchJson<FieldUsageResponse>(`/api/metavision/field-usages?fieldId=${selectedFieldId}`)
      .then((data) => {
        setFieldUsages(data);
        setFieldUsageError(null);
      })
      .catch((err) => {
        setFieldUsages(null);
        setFieldUsageError(err instanceof Error ? err.message : "Не удалось получить использования реквизита");
      });
  }, [selectedFieldId]);

  return (
    <div className="analyzer-grid">
      <aside className="panel tree-panel">
        <div className="search-row">
          <input 
            className="mv-input" 
            value={search} 
            onChange={(event) => setSearch(event.target.value)} 
            placeholder="Поиск объектов и модулей..." 
            aria-label="Поиск объектов и модулей"
          />
          <button className="btn btn-primary icon" type="button" aria-label="Найти объекты и модули" title="Найти">
            <Search aria-hidden="true" size={18} strokeWidth={2} />
          </button>
          <button 
            className="btn btn-secondary icon" 
            onClick={() => setSearch("")}
            type="button"
            aria-label="Очистить поиск"
            title="Очистить поиск"
          >
            <Trash2 aria-hidden="true" size={18} strokeWidth={2} />
          </button>
        </div>
        <div className="tree-actions">
          <button
            className="btn btn-secondary"
            style={{ flex: 1 }}
            onClick={() => {
              const groups = Array.from(treeGroups.keys());
              setExpandedGroups(groups);
              setExpandedObjects(Array.from(treeGroups.values()).flat().map((item) => item.id));
              if (!search.trim()) {
                groups
                  .filter((group) => !loadedObjectTypes.includes(group))
                  .forEach((group) => loadObjectsByType(group).catch(() => undefined));
              }
            }}
          >
            <ChevronDown aria-hidden="true" size={16} strokeWidth={2} /> Развернуть всё
          </button>
          <button
            className="btn btn-secondary"
            style={{ flex: 1 }}
            onClick={() => {
              setExpandedGroups([]);
              setExpandedObjects([]);
            }}
          >
            <ChevronUp aria-hidden="true" size={16} strokeWidth={2} /> Свернуть всё
          </button>
        </div>
        <div
          className="tree-view"
          onKeyDown={handleTreeKeyDown}
          onScroll={(event) => setTreeScrollTop(event.currentTarget.scrollTop)}
          ref={treeViewRef}
          role="tree"
          aria-label="Дерево объектов конфигурации"
        >
          <div className="tree-virtual-spacer" style={{ height: treeTotalHeight }}>
            {visibleTreeRows.map((row, localIndex) => {
              const index = treeStartIndex + localIndex;
              const top = index * treeRowHeight;
              if (row.kind === "group") {
                const isExpanded = expandedGroups.includes(row.group);
                return (
                  <div className="tree-virtual-row" key={row.key} style={{ transform: `translateY(${top}px)` }}>
                    <button
                      aria-expanded={isExpanded}
                      aria-level={1}
                      aria-posinset={index + 1}
                      aria-setsize={treeRows.length}
                      className="tree-group-title tree-focus-target"
                      data-row-index={index}
                      onClick={() => toggleGroup(row.group)}
                      role="treeitem"
                      type="button"
                    >
                      <span className="tree-group-toggle">{isExpanded ? "−" : "+"}</span>
                      <strong title={row.group}>{objectTypeDisplayName(row.group)}</strong>
                      <em>{search.trim() ? row.items.length : objectTypeCounts.get(row.group) ?? row.items.length}</em>
                    </button>
                  </div>
                );
              }
              if (row.kind === "group-loading") {
                return (
                  <div className="tree-virtual-row" key={row.key} style={{ transform: `translateY(${top}px)` }}>
                    <div className="tree-empty">Загрузка...</div>
                  </div>
                );
              }
              if (row.kind === "message") {
                return (
                  <div className="tree-virtual-row" key={row.key} style={{ transform: `translateY(${top}px)` }}>
                    <div className={`tree-empty ${row.className ?? ""}`}>{row.text}</div>
                  </div>
                );
              }
              if (row.kind === "object") {
                const isExpanded = expandedObjects.includes(row.item.id);
                const isSelected = row.item.id === selectedObjectInfo?.id;
                return (
                  <div className="tree-virtual-row" key={row.key} style={{ transform: `translateY(${top}px)` }}>
                    <div className={isSelected ? "tree-row object selected" : "tree-row object"}>
                      <button
                        aria-expanded={isExpanded}
                        aria-label={`${isExpanded ? "Свернуть" : "Развернуть"} ${row.item.object_name}`}
                        className="tree-toggle"
                        onClick={() => toggleObject(row.item)}
                        type="button"
                      >
                        {isExpanded ? "−" : "+"}
                      </button>
                      <button
                        aria-expanded={isExpanded}
                        aria-level={2}
                        aria-posinset={index + 1}
                        aria-selected={isSelected}
                        aria-setsize={treeRows.length}
                        className="tree-label tree-focus-target"
                        data-row-index={index}
                        onClick={() => selectObject(row.item)}
                        role="treeitem"
                        title={row.item.full_name}
                        type="button"
                      >
                        <span className="tree-node-icon">{iconForType(row.item.object_type)}</span>
                        <span className="tree-node-text">{row.item.object_name}</span>
                      </button>
                    </div>
                  </div>
                );
              }
              if (row.kind === "fields") {
                const isSelected = workspacePage === "fields" && row.item.id === selectedObjectInfo?.id;
                return (
                  <div className="tree-virtual-row" key={row.key} style={{ transform: `translateY(${top}px)` }}>
                    <div className="tree-module-block service">
                      <div className={isSelected ? "tree-row module service selected" : "tree-row module service"}>
                        <button
                          aria-level={3}
                          aria-posinset={index + 1}
                          aria-selected={isSelected}
                          aria-setsize={treeRows.length}
                          className="tree-label tree-focus-target"
                          data-row-index={index}
                          onClick={() => {
                            selectObject(row.item);
                            setWorkspacePage("fields");
                          }}
                          role="treeitem"
                          title={`${row.item.full_name}.Реквизиты`}
                          type="button"
                        >
                          <span className="tree-node-icon">▦</span>
                          <span className="tree-node-text">Реквизиты</span>
                        </button>
                      </div>
                    </div>
                  </div>
                );
              }
              const isSelected = row.module.id === selectedModuleId;
              return (
                <div className="tree-virtual-row" key={row.key} style={{ transform: `translateY(${top}px)` }}>
                  <div className="tree-module-block">
                    <div className={isSelected ? "tree-row module selected" : "tree-row module"}>
                      <button
                        aria-level={3}
                        aria-posinset={index + 1}
                        aria-selected={isSelected}
                        aria-setsize={treeRows.length}
                        className="tree-label tree-focus-target"
                        data-row-index={index}
                        onClick={() => {
                          selectObject(row.item);
                          setSelectedModuleId(row.module.id);
                          setWorkspacePage("methods");
                        }}
                        role="treeitem"
                        title={moduleQualifiedName(row.module)}
                        type="button"
                      >
                        <span className="tree-node-icon">{iconForModule(row.module)}</span>
                        <span className="tree-node-text">{moduleDisplayName(row.module)}</span>
                      </button>
                    </div>
                  </div>
                </div>
              );
            })}
          </div>
        </div>
      </aside>

      <section className="workspace-panel">
        <div className="workspace-head">
          <div style={{ display: "flex", justifyContent: "space-between", alignItems: "flex-start" }}>
            <div>
              <h2 className="header">
                {workspacePage === "methods"
                  ? (selectedFunction?.function_name ?? selectedModule?.module_name ?? selectedObjectInfo?.object_name ?? "Выберите элемент для анализа")
                  : (selectedObjectInfo?.object_name ?? "Выберите объект для просмотра реквизитов")}
              </h2>
              <div className="owner-strip" title={selectedOwner || (selectedModule ? moduleQualifiedName(selectedModule) : selectedObject)}>
                {workspacePage === "methods"
                  ? (selectedOwner || (selectedModule ? moduleQualifiedName(selectedModule) : selectedObject || "Конфигурация не выбрана"))
                  : (selectedObject || "Конфигурация не выбрана")}
              </div>
              {!selectedObjectInfo && (
                <p className="workspace-hint">
                  Выберите объект в дереве слева, чтобы открыть методы, реквизиты, граф зависимостей и исходный код.
                </p>
              )}
            </div>
            <div style={{ display: "flex", gap: "8px", alignItems: "center" }}>
              <div className="tree-actions" style={{ margin: 0 }}>
                <button
                  className="btn btn-secondary"
                  style={{ height: "30px", fontSize: "12px" }}
                  disabled={!selectedObjectId || reprocessingSelectedObject}
                  onClick={() => {
                    if (selectedObjectId) {
                      reprocessObject(selectedObjectId).catch(() => undefined);
                    }
                  }}
                  title="Повторно прочитать модули и реквизиты выбранного объекта из файлов конфигурации"
                >
                  {reprocessingSelectedObject ? <Loader2 aria-hidden="true" size={14} className="spin" /> : <Database aria-hidden="true" size={14} />}
                  Обработать объект
                </button>
                <button
                  className={workspacePage === "methods" ? "btn btn-primary" : "btn btn-secondary"}
                  style={{ height: "30px", fontSize: "12px" }}
                  onClick={() => setWorkspacePage("methods")}
                >
                  Методы
                </button>
                <button
                  className={workspacePage === "fields" ? "btn btn-primary" : "btn btn-secondary"}
                  style={{ height: "30px", fontSize: "12px" }}
                  onClick={() => setWorkspacePage("fields")}
                >
                  Реквизиты
                </button>
              </div>
              <button className="help" style={{ color: "var(--text-muted)" }} type="button" aria-label="Справка по рабочей области" title="Справка">
                <HelpCircle aria-hidden="true" size={20} strokeWidth={1.5} />
              </button>
            </div>
          </div>
        </div>

        <div className="workspace-body">
          <section className="panel function-list">
            <div className="panel-heading" style={{ padding: "12px", borderBottom: "1px solid var(--border)" }}>
              <h3 className="header" style={{ fontSize: "14px" }}>
                {workspacePage === "methods" ? "Методы модуля" : "Реквизиты объекта"}
              </h3>
              <span className="caption">{workspacePage === "methods" ? functions.length : metadataFields.length}</span>
            </div>
            {workspacePage === "methods" ? (
              <div className="table-scroll">
                <table className="mv-table">
                  <tbody>
                    {functions.map((fn) => (
                      <tr className={fn.id === selectedFunction?.id ? "selected-row" : ""} key={fn.id} onClick={() => setSelectedFunctionId(fn.id)}>
                        <td style={{ width: "24px", color: "var(--accent)", fontWeight: "bold" }}>
                          {fn.function_type === "FUNCTION" ? "f" : "p"}
                        </td>
                        <td title={qualifiedFunctionName(fn, selectedModule)} style={{ cursor: "pointer" }}>
                          {fn.function_name}
                        </td>
                        <td style={{ width: "40px", color: "var(--text-muted)", textAlign: "right", fontSize: "11px" }}>
                          {fn.line_count}
                        </td>
                      </tr>
                    ))}
                    {functions.length === 0 && (
                      <tr>
                        <td colSpan={3} style={{ textAlign: "center", padding: "20px", color: "var(--text-muted)" }}>
                          Нет функций
                        </td>
                      </tr>
                    )}
                  </tbody>
                </table>
              </div>
            ) : (
              <div className="table-scroll">
                <table className="mv-table fields-table">
                  <thead>
                    <tr>
                      <th>Реквизит</th>
                      <th>Тип</th>
                      <th>Цель</th>
                    </tr>
                  </thead>
                  <tbody>
                    {metadataFields.map((field) => (
                      <tr
                        className={field.id === selectedFieldId ? "selected-row" : ""}
                        key={field.id}
                        onClick={() => setSelectedFieldId(field.id)}
                      >
                        <td title={field.full_path}>{field.full_path}</td>
                        <td title={field.type_name ?? ""}>{field.type_name ?? "—"}</td>
                        <td title={field.target_full_name ?? ""}>{field.target_full_name ?? "—"}</td>
                      </tr>
                    ))}
                    {metadataFields.length === 0 && (
                      <tr>
                        <td colSpan={3} style={{ textAlign: "center", padding: "20px", color: "var(--text-muted)" }}>
                          Нет реквизитов
                        </td>
                      </tr>
                    )}
                  </tbody>
                </table>
              </div>
            )}
          </section>

          <section className="work-surface">
            <div className="panel graph-panel">
              <div className="panel-heading" style={{ padding: "12px", borderBottom: "1px solid var(--border)" }}>
                <span className="header" style={{ fontSize: "14px" }}>Граф вызовов и зависимостей</span>
              </div>
              <div className="graph-toolbar" style={{ margin: "12px", background: "var(--bg-main)", borderRadius: "8px" }}>
                <button className="btn btn-secondary" style={{ height: "32px", fontSize: "12px" }} onClick={() => setGraphZoom(1)} type="button">
                  Сбросить масштаб
                </button>
                <button
                  className="btn btn-secondary"
                  style={{ height: "32px", width: "32px", padding: 0 }}
                  onClick={() => setGraphZoom((value) => Math.max(0.45, Math.round((value - 0.1) * 100) / 100))}
                  aria-label="Уменьшить масштаб графа"
                  title="Уменьшить"
                  type="button"
                >
                  −
                </button>
                <button
                  className="btn btn-secondary"
                  style={{ height: "32px", minWidth: "58px", padding: "0 8px" }}
                  onClick={() => setGraphZoom(1)}
                  aria-label="Сбросить масштаб графа"
                  title="Сбросить масштаб"
                  type="button"
                >
                  {Math.round(graphZoom * 100)}%
                </button>
                <button
                  className="btn btn-secondary"
                  style={{ height: "32px", width: "32px", padding: 0 }}
                  onClick={() => setGraphZoom((value) => Math.min(2.2, Math.round((value + 0.1) * 100) / 100))}
                  aria-label="Увеличить масштаб графа"
                  title="Увеличить"
                  type="button"
                >
                  +
                </button>
              </div>
              <div className="graph-canvas" style={{ margin: "0 12px 12px 12px", flex: 1 }}>
                {clientServerEdgeCount > 0 && workspacePage === "methods" && (
                  <div className="caption" style={{ padding: "4px 8px", marginBottom: 4 }}>
                    Client→Server рёбер: {clientServerEdgeCount}
                  </div>
                )}
                <div className="graph-zoom-content" style={{ transform: `scale(${graphZoom})` }}>
                  {workspacePage === "methods" ? (
                    <FunctionCallGraph
                      selectedFunction={selectedFunction}
                      selectedModule={selectedModule}
                      calls={graphCalls}
                      modulesById={modulesById}
                      centralityByLabel={centralityByLabel}
                      onSelectFunction={setSelectedFunctionId}
                      onFocusCodeLine={focusCodeLine}
                    />
                  ) : (
                    <MetadataDependencyGraph
                      selectedObject={selectedObjectInfo}
                      fields={metadataFields}
                      dependencies={metadataDependencies}
                      onSelectObject={setSelectedObject}
                    />
                  )}
                </div>
              </div>
            </div>

            {workspacePage === "methods" && (
              <div className="code-inspector-row">
                <DiagnosticsPanel
                  diagnostics={diagnostics}
                  dataflowRows={dataflowRows.filter((row) =>
                    !selectedModule?.file_path || row.file_path.includes(selectedModule.file_path.split("/").pop() ?? "")
                  )}
                  typeInfoRows={typeInfoRows.filter((row) =>
                    !selectedModule?.file_path || row.file_path.includes(selectedModule.file_path.split("/").pop() ?? "")
                  )}
                  callGraphEvents={callGraphEvents.filter((row) =>
                    !selectedModule?.file_path || row.file_path.includes(selectedModule.file_path.split("/").pop() ?? "")
                  )}
                  filter={diagnosticsFilter}
                  onFilterChange={setDiagnosticsFilter}
                  onFocusLine={focusCodeLine}
                />
                <div className="panel code-panel">
                  <div className="panel-heading" style={{ padding: "12px", borderBottom: "1px solid var(--border)", display: "flex", justifyContent: "space-between" }}>
                    <h2 className="header" style={{ fontSize: "14px" }}>Исходный код</h2>
                    <div style={{ display: "flex", gap: "8px" }}>
                      <button
                        className="btn btn-primary"
                        style={{ height: "30px", fontSize: "12px" }}
                        disabled={!selectedFunction || !Number.isFinite(selectedFunction.id) || descriptionLoading || deepDescriptionLoading}
                        onClick={generateFunctionDescription}
                      >
                        {descriptionLoading ? <Loader2 size={14} className="spin" /> : <Search size={14} />}
                        Краткое описание метода
                      </button>
                      <button
                        className="btn btn-secondary"
                        style={{ height: "30px", fontSize: "12px" }}
                        disabled={!selectedFunction || !Number.isFinite(selectedFunction.id) || descriptionLoading || deepDescriptionLoading}
                        onClick={generateDeepFunctionDescription}
                        title="Глубокий анализ через Ollama qwen3.6:27b на 192.168.1.116"
                      >
                        {deepDescriptionLoading ? <Loader2 size={14} className="spin" /> : <Search size={14} />}
                        Глубокий анализ
                      </button>
                    </div>
                  </div>
                  <div style={{ padding: "12px", display: "flex", flexDirection: "column", gap: "12px", flex: 1, overflow: "hidden" }}>
                    {(functionDescription?.description || descriptionError) && (
                      <div className={descriptionError ? "function-description error" : "function-description"}>
                        {descriptionError || functionDescription?.description}
                      </div>
                    )}
                    {(deepFunctionDescription?.description || deepDescriptionError) && (
                      <div className={deepDescriptionError ? "function-description error" : "function-description"}>
                        {deepDescriptionError || deepFunctionDescription?.description}
                      </div>
                    )}
                    <CodeViewer selectedFunction={selectedFunction} focusedLine={focusedCodeLine} />
                  </div>
                </div>

                <aside className="panel inspector-panel">
                  <h3 className="header" style={{ fontSize: "14px", padding: "16px 16px 0 16px" }}>Инспектор</h3>
                  <div style={{ padding: "0 16px 16px 16px", display: "flex", flexDirection: "column", gap: "20px", overflow: "auto" }}>
                    <dl className="inspector-list">
                      <dt>Объект</dt>
                      <dd title={selectedObjectInfo?.full_name}>{selectedObjectInfo?.object_name || "—"}</dd>
                      <dt>Тип</dt>
                      <dd>{selectedObjectInfo?.object_type || "—"}</dd>
                      <dt>Модуль</dt>
                      <dd title={selectedModule ? moduleQualifiedName(selectedModule) : ""}>
                        {selectedModule ? moduleDisplayName(selectedModule) : "—"}
                      </dd>
                      <dt>Метод</dt>
                      <dd title={selectedFunction?.function_name}>{selectedFunction?.function_name || "—"}</dd>
                      <dt>Строки</dt>
                      <dd>{selectedFunction ? `${selectedFunction.start_line} – ${selectedFunction.end_line}` : "—"}</dd>
                    </dl>

                    <div className="inspector-section">
                      <div className="subheader" style={{ fontSize: "12px", color: "var(--text-muted)", textTransform: "uppercase", letterSpacing: "0.05em" }}>
                        Вызовы функций ({calls.length})
                      </div>
                      <div className="call-list" style={{ borderRadius: "8px", border: "1px solid var(--border)" }}>
                        {calls.length === 0 && (
                          <div style={{ padding: "12px", textAlign: "center", color: "var(--text-muted)", fontSize: "12px" }}>
                            Нет вызовов
                          </div>
                        )}
                        {calls.slice(0, 50).map((call) => (
                          <div
                            className={`call-row ${call.callee_function_id ? "" : "unresolved"} ${call.start_line === focusedCodeLine ? "focused" : ""} ${lineInSelectedFunction(call.start_line, selectedFunction) ? "" : "external"}`}
                            key={call.element_id}
                            onClick={() => {
                              focusCodeLine(call.start_line);
                            }}
                            title={lineInSelectedFunction(call.start_line, selectedFunction) ? call.element_text : `${call.element_text}\n\nСтрока вне текущего исходного кода`}
                          >
                            <span>{call.start_line}</span>
                            <strong>
                              {callTargetName(call, modulesById)}
                            </strong>
                          </div>
                        ))}
                      </div>
                    </div>

                    <div className="inspector-section">
                      <div className="subheader" style={{ fontSize: "12px", color: "var(--text-muted)", textTransform: "uppercase", letterSpacing: "0.05em" }}>
                        Формы и подписки
                      </div>
                      <div className="call-list" style={{ borderRadius: "8px", border: "1px solid var(--border)" }}>
                        {objectExtensions.forms.length === 0 && objectExtensions.eventSubscriptions.length === 0 && (
                          <div style={{ padding: "12px", textAlign: "center", color: "var(--text-muted)", fontSize: "12px" }}>
                            Нет обработчиков форм и подписок
                          </div>
                        )}
                        {objectExtensions.forms.slice(0, 20).map((form) => (
                          <div className="call-row" key={`form-${form.id}`} title={form.handlers_json ?? ""}>
                            <span>form</span>
                            <strong>{form.form_name} ({parseHandlersCount(form.handlers_json)})</strong>
                          </div>
                        ))}
                        {objectExtensions.eventSubscriptions.slice(0, 20).map((subscription) => (
                          <div className="call-row" key={`subscription-${subscription.id}`} title={subscription.sources_json ?? ""}>
                            <span>sub</span>
                            <strong>{subscription.name} → {subscription.handler_module}.{subscription.handler_proc}</strong>
                          </div>
                        ))}
                      </div>
                    </div>
                  </div>
                </aside>
              </div>
            )}

            {workspacePage === "fields" && (
              <FieldUsagePanel
                selectedField={metadataFields.find((field) => field.id === selectedFieldId) ?? null}
                usages={fieldUsages}
                error={fieldUsageError}
                onSelectFunction={setSelectedFunctionId}
                onOpenMethods={() => setWorkspacePage("methods")}
              />
            )}
          </section>
        </div>
      </section>
    </div>
  );
}

function FieldUsagePanel({
  selectedField,
  usages,
  error,
  onSelectFunction,
  onOpenMethods
}: {
  selectedField: MetadataField | null;
  usages: FieldUsageResponse | null;
  error: string | null;
  onSelectFunction: (value: number) => void;
  onOpenMethods: () => void;
}) {
  return (
    <div className="field-usage-grid">
      <section className="panel field-usage-panel">
        <div className="panel-heading field-usage-heading">
          <div>
            <h3 className="header" style={{ fontSize: "14px" }}>Использование реквизита в коде</h3>
            <p className="caption">{selectedField ? metadataFieldTitle(selectedField) : "Выберите реквизит в списке слева"}</p>
          </div>
          <span className="caption">{usages?.codeUsages.length ?? 0}</span>
        </div>
        <div className="usage-list">
          {error && <div className="usage-empty error">{error}</div>}
          {!selectedField && !error && <div className="usage-empty">Реквизит не выбран</div>}
          {selectedField && !error && usages === null && <div className="usage-empty">Загрузка...</div>}
          {selectedField && usages?.codeUsages.length === 0 && <div className="usage-empty">Использований в коде не найдено</div>}
          {usages?.codeUsages.map((usage, index) => (
            <button
              className="usage-row"
              key={`${usage.function_id}-${usage.line}-${index}`}
              onClick={() => {
                onSelectFunction(usage.function_id);
                onOpenMethods();
              }}
              title={usage.qualified_name}
            >
              <span className="usage-line">{usage.line}</span>
              <strong>{usage.qualified_name}</strong>
              <code>{usage.text}</code>
            </button>
          ))}
        </div>
      </section>

      <section className="panel field-usage-panel">
        <div className="panel-heading field-usage-heading">
          <div>
            <h3 className="header" style={{ fontSize: "14px" }}>Формы и элементы формы</h3>
            <p className="caption">Поиск по обработчикам формы и данным, извлечённым из форм</p>
          </div>
          <span className="caption">{usages?.formUsages.length ?? 0}</span>
        </div>
        <div className="usage-list">
          {!selectedField && <div className="usage-empty">Реквизит не выбран</div>}
          {selectedField && usages?.formUsages.length === 0 && <div className="usage-empty">Совпадений по формам не найдено</div>}
          {usages?.formUsages.map((form) => (
            <div className="usage-row passive" key={form.id} title={form.handlers_json ?? ""}>
              <span className="usage-line">form</span>
              <strong>{form.owner_full_name}.{form.form_name}</strong>
              <code>{form.handlers_json ? truncateMiddle(form.handlers_json, 180) : "Нет обработчиков"}</code>
            </div>
          ))}
        </div>
      </section>
    </div>
  );
}

function FunctionCallGraph({
  selectedFunction,
  selectedModule,
  calls,
  modulesById,
  centralityByLabel,
  onSelectFunction,
  onFocusCodeLine
}: {
  selectedFunction: FunctionInfo | null;
  selectedModule: ModuleInfo | null;
  calls: CallInfo[];
  modulesById: Map<number, ModuleInfo>;
  centralityByLabel: Record<string, number>;
  onSelectFunction: (value: number) => void;
  onFocusCodeLine: (value: number) => void;
}) {
  const graph = useMemo(
    () => buildFunctionCallGraph(selectedFunction, selectedModule, calls, modulesById, centralityByLabel),
    [selectedFunction, selectedModule, calls, modulesById, centralityByLabel]
  );

  if (!selectedFunction) {
    return <div className="graph-empty">Выберите функцию в дереве или списке.</div>;
  }

  const nodeById = new Map(graph.nodes.map((node) => [node.id, node]));

  return (
    <svg
      className="call-graph-svg"
      viewBox={`0 0 ${graph.width} ${graph.height}`}
      width={graph.width}
      height={graph.height}
      role="img"
      aria-label="Граф вызовов функций"
    >
      <defs>
        <marker id="arrow-resolved" markerWidth="10" markerHeight="10" refX="8" refY="3" orient="auto" markerUnits="strokeWidth">
          <path d="M0,0 L0,6 L8,3 z" />
        </marker>
        <marker id="arrow-unresolved" markerWidth="10" markerHeight="10" refX="8" refY="3" orient="auto" markerUnits="strokeWidth">
          <path d="M0,0 L0,6 L8,3 z" />
        </marker>
      </defs>

      {graph.edges.map((edge, index) => {
        const from = nodeById.get(edge.from);
        const to = nodeById.get(edge.to);
        if (!from || !to) return null;
        const x1 = from.x + from.width / 2;
        const y1 = from.y + from.height;
        const x2 = to.x + to.width / 2;
        const y2 = to.y;
        const lane = (index % 8) * 10;
        const midY = y1 + 34 + lane;
        const path = y2 > y1
          ? `M ${x1} ${y1} L ${x1} ${midY} L ${x2} ${midY} L ${x2} ${y2}`
          : `M ${x1} ${y1} C ${x1} ${y1 + 48}, ${x2} ${y2 - 48}, ${x2} ${y2}`;
        const edgeColor = callTypeColor(edge.callType);
        return (
          <g className={`call-graph-edge ${edge.unresolved ? "unresolved" : ""} ${edge.callType}`} key={edge.id}>
            <path 
              d={path} 
              markerEnd={`url(#${edge.unresolved ? "arrow-unresolved" : "arrow-resolved"})`} 
              style={{ stroke: edge.unresolved ? "var(--warning)" : edgeColor, opacity: 0.42, strokeWidth: 1.3 }}
            />
            <text x={(x1 + x2) / 2} y={midY - 5} style={{ fill: edgeColor }}>
              {callTypeLabel(edge.callType)}
            </text>
          </g>
        );
      })}

      {graph.nodes.map((node) => (
        <g
          className={`call-graph-node ${node.kind} ${node.focusLine || (node.functionId && node.kind !== "root") ? "clickable" : ""}`}
          key={node.id}
          onClick={() => {
            if (node.focusLine) {
              onFocusCodeLine(node.focusLine);
              return;
            }
            if (node.functionId && node.kind !== "root") onSelectFunction(node.functionId);
          }}
        >
          <title>{node.callText ?? node.title}</title>
          <rect 
            x={node.x} 
            y={node.y} 
            width={node.width} 
            height={node.height} 
            rx="12" 
            style={{ 
              fill: centralityNodeFill(node.centralityScore ?? 0, node.kind), 
              stroke: node.kind === "root" ? "var(--accent)" : "var(--border)",
              strokeWidth: node.kind === "root" ? 2 : 1
            }} 
          />
          <text className="node-subtitle" x={node.x + 12} y={node.y + 20} style={{ fill: "var(--text-muted)", fontSize: "10px", fontWeight: 600, textTransform: "uppercase" }}>
            {node.subtitle}
          </text>
          <text className="node-label" x={node.x + 12} y={node.y + 43} style={{ fill: "var(--text-main)", fontSize: "13px", fontWeight: 600 }}>
            {truncateMiddle(node.label, 32)}
          </text>
        </g>
      ))}
    </svg>
  );
}

function MetadataDependencyGraph({
  selectedObject,
  fields,
  dependencies,
  onSelectObject
}: {
  selectedObject: MetadataObject | null;
  fields: MetadataField[];
  dependencies: MetadataDependency[];
  onSelectObject: (value: string) => void;
}) {
  const graph = useMemo(
    () => buildMetadataDependencyGraph(selectedObject, fields, dependencies),
    [selectedObject, fields, dependencies]
  );

  if (!selectedObject) {
    return <div className="graph-empty">Выберите объект метаданных в дереве.</div>;
  }

  if (graph.nodes.length <= 1 && graph.edges.length === 0) {
    return (
      <div className="graph-empty">
        Для объекта не найдено ссылочных реквизитов и входящих зависимостей. Если это первая загрузка после обновления,
        перезапустите анализ с очисткой БД, чтобы заполнить таблицы metadata_fields и metadata_dependencies.
      </div>
    );
  }

  const nodeById = new Map(graph.nodes.map((node) => [node.id, node]));

  return (
    <svg
      className="metadata-graph-svg"
      viewBox={`0 0 ${graph.width} ${graph.height}`}
      width={graph.width}
      height={graph.height}
      role="img"
      aria-label="Граф зависимостей реквизитов"
    >
      <defs>
        <marker id="arrow-metadata-outgoing" markerWidth="10" markerHeight="10" refX="8" refY="3" orient="auto" markerUnits="strokeWidth">
          <path d="M0,0 L0,6 L8,3 z" />
        </marker>
        <marker id="arrow-metadata-incoming" markerWidth="10" markerHeight="10" refX="8" refY="3" orient="auto" markerUnits="strokeWidth">
          <path d="M0,0 L0,6 L8,3 z" />
        </marker>
      </defs>

      {graph.edges.map((edge, index) => {
        const from = nodeById.get(edge.from);
        const to = nodeById.get(edge.to);
        if (!from || !to) return null;
        const x1 = from.x + from.width;
        const y1 = from.y + from.height / 2;
        const x2 = to.x;
        const y2 = to.y + to.height / 2;
        const lane = (index % 5) * 8;
        const midX = x1 + Math.max(48, (x2 - x1) / 2) + lane;
        const path = `M ${x1} ${y1} C ${midX} ${y1}, ${midX} ${y2}, ${x2} ${y2}`;
        const labelX = (x1 + x2) / 2;
        const labelY = (y1 + y2) / 2 - 6;
        return (
          <g className={`metadata-graph-edge ${edge.direction}`} key={edge.id}>
            <title>{edge.title}</title>
            <path
              d={path}
              markerEnd={`url(#arrow-metadata-${edge.direction})`}
            />
            <text x={labelX} y={labelY}>
              {truncateMiddle(edge.label, 34)}
            </text>
          </g>
        );
      })}

      {graph.nodes.map((node) => (
        <g
          className={`metadata-graph-node ${node.kind} ${node.kind !== "unresolved" ? "clickable" : ""}`}
          key={node.id}
          onClick={() => {
            if (node.kind !== "unresolved") onSelectObject(node.fullName);
          }}
        >
          <title>{node.fullName}</title>
          <rect x={node.x} y={node.y} width={node.width} height={node.height} rx="12" />
          <text className="node-subtitle" x={node.x + 12} y={node.y + 20}>
            {node.subtitle}
          </text>
          <text className="node-label" x={node.x + 12} y={node.y + 45}>
            {truncateMiddle(node.label, 30)}
          </text>
        </g>
      ))}
    </svg>
  );
}

function CodeViewer({
  selectedFunction,
  focusedLine
}: {
  selectedFunction: FunctionInfo | null;
  focusedLine: number | null;
}) {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const lineRefs = useRef(new Map<number, HTMLDivElement>());
  const source = selectedFunction?.function_text ?? "";
  const startLine = selectedFunction?.start_line ?? 1;
  const rows = source.split(/\r?\n/);

  useEffect(() => {
    if (focusedLine === null) return;
    const container = containerRef.current;
    const target = lineRefs.current.get(focusedLine);
    if (!container || !target) return;

    const targetCenter = target.offsetTop + target.offsetHeight / 2;
    container.scrollTo({
      top: Math.max(0, targetCenter - container.clientHeight / 2),
      behavior: "smooth"
    });
  }, [focusedLine, source]);

  if (!selectedFunction) {
    return <div className="code-area code-viewer code-empty">Выберите метод в дереве.</div>;
  }

  if (!source.trim()) {
    return <div className="code-area code-viewer code-empty">Исходный код метода не загружен.</div>;
  }

  return (
    <div className="code-area code-viewer" ref={containerRef}>
      {rows.map((line, index) => {
        const lineNumber = startLine + index;
        return (
          <div
            className={lineNumber === focusedLine ? "code-line focused" : "code-line"}
            key={`${lineNumber}-${index}`}
            ref={(element) => {
              if (element) {
                lineRefs.current.set(lineNumber, element);
              } else {
                lineRefs.current.delete(lineNumber);
              }
            }}
          >
            <span className="code-line-number">{lineNumber}</span>
            <code>{line || " "}</code>
          </div>
        );
      })}
    </div>
  );
}

function WorkbenchTab({
  selectedFunction,
  selectedModule
}: {
  selectedFunction: FunctionInfo | null;
  selectedModule: ModuleInfo | null;
}) {
  return (
    <div className="workbench panel">
      <div className="panel-heading">
        <div>
          <h2 className="header">🛠️ Работа с модулем 1С</h2>
          <p className="caption">{selectedFunction ? qualifiedFunctionName(selectedFunction, selectedModule) : "Функция не выбрана"}</p>
        </div>
        <button className="help"><HelpCircle size={18} /></button>
      </div>
      <div className="tool-grid">
        <button className="btn btn-primary">🛡️ Запрос → Текст</button>
        <button className="btn btn-success">⚔️ Текст → Запрос</button>
        <button className="btn btn-warning">🔍 Проверить код</button>
        <button className="btn btn-info">⏳ Орфография</button>
        <button className="btn btn-info">📈 Выравнивание</button>
        <button className="btn btn-danger">🗑</button>
      </div>
      <pre className="code-area tall">{selectedFunction?.function_text ?? "Исходный код метода не загружен."}</pre>
      <div className="status-row">
        <span className="caption">Готов</span>
        <span className="caption">Строк: {selectedFunction?.line_count ?? 0}</span>
      </div>
      <label className="subheader">📋 Результаты проверки:</label>
      <textarea className="result-area" readOnly />
    </div>
  );
}

function SearchTab({ modulesById }: { modulesById: Map<number, ModuleInfo> }) {
  const [query, setQuery] = useState("");
  const [scope, setScope] = useState("all");
  const [hybrid, setHybrid] = useState(true);
  const [rows, setRows] = useState<FullTextSearchResult[]>([]);
  const [pathFrom, setPathFrom] = useState("");
  const [pathTo, setPathTo] = useState("");
  const [pathResult, setPathResult] = useState<string | null>(null);

  useEffect(() => {
    const q = query.trim();
    if (!q) {
      setRows([]);
      return;
    }
    const timer = window.setTimeout(() => {
      const endpoint = hybrid
        ? `/api/metavision/search/hybrid?query=${encodeURIComponent(q)}&limit=80`
        : `/api/metavision/search/fulltext?query=${encodeURIComponent(q)}&scope=${encodeURIComponent(scope)}`;
      fetchItems<FullTextSearchResult>(endpoint)
        .then(setRows)
        .catch(() => setRows([]));
    }, 250);
    return () => window.clearTimeout(timer);
  }, [query, scope, hybrid]);

  async function findPath() {
    setPathResult(null);
    if (!pathFrom || !pathTo) {
      setPathResult("Укажите id начальной и конечной процедуры");
      return;
    }
    const data = await fetchJson<{ found: boolean; path: { route?: string; call_types?: string; depth?: number } | null }>(
      `/api/metavision/function-path?from=${encodeURIComponent(pathFrom)}&to=${encodeURIComponent(pathTo)}&maxDepth=10`
    );
    setPathResult(data.found && data.path
      ? `${data.path.route} (${data.path.call_types}, depth=${data.path.depth})`
      : "Путь не найден");
  }

  return (
    <div className="panel search-tab">
      <div className="panel-heading">
        <div>
          <h2 className="header">🔍 Полнотекстовый поиск</h2>
          <p className="caption">FTS5 по методам, объектам, реквизитам, зависимостям и описаниям</p>
        </div>
        <button className="help"><HelpCircle size={18} /></button>
      </div>
      <div className="search-row wide">
        <span className="subheader">Текст для поиска:</span>
        <input className="mv-input" value={query} onChange={(event) => setQuery(event.target.value)} />
        <label style={{ display: "flex", alignItems: "center", gap: 8 }}>
          <input type="checkbox" checked={hybrid} onChange={(event) => setHybrid(event.target.checked)} />
          Гибридный поиск (FTS + semantic index)
        </label>
        <select className="mv-input" value={scope} onChange={(event) => setScope(event.target.value)}>
          <option value="all">Везде</option>
          <option value="functions">Методы</option>
          <option value="objects">Объекты</option>
          <option value="fields">Реквизиты</option>
          <option value="dependencies">Зависимости</option>
          <option value="descriptions">Описания</option>
        </select>
        <button className="btn btn-warning" onClick={() => setQuery("")}>🗑</button>
      </div>
      <div className="text-info">Найдено: {rows.length}</div>
      <table className="mv-table large">
        <thead><tr><th>Scope</th><th>Владелец</th><th>Заголовок</th><th>Фрагмент</th><th>Rank</th></tr></thead>
        <tbody>
          {rows.map((row) => (
            <tr key={`${row.scope}-${row.entity_id}-${row.title}`}>
              <td>{row.scope}</td>
              <td>{row.owner_name ?? (row.module_id ? functionOwnerName(null, modulesById.get(row.module_id) ?? null) : "—")}</td>
              <td>{row.title}</td>
              <td dangerouslySetInnerHTML={{ __html: row.snippet ?? "" }} />
              <td>{Number(row.rank ?? 0).toFixed(2)}</td>
            </tr>
          ))}
        </tbody>
      </table>
      <div className="panel" style={{ marginTop: "16px" }}>
        <h3 className="header" style={{ fontSize: "14px" }}>Путь вызова</h3>
        <p className="caption">Введите id начальной и конечной процедуры из карточки метода или результатов поиска.</p>
        <div className="search-row wide">
          <input className="mv-input" placeholder="from function id" value={pathFrom} onChange={(event) => setPathFrom(event.target.value)} />
          <input className="mv-input" placeholder="to function id" value={pathTo} onChange={(event) => setPathTo(event.target.value)} />
          <button className="btn btn-primary" onClick={() => findPath().catch((err) => setPathResult(err.message))}>Найти путь</button>
        </div>
        {pathResult && <div className="text-info">{pathResult}</div>}
      </div>
    </div>
  );
}

function ProblemsTab({
  analysis,
  modulesById
}: {
  analysis: Analysis | null;
  modulesById: Map<number, ModuleInfo>;
}) {
  const queryInLoop = (analysis?.codeElements ?? []).filter((item) => item.element_type.includes("Запрос") || item.element_type.includes("Цикл")).slice(0, 200);
  return (
    <div className="panel">
      <div className="panel-heading">
        <div>
          <h2 className="header">🔒 Сканер безопасности и производительности</h2>
          <p className="caption">Поиск уязвимостей, проблем с производительностью и антипаттернов</p>
        </div>
        <button className="btn btn-success">📋 Экспорт таблицы</button>
      </div>
      <table className="mv-table large">
        <thead><tr><th>Тип</th><th>Владелец</th><th>Функция</th><th>Строка</th><th>Фрагмент</th></tr></thead>
        <tbody>
          {queryInLoop.map((item) => (
            <tr key={item.id}>
              <td>{item.element_type}</td>
              <td>{functionOwnerName(null, modulesById.get(item.module_id) ?? null)}</td>
              <td>{item.function_name}</td>
              <td>{item.start_line}</td>
              <td>{item.element_text}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

function AdminTab({
  source,
  setSource,
  out,
  setOut,
  includeCode,
  setIncludeCode,
  analyzeCode,
  setAnalyzeCode,
  reset,
  setReset,
  engine,
  setEngine,
  status,
  summary,
  runAnalysis,
  refreshSummary,
  databases,
  selectedDatabase,
  setSelectedDatabase,
  createDatabase,
  deleteDatabase,
  setDefaultDatabase,
  scanProjects,
  updateDatabaseDescription,
  databaseBusy
}: {
  source: string;
  setSource: (value: string) => void;
  out: string;
  setOut: (value: string) => void;
  includeCode: boolean;
  setIncludeCode: (value: boolean) => void;
  analyzeCode: boolean;
  setAnalyzeCode: (value: boolean) => void;
  reset: boolean;
  setReset: (value: boolean) => void;
  engine: "java" | "rust";
  setEngine: (value: "java" | "rust") => void;
  status: Status | null;
  summary: Record<string, number>;
  runAnalysis: () => void;
  refreshSummary: () => void;
  databases: DatabaseOption[];
  selectedDatabase: string;
  setSelectedDatabase: (value: string) => void;
  createDatabase: (payload: {
    name: string;
    prefix: string;
    makeDefault: boolean;
    description?: string;
  }) => Promise<void>;
  deleteDatabase: (slug: string) => Promise<void>;
  setDefaultDatabase: (slug: string) => Promise<void>;
  scanProjects: () => Promise<void>;
  updateDatabaseDescription: (slug: string, description: string) => Promise<void>;
  databaseBusy: boolean;
}) {
  const [newPrefix, setNewPrefix] = useState("");
  const [newName, setNewName] = useState("");
  const [newDescription, setNewDescription] = useState("");
  const [newDefault, setNewDefault] = useState(false);
  const [dbError, setDbError] = useState<string | null>(null);
  const [descDrafts, setDescDrafts] = useState<Record<string, string>>({});

  async function handleCreateDatabase() {
    setDbError(null);
    if (!newPrefix.trim() || !newName.trim()) {
      setDbError("Укажите имя и префикс");
      return;
    }
    try {
      await createDatabase({
        prefix: newPrefix.trim(),
        name: newName.trim(),
        makeDefault: newDefault,
        description: newDescription.trim()
      });
      setNewPrefix("");
      setNewName("");
      setNewDescription("");
      setNewDefault(false);
    } catch (error) {
      setDbError(error instanceof Error ? error.message : "Не удалось добавить базу");
    }
  }

  async function handleScanProjects() {
    setDbError(null);
    try {
      await scanProjects();
    } catch (error) {
      setDbError(error instanceof Error ? error.message : "Не удалось просканировать папку выгрузок");
    }
  }

  return (
    <div className="admin-layout">
      <section className="panel admin-panel">
        <div className="admin-compact-head">
          <div>
            <h2 className="header">Администрирование анализа</h2>
            <p className="caption">Запуск и параметры анализа</p>
          </div>
          <div className="owner-strip compact">{status?.status ?? "Готов"}</div>
        </div>

        <div className="admin-form">
          <div className="admin-grid">
          <label className="admin-field">
            <span className="subheader">Путь к конфигурации</span>
            <input className="mv-input" value={source} onChange={(event) => setSource(event.target.value)} />
          </label>
          <label className="admin-field">
            <span className="subheader">Файл результата JSON</span>
            <input className="mv-input" value={out} onChange={(event) => setOut(event.target.value)} />
          </label>
          <label className="admin-field">
            <span className="subheader">База анализа</span>
            <select className="mv-input" value={selectedDatabase} onChange={(event) => setSelectedDatabase(event.target.value)}>
              {databases.map((item) => (
                <option key={item.slug} value={item.slug}>
                  {item.name}
                </option>
              ))}
            </select>
          </label>
          <label className="admin-field">
            <span className="subheader">Движок анализа</span>
            <select className="mv-input" value={engine} onChange={(event) => setEngine(event.target.value as "java" | "rust")}>
              <option value="java">Java (совместимый)</option>
              <option value="rust">Rust (быстрый)</option>
            </select>
          </label>
          </div>
          <div className="admin-command-row">
            <div className="admin-options">
              <label className="check">
                <input checked={analyzeCode} onChange={(event) => setAnalyzeCode(event.target.checked)} type="checkbox" />
                анализ BSL
              </label>
              <label className="check">
                <input checked={includeCode} disabled={!analyzeCode} onChange={(event) => setIncludeCode(event.target.checked)} type="checkbox" />
                код функций
              </label>
              <label className="check">
                <input checked={reset} onChange={(event) => setReset(event.target.checked)} type="checkbox" />
                начать заново
              </label>
            </div>
            <div className="admin-actions">
              <button className="btn btn-success" disabled={status?.running} onClick={runAnalysis}>
                {status?.running ? <Loader2 className="spin" size={16} /> : <Database size={16} />}
                Запустить анализ
              </button>
              <button className="btn btn-secondary" onClick={refreshSummary}>
                Обновить статистику
              </button>
              <button className="btn btn-success">
                <FolderOpen size={16} /> Выбрать папку
              </button>
            </div>
          </div>
          <progress className="admin-progress" value={status?.running ? undefined : 1} />
        </div>
      </section>

      <section className="panel admin-panel">
        <div className="admin-compact-head">
          <div>
            <h2 className="header">Базы данных MetaVision</h2>
            <p className="caption">Каждая подпапка общей папки выгрузок — отдельный проект. Имя папки = префикс и имя.</p>
          </div>
          <button className="btn btn-secondary" type="button" disabled={databaseBusy} onClick={handleScanProjects}>
            <FolderOpen size={16} /> Сканировать папку выгрузок
          </button>
        </div>
        {dbError && <div className="error">{dbError}</div>}
        <div className="admin-grid">
          <label className="admin-field">
            <span className="subheader">Префикс</span>
            <input className="mv-input" value={newPrefix} onChange={(event) => setNewPrefix(event.target.value)} placeholder="erp" />
          </label>
          <label className="admin-field">
            <span className="subheader">Имя</span>
            <input className="mv-input" value={newName} onChange={(event) => setNewName(event.target.value)} placeholder="ERP" />
          </label>
          <label className="admin-field">
            <span className="subheader">Описание</span>
            <input className="mv-input" value={newDescription} onChange={(event) => setNewDescription(event.target.value)} placeholder="Продуктивная база ERP" />
          </label>
          <label className="admin-field">
            <span className="subheader">По умолчанию</span>
            <label className="check">
              <input checked={newDefault} onChange={(event) => setNewDefault(event.target.checked)} type="checkbox" />
              сделать базой по умолчанию
            </label>
          </label>
        </div>
        <div className="admin-actions" style={{ marginTop: 12 }}>
          <button className="btn btn-success" type="button" disabled={databaseBusy} onClick={handleCreateDatabase}>
            Добавить базу
          </button>
        </div>

        <table className="mv-table large" style={{ marginTop: 12 }}>
          <thead>
            <tr>
              <th>Slug</th>
              <th>Имя</th>
              <th>Описание</th>
              <th>Путь</th>
              <th>Graph</th>
              <th>Default</th>
              <th>Действия</th>
            </tr>
          </thead>
          <tbody>
            {databases.map((item) => (
              <tr key={item.slug}>
                <td>{item.slug}</td>
                <td>{item.name}</td>
                <td>
                  <div className="admin-actions" style={{ gap: 6 }}>
                    <input
                      className="mv-input"
                      value={descDrafts[item.slug] ?? item.description ?? ""}
                      placeholder="—"
                      onChange={(event) =>
                        setDescDrafts((prev) => ({ ...prev, [item.slug]: event.target.value }))
                      }
                    />
                    <button
                      className="btn btn-secondary"
                      type="button"
                      disabled={databaseBusy || (descDrafts[item.slug] ?? item.description ?? "") === (item.description ?? "")}
                      onClick={() =>
                        updateDatabaseDescription(item.slug, descDrafts[item.slug] ?? item.description ?? "")
                          .then(() => setDescDrafts((prev) => {
                            const next = { ...prev };
                            delete next[item.slug];
                            return next;
                          }))
                          .catch((err) => setDbError(err instanceof Error ? err.message : "Не удалось сохранить описание"))
                      }
                    >
                      Сохранить
                    </button>
                  </div>
                </td>
                <td title={item.sourcePath ?? ""}>{item.sourcePath ?? "-"}</td>
                <td>{item.graph ?? "-"}</td>
                <td>{item.default ? "Да" : "Нет"}</td>
                <td>
                  <div className="admin-actions">
                    <button
                      className="btn btn-secondary"
                      type="button"
                      disabled={databaseBusy || item.default}
                      onClick={() => setDefaultDatabase(item.slug).catch((err) => setDbError(err instanceof Error ? err.message : "Не удалось выбрать default"))}
                    >
                      Сделать default
                    </button>
                    <button
                      className="btn btn-danger"
                      type="button"
                      disabled={databaseBusy || item.default}
                      onClick={() => deleteDatabase(item.slug).catch((err) => setDbError(err instanceof Error ? err.message : "Не удалось удалить базу"))}
                    >
                      Удалить
                    </button>
                  </div>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </section>

      {status?.fileQueue && (status.fileQueue.total ?? 0) > 0 && (
        <div className="panel full">
          <div className="admin-compact-head">
            <div>
              <h2 className="header">Очередь файлов</h2>
              <p className="caption">
                {status.fileQueue.stage ?? "scan"} · {status.fileQueue.processed ?? 0}/{status.fileQueue.total ?? 0}
                {" "}· прошло {status.fileQueue.elapsed ?? "0с"}
              </p>
            </div>
            <div className="owner-strip compact">
              Страница {status.fileQueue.page ?? 1}
            </div>
          </div>
          <pre className="log-pre">{(status.fileQueue.items ?? []).join("\n")}</pre>
        </div>
      )}

      <section className="stats-grid">
        {["objects", "modules", "metadataFields", "metadataDependencies", "functions", "calls", "codeElements", "recursiveFunctions", "indexedFiles", "ftsFunctions", "formHandlers", "eventSubscriptions", "typedCalls"].map((key) => (
          <div className="stat-card" key={key}>
            <span>{key}</span>
            <strong>{summary[key]?.toLocaleString("ru-RU") ?? "0"}</strong>
          </div>
        ))}
      </section>

      <div className="panel full">
        <h2 className="header">Журнал загрузки</h2>
        <pre className="log-pre">{status?.log ?? ""}</pre>
      </div>
    </div>
  );
}

async function fetchJson<T>(url: string): Promise<T> {
  const response = await metaVisionFetch(withDatabase(url), { cache: "no-store" });
  return readJsonResponse<T>(response, `HTTP ${response.status}`);
}

async function readJsonResponse<T>(response: Response, fallbackMessage: string): Promise<T> {
  const data = await readResponseBody<T>(response, fallbackMessage);

  if (!response.ok) {
    const message = typeof data === "object" && data !== null && "error" in data
      ? String((data as { error?: unknown }).error ?? fallbackMessage)
      : fallbackMessage;
    throw new Error(message);
  }

  return data;
}

async function readResponseBody<T>(response: Response, fallbackMessage: string): Promise<T> {
  const text = await response.text();
  let data: unknown = {};

  if (text.trim()) {
    try {
      data = JSON.parse(text);
    } catch {
      throw new Error(text || fallbackMessage);
    }
  }

  return data as T;
}

async function fetchItems<T>(url: string): Promise<T[]> {
  const data = await fetchJson<ItemsResponse<T>>(url);
  return data.items ?? [];
}

async function fetchAllItems<T>(url: string, pageSize = 1000): Promise<T[]> {
  const items: T[] = [];
  let offset = 0;
  let afterId: number | null = null;
  const fetchPath = new URL(url, window.location.origin);
  const endpoint = fetchPath.pathname;

  while (true) {
    const pageUrl = new URL(url, window.location.origin);
    pageUrl.searchParams.set("limit", String(pageSize));
    pageUrl.searchParams.set("keyset", "1");
    if (afterId !== null) {
      pageUrl.searchParams.set("afterId", String(afterId));
    } else {
      pageUrl.searchParams.set("offset", String(offset));
    }

    const data = await fetchJson<ItemsResponse<T>>(`${pageUrl.pathname}${pageUrl.search}`);
    items.push(...(data.items ?? []));

    const hasPaginationFields = typeof data.hasMore === "boolean" && "nextOffset" in data;
    if (!hasPaginationFields) {
      if ((data.items?.length ?? 0) >= pageSize) {
        throw new Error(`Endpoint ${endpoint} не вернул pagination-поля hasMore/nextOffset`);
      }
      break;
    }
    if (!data.hasMore) break;
    if (data.nextAfterId !== null && data.nextAfterId !== undefined) {
      afterId = data.nextAfterId;
    } else if (data.nextOffset !== null && data.nextOffset !== undefined) {
      offset = data.nextOffset;
    } else {
      break;
    }
  }

  return items;
}

function mergeById<T extends { id: number }>(current: T[], incoming: T[]) {
  return mergeByKey(current, incoming, (item) => item.id);
}

function mergeByKey<T, K>(current: T[], incoming: T[], key: (item: T) => K) {
  const map = new Map<K, T>();
  for (const item of current) map.set(key(item), item);
  for (const item of incoming) map.set(key(item), item);
  return Array.from(map.values());
}

function toggleInList<T>(current: T[], value: T) {
  return current.includes(value) ? current.filter((item) => item !== value) : [...current, value];
}

function callTypeLabel(callType: string) {
  const labels: Record<string, string> = {
    direct: "direct",
    subscription: "subscription",
    form_event: "form",
    extension_override: "override",
    external_assignment: "dynamic"
  };
  return labels[callType] ?? callType;
}

function callTypeColor(callType: string) {
  const colors: Record<string, string> = {
    direct: "var(--accent)",
    subscription: "var(--success)",
    form_event: "var(--info)",
    extension_override: "var(--warning)",
    external_assignment: "var(--danger)"
  };
  return colors[callType] ?? "var(--accent)";
}

function parseHandlersCount(value: string | null) {
  if (!value) return 0;
  try {
    const parsed = JSON.parse(value);
    return Array.isArray(parsed) ? parsed.length : 0;
  } catch {
    return 0;
  }
}

function groupObjects(
  objects: MetadataObject[],
  modules: ModuleInfo[],
  search: string,
  objectTypes: ObjectTypeInfo[]
) {
  const q = search.toLowerCase();
  const modulesByObject = new Map<number, ModuleTreeItem[]>();
  const objectMatches = new Set(
    objects
      .filter((object) => `${object.full_name} ${object.object_type}`.toLowerCase().includes(q))
      .map((object) => object.id)
  );
  for (const module of modules) {
    const moduleMatches = !q || objectMatches.has(module.object_id) || moduleSearchText(module).toLowerCase().includes(q);
    if (!moduleMatches) continue;

    const bucket = modulesByObject.get(module.object_id) ?? [];
    bucket.push(module);
    modulesByObject.set(module.object_id, bucket);
  }

  for (const bucket of modulesByObject.values()) {
    bucket.sort(compareModules);
  }

  const map = new Map<string, ObjectTreeItem[]>();
  if (!q) {
    for (const type of objectTypes) {
      if (!map.has(type.object_type)) map.set(type.object_type, []);
    }
  }
  for (const object of objects) {
    const group = object.object_type || "Objects";
    if (!map.has(group)) map.set(group, []);
    map.get(group)?.push({
      ...object,
      modules: modulesByObject.get(object.id) ?? []
    });
  }
  for (const bucket of map.values()) {
    bucket.sort(compareObjectsByName);
  }
  return map;
}

function compareObjectsByName(left: MetadataObject, right: MetadataObject) {
  return left.object_name.localeCompare(right.object_name, "ru", { numeric: true, sensitivity: "base" })
    || left.full_name.localeCompare(right.full_name, "ru", { numeric: true, sensitivity: "base" });
}

function compareModules(left: ModuleInfo, right: ModuleInfo) {
  const weight = (module: ModuleInfo) => {
    if (module.module_type === "Object") return 10;
    if (module.module_type === "Manager") return 20;
    if (module.module_type === "Module") return 30;
    if (module.module_type === "RecordSet") return 40;
    if (module.module_type === "Form") return 50;
    if (module.module_type === "Command") return 60;
    return 90;
  };
  return weight(left) - weight(right) || moduleDisplayName(left).localeCompare(moduleDisplayName(right), "ru");
}

function iconForType(type: string) {
  if (type === "CommonModules") return "CM";
  return "O";
}

function objectTypeDisplayName(type: string) {
  const names: Record<string, string> = {
    AccountingRegisters: "Регистры бухгалтерии",
    AccumulationRegisters: "Регистры накопления",
    BusinessProcesses: "Бизнес-процессы",
    CalculationRegisters: "Регистры расчета",
    Catalogs: "Справочники",
    ChartsOfAccounts: "Планы счетов",
    ChartsOfCalculationTypes: "Планы видов расчета",
    ChartsOfCharacteristicTypes: "Планы видов характеристик",
    CommonAttributes: "Общие реквизиты",
    CommonCommands: "Общие команды",
    CommonForms: "Общие формы",
    CommonModules: "Общие модули",
    CommonPictures: "Общие картинки",
    Constants: "Константы",
    DataProcessors: "Обработки",
    DefinedTypes: "Определяемые типы",
    DocumentJournals: "Журналы документов",
    Documents: "Документы",
    Enums: "Перечисления",
    EventSubscriptions: "Подписки на события",
    ExchangePlans: "Планы обмена",
    ExternalDataSources: "Внешние источники данных",
    FilterCriteria: "Критерии отбора",
    FunctionalOptions: "Функциональные опции",
    FunctionalOptionsParameters: "Параметры функциональных опций",
    HTTPServices: "HTTP-сервисы",
    InformationRegisters: "Регистры сведений",
    Languages: "Языки",
    Reports: "Отчеты",
    Roles: "Роли",
    ScheduledJobs: "Регламентные задания",
    Sequences: "Последовательности",
    SessionParameters: "Параметры сеанса",
    SettingsStorages: "Хранилища настроек",
    StyleItems: "Элементы стиля",
    Styles: "Стили",
    Subsystems: "Подсистемы",
    Tasks: "Задачи",
    WebServices: "Web-сервисы",
    WSReferences: "WS-ссылки",
    XDTOPackages: "XDTO-пакеты"
  };

  return names[type] ?? type;
}

function iconForModule(module: ModuleInfo) {
  if (module.module_type === "Form") return "F";
  if (module.module_type === "Command") return "C";
  return "M";
}

function moduleDisplayName(module: ModuleInfo) {
  if (module.module_type === "Object") return "Модуль объекта";
  if (module.module_type === "Manager") return "Модуль менеджера";
  if (module.module_type === "Form") return `Форма: ${module.module_name ?? "Без имени"}`;
  if (module.module_type === "Command") return `Команда: ${module.module_name ?? "Без имени"}`;
  if (module.module_type === "RecordSet") return "Модуль набора записей";
  if (module.module_type === "Module") return "Модуль";
  return module.module_name ? `${module.module_type}: ${module.module_name}` : module.module_type;
}

function moduleQualifiedName(module: ModuleInfo) {
  if (module.module_type === "Form" && module.module_name) {
    return `${module.object_full_name}.${module.module_name}.МодульФормы`;
  }
  if (module.module_type === "Command" && module.module_name) {
    return `${module.object_full_name}.${module.module_name}.МодульКоманды`;
  }
  if (module.module_type === "Object") return `${module.object_full_name}.МодульОбъекта`;
  if (module.module_type === "Manager") return `${module.object_full_name}.МодульМенеджера`;
  if (module.module_type === "RecordSet") return `${module.object_full_name}.МодульНабораЗаписей`;
  return `${module.object_full_name}.${moduleDisplayName(module)}`;
}

function moduleSearchText(module: ModuleInfo) {
  return `${module.object_full_name} ${module.module_type} ${module.module_name ?? ""} ${moduleDisplayName(module)} ${moduleQualifiedName(module)}`;
}

function functionOwnerName(fn: FunctionInfo | null, module: ModuleInfo | null) {
  if (fn?.owner_name) return fn.owner_name;
  if (!module) return "";
  if (module.module_type === "Form" && module.module_name) return `${module.object_full_name}.${module.module_name}`;
  if (module.module_type === "Command" && module.module_name) return `${module.object_full_name}.${module.module_name}`;
  return module.object_full_name;
}

function qualifiedFunctionName(fn: FunctionInfo, module: ModuleInfo | null) {
  return fn.qualified_name ?? `${functionOwnerName(fn, module)}.${fn.function_name}`;
}

function callTargetName(call: CallInfo, modulesById: Map<number, ModuleInfo>) {
  if (call.callee_qualified_name) return call.callee_qualified_name;
  if (!call.callee_name) return call.element_text;
  const module = call.callee_module_id === null ? null : modulesById.get(call.callee_module_id) ?? null;
  const owner = functionOwnerName(null, module);
  return owner ? `${owner}.${call.callee_name}` : call.callee_name;
}

function targetLineLabel(line?: number) {
  return line === undefined ? "" : `Строка ${line}`;
}

function lineInSelectedFunction(line: number | undefined, selectedFunction: FunctionInfo | null) {
  return line !== undefined
    && selectedFunction !== null
    && line >= selectedFunction.start_line
    && line <= selectedFunction.end_line;
}

function buildFunctionCallGraph(
  selectedFunction: FunctionInfo | null,
  selectedModule: ModuleInfo | null,
  calls: CallInfo[],
  modulesById: Map<number, ModuleInfo>,
  centralityByLabel: Record<string, number> = {}
) {
  const nodeWidth = 245;
  const nodeHeight = 68;
  const side = 32;
  const top = 28;
  const columnGap = 42;
  const rowGap = 118;
  const rootName = selectedFunction ? qualifiedFunctionName(selectedFunction, selectedModule) : "Функция";
  const rootId = selectedFunction ? `fn:${selectedFunction.id}` : "root";
  const nodeMap = new Map<string, FunctionGraphNode>();
  const depthByNode = new Map<string, number>();
  const edgeMap = new Map<string, FunctionGraphEdge>();

  nodeMap.set(rootId, {
    id: rootId,
    functionId: selectedFunction?.id ?? null,
    label: selectedFunction?.function_name ?? "Функция",
    subtitle: selectedFunction ? "Текущая функция" : "Нет выбора",
    title: rootName,
    x: 0,
    y: 0,
    width: nodeWidth,
    height: nodeHeight,
    kind: "root"
  });
  depthByNode.set(rootId, 0);

  for (const call of calls.slice().sort((left, right) =>
    (left.depth ?? 1) - (right.depth ?? 1) || (left.start_line ?? 0) - (right.start_line ?? 0)
  )) {
    const focusLine = lineInSelectedFunction(call.start_line, selectedFunction)
      ? call.start_line
      : undefined;
    const callTitle = [
      targetLineLabel(call.start_line),
      call.element_text
    ].filter(Boolean).join("\n");
    const callerId = `fn:${call.caller_function_id}`;
    if (!nodeMap.has(callerId)) {
      nodeMap.set(callerId, {
        id: callerId,
        functionId: call.caller_function_id,
        label: call.caller_qualified_name ?? call.caller_name,
        subtitle: "Вызывающая функция",
        title: call.caller_qualified_name ?? call.caller_name,
        x: 0,
        y: 0,
        width: nodeWidth,
        height: nodeHeight,
        kind: call.caller_function_id === selectedFunction?.id ? "root" : "resolved"
      });
    }
    depthByNode.set(callerId, Math.min(depthByNode.get(callerId) ?? call.depth ?? 1, Math.max(0, (call.depth ?? 1) - 1)));

    const targetName = callTargetName(call, modulesById);
    const targetId = call.callee_function_id
      ? `fn:${call.callee_function_id}`
      : `unresolved:${call.caller_function_id}:${call.callee_name ?? call.element_text}`;
    if (!nodeMap.has(targetId)) {
      nodeMap.set(targetId, {
        id: targetId,
        functionId: call.callee_function_id,
        label: targetName,
        subtitle: call.callee_function_id ? "Вызванная функция" : "Вызов не связан",
        title: `${targetName}\n${callTitle}`,
        callText: callTitle,
        focusLine,
        x: 0,
        y: 0,
        width: nodeWidth,
        height: nodeHeight,
        kind: call.callee_function_id ? "resolved" : "unresolved"
      });
    }
    depthByNode.set(targetId, Math.max(depthByNode.get(targetId) ?? 0, call.depth ?? 1));

    const edgeId = `edge:${callerId}:${targetId}`;
    const existing = edgeMap.get(edgeId);
    if (existing) {
      existing.count += 1;
      existing.line = existing.line ?? call.start_line;
    } else {
      edgeMap.set(edgeId, {
        id: edgeId,
        from: callerId,
        to: targetId,
        count: 1,
        line: call.start_line,
        callType: call.call_type ?? "direct",
        unresolved: !call.callee_function_id
      });
    }
  }

  if (selectedFunction && calls.length === 0) {
    const emptyId = "empty";
    nodeMap.set(emptyId, {
      id: "empty",
      functionId: null,
      label: "Исходящих вызовов нет",
      subtitle: "По данным анализа",
      title: "Для функции не найдено вызовов других функций.",
      x: 0,
      y: 0,
      width: nodeWidth,
      height: nodeHeight,
      kind: "unresolved"
    });
    depthByNode.set(emptyId, 1);
  }

  const nodes = Array.from(nodeMap.values()).slice(0, 60);
  const presentNodeIds = new Set(nodes.map((node) => node.id));
  const edges = Array.from(edgeMap.values())
    .filter((edge) => presentNodeIds.has(edge.from) && presentNodeIds.has(edge.to))
    .slice(0, 90);
  const nodesByDepth = new Map<number, FunctionGraphNode[]>();
  for (const node of nodes) {
    const depth = Math.min(depthByNode.get(node.id) ?? 0, 4);
    const bucket = nodesByDepth.get(depth) ?? [];
    bucket.push(node);
    nodesByDepth.set(depth, bucket);
  }

  let maxDepth = 0;
  let graphWidth = nodeWidth + side * 2;
  for (const [depth, bucket] of nodesByDepth.entries()) {
    maxDepth = Math.max(maxDepth, depth);
    graphWidth = Math.max(graphWidth, side * 2 + bucket.length * nodeWidth + Math.max(0, bucket.length - 1) * columnGap);
  }
  const graphHeight = top * 2 + (maxDepth + 1) * nodeHeight + maxDepth * rowGap;

  for (const [depth, bucket] of nodesByDepth.entries()) {
    const rowWidth = bucket.length * nodeWidth + Math.max(0, bucket.length - 1) * columnGap;
    const startX = Math.max(side, graphWidth / 2 - rowWidth / 2);
    bucket.forEach((node, index) => {
      node.x = startX + index * (nodeWidth + columnGap);
      node.y = top + depth * (nodeHeight + rowGap);
    });
  }

  for (const node of nodes) {
    node.centralityScore = Object.entries(centralityByLabel).reduce((best, [key, score]) => {
      if (key.includes(node.label) || node.title.includes(key) || node.label.includes(key)) {
        return Math.max(best, score);
      }
      return best;
    }, 0);
  }

  return {
    nodes,
    edges,
    width: graphWidth,
    height: graphHeight
  };
}

function buildMetadataDependencyGraph(
  selectedObject: MetadataObject | null,
  fields: MetadataField[],
  dependencies: MetadataDependency[]
) {
  const nodeWidth = 260;
  const nodeHeight = 70;
  const side = 32;
  const top = 28;
  const columnGap = 118;
  const rowGap = 28;
  const rootFullName = selectedObject?.full_name ?? "Объект";
  const rootId = metadataNodeId(rootFullName);
  const nodeMap = new Map<string, MetadataGraphNode>();
  const levelByNode = new Map<string, number>();
  const edgeMap = new Map<string, MetadataGraphEdge>();

  nodeMap.set(rootId, {
    id: rootId,
    objectId: selectedObject?.id ?? null,
    fullName: rootFullName,
    label: metadataObjectShortName(rootFullName),
    subtitle: "Выбранный объект",
    x: 0,
    y: 0,
    width: nodeWidth,
    height: nodeHeight,
    kind: "root"
  });
  levelByNode.set(rootId, 0);

  for (const dep of dependencies.slice().sort(compareMetadataDependencies)) {
    const sourceId = metadataNodeId(dep.source_full_name);
    const targetId = metadataNodeId(dep.target_full_name);
    const direction = dep.traversal_direction ?? (dep.target_full_name === rootFullName ? "incoming" : "outgoing");
    const depth = Math.max(1, dep.depth || 1);
    const sourceLevel = direction === "incoming" ? -depth : depth - 1;
    const targetLevel = direction === "incoming" ? -(depth - 1) : depth;

    upsertMetadataNode(nodeMap, levelByNode, {
      id: sourceId,
      objectId: dep.source_object_id,
      fullName: dep.source_full_name,
      level: sourceLevel,
      rootFullName,
      nodeWidth,
      nodeHeight
    });
    upsertMetadataNode(nodeMap, levelByNode, {
      id: targetId,
      objectId: dep.target_object_id,
      fullName: dep.target_full_name,
      level: targetLevel,
      rootFullName,
      nodeWidth,
      nodeHeight
    });

    const edgeId = `dep:${dep.id}:${direction}`;
    edgeMap.set(edgeId, {
      id: edgeId,
      from: sourceId,
      to: targetId,
      label: dep.source_path,
      title: [
        `${dep.source_full_name}.${dep.source_path}`,
        dep.type_name ? `Тип: ${dep.type_name}` : "",
        `Цель: ${dep.target_full_name}`,
        `Связь: ${dep.relation_kind}`
      ].filter(Boolean).join("\n"),
      direction
    });
  }

  for (const field of fields.filter((item) => item.target_full_name)) {
    const targetFullName = field.target_full_name ?? "";
    const targetId = metadataNodeId(targetFullName);
    if (!nodeMap.has(targetId)) {
      upsertMetadataNode(nodeMap, levelByNode, {
        id: targetId,
        objectId: field.target_object_id,
        fullName: targetFullName,
        level: 1,
        rootFullName,
        nodeWidth,
        nodeHeight
      });
    }
    const edgeId = `field:${field.id}`;
    if (!edgeMap.has(edgeId)) {
      edgeMap.set(edgeId, {
        id: edgeId,
        from: rootId,
        to: targetId,
        label: field.full_path,
        title: metadataFieldTitle(field),
        direction: "outgoing"
      });
    }
  }

  const nodes = Array.from(nodeMap.values()).slice(0, 80);
  const presentNodeIds = new Set(nodes.map((node) => node.id));
  const edges = Array.from(edgeMap.values())
    .filter((edge) => presentNodeIds.has(edge.from) && presentNodeIds.has(edge.to))
    .slice(0, 140);
  const nodesByLevel = new Map<number, MetadataGraphNode[]>();
  for (const node of nodes) {
    const level = Math.max(-3, Math.min(3, levelByNode.get(node.id) ?? 0));
    const bucket = nodesByLevel.get(level) ?? [];
    bucket.push(node);
    nodesByLevel.set(level, bucket);
  }

  let minLevel = 0;
  let maxLevel = 0;
  let maxRows = 1;
  for (const [level, bucket] of nodesByLevel.entries()) {
    minLevel = Math.min(minLevel, level);
    maxLevel = Math.max(maxLevel, level);
    maxRows = Math.max(maxRows, bucket.length);
    bucket.sort((left, right) => left.label.localeCompare(right.label, "ru"));
  }

  const graphWidth = side * 2 + (maxLevel - minLevel + 1) * nodeWidth + (maxLevel - minLevel) * columnGap;
  const graphHeight = top * 2 + maxRows * nodeHeight + Math.max(0, maxRows - 1) * rowGap;

  for (const [level, bucket] of nodesByLevel.entries()) {
    const columnHeight = bucket.length * nodeHeight + Math.max(0, bucket.length - 1) * rowGap;
    const startY = Math.max(top, graphHeight / 2 - columnHeight / 2);
    const x = side + (level - minLevel) * (nodeWidth + columnGap);
    bucket.forEach((node, index) => {
      node.x = x;
      node.y = startY + index * (nodeHeight + rowGap);
    });
  }

  return {
    nodes,
    edges,
    width: graphWidth,
    height: graphHeight
  };
}

function upsertMetadataNode(
  nodeMap: Map<string, MetadataGraphNode>,
  levelByNode: Map<string, number>,
  input: {
    id: string;
    objectId: number | null;
    fullName: string;
    level: number;
    rootFullName: string;
    nodeWidth: number;
    nodeHeight: number;
  }
) {
  const existingLevel = levelByNode.get(input.id);
  if (existingLevel === undefined || Math.abs(input.level) < Math.abs(existingLevel)) {
    levelByNode.set(input.id, input.level);
  }
  if (nodeMap.has(input.id)) return;

  const isRoot = input.fullName === input.rootFullName;
  const kind = isRoot
    ? "root"
    : input.objectId === null
      ? "unresolved"
      : input.level < 0 ? "incoming" : "outgoing";
  nodeMap.set(input.id, {
    id: input.id,
    objectId: input.objectId,
    fullName: input.fullName,
    label: metadataObjectShortName(input.fullName),
    subtitle: metadataObjectTypeName(input.fullName, kind),
    x: 0,
    y: 0,
    width: input.nodeWidth,
    height: input.nodeHeight,
    kind
  });
}

function compareMetadataDependencies(left: MetadataDependency, right: MetadataDependency) {
  const leftDirection = left.traversal_direction ?? "outgoing";
  const rightDirection = right.traversal_direction ?? "outgoing";
  return left.depth - right.depth
    || leftDirection.localeCompare(rightDirection)
    || left.source_full_name.localeCompare(right.source_full_name, "ru")
    || left.source_path.localeCompare(right.source_path, "ru")
    || left.target_full_name.localeCompare(right.target_full_name, "ru");
}

function metadataNodeId(fullName: string) {
  return `obj:${fullName}`;
}

function metadataObjectShortName(fullName: string) {
  const dot = fullName.indexOf(".");
  return dot >= 0 ? fullName.slice(dot + 1) : fullName;
}

function metadataObjectTypeName(fullName: string, kind: MetadataGraphNode["kind"]) {
  if (kind === "root") return "Выбранный объект";
  if (kind === "unresolved") return "Тип не найден в БД";
  const dot = fullName.indexOf(".");
  const type = dot >= 0 ? fullName.slice(0, dot) : "Объект";
  return kind === "incoming" ? `Ссылается на выбранный: ${type}` : `Тип реквизита: ${type}`;
}

function truncateMiddle(value: string, maxLength: number) {
  if (value.length <= maxLength) return value;
  const left = Math.ceil((maxLength - 1) / 2);
  const right = Math.floor((maxLength - 1) / 2);
  return `${value.slice(0, left)}…${value.slice(value.length - right)}`;
}

function classForElement(type: string) {
  if (type.includes("Цикл")) return "loop";
  if (type.includes("Запрос")) return "query";
  if (type.includes("Транзакция")) return "transaction";
  return "";
}

function metadataFieldTitle(field: MetadataField) {
  const target = field.target_full_name ? ` → ${field.target_full_name}` : "";
  const type = field.type_name ? ` (${field.type_name})` : "";
  return `${field.field_kind}: ${field.full_path}${target}${type}`;
}

function centralityNodeFill(score: number, kind: FunctionGraphNode["kind"]) {
  if (kind === "root") return "#eff6ff";
  if (score >= 20) return "#fecaca";
  if (score >= 10) return "#fed7aa";
  if (score >= 3) return "#fef08a";
  return "#fff";
}

function DiagnosticsPanel({
  diagnostics,
  dataflowRows,
  typeInfoRows,
  callGraphEvents,
  filter,
  onFilterChange,
  onFocusLine
}: {
  diagnostics: DiagnosticItem[];
  dataflowRows: DataflowItem[];
  typeInfoRows: TypeInfoItem[];
  callGraphEvents: CallGraphEventItem[];
  filter: string;
  onFilterChange: (value: string) => void;
  onFocusLine: (line: number) => void;
}) {
  const normalized = filter.trim().toLowerCase();
  const weavingCodes = ["WeavingSignatureMismatch", "WeavingAnnotationNotApplicable", "TypeMismatchByDocComment"];
  const filtered = diagnostics.filter((item) => {
    if (!normalized) return true;
    if (normalized === "weaving") {
      return weavingCodes.some((code) => item.code.includes(code));
    }
    if (normalized === "error") {
      return item.severity.toLowerCase().includes("error");
    }
    return item.code.toLowerCase().includes(normalized)
      || item.message.toLowerCase().includes(normalized)
      || item.severity.toLowerCase().includes(normalized);
  });

  return (
    <aside className="panel diagnostics-panel" style={{ minWidth: 320, maxWidth: 420 }}>
      <div className="panel-heading" style={{ padding: 12, borderBottom: "1px solid var(--border)" }}>
        <h2 className="header" style={{ fontSize: 14 }}>Диагностики BSL (190 правил)</h2>
        <input
          className="mv-input"
          placeholder="Фильтр: код, weaving, error"
          value={filter}
          onChange={(event) => onFilterChange(event.target.value)}
          style={{ marginTop: 8 }}
        />
        <div style={{ display: "flex", gap: 6, marginTop: 8, flexWrap: "wrap" }}>
          {["weaving", "error", "QueryInLoop"].map((preset) => (
            <button
              key={preset}
              type="button"
              className="btn"
              style={{ fontSize: 11, height: 24, padding: "0 8px" }}
              onClick={() => onFilterChange(preset)}
            >
              {preset}
            </button>
          ))}
        </div>
      </div>
      <div style={{ padding: 12, display: "flex", flexDirection: "column", gap: 8, maxHeight: 280, overflow: "auto" }}>
        {filtered.slice(0, 120).map((item, index) => (
          <button
            key={`${item.code}-${index}`}
            type="button"
            className="diagnostic-item"
            style={{ textAlign: "left", border: "1px solid var(--border)", borderRadius: 8, padding: 8, background: "var(--surface)" }}
            onClick={() => item.start_line && onFocusLine(item.start_line)}
          >
            <div style={{ fontSize: 11, color: "var(--text-muted)" }}>{item.code} · {item.severity}</div>
            <div style={{ fontSize: 12 }}>{item.message}</div>
            <div style={{ fontSize: 11, color: "var(--text-muted)" }}>{item.file_path}:{item.start_line ?? "?"}</div>
          </button>
        ))}
        {filtered.length === 0 && <div className="caption">Нет диагностик. Запустите Rust engine с analyze-diagnostics.</div>}
      </div>
      <div style={{ padding: "0 12px 12px" }}>
        <h3 className="subheader">Types</h3>
        <div style={{ display: "flex", flexDirection: "column", gap: 6, maxHeight: 140, overflow: "auto", marginBottom: 12 }}>
          {typeInfoRows.slice(0, 30).map((row, index) => (
            <div key={`${row.owner_name}-${row.symbol_id}-${index}`} style={{ fontSize: 12 }}>
              <strong>{row.owner_name}</strong> → {row.type_name}
              {row.narrowed ? " (narrowed)" : ""}
            </div>
          ))}
          {typeInfoRows.length === 0 && <div className="caption">Нет type inference. Запустите analyze-types.</div>}
        </div>
        <h3 className="subheader">Dataflow</h3>
        <div style={{ display: "flex", flexDirection: "column", gap: 6, maxHeight: 160, overflow: "auto" }}>
          {dataflowRows.slice(0, 40).map((row, index) => (
            <div key={`${row.method_name}-${row.analysis_kind}-${index}`} style={{ fontSize: 12 }}>
              <strong>{row.method_name}</strong> · {row.analysis_kind} · blocks={row.block_count ?? 0}
            </div>
          ))}
          {dataflowRows.length === 0 && <div className="caption">Нет dataflow. Запустите analyze-dataflow.</div>}
        </div>
        <h3 className="subheader">Event handlers</h3>
        <div style={{ display: "flex", flexDirection: "column", gap: 6, maxHeight: 120, overflow: "auto" }}>
          {callGraphEvents.slice(0, 25).map((row, index) => (
            <div key={`${row.event_kind}-${row.handler_name}-${index}`} style={{ fontSize: 12 }}>
              <strong>{row.event_kind}</strong> · {row.handler_name}
              {row.target_name ? ` → ${row.target_name}` : ""}
            </div>
          ))}
          {callGraphEvents.length === 0 && <div className="caption">Нет event edges. Запустите analyze-callgraph.</div>}
        </div>
      </div>
    </aside>
  );
}
