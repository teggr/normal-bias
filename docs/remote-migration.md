# Migrating a local library to the B2 backend (opt-in, non-production)

Status: **tested against the in-process fake S3 (`FakeS3`) and in one synthetic-media rehearsal against a real B2 test bucket ([below](#real-b2-staging-rehearsal-2026-12-31)); never against a production bucket or personal media.** The B2 backend itself is still a proof; see [remote-media-poc.md](remote-media-poc.md). Local mode remains the default and is untouched by this tool.

## What it does

`dev.normalbias.api.RemoteMigration` copies the audio of an existing **local-mode** library into the bucket and verifies it. It is an operator command, not part of the HTTP API.

- **The catalogue is not copied.** `normalbias.storage.mode=b2` keeps using the same `catalogue.sqlite`, so titles, artists, albums, edits, durations, creation times, artwork selections and accounts are preserved in place. The only thing missing for b2 mode is the objects, which is what this tool provides.
- **Read-only on the source.** SQLite is opened read-only and `music/<id>.mp3` is only read. It never deletes or rewrites local media, never writes the catalogue and never changes the storage mode. (`--execute` creates/locks the `.normal-bias-remote-op-NN.lock` files in the data directory, the same ones b2 mode uses.)
- **Source checked first.** A local file that is missing, not a regular file (symlinks are refused), or whose size or SHA-256 differs from the catalogue content ID is reported as `SOURCE_INVALID` and is never uploaded.
- **Idempotent upload.** An object that already exists is not sent again. A missing object is `PUT` (signed payload SHA-256 plus `x-amz-meta-nb-sha256`, as in the service).
- **Verified before ready.** Every track, whether just uploaded or already there, is checked by `HEAD` (size and hash metadata) and then **read back and hashed** against its content ID. Only then is it counted as verified. The tool exits 0 and prints `READY` only if every track is verified.
- **Never overwrites silently.** An existing object that fails verification is reported as `MISMATCH` and left alone. `--replace-mismatched` re-uploads it (B2 keeps the old version).
- **Resume and retry.** A single `PUT` is atomic, so an interruption leaves an object either complete or absent. Run `--execute` again: verified objects are not re-sent (they are read back again to verify, which costs egress) and failed ones are retried. After 5 consecutive failures (for example an outage) the remaining tracks are reported `NOT_ATTEMPTED` and the run stops instead of hammering the bucket.
- **Coordination.** Each track is processed under the service's per-track file lock, so a running b2-mode instance on the same host cannot race it (`BUSY` means run again). Stopping the service is still the simplest way to migrate.

## Usage

Build as usual (`mvn clean verify`), then, from the repository root:

```sh
export NORMALBIAS_STORAGE_B2_ENDPOINT=https://s3.<region>.backblazeb2.com
export NORMALBIAS_STORAGE_B2_REGION=<region>
export NORMALBIAS_STORAGE_B2_BUCKET=<private bucket>
export NORMALBIAS_STORAGE_B2_KEY_ID=...            # supply at runtime; never commit
export NORMALBIAS_STORAGE_B2_APPLICATION_KEY=...
# optional: NORMALBIAS_STORAGE_B2_PREFIX (default audio/), NORMALBIAS_STORAGE_B2_TIMEOUT_SECONDS

TOOL="java -cp api/target/normal-bias-api-0.1.4.jar -Dloader.main=dev.normalbias.api.RemoteMigration org.springframework.boot.loader.launch.PropertiesLauncher"

$TOOL --dry-run --data-dir ./data                              # 1. preview
$TOOL --execute --data-dir ./data --report ./migration.jsonl   # 2. upload + verify
$TOOL --execute --data-dir ./data                              # 3. repeat after any failure; it is safe
```

Exactly one of `--dry-run` or `--execute` is required; there is no default. Options: `--data-dir DIR` (default `./data`), `--replace-mismatched`, `--report FILE` (JSON Lines, must not be inside the library's `music/` directory). Credentials are read from the environment, never from arguments. Use the same prefix here as the service will use.

**Dry run** reads the local library (including hashing every local file) and sends only `HEAD` requests: no uploads, downloads, deletes or locks. Without an endpoint configured it checks the local library only (`UNCHECKED`). `PRESENT` means size and hash metadata match; the bytes are only proven by `--execute`.

**Progress and result.** One line per track, `[n/total] <id prefix> <OUTCOME> <title> <size> - <detail>`, then a summary and a final `READY` / `NOT READY` line (dry run: whether the preview found problems). Outcomes: `UPLOADED`, `ALREADY_PRESENT` (verified), `REPLACED`, `WOULD_UPLOAD`, `PRESENT`, `UNCHECKED` (dry run), and the problems `MISMATCH`, `SOURCE_INVALID`, `BUSY`, `FAILED`, `NOT_ATTEMPTED`. Exit code: 0 success, 1 problems or not ready, 2 usage or configuration error. Local `pending_uploads`/`pending_deletions` rows are printed as `BLOCKER`s and prevent `READY`: start the service in local mode once so it replays them.

**Report.** `--report` writes one JSON line per track (`id`, `filename`, `title`, `artist`, `album`, `durationMs`, `sizeBytes`, `createdAt`, `outcome`, `detail`), flushed as it goes, so it is a metadata manifest and evidence even if the run is interrupted. It is overwritten on each run. Console output replaces control characters in titles; the report is raw JSON.

## Switching to b2 mode (manual, after READY)

1. Stop the local-mode service. Keep `catalogue.sqlite` and `music/` exactly as they are: they remain your only independent copy (there is no bucket backup).
2. Start with the **same** data directory and `NORMALBIAS_STORAGE_MODE=b2` plus the same bucket, prefix and credentials. Run a full inspection (`POST /api/inspections?mode=full`) and play a few tracks.
3. To go back, stop the service and start it in local mode again; the local files are still there. Tracks uploaded in b2 mode afterwards exist only in the bucket, and tracks uploaded in local mode after a migration are not in the bucket: re-run the tool before the next switch.

## Limitations

- Real B2 coverage is limited to the small synthetic rehearsal below; no personal media was used. Costs (storage, transactions, egress for read-back) are unmeasured.
- Single-`PUT` objects only, bounded by the service's `max-upload-bytes`; no multipart. Sequential, one object at a time.
- Re-runs re-download every object to verify it; there is no local journal of verified objects.
- **Embedded artwork** keeps working in remote mode: the API reads only the ID3v2 tag from the migrated object with ranged requests (bounded, through the private adapter; no direct URLs) and applies the same normalisation, caching and authorisation. Fetched album covers stored in SQLite are unchanged. After migrating, spot-check one track with a known cover.
- A corrupt object left by a failed upload is not deleted; it shows as `MISMATCH` next time and needs `--replace-mismatched`.
- No backup/restore, no removal of old B2 versions, and no automatic mode switch.

## Real B2 staging rehearsal (2026-12-31)

Synthetic media only, a non-production test bucket and keys supplied by the owner. Nothing was deleted, overwritten or deployed; the staged objects remain in the bucket (B2 deletion would only add hide markers).

**Safe procedure** (uses a throwaway directory, never `./data`):

1. Generate synthetic MP3s: repeat `api/src/test/resources/tone.mp3` bytes (and optionally prepend an ID3v2 tag with title/artist/album and a small generated PNG `APIC` frame) so each file hashes differently.
2. Seed a disposable local library: start `java -jar api/target/normal-bias-api-0.1.4.jar --normalbias.auth.mode=demo --server.address=127.0.0.1 --server.port=PORT --normalbias.data-dir=/tmp/rehearsal/source-library`, upload with `java -jar cli/target/normal-bias-cli-0.1.4.jar SYNTH_DIR http://127.0.0.1:PORT`, then stop it. Keep this directory as the retained source (make `music/` read-only).
3. In a shell where the four non-secret variables and `NORMALBIAS_STORAGE_B2_KEY_ID` / `NORMALBIAS_STORAGE_B2_APPLICATION_KEY` are exported (keys entered with hidden prompts; check them only with `[ -n "${VAR+x}" ]`, never print them), set `NORMALBIAS_STORAGE_B2_PREFIX=staging-rehearsal-YYYYMMDD/` and run the tool from [Usage](#usage) with `--dry-run`, then `--execute --report FILE`, then `--execute` again (expect `ALREADY_PRESENT`).
4. Independent check, keeping credentials out of argv: `printf 'user = "%s:%s"\n' "$KEY_ID" "$APP_KEY" | curl -sS -K - --aws-sigv4 aws:amz:REGION:s3 "$ENDPOINT/$BUCKET?list-type=2&prefix=PREFIX"`, and the same for `HEAD`/`GET` of each `PREFIX<sha256>.mp3` (size, `x-amz-meta-nb-sha256`, SHA-256 of the body).
5. Playback: copy only `catalogue.sqlite` into a new data dir, start the service with `NORMALBIAS_STORAGE_MODE=b2` plus the same bucket/prefix on `--server.address=127.0.0.1` (required auth mode, plain HTTP), create a synthetic owner with `admin bootstrap owner --password-stdin` (pipe **one** line; two lines produced a password that did not match), sign in at `POST /api/auth/device-sessions`, request `POST /api/tracks/{id}/playback-grants` and exercise audio (`200`, `206` ranges, `416`, `HEAD`), unauthorized requests and `/api/tracks/{id}/artwork`; run `POST /api/inspections?mode=full`.
6. Restore: copy the retained source (catalogue and `music/`) into a clean directory, repeat step 3 with `staging-restore-YYYYMMDD/`, delete the local `music/*.mp3` from the clean directory, and repeat steps 4 and 5 against the restore prefix so every byte comes from B2.

**Results (3 synthetic tracks: 347.4 KiB with embedded PNG cover, 169.7 KiB tagged, 8.5 KiB plain; endpoint `s3.eu-central-003.backblazeb2.com`, region `eu-central-003`, JDK 25):**

- Dry run on `staging-rehearsal-20261231/`: 3 `WOULD_UPLOAD`, exit 0. Execute: 3 `UPLOADED`, `READY`, exit 0. Re-run: 3 `ALREADY_PRESENT`, `READY`.
- Independent signed list/`HEAD`/`GET`: 3 keys, sizes 355693/173813/8686, all `x-amz-meta-nb-sha256` and body SHA-256 equal the content IDs, `Content-Type: audio/mpeg`.
- b2-mode service with no local audio: full playback of all 3 tracks byte-identical to the synthetic sources; ranges `0-99`, `1000-1999`, `300000-`, `-500`, `355000-999999` returned 206 with correct `Content-Range` and matching bytes; `999999999-` returned 416 `bytes */355693`; `HEAD` 200 with `Accept-Ranges`.
- Unauthorized: list/audio/artwork without credentials 401; bearer without a grant 403; bogus grant 401; a grant for one track on another 401; a grant on artwork 401.
- Embedded artwork: the long track returned a 96x96 PNG (200); the two tracks without a cover returned 404. Full inspection: `COMPLETED`, 3 scanned, no findings.
- Restore into a clean directory under `staging-restore-20261231/`: dry run 3 `WOULD_UPLOAD`, execute 3 `UPLOADED` and `READY`; independent hash check, service playback/range/artwork checks and full inspection repeated identically with the local audio removed.

**Limits:** only a tiny single-`PUT` data set; the key's scope (for example whether it permits deletes or version listing) was not examined; versioning/lifecycle/retention, `ListObjectVersions`, multipart, rate limits, latency and cost were not tested; the service ran on loopback HTTP, not a deployed host. The staged and restored objects were intentionally left in place.
