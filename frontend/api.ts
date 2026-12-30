export type Workspace = {
  id: string;
  name: string;
  organization: string;
  role: string;
};
export type Task = {
  id: string;
  status: string;
  output: unknown;
  error?: string;
  attempts: number;
};
export type Run = {
  id: string;
  workflow: string;
  status: string;
  createdAt: string;
  tasks?: Task[];
};
export type Definition = {
  nodes: {
    id: string;
    type: string;
    x: number;
    y: number;
    config: Record<string, unknown>;
  }[];
  edges: { source: string; target: string; branch?: boolean }[];
};
export type Workflow = {
  id?: string;
  name: string;
  definition: Definition;
  version?: number;
  cron?: string;
  hook?: string;
};
let token = "";
let renewing: Promise<void> | undefined;
export function renew() {
  return (renewing ??= request("/auth/refresh", "POST")
    .then((r) => {
      token = r.token;
    })
    .finally(() => {
      renewing = undefined;
    }));
}
async function send(
  path: string,
  method: string,
  body: unknown,
  signal?: AbortSignal,
) {
  return fetch("/api" + path, {
    method,
    headers: {
      ...(token && !path.startsWith("/auth/") && { Authorization: "Bearer " + token }),
      ...(body !== undefined && { "Content-Type": "application/json" }),
    },
    body: JSON.stringify(body),
    signal,
  });
}
async function authorized(
  path: string,
  method: string,
  body?: unknown,
  signal?: AbortSignal,
) {
  const response = await send(path, method, body, signal);
  if (response.status === 401 && !path.startsWith("/auth/")) {
    await renew();
    return send(path, method, body, signal);
  }
  return response;
}
export async function request(path: string, method = "GET", body?: unknown) {
  const r = await authorized(path, method, body);
  const raw = await r.text();
  let value;
  try {
    value = JSON.parse(raw);
  } catch {
    value = null;
  }
  if (path === "/auth/refresh" && [401, 403].includes(r.status)) {
    window.dispatchEvent(new Event("expired"));
    throw Error("Sign in again.");
  }
  if (r.status === 409 && path.startsWith("/workspaces/") && path.includes("/workflows/"))
    throw Error("This workflow changed elsewhere. Export your edits before reopening it.");
  if (r.status === 409 && path === "/auth/register") throw Error("That email is already registered. Sign in instead.");
  if (r.status === 401 && path === "/auth/login") throw Error("Check your email and password.");
  if (!r.ok)
    throw Error(
      value?.message ||
        value?.detail ||
        value?.error ||
        "Request failed (" + r.status + ")",
    );
  if (path.startsWith("/auth/")) token = value?.token || "";
  return value;
}
export function subscribe(
  path: string,
  receive: (runs: Run[]) => void,
  online: (live: boolean) => void,
) {
  const ctl = new AbortController();
  let timer: number;
  async function connect() {
    try {
      const response = await authorized(
        path + "/events",
        "GET",
        undefined,
        ctl.signal,
      );
      if (!response.ok || !response.body) throw Error();
      const reader = response.body
        .pipeThrough(new TextDecoderStream())
        .getReader();
      let rest = "";
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        const lines = (rest + value).split(/\r?\n/);
        rest = lines.pop()!;
        for (const line of lines)
          if (line.startsWith("data:")) {
            const events = JSON.parse(line.slice(5));
            if (Array.isArray(events) && !ctl.signal.aborted) {
              online(true);
              receive(events);
            }
          }
      }
    } catch {
      /* Reconnect after a dropped connection or server restart. */
    }
    if (!ctl.signal.aborted) {
      online(false);
      timer = window.setTimeout(connect, 4000);
    }
  }
  connect();
  return () => {
    ctl.abort();
    clearTimeout(timer);
  };
}
