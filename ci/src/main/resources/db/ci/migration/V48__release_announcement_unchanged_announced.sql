-- The UNCHANGED decision is announced (qits-3598). A `publish: if-changed` row settled UNCHANGED
-- (V30's decision, `unchanged_since = v`) used to be recorded here and announced nowhere, so
-- qits-artifacts never learned that a live repository relies on `v`. The join now publishes
-- `SoftwareReleaseUnchanged` for it — its own signature, never `SoftwareRelease` — and this column is
-- that announcement's own marker, beside `announced_at` rather than instead of it: `announced_at`
-- still means "settled" to every reader that predates this file, and must keep meaning it.
--
--   unchanged_announced_at  when `SoftwareReleaseUnchanged` was published for this row; null while
--                           it is owed, and null forever on every row that is not UNCHANGED.
--
-- Nullable, NO default and NO backfill, and that is the backfill: every UNCHANGED row settled before
-- this file reads null and is therefore owed, and `ReleaseJoin`'s boot sweep announces it once and
-- marks it — one event per row, published first and marked after, exactly as the join announces a
-- published row. A row settled UNCHANGED with no `unchanged_since` names no version to rely on and is
-- never owed (the sweep's predicate excludes it), so it stays null without being announced.
--
-- The partial index is the sweep's one read and is empty in a healthy process.
--
-- MigrationChecksumTest pins the SHA-256 of this file. Nothing earlier in the lineage is touched.
alter table ci_release_announcement add column unchanged_announced_at timestamp(6) with time zone;
create index idx_ci_release_announcement_unchanged_owed on ci_release_announcement (created_at)
    where decision = 'UNCHANGED' and unchanged_since is not null and unchanged_announced_at is null;
