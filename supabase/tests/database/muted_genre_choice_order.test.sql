-- pgTAP: the order the Muted Genres marker is merged by (ADR 0036, #813, #1489). The order is written three times: in
-- `MutedGenreChoiceOrder` (:core:sync), in `FakeSupabaseServer` (:core:testing) and in `discard_later_choice()`. The
-- pairs below are the one list all three are checked against: this file runs them through the trigger, and
-- `MutedGenreChoiceOrderTest` (:core:sync) reads them from this file and runs them through the other two.
--
-- Keep one pair per line between the two markers, in this shape, with no quote inside a value.
begin;

create temporary table choice_order (name text, winner_at bigint, winner text, loser_at bigint, loser text) on commit drop;

insert into choice_order (name, winner_at, winner, loser_at, loser) values
-- pairs:begin
  ('an earlier stamp wins', 1000, 'tv:10767:Talk', 2000, 'tv:10763:News'),
  ('a legacy stamp of 0 beats a dated choice', 0, 'tv:10767:Talk', 1000, 'tv:10763:News'),
  ('equal stamps break on the snapshot', 1000, 'tv:10763:News', 1000, 'tv:10767:Talk'),
  ('two legacy conversions break on the snapshot', 0, 'tv:10763:News', 0, 'tv:10767:Talk'),
  ('a prefix sorts before the longer snapshot', 0, 'tv:10763:News', 0, 'tv:10763:News;tv:10767:Talk'),
  ('an empty snapshot sorts first', 0, '', 0, 'tv:10763:News'),
  ('upper case sorts before lower case', 0, 'tv:1:Zoo', 0, 'tv:1:abc'),
  ('an accent sorts after plain letters', 0, 'tv:1:z', 0, 'tv:1:é'),
  ('bytes are compared and not UTF-16 units', 0, 'tv:1:～', 0, 'tv:1:😀'),
  ('identical markers are the same choice', 1000, 'tv:10763:News', 1000, 'tv:10763:News')
-- pairs:end
;

select plan((select 2 * count(*)::int from choice_order));

insert into auth.users (id, aud, role, email)
values ('00000000-0000-0000-0000-0000000000c9', 'authenticated', 'authenticated', 'c9@example.test');

-- The account's marker after `first` is stored and `second` is pushed onto it, as "stamp|defaults". Written as
-- postgres: the trigger is the subject here, and the policies are covered in muted_genres_rls.test.sql.
create function pg_temp.settle(first_at bigint, first_defaults text, second_at bigint, second_defaults text) returns text
language plpgsql as $$
declare
  account constant uuid := '00000000-0000-0000-0000-0000000000c9';
begin
  delete from public.muted_genre_choice where user_id = account;
  insert into public.muted_genre_choice (user_id, defaults_at_choice, updated_at_epoch_ms)
  values (account, first_defaults, first_at);
  insert into public.muted_genre_choice (user_id, defaults_at_choice, updated_at_epoch_ms)
  values (account, second_defaults, second_at)
  on conflict (user_id) do update
    set defaults_at_choice = excluded.defaults_at_choice, updated_at_epoch_ms = excluded.updated_at_epoch_ms;
  return (select updated_at_epoch_ms || '|' || defaults_at_choice from public.muted_genre_choice where user_id = account);
end $$;

select is(pg_temp.settle(winner_at, winner, loser_at, loser), winner_at || '|' || winner, name || ', stored first')
  from choice_order;
select is(pg_temp.settle(loser_at, loser, winner_at, winner), winner_at || '|' || winner, name || ', pushed second')
  from choice_order;

select * from finish();
rollback;
