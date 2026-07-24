create schema if not exists hs_private;
revoke all on schema hs_private from public, anon, authenticated;

create table if not exists public.hs_linked_devices (
    device_id uuid primary key,
    device_secret_hash bytea not null,
    owner_id text not null check (pg_catalog.length(owner_id) > 0),
    authorized boolean not null default true,
    created_at timestamptz not null default pg_catalog.now(),
    authorized_at timestamptz not null default pg_catalog.now(),
    last_seen_at timestamptz not null default pg_catalog.now()
);
create index if not exists hs_linked_devices_owner_id_idx
    on public.hs_linked_devices(owner_id);
alter table public.hs_linked_devices enable row level security;
revoke all on table public.hs_linked_devices from anon, authenticated;

create table if not exists public.hs_pairing_codes (
    code text primary key check (code ~ '^[0-9]{6}$'),
    device_id uuid not null unique,
    device_secret_hash bytea not null,
    status text not null default 'pending' check (status in ('pending', 'approved')),
    owner_id text,
    created_at timestamptz not null default pg_catalog.now(),
    expires_at timestamptz not null,
    approved_at timestamptz
);
create index if not exists hs_pairing_codes_expires_at_idx
    on public.hs_pairing_codes(expires_at);
alter table public.hs_pairing_codes enable row level security;
revoke all on table public.hs_pairing_codes from anon, authenticated;

create or replace function hs_private.device_owner(
    p_device_id uuid,
    p_device_secret text
) returns text
language sql
stable
set search_path = ''
as $$
    select d.owner_id
    from public.hs_linked_devices d
    where d.device_id = p_device_id
      and d.authorized
      and d.device_secret_hash = extensions.digest(p_device_secret, 'sha256')
$$;
revoke all on function hs_private.device_owner(uuid, text) from public, anon, authenticated;

create or replace function public.hs_create_pairing_code(
    p_device_id uuid,
    p_device_secret text
) returns text
language plpgsql
security definer
set search_path = ''
as $$
declare
    v_code text;
    v_attempt integer;
begin
    if p_device_id is null
       or p_device_secret is null
       or pg_catalog.length(p_device_secret) < 48
       or pg_catalog.length(p_device_secret) > 256 then
        raise exception 'Thông tin thiết bị không hợp lệ' using errcode = '22023';
    end if;

    delete from public.hs_pairing_codes
    where expires_at < pg_catalog.clock_timestamp() - interval '1 day';

    for v_attempt in 1..20 loop
        v_code := pg_catalog.lpad(
            pg_catalog.floor(pg_catalog.random() * 1000000)::integer::text,
            6,
            '0'
        );
        begin
            insert into public.hs_pairing_codes (
                code, device_id, device_secret_hash, status, owner_id,
                created_at, expires_at, approved_at
            ) values (
                v_code,
                p_device_id,
                extensions.digest(p_device_secret, 'sha256'),
                'pending',
                null,
                pg_catalog.clock_timestamp(),
                pg_catalog.clock_timestamp() + interval '10 minutes',
                null
            )
            on conflict (device_id) do update set
                code = excluded.code,
                device_secret_hash = excluded.device_secret_hash,
                status = 'pending',
                owner_id = null,
                created_at = excluded.created_at,
                expires_at = excluded.expires_at,
                approved_at = null;
            return v_code;
        exception when unique_violation then
            null;
        end;
    end loop;

    raise exception 'Không tạo được mã ghép. Vui lòng thử lại.' using errcode = '55000';
end;
$$;

create or replace function public.hs_poll_pairing_code(
    p_code text,
    p_device_id uuid,
    p_device_secret text
) returns text
language plpgsql
security definer
set search_path = ''
as $$
declare
    v_owner text;
begin
    select p.owner_id
      into v_owner
      from public.hs_pairing_codes p
     where p.code = p_code
       and p.device_id = p_device_id
       and p.device_secret_hash = extensions.digest(p_device_secret, 'sha256')
       and p.status = 'approved'
       and p.expires_at > pg_catalog.clock_timestamp();

    if v_owner is not null then
        update public.hs_linked_devices
           set last_seen_at = pg_catalog.clock_timestamp()
         where device_id = p_device_id
           and owner_id = v_owner;
    end if;
    return v_owner;
end;
$$;

create or replace function public.hs_approve_pairing_code(
    p_code text
) returns boolean
language plpgsql
security definer
set search_path = ''
as $$
declare
    v_jwt jsonb := auth.jwt();
    v_owner text;
    v_device_id uuid;
    v_device_secret_hash bytea;
begin
    v_owner := v_jwt ->> 'sub';
    if v_owner is null
       or v_owner = ''
       or v_jwt ->> 'iss' <> 'https://securetoken.google.com/hs-stream'
       or v_jwt ->> 'aud' <> 'hs-stream'
       or coalesce(v_jwt -> 'firebase' ->> 'sign_in_provider', '') = 'anonymous' then
        raise exception 'Cần đăng nhập tài khoản HS Stream trước' using errcode = '28000';
    end if;

    select p.device_id, p.device_secret_hash
      into v_device_id, v_device_secret_hash
      from public.hs_pairing_codes p
     where p.code = p_code
       and p.status = 'pending'
       and p.expires_at > pg_catalog.clock_timestamp()
     for update;

    if v_device_id is null then
        raise exception 'Mã ghép không hợp lệ, đã dùng hoặc đã hết hạn' using errcode = '22023';
    end if;

    insert into public.hs_linked_devices (
        device_id, device_secret_hash, owner_id, authorized,
        created_at, authorized_at, last_seen_at
    ) values (
        v_device_id, v_device_secret_hash, v_owner, true,
        pg_catalog.clock_timestamp(), pg_catalog.clock_timestamp(), pg_catalog.clock_timestamp()
    )
    on conflict (device_id) do update set
        device_secret_hash = excluded.device_secret_hash,
        owner_id = excluded.owner_id,
        authorized = true,
        authorized_at = excluded.authorized_at,
        last_seen_at = excluded.last_seen_at;

    update public.hs_pairing_codes
       set status = 'approved',
           owner_id = v_owner,
           approved_at = pg_catalog.clock_timestamp()
     where code = p_code;

    return true;
end;
$$;

create or replace function public.hs_device_fetch_history(
    p_device_id uuid,
    p_device_secret text
) returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
    v_owner text;
    v_rows jsonb;
begin
    v_owner := hs_private.device_owner(p_device_id, p_device_secret);
    if v_owner is null then
        raise exception 'Thiết bị chưa được liên kết' using errcode = '28000';
    end if;

    select coalesce(
        pg_catalog.jsonb_agg(pg_catalog.to_jsonb(h) order by h.watched_at desc),
        '[]'::jsonb
    )
      into v_rows
      from public.hs_watch_history h
     where h.owner_id = v_owner;

    update public.hs_linked_devices
       set last_seen_at = pg_catalog.clock_timestamp()
     where device_id = p_device_id;
    return v_rows;
end;
$$;

create or replace function public.hs_device_upsert_history(
    p_device_id uuid,
    p_device_secret text,
    p_row jsonb
) returns boolean
language plpgsql
security definer
set search_path = ''
as $$
declare
    v_owner text;
    v_stable_key text;
begin
    v_owner := hs_private.device_owner(p_device_id, p_device_secret);
    if v_owner is null then
        raise exception 'Thiết bị chưa được liên kết' using errcode = '28000';
    end if;

    v_stable_key := p_row ->> 'stable_key';
    if v_stable_key is null or v_stable_key = '' or pg_catalog.length(v_stable_key) > 2048 then
        raise exception 'Khóa lịch sử không hợp lệ' using errcode = '22023';
    end if;

    insert into public.hs_watch_history (
        owner_id, stable_key, schema_version, provider_id, media_id, episode_id,
        legacy_channel_id, dub_status, season, episode, parent_id, legacy_episode_id,
        title, poster, media_url, tv_type, stream_url, position_ms, duration_ms,
        watched_at, is_completed, updated_at
    ) values (
        v_owner,
        v_stable_key,
        coalesce((p_row ->> 'schema_version')::integer, 2),
        pg_catalog.left(coalesce(p_row ->> 'provider_id', ''), 512),
        pg_catalog.left(coalesce(p_row ->> 'media_id', ''), 1024),
        pg_catalog.left(coalesce(p_row ->> 'episode_id', ''), 1024),
        pg_catalog.left(nullif(p_row ->> 'legacy_channel_id', ''), 1024),
        pg_catalog.left(coalesce(p_row ->> 'dub_status', 'none'), 128),
        (p_row ->> 'season')::integer,
        (p_row ->> 'episode')::integer,
        (p_row ->> 'parent_id')::integer,
        (p_row ->> 'legacy_episode_id')::integer,
        pg_catalog.left(coalesce(p_row ->> 'title', ''), 2048),
        pg_catalog.left(nullif(p_row ->> 'poster', ''), 8192),
        pg_catalog.left(nullif(p_row ->> 'media_url', ''), 8192),
        pg_catalog.left(coalesce(p_row ->> 'tv_type', 'TvSeries'), 128),
        pg_catalog.left(nullif(p_row ->> 'stream_url', ''), 16384),
        greatest(coalesce((p_row ->> 'position_ms')::bigint, 0), 0),
        greatest(coalesce((p_row ->> 'duration_ms')::bigint, 0), 0),
        greatest(coalesce((p_row ->> 'watched_at')::bigint, 0), 0),
        coalesce((p_row ->> 'is_completed')::boolean, false),
        pg_catalog.clock_timestamp()
    )
    on conflict (owner_id, stable_key) do update set
        schema_version = excluded.schema_version,
        provider_id = excluded.provider_id,
        media_id = excluded.media_id,
        episode_id = excluded.episode_id,
        legacy_channel_id = excluded.legacy_channel_id,
        dub_status = excluded.dub_status,
        season = excluded.season,
        episode = excluded.episode,
        parent_id = excluded.parent_id,
        legacy_episode_id = excluded.legacy_episode_id,
        title = excluded.title,
        poster = excluded.poster,
        media_url = excluded.media_url,
        tv_type = excluded.tv_type,
        stream_url = excluded.stream_url,
        position_ms = excluded.position_ms,
        duration_ms = excluded.duration_ms,
        watched_at = excluded.watched_at,
        is_completed = excluded.is_completed,
        updated_at = excluded.updated_at;

    update public.hs_linked_devices
       set last_seen_at = pg_catalog.clock_timestamp()
     where device_id = p_device_id;
    return true;
end;
$$;

create or replace function public.hs_device_fetch_skip_settings(
    p_device_id uuid,
    p_device_secret text,
    p_movie_id text
) returns jsonb
language plpgsql
security definer
set search_path = ''
as $$
declare
    v_owner text;
    v_rows jsonb;
begin
    v_owner := hs_private.device_owner(p_device_id, p_device_secret);
    if v_owner is null then
        raise exception 'Thiết bị chưa được liên kết' using errcode = '28000';
    end if;

    select coalesce(
        pg_catalog.jsonb_agg(pg_catalog.to_jsonb(s)),
        '[]'::jsonb
    )
      into v_rows
      from public.hs_skip_settings s
     where s.owner_id = v_owner
       and s.movie_id = p_movie_id;

    update public.hs_linked_devices
       set last_seen_at = pg_catalog.clock_timestamp()
     where device_id = p_device_id;
    return v_rows;
end;
$$;

create or replace function public.hs_device_upsert_skip_settings(
    p_device_id uuid,
    p_device_secret text,
    p_row jsonb
) returns boolean
language plpgsql
security definer
set search_path = ''
as $$
declare
    v_owner text;
    v_movie_id text;
    v_intro_start integer;
    v_intro_end integer;
begin
    v_owner := hs_private.device_owner(p_device_id, p_device_secret);
    if v_owner is null then
        raise exception 'Thiết bị chưa được liên kết' using errcode = '28000';
    end if;

    v_movie_id := p_row ->> 'movie_id';
    if v_movie_id is null or v_movie_id = '' or pg_catalog.length(v_movie_id) > 2048 then
        raise exception 'Mã phim không hợp lệ' using errcode = '22023';
    end if;
    v_intro_start := greatest(
        coalesce((p_row ->> 'intro_start_seconds')::integer, 0), 0
    );
    v_intro_end := greatest(
        coalesce((p_row ->> 'intro_end_seconds')::integer, 0), v_intro_start
    );

    insert into public.hs_skip_settings (
        owner_id, movie_id, movie_name, intro_start_seconds, intro_end_seconds,
        ad_skip_seconds, auto_skip_intro_enabled, updated_at
    ) values (
        v_owner,
        v_movie_id,
        pg_catalog.left(coalesce(p_row ->> 'movie_name', ''), 2048),
        v_intro_start,
        v_intro_end,
        greatest(coalesce((p_row ->> 'ad_skip_seconds')::integer, 0), 0),
        coalesce((p_row ->> 'auto_skip_intro_enabled')::boolean, true),
        pg_catalog.clock_timestamp()
    )
    on conflict (owner_id, movie_id) do update set
        movie_name = excluded.movie_name,
        intro_start_seconds = excluded.intro_start_seconds,
        intro_end_seconds = excluded.intro_end_seconds,
        ad_skip_seconds = excluded.ad_skip_seconds,
        auto_skip_intro_enabled = excluded.auto_skip_intro_enabled,
        updated_at = excluded.updated_at;

    update public.hs_linked_devices
       set last_seen_at = pg_catalog.clock_timestamp()
     where device_id = p_device_id;
    return true;
end;
$$;

create or replace function public.hs_unlink_device(
    p_device_id uuid,
    p_device_secret text
) returns boolean
language plpgsql
security definer
set search_path = ''
as $$
begin
    delete from public.hs_pairing_codes
     where device_id = p_device_id
       and device_secret_hash = extensions.digest(p_device_secret, 'sha256');
    delete from public.hs_linked_devices
     where device_id = p_device_id
       and device_secret_hash = extensions.digest(p_device_secret, 'sha256');
    return found;
end;
$$;

revoke all on function public.hs_create_pairing_code(uuid, text) from public, anon, authenticated;
revoke all on function public.hs_poll_pairing_code(text, uuid, text) from public, anon, authenticated;
revoke all on function public.hs_approve_pairing_code(text) from public, anon, authenticated;
revoke all on function public.hs_device_fetch_history(uuid, text) from public, anon, authenticated;
revoke all on function public.hs_device_upsert_history(uuid, text, jsonb) from public, anon, authenticated;
revoke all on function public.hs_device_fetch_skip_settings(uuid, text, text) from public, anon, authenticated;
revoke all on function public.hs_device_upsert_skip_settings(uuid, text, jsonb) from public, anon, authenticated;
revoke all on function public.hs_unlink_device(uuid, text) from public, anon, authenticated;

grant execute on function public.hs_create_pairing_code(uuid, text) to anon, authenticated;
grant execute on function public.hs_poll_pairing_code(text, uuid, text) to anon, authenticated;
grant execute on function public.hs_approve_pairing_code(text) to anon, authenticated;
grant execute on function public.hs_device_fetch_history(uuid, text) to anon, authenticated;
grant execute on function public.hs_device_upsert_history(uuid, text, jsonb) to anon, authenticated;
grant execute on function public.hs_device_fetch_skip_settings(uuid, text, text) to anon, authenticated;
grant execute on function public.hs_device_upsert_skip_settings(uuid, text, jsonb) to anon, authenticated;
grant execute on function public.hs_unlink_device(uuid, text) to anon, authenticated;
