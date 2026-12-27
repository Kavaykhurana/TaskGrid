create table runs (
    id uuid primary key,
    workspace uuid not null references workspaces(id),
    workflow uuid not null references workflows(id),
    definition text not null,
    input text not null,
    status text not null check(status in ('QUEUED','RUNNING','SUCCEEDED','FAILED','CANCELLED')),
    created_at timestamptz not null default clock_timestamp(),
    finished_at timestamptz
);
create index runs_history on runs(workspace,created_at desc);
create index runs_active on runs(workspace) where status in ('QUEUED','RUNNING');

create table tasks (
    run_id uuid references runs(id) on delete cascade,
    node text,
    position int not null,
    priority int not null check(priority between 0 and 9),
    status text not null check(status in ('WAITING','READY','RUNNING','SUCCEEDED','SKIPPED','FAILED','CANCELLED')),
    ready_at timestamptz,
    publish_at timestamptz,
    started_at timestamptz,
    finished_at timestamptz,
    attempts int not null default 0,
    lease uuid,
    lease_until timestamptz,
    output text,
    error text,
    primary key (run_id,node)
);
create index tasks_ready on tasks(publish_at, priority desc) where status='READY';
create index tasks_expired on tasks(lease_until) where status='RUNNING';
