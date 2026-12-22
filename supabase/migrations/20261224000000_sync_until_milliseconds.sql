-- #1232: `sync_until` keeps the milliseconds of `entitlement.expires_at`.
--
-- The hook wrote whole seconds, so the claim could end up to 999 ms before the
-- grant it stands for, and the policies that compare against it refused a
-- request the grant still covered. Only the format changes; the rest of the
-- function is 20261126000000's. `create or replace` keeps its grants, and a
-- token already handed out keeps the claim it has, which the policies' cast
-- reads in either form.
create or replace function public.custom_access_token_hook(event jsonb)
returns jsonb
language plpgsql
stable
set search_path = ''
as $$
declare
  claims jsonb := coalesce(event->'claims', '{}'::jsonb) - 'sync_until';
  grant_active boolean;
  grant_ends timestamptz;
begin
  select e.active, e.expires_at
    into grant_active, grant_ends
    from public.entitlement e
   where e.user_id = (event->>'user_id')::uuid;

  if grant_active and (grant_ends is null or grant_ends > pg_catalog.now()) then
    claims := pg_catalog.jsonb_set(
      claims,
      '{sync_until}',
      pg_catalog.to_jsonb(
        pg_catalog.to_char(
          coalesce(grant_ends, '9999-12-31 23:59:59+00'::timestamptz) at time zone 'UTC',
          'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'
        )
      )
    );
  end if;

  return pg_catalog.jsonb_set(event, '{claims}', claims);
end;
$$;
