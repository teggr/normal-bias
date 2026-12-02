# SQLite storage and overlapping instances

Current storage is **SQLite only**, selected on 2026-12-01. The H2 dependency, migration scripts and compatibility/conversion code have been removed at Robin's request. Start with a fresh SQLite library; existing retained services and their data are not changed by this source update. Backup/restore operations remain part of deployment preparation.

## Database and migrations

The pinned driver is `org.xerial:sqlite-jdbc:3.53.4.0`. The API uses `jdbc:sqlite:${normalbias.data-dir}/catalogue.sqlite`, with WAL journalling, `synchronous=FULL`, foreign keys enabled on every connection, a 30-second busy timeout and immediate write transactions. A four-connection pool bounds database concurrency. The database must be `catalogue.sqlite` in the canonical `normalbias.data-dir`; separate-database overrides are rejected so database and filesystem locks cannot diverge. Startup refuses to create a new catalogue inside an already populated library directory. SQLite admits one write transaction at a time; WAL lets ordinary readers continue during a write. Authentication transitions take a write reservation before reading mutable credential state, preserving atomic invitation consumption, throttling, revocation and grant issuance across instances.

The new Flyway lineage is `api/src/main/resources/db/sqlite/V1__sqlite_catalogue.sql`. It includes tracks and generated browse keys/indexes, pending upload/deletion intents, artwork assets/provenance/revisions/background checks, accounts/sessions/grants/one-use links/throttling, persistent audio generations and storage contract version **1**. Applied scripts must not be edited; add new SQLite migrations. Startup serializes Flyway validation/migration and recovery against other instances using the library-operation lock, before readiness. Flyway clean remains disabled; checksum mismatches are not repaired automatically.

Every JDBC connection registers deterministic browse-key, Unicode lowercase/search and timestamp-ordering functions. This preserves Java's normalized alphabet behaviour, case-insensitive metadata search and timestamp precision. Use the API for online inspection; generic SQLite tools cannot evaluate these application functions unless registered. SQL timestamps are stored as text and parsed as UTC/offset date-times by Java.

Overlap is supported for releases sharing the storage contract and compatible API/schema semantics. Future migrations must expand first, preserve old-reader/writer behaviour during overlap and contract only after old instances are gone. Updating a version number does not make an incompatible migration safe. A breaking migration needs a separate transition design. Initial readiness verifies the supported contract after migration.

## Filesystem and coordination

```text
data/
  catalogue.sqlite
  catalogue.sqlite-wal / catalogue.sqlite-shm  (when present)
  .normal-bias-library.lock
  music/
    <sha256>.mp3
    staging/upload-<number>.part
    quarantine/<unique-prefix>-<original-name>
  artwork/<image hash>.png
  jobs/
    uploads/<staging name>.lock
    inspections/  (shared status/findings, manager and worker locks)
    artwork/      (bounded lookup snapshots/previews and worker locks)
    background.worker
```

All instances must run on **one host**, mount the **entire same local library directory**, use the same database, share filesystem locks and use the same OS UID/GID. Container deployments use `/var/lib/normal-bias`; the `0.1.1` image runs as root, whereas `0.1.0` used UID/GID 10001. Do not overlap those identities or roll back without planning library permissions. Do not use NFS/network filesystems, separate volumes for lock files, multiple VPS writers or manually mutate stored files while running. Do not delete an active coordination file: unlinking/recreating it would create two independent locks. See [SQLite WAL's same-host restriction](https://www.sqlite.org/wal.html).

There is no lifetime exclusive library owner. A reentrant Java guard plus an OS file lock serializes individual file/metadata mutations, recovery, migration and short inspection snapshots across threads and processes. Upload bodies and full-file inspection hashes run outside that lock. Dedicated upload sidecar leases remain held while bytes arrive and are parsed; startup and inspection skip another live instance's staging file. Dedicated files are necessary because opening/closing an unrelated descriptor for a locked data file can affect process-owned OS locks. Local lease registries also prevent same-JVM probes from disturbing an existing worker lease.

Audio requests open their file descriptor while holding the operation lock, then release coordination before streaming. Deletion/replacement cannot invalidate an already-open descriptor on the supported local Unix filesystem. Graceful HTTP shutdown gives those responses time to finish; it does not promise that an unbounded slow stream survives after the configured shutdown deadline. Playback grants and parent credentials live in shared SQLite, so subsequent Range/renewal requests can reach either instance.

## Operation recovery

Uploads stream into bounded staging files, are parsed and hashed, then validated bytes are flushed before a pending-upload intent records metadata and staging name. Under the operation lock, audio moves atomically to its content-addressed path; inserting the track and clearing the intent share one SQLite transaction. Startup completes prepared uploads whether bytes remain staged or have already moved, checking size and SHA-256 before committing.

If neither the final file nor staged bytes match the prepared size/hash, the current source marks that upload FAILED, preserves its full pending metadata/reason/time in `music/quarantine/<unique-prefix>-<id>.properties`, and atomically moves any regular staged file alongside it under the recorded `quarantined_file` name. Only after evidence is saved does it remove the pending intent. Missing staged audio is also recorded as failed. It logs the rejection and continues recovery of other uploads; the failed content remains eligible for a future upload. A live request receives HTTP 500 with code `upload-integrity-failed`, a message explaining re-upload is allowed, and a GET `api` discovery link; it is never reported as stored. No automatic POST replay, new database failure table or migration is introduced.

Committed rows/edited metadata and conflicting final files are not removed by failed-upload cleanup. A later valid upload can repair their audio through the existing repair path. A valid final file still completes recovery even if staging is missing or damaged. Invalid staging names, nonregular staging paths, read/permission errors, quarantine failures, database errors and contradictory deletions remain explicit errors: the pending operation is retained, and startup can still fail for these unexpected conditions. If interruption occurs after quarantining bytes but before clearing the pending row, recovery records the now-missing staging source, clears the stale intent and preserves the earlier evidence. Quarantine is diagnostic retention, not a valid track or a client-side repair API; online inspection reports its files as `QUARANTINED`.

**Released/deployed 0.1.3 includes this containment policy. Older 0.1.2 images use the former behavior:** `Unrecoverable upload` retains pending state and can block startup or a same-content retry with `Upload recovery pending`. Do not restart that older image blindly for a known mismatch; preserve the exact evidence and obtain authorised coordinated recovery. On 2026-12-02 nine such operations were archived and cleared with all 330 committed records unchanged, then the existing container restarted healthy before the later 0.1.3 deployment. Do not bypass hash validation or clear unrelated pending operations.

Deletion commits its intent and removes the catalogue row in one SQLite transaction before removing audio, then clears the intent. Database failure leaves audio intact; filesystem failure retains the intent for recovery. A newly starting instance may complete an earlier failed operation under the shared operation lock. Re-uploading existing content retains edited metadata and repairs missing/corrupt audio, quarantining conflicts. Persistent audio generations plus metadata/file identity checks let inspectors detect peer deletion, repair or replacement.

Recovery runs before HTTP readiness, processes deletions before prepared uploads and never discards a live upload body. Recognized abandoned fragments are removed after their lease is no longer held. Legacy ambiguous staging names are preserved/quarantined rather than silently catalogued. Audio, database and directory entries are still not one atomic transaction. Recovery covers tested process interruption states; FULL synchronous mode and file forcing do not establish hardware/power-loss or filesystem-damage guarantees. Directory entries are not explicitly fsynced. Ordinary startup does not hash unrelated music; use online inspection.

## Shared online inspection

Inspection is report-only and runs through the API; no offline doctor or repair command exists. Required mode permits owner inspection through advertised actions. Explicit loopback demo mode can use these examples without credentials:

```sh
curl -i -X POST 'http://127.0.0.1:8080/api/inspections?mode=quick'
curl -i -X POST 'http://127.0.0.1:8080/api/inspections?mode=full'
curl 'http://127.0.0.1:8080/api/inspections/INSPECTION_ID'
curl 'http://127.0.0.1:8080/api/inspections/INSPECTION_ID/findings?offset=0&limit=50'
```

POST returns **202** and Location; invalid mode returns **400**, another active run **409**. GET returns status or paginated findings (limit 1–200, nonnegative offset); unknown/evicted IDs return **404**, malformed UUID **400**. The API advertises start only while no active scan exists, otherwise its current status action. State transitions are `RUNNING` to `COMPLETED`/`FAILED`.

Status fields remain `id`, `mode`, `state`, `startedAt`, nullable `completedAt`, `snapshotTracks`, `scannedTracks`, `skippedChangedTracks`, `total`, `counts`, nullable `error`. Finding fields remain `kind`, relative `path`, optional track `id` and `detail`; pages retain `{items, offset, limit, total, state}`. Quick mode checks IDs, file type/existence/size, orphan music, pending operations, staging and quarantine. Full mode also hashes regular files with matching size in bounded buffers. Neither mode follows symlinks or changes stored data.

A shared worker lease admits one scanner for the whole library. Status snapshots are atomically replaced and findings appended under `jobs/inspections`; any instance can serve the latest published status/page. Progress is published roughly every 100 ms and at completion; pages are limited to the finding count in that snapshot. Terminal status publication and worker-lease release are coordinated so a caller that observes completion can immediately start another scan, unless a different caller starts one first. The five latest started runs survive process restarts. A crashed owner's lease is released by the OS; later status/start requests mark its last published run FAILED and preserve its findings. A scan is not silently resumed or reported clean after interruption.

Hashing releases the operation lock, keeping the descriptor open. Before publishing a result, the inspector rechecks catalogue metadata, persisted audio generation and file identity/size/modification time under that lock. Changed entries increment `skippedChangedTracks`. Orphan/staging candidates are rechecked against live catalogue/intents and active upload leases. Findings are observations, not a frozen library snapshot; rerun for skipped or newly added tracks. The approximately 13,000-song / 120 GB real collection is not imported or throughput-verified by synthetic tests.

Kinds include `MISSING`, `SIZE_MISMATCH`, `HASH_MISMATCH`, `INVALID_ID`, `UNEXPECTED_FILE`, `UNREADABLE`, `ORPHAN`, `PENDING_UPLOAD`, `PENDING_DELETION`, `STAGING_FILE` and `QUARANTINED`. Traversal/database failures produce FAILED with retained published results.

## Shared artwork work

Normalized artwork bytes and accepted provenance live in SQLite, with atomically published PNG sidecars. Startup reconstructs missing/corrupt sidecars under the operation lock. Acceptance revalidates the metadata/artwork snapshot under that lock and commits associations/revisions/provenance transactionally. Deleting a track cascades its association; shared assets and provenance are retained. Inspection covers audio rather than artwork sidecars.

Background artwork has one OS-backed worker lease across instances; individual claims recheck due time and metadata revision under the library lock. CHECKING/retry state persists in SQLite, with the existing 15-minute crash-retry lease. Provider I/O never holds the library-operation lock. Metadata-only matching, retry/backoff and embedded-artwork preference are unchanged.

Explicit lookup snapshots, candidates and previews are server-side files shared across instances, with per-job operation guards, one lookup worker lease, 15-minute expiry and a 20-snapshot bound. Preview on one instance can be accepted on another; stale/concurrent acceptance still returns conflict. Interrupted lookup ownership is reported FAILED rather than fabricating a result. Worker/lock files are not music and must not be removed while live. Derived embedded-artwork caches remain bounded per instance; source MP3s are immutable/content-addressed.

## Verification and deployment

Run `mvn clean verify` with Java 21. All API storage/authentication/artwork/inspection fixtures use SQLite; no H2 support remains. Tests cover schema/checksum checks, operation replay/evidence preservation, 14,000-row browsing/inspection, authentication/grants, concurrent hashing/mutation, live uploads during peer startup, shared jobs and stream descriptors. The container overlap check runs separate processes sharing one volume. See [verification](verification.md) for actual commands/results and [deployment preparation](deployment.md) for image and handover checks. Backups must preserve a consistent database plus music/artwork/evidence/shared job state; restore rehearsal remains a deployment prerequisite.
