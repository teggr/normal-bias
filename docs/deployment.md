# Deployment preparation

Prepared on 2026-12-01 for local image publication and deployment from another machine. The original endpoint was `https://music.rebelcraft.dev` on the existing tailnet host shared with Articulate and Storybook Uploader. The target is one host, overlapping API instances during replacement, and durable SQLite/local music storage. Cloudflare/object storage remains undecided.

As of 2026-12-29, the prepared `config/deploy.yml` targeted `https://play.rebelcraft.dev` at `167.233.69.173`; on 2027-01-01 Robin confirmed keeping `music.rebelcraft.dev`, which is now the configured hostname. The prepared config connects as SSH user `root`, uses Let's Encrypt HTTP-01, and mounts host `/normal-bias-data` at `/var/lib/normal-bias`. This is a configuration change only; it has not been deployed or validated against the host, DNS, firewall, shared proxy, or storage. Treat the previous live deployment records in this document as historical. Before deployment, independently verify the host and SSH key, DNS and access controls, and that the shared Traefik publishes port 80 and routes HTTP-01 challenges; the current config's explicit Traefik publish option lists port 443 only. Inspect `/normal-bias-data` and confirm it is dedicated, local, and safe before first use. Do not infer that old `/data` content has been migrated or that the new path is empty.

The first image was subsequently published as `teggr/normal-bias:0.1.0` and `latest` for `linux/amd64`, digest `sha256:882071ac2cc0f42688744c88d7df3f601210c94293e09175d535003189203541`, from commit `b4332185cbb88f35e973c6b7b5cedd8156876b59`. Publication did not deploy it or validate the host; the readiness gates below still apply.

The `0.1.1` image and `latest` were published for `linux/amd64` at digest `sha256:05f189d56b603e34d218cdd443c6722f70e6c3c9aafaf8fd4e2cf5a03ada312b`, from commit `8781e4f891b1715649ee4472b6a8179687710b0a`. Robin deployed `0.1.1`; its container and direct `/up` were healthy. Trusted HTTPS was initially blocked by DNS-01 propagation but subsequently succeeded as recorded below. Host `/data` remains root-owned mode 755 by explicit choice, exposing potentially readable data to other local users. The other readiness gates below still apply.

On 2026-12-02 Robin authorised release and deployment of **0.1.2**, adding the authenticated JBang uploader and hash preflight. Published `teggr/normal-bias:0.1.2` and `latest` for `linux/amd64`, digest `sha256:e266402eede8f22889eb9979f5f4f270b74fa49e7e913ae87acf87c588c2aea7`, from commit `09ec95fb9eaabcdf597a66c3aa036cd007959551` / tag `v0.1.2`. Both Maven reactors plus disposable container and two-instance overlap checks passed. Ran `deploy4j deploy --version="0.1.2"`: the first attempt failed connecting over SSH during image pull; the identical retry succeeded and reported the new container healthy. Live inspection confirmed `normal-bias-web-0.1.2` (`9229fbf008e6`) running that digest/source revision with zero restarts, and trusted public HTTPS `/up` returned 200. No deploy configuration, schema, library content or shared Traefik configuration was changed. Additional live authenticated preflight and old-container/proxy-start-time checks were blocked by subsequent intermittent SSH timeouts; no verification credential was created. Remote overlap/draining and the earlier large-upload 502 remain unverified. The readiness/security/backup gaps below remain.

On 2026-12-02 Robin then authorised **0.1.3**, containing nonblocking failed-upload recovery, preflight GET retries and guarded CLI continuation. Published `teggr/normal-bias:0.1.3` and `latest` for Linux/amd64, digest `sha256:73fc52d78600cbfda3d0eb73f0cbcb45807d1afbccec54c188db158116a7af8c`, from source `f63e5641524842ca17277b793c129e4da66b4777` / tag `v0.1.3`. Both Maven reactors and disposable container/overlap checks passed. The exact `deploy4j deploy --version="0.1.3"` completed successfully in 21 seconds. Live `normal-bias-web-0.1.3` (`296539eca26a`, started 18:18:34 UTC) is healthy with zero restarts and matching image/source labels; 0.1.2 exited normally with 143. Trusted HTTPS readiness/discovery returned 200 and anonymous catalogue access remained 401. The shared proxy retained its container and pre-deploy startup time; it was not restarted. Schema version 1 required no migration. No credentials, personal uploads, host changes or manual library cleanup were performed during this deployment. The existing host kernel/corruption investigation and readiness/backup gaps remain; this release contains failed files rather than establishing healthy hardware or full-library integrity.

On 2026-12-04 Robin authorised **0.1.4**, containing title-based complete-album grouping and the client navigation correction. Published `teggr/normal-bias:0.1.4` and `latest` for Linux/amd64, registry digest `sha256:49f54d1d2fbcf14c23dd05832cae93786e90fe9f3e450eda684ce3d45835b9f7`, from source `d175d86cc884df7d3a7db5d17b1cf1dd805c2b8a` / tag `v0.1.4`. Root Maven verification, the Codename One web build, the synthetic compilation-album browser regression and disposable container/overlap checks passed. **Deployment was not completed:** the attempted deploy with strict SSH host-key checking stopped on an untrusted ECDSA host key before changing the server. Robin then chose to handle deployment himself. A subsequent `deploy4j test` connected with strict checking disabled in his current uncommitted local `config/deploy.yml`; that test does not verify host identity. The tracked release configuration still requires strict checking and an independently verified `KNOWN_HOSTS_PATH`; the local override was not committed. Do not claim that 0.1.4 is running remotely. The last documented deployed server is 0.1.3; its live version was not rechecked during this release task.

## Skill and tool version

The [vendored deploy4j skill](../.agent-skills/deploy4j/SKILL.md) and [provenance](../.agent-skills/deploy4j/UPSTREAM.md) preserve the toolkit copy. `.agents/skills/deploy4j` is its discovery link. `config/deploy.yml` began with the actual `init` output:

```sh
jbang dev.deploy4j:deploy4j-cli:0.0.6 --help
jbang dev.deploy4j:deploy4j-cli:0.0.6 init --help
jbang dev.deploy4j:deploy4j-cli:0.0.6 init
```

Do not repeat `init` over the prepared configuration. On the future deployment machine, optionally install the same version as `deploy4j`:

```sh
jbang app install --name deploy4j dev.deploy4j:deploy4j-cli:0.0.6
deploy4j --help
```

The remaining examples use that alias. Consult its command help before use. The proxy settings follow [Articulate](https://github.com/teggr/articulate/blob/main/config/deploy.yml) and [Storybook Uploader](https://github.com/teggr/storybook-uploader/blob/main/config/deploy.yml), which share one Traefik instance. Normal Bias retains Java 21, required accounts and shared SQLite storage coordination.

## Build the API and web image

Use a Linux or macOS environment with Java 25 for both `JAVA_HOME` and `PATH` for the server build (`scripts/prepare-container.sh` also requires `CLIENT_JAVA_HOME` pointing at a JDK 21 for the client build), Maven, Bash, Python 3 and unzip as in the [client guide](client-poc.md). The root tests rely on POSIX permissions and Unix-domain sockets; native Windows is not a verified release-build environment. Use a Linux checkout with LF shell-script line endings if building through WSL. The container engine is needed only for image build/run. No Codename One cloud credentials are needed.

```sh
./scripts/prepare-container.sh
docker build -t teggr/normal-bias:VERSION .
python3 scripts/check-container.py --image teggr/normal-bias:VERSION
python3 scripts/check-overlap.py --image teggr/normal-bias:VERSION
docker login --username teggr
docker push teggr/normal-bias:VERSION
```

Replace `VERSION` with a unique, immutable release/build identifier, and use the same tag with deploy4j. Build from the intended committed source, record that commit and image digest for rollback, and never overwrite a released tag. The root and client are separate Maven reactors and currently both use `0.1.4`; an image tag does not automatically change their Maven versions. The helper runs `mvn -B -ntp clean verify`, then `./client/build-web.sh` with headless AWT and stages `api.jar`, `uploader.jar` and the prepared web bundle in ignored `target/container/`. The root reactor remains API/CLI-only; ordinary Maven builds do not require Docker. The Docker context allowlist sends only these staged artifacts and the Dockerfile, excluding credentials, personal media, databases and native build outputs. Re-run the helper after any source change so API/web versions stay together. The check commands use disposable synthetic data; only push after they pass. Log in interactively or via a protected token, not a password in shell history. No GitHub Actions release, registry push or deployment happens automatically.

Starting with the `0.1.1` release, the image uses `eclipse-temurin:25-jre-noble` (Java 25; earlier releases used `eclipse-temurin:21-jre-jammy`), installs curl for deploy4j's checks, and runs as **root (UID/GID 0:0)**, as Robin selected for the root-owned host bind mount. This reduces container isolation and creates root-owned library files. The earlier `0.1.0` image used UID/GID 10001. The image serves the generated client and API on port **8080**, with static resources at `/app/web/` and durable data at `/var/lib/normal-bias`. `SERVER_ADDRESS=0.0.0.0` applies inside the container only; local Java defaults remain loopback. The uploader is `/app/uploader.jar`. The image supports a host bind mount; it does not itself configure a network file share or alter host-directory ownership.

Podman is also suitable for the local check:

```sh
podman build --format docker -t localhost/normal-bias:VERSION .
python3 scripts/check-container.py --engine podman --image localhost/normal-bias:VERSION
```

The check creates/removes its own container and root-owned mode-755 volume, publishes a random loopback-only port, and uses only the committed synthetic MP3 fixture. It checks web bytes, root runtime and data access, anonymous readiness, catalogue denial, local admin bootstrap, authenticated upload, track-scoped Range and persistence across a stop/start. It does not deploy, push, or touch retained services. Match the image architecture to the VPS; a local arm64 test does not establish an amd64 build.

## Runtime and health contract

`GET /up` and `HEAD /up` are anonymous readiness probes. After application startup/migrations/recovery, they return empty **200** if SQLite answers `SELECT 1`, otherwise empty **503** on a database access failure. They expose no catalogue, accounts, credentials or configuration. Other methods retain the existing security/CSRF policy. This is an additive endpoint; API links, audio grants and client flows are unchanged. It is not a full storage/hash inspection; use the [online inspection API](storage-reliability.md) for that.

The Dockerfile configures `/up` on internal port 8080. The current deploy4j configuration does not specify a readiness check; do not assume it waits for `/up` before routing or stopping the old instance. Establish and verify the deploy4j health and draining behavior before deploying. HTTP authentication, owner/listener permissions, CSRF and scoped audio grants remain enabled; demo modes are not used.

## Configure the future deployment machine

Create a local `.deploy4j/secrets` file and protect it:

```sh
touch .deploy4j/secrets
chmod 600 .deploy4j/secrets
```

Fill `DOCKER_USERNAME`, `DOCKER_PASSWORD` (registry token), `PRIVATE_KEY` (absolute local file path), optional `PRIVATE_KEY_PASSPHRASE`, and `KNOWN_HOSTS_PATH` (absolute path to an independently verified OpenSSH known-hosts file) as `NAME=value` entries. The current prepared configuration uses HTTP-01, not Porkbun DNS-01, and does not require Porkbun API credentials. Real secrets and backups of the secrets file are ignored. No application password belongs in this file: owner bootstrap remains an interactive local admin operation against the running container.

```sh
deploy4j config --version VERSION
```

The prepared config targets `167.233.69.173` with SSH user `root` and `strict_host_key_checking: true`. Set `KNOWN_HOSTS_PATH` to an independently verified OpenSSH known-hosts file; do not trust a scanned key until its fingerprint is independently confirmed. The earlier 0.1.4 deployment attempt for the previous host stopped because JSch negotiated an ECDSA key not trusted by the configured host record; that key does not establish the identity of this new target. Ensure `music.rebelcraft.dev` resolves to the intended host and that firewall and network access controls restrict access.

`deploy4j config` prints resolved configuration and can include secrets: run it privately, never attach its output to issues/logs. The app itself publishes no host port. The router does not explicitly disable deploy4j's default retry middleware; review its effects on credential and upload mutations before deployment. The prepared config uses Traefik v3.6.2 with HTTP-01 and the existing persisted `/etc/deploy4j/letsencrypt` state. HTTP-01 requires public port 80 to reach the configured `web` entrypoint; the current config explicitly publishes port 443 only, so verify the shared proxy's effective port mappings before relying on certificate issuance. Keep shared Traefik settings aligned across projects. **Do not recreate the shared proxy casually:** doing so interrupts both existing services and can alter their certificates or routing. Check the live proxy and impact before any setup/reboot, and do not replace its ACME state.

On 2026-12-02, a 40-minute `PORKBUN_PROPAGATION_TIMEOUT=2400` was added to this project's Traefik environment and applied to the shared proxy at Robin's request, because observed negative DNS caching outlasted the default 10-minute wait. The live logs confirmed the new timeout and successful certificate issuance; trusted HTTPS `/up` returned 200. The other projects' proxy configurations have not been updated and could restore the old timeout when they recreate Traefik; align them before doing so. A longer timeout does not fix DNS interception or guarantee future issuance.

On the same date, Robin reported a 127,814,695-byte upload failing with HTTP 502 after 60.2 seconds and authorised increasing the HTTPS request-body deadline and rebooting shared Traefik. `entryPoints.websecure.transport.respondingTimeouts.readTimeout: "30m"` is now configured under `traefik.args` and verified in the running proxy arguments after `deploy4j traefik reboot --version="0.1.2" -y`. This is a total incoming-request/body budget, not an idle timeout or upload-size limit. The uploader already allows 30 minutes per upload. An app redeploy alone does not apply static proxy settings. The existing certificate-state mount and DNS-01 settings were preserved; trusted HTTPS readiness returned 200 afterward. The application and other hosted app containers were not restarted. Keep this setting aligned in the other projects before they recreate the shared proxy; their repository configurations were not changed here. Retrying actual large personal files remains the user's verification.

The shared reference configuration publishes proxy ports on all interfaces, not just Tailscale; confirm firewall and tailnet isolation before deployment. TLS terminates at Traefik and proxy-to-app traffic is HTTP on Docker's network. Forwarded headers remain untrusted (`none`) and the app's `NORMALBIAS_AUTH_REQUIRE_HTTPS=false` preserves the loopback uploader. Consequently its browser session and CSRF cookies are **not Secure**, even when accessed via HTTPS. Do not expose the app or Docker network to untrusted clients; a trusted-proxy/secure-cookie design and real host acceptance are still required before treating this as production-ready. Simply setting the flag to true would reject proxied and local HTTP requests.

## Persistent storage and zero-downtime replacement

The current prepared bind mount is host `/normal-bias-data` to `/var/lib/normal-bias` in the container. It holds the database **and** the managed music; there is no separate `/library` mount. Before first use, inspect `/normal-bias-data` and verify it is a dedicated, local filesystem directory for Normal Bias; do not assume it is empty or copy the prior `/data` library without a separate migration plan. Provision enough durable disk for the collection plus database, artwork, staging, quarantine and backups. Only if it does not already exist:

```sh
sudo install -d -m 0700 -o 0 -g 0 /normal-bias-data
```

If `/normal-bias-data` already exists, inspect its contents, ownership, permissions and filesystem first; do not change ownership or overwrite another service's files. A bind mount hides image ownership. The root runtime can write a root-owned directory, but must only use the dedicated Normal Bias directory. Keep SQLite/WAL/SHM files, audio, artwork, shared jobs, migration evidence and quarantine together. Mount the entire same **local** directory on both instances with the same UID/GID; SQLite WAL and locks are not supported on an SMB/NFS/network share. Never mount only the database or MP3 subdirectory or remove coordination files. Host backup operators need appropriate privileged access.

SQLite WAL plus operation/worker locks support deploy4j's **start replacement → wait healthy → switch/drain → stop old** sequence on one VPS. Do not run `app stop` before normal deploys. H2 support and conversion have been removed: use a fresh SQLite library. Existing retained services are outside this preparation task. Startup refuses a directory with recognised existing library files but no `catalogue.sqlite`; this is not a general empty-directory check. Choose a fresh deployment data directory and import through the authenticated API.

```sh
# On the future deployment machine, after image publication, host/storage/secrets setup:
deploy4j setup --version VERSION     # First installation only; assess shared Traefik first
deploy4j deploy --version VERSION    # Subsequent compatible updates
```

Allow two application containers in memory/disk capacity during overlap. Keep schema/API changes backwards compatible while both run: contract version 1 is checked before readiness, migrations/recovery serialize with current file operations, and shared sessions/grants remain valid. Never deploy a breaking migration as an ordinary rolling update. Do not overlap root `0.1.1` with a live UID-10001 `0.1.0` instance or roll back to it without a separate, safely planned library-permissions transition; root-created locks and data may be inaccessible to the older image. Rollback also requires schema/API compatibility; an older image is not a database rollback.

`SERVER_SHUTDOWN=graceful` and Spring's 30-second drain support old-request completion. The current configuration does not set the earlier explicit Docker stop timeout; verify the effective timeout before deployment. Existing audio descriptors remain open while the old process drains. A stream slower than the shutdown deadline may require a reconnect/renewal by the client. Do not run concurrent deployment operators/jobs. A failed new startup must leave the old instance serving; inspect preserved evidence rather than deleting locks or forcing its shutdown.

Run the local two-process acceptance check after image build:

```sh
python3 scripts/check-overlap.py --image teggr/normal-bias:VERSION
# Or with the existing local Podman engine:
python3 scripts/check-overlap.py --engine podman --image localhost/normal-bias:VERSION
```

It starts two real containers sharing a disposable SQLite volume, starts the replacement during an incomplete upload, verifies both are healthy, switches a controlled request probe to the replacement, drains old audio while stopping the old process, then verifies grant/session continuity and revocation. This reproduces the application handover sequence; it does not run deploy4j SSH or the production Traefik/tailnet routing. Validate those on the actual host. No public port or personal music is involved.

Backup/restore implementation and a restore rehearsal remain required before entrusting the full collection. Take a consistent **stopped-service** snapshot of the entire data directory before upgrades; copying only a live SQLite main file without its WAL is not an established backup. Define backup destination, retention, encryption and recovery checks on the deployment host. Stop **all** application instances for that snapshot. No backup credentials, schedule or untested restore automation is supplied here.

## Local administration inside the container

After identifying the active container on the VPS, use `docker exec` as its default root user. Run the API's admin command **inside the existing container** so it shares the owner-only Unix socket in `/tmp` and the canonical data path. Do not start a second container/JVM server as an admin workaround.

```sh
docker exec -it CONTAINER java -jar /app/api.jar admin bootstrap owner --data-dir=/var/lib/normal-bias
docker exec CONTAINER java -jar /app/api.jar admin users --data-dir=/var/lib/normal-bias
docker exec -it CONTAINER java -jar /app/api.jar admin upload-token owner \
  --data-dir=/var/lib/normal-bias --token-out=/tmp/upload.token
```

For laptop imports, use the [JBang uploader](authentication.md#authenticated-uploader) to sign in through the existing HTTPS API; no SSH or container access is needed for the import. For an alternative container-local import, no import-source mount is configured: temporarily add a read-only host music-directory mount at `/imports`, or copy only authorised input into the running container; do not place source files into the managed data directory. Then run the uploader against container loopback:

```sh
docker exec CONTAINER java -jar /app/uploader.jar /imports \
  http://127.0.0.1:8080 --token-file=/tmp/upload.token
```

Token files are owner-only and temporary; remove them after import and revoke unused credentials. Remote CLI use requires authenticated HTTPS. Use the existing invitation/reset commands with `--app-origin=https://music.rebelcraft.dev`; native clients use that same origin. See [authentication](authentication.md) for account operations and scopes.

## Remaining host acceptance

The `0.1.1` image identity, local ext4 bind mount, container health, direct `/up`, Traefik router and trusted HTTPS `/up` were checked. Still verify firewall/tailnet-only reachability, verified SSH enforcement, same-origin browser login/assets, import, scoped Range, restart persistence and physical-client access on the actual host. Verify consistent backup and restore before full-library import. Local packaging tests do not establish remote deploy4j overlap/draining, Tailscale isolation, host sizing or backup recovery. See [verification](verification.md) for actual results.
