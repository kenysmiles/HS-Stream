-- Migration: Cloud bookmarks, crowd-sourced skip timestamps, device names,
-- provider failover domains for KKPHIM/NGUONC, and >90-day tombstone pruning.

-- 1. Provider domain failover entries
insert into public.hs_provider_domains (provider_id, domains)
values (
    'yanhh3d',
    array[
        'https://yanhh3d.you',
        'https://yanhh3d.now',
        'https://yanhh3d.pw',
        'https://yanhh3d.love',
        'https://yanhh3d.ac',
        'https://yanhh3d.me',
        'https://yanhh3d.de'
    ]::text[]
)
on conflict (provider_id) do update
set domains = excluded.domains,
    updated_at = pg_catalog.clock_timestamp();

insert into public.hs_provider_domains (provider_id, domains)
values ('kkphim', array['https://phimapi.com']::text[])
on conflict (provider_id) do nothing;

insert into public.hs_provider_domains (provider_id, domains)
values ('nguonc', array['https://phim.nguonc.com']::text[])
on conflict (provider_id) do nothing;

-- 2. Prune history tombstones older than 90 days during account delete operations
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

    delete from public.hs_history_tombstones
     where owner_id = p_owner
       and updated_at < pg_catalog.clock_timestamp() - interval '90 days';

    return true;
end;
$$;

revoke all on function public.hs_account_delete_history(text, text, integer, text, boolean, bigint)
    from public, anon, authenticated;
grant execute on function public.hs_account_delete_history(text, text, integer, text, boolean, bigint)
    to service_role;

-- 3. Optional device names for paired TVs / projectors
alter table public.hs_pairing_codes add column if not exists device_name text;
alter table public.hs_linked_devices add column if not exists device_name text;

drop function if exists public.hs_create_pairing_code(uuid, text);
create or replace function public.hs_create_pairing_code(
    p_device_id uuid,
    p_device_secret text,
    p_device_name text default null
) returns text
language plpgsql
security definer
set search_path = ''
as $$
declare
    v_code text;
    v_attempt integer;
    v_device_name text := pg_catalog.left(nullif(pg_catalog.btrim(p_device_name), ''), 120);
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
                created_at, expires_at, approved_at, device_name
            ) values (
                v_code,
                p_device_id,
                extensions.digest(p_device_secret, 'sha256'),
                'pending',
                null,
                pg_catalog.clock_timestamp(),
                pg_catalog.clock_timestamp() + interval '10 minutes',
                null,
                v_device_name
            )
            on conflict (device_id) do update set
                code = excluded.code,
                device_secret_hash = excluded.device_secret_hash,
                status = 'pending',
                owner_id = null,
                created_at = excluded.created_at,
                expires_at = excluded.expires_at,
                approved_at = null,
                device_name = coalesce(excluded.device_name, public.hs_pairing_codes.device_name);
            return v_code;
        exception when unique_violation then
            null;
        end;
    end loop;

    raise exception 'Không tạo được mã ghép. Vui lòng thử lại.' using errcode = '55000';
end;
$$;

revoke all on function public.hs_create_pairing_code(uuid, text, text) from public;
grant execute on function public.hs_create_pairing_code(uuid, text, text) to anon, authenticated;

create or replace function public.hs_approve_pairing_code_for_owner(
    p_code text,
    p_owner text
) returns boolean
language plpgsql
security definer
set search_path = ''
as $$
declare
    v_device_id uuid;
    v_device_secret_hash bytea;
    v_device_name text;
begin
    if p_code is null or p_code !~ '^[0-9]{6}$' then
        raise exception 'Mã ghép phải gồm đúng 6 chữ số' using errcode = '22023';
    end if;
    if p_owner is null or p_owner = '' or pg_catalog.length(p_owner) > 128 then
        raise exception 'Tài khoản HS Stream không hợp lệ' using errcode = '22023';
    end if;

    select p.device_id, p.device_secret_hash, p.device_name
      into v_device_id, v_device_secret_hash, v_device_name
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
        created_at, authorized_at, last_seen_at, device_name
    ) values (
        v_device_id, v_device_secret_hash, p_owner, true,
        pg_catalog.clock_timestamp(), pg_catalog.clock_timestamp(), pg_catalog.clock_timestamp(), v_device_name
    )
    on conflict (device_id) do update set
        device_secret_hash = excluded.device_secret_hash,
        owner_id = excluded.owner_id,
        authorized = true,
        authorized_at = excluded.authorized_at,
        last_seen_at = excluded.last_seen_at,
        device_name = coalesce(excluded.device_name, public.hs_linked_devices.device_name);

    update public.hs_pairing_codes
       set status = 'approved',
           owner_id = p_owner,
           approved_at = pg_catalog.clock_timestamp()
     where code = p_code;

    return true;
end;
$$;

revoke all on function public.hs_approve_pairing_code_for_owner(text, text)
    from public, anon, authenticated, service_role;
grant execute on function public.hs_approve_pairing_code_for_owner(text, text)
    to service_role;

-- 4. Crowd-sourced shared intro skip timestamps
create or replace function public.hs_get_community_skip_settings(
    p_movie_id text
) returns jsonb
language sql
stable
security definer
set search_path = ''
as $$
    select jsonb_build_object(
        'movie_id', p_movie_id,
        'intro_start_seconds', s.intro_start_seconds,
        'intro_end_seconds', s.intro_end_seconds,
        'contributor_count', s.contributor_count
    )
    from (
        select
            intro_start_seconds,
            intro_end_seconds,
            count(*)::integer as contributor_count,
            max(updated_at) as latest_update
        from public.hs_skip_settings
        where movie_id = p_movie_id
          and intro_end_seconds > intro_start_seconds
          and (intro_end_seconds - intro_start_seconds) between 5 and 600
        group by intro_start_seconds, intro_end_seconds
        order by count(*) desc, max(updated_at) desc
        limit 1
    ) s
$$;

revoke all on function public.hs_get_community_skip_settings(text) from public;
grant execute on function public.hs_get_community_skip_settings(text) to anon, authenticated, service_role;

-- 5. Cloud Bookmarks & Favorites + Tombstones
create table if not exists public.hs_bookmarks (
    owner_id text not null check (pg_catalog.length(owner_id) > 0),
    bookmark_key text not null check (pg_catalog.length(bookmark_key) > 0),
    local_id integer not null,
    provider_id text not null,
    api_name text not null,
    media_url text not null,
    title text not null,
    poster text,
    tv_type text not null default 'TvSeries',
    year integer,
    plot text,
    tags jsonb,
    watch_status integer not null default 5,
    is_favorite boolean not null default false,
    bookmarked_at bigint not null default 0,
    favorites_at bigint not null default 0,
    updated_at_ms bigint not null default 0,
    updated_at timestamptz not null default pg_catalog.clock_timestamp(),
    primary key (owner_id, bookmark_key)
);

create index if not exists hs_bookmarks_owner_updated_idx
    on public.hs_bookmarks(owner_id, updated_at_ms desc);

alter table public.hs_bookmarks enable row level security;
revoke all on table public.hs_bookmarks from public, anon, authenticated;
grant select, insert, update, delete on table public.hs_bookmarks to service_role;

create table if not exists public.hs_bookmark_tombstones (
    owner_id text not null check (pg_catalog.length(owner_id) > 0),
    bookmark_key text not null check (pg_catalog.length(bookmark_key) > 0),
    deleted_at bigint not null check (deleted_at >= 0),
    updated_at timestamptz not null default pg_catalog.clock_timestamp(),
    primary key (owner_id, bookmark_key)
);

alter table public.hs_bookmark_tombstones enable row level security;
revoke all on table public.hs_bookmark_tombstones from public, anon, authenticated;
grant select, insert, update, delete on table public.hs_bookmark_tombstones to service_role;

create or replace function public.hs_account_delete_bookmark(
    p_owner text,
    p_bookmark_key text,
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
    if p_owner is null or p_owner = '' or p_bookmark_key is null or p_bookmark_key = '' then
        raise exception 'Thông tin xóa tủ phim không hợp lệ' using errcode = '22023';
    end if;

    insert into public.hs_bookmark_tombstones(owner_id, bookmark_key, deleted_at, updated_at)
    values (p_owner, p_bookmark_key, v_deleted_at, pg_catalog.clock_timestamp())
    on conflict (owner_id, bookmark_key) do update set
        deleted_at = greatest(public.hs_bookmark_tombstones.deleted_at, excluded.deleted_at),
        updated_at = excluded.updated_at;

    delete from public.hs_bookmarks
     where owner_id = p_owner
       and bookmark_key = p_bookmark_key
       and updated_at_ms <= v_deleted_at;

    delete from public.hs_bookmark_tombstones
     where owner_id = p_owner
       and updated_at < pg_catalog.clock_timestamp() - interval '90 days';

    return true;
end;
$$;

create or replace function public.hs_account_upsert_bookmark(
    p_owner text,
    p_row jsonb
) returns boolean
language plpgsql
security definer
set search_path = ''
as $$
declare
    v_bookmark_key text;
    v_updated_at_ms bigint;
    v_deleted_at bigint;
    v_watch_status integer;
    v_is_favorite boolean;
begin
    if p_owner is null or p_owner = '' then
        raise exception 'Tài khoản tủ phim không hợp lệ' using errcode = '22023';
    end if;
    v_bookmark_key := p_row ->> 'bookmark_key';
    if v_bookmark_key is null or v_bookmark_key = '' or pg_catalog.length(v_bookmark_key) > 2048 then
        raise exception 'Khóa tủ phim không hợp lệ' using errcode = '22023';
    end if;
    v_updated_at_ms := greatest(coalesce((p_row ->> 'updated_at_ms')::bigint, 0), 0);
    v_watch_status := coalesce((p_row ->> 'watch_status')::integer, 5);
    v_is_favorite := coalesce((p_row ->> 'is_favorite')::boolean, false);

    select t.deleted_at
      into v_deleted_at
      from public.hs_bookmark_tombstones t
     where t.owner_id = p_owner
       and t.bookmark_key = v_bookmark_key;

    if v_deleted_at is not null and v_updated_at_ms <= v_deleted_at then
        return true;
    end if;

    if v_watch_status = 5 and not v_is_favorite then
        perform public.hs_account_delete_bookmark(p_owner, v_bookmark_key, v_updated_at_ms);
        return true;
    end if;

    delete from public.hs_bookmark_tombstones
     where owner_id = p_owner
       and bookmark_key = v_bookmark_key
       and deleted_at < v_updated_at_ms;

    insert into public.hs_bookmarks (
        owner_id, bookmark_key, local_id, provider_id, api_name, media_url, title,
        poster, tv_type, year, plot, tags, watch_status, is_favorite,
        bookmarked_at, favorites_at, updated_at_ms, updated_at
    ) values (
        p_owner,
        v_bookmark_key,
        coalesce((p_row ->> 'local_id')::integer, 0),
        pg_catalog.left(coalesce(p_row ->> 'provider_id', ''), 512),
        pg_catalog.left(coalesce(p_row ->> 'api_name', ''), 256),
        pg_catalog.left(coalesce(p_row ->> 'media_url', ''), 8192),
        pg_catalog.left(coalesce(p_row ->> 'title', ''), 2048),
        pg_catalog.left(nullif(p_row ->> 'poster', ''), 8192),
        pg_catalog.left(coalesce(p_row ->> 'tv_type', 'TvSeries'), 128),
        (p_row ->> 'year')::integer,
        pg_catalog.left(nullif(p_row ->> 'plot', ''), 8192),
        case when jsonb_typeof(p_row -> 'tags') = 'array' then p_row -> 'tags' else null end,
        v_watch_status,
        v_is_favorite,
        greatest(coalesce((p_row ->> 'bookmarked_at')::bigint, 0), 0),
        greatest(coalesce((p_row ->> 'favorites_at')::bigint, 0), 0),
        v_updated_at_ms,
        pg_catalog.clock_timestamp()
    )
    on conflict (owner_id, bookmark_key) do update set
        local_id = excluded.local_id,
        provider_id = excluded.provider_id,
        api_name = excluded.api_name,
        media_url = excluded.media_url,
        title = excluded.title,
        poster = excluded.poster,
        tv_type = excluded.tv_type,
        year = excluded.year,
        plot = excluded.plot,
        tags = excluded.tags,
        watch_status = excluded.watch_status,
        is_favorite = excluded.is_favorite,
        bookmarked_at = excluded.bookmarked_at,
        favorites_at = excluded.favorites_at,
        updated_at_ms = excluded.updated_at_ms,
        updated_at = excluded.updated_at
    where public.hs_bookmarks.updated_at_ms <= excluded.updated_at_ms;

    return true;
end;
$$;

create or replace function public.hs_device_fetch_bookmarks(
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
        pg_catalog.jsonb_agg(pg_catalog.to_jsonb(b) order by b.updated_at_ms desc),
        '[]'::jsonb
    )
      into v_rows
      from public.hs_bookmarks b
     where b.owner_id = v_owner;

    update public.hs_linked_devices
       set last_seen_at = pg_catalog.clock_timestamp()
     where device_id = p_device_id;

    return v_rows;
end;
$$;

create or replace function public.hs_device_upsert_bookmark(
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
    perform public.hs_account_upsert_bookmark(v_owner, p_row);
    update public.hs_linked_devices
       set last_seen_at = pg_catalog.clock_timestamp()
     where device_id = p_device_id;
    return true;
end;
$$;

create or replace function public.hs_device_delete_bookmark(
    p_device_id uuid,
    p_device_secret text,
    p_bookmark_key text,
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
    perform public.hs_account_delete_bookmark(v_owner, p_bookmark_key, p_deleted_at);
    update public.hs_linked_devices
       set last_seen_at = pg_catalog.clock_timestamp()
     where device_id = p_device_id;
    return true;
end;
$$;

revoke all on function public.hs_account_delete_bookmark(text, text, bigint) from public, anon, authenticated;
revoke all on function public.hs_account_upsert_bookmark(text, jsonb) from public, anon, authenticated;
grant execute on function public.hs_account_delete_bookmark(text, text, bigint) to service_role;
grant execute on function public.hs_account_upsert_bookmark(text, jsonb) to service_role;

revoke all on function public.hs_device_fetch_bookmarks(uuid, text) from public, anon, authenticated;
revoke all on function public.hs_device_upsert_bookmark(uuid, text, jsonb) from public, anon, authenticated;
revoke all on function public.hs_device_delete_bookmark(uuid, text, text, bigint) from public, anon, authenticated;
grant execute on function public.hs_device_fetch_bookmarks(uuid, text) to anon, authenticated;
grant execute on function public.hs_device_upsert_bookmark(uuid, text, jsonb) to anon, authenticated;
grant execute on function public.hs_device_delete_bookmark(uuid, text, text, bigint) to anon, authenticated;
