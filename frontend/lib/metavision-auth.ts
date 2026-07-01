const API_TOKEN_STORAGE_KEY = "metavision-api-token";
const envToken = (process.env.NEXT_PUBLIC_METAVISION_API_TOKEN ?? "").trim();

let runtimeToken = "";

export function rememberMetaVisionApiToken(token: string | null | undefined) {
  const normalized = (token ?? "").trim();
  if (!normalized) {
    return;
  }
  runtimeToken = normalized;
  if (typeof window !== "undefined") {
    window.localStorage.setItem(API_TOKEN_STORAGE_KEY, normalized);
  }
}

export function extractApiTokenFromLog(log?: string | null) {
  if (!log) {
    return "";
  }
  const match = log.match(/Generated API token for this process:\s*(\S+)/);
  return match?.[1]?.trim() ?? "";
}

export function resolveMetaVisionApiToken(statusToken?: string | null) {
  return (
    envToken ||
    runtimeToken ||
    (typeof window !== "undefined" ? window.localStorage.getItem(API_TOKEN_STORAGE_KEY) ?? "" : "") ||
    (statusToken ?? "").trim()
  );
}

export function metaVisionAuthHeaders(statusToken?: string | null): HeadersInit {
  const token = resolveMetaVisionApiToken(statusToken);
  return token ? { "X-MetaVision-Token": token } : {};
}

async function refreshApiTokenFromStatus(): Promise<string> {
  const selectedDatabase = typeof window !== "undefined"
    ? window.localStorage.getItem("metavision.database") ?? ""
    : "";
  const statusUrl = new URL("/api/metavision/status", typeof window !== "undefined" ? window.location.origin : "http://localhost");
  if (selectedDatabase) {
    statusUrl.searchParams.set("database", selectedDatabase);
  }
  const response = await fetch(`${statusUrl.pathname}${statusUrl.search}`, { cache: "no-store" });
  if (!response.ok) {
    return "";
  }
  const data = (await response.json()) as { apiToken?: string | null };
  rememberMetaVisionApiToken(data.apiToken);
  return resolveMetaVisionApiToken(data.apiToken);
}

export async function metaVisionFetch(url: string, init: RequestInit = {}): Promise<Response> {
  const headers = new Headers(init.headers);
  for (const [name, value] of Object.entries(metaVisionAuthHeaders())) {
    headers.set(name, value);
  }

  let response = await fetch(url, { ...init, headers });
  if (response.status !== 401) {
    return response;
  }

  const refreshedToken = await refreshApiTokenFromStatus();
  if (!refreshedToken) {
    return response;
  }

  const retryHeaders = new Headers(init.headers);
  retryHeaders.set("X-MetaVision-Token", refreshedToken);
  return fetch(url, { ...init, headers: retryHeaders });
}
