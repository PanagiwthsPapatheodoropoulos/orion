let runtimeConfig: { apiBase: string; wsEndpoint: string } = {
  apiBase: "/api",
  wsEndpoint: "/ws/incidents",
};

export async function initConfig(): Promise<void> {
  try {
    const res = await fetch("/config.json");
    if (res.ok) {
      runtimeConfig = await res.json();
    }
  } catch (e) {
    console.warn("Using default runtime config");
  }
}

function getCsrfToken(): string | null {
  const match = document.cookie.match(
    new RegExp("(^|;\\s*)XSRF-TOKEN=([^;]*)"),
  );
  return match ? decodeURIComponent(match[2]) : null;
}

let refreshPromise: Promise<boolean> | null = null;

/** Called when the session can no longer be refreshed. App registers it to clear state and show the login page. */
let onSessionExpired: (() => void) | null = null;
export function setSessionExpiredHandler(fn: (() => void) | null) {
  onSessionExpired = fn;
}

export function tryRefresh(): Promise<boolean> {
  if (refreshPromise) return refreshPromise;
  const headers = new Headers();
  const csrf = getCsrfToken();
  if (csrf) headers.set("X-XSRF-TOKEN", csrf); // required by CsrfDoubleSubmitFilter
  refreshPromise = fetch(`${runtimeConfig.apiBase}/auth/refresh`, {
    method: "POST",
    credentials: "include",
    headers,
  })
    .then((res) => res.ok)
    .catch(() => false)
    .finally(() => {
      refreshPromise = null;
    });
  return refreshPromise;
}

export async function apiRequest<T>(
  endpoint: string,
  options: RequestInit = {},
  _isRetry = false,
): Promise<T> {
  const headers = new Headers(options.headers || {});
  headers.set("Content-Type", "application/json");

  const csrfToken = getCsrfToken();
  if (
    csrfToken &&
    options.method &&
    !["GET", "HEAD"].includes(options.method.toUpperCase())
  ) {
    headers.set("X-XSRF-TOKEN", csrfToken);
  }

  // Normalize endpoint to prevent double '/api/api/...' prefixes
  const cleanEndpoint = endpoint.startsWith('/api/') ? endpoint.substring(4) : endpoint;
  const path = cleanEndpoint.startsWith('/') ? cleanEndpoint : `/${cleanEndpoint}`;

  const response = await fetch(`${runtimeConfig.apiBase}${path}`, {
    ...options,
    headers,
    credentials: "include",
  });

  if (response.status === 401 && !_isRetry && !endpoint.startsWith("/auth/")) {
    const refreshed = await tryRefresh();
    if (refreshed) {
      return apiRequest<T>(endpoint, options, true);
    }
    onSessionExpired?.();
    throw new Error("Session expired");
  }

  if (!response.ok) {
    let detail = "";
    try {
      const body = await response.json();
      detail = body?.error ?? body?.message ?? "";
    } catch {
      // response had no JSON body
    }
    throw new Error(
      `API error: ${response.status} ${response.statusText}${detail ? ` - ${detail}` : ""}`,
    );
  }

  if (response.status === 204) return undefined as T;
  return response.json();
}

export function getWebSocketUrl(): string {
  const protocol = window.location.protocol === "https:" ? "wss:" : "ws:";
  return `${protocol}//${window.location.host}${runtimeConfig.wsEndpoint}`;
}
