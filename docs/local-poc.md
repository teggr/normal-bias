# First local PoC

For the prepared combined API/web container, deploy4j configuration and SQLite overlap procedure, see [deployment preparation](deployment.md). `GET/HEAD /up` is an additive anonymous, empty readiness endpoint: 200 when the running application's SQLite connection answers a probe, 503 on database access failure. It does not replace online library inspection or change `/api` authentication.

## Build and run

The API requires authentication by default; HTTP is the initial Tailscale transport, with HTTPS enforcement configurable; see [authentication](authentication.md). The commands and unauthenticated curl examples below explicitly use **loopback demo mode** for the current client. Required mode instead uses credentials, advertised action links and scoped audio URLs.

Requires a **Java 25 JDK** for the server and uploader (the optional client still uses JDK 21) (including the compiler) and Maven 3.6.3+. Application and test code are Java; XML/properties/SQL configure the build and database. The optional [web listening client](client-poc.md) is built separately and can be served by this API.

```sh
mvn clean verify
java -jar api/target/normal-bias-api-0.1.4.jar --normalbias.auth.mode=demo
# Another terminal, from the repository root:
java -jar cli/target/normal-bias-cli-0.1.4.jar api/src/test/resources
```

The server binds to `127.0.0.1:8080`. Keep this binding for demo mode; startup rejects non-loopback demo binds. Required mode has server accounts/sessions and accepts HTTP by default (`normalbias.auth.require-https=true` requires direct HTTPS and returns 426 for plain API requests); shared-client login and scoped playback are integrated, while public deployment remains deferred. A separate explicitly opted-in `private-demo` mode permits read-only catalogue/artwork/audio on a literal RFC1918 IPv4 bind, denies account/upload/management routes and is intended only for the isolated LAN phone demo. It does not change loopback-only `demo` or control required-mode transport; see the [authentication guide](authentication.md) and [device helper](local-device-trial.md#authorised-http-phone-demo--2026-11-26). The service uses local SQLite WAL storage. Multiple application instances on the same host may share the complete library directory using the documented operation/worker locks; network-filesystem and multi-host SQLite are unsupported. The repository includes container/deploy4j configuration, but no deployment is performed automatically.

To use a separate test data directory and loopback port:

```sh
java -jar api/target/normal-bias-api-0.1.4.jar --normalbias.auth.mode=demo --server.port=8081 --normalbias.data-dir=/tmp/normal-bias-demo
java -jar cli/target/normal-bias-cli-0.1.4.jar api/src/test/resources http://127.0.0.1:8081
```

The data directory contains `catalogue.sqlite` (plus its WAL/SHM sidecars), `.normal-bias-library.lock`, `music/<sha256>.mp3`, temporary `music/staging/*.part` files and preserved `music/quarantine/` entries. Files and database are ignored by Git. Preserve the database and music together when moving the collection, with the service stopped. Startup runs Flyway migrations and replays pending operations before serving HTTP. Backup/restore is deferred to deployment. See [storage reliability](storage-reliability.md) for upgrade checks, recovery and background online inspection.

## HTTP contract

| Method/path | Behaviour |
| --- | --- |
| `POST /api/tracks?filename=track.mp3` | Raw MP3 body with `Content-Type: audio/mpeg`. New file: 201; identical bytes: 200. JSON track and `Location` header in both cases. Filename defaults to `upload.mp3`. |
| `GET /api/tracks?q=&offset=0&limit=50` | Paginated list/search: `{items, offset, limit, total}`, ordered by creation time then ID; limit 1–200, offset nonnegative. |
| `GET /api/tracks/{id}` | Track JSON, or 404. |
| `PATCH /api/tracks/{id}` | JSON partial edit of title/artist/album; returns updated track, or 404. |
| `DELETE /api/tracks/{id}` | Removes catalogue entry and stored audio; 204 with no body, or 404 (including repeat deletion). |
| `GET /api/tracks/{id}/audio` | Exact stored bytes, `audio/mpeg`, `Content-Length`, `Accept-Ranges: bytes`, SHA-256 ETag. |
| `HEAD /api/tracks/{id}/audio` | Same stream headers without a body. |
| `GET/HEAD /api/tracks/{id}/artwork` | Embedded cover first, then fetched cover as `image/png`; otherwise 404. HEAD omits body. Private `no-cache`, image-content ETag and conditional 304; missing covers use `no-store`. |
| `POST /api/inspections?mode=quick` | Starts a background quick/full check; 202 with run status and Location; 409 if busy. |
| `GET /api/inspections/{id}` | Run state/progress/counts/error; 404 for unknown/evicted runs. |
| `GET /api/inspections/{id}/findings?offset=0&limit=50` | Paginated findings and run state; default 50, maximum 200. |

Track JSON: `id` (lowercase SHA-256 of complete file bytes), `filename` (basename), `title`, nullable `artist`/`album`, `durationMs`, `sizeBytes`, `createdAt` (UTC). ID3v2 is preferred over ID3v1; missing title falls back to filename. Metadata strings are capped at 1024 characters. Artwork is served separately; no image bytes are added to catalogue JSON. Required authentication mode additionally advertises `_links` for permitted actions/navigation, preserves pagination fields, and applies `no-store` response caching. Its audio URLs require an issued grant. No embedded-tag rewriting.

### Embedded covers

Artwork is read on demand from the existing immutable MP3's leading ID3v2 tag, including files imported before this endpoint existed. No reimport, migration, external cover lookup or durable sidecar files are needed. The server reads at most a 16 MiB tag, accepts at most 8 MiB of JPEG/PNG cover data, and checks dimensions before decoding (maximum 4096 per dimension and 16 million pixels). Missing, malformed, unsupported or excessive art returns 404 so clients can use a fallback. A storage I/O failure remains a server failure rather than an invented cover.

Images are resized proportionally to at most 512 pixels on their longest edge, encoded as PNG without source metadata, and cached in a 16-entry in-memory LRU, including missing-art results. Extraction is serialized to bound simultaneous decoding memory and does not hold the upload/deletion monitor. Track existence is checked before serving cached covers, including after deletion. Deleting audio removes its embedded artwork with it. Catalogue edits and exact-file duplicates do not change the cover or original audio. Cache contents disappear on restart and regenerate from the stored MP3.

### Listing, searching and managing tracks

All collection queries use the same page envelope; there is no unbounded get-all operation. Omitting `q`, or providing whitespace, lists all tracks within the page. `total` counts all matching rows before pagination. An offset beyond the end returns an empty `items` array and retains the matching total. This replaces the initial PoC's bare-array list response. Single-track get/upload/edit responses remain track objects. The upload CLI does not consume collection responses.

Search trims `q` (maximum 1024 characters) and matches a case-insensitive literal substring in any of title, artist, album or filename. `%`, `_` and quotes are literal characters. The whole query must match within a field; there is no token splitting, fuzzy matching, relevance ranking or accent folding. Results retain creation-time/ID order. Each page and its total are consistent within the single service instance; separate page requests are not a snapshot if tracks are added, edited or deleted between requests.

SQLite evaluates substring filters over catalogue metadata; audio files are never read for search. A dedicated full-text index is not required by this implementation. The automated scale check uses 14,000 synthetic catalogue entries, exercises common/rare/absent terms and pagination, and prints observed HTTP latency without imposing a hardware-dependent timing assertion. See the verification record for measured results and limits.

Metadata PATCH requires a nonempty JSON object containing only `title`, `artist` and/or `album`. Omitted fields retain their values. Values must be strings or null; strings are trimmed, limited to 1024 characters and reject embedded control characters. Title cannot be blank or null. Null or blank artist/album clears that field. Invalid edits return 400 without changing any fields. Unknown or read-only fields are rejected. Malformed JSON returns 400; unsupported content types return 415.

Edits affect SQLite catalogue metadata only: stored audio, embedded tags, filename, hash ID, duration, size and creation time stay unchanged. Duplicate uploads return the existing edited metadata. Deleting a track removes its audio as well; re-uploading the same MP3 creates it anew using embedded tags. A missing audio file does not prevent deleting its stale row. Upload commits, edits, deletes and recovery use a short cross-process library lock. Audio descriptors open under that lock, then drain without holding it, so a peer deletion cannot invalidate an already-open stream. Counts/page contents remain live projections, not a frozen browsing snapshot.

```sh
curl 'http://127.0.0.1:8080/api/tracks?q=synthetic&offset=0&limit=50'
# Substitute a returned ID. PATCH changes the catalogue; DELETE permanently removes stored audio.
curl -X PATCH -H 'Content-Type: application/json' --data '{"title":"Updated title","artist":null}' http://127.0.0.1:8080/api/tracks/ID
curl -X DELETE http://127.0.0.1:8080/api/tracks/ID
```

```sh
curl -i -H 'Content-Type: audio/mpeg' --data-binary @api/src/test/resources/tone.mp3 'http://127.0.0.1:8080/api/tracks?filename=tone.mp3'
curl 'http://127.0.0.1:8080/api/tracks?limit=10'
# Substitute the returned ID:
curl -i -H 'Range: bytes=0-99' http://127.0.0.1:8080/api/tracks/ID/audio
curl -I http://127.0.0.1:8080/api/tracks/ID/audio
```

Single byte ranges support `bytes=start-end`, `bytes=start-` and `bytes=-suffixLength`. Successful ranges return 206 with `Content-Range`; ends are clamped to file length. Invalid, unsatisfiable and multiple ranges return 416 and `Content-Range: bytes */size`. Multiple-range multipart responses are deliberately unsupported. A matching strong ETag in `If-Range` permits seeking; unmatched validators (including dates) return the full file. Conditional 304 responses are not implemented.

Empty uploads return 400; unsupported content types 415; data without valid MP3 frames 422; oversized bodies 413. The default upload cap is 268435456 bytes (256 MiB), configurable with `--normalbias.max-upload-bytes=...`. Both known-length and chunked bodies are bounded. Parser acceptance is not a full decode/integrity check of every audio frame.

In API 0.1.3, a post-staging size/hash integrity failure returns HTTP 500 with JSON `status: 500`, `code: "upload-integrity-failed"`, a safe `message`, and `_links.api` (`GET /api`); the response is `no-store`. Failed upload metadata/available staged bytes are quarantined and the pending intent cleared, allowing another upload of that content. This additive error detail retains HTTP 500 compatibility with existing clients and does not change authorisation or advertise upload permission. Refresh discovery for currently allowed actions. Version 0.1.3 is released/deployed; older 0.1.2 images retain the old pending-blocker behavior.

## Upload and cancellation semantics

The CLI walks the directory recursively in filesystem traversal order, sequentially uploads regular files with case-insensitive `.mp3` extensions, skips other files and all symlinks, and rejects a symlink root. It does not load the whole collection or whole audio files into memory. Keep the source directory unchanged while uploading; source snapshots and races with local filesystem changes are outside this PoC.

`jbang cli/upload.java DIRECTORY --dry-run` counts subfolders (excluding the root), eligible MP3s and their bytes without authentication, network access, uploads or duplicate checking. Access errors are reported and make the exit code nonzero. See the [authenticated uploader](authentication.md#authenticated-uploader) for interactive owner sign-in and remote use.

Authenticated discovery advertises `check-upload` (`GET /api/uploads/check`) in JSON and an HTTP `Link` header, only to callers with upload permission. The client follows that action with a `sha256` query parameter containing the lowercase 64-character file hash. The response has no body: 200 means a committed track with intact stored audio; 204 means absent or repair needed; malformed/missing hashes return 400. Responses are `no-store`. Anonymous callers and listeners cannot use the action in required mode; upload-only credentials can, without gaining catalogue browsing. Private-demo does not advertise or allow it. The server verifies size and SHA-256 under the existing library-operation lock, rather than treating a stale catalogue row as a valid copy. This costs local disk reads on both sides, but transfers no audio for duplicates.

When advertised, the uploader hashes each file using bounded memory, checks its presence and skips the upload on 200, counting it as a duplicate. Only 204 proceeds to upload. Transient socket/connect failures, timeouts and unexpected connection EOF during this read-only GET receive at most two reported retries, after 1 then 2 seconds; each attempt retains the existing two-minute request timeout. Exhaustion stops the batch without falling back to an unchecked upload. HTTP statuses (including redirects, stale 404 and unexpected responses), TLS and protocol failures are not retried. This policy does not replay upload POSTs, login or other mutations. Cancellation covers local hashing, the in-flight check and retry waits. Servers without the action, including 0.1.1, and unauthenticated loopback demo uploads retain the legacy full-body behavior with an explicit notice. API 0.1.2 introduced preflight without a schema change. Release 0.1.3 packages the CLI retry/continuation changes; the local JBang source update also works with a supporting older server, without deploying it.

HTTP upload failures include elapsed seconds for the current file (including its preflight when used), useful for distinguishing a consistent proxy deadline from file-size limits. Timing alone does not establish a failure's cause.

Progress shows the filename, bytes handed to the HTTP client in roughly 10% steps, then server success/failure, then counts. Bytes handed to the client are not an acknowledgement of durable storage. Upload responses 401/403, 404/405, 429, redirects and 501-599 stop immediately without replaying the mutation. For an upload 500 or transport failure, the file is reported as failed; before sending another file, the CLI rechecks `/api` with the same credential and requires 200 plus unchanged, same-origin advertised upload/check actions. An unavailable/stale recheck stops the batch. Other per-file upload errors are skipped. Three consecutive failed uploads stop traversal; stored/already-present files, including preflight duplicates, reset the streak. Failed files are never automatically replayed and the CLI never clears server operations. API 0.1.3 clears recognised integrity-rejected uploads itself; older 0.1.2 images can retain a pending record needing separately authorised evidence-preserving recovery. Continuing the batch is not proof that storage is healthy.

Check service availability or credentials before rerunning. Exit codes: 0 success, 1 file/access failure (including skipped files), 2 usage/setup failure, 130 programmatic cancellation (Ctrl-C typically also exits 130 on Unix). Authenticated use adds `--token-file=PATH`, accepts literal loopback HTTP or trusted HTTPS including remote hosts, follows the advertised upload action and refuses cross-origin links/redirects. Unauthenticated uploads and HTTP remain literal-loopback-only. See [credential-file setup](authentication.md#authenticated-uploader).

Ctrl-C cancels the in-flight HTTP request and prevents further uploads. Already committed files remain. A request whose full body reached the server may still commit even if its response was lost or cancellation happened just afterward. An interrupted partial body is discarded and never catalogued. Rerunning the directory checks hashes and skips intact existing tracks on supporting authenticated servers; missing files upload from the beginning. This is **not byte-level resume**. A concurrent upload after a preflight miss still deduplicates at commit; a concurrent deletion after a preflight hit can require another run. A preflight hit leaves current catalogue metadata, including edits, unchanged. Different tag bytes make different files even when the audio is the same. Concurrent identical uploads produce one row.

The server stages uploads, validates/parses them, flushes validated bytes and records a durable pending-upload row before moving audio into place. Track insertion and removal of the pending intent commit together. Startup can complete interrupted prepared uploads, checking their size and SHA-256. In current source, missing/size/hash-mismatched prepared bytes without a valid final copy instead record a FAILED quarantine entry, clear that pending intent and continue startup; no invalid track is inserted. An incomplete request body without an intent is discarded; ambiguous files are preserved or quarantined. Re-uploading an existing track repairs missing/corrupt audio without overwriting edited catalogue metadata.

Deletion commits removal of the track row and a deletion intent together before removing audio. If the database transaction fails, audio is untouched. If file removal fails, the intent remains for startup recovery; the request can return 500 even though the row is gone. Startup finishes known deletions and restores recoverable legacy deletion staging instead of blindly discarding it. There is no trash/undo.

These are restart-recovery protocols, not an atomic database/filesystem transaction or a power-loss guarantee. Recognised rejected uploads no longer block recovery, but unsafe paths, unexpected database/filesystem errors and contradictory operation records still stop recovery with evidence retained. Use [online inspection](storage-reliability.md#shared-online-inspection) to check missing, corrupt, orphaned and pending files while the API runs, with paginated findings and optional background hashing. Inspection makes no catalogue/music changes and excludes active uploads. Hash results are revalidated after concurrent mutations.

## Verification

`mvn clean verify` runs Java unit tests and live HTTP integration tests using a random loopback port and a temporary file-backed SQLite catalogue. Tests use only the bundled synthetic MP3 and generated bytes. FFmpeg is not needed to build or test.

See [verification record](verification.md) for observed results from the task environment, including any checks not run.

## Remaining limitations and future work

- No public deployment: server authentication/authorisation and direct TLS are implemented, but client login integration, general quotas and adversarial upload hardening remain. Demo mode is explicitly unauthenticated; loopback defaults do not protect against other local processes.
- No playlists, embedded-tag rewriting or transcoding. The optional local iPhone client has a separate trial guide and verification scope.
- No 30 GB load/performance run, real collection validation, device playback testing or abrupt power-loss testing. Recovery is tested through deterministic interrupted-operation states and restarts.
- mp3agic 0.9.1 is a small pure-Java parser whose upstream is no longer actively maintained. Review parser/dependency maintenance and hardening before expanding beyond trusted local PoC use.
- No general automatic repair/import of ambiguous files or missing source material. Missing/truncated stored files fail streaming until repaired; do not edit storage behind the running service.
- VPS/deploy4j and optional Cloudflare R2 remain future directions, not delivered features.

## Accepted album covers — 2026-11-20

The service automatically looks up missing artwork in the background, including the existing catalogue and later uploads. It preserves embedded/existing fetched covers and original audio/tags. Flyway V3 stores recoverable cover assets/provenance; V4 adds durable checks/retries and the global revision used for passive client refresh. The earlier explicit match/preview/accept API remains compatible but is not exposed by the listening client. Track JSON retains `artworkRevision`; Range streaming and metadata edit contracts are unchanged. See [album-artwork.md](album-artwork.md) for automatic selection, bounded batches, delayed retries, opt-out configuration and API routes.

## Library views (2026-11-20)

`GET /api/library/albums` and `GET /api/library/artists` return `{items, offset, limit, total}` with the existing pagination bounds (default 50, maximum 200). Each item contains `{artist, album, trackCount, trackId}`: `trackId` is a deterministic representative (minimum track ID) for the existing artwork endpoint. Artist rows have an empty album value. Totals count groups, and trackCount counts songs in each group. Empty catalogues return empty pages.

Named albums group by exact catalogue album title across track artists. A single-artist album retains that artist; multiple distinct track artists produce the display label `Various artists`. Missing album titles remain grouped separately by artist rather than collecting unrelated untagged songs. Artists still group by exact track artist. Null and empty metadata share the empty-string key, displayed as Unknown in the client. Case variants remain distinct. Results sort case-insensitively by display artist then album with exact-text ties. These are server-owned live projections: edits/uploads/deletions appear on the next request without a migration or reimport. There is no separate album-artist/release/disc/track-number model yet: unrelated releases with identical titles will also be collected together. Artwork remains the deterministic representative track artwork, without rewriting or sharing accepted artwork between tracks.

Both endpoints accept literal case-insensitive substring `q` (up to 1024 characters): artist name for Artists, artist or album name for Albums. Optional `artist` and `album` select groups by exact value. For Albums, `artist` selects albums containing that performer; `q` matches the title or any member performer. These filters select complete albums: counts, representative artwork and contents include every member, including other performers. Search is applied after grouping, so it cannot shrink a compilation to one song. Existing `GET /api/tracks` additionally accepts exact `artist` and `album` filters combined with `q`; omitted filters preserve existing behaviour, while an explicitly empty value selects missing metadata. Track ordering remains creation time then ID. Names are query parameters and must be URL encoded, including ampersands, percent signs and non-ASCII text.

```sh
curl 'http://127.0.0.1:8080/api/library/artists?limit=25'
curl 'http://127.0.0.1:8080/api/library/albums?artist=Example%20Artist'
curl 'http://127.0.0.1:8080/api/tracks?artist=Example%20Artist&album=Example%20Album'
```

## Alphabetical browsing and index links (2026-11-24)

`GET /api/tracks`, `/api/library/albums` and `/api/library/artists` accept optional `sort=alphabetical`. Without it, their existing ordering remains unchanged. Alphabetical songs sort by title; albums by album name then artist; artists by artist name, with deterministic raw-name/identity ties. Exact case-sensitive group identity is preserved. Comparison strips surrounding whitespace, uses Unicode NFKD decomposition, removes combining marks and lowercases with Locale.ROOT. Names beginning a–z follow A–Z; missing names, numbers, symbols and other initials follow in #. Articles are retained. Flyway V6 introduces generated, indexed sort keys; upload and metadata edits update them automatically without rewriting MP3s. Applied migration scripts remain unchanged.

Discovery (`GET /api`) advertises `songs-alphabetical`, `albums-alphabetical` and `artists-alphabetical` only to callers allowed to listen (and literal-loopback demo mode). Alphabetical collections retain `{items, offset, limit, total}`, add row `initial` and advertise `_links.index` alongside self/next/previous. Group contents links preserve the requested batch limit; artist contents request alphabetical albums, while album contents retain catalogue track order. Browsing links are returned in demo mode too; authenticated item action links remain scoped as before. Existing clients may ignore these additive fields.

Follow the advertised index relation to `GET /api/library/index?view=songs|albums|artists`, with the same `q`, `artist`, optional `album`, and `limit` (1–200, default 25). It returns `{items, total}` with exactly 27 sections A–Z / #. A section has `{initial, count, offset, _links}`. Its GET `jump` link points to the first row of that section, or the next populated section, falling back to the final populated section. `count` is the requested section's count; `offset` and `jump` identify the resolved destination. Empty collections omit jump actions. Filtering/search semantics match the corresponding collection exactly. For example, obtain `/api/tracks?sort=alphabetical&limit=25`, follow `_links.index.href`, then follow the M section's `_links.jump.href` to jump directly without fetching preceding batches.

Alphabet indexes and batches are live queries, not persistent snapshots or permissions grants. Clients refresh the index after jumps and revalidate generation before adopting responses; catalogue mutations can change offsets between requests. Every request still enforces the caller's current listening permission. Invalid view/sort/query lengths or pagination bounds return 400. Default API pagination (50, maximum 200), track identity, immutable audio, authentication and session-local queue remain unchanged.


### Track-to-album navigation — 2026-11-25

Track representations advertise a GET `_links.album` relation to an exact album-filtered group collection, for example `/api/library/albums?album=Example+Album&limit=25`. Named-album contents use `/api/tracks?album=Example+Album&limit=25`, without an artist filter, to include all performers. Missing album titles retain an explicit artist filter on both relations. The returned group supplies the GET `contents` relation for its complete track list, independent of the source song query. Names remain literal and URL encoded. Follow advertised contents/next links rather than constructing a track filter from the display artist.

This is additive: authenticated listeners/owners receive the relation only with listening scope; every group/contents request still enforces current authentication/authorisation. Revoking a session invalidates a previously advertised link. Demo track JSON now also contains this navigation relation under the unchanged literal-loopback-only gate. Both group endpoints accept an optional exact `album` filter, aligned with the existing index/track filters; omitted filters preserve previous behaviour. Existing consumers can ignore the added link. No schema or audio/queue contract changes.


### Artist tracks affordance — 2026-11-26

Artist group representations add GET `_links.tracks` to `/api/tracks?artist=<encoded exact artist>&limit=<batch limit>`, exposing all tracks across the artist's albums in existing catalogue order. Follow its subsequent `next` links for the whole group; the existing artist `contents` relation still opens alphabetical albums. The new relation is available to listening scopes and literal-loopback demo mode; every target request rechecks current access. Missing artist metadata uses the existing empty-string group key. Existing consumers can ignore this additive relation. No schema migration is required; new clients disable Queue artist when an older API omits it.

Transport compatibility (2026-11-26): `/api` and `/api/auth/session` add boolean `httpsRequired` while retaining `authRequired` and discoverable actions. Required authentication now accepts HTTP by default for initial Tailscale hosting. Enable `normalbias.auth.require-https=true` with embedded TLS to restore 426 rejection of plain API requests. Browser cookie names depend on the flag, so switching requires a fresh browser sign-in; see [authentication](authentication.md).


### Compilation album compatibility and rollout — 2026-12-04

This is a semantic API change with unchanged JSON fields and endpoints. Album totals, counts, search results and alphabet offsets now refer to title-based complete albums. Artist album views also open complete albums; the artist `tracks` relation and Queue artist remain restricted to that performer's own songs. `Various artists` is display text, not a track filter or persisted artist. Existing track IDs, files, metadata, authentication, playback grants and database schema are unchanged. Existing imports acquire the grouping on the next query, with no reimport or backfill.

Deploy the server change first, then refresh/rebuild clients that reconstruct an artist/album filter when returning to an album. The included Java client correction preserves complete album navigation when returning from player/queue views. An older server will continue returning split compilations, even with the new client. Release 0.1.4 packages this API and client change; its image is published, but deployment is pending Robin's manual action. The 4 December iPhone acceptance was for an installed build with an unknown source revision, not acceptance of 0.1.4. See [verification](verification.md) for the release and recorded checks. Use a fresh local browser context for browser checks; installed native/PWA clients need their usual app update/cache refresh.
