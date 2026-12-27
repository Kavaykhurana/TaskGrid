create table workflows(
 id uuid primary key,workspace uuid not null references workspaces,name text not null,
 definition text not null,version integer not null,cron text,next_at timestamptz,
 hook uuid not null unique,deleted boolean not null default false
);
create index workflow_workspace on workflows(workspace) where not deleted;
create index scheduled on workflows(next_at) where not deleted and next_at is not null;
create table versions(
 id uuid references workflows,version integer,name text not null,cron text,definition text not null,
 primary key(id,version)
);
