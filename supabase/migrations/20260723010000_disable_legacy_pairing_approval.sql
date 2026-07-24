-- Firebase tokens must be verified by the hs-approve-pairing Edge Function.
-- Keep the legacy one-argument RPC unavailable so it cannot bypass that bridge.
revoke all on function public.hs_approve_pairing_code(text)
    from public, anon, authenticated, service_role;
