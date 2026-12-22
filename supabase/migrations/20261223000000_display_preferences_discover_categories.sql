-- EPIC 56 / ADR 0036 (#1134): the Discover category switches join the Display Preferences group.
--
-- One column per category. Unlike the first ten members these have a default: the table may already hold rows, and a
-- build from before the switches omits the columns, so its insert must be accepted and its update must leave the
-- stored switches alone. On is the first-run value on every device.
--
-- The table's paid-entitlement policy, grants, last-write-wins trigger and paging index cover new columns as they are.
alter table public.display_preferences
  add column if not exists discover_seasonal boolean not null default true,
  add column if not exists discover_editorial boolean not null default true,
  add column if not exists discover_spotlight boolean not null default true,
  add column if not exists discover_charts boolean not null default true,
  add column if not exists discover_for_you boolean not null default true,
  add column if not exists discover_genres boolean not null default true,
  add column if not exists discover_popular boolean not null default true;
