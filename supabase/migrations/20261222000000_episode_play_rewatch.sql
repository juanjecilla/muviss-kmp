-- A viewing recorded with "watched again" (#1680, ADR 0013's second amendment).
--
-- Clients merge two viewings of one episode that are at most five minutes apart, because two devices ticking the same
-- episode while offline produce exactly that. A marked viewing is never merged away.
--
-- Defaulted false, so a push from a build that predates the column still writes and leaves a stored mark alone.
alter table public.episode_play add column if not exists rewatch boolean not null default false;

-- The mark is only ever set. A device that pulled the tick before the viewings rebuilds the row from the tick, with the
-- same id and stamp and no mark; an equal stamp is accepted, so without this its push would clear the mark.
create or replace function public.keep_episode_play_rewatch()
returns trigger
language plpgsql
set search_path = ''
as $$
begin
  new.rewatch := new.rewatch or old.rewatch;
  return new;
end;
$$;

-- Runs after `episode_play_lww` (row triggers fire in name order). A write that one discards becomes the old row, which
-- already carries its mark.
drop trigger if exists episode_play_rewatch_keep on public.episode_play;
create trigger episode_play_rewatch_keep
  before update on public.episode_play
  for each row execute function public.keep_episode_play_rewatch();
