# Backblaze B2 remote-media proof (non-production)

Status: **proof of concept, opt-in, not a decision.** The brief still lists Cloudflare/object storage as an open option. Default `normalbias.storage.mode` (local) is unchanged. Real B2 was exercised only in one synthetic-media staging rehearsal (see [remote-migration.md](remote-migration.md#real-b2-staging-rehearsal-2026-12-31)).

## What it does

With `normalbias.storage.mode=b2`, audio bytes live in an S3-compatible bucket (B2's S3 API); SQLite still holds the catalogue, auth, and recovery state.

- **Upload** (existing API/CLI, unchanged): stream to `music/remote/upload-N.part`, validate audio, record a `remote_pending_uploads` intent, `PUT` the object (signed payload SHA-256, `x-amz-meta-nb-sha256`), `HEAD` it, then **read the stored object back and hash it** (so verification is not just size/metadata; it costs one extra download per upload), and only then publish the `tracks` row. A track is never visible before verification. Failed verification leaves a `FAILED` intent and the staged bytes as evidence. If a retry supersedes a failed (or unverifiable) attempt, the bytes move to `music/remote/quarantine/` with a row in `remote_failed_uploads`; neither is deleted automatically and reconcile reports them as `FAILED_UPLOAD_EVIDENCE`. Staging files are removed whenever no intent refers to them (early remote errors, conflicts, duplicate uploads).
- **Playback**: always API-proxied. The existing auth/track-scoped grant rules apply unchanged; the server issues an upstream ranged `GET` (validates 206 and `Content-Range`). The existing 200/206/416, `If-Range`, `HEAD` semantics are preserved (`HEAD` does not touch the bucket). Upstream failure returns a clean 502 `remote-storage-unavailable` with no `Content-Range`/`Accept-Ranges`/`ETag` left over from a prepared success response. A remote body that makes no progress for `timeout-seconds` is closed (idle limit), so a stalled bucket cannot hold a request thread. No presigned URLs.
- **Delete**: unpublish the row and record a `remote_pending_deletions` intent first, then delete the object and confirm the name is no longer served (`HEAD` must be 404) before clearing the intent. A repeated `DELETE` for a track whose object removal is still pending resumes it (204) rather than answering 404; re-uploading the same id finishes it first.
- **Concurrency**: operations on one content ID (upload, delete, recovery) are mutually exclusive for their whole duration, across threads and across processes on the same host that share the data directory (64 striped OS lock files `.normal-bias-remote-op-NN.lock` in the data root, `FileChannel.tryLock`, released by the OS if a process dies; recovery skips busy ids); a competing request gets 409 and may retry, so a duplicate upload can neither report a track that is being deleted nor resurrect it, and two identical concurrent uploads cannot both report `created`. The shared library lock is held only for short SQLite sections, never across a network call, so slow storage does not block browsing or playback.
- **Recovery** is a background pass (default first run 1 s after startup, then every 60 s: `normalbias.storage.b2.recovery-initial-delay-ms`, `recovery-interval-ms`), plus on re-upload/delete retry. It is not on the startup path, so an unreachable bucket cannot block or delay startup. Pending uploads are retried from staged bytes or published only if a verified remote object exists (including the byte read-back); pending deletes are replayed idempotently. An object that already verifies is not re-sent. Each failed attempt backs off exponentially (`recovery-backoff-ms`, default 60 s, doubling, capped at 1 h) and after `recovery-max-attempts` (default 8) the intent becomes `FAILED` with a "Gave up" reason and the staged bytes are kept as evidence (V4 migration adds `attempts`, `next_attempt_ms`; not-yet-due items are skipped). A failing item is skipped for later passes and does not stop the other items in the same pass, but recovery runs on one thread and each item runs in turn: a slow or stalled item (bounded only by the HTTP/idle timeouts) delays the items after it and the next pass. Items are not processed in parallel.
- **Giving up needs manual action.** With the defaults the 8 attempts span roughly 1 + 2 + 4 + ... minutes (about 2 hours), so an outage longer than that turns pending uploads into `FAILED`; recovery then never retries them on its own. After the outage, upload the file again (the existing API/CLI; the old bytes are kept as evidence) or, if the staged bytes should be abandoned, handle the `FAILED` intent by hand. Pending deletions are not given up; they keep retrying.
- **Deleting a published track whose repair upload is pending or `FAILED`** cancels that intent (unverified bytes are quarantined as evidence) instead of answering 409 forever, so recovery cannot republish it. A track that is not published and has a pending upload still answers 409.
- **A client-visible upload failure is not proof that nothing was stored.** If the PUT landed (or later succeeds) and the response was a 502/500, background recovery may verify and publish the track afterwards; only a `FAILED` intent is final. Clients should re-list or retry rather than assume absence.
- **Reconcile** (`/api/inspections`, delegated in remote mode) is **report-only**: `MISSING_OBJECT`, `SIZE_MISMATCH`, `HASH_MISMATCH` (full mode GETs and rehashes every object: egress cost), `UNREADABLE`, `UNEXPECTED_OBJECT`, `ORPHAN_OBJECT`, `PENDING_UPLOAD`, `FAILED_UPLOAD`, `FAILED_UPLOAD_EVIDENCE`, `PENDING_DELETION`. It never deletes objects.

There is **no atomicity across SQLite and the bucket**. Safety comes from write-ahead intents, idempotent replay, verify-before-publish and reconcile.

### B2 versioning: deletion is logical only

Per Backblaze's S3 documentation ([DeleteObject](https://www.backblaze.com/apidocs/s3-delete-object), [lifecycle rules](https://www.backblaze.com/docs/cloud-storage-lifecycle-rules)), a `DELETE` without a `versionId` inserts a delete/hide marker that becomes the current version; only a request with a `versionId` permanently deletes that version, and older versions stay stored, billed and downloadable by file/version ID until a lifecycle rule or versioned delete removes them. This proof sends no `versionId` anywhere. It therefore proves and tests only that a deleted name is **unpublished and no longer served by the API or by the bucket under that name** (`HEAD`/`GET`/list stop returning it) and that re-uploading creates a newer version. It does **not** purge old bytes, does not claim secure erasure, and cannot detect retained versions (no `ListObjectVersions`). Anyone holding a key with permission to read versions can still reach them. Physical removal needs an explicit design (versioned deletes and/or a lifecycle rule, plus retention/Object Lock review) and is not implemented. The behaviour is modelled by the fake (hide markers plus version history); real B2 behaviour is unproven here.

To move an existing local library into the bucket, use the [migration tool](remote-migration.md) (dry run, verified, non-destructive, never switches the mode).

## Configuration (not for production)

```
NORMALBIAS_STORAGE_MODE=b2
NORMALBIAS_STORAGE_B2_ENDPOINT=https://s3.<region>.backblazeb2.com
NORMALBIAS_STORAGE_B2_REGION=<region>
NORMALBIAS_STORAGE_B2_BUCKET=<private bucket>
NORMALBIAS_STORAGE_B2_KEY_ID=...        # supply at runtime; never commit
NORMALBIAS_STORAGE_B2_APPLICATION_KEY=...
# optional: ..._PREFIX (default audio/), ..._TIMEOUT_SECONDS (default 120)
```

HTTPS is required unless the endpoint is loopback. The client is a small hand-written SigV4 path-style implementation on `java.net.http` (no new dependency; checked against the AWS `get-vanilla` test vector). Flyway migration `V2__remote_media_recovery.sql` is additive and applies in all modes.

## Tested (in-process fake S3, `FakeS3`, run by `mvn verify`)

`S3RemoteMediaTest` (10), `RemoteCatalogueTest` (23), `RemoteMediaHttpTest` (7). The fake verifies SigV4 with a separate implementation (it rebuilds the canonical request from the received headers), rejects a body that differs from the signed SHA-256, models hide markers with retained version history, and can inject failures, same-size corruption, ignored deletes, stalled bodies and blocking hooks.

- SigV4: the AWS `get-vanilla` vector; four AWS S3 documentation examples (ranged GET, PUT with encoded key, `?lifecycle`, list with query; also recomputed with a separate Python implementation); every client request accepted by the independent verifier and none names a `versionId`.
- Verification: no publish before verification; same-size/same-metadata corruption is caught by read-back (mutation-checked) at upload and at recovery; failed evidence preserved on retry.
- Failure/recovery: interrupted PUT/HEAD/DELETE, crash-style replay, lost staging, background recovery without restart, no network work in construction, delete retry after the row is gone, a delete the store still serves stays pending, no staging leak on early errors/conflicts.
- Backoff/give-up and per-item failure handling (a failing upload does not stop a healthy one in the same pass; a slow item can still delay the single thread), no re-PUT of a verified object, bounded attempts, evidence kept), FAILED/stale repair intent vs delete, visible failure later published by recovery.
- Cross-process exclusion: a separate JVM (`RemoteIdLockHolder`) holds the production lock; upload and delete get 409 and recovery makes no storage calls for that id until the process dies. Mutation-checked.
- Concurrency: delete vs duplicate upload, concurrent identical uploads and delete during upload yield 409 without resurrection or double `created`; the library lock is not held during PUT/DELETE.
- HTTP: auth (401 without credentials, 403 bearer-only, grant required), 206/416/`If-Range`/`HEAD`, 502 without stale range headers, client delete retry, stalled body ends within the idle limit and the server stays responsive, upload via the real CLI, inspections; the existing local suites pass unchanged.

## Not tested / needs a real B2 account

Beyond the small 2026-12-31 rehearsal (SigV4, ranged GET/`Content-Range`, `nb-sha256` metadata, ListObjectsV2 and TLS worked), still untested: app-key scoping and permissions, bucket versioning/lifecycle/retention (hidden versions may persist after delete), latency, rate limits, egress/transaction costs, multipart/large files (single `PUT` only, bounded by `max-upload-bytes`). MinIO or another real S3 service was not run (the image could not be pulled and the host runs production containers).

## Limitations

- Recovery is a fixed-interval background pass in one process; per-id exclusion uses file locks, proven only for processes on the same host sharing a local filesystem; it is not proven across hosts or network filesystems (NFS/SMB locking semantics vary), so such sharing is unsupported. Compatibility with deploy4j overlap is only demonstrated for two JVMs on one local bind mount, not with real overlapping containers. Ids hash to 64 stripes, so unrelated tracks can occasionally get a spurious 409. The shared SQLite library lock still serialises short sections. A conflicting request gets 409 rather than waiting. Not production-ready.
- Read-back verification doubles per-upload transfer (egress/transaction cost); the cheap duplicate/`uploadPresent` check trusts size and the signed hash metadata only, and playback verifies size only: use full reconcile for content checks.
- The idle limit bounds stalls between bytes, not total transfer time; a mid-body failure after headers are sent can only truncate the response.
- Old B2 versions of deleted or replaced objects are not managed (see above).
- Embedded artwork works in remote mode: `GET /api/tracks/{id}/artwork` keeps the same authorisation and response contract, reading only the ID3v2 block with two bounded ranged reads (10-byte header, then the tag, capped at 16 MiB and the object size) through the private adapter. Audio is never downloaded for a cover and no object or presigned URL is exposed. Results use the same bounded in-memory cache; a storage outage returns the retryable 502 and is not cached. Local-file inspections are replaced by remote reconcile.
- **No independent backup or restore** of the bucket or SQLite. A bucket loss, or DB loss with an intact bucket, is not recoverable by this proof; backup/restore stays deferred to deployment.

## Next steps (need Robin's confirmation)

1. Create a Backblaze account (signup; B2 has a free tier but usage beyond it is billed: confirm cost/budget).
2. Create a **private** bucket and an application key restricted to it (list/read/write/delete), noting the S3 endpoint/region.
3. Run locally with the env vars above and a fresh data directory: upload via the CLI, play/seek through a grant, delete, run a full inspection.
4. Decide versioning/lifecycle, backup/restore and the production approach separately.
