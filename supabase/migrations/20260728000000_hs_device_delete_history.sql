create or replace function public.hs_device_delete_history(
    p_device_id uuid,
    p_device_secret text,
    p_stable_key text default null,
    p_parent_id integer default null,
    p_media_id text default null,
    p_clear_all boolean default false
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

    if p_clear_all then
        delete from public.hs_watch_history
         where owner_id = v_owner;
    elsif p_stable_key is not null and p_stable_key != '' then
        delete from public.hs_watch_history
         where owner_id = v_owner
           and stable_key = p_stable_key;
    elsif p_parent_id is not null then
        delete from public.hs_watch_history
         where owner_id = v_owner
           and parent_id = p_parent_id;
    elsif p_media_id is not null and p_media_id != '' then
        delete from public.hs_watch_history
         where owner_id = v_owner
           and media_id = p_media_id;
    else
        raise exception 'Thiếu điều kiện xóa lịch sử xem' using errcode = '22023';
    end if;

    update public.hs_linked_devices
       set last_seen_at = pg_catalog.clock_timestamp()
     where device_id = p_device_id;
    return true;
end;
$$;
