import { useState, useEffect, type RefObject } from "react";
import {
  ReactFlow,
  Background,
  Controls,
  Position,
  Handle,
  useNodesState,
  useEdgesState,
  addEdge,
  MarkerType,
  type Node,
  type NodeProps,
  type Edge,
  type ReactFlowInstance,
} from "@xyflow/react";
import {
  Globe,
  Clock3,
  Split,
  Braces,
  WandSparkles,
  Mail,
  Webhook,
  Sparkles,
  Play,
  Download,
  Trash2,
  Save,
  ArrowLeft,
  Workflow as FlowIcon,
  MousePointer2,
} from "lucide-react";
import "./editor.css";
import { request, type Workflow, type Definition } from "./api";
const kinds = {
  WEBHOOK: ["Receive input", Webhook, {}],
  TRANSFORM: ["Set field", WandSparkles, { field: "stage", value: "ready" }],
  DELAY: ["Wait", Clock3, { ms: 1000 }],
  HTTP: [
    "HTTP request",
    Globe,
    { url: "https://api.github.com", method: "GET", credential: "" },
  ],
  CONDITION: ["Branch", Split, { field: "stage", equals: "ready" }],
  JSON: ["Extract JSON", Braces, { field: "stage" }],
  AI: ["AI text", Sparkles, { prompt: "Summarize the input" }],
  EMAIL: ["Send email", Mail, { to: "", subject: "Workflow update" }],
} as const;
type Kind = keyof typeof kinds;
type Block = Node<{ kind: Kind; config: Record<string, unknown> }, "block">;
export function recipe(...types: Kind[]): Definition {
  return {
    nodes: types.map((type, i) => ({
      id: "n" + (i + 1),
      type,
      x: 50 + i * 255,
      y: 150,
      config: { ...kinds[type][2] },
    })),
    edges: types
      .slice(1)
      .map((_, i) => ({ source: "n" + (i + 1), target: "n" + (i + 2) })),
  };
}
export const templates = [
  {
    name: "Prepare incoming data",
    definition: recipe("WEBHOOK", "TRANSFORM", "JSON"),
  },
  { name: "Delayed handoff", definition: recipe("TRANSFORM", "DELAY") },
  { name: "Summarize an API response", definition: recipe("HTTP", "AI") },
];
export function validate(d: Definition) {
  if (
    !Array.isArray(d?.nodes) ||
    !Array.isArray(d.edges) ||
    !d.nodes.every(
      (n) =>
        n != null &&
        typeof n.id === "string" &&
        /^[A-Za-z0-9_-]{1,80}$/.test(n.id) &&
        Object.hasOwn(kinds, n.type) &&
        n.config &&
        typeof n.config === "object" &&
        !Array.isArray(n.config) &&
        (n.x == null || Number.isFinite(n.x)) &&
        (n.y == null || Number.isFinite(n.y)),
    ) ||
    !d.edges.every(
      (e) => e != null && typeof e.source === "string" && typeof e.target === "string" &&
        (e.branch == null || typeof e.branch === "boolean"),
    )
  )
    throw Error("Expected a TaskGrid workflow with supported nodes and edges.");
  const ids = new Set(d.nodes.map(n => n.id));
  if (ids.size !== d.nodes.length || d.edges.some(e =>
    !ids.has(e.source) || !ids.has(e.target) || e.source === e.target ||
    (e.branch != null && d.nodes.find(n => n.id === e.source)?.type !== "CONDITION")
  )) throw Error("Workflow nodes and edges must have unique, valid connections.");
  return d;
}
function Step({ id, data, selected }: NodeProps<Block>) {
  const [title, Icon] = kinds[data.kind];
  return (
    <div className={"step " + (selected ? "chosen" : "")}>
      <Handle type="target" position={Position.Left} />
      <Icon size={22} />
      <div>
        <strong>{title}</strong>
        <small>{id}</small>
      </div>
      {data.kind === "CONDITION" ? (
        ["true", "false"].map((v, i) => (
          <Handle
            key={v}
            type="source"
            id={v}
            position={Position.Right}
            style={{ top: i ? "73%" : "27%" }}
          >
            <span>{v}</span>
          </Handle>
        ))
      ) : (
        <Handle type="source" position={Position.Right} />
      )}
    </div>
  );
}
const nodeTypes = { block: Step };
export default function Editor({
  dirty,
  initial,
  base,
  back,
  update,
  inspect,
  attempt,
  busy,
}: {
  dirty: RefObject<boolean>;
  initial: Workflow;
  base: string;
  back: () => void;
  update: (w: Workflow) => void;
  inspect: (id: string) => void;
  attempt: (action: () => Promise<void>) => void;
  busy: boolean;
}) {
  const [flow, setFlow] = useState(initial);
  const [nodes, setNodes, onNodesChange] = useNodesState<Block>(
    initial.definition.nodes.map(({ id, type, x, y, config }, i) => ({
      id,
      type: "block",
      selected: i === 0,
      position: { x: x ?? i * 255, y: y ?? 100 },
      data: { kind: type as Kind, config },
    })),
  );
  const [edges, setEdges, onEdgesChange] = useEdgesState<Edge>(
    initial.definition.edges.map(({ source, target, branch }, i) => ({
      id: "e" + i,
      source,
      target,
      sourceHandle: branch == null ? undefined : String(branch),
      label: branch == null ? undefined : String(branch),
    })),
  );
  const [canvas, setCanvas] = useState<ReactFlowInstance<Block, Edge>>();
  const [selected, select] = useState(nodes[0]?.id);
  const [input, setInput] = useState("{}");


  const node = nodes.find((n) => n.id === selected);
  const definition = {
    nodes: nodes.map(({ id, position, data }) => ({
      id,
      type: data.kind,
      x: Math.round(position.x),
      y: Math.round(position.y),
      config: data.config,
    })),
    edges: edges.map(({ source, target, sourceHandle }) => ({
      source,
      target,
      ...(sourceHandle && { branch: sourceHandle === "true" }),
    })),
  };
  const payload = {
    name: flow.name,
    cron: flow.cron || null,
    definition,
    version: flow.version,
  };
  const fingerprint = JSON.stringify(payload);
  const [saved, setSaved] = useState(initial.id ? fingerprint : "");
  const changed = saved !== fingerprint;
  useEffect(() => {
    dirty.current = changed;
    if (!changed) return;
    const warn = (e: BeforeUnloadEvent) => e.preventDefault();
    window.addEventListener("beforeunload",warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, [changed, dirty]);
  function add(kind: Kind, drop?: { x: number; y: number }) {
    if (!Object.hasOwn(kinds, kind)) return;
    const origin = nodes[0]?.position ?? { x: 50, y: 150 };
    const columns = window.innerWidth < 600 ? 2 : 3;
    let slot = 0;
    let position: { x: number; y: number };
    do {
      position = drop
        ? { x: drop.x, y: drop.y + slot * 130 }
        : { x: origin.x + (slot % columns) * 255, y: origin.y + Math.floor(slot / columns) * 130 };
      slot++;
    } while (nodes.some(n =>
      Math.abs(n.position.x - position.x) < (n.measured?.width ?? 184) + 32 &&
      Math.abs(n.position.y - position.y) < (n.measured?.height ?? 80) + 24
    ));
    let i = nodes.length + 1;
    while (nodes.some((n) => n.id === "n" + i)) i++;
    const id = "n" + i;
    setNodes((ns) => [
      ...ns.map(n => n.selected ? { ...n, selected: false } : n),
      {
        id,
        type: "block",
        selected: true,
        position,
        data: { kind, config: { ...kinds[kind][2] } },
      },
    ]);
    select(id);
    void canvas?.fitView({ maxZoom: 1 });
  }
  async function save() {
    if (!flow.name.trim()) throw Error("Name your workflow first.");
    if (!nodes.length) throw Error("Add a step before saving.");
    const w = await request(
      base + "/workflows" + (flow.id ? "/" + flow.id : ""),
      flow.id ? "PUT" : "POST",
      payload,
    );
    setFlow(w);
    update(w);
    setSaved(JSON.stringify({ ...payload, name:w.name, cron:w.cron || null, version: w.version }));
    return w;
  }
  function change(k: string, v: unknown) {
    setNodes((ns) =>
      ns.map((n) =>
        n.id === selected
          ? { ...n, data: { ...n.data, config: { ...n.data.config, [k]: v } } }
          : n,
      ),
    );
  }
  return (
    <>
      <div className="row editorbar">
        <button disabled={busy} aria-label="Back to workflows" onClick={back}>
          <ArrowLeft />
        </button>
        <input
          disabled={busy} maxLength={120}
          aria-label="Workflow name"
          value={flow.name}
          onChange={(e) => setFlow({ ...flow, name: e.target.value })}
        />
        <small role="status" className={changed ? "pending" : ""}>
          {changed ? (flow.id ? "Unsaved · " : "") : "Saved · "}
          {flow.version != null ? "v" + flow.version : "Draft"}
        </small>
        <a
          className="button"
          download="workflow.json"
          href={
            "data:application/json;charset=utf-8," +
            encodeURIComponent(fingerprint)
          }
        >
          <Download />
          Export
        </a>
        <button
          disabled={busy || !changed}
          onClick={() =>
            attempt(async () => {
              await save();
            })
          }
        >
          <Save />
          Save
        </button>
        <button
          disabled={busy}
          className="primary"
          onClick={() =>
            attempt(async () => {
              let body;
              try {
                body = JSON.parse(input);
              } catch {
                throw Error("Run input must be valid JSON. Use {} for an empty input.");
              }
              const w = saved === fingerprint ? flow : await save();
              inspect(
                (
                  await request(
                    base + "/workflows/" + w.id + "/runs",
                    "POST",
                    body,
                  )
                ).id,
              );
            })
          }
        >
          <Play />
          {changed ? "Save & run" : "Run"}
        </button>
      </div>
      <div inert={busy} className="palette row" role="group" aria-label="Add a step">
        <strong>Add a step</strong>
        {(Object.keys(kinds) as Kind[]).map((k) => {
          const [name, Icon] = kinds[k];
          return (
            <button
              key={k}
              draggable
              onDragStart={(e) =>
                e.dataTransfer.setData("application/taskgrid", k)
              }
              onClick={() => add(k)}
            >
              <Icon />
              {name}
            </button>
          );
        })}
      </div>
      <div inert={busy} className="editor">
        <div
          className="canvas"
          onDragOver={(e) => e.preventDefault()}
          onDrop={(e) => {
            e.preventDefault();
            add(
              e.dataTransfer.getData("application/taskgrid") as Kind,
              canvas?.screenToFlowPosition({ x: e.clientX, y: e.clientY }),
            );
          }}
        >
          {nodes.length ? (
            <div className="graph-info"><FlowIcon size={16} />{nodes.length} {nodes.length === 1 ? "step" : "steps"} · {edges.length} {edges.length === 1 ? "connection" : "connections"}</div>
          ) : (
            <div className="canvas-empty">
              <MousePointer2 size={28} />
              <h3>Start with a step</h3>
              <p>Choose a step above or drag one here.</p>
            </div>
          )}
          <ReactFlow
            nodes={nodes}
            edges={edges}
            nodeTypes={nodeTypes}
            onInit={setCanvas}
            onNodeClick={(_, n) => select(n.id)}
            onPaneClick={() => select("")}
            onNodesChange={(changes) => {
              for (const change of changes) {
                if (change.type === "select" && change.selected) select(change.id);
              }
              onNodesChange(changes);
            }}
            onNodesDelete={(deleted) => {
              if (deleted.some(n=>n.id===selected)) select("");
            }}
            onEdgesChange={onEdgesChange}
            isValidConnection={(c) => c.source !== c.target && !edges.some(e=>e.source===c.source && e.target===c.target)}
            onConnect={(c) =>
              setEdges((es) =>
                addEdge({ ...c, label: c.sourceHandle ?? undefined }, es),
              )
            }
            defaultEdgeOptions={{
              markerEnd: { type: MarkerType.ArrowClosed },
              style: { stroke: "#547847", strokeWidth: 2 },
            }}
            fitView
            fitViewOptions={{ maxZoom: 1 }}
            minZoom={0.15}
          >
            <Controls />
            <Background gap={20} color="#acbca1" />
          </ReactFlow>
        </div>
        <aside key={selected}>
          <div className="inspector-title">Step settings</div>
          {!node && <p>Select a step to edit its settings and connections.</p>}
          {node && (
            <>
              <div className="row">
                <h3>
                  {kinds[node.data.kind][0]} · {node.id}
                </h3>
                <button
                  aria-label="Remove node"
                  onClick={() => {
                    setNodes(nodes.filter((n) => n.id !== selected));
                    setEdges(
                      edges.filter(
                        (e) => e.source !== selected && e.target !== selected,
                      ),
                    );
                    select("");
                  }}
                >
                  <Trash2 />
                </button>
              </div>
              {Object.entries({
                ...kinds[node.data.kind][2],
                ...node.data.config,
                priority: node.data.config.priority ?? 0,
              }).map(([key, v]) => (
                <label key={key}>
                  {key === "credential" ? "Credential name (optional)" : key}
                  <input
                    type={typeof v === "number" ? "number" : "text"}
                    value={String(v ?? "")}
                    onChange={(e) =>
                      change(
                        key,
                        typeof v === "number"
                          ? Number(e.target.value)
                          : e.target.value,
                      )
                    }
                  />
                </label>
              ))}
              {nodes.length > 1 && (
                <label>
                  Connect from
                  <select
                    aria-label="Connect from"
                    value=""
                    onChange={(e) => {
                      const [source, handle] = JSON.parse(e.target.value);
                      setEdges((es) =>
                        addEdge(
                          {
                            source,
                            target: node.id,
                            sourceHandle: handle,
                            targetHandle: null,
                            label: handle ?? undefined,
                          },
                          es,
                        ),
                      );
                    }}
                  >
                    <option value="" disabled>
                      Choose predecessor
                    </option>
                    {nodes
                      .filter((n) => n.id !== node.id && !edges.some(e => e.source === n.id && e.target === node.id))
                      .flatMap((n) =>
                        (n.data.kind === "CONDITION"
                          ? ["true", "false"]
                          : [null]
                        ).map((h) => (
                          <option
                            key={n.id + h}
                            value={JSON.stringify([n.id, h])}
                          >
                            {n.id} {h}
                          </option>
                        )),
                      )}
                  </select>
                </label>
              )}
              {edges
                .filter((e) => e.target === selected)
                .map((e) => (
                  <button
                    key={e.id}
                    onClick={() => setEdges(edges.filter((v) => v.id !== e.id))}
                  >
                    Disconnect {e.source} {e.sourceHandle}
                  </button>
                ))}
            </>
          )}
          <hr />
          <h3>Execution</h3>
          <label>
            Schedule · UTC
            <input
              value={flow.cron || ""}
              placeholder="0 0 9 * * *"
              onChange={(e) => setFlow({ ...flow, cron: e.target.value })}
            />
          </label>
          <small>
            Leave blank for manual and webhook runs. Saving activates the
            schedule.
          </small>
          <label>
            Run input · JSON
            <textarea
              value={input}
              onChange={(e) => setInput(e.target.value)}
            />
          </label>
          {flow.hook && (
            <label>
              Signed webhook URL
              <input
                readOnly
                onFocus={(e) => e.target.select()}
                value={location.origin + "/api/hooks/" + flow.hook}
              />
            </label>
          )}
        </aside>
      </div>
    </>
  );
}
