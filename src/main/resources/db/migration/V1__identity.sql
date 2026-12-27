create table users(
    id uuid primary key,
    email text not null unique,
    password_hash text not null
);
create table refresh_tokens(
    digest bytea primary key,
    account uuid not null references users,
    expires timestamptz not null default now() + interval '7 days'
);
create index refresh_expiry on refresh_tokens(expires);
create table organizations(
    id uuid primary key,
    owner_id uuid not null references users,
    name text not null,
    unique(owner_id,name)
);
create table workspaces(
    id uuid primary key,
    organization uuid not null references organizations,
    name text not null
);
create table memberships(
    workspace uuid not null references workspaces,
    account uuid not null references users,
    role text not null check(role in ('VIEWER','EDITOR','ADMIN')),
    primary key(workspace,account)
);
create index account_workspaces on memberships(account);
create table credentials(
    workspace uuid not null references workspaces,
    name text not null,
    host text not null,
    encrypted bytea not null,
    primary key(workspace,name)
);
create table audit_log(
    id bigint generated always as identity primary key,
    workspace uuid not null references workspaces,
    actor uuid references users,
    action text not null,
    at timestamptz not null default now()
);
create index audit_history on audit_log(workspace,id desc);
