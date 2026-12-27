-- pgTAP tests for supabase/migrations/20261222000000_episode_play_rewatch.sql (#1680, #1709).
--
-- Run with `supabase test db` against the local stack. `FakeSupabaseServer` in :core:testing models `discard_stale_episode_play_write()`
-- by hand: a failure here means the SQL or that model is wrong. Keep the two in step.
begin;

select plan(53);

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


-- #1709: the merge never deletes a marked viewing, and never overrides the person.
select col_not_null('public', 'episode_play', 'merged', 'merged is not null');

insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, rewatch) values ('e3@1000', 'e3', 'm1', 1000, 1000, true);
update public.episode_play set deleted = true, merged = true, updated_at_epoch_ms = 2000 where id = 'e3@1000';
select is((select deleted from public.episode_play where id = 'e3@1000'), false, 'a merge tombstone on a marked viewing leaves it live');
select is((select merged from public.episode_play where id = 'e3@1000'), false, 'and not provisional');

-- Rebuilt unmarked elsewhere and merged away there; then the marked write arrives, older.
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted, merged) values ('e4@1000', 'e4', 'm1', 1000, 5000, true, true);
update public.episode_play set rewatch = true, deleted = false, merged = false, updated_at_epoch_ms = 1000 where id = 'e4@1000';
select is((select deleted from public.episode_play where id = 'e4@1000'), false, 'a stale marked write brings back a viewing the merge removed');
select is((select rewatch from public.episode_play where id = 'e4@1000'), true, 'with its mark');

insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted, merged) values ('e5@1000', 'e5', 'm1', 1000, 5000, true, true);
update public.episode_play set rewatch = true, deleted = true, merged = false, updated_at_epoch_ms = 1000 where id = 'e5@1000';
select is((select deleted from public.episode_play where id = 'e5@1000'), true, 'a stale marked removal by the person stays a removal');
select is((select merged from public.episode_play where id = 'e5@1000'), false, 'a final one');

insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted) values ('e6@1000', 'e6', 'm1', 1000, 2000, true);
truncate seq_before;
insert into seq_before select server_seq from public.episode_play where id = 'e6@1000';
update public.episode_play set deleted = false, merged = true, updated_at_epoch_ms = 3000 where id = 'e6@1000';
select is((select deleted from public.episode_play where id = 'e6@1000'), true, 'the merge cannot bring back a viewing the person removed');
select is((select updated_at_epoch_ms from public.episode_play where id = 'e6@1000'), 2000::bigint, 'the removal keeps its stamp');
select ok((select server_seq from public.episode_play where id = 'e6@1000') > (select server_seq from seq_before), 'and is pulled again by the device that tried');
update public.episode_play set deleted = true, merged = true, updated_at_epoch_ms = 4000 where id = 'e6@1000';
select is((select merged from public.episode_play where id = 'e6@1000'), false, 'nor make the removal provisional');

-- The person's removal stands over the merge's state even with an older stamp.
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, merged) values ('e7@1000', 'e7', 'm1', 1000, 5000, true);
truncate seq_before;
insert into seq_before select server_seq from public.episode_play where id = 'e7@1000';
update public.episode_play set deleted = true, merged = false, updated_at_epoch_ms = 4000 where id = 'e7@1000';
select is((select deleted from public.episode_play where id = 'e7@1000'), true, 'a stale removal by the person deletes a viewing the merge brought back');
select is((select merged from public.episode_play where id = 'e7@1000'), false, 'for good');
select ok((select server_seq from public.episode_play where id = 'e7@1000') > (select server_seq from seq_before), 'and is pulled');

insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted, merged) values ('e8@1000', 'e8', 'm1', 1000, 5000, true, true);
truncate seq_before;
insert into seq_before select server_seq from public.episode_play where id = 'e8@1000';
update public.episode_play set deleted = true, merged = false, updated_at_epoch_ms = 4000 where id = 'e8@1000';
select is((select deleted from public.episode_play where id = 'e8@1000'), true, 'a stale removal by the person onto a merge tombstone');
select is((select merged from public.episode_play where id = 'e8@1000'), false, 'makes it final');
select ok((select server_seq from public.episode_play where id = 'e8@1000') > (select server_seq from seq_before), 'and is pulled');

-- An upsert is INSERT ... ON CONFLICT DO UPDATE: the BEFORE INSERT run must not strip the merge's provenance from the
-- row the conflict update then sees (#1709, round 2). A marked merge tombstone over a removal by the person, both ways.
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted) values ('e9@1000', 'e9', 'm1', 1000, 2000, true);
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted, merged, rewatch)
values ('e9@1000', 'e9', 'm1', 1000, 5000, true, true, true)
on conflict (user_id, id) do update set updated_at_epoch_ms = excluded.updated_at_epoch_ms, deleted = excluded.deleted, merged = excluded.merged, rewatch = excluded.rewatch;
select is((select deleted from public.episode_play where id = 'e9@1000'), true, 'an upserted merge write keeps the person''s removal');
select is((select merged from public.episode_play where id = 'e9@1000'), false, 'and it stays the person''s, not the merge''s');

insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted) values ('e10@1000', 'e10', 'm1', 1000, 2000, true);
update public.episode_play set updated_at_epoch_ms = 5000, deleted = true, merged = true, rewatch = true where id = 'e10@1000';
select is((select deleted from public.episode_play where id = 'e10@1000'), true, 'as a direct update does');
select is((select merged from public.episode_play where id = 'e10@1000'), false, 'leaving it the person''s too');

-- The removal's time (#1709, round 4): a stale removal by the person over a merge write keeps the stored stamp and
-- takes the removal's own time.
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, merged) values ('e11@1000', 'e11', 'm1', 1000, 5000, true);
update public.episode_play set deleted = true, merged = false, updated_at_epoch_ms = 4000 where id = 'e11@1000';
select is((select updated_at_epoch_ms from public.episode_play where id = 'e11@1000'), 5000::bigint, 'a stale removal keeps the stored stamp');
select is((select removed_at_epoch_ms from public.episode_play where id = 'e11@1000'), 4000::bigint, 'and records when the person removed it');

-- An inferred removal: the person's against an unmarked merge write, the merge's against a marked one.
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted, merged, removed_at_epoch_ms)
values ('e12@1000', 'e12', 'm1', 1000, 5000, true, true, 3000);
update public.episode_play set deleted = false, merged = true, updated_at_epoch_ms = 6000 where id = 'e12@1000';
select is((select deleted from public.episode_play where id = 'e12@1000'), true, 'an unmarked merge revival leaves an inferred removal');
select is((select removed_at_epoch_ms from public.episode_play where id = 'e12@1000'), 3000::bigint, 'with its removal time');
update public.episode_play set deleted = false, merged = false, rewatch = true, updated_at_epoch_ms = 2000 where id = 'e12@1000';
select is((select deleted from public.episode_play where id = 'e12@1000'), false, 'a stale marked write brings it back');
select is((select rewatch from public.episode_play where id = 'e12@1000'), true, 'marked');
select is((select removed_at_epoch_ms from public.episode_play where id = 'e12@1000'), null::bigint, 'and live, with no removal time');

insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted, merged, removed_at_epoch_ms)
values ('e13@1000', 'e13', 'm1', 1000, 5000, true, true, 3000);
update public.episode_play set deleted = false, merged = true, rewatch = true, updated_at_epoch_ms = 6000 where id = 'e13@1000';
select is((select deleted from public.episode_play where id = 'e13@1000'), false, 'so does a newer marked merge revival');
select is((select removed_at_epoch_ms from public.episode_play where id = 'e13@1000'), null::bigint, 'clearing the removal time');

-- A stale inferred removal over a merge revival stays an inferred removal, with its removal time.
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, merged) values ('e14@1000', 'e14', 'm1', 1000, 5000, true);
update public.episode_play set deleted = true, merged = true, removed_at_epoch_ms = 3000, updated_at_epoch_ms = 4000 where id = 'e14@1000';
select is((select deleted from public.episode_play where id = 'e14@1000'), true, 'a stale inferred removal outranks a merge revival');
select is((select merged from public.episode_play where id = 'e14@1000'), true, 'and stays inferred');
select is((select removed_at_epoch_ms from public.episode_play where id = 'e14@1000'), 3000::bigint, 'with its removal time');

-- The removal's time is clamped apart from the stamp (#1709, round 6): a device six minutes ahead keeps its cutoff.
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted, removed_at_epoch_ms)
values ('e15@x', 'e15', 'm1', (extract(epoch from now()) * 1000)::bigint + 300000, (extract(epoch from now()) * 1000)::bigint + 360000, true,
        (extract(epoch from now()) * 1000)::bigint + 360000);
select ok((select updated_at_epoch_ms < removed_at_epoch_ms from public.episode_play where id = 'e15@x'), 'a removal from a clock ahead has its stamp clamped');
select is((select removed_at_epoch_ms - watched_at_epoch_ms from public.episode_play where id = 'e15@x'), 60000::bigint, 'and keeps its removal time');

-- Bounded all the same: by the merge window past the viewing, or by the ceiling, whichever is later.
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted, removed_at_epoch_ms)
values ('e16@x', 'e16', 'm1', (extract(epoch from now()) * 1000)::bigint + 86400000, (extract(epoch from now()) * 1000)::bigint + 172800000, true,
        (extract(epoch from now()) * 1000)::bigint + 172800000);
select is((select removed_at_epoch_ms - watched_at_epoch_ms from public.episode_play where id = 'e16@x'), 300000::bigint, 'a far-future removal time stops at the merge window past the viewing');
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted, removed_at_epoch_ms)
values ('e17@1000', 'e17', 'm1', 1000, 2000, true, (extract(epoch from now()) * 1000)::bigint + 86400000);
select ok((select removed_at_epoch_ms <= (extract(epoch from pg_catalog.clock_timestamp()) * 1000)::bigint + 60000 from public.episode_play where id = 'e17@1000'),
          'or at the ceiling, for an older viewing');

-- A clear by the person over an inferred removal takes the person's time and makes it theirs.
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted, merged, removed_at_epoch_ms)
values ('e18@1000', 'e18', 'm1', 1000, 5000, true, true, 3000);
update public.episode_play set deleted = true, merged = false, removed_at_epoch_ms = 8000, updated_at_epoch_ms = 8000 where id = 'e18@1000';
select is((select merged from public.episode_play where id = 'e18@1000'), false, 'a clear over an inferred removal is the person''s');
select is((select removed_at_epoch_ms from public.episode_play where id = 'e18@1000'), 8000::bigint, 'at the time of the clear');

-- A removal by the person with no removal time (#1709, round 8) takes its stamp as that time before the clamp lowers
-- the stamp; a merge tombstone keeps none.
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted)
values ('e19@x', 'e19', 'm1', (extract(epoch from now()) * 1000)::bigint + 300000, (extract(epoch from now()) * 1000)::bigint + 360000, true);
select ok((select updated_at_epoch_ms < removed_at_epoch_ms from public.episode_play where id = 'e19@x'), 'a removal with no removal time has its stamp clamped');
select is((select removed_at_epoch_ms - watched_at_epoch_ms from public.episode_play where id = 'e19@x'), 60000::bigint, 'and keeps the unclamped stamp as its removal time');
insert into public.episode_play (id, episode_id, media_id, watched_at_epoch_ms, updated_at_epoch_ms, deleted, merged)
values ('e20@1000', 'e20', 'm1', 1000, 2000, true, true);
select is((select removed_at_epoch_ms from public.episode_play where id = 'e20@1000'), null::bigint, 'a merge tombstone takes no removal time');

select * from finish();
rollback;
