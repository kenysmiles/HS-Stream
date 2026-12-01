create table if not exists public.hs_history_tombstones (
    owner_id text not null check (pg_catalog.length(owner_id) > 0),
    stable_key text not null check (pg_catalog.length(stable_key) > 0),
    deleted_at bigint not null check (deleted_at >= 0),
    updated_at timestamptz not null default pg_catalog.clock_timestamp(),
    primary key (owner_id, stable_key)
);

create index if not exists hs_history_tombstones_owner_deleted_idx
    on public.hs_history_tombstones(owner_id, deleted_at desc);

alter table public.hs_history_tombstones enable row level security;
revoke all on table public.hs_history_tombstones from public, anon, authenticated;
grant select, insert, update, delete on table public.hs_history_tombstones to service_role;

create or replace function public.hs_account_upsert_history(
    p_owner text,
    p_row jsonb
) returns boolean
language plpgsql
security definer
set search_path = ''
as $$
declare
    v_stable_key text;
    v_watched_at bigint;
    v_deleted_at bigint;
begin
    if p_owner is null or p_owner = '' then
        raise exception 'Tài khoản lịch sử không hợp lệ' using errcode = '22023';
    end if;
    v_stable_key := p_row ->> 'stable_key';
    if v_stable_key is null or v_stable_key = '' or pg_catalog.length(v_stable_key) > 2048 then
        raise exception 'Khóa lịch sử không hợp lệ' using errcode = '22023';
    end if;
    v_watched_at := greatest(coalesce((p_row ->> 'watched_at')::bigint, 0), 0);

    select max(t.deleted_at)
      into v_deleted_at
      from public.hs_history_tombstones t
     where t.owner_id = p_owner
       and t.stable_key in (v_stable_key, '*');

    if v_deleted_at is not null and v_watched_at <= v_deleted_at then
        return true;
    end if;

    delete from public.hs_history_tombstones
     where owner_id = p_owner
       and stable_key = v_stable_key
       and deleted_at < v_watched_at;

    insert into public.hs_watch_history (
        owner_id, stable_key, schema_version, provider_id, media_id, episode_id,
        legacy_channel_id, dub_status, season, episode, parent_id, legacy_episode_id,
        title, poster, media_url, tv_type, stream_url, position_ms, duration_ms,
        watched_at, is_completed, updated_at
    ) values (
        p_owner,
        v_stable_key,
        coalesce((p_row ->> 'schema_version')::integer, 3),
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
        v_watched_at,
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
        updated_at = excluded.updated_at
    where public.hs_watch_history.watched_at <= excluded.watched_at;

    return true;
end;
$$;

create or replace function public.hs_account_delete_history(
    p_owner text,
    p_stable_key text default null,
    p_parent_id integer default null,
    p_media_id text default null,
    p_clear_all boolean default false,
    p_deleted_at bigint default null
) returns boolean
language plpgsql
security definer
set search_path = ''
as $$
declare
    v_deleted_at bigint := greatest(
        coalesce(p_deleted_at, 0::bigint),
        (extract(epoch from pg_catalog.clock_timestamp()) * 1000)::bigint,
        0::bigint
    );
begin
    if p_owner is null or p_owner = '' then
        raise exception 'Tài khoản lịch sử không hợp lệ' using errcode = '22023';
    end if;

    if p_clear_all then
        insert into public.hs_history_tombstones(owner_id, stable_key, deleted_at, updated_at)
        values (p_owner, '*', v_deleted_at, pg_catalog.clock_timestamp())
        on conflict (owner_id, stable_key) do update set
            deleted_at = greatest(public.hs_history_tombstones.deleted_at, excluded.deleted_at),
            updated_at = excluded.updated_at;
    elsif p_stable_key is not null and p_stable_key != '' then
        insert into public.hs_history_tombstones(owner_id, stable_key, deleted_at, updated_at)
        values (p_owner, p_stable_key, v_deleted_at, pg_catalog.clock_timestamp())
        on conflict (owner_id, stable_key) do update set
            deleted_at = greatest(public.hs_history_tombstones.deleted_at, excluded.deleted_at),
            updated_at = excluded.updated_at;
    elsif p_parent_id is null and (p_media_id is null or p_media_id = '') then
        raise exception 'Thiếu điều kiện xóa lịch sử xem' using errcode = '22023';
    end if;

    insert into public.hs_history_tombstones(owner_id, stable_key, deleted_at, updated_at)
    select p_owner, h.stable_key, v_deleted_at, pg_catalog.clock_timestamp()
      from public.hs_watch_history h
     where h.owner_id = p_owner
       and (
           p_clear_all
           or (p_stable_key is not null and h.stable_key = p_stable_key)
           or (p_parent_id is not null and h.parent_id = p_parent_id)
           or (p_media_id is not null and p_media_id != '' and h.media_id = p_media_id)
       )
    on conflict (owner_id, stable_key) do update set
        deleted_at = greatest(public.hs_history_tombstones.deleted_at, excluded.deleted_at),
        updated_at = excluded.updated_at;

    delete from public.hs_watch_history h
     where h.owner_id = p_owner
       and (
           p_clear_all
           or (p_stable_key is not null and h.stable_key = p_stable_key)
           or (p_parent_id is not null and h.parent_id = p_parent_id)
           or (p_media_id is not null and p_media_id != '' and h.media_id = p_media_id)
       );
    return true;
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
begin
    v_owner := hs_private.device_owner(p_device_id, p_device_secret);
    if v_owner is null then
        raise exception 'Thiết bị chưa được liên kết' using errcode = '28000';
    end if;
    perform public.hs_account_upsert_history(v_owner, p_row);
    update public.hs_linked_devices
       set last_seen_at = pg_catalog.clock_timestamp()
     where device_id = p_device_id;
    return true;
end;
$$;

drop function if exists public.hs_device_delete_history(uuid, text, text, integer, text, boolean);
create or replace function public.hs_device_delete_history(
    p_device_id uuid,
    p_device_secret text,
    p_stable_key text default null,
    p_parent_id integer default null,
    p_media_id text default null,
    p_clear_all boolean default false,
    p_deleted_at bigint default null
) returns boolean
language plpgsql
security definer
set search_path = ''
as $$
declare
    v_owner text;
begin
    v_owner := hs_private.device_owner(p_device_id, p_device_secret);
    if v_owner is null then
        raise exception 'Thiết bị chưa được liên kết' using errcode = '28000';
    end if;
    perform public.hs_account_delete_history(
        v_owner, p_stable_key, p_parent_id, p_media_id, p_clear_all, p_deleted_at
    );
    update public.hs_linked_devices
       set last_seen_at = pg_catalog.clock_timestamp()
     where device_id = p_device_id;
    return true;
end;
$$;

revoke all on function public.hs_account_upsert_history(text, jsonb) from public, anon, authenticated;
revoke all on function public.hs_account_delete_history(text, text, integer, text, boolean, bigint) from public, anon, authenticated;
grant execute on function public.hs_account_upsert_history(text, jsonb) to service_role;
grant execute on function public.hs_account_delete_history(text, text, integer, text, boolean, bigint) to service_role;

revoke all on function public.hs_device_upsert_history(uuid, text, jsonb) from public, anon, authenticated;
revoke all on function public.hs_device_delete_history(uuid, text, text, integer, text, boolean, bigint) from public, anon, authenticated;
grant execute on function public.hs_device_upsert_history(uuid, text, jsonb) to anon, authenticated;
grant execute on function public.hs_device_delete_history(uuid, text, text, integer, text, boolean, bigint) to anon, authenticated;
