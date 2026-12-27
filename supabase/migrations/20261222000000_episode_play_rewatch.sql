-- A viewing recorded with "watched again" (#1680, ADR 0013's second amendment).
--
-- Clients merge two viewings of one episode that are at most five minutes apart, because two devices ticking the same
-- episode while offline produce exactly that. A marked viewing is never merged away.
--
-- Defaulted false, so a push from a build that predates the column still writes and leaves a stored mark alone.
alter table public.episode_play add column if not exists rewatch boolean not null default false;

-- `discard_stale_write()` for this one table, plus the mark, which is only ever set:
--
-- * An accepted write keeps a stored mark. A device that pulled the tick before the viewings rebuilds the row from the
--   tick, with the same id and stamp and no mark; an equal stamp is accepted, so without this its push would clear it.
-- * A stale write still sets it. Its other fields lose to the stored row, but the person said "watched again", and the
--   sending device clears its dirty flag on any 2xx. So the stored row takes the mark and a new `server_seq`, keeping
--   its own stamp and fields, and every device pulls it. A stale write that brings no new mark is discarded exactly
--   as before, with no new `server_seq`.
--
-- One function rather than a second trigger: `discard_stale_write()` returns OLD on a stale write, so a trigger that
-- ran after it would never see the incoming mark. The shared function stays as it is for the other tables.
create or replace function public.discard_stale_episode_play_write()
returns trigger
language plpgsql
security definer
set search_path = ''
as $$
declare
  ceiling bigint := (extract(epoch from pg_catalog.clock_timestamp()) * 1000)::bigint + 60000;
  marked public.episode_play;
begin
  if new.updated_at_epoch_ms > ceiling then
    new.updated_at_epoch_ms := ceiling;
  end if;
  if tg_op = 'UPDATE' then
    if new.updated_at_epoch_ms < old.updated_at_epoch_ms then
      if new.rewatch and not old.rewatch then
        marked := old;
        marked.rewatch := true;
        marked.server_seq := nextval('public.sync_change_seq');
        return marked;
      end if;
      return old;
    end if;
    new.rewatch := new.rewatch or old.rewatch;
  end if;
  new.server_seq := nextval('public.sync_change_seq');
  return new;
end;
$$;

drop trigger if exists episode_play_lww on public.episode_play;
create trigger episode_play_lww
  before insert or update on public.episode_play
  for each row execute function public.discard_stale_episode_play_write();

-- An earlier draft of this migration kept the mark with a second trigger; a database that applied it drops it here.
drop trigger if exists episode_play_rewatch_keep on public.episode_play;
drop function if exists public.keep_episode_play_rewatch();
