# Server accounts, sessions and playback URLs

## HTTP over Tailscale — current default, authorised 2026-11-26

Robin selected Tailscale for initial hosting and requested HTTP as the default for now. `normalbias.auth.mode=required` still requires accounts, owner/listener permissions, CSRF for browser mutations and server-issued track-scoped playback grants. `normalbias.auth.require-https=false` is now the default; set it to `true` to restore direct-HTTPS enforcement (plain `/api` returns 426). This flag does not configure TLS: also enable Spring Boot TLS and supply a trusted certificate when choosing HTTPS.

Example private configuration for a host already joined to the intended tailnet:

```properties
server.address=100.101.102.103
server.port=8080
server.ssl.enabled=false
normalbias.auth.mode=required
normalbias.auth.require-https=false
normalbias.data-dir=/ABSOLUTE/PRIVATE/PATH/library
spring.web.resources.static-locations=file:/ABSOLUTE/PATH/client/target/web/
```

Replace the example bind with the host's actual Tailscale IPv4 address. Build API/web assets using the usual Java 21 commands, then start with `java -jar api/target/normal-bias-api-0.1.4.jar --spring.config.additional-location=file:/PRIVATE/PATH/server.properties`. On tailnet clients open `http://TAILSCALE_IPV4:8080` or the host's MagicDNS name at that port. Keep exposure confined to the intended tailnet with its access policy; this setting does not install/configure Tailscale or validate VPN membership. The existing loopback bind remains the default when no address is configured. [Tailscale encrypts node-to-node traffic](https://tailscale.com/docs/how-to/set-up-https-certificates); HTTP itself provides no encryption outside that tunnel.

HTTP mode uses persistent `NormalBias-Session` and `NormalBias-Csrf` cookies (HttpOnly, SameSite=Lax, Path=/, without Secure). HTTPS enforcement uses the existing Secure `__Host-NormalBias-*` names. Changing the flag switches cookie namespaces, requiring a fresh browser sign-in; inactive cookies do not authenticate the other mode. Native bearer credentials remain origin-scoped in secure storage. Browser API/audio remain same-origin. HTTP on a tailnet hostname is not a browser secure context, so service-worker/PWA installation and offline-shell behaviour are not promised; normal browser listening is the initial route.

Discovery adds `httpsRequired` alongside `authRequired`; existing action links remain authoritative. The shared client accepts strict HTTP or HTTPS origins and follows server-advertised actions. Invitation/reset fragment links can use either scheme but must match the selected origin exactly. TLS certificate checks remain active for HTTPS. The iPhone helper accepts literal Tailscale IPv4 (`100.64.0.0/10`) in addition to its existing private addresses, with a host-specific HTTP ATS exception; arbitrary MagicDNS build defaults and runtime HTTP hosts outside the built exception are not established by this change. Rebuild/reinstall for the chosen HTTP host before physical acceptance. No retained service, phone installation, VPN configuration or public deployment is performed by this source change.

## Opt-in private HTTP listening demo — authorised 2026-11-26

Robin requested an HTTP iPhone demo. A separate `normalbias.auth.mode=private-demo` mode implements this purpose: it requires an explicit literal RFC1918 IPv4 `server.address`, advertises listening discovery with `authRequired=false`, and permits catalogue/group/index/artwork/audio GET plus audio/artwork HEAD. Audio uses the existing direct demo stream with Range support. Login/account/grant endpoints, uploads, mutations, inspection and artwork-management requests are denied; no password/session flow is supported in this demo mode. Anyone able to reach this private endpoint can read its demo catalogue/audio. Required authentication now supports the configurable transport described above; existing `demo` mode still refuses non-loopback binds. Public/wildcard/DNS/link-local/ambiguous bind addresses are rejected for `private-demo`.

The updated `client/demo-device-api.sh` seeds an isolated temporary library through loopback `demo`, stops that single writer, then serves it on the selected private address using read-only `private-demo`. Set an explicit HTTP `NORMALBIAS_API_ORIGIN`; optional `NORMALBIAS_DEMO_MUSIC_DIR` adds MP3s through the existing loopback uploader before switching modes. No personal library/database is reused. The supervisor removes this temporary library on exit, leaving source files unchanged. Do not use this route to verify authentication, private credential transport or deployment security.

**Operational status:** Robin explicitly confirmed unencrypted, unauthenticated read-only LAN access on 2026-11-26, resolving the initial automatic-approval block. The separate demo is running at `http://192.168.1.38:18447` with 26 tracks (24 Uploads tracks plus two synthetic clips); the matching signed iPhone app is installed/launched. HTTPS 18445 remains on the original process, configuration, library and credentials. Host transport/browser playback checks pass, and Device Hub confirms the phone opens the populated HTTP Library. Robin confirmed the later-row artwork fix; authenticated physical playback/interruption and device-audio recording remain separate. The subsequent signed-in simulator acceptance passed remembered sign-in, real grant renewal, reconnect and revocation with verified simulator audio. The helper uses a temporary library removed when its supervisor stops, so keep it running for the trial.

Implemented server milestone, 2026-11-23. The API now uses Spring Security (7.2.1 since the Spring Boot 4.2.1 upgrade of 2027-01-02; originally 6.5.11 under Spring Boot 3.5.16), with SQLite as the source of truth for accounts, credential validity and allowed actions. The Java/Maven stack, loopback default binding are unchanged; same-host instances share SQLite under operation locks.

The shared web/iPhone client now integrates login, remembered sessions, logout and scoped playback renewal. The private HTTPS trial uses synthetic accounts/music; no physical phone install or retained-library migration is included.

## Defaults and compatibility

- `normalbias.auth.mode=required` is the default. HTTP is accepted by default. With `normalbias.auth.require-https=true`, every `/api` request requires real HTTPS and plain HTTP returns **426**. Forwarded TLS headers are ignored by default. The public app shell contains no library data. Anonymous access is limited to authentication discovery and credential/one-time-token flows.
- Owners manage music, storage and artwork operations. Invited listeners browse/search/read artwork and request playback URLs. Upload credentials can discover their upload/check-upload actions, check exact-file presence and upload; they cannot browse, play, edit, delete, change passwords or inspect storage.
- `normalbias.auth.mode=demo` explicitly restores the earlier unauthenticated API for local demos/tests. Startup rejects this mode unless `server.address` is the literal loopback `127.0.0.1`, `::1` or `[::1]`. Account/session/grant endpoints and the admin socket are disabled in this mode. Never use it for a private-interface or public bind.
- In required mode track/song/album/artist responses add `_links` without removing existing data/pagination fields. Audio **always requires a playback grant**, even if a browser cookie or bearer session is present. Current clients discover playback grants; older direct-URL clients must be upgraded. Demo responses retain direct audio behaviour and include additive navigation links where documented.
- Account administration currently requires a Unix-like host (tested macOS). No network administration endpoint, public registration, email delivery or external identity provider is added. Use root-mounted `/api` links; reverse-proxy deployment/prefix configuration is not delivered.

## Start a private HTTPS service

Build with Java 21 using `mvn clean verify`. Configure Spring Boot's embedded TLS through a **local, ignored, owner-readable configuration file**. Example content (replace placeholders locally; never commit passwords, private keys or the file):

```properties
server.address=127.0.0.1
server.port=8443
server.ssl.enabled=true
server.ssl.key-store=file:/ABSOLUTE/PRIVATE/PATH/development.p12
server.ssl.key-store-password=YOUR_LOCAL_KEYSTORE_PASSWORD
normalbias.data-dir=/ABSOLUTE/PRIVATE/PATH/library
normalbias.auth.mode=required
normalbias.auth.require-https=true
```

Use a certificate trusted by the client with a SAN matching the development host/IP. Keep its private key/configuration and data directory owner-only. For a local synthetic trial, Java's keytool can create a short-lived development certificate and export its public certificate; leave the store-password argument off so keytool prompts securely:

```sh
keytool -genkeypair -alias normalbias -keyalg RSA -keysize 2048 \
  -storetype PKCS12 -keystore /PRIVATE/PATH/development.p12 \
  -dname CN=localhost -ext SAN=dns:localhost,ip:127.0.0.1 -validity 2
keytool -exportcert -rfc -alias normalbias \
  -keystore /PRIVATE/PATH/development.p12 -file /PRIVATE/PATH/development.crt
java -jar api/target/normal-bias-api-0.1.4.jar \
  --spring.config.additional-location=file:/PRIVATE/PATH/server.properties
```

Trust the exported public certificate explicitly in test clients, for example `curl --cacert /PRIVATE/PATH/development.crt https://127.0.0.1:8443/api`. Do not disable certificate or hostname validation. The uploader uses the JVM trust configuration; a private development CA/public-certificate truststore must be configured there if it is not already trusted. Never put a private keystore/account password in command arguments. This setup is not a deployment or permission to expose the API publicly.

## Local administration

Start the API first, then run commands against the **same data directory** from another terminal:

```sh
java -jar api/target/normal-bias-api-0.1.4.jar admin bootstrap owner --data-dir=/PRIVATE/PATH/library
java -jar api/target/normal-bias-api-0.1.4.jar admin invite --data-dir=/PRIVATE/PATH/library
java -jar api/target/normal-bias-api-0.1.4.jar admin users --data-dir=/PRIVATE/PATH/library --offset=0 --limit=50
java -jar api/target/normal-bias-api-0.1.4.jar admin sessions listener --data-dir=/PRIVATE/PATH/library --offset=0 --limit=50
java -jar api/target/normal-bias-api-0.1.4.jar admin revoke SESSION_ID --data-dir=/PRIVATE/PATH/library
java -jar api/target/normal-bias-api-0.1.4.jar admin revoke-link LINK_ID --data-dir=/PRIVATE/PATH/library
java -jar api/target/normal-bias-api-0.1.4.jar admin reset listener --data-dir=/PRIVATE/PATH/library
java -jar api/target/normal-bias-api-0.1.4.jar admin disable listener --data-dir=/PRIVATE/PATH/library
java -jar api/target/normal-bias-api-0.1.4.jar admin enable listener --data-dir=/PRIVATE/PATH/library
java -jar api/target/normal-bias-api-0.1.4.jar admin recover-owner owner --data-dir=/PRIVATE/PATH/library
```

Bootstrap/recovery prompt for password and confirmation. Non-interactive callers may use `--password-stdin` with a protected input stream; passwords are never positional arguments. Bootstrap refuses to create a second owner. Usernames are case-insensitive, normalized to lowercase, and consist of 3–64 ASCII letters/digits/dots/underscores/hyphens, starting with a letter or digit. Passwords require 12–256 Java string characters with at least 12 code points, supporting Unicode without bcrypt truncation; there is no arbitrary composition rule. They use versioned PBKDF2-HMAC-SHA256 hashes, 16-byte random salts and 600,000 iterations, through Spring Security PasswordEncoder.

Commands connect to an owner-only Unix socket under `/tmp/normalbias-admin-<canonical data-path hash>/`, with directory mode **0700** and socket mode **0600**. Each instance creates a unique `control-<instance suffix>.sock`; commands select a live local socket and stale peers are skipped. One instance never replaces or removes another's socket. Commands call the running service and its SQLite transactions; they do not start another application server. Keep the API and commands under the same OS user. In containers, run commands with `docker exec` inside the active container, sharing its `/tmp` namespace. The socket disappears on normal shutdown. Do not delete active lock/socket files.

Invitation/reset commands return a one-time secret, link ID, kind and expiry **once**. Treat that output as a credential and share it only with the intended listener. Invitations last **24 hours**; password resets last **one hour**. A replacement reset consumes previous resets for the same account. `revoke-link` consumes a link by its non-secret ID. The shared client provides inspection and completion screens. Add `--app-origin=https://HOST:PORT` to `admin invite` or `admin reset USERNAME` to receive an additive `shareLink` field alongside the existing token/ID/kind/expiry fields. The supplied value must be a bare HTTP or HTTPS origin (no trailing slash, path, userinfo, query or fragment). It is an explicit operator choice, never inferred from a request or persisted as server policy. Existing commands without the option keep their output contract.

```sh
java -jar api/target/normal-bias-api-0.1.4.jar admin invite \
  --data-dir=/PRIVATE/PATH/library --app-origin=https://HOST:PORT
java -jar api/target/normal-bias-api-0.1.4.jar admin reset listener \
  --data-dir=/PRIVATE/PATH/library --app-origin=https://HOST:PORT
```

Share only the returned link with the intended recipient. Links use `https://HOST:PORT/#invite=TOKEN` or `/#reset=TOKEN`; the fragment does not reach the HTTP server. The early browser bootstrap removes it from the current history entry before framework startup and Java consumes the transient value. Refreshing loses an uncompleted link; reopen the original link. Do not log, screenshot or persist one-time tokens. No email delivery, universal links or public account-management UI is added.

Account disable, password reset/change and local owner recovery revoke affected credentials and outstanding reset links. Re-enabling an account does not revive its revoked credentials. The owner cannot be disabled through the listener command. User/session collections are paginated (default 50, maximum 200) and omit password/token hashes. No command lists an existing raw session/upload token.

## Session and action API

Begin at **`GET /api`**. Discover named relations under `_links`; each action has `{href, method}`. Follow the returned same-origin targets and use the specified method. Server policy computes links from scope/current state and rechecks every request. A missing link is not the security boundary; directly calling a forbidden operation still fails. Do not infer authority from the displayed role.

| Endpoint | Request / result |
| --- | --- |
| `GET /api` or `/api/auth/session` | Authentication state, account/session metadata and permitted navigation/actions. Anonymous/browser responses include `csrfToken` and `csrfHeader`. No raw existing credential is returned. |
| `POST /api/auth/browser-sessions` | JSON `{username,password}` plus discovery CSRF header/cookie. Creates a persistent Secure/HttpOnly/SameSite=Lax `__Host-NormalBias-Session` cookie. Refresh discovery after login for the rotated CSRF token. |
| `POST /api/auth/device-sessions` | JSON `{username,password}`. Returns a new opaque `token`, `tokenType: Bearer`, expiry metadata and session link; creates no browser cookie. Explicit JSON credentials, not ambient-cookie authentication. |
| `DELETE /api/auth/session` | Revoke the current browser/device session and its playback access. Browser requests require the advertised CSRF header. |
| `POST /api/auth/password` | JSON `{currentPassword,newPassword}`; revoke all account credentials/reset links and require fresh sign-in. Browser requests require CSRF. |
| `POST /api/auth/invitations/inspect` | JSON `{token}`; valid unused invitation returns expiry and an `accept` relation. Missing, consumed, revoked or expired links return 404 without an accept action. |
| `POST /api/auth/invitations/accept` | JSON `{token,username,password}`; atomically create a LISTENER and consume the token. Does not sign in automatically. |
| `POST /api/auth/resets/inspect` | JSON `{token}`; valid reset returns expiry and a `complete` relation. |
| `POST /api/auth/resets/complete` | JSON `{token,password}`; atomically consume reset, replace password and revoke credentials/other reset links. Does not sign in automatically. |
| `POST /api/tracks/{id}/playback-grants` | Authenticated listening session; returns expiry and an `audio` relation whose URL carries only the scoped grant. Browser requests require CSRF. |

POST bodies for authentication endpoints use `application/json` and are limited to **16 KiB**, including chunked requests. Successful authentication/completion/grant responses currently return 200. Invalid credentials return generic **401**, insufficient scope or invalid/missing browser CSRF **403**, conflicting state/username **409**, and throttled login **429** with a conservative 900-second Retry-After. Rate limits are durable: five failed attempts per normalized username and twenty per direct peer address in a 15-minute window. Unknown and disabled accounts use the same login error. No login redirects, default password, server-generated public user or public owner-claim endpoint exists.

Browser credentials live in protected cookies; CSRF uses a separate Secure/HttpOnly cookie, with the request token/header name obtained from discovery. Bearer sessions use `Authorization: Bearer <token>` and do not depend on cookies/CSRF for their mutations. Do not put account/device credentials in query strings, localStorage or generated app assets. Authenticated discovery also advertises the uploader through an HTTP `Link` header, using the same policy as its JSON relation.

Sessions persist across app/browser and API restarts. SQLite stores only SHA-256 hashes of random 256-bit opaque credentials, plus type/account/creation/last-use/revocation/expiry metadata. The server checks current account/session state on every request. Valid use extends the **90-day idle** deadline, capped by the **365-day absolute** deadline since sign-in. It never extends the latter. Browser cookie expiry is refreshed consistently; browser privacy/storage clearing may end access earlier. Expired cookies are cleared and do not block a fresh login/recovery flow. No servlet HttpSession or in-memory security context is authoritative between requests.

## Scoped playback URLs

Tracks advertise `playback-grant`; request it, then pass the returned `audio.href` unchanged to the platform media player. A grant lasts **two minutes**, is restricted to one track's **GET/HEAD audio** endpoint, allows repeated Range requests and is bound to a valid, enabled parent account/session. Only token hashes are persisted. Restart does not reset expiry or undo revocation. It grants no catalogue, artwork, upload, edit or inspection access, and works without exposing the parent credential to the media adapter.

Every new audio/HEAD/Range request revalidates grant expiry and parent validity. Logout, password changes, disable and revocation block future requests immediately. A response already opened may finish; bytes already buffered cannot be retracted. Do not assume that a player continuing buffered audio establishes that an expired grant remains valid.

Responses are `no-store` in required mode, including artwork/conditional responses, and send a no-referrer policy. Playback URLs are bearer secrets: do not log request query strings, capture them in analytics, paste them into third-party tooling or cache them in a service worker. Access logging is off by default. Grant URLs must be renewed after expiry/long pauses; the shared listening client preserves position and paused/playing intent during renewal. Server expiry/revocation checks already enforce the boundary.

Track representations advertise `self`, `artwork`, `playback-grant`, and owner-only `edit`/`delete`. Collections advertise current/next/previous links when those pages exist; album/artist rows link to their contents. The owner entry point advertises starting an inspection only when none is running, otherwise its current status link. An action advertised just before state/permission changes can become stale; handle 401/403/409 by refreshing the relevant state, not blindly replaying a mutation.

## Authenticated uploader

Run the uploader from your laptop with JBang and Java 21. From the repository root in an interactive terminal, replace the example folder and endpoint:

```powershell
jbang cli\upload.java "C:\PATH\TO\MUSIC" --dry-run
jbang cli\upload.java "C:\PATH\TO\MUSIC" https://music.rebelcraft.dev
```

The dry run counts subfolders (excluding the root), eligible MP3 files and their bytes. It does not contact the server, check for duplicates or upload anything; access errors are reported. The actual remote upload prompts for your owner username and password without echoing the password. Alternatively supply `--username=owner` to skip the username prompt. For an authenticated literal-loopback endpoint, explicitly supply `--username=owner`; without it, loopback retains the existing unauthenticated demo behavior. No SSH, deploy4j, token file or container access is needed for these operations. The existing server must already have an owner account, and the laptop must be able to reach its HTTPS endpoint.

The uploader discovers the server's advertised device-login and upload actions, keeps its bearer session in memory, and requests sign-out when the run finishes, including after upload errors. A forced termination, interrupted connection or failed sign-out can leave a session active; failures are reported and an administrator can revoke the session. A listener account cannot upload. Passwords are never accepted as command-line arguments.

An explicit sign-in 401 means credentials were rejected; check the account password for that endpoint before retrying. Sign-in 429 means rate limiting: wait before retrying. Neither rejection starts uploading or warrants an uncertain-session warning. Transport errors or malformed responses after a login request can still leave the outcome unknown.

Before an authenticated upload, the uploader follows the advertised `check-upload` action when available: it streams each local MP3 through SHA-256, asks the server about that hash, and prints `Already present (skipped upload)` without transferring audio for an existing intact copy. Rerunning the same command therefore uploads only missing files; each run still reads the local files, and the server verifies its stored copies. No local checkpoint or filename-based guess is used. Missing/corrupt server audio is eligible for upload and the existing repair behavior is preserved. Keep source files unchanged during the run.

The JVM must trust the server certificate and its hostname. Remote HTTP and unauthenticated remote uploads are rejected; literal-loopback HTTP/HTTPS remain supported. Origins cannot contain userinfo, paths, query strings or fragments. Redirects and cross-origin advertised actions are refused. MP3s are streamed sequentially. Upload responses 401/403, 404/405, 429, redirects and 501-599 stop the batch immediately. An upload 500 or dropped upload connection counts as a failed file, without replaying that POST: the CLI rechecks discovery with the same credential and continues only if the same trusted upload/check actions are still advertised. A failed/stale recheck stops the batch. Other per-file upload responses are also reported and skipped. Three consecutive failed uploads stop traversal; a stored/already-present file (including a duplicate preflight hit) resets the streak. Failed files remain in the final failure count and cause exit 1 even when later files succeed.

Read-only duplicate checks retry transient socket/connect failures, timeouts and unexpected connection EOF at most twice, waiting 1 then 2 seconds and reporting each retry. Exhausted checks stop the batch without uploading unchecked files. HTTP error/redirect/unexpected statuses, TLS and protocol failures are not retried; upload POSTs, login and other mutations are never replayed by this policy. `Ctrl-C` stops hashing/in-flight checks, retry waits, upload-access rechecks and further uploads; already committed tracks remain. A dry-run count is not a prediction of new tracks because it does not contact the server. The CLI never removes server pending operations. API 0.1.3 records recognised integrity rejections as FAILED, quarantines evidence and clears their pending intent, so that content can be uploaded again without a restart; the request still fails with HTTP 500. Older 0.1.2 images retain their former blocking behavior and may need separately authorised evidence-preserving cleanup. Successful discovery does not establish healthy storage or resolve the corruption cause.

Compatibility: server 0.1.2 introduced `check-upload`; the last documented deployed server is 0.1.3, which additionally contains failed-upload containment and the resilient CLI. The 0.1.4 image is published but awaits Robin's deployment; the live server was not rechecked during that release. Older servers such as 0.1.1, and unauthenticated loopback demo uploads, keep the whole-file upload behavior with an explicit notice; exact duplicates still return the existing track. The same JBang command uses preflight automatically when advertised.

The older `--token-file=PATH` option remains available for an existing scoped upload credential; it cannot be combined with `--username` or `--dry-run`. Its file must be regular and non-symlink: POSIX group/other permissions must be absent; on Windows its ACL must not grant access to anyone other than the file owner. Filesystems without a supported permission model are rejected. The packaged CLI JAR remains an alternative to JBang.

The actual host import and backup/restore remain unverified; verify a recoverable backup before importing a full collection.

## Listening clients

Endpoint checks now gate credential entry with a checking/tick/cross state and six-second discovery deadline. Address edits cancel old discovery/readiness and clear the password; stale replies cannot enable sign-in. This is shared-client presentation/transport recovery only: every API request still enforces server authorisation, and successful discovery grants no permission. See the client guide for keyboard progression and actionable failure states.

The shared Java client starts with `GET /api`. Anonymous required-mode responses show login; authenticated responses open a fresh library/queue. Method-checked rooted links on the configured origin supply login, collections, artwork and grants. Redirects and foreign/ambiguous action URLs are refused before credentials are attached. Track play/enqueue requires an advertised playback-grant action. The server still enforces permission on every request. Discovery additionally advertises `artwork-revision`; groups advertise representative `artwork` links.

**Web:** serve the generated `client/target/web/` through `spring.web.resources.static-locations=file:/ABSOLUTE/PATH/client/target/web/` on the same API origin, then sign in with an existing account. Persistent HttpOnly/SameSite cookies (Secure when HTTPS enforcement is enabled) restore sign-in on reload. The client never persists passwords or parent session tokens. Login rotates CSRF; discovery supplies a new masked token before mutations. Ordinary catalogue reads preserve it. Servlet session handling is disabled because SQLite authentication is resolved afresh on each request; reads must not invoke a new-login CSRF strategy.

**Service selection:** the shared landing/sign-in page includes Service address, Username and Password. Native clients remember one successfully discovered HTTP or HTTPS service in local preferences, ahead of the bundled default; secure credentials remain keyed by origin. Browser service selection opens the selected service’s hosted app before credentials are collected. Retry connection restores sessions without a password; connectivity failures retain existing credentials. See [client connection guidance](client-poc.md#service-connection-and-sign-in) for address validation and first-use behaviour.

**iPhone trial build default:** set `NORMALBIAS_API_ORIGIN=http://TAILSCALE_IPV4:PORT` for initial tailnet hosting (or `https://PRIVATE_IPV4:PORT` for the TLS trial), then run `./client/build-ios-trial.sh` with Java 21. HTTPS loopback `https://127.0.0.1:PORT` is accepted for Apple's simulator. The certificate must already be trusted by the client and match the address; no TLS bypass is bundled. HTTPS builds add the Local Network description without an insecure ATS exception. The explicit resource is the initial fallback when no service has been selected locally, including when Apple's simulator reports `CN.isSimulator() == true`. Device login supplies a bearer credential for Java API/artwork calls; SecureStorage remembers it (Keychain in the signed simulator trial). Passwords and parent credentials never enter media URLs; secrets never fall back to ordinary preferences.

**Playback:** obtain a two-minute grant through the track's action before opening media. After 90 seconds since opening, resume/seek conservatively requests a fresh grant and reopens at the latest requested position, retaining queue and playing/paused intent. That local age only suggests renewal; the server decides validity. An already-open stream may continue. A failed stream gets one automatic grant/reopen attempt, keeping the last good position; repeated failure exposes Retry track. Pending seeks apply when metadata/native media is ready. A paused renewed stream stays paused.

**Logout and identity changes:** Sign out is in the full-screen Account view, reached through Profile on Library or Now Playing. It immediately releases media/system metadata, clears queue/library/artwork views, cancels polling and ignores late callbacks, then revokes the server session. Failed sign-out keeps a non-secret pending marker and a Retry sign out screen; restart retries revocation before restoring library access. A pending native credential remains only in secure storage for that revocation. Success removes the credential/cookie. API 401 clears the current session and shows login. Connectivity/5xx failures retain credentials and allow retry. Foreground discovery detects identity changes and rebuilds the library. Reauthentication never resumes an old queue or sound.

**Account setup/recovery:** browser links open Create account or Reset password after server inspection. Native login also offers **Use invitation or reset link**, accepting a complete root-page fragment link from exactly the configured HTTP or HTTPS origin. Java validates the link locally before API use; tokens/passwords stay out of preferences, ordinary storage and diagnostics. Invitation acceptance asks for a username and confirmed password; reset asks for a confirmed new password. The server enforces username/password policy and one-use/expiry/revocation. An unavailable link gives one clear invalid/expired/used/revoked message. Conflicts require reinspection; ambiguous completion failures suggest trying sign-in first and never replay automatically. Submission disables duplicate submission and cancellation until its outcome returns.

If a link opens while signed in, **Sign out and continue** explicitly stops playback, clears the queue and revokes the current session before inspection; Cancel retains the existing identity/session. Successful acceptance/reset shows confirmation, then requires explicit fresh sign-in. No automatic login or playback occurs.

**Change password:** Account advertises this control only when discovery supplies `change-password`. Current password and confirmed new password are required. Cancel keeps playback/queue intact. Success stops/releases media and metadata, clears credentials/views/queue and requires sign-in. Other sessions/upload credentials and grants are invalidated by the server. Wrong-current-password 401 is distinguished from a lost session by fresh discovery. Network failures do not silently replay the mutation.

Owner bootstrap and recovery remain local operator flows above. Explicit loopback demo mode is discovered from the server and skips login/grants; it does not permit unauthenticated private-interface access.

Synthetic integration tools are in `client/tests/auth-client/`: `fixture.py` runs the real HTTPS API with temporary accounts and two original tracks under ignored `client/target/auth-client/`; `browser.cjs` uses the generated client, pins only that fixture certificate and checks real two-minute expiry. `prepare-ios.py` copies production sources into ignored output and adds test-only MCP inspection of the actual forms/player; it does not replace login/networking. This probe is never shipped in normal builds. `ios.py` exercises the signed simulator copy. Do not target the retained service or real catalogue. Actual commands, recordings and limits are in [verification](verification.md).

## Verification and remaining work

See [verification](verification.md) for actual tests and packaged commands. Flyway V5 adds authentication tables without rewriting V1–V4, catalogue metadata, audio or artwork. Existing catalogue adoption/recovery tests pass. TLS HTTP tests use generated certificates and real validation, not a trust-all client. Tests use synthetic passwords/audio only.

Account UI/share links and installed desktop Chrome restoration/cache/logout acceptance are delivered. Remaining: physical iPhone authenticated/locked playback and interruption acceptance, iPhone Home Screen PWA acceptance, and deployment/backup/restore. A fresh locked-screen/queue recording did not reproduce the earlier long silence; its cause and physical-device behaviour remain unverified. See [the feasibility guide](authenticated-audio-trial.md) for the historical result and verification.md for the new evidence. The service's whole data directory (including auth state) will need the deployment backup policy; backup/restore is not added here. No public hosting or account access for real listeners was set up.

Password-hash configuration follows [Spring Security password storage](https://docs.spring.io/spring-security/reference/6.5/features/authentication/password-storage.html) and the PBKDF2-HMAC-SHA256 work factor in [OWASP guidance](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html). Browser request protection uses [Spring Security CSRF](https://docs.spring.io/spring-security/reference/6.5/servlet/exploits/csrf.html). Spring Boot's managed versions remain pinned by the existing parent.
