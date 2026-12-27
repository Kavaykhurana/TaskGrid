# Execution, consistency and recovery

## ADR 1 · Separate deployable roles in one image

The API owns authentication, membership, workflow versions, scheduling, webhook admission, SSE and dispatch. Workers consume tickets and execute nodes, including email notifications and AI. The same jar keeps graph validation and message interpretation consistent. The services share PostgreSQL and a release train. They can scale independently but cannot evolve schema freely. The worker also starts the web stack for health and metrics. Keep its port private.

In single-process mode (`GRID_MODE=all`), a local bounded executor replaces RabbitMQ, rate counters live in memory, and secondary payload copies and Redis heartbeats are disabled. This reduces dependencies for a demo. It cannot demonstrate broker behavior, cluster-wide rate limits or independent worker scaling.

## ADR 2 · Persist before publishing

```mermaid
sequenceDiagram
    participant C as Trigger
    participant A as API
    participant P as PostgreSQL
    participant Q as RabbitMQ
    participant W as Worker
    C->>A: Authenticated request, signed body or due cron
    A->>P: Lock workspace, enforce quota, insert run and tasks
    A-->>C: Run ID
    loop Every 250 ms plus processing time
      A->>P: Reserve up to 64 due READY tasks
      A->>Q: Persistent {run, node}, priority 0–9
    end
    Q->>W: Delivery
    W->>P: Lock run and lease one READY task
    Note over W: Execute outside transaction
    W->>P: Match lease, checkpoint output, release children
    W-->>Q: Acknowledge after handler returns
    A-->>C: Workspace SSE snapshots
```

A task row doubles as a durable dispatch record. Publishing defers the next attempt by five seconds. Failure between SQL and Rabbit adds latency but does not discard work. Lost acknowledgments and repeated scans can produce duplicate deliveries. A non-ready or terminal task cannot be claimed again. Run locking serializes state transitions without serializing the external work. Stable run and node IDs correlate logs and messages.

Roots receive run input. After all parents settle, a node with one active parent receives its output, multiple parents yield an object keyed by node ID, and no active parents cause a skip. A branch label selects a boolean condition outcome. Joins ignore skipped paths. Topological validation rejects cycles, duplicate relationships and dangling links before admission.

```mermaid
stateDiagram-v2
  [*] --> WAITING
  WAITING --> READY: dependencies met
  WAITING --> SKIPPED: no selected incoming edge
  READY --> RUNNING: conditional SQL claim
  RUNNING --> READY: retryable failure or expired lease
  RUNNING --> SUCCEEDED: valid lease token
  RUNNING --> FAILED: attempts exhausted
  WAITING --> CANCELLED
  READY --> CANCELLED
  RUNNING --> CANCELLED
```

Roots start ready. A run becomes RUNNING at first claim and SUCCEEDED when all nodes succeed or skip. Each attempt has a 20-second execution budget and a 30-second lease. The API sweeps expired leases. Attempts two and three wait 1s and 2s respectively plus 0–999ms of jitter. Final failure cancels pending work and sends a diagnostic ticket to `taskgrid.dead`. Poison deliveries are rejected there too. SQL retains the failure even if dead-letter publishing fails. Retrying a failed run creates a new run using the saved graph and input, so successful steps may repeat.

**Delivery is at least once for available workers with a recovering broker and database.** A worker can send an email and die before checkpointing. A lease token fences stale completions but cannot undo the email. Downstream systems should deduplicate requests by run and node when possible. Cancellation stops future transitions and work claims. A request already sent may still have an effect.

## ADR 3 · PostgreSQL is authoritative

| Tables | Keys and responsibility |
|---|---|
| users, refresh_tokens | Account UUID, unique email, BCrypt hash and expiring token digests |
| organizations, workspaces, memberships | Organization owned by user, workspace linked to organization, role per workspace and account |
| credentials, audit_log | Encrypted value per workspace and name, chronological actions with actor |
| workflows, versions | Current graph, version, cron, next trigger, hook UUID and deletion flag, historical snapshots keyed by workflow and version |
| runs, tasks | Immutable run input and graph, lifecycle state, per-node priority, attempt count, lease, timestamps, output and failure |

Flyway migrations under [db/migration](../src/main/resources/db/migration) define the exact schema. A soft delete hides a workflow but retains its history. SQL history has no automatic purge. Set an explicit retention and backup policy before handling sensitive data.

After SQL commits, distributed workers upsert successful output JSON to MongoDB `payloads` by run and node. A seven-day TTL index is asynchronous. This copy may be missing after a crash or outage. No cross-store transaction or automatic repair exists. Rebuild from authorized PostgreSQL checkpoints if needed. Redis holds short-lived IP counters and 5-second worker heartbeats with a 15-second TTL. Expired heartbeats indicate unreachability. PostgreSQL leases decide recovery.

## Operator checks

- Queue growing with no completions? Inspect `docker compose exec rabbit rabbitmqctl list_queues name messages consumers` and `docker compose exec redis redis-cli --scan --pattern 'taskgrid:worker:*'`. Check worker logs by run ID.
- Verify archive writes with `docker compose exec mongo mongosh taskgrid --quiet --eval 'db.payloads.countDocuments({})'`. Never use archive count as execution truth.
- HTTP 429 indicates an admission limit. Redis outage in distributed mode rejects API traffic. The health endpoint omits optional integrations, Redis and Rabbit. Check them independently.
- Before upgrading, back up PostgreSQL and the secret volume separately. Stop admission, drain work, then update API and workers together. Flyway runs on startup. Roll back the image only with compatible migrations. Otherwise restore a matching database snapshot and key, reconcile external effects, then resume.

## Interview prompts

**Why not acknowledge before execution?** Late acknowledgement supports redelivery. SQL leases also cover the case where a redelivery sees an existing lease and returns early.

**Why not coordinate with Redis locks?** The state transition and its ownership check belong in the same database transaction. A second lock authority creates another failure boundary.

**Where does scaling stop?** Consumers compete for due work, database connections and run locks. The scanner batches 64 tasks, and frequent joins revisit task state. Compare queue wait with handler time before adding workers.

**How would you harden this?** Add per-tenant egress policies, webhook replay protection, a transactional outbox for secondary writes, bounded history retention and isolated worker identities.
