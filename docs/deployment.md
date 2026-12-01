# Deployment preparation

Prepared on 2026-12-01 for deployment **from another machine**. No VPS, Tailscale, registry credentials or remote deployment is configured by this change. The target is one VPS, overlapping API instances during replacement, durable SQLite/local music storage, authenticated HTTP over Tailscale. Cloudflare/object storage remains undecided.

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

The remaining examples use that alias. Consult its command help before use. Upstream configuration examples come from [Articulate](https://github.com/teggr/articulate/blob/main/config/deploy.yml) and [Yorkshire Golf](https://github.com/teggr/yorkshire-golf/blob/main/config/deploy.yml): prebuilt Spring Boot JAR, Java runtime image, registry credentials and persistent host volume. Normal Bias retains Java 21, required accounts, strict SSH host verification, tailnet-only HTTP and shared SQLite storage coordination. It does not copy those projects' public TLS routing or database settings.

## Build the API and web image

Use Java 21 for both `JAVA_HOME` and `PATH`, Maven, Bash, Python 3 and unzip as in the [client guide](client-poc.md). The container engine is needed only for image build/run. No Codename One cloud credentials are needed.

```sh
./scripts/prepare-container.sh
docker build -t teggr/normal-bias:VERSION .
python3 scripts/check-container.py --image teggr/normal-bias:VERSION
```

Replace `VERSION` with an immutable release/build identifier. The helper runs `mvn -B -ntp clean verify`, then `./client/build-web.sh` with headless AWT and stages `api.jar`, `uploader.jar` and the prepared web bundle in ignored `target/container/`. The root reactor remains API/CLI-only; ordinary Maven builds do not require Docker. The Docker context allowlist sends only these staged artifacts and the Dockerfile, excluding credentials, personal media, databases and native build outputs. Re-run the helper after any source change so API/web versions stay together.

The image uses `eclipse-temurin:21-jre-jammy`, installs curl for deploy4j's checks, and runs as UID/GID **10001:10001**. It serves the generated client and API on port **8080**, with static resources at `/app/web/` and durable data at `/var/lib/normal-bias`. `SERVER_ADDRESS=0.0.0.0` applies inside the container only; local Java defaults remain loopback. The uploader is `/app/uploader.jar`. Registry push/build automation is not installed by this preparation.

Podman is also suitable for the local check:

```sh
podman build --format docker -t localhost/normal-bias:VERSION .
python3 scripts/check-container.py --engine podman --image localhost/normal-bias:VERSION
```

The check creates/removes its own container and volume, publishes a random loopback-only port, and uses only the committed synthetic MP3 fixture. It checks web bytes, non-root operation, anonymous readiness, catalogue denial, local admin bootstrap, authenticated upload, track-scoped Range and persistence across a stop/start. It does not deploy, push, or touch retained services. Match the image architecture to the VPS; a local arm64 test does not establish an amd64 build.

## Runtime and health contract

`GET /up` and `HEAD /up` are anonymous readiness probes. After application startup/migrations/recovery, they return empty **200** if SQLite answers `SELECT 1`, otherwise empty **503** on a database access failure. They expose no catalogue, accounts, credentials or configuration. Other methods retain the existing security/CSRF policy. This is an additive endpoint; API links, audio grants and client flows are unchanged. It is not a full storage/hash inspection; use the [online inspection API](storage-reliability.md) for that.

Both Dockerfile and deploy4j configure `/up` on internal port 8080. deploy4j 0.0.6 supplies its own health command and cord to drain routing; curl must exist in the image. This configuration allows startup time for migrations/recovery. Long recovery on the full collection may require a larger health budget. HTTP authentication, owner/listener permissions, CSRF and scoped audio grants remain enabled; demo modes are not used.

## Configure the future deployment machine

Copy the example locally and protect it:

```sh
cp .deploy4j/secrets.example .deploy4j/secrets
chmod 600 .deploy4j/secrets
```

Fill `DOCKER_USERNAME`, `DOCKER_PASSWORD` (registry token), `PRIVATE_KEY` (absolute local file path), optional `PRIVATE_KEY_PASSPHRASE`, and `KNOWN_HOSTS` (absolute local file path with independently verified server key). Real secrets and backups of the secrets file are ignored. No application password belongs in this file: owner bootstrap remains an interactive local admin operation against the running container.

Set these **process environment variables** on that machine; deploy4j's Thymeleaf template reads them directly, not from its secrets file:

```sh
export NORMALBIAS_DEPLOY_HOST=YOUR_VPS_TAILSCALE_NAME_OR_IP
export NORMALBIAS_HTTP_BIND=YOUR_VPS_LITERAL_TAILSCALE_IPV4
deploy4j config --version VERSION
```

Defaults are the non-resolving `normal-bias-vps.invalid` host and **127.0.0.1:8080** HTTP publishing. Replace the values before deployment. `NORMALBIAS_HTTP_BIND` must be the VPS's literal tailnet IPv4, never `0.0.0.0`, a public address or a hostname. The host must already be in the tailnet, with appropriate ACLs/firewall and SSH access. The SSH user is initially `root`; adjust `config/deploy.yml` for a provisioned Docker-capable deployment user if desired. Never disable SSH host-key checking to resolve setup failures.

`deploy4j config` prints resolved configuration and can include secrets: run it privately, never attach its output to issues/logs. `traefik.publish=false` disables deploy4j's automatic wildcard port-80 mapping; the explicit Docker publish option binds only `${NORMALBIAS_HTTP_BIND}:8080:80`. The app itself publishes no host port. Traefik's default retry middleware is disabled for this router to avoid retrying credential/upload mutations. There is no public DNS/Let's Encrypt setup. A dedicated VPS/Traefik instance is assumed; review coexistence before using a host with other deploy4j applications. Changing Traefik settings after setup requires its documented reboot procedure, not just an app redeploy.

HTTP over Tailscale is the selected starting transport. Browser secure-context/PWA limits still apply. Forwarded headers remain untrusted (`none`); switching to HTTPS termination is a separate configuration/design change, not simply setting `normalbias.auth.require-https=true` behind this HTTP proxy.

## Persistent storage and zero-downtime replacement

The prepared bind mount is `/srv/normal-bias:/var/lib/normal-bias`. On the VPS, provision enough durable disk for the roughly 120 GB collection plus database, artwork, staging, quarantine and backups, and prepare ownership before first start:

```sh
sudo install -d -m 0700 -o 10001 -g 10001 /srv/normal-bias
```

Keep SQLite/WAL/SHM files, audio, artwork, shared jobs, migrations' evidence and quarantine together. Mount the entire same local directory on both instances with the same UID/GID; never mount only the database or MP3 subdirectory or remove coordination files. A mount hides image ownership, so an existing host directory must be writable by UID 10001. Host backup operators need appropriate privileged access.

SQLite WAL plus operation/worker locks support deploy4j's **start replacement → wait healthy → switch/drain → stop old** sequence on one VPS. Do not run `app stop` before normal deploys. H2 support and conversion have been removed: use a fresh SQLite library. Existing retained services are outside this preparation task. Startup refuses a populated directory lacking `catalogue.sqlite`; choose a fresh deployment data directory and import through the authenticated API.

```sh
# On the future deployment machine, after image publication, host/storage/secrets setup:
deploy4j setup --version VERSION     # First installation only
deploy4j deploy --version VERSION    # Subsequent compatible updates
```

Allow two application containers in memory/disk capacity during overlap. Keep schema/API changes backwards compatible while both run: contract version 1 is checked before readiness, migrations/recovery serialize with current file operations, and shared sessions/grants remain valid. Never deploy a breaking migration as an ordinary rolling update. Rollback likewise requires schema/API compatibility; an older image is not a database rollback.

`SERVER_SHUTDOWN=graceful`, Spring's 30-second drain and Docker/deploy4j's 60-second stop timeout bound old-request completion. Existing audio descriptors remain open while the old process drains. A stream slower than the shutdown deadline may require a reconnect/renewal by the client. Do not run concurrent deployment operators/jobs. A failed new startup must leave the old instance serving; inspect preserved evidence rather than deleting locks or forcing its shutdown.

Run the local two-process acceptance check after image build:

```sh
python3 scripts/check-overlap.py --image teggr/normal-bias:VERSION
# Or with the existing local Podman engine:
python3 scripts/check-overlap.py --engine podman --image localhost/normal-bias:VERSION
```

It starts two real containers sharing a disposable SQLite volume, starts the replacement during an incomplete upload, verifies both are healthy, switches a controlled request probe to the replacement, drains old audio while stopping the old process, then verifies grant/session continuity and revocation. This reproduces the application handover sequence; it does not run deploy4j SSH or the production Traefik/tailnet routing. Validate those on the actual host. No public port or personal music is involved.

Backup/restore implementation and a restore rehearsal remain required before entrusting the full collection. Take a consistent **stopped-service** snapshot of the entire data directory before upgrades; copying only a live SQLite main file without its WAL is not an established backup. Define backup destination, retention, encryption and recovery checks on the deployment host. Stop **all** application instances for that snapshot. No backup credentials, schedule or untested restore automation is supplied here.

## Local administration inside the container

After identifying the active container on the VPS, use `docker exec` as its default UID 10001. Run the API's admin command **inside the existing container** so it shares the owner-only Unix socket in `/tmp` and the canonical data path. Do not start a second container/JVM server as an admin workaround.

```sh
docker exec -it CONTAINER java -jar /app/api.jar admin bootstrap owner --data-dir=/var/lib/normal-bias
docker exec CONTAINER java -jar /app/api.jar admin users --data-dir=/var/lib/normal-bias
docker exec -it CONTAINER java -jar /app/api.jar admin upload-token owner \
  --data-dir=/var/lib/normal-bias --token-out=/tmp/upload.token
```

Use the exact upload-credential command from the [authentication guide](authentication.md#authenticated-uploader) if it changes. Before an authorised import, add a read-only host music-directory mount at `/imports` to the container configuration (in addition to the durable data mount), or copy only the authorised input into the running container. Then run the uploader against container loopback:

```sh
docker exec CONTAINER java -jar /app/uploader.jar /imports \
  http://127.0.0.1:8080 --token-file=/tmp/upload.token
```

Token files are owner-only and temporary; remove them after import and revoke unused credentials. The CLI's loopback transport restriction remains intact. Use the existing invitation/reset commands with the actual tailnet `--app-origin=http://HOST:8080`; native clients use that same origin. See [authentication](authentication.md) for account operations and scopes.

## First-host acceptance still to run

Verify architecture/image pull, host mount permissions, tailnet-only publication, verified SSH, `/up`, same-origin browser login/assets, import, scoped Range, restart persistence and physical-client access on the actual VPS. Verify consistent backup and restore before full-library import. Current local packaging tests do not establish remote deploy4j orchestration, Tailscale isolation, VPS sizing or backup recovery. See [verification](verification.md) for actual local results.
