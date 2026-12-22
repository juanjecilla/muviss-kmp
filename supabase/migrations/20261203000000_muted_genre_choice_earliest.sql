-- ADR 0036 (#813): the Muted Genres marker keeps the EARLIEST choice, not the latest.
--
-- `muted_genre_choice` is a snapshot of the defaults a person chose under, stamped with the moment of that choice
-- and never re-stamped. Under last-write-wins a device that chose later under newer code defaults would replace the
-- snapshot an earlier device chose under, and then the earlier device's untouched genres would follow the newer
-- defaults. The device that chose first keeps its snapshot, so the discard keeps the row with the earlier stamp.
--
-- A stamp of 0 is a legacy conversion, a choice made before sync. It is older than any dated choice, so it sorts
-- first and wins, which is the device-that-chose-first rule applied to a choice made before the stamps existed.
--
-- Ties (two legacy conversions, both stamped 0) break on `defaults_at_choice` compared under the "C" collation,
-- which orders by the bytes of the UTF-8 text. The client compares the same bytes (MutedGenreChoiceOrder), so the
-- server and every device settle on the same snapshot.
--
-- The stamp clamp and `server_seq` are the same as `discard_stale_write()`'s. Only the comparison differs, and the
-- other tables keep last-write-wins: this function is used by `muted_genre_choice` alone.
create or replace function discard_later_choice()
returns trigger
language plpgsql
security definer
set search_path = ''
as $$
declare
  ceiling bigint := (extract(epoch from pg_catalog.clock_timestamp()) * 1000)::bigint + 60000;
begin
  if new.updated_at_epoch_ms > ceiling then
    new.updated_at_epoch_ms := ceiling;
  end if;
  if tg_op = 'UPDATE' and (
       new.updated_at_epoch_ms > old.updated_at_epoch_ms
    or (new.updated_at_epoch_ms = old.updated_at_epoch_ms
        and new.defaults_at_choice collate "C" > old.defaults_at_choice collate "C")
  ) then
    return old;
  end if;
  new.server_seq := nextval('public.sync_change_seq');
  return new;
end;
$$;

drop trigger if exists muted_genre_choice_lww on public.muted_genre_choice;
create trigger muted_genre_choice_lww
  before insert or update on public.muted_genre_choice
  for each row execute function discard_later_choice();
