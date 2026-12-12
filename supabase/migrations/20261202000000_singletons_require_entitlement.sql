-- #799 (ADR 0019, ADR 0036): the Display Preferences group and the Muted Genres tables require the paid entitlement
-- on the server, the same as every other synced table (20261126000100_sync_requires_entitlement.sql, PR #283).
--
-- Those three tables were added with the flat "own rows only" policy, because that is what the base had when they
-- landed. Left as they are, a lapsed account could keep writing its display preferences and its mutes, and a patched
-- client could skip the SyncEngine gate that is the only client-side check (ADR 0018).
--
-- The policy is the one 20261126000100 gives every other table: the owner's row, and the `sync_until` claim the
-- custom access token hook stamps into the JWT (20261126000000). It fails closed for the same reason: a token without
-- the claim casts to null, and RLS treats that as false. Privileges are made explicit the same way, because
-- `auto_expose_new_tables = false` must not decide what these tables grant.
--
-- Filename: 20261202000000 sorts after every migration on the sync stack (20261201000000 display, 20261201000100 muted
-- genres) and before #565's 20261205000000, so the stack merges in any order before it.

-- display_preferences --
drop policy if exists "own rows only" on public.display_preferences;
drop policy if exists "own rows while entitled" on public.display_preferences;
create policy "own rows while entitled" on public.display_preferences
  for all to authenticated
  using (auth.uid() = user_id and (auth.jwt()->>'sync_until')::timestamptz > now())
  with check (auth.uid() = user_id and (auth.jwt()->>'sync_until')::timestamptz > now());
revoke all on table public.display_preferences from anon, authenticated, public;
grant select, insert, update, delete on table public.display_preferences to authenticated;
grant all on table public.display_preferences to service_role;

-- muted_genre_choice --
drop policy if exists "own rows only" on public.muted_genre_choice;
drop policy if exists "own rows while entitled" on public.muted_genre_choice;
create policy "own rows while entitled" on public.muted_genre_choice
  for all to authenticated
  using (auth.uid() = user_id and (auth.jwt()->>'sync_until')::timestamptz > now())
  with check (auth.uid() = user_id and (auth.jwt()->>'sync_until')::timestamptz > now());
revoke all on table public.muted_genre_choice from anon, authenticated, public;
grant select, insert, update, delete on table public.muted_genre_choice to authenticated;
grant all on table public.muted_genre_choice to service_role;

-- muted_genre --
drop policy if exists "own rows only" on public.muted_genre;
drop policy if exists "own rows while entitled" on public.muted_genre;
create policy "own rows while entitled" on public.muted_genre
  for all to authenticated
  using (auth.uid() = user_id and (auth.jwt()->>'sync_until')::timestamptz > now())
  with check (auth.uid() = user_id and (auth.jwt()->>'sync_until')::timestamptz > now());
revoke all on table public.muted_genre from anon, authenticated, public;
grant select, insert, update, delete on table public.muted_genre to authenticated;
grant all on table public.muted_genre to service_role;
