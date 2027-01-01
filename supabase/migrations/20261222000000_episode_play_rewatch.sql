-- A viewing recorded with "watched again" (#1680), and who wrote a tombstone (#1709). ADR 0013's second amendment.
--
-- Clients merge two viewings of one episode that are at most five minutes apart, because two devices ticking the same
-- episode while offline produce exactly that. A marked viewing is never merged away.
--
-- Defaulted false, which keeps inserts and reads working for a build that predates the columns. It does not make such a
-- build a safe writer: an upsert without `merged` keeps the stored value, so its removal of a row the merge wrote stays
-- the merge's. Mixed-version writers are not supported; sync is offered only to builds that send both columns.
alter table public.episode_play add column if not exists rewatch boolean not null default false;

-- `merged` says the merge wrote this row's state, not the person: on a tombstone, a duplicate folded into another
-- viewing; on a live row, one the merge brought back. Either way provisional, and a later merge may undo it. A
-- removal by the person is a tombstone with `merged` false, and it is final.
alter table public.episode_play add column if not exists merged boolean not null default false;

-- When the person removed the viewing, kept apart from the stamp, which this function and a restore move for other
-- reasons; null means the stamp is that time. Clients compare later viewings with it before folding them into the
-- removal. On a tombstone that is also `merged`, it marks an inferred removal: a duplicate of a viewing the person
-- removed, written by a client's merge. Live rows carry none.
alter table public.episode_play add column if not exists removed_at_epoch_ms bigint;

-- `discard_stale_write()` for this one table, plus three rules:
--
-- * The mark is only ever set. An accepted write keeps a stored mark: a device that pulled the tick before the
--   viewings rebuilds the row from the tick, with the same id and stamp and no mark, and an equal stamp is accepted.
--   A stale write still sets it: its other fields lose, but the sending device clears its dirty flag on any 2xx, so the
--   stored row takes the mark and a new `server_seq`, and every device pulls it.
-- * The merge never deletes a marked viewing. A merge tombstone on a marked row leaves it live, and a marked write
--   onto a merge tombstone, even a stale one, puts the row back in the state that write carries. This is what keeps a
--   rewatch that reached another device without its mark, and was merged away there, from being lost (#1709).
-- * The merge never overrides the person. Its write onto a row the person removed leaves the removal, with a new
--   `server_seq` so the device that sent it pulls the removal back. And the person's removal of a row whose state the
--   merge wrote stands even when its stamp is older: the row becomes a final tombstone, keeping its stamp and taking
--   the removal's time. So does an inferred removal, which stays inferred. An inferred removal counts as the person's against an unmarked merge write, and as the merge's
--   against a marked one, which brings it back: the rewatch was recorded, and only its duplicate was removed.
--
-- A stale write that changes none of that is discarded exactly as before, with no new `server_seq`.
--
-- One function rather than a second trigger: `discard_stale_write()` returns OLD on a stale write, so a trigger that
-- ran after it would never see the incoming values. The shared function stays as it is for the other tables.
create or replace function public.discard_stale_episode_play_write()
returns trigger
language plpgsql
security definer
set search_path = ''
as $$
declare
  ceiling bigint := (extract(epoch from pg_catalog.clock_timestamp()) * 1000)::bigint + 60000;
  kept public.episode_play;
begin
  -- A removal by the person that names no removal time (one written before the column, through a restore) takes its
  -- stamp as that time, before the clamp below can lower the stamp and move the cut-off earlier (#1709 r8). A merge
  -- tombstone keeps none.
  if new.deleted and not new.merged and new.removed_at_epoch_ms is null then
    new.removed_at_epoch_ms := new.updated_at_epoch_ms;
  end if;
  if new.updated_at_epoch_ms > ceiling then
    new.updated_at_epoch_ms := ceiling;
  end if;
  -- The removal's time is clamped apart from the stamp (#1709 r6), so a removal from a device whose clock is ahead keeps
  -- the cutoff that device used. Bounded all the same: no later than the ceiling, or than five minutes (the clients'
  -- merge window, `RemoteApplier.MERGE_WINDOW_MS`) past the viewing it removes. A viewing later than that is never
  -- compared with it, so the bound changes no device's answer.
  if new.removed_at_epoch_ms > greatest(ceiling, new.watched_at_epoch_ms + 300000) then
    new.removed_at_epoch_ms := greatest(ceiling, new.watched_at_epoch_ms + 300000);
  end if;
  if tg_op = 'UPDATE' then
    if new.updated_at_epoch_ms < old.updated_at_epoch_ms then
      if old.merged and new.deleted and (
        not new.merged
        or (new.removed_at_epoch_ms is not null and not new.rewatch and not old.rewatch)
      ) then
        kept := old;
        kept.deleted := true;
        kept.merged := new.merged;
        kept.rewatch := old.rewatch or new.rewatch;
        kept.removed_at_epoch_ms := coalesce(new.removed_at_epoch_ms, new.updated_at_epoch_ms);
        kept.server_seq := nextval('public.sync_change_seq');
        return kept;
      end if;
      if new.rewatch and (not old.rewatch or (old.deleted and old.merged)) then
        kept := old;
        kept.rewatch := true;
        if old.deleted and old.merged then
          kept.deleted := false;
          kept.merged := new.merged and not new.deleted;
          kept.removed_at_epoch_ms := null;
        end if;
        kept.server_seq := nextval('public.sync_change_seq');
        return kept;
      end if;
      return old;
    end if;
    if old.deleted and new.merged and (
      not old.merged
      or (old.removed_at_epoch_ms is not null and not old.rewatch and not new.rewatch)
    ) then
      kept := old;
      kept.rewatch := old.rewatch or new.rewatch;
      kept.server_seq := nextval('public.sync_change_seq');
      return kept;
    end if;
    new.rewatch := new.rewatch or old.rewatch;
  end if;
  -- On INSERT only when no row has this id: an upsert runs BEFORE INSERT on the proposed row first, and the conflict
  -- update then sees what this left. Cleared here, the provenance would be gone before the rule above could keep a
  -- removal by the person.
  if new.deleted and new.merged and new.rewatch and (
    tg_op = 'UPDATE'
    or not exists (select 1 from public.episode_play e where e.user_id = new.user_id and e.id = new.id)
  ) then
    new.deleted := false;
    new.merged := false;
  end if;
  if not new.deleted then
    new.removed_at_epoch_ms := null;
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
