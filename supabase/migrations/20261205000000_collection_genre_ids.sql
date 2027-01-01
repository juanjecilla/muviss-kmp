-- TMDB genre ids on a library entry (#565, owner decision 2026-12-05, sync stack #288 -> #1112 -> #1160 first).
--
-- The client writes `genre_ids` on add and on every push of the row (the comma-joined ids, like `genres`). It is
-- language-independent, which is the point: Muted Genres and mood matching read it instead of the names, whose
-- language depends on when the title was added.
--
-- `not null default ''` mirrors `genres`: an old client that has never sent the key, and every row that predates
-- this migration, reads as "not known" and the client maps those by name. No backfill is done on the server: a row
-- gets its ids the next time a device writes it dirty, or the next time a device refreshes it locally (which never
-- reaches the server, by design: a refresh is not a synced write, ADR 0020).
--
-- The keep trigger. A push is a PostgREST merge-duplicates upsert that writes every key in the body, so a device
-- whose copy of a row has no ids yet (added before the column, never refreshed) would send `''` and erase the ids
-- another device already stored. An empty value never replaces a non-empty one. Ids for a TMDB title do not vary by
-- device, so keeping the stored set loses nothing a device could have meant.
alter table public.collection_entry add column if not exists genre_ids text not null default '';

create or replace function keep_stored_genre_ids()
returns trigger
language plpgsql
set search_path = ''
as $$
begin
  if tg_op = 'UPDATE' and new.genre_ids = '' and old.genre_ids <> '' then
    new.genre_ids := old.genre_ids;
  end if;
  return new;
end;
$$;

-- Postgres fires row triggers in name order, so this one runs before `collection_entry_lww`. The order does not matter:
-- a write that `collection_entry_lww` discards returns the old row, which already carries its ids.
drop trigger if exists collection_entry_genre_ids_keep on public.collection_entry;
create trigger collection_entry_genre_ids_keep
  before update on public.collection_entry
  for each row execute function keep_stored_genre_ids();
