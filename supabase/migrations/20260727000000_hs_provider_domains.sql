-- Public, read-only runtime configuration for providers whose domains change often.
-- No secret values belong in this table.
create table if not exists public.hs_provider_domains (
    provider_id text primary key,
    domains text[] not null,
    updated_at timestamptz not null default pg_catalog.clock_timestamp(),
    constraint hs_provider_domains_provider_id_format
        check (provider_id ~ '^[a-z0-9_-]+$'),
    constraint hs_provider_domains_not_empty
        check (pg_catalog.cardinality(domains) > 0)
);

comment on table public.hs_provider_domains is
    'Public read-only provider domain candidates used for runtime failover.';

alter table public.hs_provider_domains enable row level security;

revoke all on table public.hs_provider_domains from anon, authenticated;
grant select on table public.hs_provider_domains to anon, authenticated;

create policy hs_provider_domains_public_read
    on public.hs_provider_domains
    for select
    to anon, authenticated
    using (true);

insert into public.hs_provider_domains (provider_id, domains)
values (
    'yanhh3d',
    array[
        'https://yanhh3d.de',
        'https://yanhh3d.pw',
        'https://yanhh3d.love',
        'https://yanhh3d.ac',
        'https://yanhh3d.me'
    ]::text[]
)
on conflict (provider_id) do update
set domains = excluded.domains,
    updated_at = pg_catalog.clock_timestamp();
