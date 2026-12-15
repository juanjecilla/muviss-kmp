-- pgTAP tests for supabase/migrations/20261205000000_collection_genre_ids.sql (#565).
--
-- Run with `supabase test db` against the local stack (`supabase start`). Like the other suites, the assertions mirror
-- `FakeSupabaseServer` in :core:testing, which models the keep trigger by hand: a failure here means the SQL or that
-- model is wrong. Fix whichever it is and keep the two in step.
--
-- Everything runs inside one transaction that is rolled back.
begin;

select plan(8);

insert into auth.users (id, aud, role, email)
values ('00000000-0000-0000-0000-00000000000a', 'authenticated', 'authenticated', 'alice@example.test');

select col_not_null('public', 'collection_entry', 'genre_ids', 'genre_ids is not null');
select col_has_default('public', 'collection_entry', 'genre_ids', 'genre_ids has a default, so an old client that omits it still writes');

select set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-00000000000a', true);
select set_config('request.jwt.claims', '{"sub":"00000000-0000-0000-0000-00000000000a","role":"authenticated","sync_until":"9999-12-31T23:59:59Z"}', true);
set local role authenticated;

-- An old client: no genre_ids key at all. The default applies.
insert into public.collection_entry (media_id, media_type, title, production_status, added_at_epoch_ms, updated_at_epoch_ms)
values ('m1', 'MOVIE', 'old client', 'RELEASED', 1, 1000);

select is((select genre_ids from public.collection_entry where media_id = 'm1'), '', 'a row written without the key stores the empty default');

-- A device that knows the ids writes them.
insert into public.collection_entry (media_id, media_type, title, production_status, added_at_epoch_ms, updated_at_epoch_ms, genre_ids)
values ('m2', 'MOVIE', 'with ids', 'RELEASED', 1, 1000, '18,35');

select is((select genre_ids from public.collection_entry where media_id = 'm2'), '18,35', 'a row written with ids stores them');

-- A device that has not learned the ids yet pushes a newer edit with an empty value: the stored ids survive.
update public.collection_entry set title = 'with ids, edited', updated_at_epoch_ms = 2000, genre_ids = ''
where media_id = 'm2';

select is((select genre_ids from public.collection_entry where media_id = 'm2'), '18,35', 'an empty write does not erase stored ids');
select is((select title from public.collection_entry where media_id = 'm2'), 'with ids, edited', 'and the rest of that write still lands');

-- A device that knows different ids replaces them.
update public.collection_entry set updated_at_epoch_ms = 3000, genre_ids = '18,10765'
where media_id = 'm2';

select is((select genre_ids from public.collection_entry where media_id = 'm2'), '18,10765', 'a non-empty write replaces stored ids');

-- An empty row stays empty on an empty write (no spurious change).
update public.collection_entry set updated_at_epoch_ms = 4000, genre_ids = ''
where media_id = 'm1';

select is((select genre_ids from public.collection_entry where media_id = 'm1'), '', 'an empty write to an empty row leaves it empty');

select * from finish();
rollback;
