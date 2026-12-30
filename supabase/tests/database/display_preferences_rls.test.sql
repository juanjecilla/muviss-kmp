-- pgTAP: the Display Preferences group (ADR 0036, #643). Run with `supabase test db`, which CI runs on
-- any supabase/ change against the migrations from empty. Everything runs inside one transaction that is
-- rolled back, as sync_rls.test.sql does.
begin;

select plan(25);

select has_trigger('public', 'display_preferences', 'display_preferences_lww', 'display_preferences has the LWW / server_seq trigger');

-- Two accounts. A owns a group; B is a second account that must see none of it.
insert into auth.users (id, aud, role, email)
values
  ('00000000-0000-0000-0000-0000000000a2', 'authenticated', 'authenticated', 'a2@example.test'),
  ('00000000-0000-0000-0000-0000000000b2', 'authenticated', 'authenticated', 'b2@example.test');

create function pg_temp.act_as(uid text) returns void language plpgsql as $$
begin
  perform set_config('request.jwt.claim.sub', uid, true);
  perform set_config('request.jwt.claims',
    json_build_object('sub', uid, 'role', 'authenticated', 'sync_until', '2999-01-01T00:00:00Z')::text, true);
end $$;

-- A writes its group. user_id comes from auth.uid() by default, as the client's requests rely on.
select pg_temp.act_as('00000000-0000-0000-0000-0000000000a2');
set local role authenticated;
insert into public.display_preferences (theme, language, region, animations_enabled, triage_deck_animations,
  tick_animations, triage_control_scheme, triage_snooze_period, triage_snooze_placement, muted_genres_in_search,
  updated_at_epoch_ms)
values ('DARK', 'fr', 'FR', true, true, true, 'FOUR_WAY', 'ONE_WEEK', 'MIXED_IN', false, 1000);
reset role;

-- Read as postgres, which sees every account's rows, and this suite also runs on a database that has some
-- (supabase-dev.yml): a read out here names the account it means (#1698).
select is(
  (select count(*)::int from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2'),
  1,
  'the group is stored under the authenticated account, without the client sending user_id'
);

select ok(
  (select server_seq is not null from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2'),
  'the insert is given a server_seq, so the pull can page to it'
);

-- B reads nothing of A's, and cannot write under A's id.
select pg_temp.act_as('00000000-0000-0000-0000-0000000000b2');
set local role authenticated;
select is((select count(*)::int from public.display_preferences), 0, 'B reads no group but its own');
select throws_ok(
  $$insert into public.display_preferences (user_id, theme, language, region, animations_enabled, triage_deck_animations,
      tick_animations, triage_control_scheme, triage_snooze_period, triage_snooze_placement, muted_genres_in_search,
      updated_at_epoch_ms)
    values ('00000000-0000-0000-0000-0000000000a2', 'LIGHT', '', 'US', true, true, true, 'FOUR_WAY', 'ONE_WEEK',
      'MIXED_IN', false, 2000)$$,
  '42501', null,
  'B cannot write a group posing as A'
);
update public.display_preferences set theme = 'LIGHT', updated_at_epoch_ms = 2000
 where user_id = '00000000-0000-0000-0000-0000000000a2';
reset role;

select is(
  (select theme from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2'),
  'DARK',
  'B cannot edit A''s group (its update matched nothing)'
);

-- The sequence each write is compared with: saved before the stale write, so its two outcomes can be told apart.
create temp table seq_before as
  select server_seq from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2';
-- Read as `authenticated` by the compare-and-set below; a temp table belongs to the role that made it.
grant select on seq_before to authenticated;

-- A stale write from A's own other device is discarded and keeps the old row and its server_seq.
select pg_temp.act_as('00000000-0000-0000-0000-0000000000a2');
set local role authenticated;
update public.display_preferences set theme = 'LIGHT', updated_at_epoch_ms = 500;
reset role;

select is(
  (select theme from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2'),
  'DARK',
  'an older write is discarded: the stored group keeps its newer stamp''s values'
);
select is(
  (select server_seq from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2'),
  (select server_seq from seq_before),
  'a discarded write keeps the server_seq, so no device pulls it as a change'
);

-- A newer write applies, and moves the sequence.
select pg_temp.act_as('00000000-0000-0000-0000-0000000000a2');
set local role authenticated;
update public.display_preferences set theme = 'LIGHT', updated_at_epoch_ms = 3000;
reset role;

select is(
  (select theme from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2'),
  'LIGHT',
  'a newer write applies'
);
select ok(
  (select server_seq from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2')
    > (select server_seq from seq_before),
  'an accepted write moves the server_seq forward, so a device with a cursor pulls it'
);

-- The client's compare-and-set (#801): an update filtered on the server_seq the device read matches nothing once
-- another write has moved it, and writes nothing.
select pg_temp.act_as('00000000-0000-0000-0000-0000000000a2');
set local role authenticated;
with stale as (
  update public.display_preferences set region = 'ES', updated_at_epoch_ms = 9000
   where server_seq = (select server_seq from seq_before)
  returning 1
)
select is((select count(*)::int from stale), 0, 'an update keyed on a server_seq that has moved matches no row');
reset role;
select is(
  (select region from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2'),
  'FR',
  'the missed compare-and-set leaves the stored group as it was'
);
select pg_temp.act_as('00000000-0000-0000-0000-0000000000a2');
set local role authenticated;
with current_seq as (select server_seq from public.display_preferences),
  hit as (
    update public.display_preferences set region = 'ES', updated_at_epoch_ms = 9000
     where server_seq = (select server_seq from current_seq)
    returning 1
  )
select is((select count(*)::int from hit), 1, 'an update keyed on the current server_seq applies');
reset role;

-- The group is never removed while the account exists (ADR 0036): an entitled owner cannot delete it.
select pg_temp.act_as('00000000-0000-0000-0000-0000000000a2');
set local role authenticated;
select throws_ok(
  $$delete from public.display_preferences$$,
  '42501', null,
  'an entitled owner cannot delete its group: a hard delete leaves no tombstone for other devices'
);
reset role;

select is(
  (select count(*)::int from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2'),
  1,
  'the refused delete keeps the group'
);

-- The paid gate (#799, ADR 0019): the same account with no `sync_until` claim, as a lapsed account's token has none.
select policies_are('public', 'display_preferences', array['own rows while entitled'],
  'the entitled policy is the only one');
select set_config('request.jwt.claims',
  '{"sub":"00000000-0000-0000-0000-0000000000a2","role":"authenticated"}', true);
set local role authenticated;
select is((select count(*)::int from public.display_preferences), 0, 'a lapsed account reads no group, not even its own');
update public.display_preferences set theme = 'SYSTEM', updated_at_epoch_ms = 4000;
reset role;
select is(
  (select theme from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2'),
  'LIGHT',
  'a lapsed account cannot edit its group, and the stored row is kept'
);
select set_config('request.jwt.claims',
  '{"sub":"00000000-0000-0000-0000-0000000000b2","role":"authenticated"}', true);
set local role authenticated;
select throws_ok(
  $$insert into public.display_preferences (theme, language, region, animations_enabled, triage_deck_animations,
      tick_animations, triage_control_scheme, triage_snooze_period, triage_snooze_placement, muted_genres_in_search,
      updated_at_epoch_ms)
    values ('LIGHT', '', 'US', true, true, true, 'FOUR_WAY', 'ONE_WEEK', 'MIXED_IN', false, 1000)$$,
  '42501', null,
  'an unentitled account cannot write a group of its own'
);
reset role;

-- Anonymous: no session, so no read and no write.
select set_config('request.jwt.claim.sub', '', true);
select set_config('request.jwt.claims', '{"role":"anon"}', true);
set local role anon;
select throws_ok($$select count(*) from public.display_preferences$$, '42501', null, 'anon reads no group');
select throws_ok(
  $$insert into public.display_preferences (user_id, theme, language, region, animations_enabled, triage_deck_animations,
      tick_animations, triage_control_scheme, triage_snooze_period, triage_snooze_placement, muted_genres_in_search,
      updated_at_epoch_ms)
    values ('00000000-0000-0000-0000-0000000000b2', 'LIGHT', '', 'US', true, true, true, 'FOUR_WAY', 'ONE_WEEK',
      'MIXED_IN', false, 1000)$$,
  '42501', null,
  'anon cannot write a group'
);
reset role;

-- The pull pages by server_seq within the account, the index the client's query needs.
select ok(
  exists (
    select 1 from pg_indexes
     where schemaname = 'public' and tablename = 'display_preferences' and indexdef like '%(user_id, server_seq)%'
  ),
  'the (user_id, server_seq) paging index exists'
);

select ok(
  (select relrowsecurity from pg_class where oid = 'public.display_preferences'::regclass),
  'row level security is on'
);

select is(
  (select count(*)::int from public.display_preferences where user_id is null),
  0,
  'every group is owned by an account'
);

-- Erasing the account is what removes the group: the foreign key's cascade, not a sync grant.
delete from auth.users where id = '00000000-0000-0000-0000-0000000000a2';
select is(
  (select count(*)::int from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2'),
  0,
  'deleting the account removes its group through the cascade'
);

select * from finish();
rollback;
