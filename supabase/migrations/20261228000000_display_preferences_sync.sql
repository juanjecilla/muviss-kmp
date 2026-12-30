-- EPIC 51 / ADR 0036 (#643): the Display Preferences group syncs across the account.
--
-- One row per account, because the group is stamped as one: any member's change moves the whole group's
-- `updated_at_epoch_ms`, and per-field last-write-wins was rejected for ten stamps and ten rows (ADR 0036).
-- The primary key is `user_id`, so there is no `deleted` column: the group is never removed, a person
-- resets a value by changing it. Sync therefore has no delete grant: a hard delete would leave no tombstone,
-- so other devices would keep their copy and one of them would write it back. Erasing the account removes the
-- row through the `auth.users` foreign key's cascade, which needs no grant to `authenticated`.
--
-- Every member is NOT NULL and always sent, so none has a default. Device switches (notifications, sync,
-- crash reports, OS backup, the one-time introductions) are not here on purpose: they describe this device.
--
-- Same last-write-wins stamping, clamping and `server_seq` as every other single-owner table (ADR 0020), and
-- the same paid-entitlement gate (#799, ADR 0019, 20261126000100_sync_requires_entitlement.sql): the owner's
-- row, and the `sync_until` claim the token hook stamps. A token without the claim casts to null, which RLS
-- treats as false. The gate is made here, with the table, so the table never exists without it. Privileges are
-- explicit, because `auto_expose_new_tables = false` must not decide what the table grants.
create table if not exists public.display_preferences (
  user_id uuid not null default auth.uid() references auth.users(id) on delete cascade primary key,
  theme text not null,
  language text not null,
  region text not null,
  animations_enabled boolean not null,
  triage_deck_animations boolean not null,
  tick_animations boolean not null,
  triage_control_scheme text not null,
  triage_snooze_period text not null,
  triage_snooze_placement text not null,
  muted_genres_in_search boolean not null,
  updated_at_epoch_ms bigint not null,
  server_seq bigint not null
);

alter table public.display_preferences enable row level security;

create policy "own rows while entitled" on public.display_preferences
  for all to authenticated
  using (auth.uid() = user_id and (auth.jwt()->>'sync_until')::timestamptz > now())
  with check (auth.uid() = user_id and (auth.jwt()->>'sync_until')::timestamptz > now());
revoke all on table public.display_preferences from anon, authenticated, public;
grant select, insert, update on table public.display_preferences to authenticated;
grant all on table public.display_preferences to service_role;

drop trigger if exists display_preferences_lww on public.display_preferences;
create trigger display_preferences_lww
  before insert or update on public.display_preferences
  for each row execute function discard_stale_write();

-- The paging index, matching every other table the pull reads.
create index if not exists display_preferences_seq on public.display_preferences(user_id, server_seq);
