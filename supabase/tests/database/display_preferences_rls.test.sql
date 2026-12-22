-- pgTAP: the Display Preferences group (ADR 0036, #643). Run with `supabase test db`, which CI runs on
-- any supabase/ change against the migrations from empty. Everything runs inside one transaction that is
-- rolled back, as sync_rls.test.sql does.
begin;

select plan(20);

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

select is(
  (select user_id from public.display_preferences),
  '00000000-0000-0000-0000-0000000000a2'::uuid,
  'the group is stored under the authenticated account, without the client sending user_id'
);

select ok(
  (select server_seq is not null from public.display_preferences),
  'the insert is given a server_seq, so the pull can page to it'
);

-- The Discover category switches (#1134): that insert named none of them, as a build from before them does.
select ok(
  (select discover_seasonal and discover_editorial and discover_spotlight and discover_charts
      and discover_for_you and discover_genres and discover_popular from public.display_preferences),
  'a group sent without the Discover switches has every category on'
);
select pg_temp.act_as('00000000-0000-0000-0000-0000000000a2');
set local role authenticated;
update public.display_preferences set discover_for_you = false, updated_at_epoch_ms = 1100;
-- What PostgREST runs for a push whose body has no switch in it.
insert into public.display_preferences (theme, language, region, animations_enabled, triage_deck_animations,
  tick_animations, triage_control_scheme, triage_snooze_period, triage_snooze_placement, muted_genres_in_search,
  updated_at_epoch_ms)
values ('DARK', 'fr', 'FR', true, true, true, 'FOUR_WAY', 'ONE_WEEK', 'MIXED_IN', true, 1200)
on conflict (user_id) do update set muted_genres_in_search = excluded.muted_genres_in_search,
  updated_at_epoch_ms = excluded.updated_at_epoch_ms;
reset role;
select ok(
  (select muted_genres_in_search from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2'),
  'an older build''s newer group applies'
);
select ok(
  (select not discover_for_you from public.display_preferences where user_id = '00000000-0000-0000-0000-0000000000a2'),
  'and leaves a category that is off as it was'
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

select * from finish();
rollback;
