-- pgTAP tests for supabase/migrations/20261222000000_episode_play_rewatch.sql (#1680).
--
-- Run with `supabase test db` against the local stack. `FakeSupabaseServer` in :core:testing models the keep trigger by
-- hand: a failure here means the SQL or that model is wrong. Keep the two in step.
begin;

select plan(6);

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

select * from finish();
rollback;
