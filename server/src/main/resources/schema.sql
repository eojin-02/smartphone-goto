create table if not exists sessions (
  id              text primary key,
  target          text,
  ra_deg          double precision,
  dec_deg         double precision,
  frames_expected int,
  device          text,
  started_at      timestamptz,
  created_at      timestamptz not null default now()
);

create table if not exists frames (
  session_id text not null references sessions(id) on delete cascade,
  n          int  not null,
  path       text not null,
  sha256     text not null,
  bytes      bigint not null,
  created_at timestamptz not null default now(),
  primary key (session_id, n)
);

create table if not exists weight_maps (
  session_id text not null references sessions(id) on delete cascade,
  n          int  not null,
  path       text not null,
  sha256     text not null,
  primary key (session_id, n)
);

-- jobs: 메시지 브로커 없이 SKIP LOCKED 로 돌리는 큐 (ADR-007)
create table if not exists jobs (
  id         bigserial primary key,
  session_id text not null references sessions(id) on delete cascade,
  type       text not null,
  state      text not null default 'queued',
  attempts   int  not null default 0,
  locked_at  timestamptz,
  error      text,
  created_at timestamptz not null default now()
);
create index if not exists jobs_queued on jobs (id) where state = 'queued';

create table if not exists results (
  session_id text primary key references sessions(id) on delete cascade,
  path       text not null,
  metrics    text,
  created_at timestamptz not null default now()
);

create table if not exists model_versions (
  id         bigserial primary key,
  name       text not null,
  version    text not null,
  path       text not null,
  card       text,
  created_at timestamptz not null default now(),
  unique (name, version)
);
