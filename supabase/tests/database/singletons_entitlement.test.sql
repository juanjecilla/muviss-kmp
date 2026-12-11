-- pgTAP tests for #799 (ADR 0019, ADR 0036): the Display Preferences group and the Muted Genres tables are entitled
-- like every other synced table.
--   supabase/migrations/20261202000000_singletons_require_entitlement.sql
--
-- Needs the claim the custom access token hook stamps (20261126000000_entitlement.sql), so it runs on a branch that
-- carries develop's sync-entitlement migrations.
--
-- Run with `supabase test db` against the local stack (`supabase start`). One transaction, rolled back.
begin;

select plan(14);

-- Users:
--   a  entitled (sync_until in the future)
--   b  lapsed: its token has no sync_until claim, as a token minted after lapsing has none
insert into auth.users (id, aud, role, email)
values
  ('00000000-0000-0000-0000-00000000000a', 'authenticated', 'authenticated', 'a@example.test'),
  ('00000000-0000-0000-0000-00000000000b', 'authenticated', 'authenticated', 'b@example.test');

-- Rows written as postgres, which bypasses RLS, so the tests below only ask what each user can see and do.
insert into public.display_preferences (user_id, theme, language, region, animations_enabled, triage_deck_animations,
  tick_animations, triage_control_scheme, triage_snooze_period, triage_snooze_placement, muted_genres_in_search,
  updated_at_epoch_ms, server_seq)
values
  ('00000000-0000-0000-0000-00000000000a', 'SYSTEM', 'en', 'US', true, true, true, 'BUTTONS', 'WEEK', 'CARD', true, 1000, 1),
  ('00000000-0000-0000-0000-00000000000b', 'SYSTEM', 'en', 'US', true, true, true, 'BUTTONS', 'WEEK', 'CARD', true, 1000, 2);

insert into public.muted_genre_choice (user_id, defaults_at_choice, updated_at_epoch_ms, server_seq)
values
  ('00000000-0000-0000-0000-00000000000a', 'tv:10767:Talk', 1000, 3),
  ('00000000-0000-0000-0000-00000000000b', 'tv:10767:Talk', 1000, 4);

insert into public.muted_genre (user_id, media_type, genre_id, name, deleted, updated_at_epoch_ms, server_seq)
values
  ('00000000-0000-0000-0000-00000000000a', 'movie', 27, 'Horror', false, 1000, 5),
  ('00000000-0000-0000-0000-00000000000b', 'movie', 27, 'Horror', false, 1000, 6);

-- --------------------------------------------------------------- structure ---

select policies_are('public', 'display_preferences', array['own rows while entitled'], 'display_preferences has only the entitled policy');
select policies_are('public', 'muted_genre_choice', array['own rows while entitled'], 'muted_genre_choice has only the entitled policy');
select policies_are('public', 'muted_genre', array['own rows while entitled'], 'muted_genre has only the entitled policy');
select ok(
  not has_table_privilege('anon', 'public.display_preferences', 'select')
    and not has_table_privilege('anon', 'public.muted_genre', 'select')
    and not has_table_privilege('anon', 'public.muted_genre_choice', 'select'),
  'anon holds no privilege on the three tables'
);

-- ------------------------------------------------------- entitled reads ---

select set_config('request.jwt.claims', '{"sub":"00000000-0000-0000-0000-00000000000a","role":"authenticated","sync_until":"9999-12-31T23:59:59Z"}', true);
set local role authenticated;
select is((select count(*)::int from public.display_preferences), 1, 'an entitled account reads its display preferences');
select is((select count(*)::int from public.muted_genre), 1, 'and its muted genres');
select is((select count(*)::int from public.muted_genre_choice), 1, 'and its marker');
reset role;

-- ----------------------------------------------------- lapsed reads nothing ---

select set_config('request.jwt.claims', '{"sub":"00000000-0000-0000-0000-00000000000b","role":"authenticated"}', true);
set local role authenticated;
select is((select count(*)::int from public.display_preferences), 0, 'a lapsed account reads no display preferences');
select is((select count(*)::int from public.muted_genre), 0, 'and no muted genres');
select is((select count(*)::int from public.muted_genre_choice), 0, 'and no marker');

-- ---------------------------------------------------- lapsed writes nothing ---

select throws_ok(
  $$insert into public.muted_genre (user_id, media_type, genre_id, name, deleted, updated_at_epoch_ms, server_seq)
    values ('00000000-0000-0000-0000-00000000000b', 'tv', 10763, 'News', false, 2000, 7)$$,
  '42501', null, 'a lapsed account cannot mute a genre'
);
select lives_ok(
  $$update public.display_preferences set theme = 'DARK' where user_id = '00000000-0000-0000-0000-00000000000b'$$,
  'a lapsed account''s update of its display preferences is not an error, it simply matches no row'
);
reset role;

select is((select theme from public.display_preferences where user_id = '00000000-0000-0000-0000-00000000000b'), 'SYSTEM', 'the lapsed row is kept, and the update above left it untouched');
select is((select count(*)::int from public.muted_genre where user_id = '00000000-0000-0000-0000-00000000000b'), 1, 'and so are its muted genres');

select * from finish();
rollback;
