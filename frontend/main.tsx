import { useState, useEffect, useRef, type FormEvent } from "react";
import { createRoot } from "react-dom/client";
import {
  Workflow as Icon,
  ArrowUpRight,
  Plus,
  Upload,
  LogOut,
  Sparkles,
  Trash2,
  History,
  Activity,
  Settings,
  Play,
  ChevronRight,
  Layers,
} from "lucide-react";
import "@fontsource-variable/inter";
import "@xyflow/react/dist/style.css";
import "./style.css";
import {
  request,
  renew,
  subscribe,
  type Workspace,
  type Workflow,
  type Run,
} from "./api";
import Editor, { templates, validate } from "./Editor";
const brand = (
  <div className="brand">
    <Icon size={28} strokeWidth={3} />
    TaskGrid
  </div>
);
function form(e: FormEvent<HTMLFormElement>) {
  e.preventDefault();
  return Object.fromEntries(new FormData(e.currentTarget)) as Record<
    string,
    string
  >;
}
function usePending() {
  const [busy, set] = useState(false),
    [error, fail] = useState("");
  async function attempt(action: () => Promise<void>) {
    if (busy) return;
    set(true);
    fail("");
    try {
      await action();
    } catch (e) {
      fail((e as Error).message);
    } finally {
      set(false);
    }
  }
  return {
    attempt,
    busy,
    fail,
    alert: error && (
      <div role="alert">
        {error}
        <button type="button" onClick={() => fail("")}>Dismiss</button>
      </div>
    ),
  };
}
function App() {
  const [spaces, set] = useState<Workspace[]>([]),
    [active, pick] = useState(""),
    [register, toggle] = useState(true),
    [ready, init] = useState(false);
  const { attempt, busy, alert } = usePending();
  async function load(preferred?: string) {
    const data = await request("/workspaces");
    set(data);
    pick(preferred || data[0]?.id);
  }
  useEffect(() => {
    renew()
      .then(() => load())
      .catch(() => {})
      .finally(() => init(true));
    const clear = () => set([]);
    window.addEventListener("expired", clear);
    return () => window.removeEventListener("expired", clear);
  }, []);
  const space = spaces.find((w) => w.id === active);
  if (!ready) return <main>Opening TaskGrid…</main>;
  if (!space)
    return (
      <div className="auth">
        <section>
          {brand}
          <h1>
            Make work
            <br />
            flow<span>.</span>
          </h1>
          <div className="diagram">
            <Icon />
            <i />
            <Layers />
            <i />
            <Activity />
          </div>
          <p>
            Build workflows visually. Follow every step from trigger to result.
          </p>
        </section>
        <form
          onSubmit={(e) => {
            const data = form(e);
            attempt(async () => {
              await request(
                "/auth/" + (register ? "register" : "login"),
                "POST",
                { email:data.email, password:data.password },
              );
              if (register && data.samples) {
                const sample = await request("/samples", "POST");
                await load(sample.id);
              } else await load();
            });
          }}
        >
          <h2>{register ? "Create an account" : "Welcome back"}</h2>
          <label>
            Email
            <input name="email" type="email" autoComplete="email" required />
          </label>
          <label>
            Password
            <input
              name="password"
              type="password"
              minLength={10}
              maxLength={72}
              autoComplete={register ? "new-password" : "current-password"}
              required
            />
          </label>
          <small>Use 10–72 bytes for your password.</small>
          {register && <label className="sampleChoice"><input type="checkbox" name="samples" defaultChecked /> Include a sample workspace with four workflows</label>}
          <button className="primary" disabled={busy}>
            {register ? "Create account" : "Sign in"}
            <ArrowUpRight />
          </button>
          <button type="button" onClick={() => toggle(!register)}>
            {register ? "Already registered? Sign in" : "Create an account"}
          </button>
          {alert}
        </form>
      </div>
    );
  return (
    <>
      {alert}
      <Dashboard
        key={space.id}
        {...{ space, spaces, pick }}
        samples={async () => load((await request("/samples","POST")).id)}
        add={async (data) => {
          const w = await request("/workspaces", "POST", data);
          await load();
          pick(w.id);
        }}
        logout={() =>
          attempt(async () => {
            await request("/auth/logout", "POST");
            set([]);
          })
        }
      />
    </>
  );
}
const sections = ["Workflows", "Executions", "Workspace"];
function Dashboard({
  space,
  spaces,
  pick,
  add,
  samples,
  logout,
}: {
  space: Workspace;
  spaces: Workspace[];
  pick: (id: string) => void;
  add: (d: unknown) => Promise<void>;
  samples: () => Promise<void>;
  logout: () => void;
}) {
  const base = "/workspaces/" + space.id,
    admin = space.role === "ADMIN",
    edit = space.role !== "VIEWER";
  const [page, go] = useState(0),
    [flows, list] = useState<Workflow[]>([]),
    [runs, stream] = useState<Run[]>([]),
    [live, connect] = useState(false);
  const [draft, open] = useState<Workflow>(),
    [detail, show] = useState<Run>(),
    [versions, history] = useState<Workflow[]>([]),
    [answer, explain] = useState("");
  const dirty = useRef(false);
  const canLeave = () => !busy && (!dirty.current || confirm("Discard unsaved workflow changes?"));
  const [loading, setLoading] = useState(true);
  const { attempt, busy, fail, alert } = usePending();
  async function reload() {
    list(await request(base + "/workflows"));
    stream(await request(base + "/runs"));
    setLoading(false);
  }
  useEffect(() => {
    attempt(reload);
    return subscribe(base, stream, connect);
  }, []);
  useEffect(() => {
    if (versions.length) document.getElementById("versions")?.scrollIntoView({ block: "start" });
  }, [versions]);
  useEffect(() => { window.scrollTo(0,0); }, [page, draft, detail?.id]);
  function navigate(n: number) {
    dirty.current = false;
    go(n);
    open(undefined);
    show(undefined);
    history([]);
    explain("");
    fail("");
  }
  function inspect(id: string) {
    if (detail?.id === id) {
      document.getElementById("inspector")?.scrollIntoView();
      return;
    }
    navigate(1);
    show({ id, status: "Loading", workflow: "", createdAt: "" });
  }
  useEffect(() => {
    if (!detail) return;
    let stop = false,
      timer: number;
    async function pull() {
      try {
        const data = await request(base + "/runs/" + detail!.id);
        if (stop) return;
        show(data);
        if (["QUEUED", "RUNNING"].includes(data.status))
          timer = window.setTimeout(pull, 1200);
        else stream(await request(base + "/runs"));
      } catch (e) {
        if (!stop) {show(undefined); fail((e as Error).message);}
      }
    }
    pull();
    return () => {
      stop = true;
      clearTimeout(timer);
    };
  }, [detail?.id]);
  const names = new Map(flows.map((w) => [w.id, w.name]));
  return (
    <>
      <header>
        {brand}
        <nav>
          {sections.map((s, i) => (
            <button
              key={s}
              disabled={busy}
              aria-current={page === i ? "page" : undefined}
              onClick={() => canLeave() && navigate(i)}
            >
              {s}
            </button>
          ))}
        </nav>
        <select
          disabled={busy}
          aria-label="Current workspace"
          value={space.id}
          onChange={(e) => canLeave() && pick(e.target.value)}
        >
          {spaces.map((w) => (
            <option key={w.id} value={w.id}>
              {w.name}
            </option>
          ))}
        </select>
        <button disabled={busy} aria-label="Sign out" onClick={() => canLeave() && logout()}>
          <LogOut />
        </button>
      </header>
      <main className={draft ? "wide" : ""}>
        {alert}
        {draft ? (
          <Editor
            initial={draft}
            base={base}
            dirty={dirty}
            back={() => canLeave() && navigate(0)}
            update={(w) => list([w, ...flows.filter((f) => f.id !== w.id)])}
            {...{ attempt, busy, inspect }}
          />
        ) : (
          <>
            <div className="row title">
              <h1>{sections[page]}</h1>
              {page === 0 && edit && (
                <>
                  <label className="button">
                    <Upload />
                    Import
                    <input
                      className="file"
                      disabled={busy}
                      type="file"
                      accept="application/json"
                      onChange={(e) => {
                        const file = e.target.files?.[0];
                        e.target.value = "";
                        if (file)
                          attempt(async () => {
                            const w = JSON.parse(await file.text());
                            open({
                              name: String(w.name || "Imported workflow"),
                              definition: validate(w.definition ?? w),
                              cron: typeof w.cron === "string" ? w.cron : "",
                            });
                          });
                      }}
                    />
                  </label>
                  <button
                    className="primary"
                    disabled={busy}
                    onClick={() =>
                      open({
                        name: "Untitled workflow",
                        definition: { nodes: [], edges: [] },
                      })
                    }
                  >
                    <Plus />
                    New workflow
                  </button>
                </>
              )}
              {page === 1 && (
                <button onClick={() => attempt(reload)}>
                  <Activity />
                  {live ? "Live" : "Refresh"}
                </button>
              )}
            </div>
            {loading ? (
              <button disabled={busy} onClick={() => attempt(reload)}>
                {busy ? "Loading…" : "Retry"}
              </button>
            ) : page === 0 ? (
              <>
                {edit && (
                  <form
                    className="ai row"
                    onSubmit={(e) => {
                      const data = form(e);
                      attempt(async () =>
                        open({
                          name: data.prompt.slice(0, 60),
                          definition: validate(
                            await request(base + "/ai", "POST", data),
                          ),
                        }),
                      );
                    }}
                  >
                    <Sparkles />
                    <input
                      name="prompt"
                      aria-label="Describe workflow"
                      placeholder="Describe a workflow to generate a draft"
                      required
                    />
                    <button disabled={busy}>
                      Preview draft <ArrowUpRight />
                    </button>
                  </form>
                )}
                {space.name === "Northstar · Sample" ? (
                  <section className="samplePanel row">
                    <div className="grow"><strong>Northstar Operations</strong>
                      <small>Sample workspace · Synthetic orders, leads, invoices and support tickets</small></div>
                    <button onClick={() => navigate(1)}>View executions <ArrowUpRight /></button>
                  </section>
                ) : !flows.length && <button disabled={busy} onClick={() => attempt(samples)}>Explore sample workflows <ArrowUpRight /></button>}
                <h2>
                  Library <small>{flows.length}</small>
                </h2>
                {!flows.length && (
                  <p>
                    No workflows yet.{" "}
                    {edit && "Start from a template or build your own."}
                  </p>
                )}
                {flows.map((w) => (
                  <div key={w.id} className="line row">
                    <Icon />
                    <div className="grow">
                      <strong>{w.name}</strong>
                      <small>
                        {w.definition.nodes.length} steps · v{w.version} ·{" "}
                        {w.cron || "On demand"}
                      </small>
                    </div>
                    {runs.find(r=>r.workflow===w.id) && <button className="lastRun" onClick={()=>inspect(runs.find(r=>r.workflow===w.id)!.id)}>
                      <Activity />{runs.find(r=>r.workflow===w.id)?.status.toLowerCase()}
                    </button>}
                    <button
                      aria-label={"Versions of " + w.name}
                      onClick={() =>
                        attempt(async () =>
                          history(
                            await request(
                              base + "/workflows/" + w.id + "/versions",
                            ),
                          ),
                        )
                      }
                    >
                      <History />
                    </button>
                    {edit && (
                      <>
                        <button
                          aria-label={"Delete " + w.name}
                          onClick={() =>
                            confirm("Delete " + w.name + "?") &&
                            attempt(async () => {
                              await request(
                                base + "/workflows/" + w.id,
                                "DELETE",
                              );
                              history([]);
                              await reload();
                            })
                          }
                        >
                          <Trash2 />
                        </button>
                        <button onClick={() => open(w)}>
                          Edit
                          <ChevronRight />
                        </button>
                      </>
                    )}
                  </div>
                ))}
                {versions.length > 0 && (
                  <section className="box" id="versions">
                    <div className="row">
                      <h3>Version history</h3>
                      <button onClick={() => history([])}>Close</button>
                    </div>
                    {versions.map((v) => (
                      <details key={v.version}>
                        <summary>
                          v{v.version} · {v.name}
                        </summary>
                        <pre>{JSON.stringify(v.definition, null, 2)}</pre>
                        {edit && (
                          <button
                            onClick={() =>
                              open({
                                name: v.name,
                                definition: v.definition,
                                cron: v.cron,
                              })
                            }
                          >
                            Open as copy
                          </button>
                        )}
                      </details>
                    ))}
                  </section>
                )}
                {edit && (
                  <>
                    <h2>Templates</h2>
                    <div className="tiles">
                      {templates.map((t) => (
                        <button
                          key={t.name}
                          className="template"
                          onClick={() => open(t)}
                        >
                          <div className="row">
                            <Layers />
                            <ArrowUpRight />
                          </div>
                          <strong>{t.name}</strong>
                          <small>
                            {t.definition.nodes.map((n) => n.type).join(" → ")}
                          </small>
                        </button>
                      ))}
                    </div>
                  </>
                )}
              </>
            ) : page === 1 ? (
              <>
                <div className="tiles">
                  {["SUCCEEDED", "FAILED", "RUNNING"].map((s) => (
                    <div className="metric" key={s}>
                      {runs.filter((r) => r.status === s).length}
                      <small>
                        {s.toLowerCase()} · latest {runs.length} runs
                      </small>
                    </div>
                  ))}
                </div>
                {detail && (
                  <section className="box" id="inspector">
                    <div className="row">
                      <h3>
                        Run {detail.id.slice(0, 8)} · {detail.status}
                      </h3>
                      {edit &&
                        ["RUNNING", "QUEUED", "FAILED"].includes(
                          detail.status,
                        ) && (
                          <button
                            disabled={busy}
                            onClick={() =>
                              attempt(async () => {
                                const retry = detail.status === "FAILED";
                                const result = await request(
                                  base +
                                    "/runs/" +
                                    detail.id +
                                    (retry ? "/retry" : "/cancel"),
                                  "POST",
                                );
                                if (retry) inspect(result.id);
                                else show(await request(base + "/runs/" + detail.id));
                              })
                            }
                          >
                            {detail.status === "FAILED" ? "Retry" : "Cancel"}
                          </button>
                        )}
                      <button onClick={() => navigate(1)}>Close</button>
                    </div>
                    {detail.tasks?.map((t) => (
                      <details key={t.id} open>
                        <summary>
                          {t.id} · {t.status} · {t.attempts} attempts
                        </summary>
                        <pre>
                          {t.error || JSON.stringify(t.output, null, 2)}
                        </pre>
                      </details>
                    ))}
                    {edit && detail.status === "FAILED" && (
                      <button
                        disabled={busy}
                        onClick={() =>
                          attempt(async () =>
                            explain(
                              (
                                await request(base + "/explain", "POST", {
                                  prompt: JSON.stringify(
                                    detail.tasks?.map((t) => [t.id, t.error]),
                                  ),
                                })
                              ).text,
                            ),
                          )
                        }
                      >
                        Explain failure
                      </button>
                    )}
                    <p>{answer}</p>
                  </section>
                )}
                <h2>Recent runs</h2>
                {!runs.length && (
                  <p>Run a workflow to inspect its results here.</p>
                )}
                {runs.map((r) => (
                  <button
                    key={r.id}
                    className="line row"
                    onClick={() => inspect(r.id)}
                  >
                    <Play />
                    <div className="grow">
                      <strong>
                        {names.get(r.workflow) || "Archived workflow"}
                      </strong>
                      <small>
                        {r.id.slice(0, 8)} ·{" "}
                        {new Date(r.createdAt).toLocaleString()}
                      </small>
                    </div>
                    <span className={r.status}>{r.status}</span>
                    <ChevronRight />
                  </button>
                ))}
              </>
            ) : (
              <SettingsPanel {...{ base, admin, edit, space, add }} />
            )}
          </>
        )}
      </main>
    </>
  );
}
function SettingsPanel({
  base,
  admin,
  edit,
  space,
  add,
}: {
  base: string;
  admin: boolean;
  edit: boolean;
  space: Workspace;
  add: (d: unknown) => Promise<void>;
}) {
  const [members, people] = useState<{ email: string; role: string }[]>([]),
    [keys, store] = useState<{ name: string; host: string }[]>([]),
    [oauth, provider] = useState(false);
  const { attempt, busy, alert } = usePending();
  async function load(preferred?: string) {
    people(await request(base + "/members"));
    if (edit) store(await request(base + "/credentials"));
    if (admin) provider((await request(base + "/oauth2")).enabled);
  }
  useEffect(() => {
    attempt(load);
  }, []);
  function remove(url: string) {
    if (confirm("Remove this entry?"))
      attempt(async () => {
        await request(base + url, "DELETE");
        await load();
      });
  }
  return (
    <>
      {alert}
      <p>
        {space.organization} / {space.name} · {space.role}
      </p>
      <div className="tiles settings">
        <section>
          <h3>Team</h3>
          {members.map((m) => (
            <div className="line row" key={m.email}>
              <small className="grow">
                {m.email} · {m.role}
              </small>
              {admin && (
                <button
                  aria-label={"Remove " + m.email}
                  onClick={() =>
                    remove("/members/" + encodeURIComponent(m.email))
                  }
                >
                  <Trash2 />
                </button>
              )}
            </div>
          ))}
          {admin && (
            <form
              onSubmit={(e) => {
                const data = form(e);
                attempt(async () => {
                  await request(base + "/members", "POST", data);
                  await load();
                });
              }}
            >
              <label>
                Registered email
                <input type="email" required name="email" />
              </label>
              <label>
                Role
                <select name="role">
                  <option>VIEWER</option>
                  <option>EDITOR</option>
                  <option>ADMIN</option>
                </select>
              </label>
              <button disabled={busy}>Add or update member</button>
            </form>
          )}
        </section>
        {edit && (
          <section>
            <h3>Credentials</h3>
            {keys.map((k) => (
              <div className="line row" key={k.name}>
                <span className="grow">{k.name}<small>{k.host || "Signed webhook"}</small></span>
                {admin && (
                  <button
                    aria-label={"Remove " + k.name}
                    onClick={() =>
                      remove("/credentials/" + encodeURIComponent(k.name))
                    }
                  >
                    <Trash2 />
                  </button>
                )}
              </div>
            ))}
            {admin && (
              <form
                onSubmit={(e) => {
                  const f = e.currentTarget,
                    { name, host, value } = form(e);
                  attempt(async () => {
                    await request(
                      base + "/credentials/" + encodeURIComponent(name),
                      "PUT",
                      { value, host },
                    );
                    f.reset();
                    await load();
                  });
                }}
              >
                <label>
                  Credential name
                  <input name="name" required />
                </label>
                <label>
                  Allowed host
                  <input name="host" placeholder="api.github.com" />
                </label>
                <small>
                  For signed triggers, name the secret “webhook” and leave host
                  blank.
                </small>
                <label>
                  Secret
                  <input
                    name="value"
                    type="password"
                    autoComplete="new-password"
                    minLength={8}
                    required
                  />
                </label>
                <button disabled={busy}>Store secret</button>
                {oauth && (
                  <button
                    type="button"
                    onClick={() => {
                      const name = prompt("Credential name");
                      if (name)
                        attempt(async () => {
                          await request(
                            base +
                              "/credentials/" +
                              encodeURIComponent(name) +
                              "/oauth2",
                            "POST",
                          );
                          await load();
                        });
                    }}
                  >
                    Import OAuth token
                  </button>
                )}
              </form>
            )}
          </section>
        )}
        <form
          onSubmit={(e) => {
            const data = form(e);
            attempt(() => add(data));
          }}
        >
          <h3>New workspace</h3>
          <label>
            Organization
            <input required name="organization" />
          </label>
          <label>
            Workspace name
            <input required name="name" />
          </label>
          <button className="primary" disabled={busy}>
            <Settings />
            Create workspace
          </button>
        </form>
      </div>
    </>
  );
}
createRoot(document.getElementById("root")!).render(<App />);
