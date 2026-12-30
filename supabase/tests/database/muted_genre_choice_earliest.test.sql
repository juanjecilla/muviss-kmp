-- pgTAP: the Muted Genres marker keeps the earliest choice (ADR 0036, #813). Run with `supabase test db`, which CI
-- runs on any supabase/ change against the migrations from empty. One transaction, rolled back, as the other
-- sync tests do.
begin;

select plan(13);

select has_trigger('public', 'muted_genre_choice', 'muted_genre_choice_lww', 'the marker has the earliest-choice trigger');

insert into auth.users (id, aud, role, email)
values ('00000000-0000-0000-0000-0000000000c8', 'authenticated', 'authenticated', 'c8@example.test');

create function pg_temp.act_as(uid text) returns void language plpgsql as $$
begin
  perform set_config('request.jwt.claim.sub', uid, true);
  perform set_config('request.jwt.claims',
    json_build_object('sub', uid, 'role', 'authenticated', 'sync_until', '2999-01-01T00:00:00Z')::text, true);
end $$;

-- One push of the account's marker, as the client's upsert sends it (merge-duplicates is ON CONFLICT DO UPDATE).
create function pg_temp.push_choice(d text, at bigint) returns void language sql as $$
  insert into public.muted_genre_choice (defaults_at_choice, updated_at_epoch_ms) values (d, at)
  on conflict (user_id) do update
    set defaults_at_choice = excluded.defaults_at_choice, updated_at_epoch_ms = excluded.updated_at_epoch_ms;
$$;

-- The stored marker as "stamp|defaults|server_seq".
create function pg_temp.stored() returns text language sql as $$
  select updated_at_epoch_ms || '|' || defaults_at_choice || '|' || server_seq from public.muted_genre_choice;
$$;

select pg_temp.act_as('00000000-0000-0000-0000-0000000000c8');
set local role authenticated;

-- The first marker to arrive is a later choice (2000). It is stored, since there is nothing to beat.
select pg_temp.push_choice('tv:10763:News', 2000);
select is(split_part(pg_temp.stored(), '|', 2), 'tv:10763:News', 'the first marker is stored');

-- An earlier choice (1000) replaces it: the device that chose first keeps its snapshot.
select pg_temp.push_choice('tv:10767:Talk', 1000);
select is(split_part(pg_temp.stored(), '|', 2), 'tv:10767:Talk', 'an earlier choice replaces a later one');
select is(split_part(pg_temp.stored(), '|', 1), '1000', 'and carries its own stamp');

-- A later choice (3000) is discarded, and keeps the stored row and its server_seq.
select set_config('test.seq', split_part(pg_temp.stored(), '|', 3), true);
select pg_temp.push_choice('tv:99999:Later', 3000);
select is(split_part(pg_temp.stored(), '|', 2), 'tv:10767:Talk', 'a later choice does not replace the earlier one');
select is(split_part(pg_temp.stored(), '|', 1), '1000', 'nor re-stamp it');
select ok(split_part(pg_temp.stored(), '|', 3) = current_setting('test.seq'), 'a discarded write keeps the old server_seq');

-- A legacy conversion (stamp 0) is undated, so it yields to the dated choice already stored.
select pg_temp.push_choice('tv:10800:Legacy', 0);
select is(split_part(pg_temp.stored(), '|', 2), 'tv:10767:Talk', 'an undated legacy marker yields to a dated choice');

-- Equal stamps break on the snapshot's bytes: "tv:10763:News" sorts before "tv:10767:Talk" under the C collation.
select pg_temp.push_choice('tv:10763:News', 1000);
select is(split_part(pg_temp.stored(), '|', 2), 'tv:10763:News', 'on a tie the smaller snapshot wins');
select pg_temp.push_choice('tv:10767:Talk', 1000);
select is(split_part(pg_temp.stored(), '|', 2), 'tv:10763:News', 'and the larger one does not replace it');

-- An accepted write takes a fresh server_seq, so the pull sees it.
select set_config('test.seq', split_part(pg_temp.stored(), '|', 3), true);
select pg_temp.push_choice('tv:10700:Early', 500);
select ok(
  split_part(pg_temp.stored(), '|', 2) = 'tv:10700:Early'
    and split_part(pg_temp.stored(), '|', 3)::bigint > current_setting('test.seq')::bigint,
  'an accepted earlier write takes a new server_seq'
);

-- A legacy marker with nothing dated beside it, then a dated choice far in the future whose snapshot sorts after the
-- legacy one. Stamp 0 is later than every dated stamp whatever the snapshot, so the dated choice wins. The stamp is
-- clamped to the ceiling first, so this is a dated write that is never the legacy value.
reset role;
delete from public.muted_genre_choice;
set local role authenticated;
select pg_temp.push_choice('tv:10800:Legacy', 0);
select is(split_part(pg_temp.stored(), '|', 2), 'tv:10800:Legacy', 'a legacy marker is stored when nothing dated is beside it');
select pg_temp.push_choice('tv:99999:Zed', 9223372036854775807);
select is(split_part(pg_temp.stored(), '|', 2), 'tv:99999:Zed', 'a far-future dated choice beats a legacy marker, whatever its snapshot');

reset role;
select * from finish();
rollback;
