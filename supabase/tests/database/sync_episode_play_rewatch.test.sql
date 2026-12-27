-- pgTAP tests for supabase/migrations/20261222000000_episode_play_rewatch.sql (#1680).
--
-- Run with `supabase test db` against the local stack. `FakeSupabaseServer` in :core:testing models `discard_stale_episode_play_write()`
-- by hand: a failure here means the SQL or that model is wrong. Keep the two in step.
begin;

select plan(11);

insert into auth.users (id, aud, role, email)
values ('00000000-0000-0000-0000-00000000000a', 'authenticated', 'authenticated', 'alice@example.test');

select col_not_null('public', 'episode_play', 'rewatch', 'rewatch is not null');

select set_config('request.jwt.claim.sub', '00000000-0000-0000-0000-00000000000a', true);
select set_config('request.jwt.claims', '{"sub":"00000000-0000-0000-0000-00000000000a","role":"authenticated","sync_until":"9999-12-31T23:59:59Z"}', true);
set local role authenticated;

-- A build that predates the column sends no key.
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms) values ('e1@1000', 'e1', 'm1', 1000, 1000);
select is((select rewatch from public.episode_play where id = 'e1@1000'), false, 'a row written without the key is not marked');

update public.episode_play set rewatch = true where id = 'e1@1000';
select is((select rewatch from public.episode_play where id = 'e1@1000'), true, 'a write can set the mark');

update public.episode_play set rewatch = false where id = 'e1@1000';
select is((select rewatch from public.episode_play where id = 'e1@1000'), true, 'a write with the same stamp does not clear it');

update public.episode_play set rewatch = false, deleted = true, updated_at_epoch_ms = 2000 where id = 'e1@1000';
select is((select rewatch from public.episode_play where id = 'e1@1000'), true, 'nor does a newer one');
select is((select deleted from public.episode_play where id = 'e1@1000'), true, 'and the rest of that write lands');

-- A stale write that carries the mark: the stored row keeps its stamp and fields, takes the mark and a new server_seq.
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms) values ('e2@1000', 'e2', 'm1', 1000, 5000);
create temp table seq_before on commit drop as select server_seq from public.episode_play where id = 'e2@1000';
update public.episode_play set rewatch = true, deleted = true, updated_at_epoch_ms = 4000 where id = 'e2@1000';
select is((select rewatch from public.episode_play where id = 'e2@1000'), true, 'a stale write still sets the mark');
select is((select deleted from public.episode_play where id = 'e2@1000'), false, 'but the rest of it is discarded');
select is((select updated_at_epoch_ms from public.episode_play where id = 'e2@1000'), 5000::bigint, 'and the stored stamp stays');
select ok((select server_seq from public.episode_play where id = 'e2@1000') > (select server_seq from seq_before), 'and the row is pulled again');

-- A stale write with nothing new is discarded as on every other table: no new server_seq.
truncate seq_before;
insert into seq_before select server_seq from public.episode_play where id = 'e2@1000';
update public.episode_play set rewatch = true, updated_at_epoch_ms = 4000 where id = 'e2@1000';
select is((select server_seq from public.episode_play where id = 'e2@1000'), (select server_seq from seq_before), 'a stale write that adds nothing is not pulled again');

select * from finish();
rollback;
