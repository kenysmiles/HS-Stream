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
begin
    if p_code is null or p_code !~ '^[0-9]{6}$' then
        raise exception 'Mã ghép phải gồm đúng 6 chữ số' using errcode = '22023';
    end if;
    if p_owner is null or p_owner = '' or pg_catalog.length(p_owner) > 128 then
        raise exception 'Tài khoản HS Stream không hợp lệ' using errcode = '22023';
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
        v_device_id, v_device_secret_hash, p_owner, true,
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
