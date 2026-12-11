# qits-ci

The **in-repo CI pipeline**: a repository opts in by committing `.config/qits/ci-event-*.yml` files,
each naming a domain event on the platform's bus and a selection over its payload; a matching event
runs that file's pipeline, one fresh container per step of the step's declared image, and records a
per-step pass/fail — queryable over REST. The platform's whole build story is carried by a *fourth*
file that is not a trigger file at all: **`.config/qits/release.yml`** declares the two phases of a
release as *slots*, and qits-ci composes them into two ordinary trigger documents at evaluation time
— the QA pipeline a release request's fold runs and whose verdict the release gate holds that fold
on, and the release build that publishes the artifacts off an `SCMRelease`. Beside them runs the
release train — a library releases, the repositories that declared an interest build themselves —
and every hop of it is recorded, with the event that caused it, on the run and in the event log.

**An ordinary push triggers nothing.** There was a second trigger — `.config/qits/ci-post-receive.yml`,
read back out of a pushed commit and run for the push — and per-push CI was retired on 2026-09-04 in
favour of the release-request QA pipeline. Every repository's file was deleted then; the engine arm
outlived them and kept accepting one run per pushed branch ref against a file none of them carried,
so on **2026-09-05** the listener, the intake, the parser and the per-step `branches:` filter were
removed with it. `SCMPublishCommit` still reaches the trigger engine like every other event, so a
repository that declares `event: SCMPublishCommit` is served by the ordinary grammar — that is a
capability rather than a leftover — and none does.

    mvn verify                    # resolves qits-eventstream 1.0.0 from local qits-artifacts

## Layout

| Module | What |
|---|---|
| `ci/` | `eu.wohlben.qits.ci.*` — entity, persistence, dto, mapper, control, error. The pipeline itself. No web, no JAX-RS. |
| `service/` | `eu.wohlben.qits.ci.api` — the run read surface, the manual event trigger and the exception mapper — plus `…ci.bus`, where every domain event arrives, and `…ci.daemonhost`, the step-container control plane (below). There is no filter in front of the one write: it calls `MachineAuth` (qits-auth-core) itself. |
| `ci-events/` | `eu.wohlben.qits.ci.events` — the events this service announces: `BuildSuccessful`/`BuildFailed` for a finished run's verdict, `BuildStatusChanged` for every transition of a run's row, `SoftwareRelease` once per artifact a release pipeline declared, `SoftwareReleaseUnchanged` once per `publish: if-changed` artifact a release settled UNCHANGED (qits-3598) (the `Runner*` lifecycle events went with the runners in epic qits-1481). Depends on the published `qits-eventstream` jar and nothing else. |

`ci/` is a library jar. **`service/` is the application** — it carries
`<packaging>quarkus</packaging>` and produces a process, as a JVM fast-jar or as a native binary:

    ./mvnw verify
    java -jar service/target/quarkus-app/quarkus-run.jar   # :8080, reads under /ci/api, client at /

    ./mvnw package -Dnative
    ./service/target/qits-ci                              # same routes, ~0.2s to listening

**Native is the shipping form.** `.sdkmanrc` names a GraalVM (`25.0.2-graalce`), so `sdk env` alone
is enough toolchain: the build wants a `native-image` on `GRAALVM_HOME`, `JAVA_HOME` or `PATH`, and
finding none it does not fail — it falls back to pulling a 1.8 GB Mandrel image and compiling under
docker. That fallback still works and is what a GraalVM-less CI gets; it is just not the intended
path, and it is worth recognising by name when a build that normally takes two minutes starts
downloading a container image. Note the coincidence: this service *causes* a container to run, per
run, by design (below) — through a CI lease, whose qits-system target runs the container — and the
**build** must not touch docker at all.

Most of the 0.2s is connecting to postgres and running Flyway; the framework itself is up in
milliseconds. That is the point of packaging it this way — a restart is a non-event rather than a
window in which pushes arrive and record nothing.

It was extracted as a library, on the assumption that a consuming Quarkus application would pull it
in and gain the routes. That application was never written and under the gateway topology never will
be. `ci` owns its **own datasource, persistence unit and Flyway lineage** (`db/ci/migration`, one V1, on
its own postgres database), which is what makes this a standalone deployable rather than a checkout
of the monorepo. The directory names are `ci/` and `service/` because the extracted git history is
anchored to them; the maven coordinates are `eu.wohlben.qits:qits-ci-domain` and `…-service`.

## Addressing

This service has **a host of its own** — `ci.<env>.<domain>` — and it serves two things on it. The
**client is at `/`**, and every **machine** route stays under **`/ci`**, its segment: the service
name without the `qits-` prefix. The service serves `/ci/*` itself, so the prefix is part of every
path: there is no unprefixed form. Service-to-service calls on `qits-net` address the same paths.

Beneath the segment sits the kind of surface: `/ci/api/…` for the JSON API
(`quarkus.rest.path`), `/ci/q/…` for what Quarkus itself serves —
`/ci/q/openapi`, `/ci/q/swagger-ui` (`quarkus.http.non-application-root-path`, which is outside
`quarkus.rest.path` and so has to carry the segment separately).

This service serves no web client: the platform's one UI is qits-landing-app (epic qits-3038). `/`,
`/ci` and `/ci/` answer 404. A plain `GET /ci/daemon` (no `Upgrade` header) is a 404 too, since
websockets-next claims only the upgrade.

Nothing under `/ci/api` repeats `ci` again: the segment already said it. That is the one shape
change here beyond the prefix, along with runs becoming their own entity (below).

## The boundary

**`qits:admin-agent` is admitted wherever `qits:admin` is**, throughout the table below and in
"Authentication" (qits-628 follow-up): an ADMIN workspace's coding agent carries it alongside
`qits:agent`, and for now it may use everything `qits:admin` may use.

**`qits:desk-admin` is admitted wherever `qits:admin-agent` is, with no exceptions in this
repository** (qits-1621/qits-1631): the delivery desk's token gains it alongside `qits:desk` and
`qits:agent`, parity is literal, and every door this service admits `qits:admin-agent` on also
admits `qits:desk-admin`. It still carries `qits:desk`'s own project claim, so wherever a door binds
a desk caller to its own project (`cancellationScope()`/`requireRepositoryInProject`, below), a
desk-admin caller is bound exactly the same way — the role widens *reach*, not *scope*.

Runs reference repositories **by string id and branches by name, never a foreign key** — a deleted
repository simply leaves runs behind as dangling history. Everything this context needs from the
rest of qits it reaches over a URL it is configured with:

| Direction | Surface | Config |
|---|---|---|
| in | every event off the bus, `SCMPublishCommit` included | not an HTTP surface and not machine-guarded: what authenticates an event is the bus that carried it. Consumed durably as `ci-event-triggers` (`bus/CiEventTriggerListener`, which subscribes to `"*"`); it fires only what a repository's own `ci-event-*.yml` selects |
| in | `POST /ci/api/events/trigger` — `{name, payload, occurredAt?, eventId?}` → 200 `{eventId, runIds, repositoriesRead, repositoriesSkipped}`, one domain event supplied by hand instead of by the bus; it **evaluates before it answers**, and a 503 means it could not ("Triggering one by hand") | two real callers, like the cancellation below: a person's bearer (`qits:admin`), and a machine token of this service's audience. `project=*` evaluates the whole catalogue; a token scoped to **one project** is admitted and the evaluation is narrowed to that project's repositories, so a cross-project trigger is impossible rather than refused. A project this instance can place no repository in is a 403 |
| in | `GET /ci/api/runs?repositoryId={repoId}[&limit={n}]`, `GET /ci/api/runs/{runId}` | not machine-guarded; they carry build logs, so a deployment must keep them behind its auth policy. **Every read here takes `qits:admin` OR `qits:system`** — `qits:system` is the machine role and `qits:admin` the human one, and a peer polling a run it asked for (qits-platform-maintenance waits out a bump this way) must not be granted a person's role to do it. **`qits:agent` reads them too**, with no filter: every read route here takes it. Of the writes, only the run-scoped two — `POST /ci/api/runs/{runId}/cancel` and `POST /ci/api/runs/{runId}/retry` — take it, project-bound (below); neither takes `qits:system` |
| in | `GET /ci/api/runs/active` → `{"runs": [...]}` — every `QUEUED` or `RUNNING` run on the instance, all repositories, newest first, no parameters | same; unscoped, because "what is CI doing right now" has no repository to scope to |
| in | `GET /ci/api/runs/queue` → `{generatedAt, running: [...], queued: [...]}` — the queue in **claim order**, each queued row carrying its `queuePosition`, its `ordering` and its ETAs. `generatedAt` is the instant every millisecond in the body is relative to | same; the one read whose order is not chronological, because "which build is next" is not "which build is newest" |
| in | `GET /ci/api/repositories` → `{"repositoryIds": [...]}` — the distinct repo ids this instance has runs for, ascending | same; it is the one read here that is not scoped to a repository, because it answers *which* |
| in | `GET /ci/api/repositories/summary` → `{"repositories": [{repositoryId, projectId, repoName, lastRun, lastMainRun}]}` — ascending by id, full run objects, `lastMainRun` null when there is none, and the name pair null for a repository whose pushes were id-addressed | same; it is the id listing plus the two runs a client would otherwise make a request per repository to find |
| in | `GET /ci/api/daemon` → `{"daemonName", "daemonVersion", "previousDaemonVersion", "source"}` — what a run started right now would download, never a run row. `source` is `"pinned"` (the version of the protocol dependency this service is built against — the ordinary answer) or `"override"`; `daemonVersion` is never blank and `previousDaemonVersion` is always blank, a pin having no fallback rung | same; read fail-closed by qits-artifacts' daemon GC and readable by the client |
| in | `POST /ci/api/runs/{runId}/cancel` → 202, 404 on an unknown run, 409 on a run that has already finished | `qits:admin`, `qits:admin-agent`, `qits:desk-admin`, `qits:desk` and `qits:agent` (qits-536), never `qits:system`. A machine caller with a `project` claim is bound to the **run's own** repository's project and is 403 otherwise (a repository the catalogue cannot place included); `project=*`, a platform-wide role with no claim, and a person's `qits:admin` bearer cancel everywhere. The run is read first, so an unknown id is 404 before any 403 |
| in | `POST /ci/api/runs/{runId}/retry` → 202 `{runId}`, 404, 409 on a run that has not finished — a new run of the **same** pipeline at the **same** commit | the cancel's roles and the cancel's project binding, arm for arm |
| in | `POST /ci/api/runs/cancellations` — `{repoId, releaseRequestId}` → 202 `{runIds}`, every unfinished run that repository has for that release request | **the one write here a machine performs.** qits-projects calls it when a request is withdrawn; a machine caller needs this service's audience and `project=*`, a person's `qits:admin` bearer has no `project` claim, so its role admits it to every project |
| in | `wss://ci.qits.<domain>/ci/daemon` — the socket each step container's daemon dials **out** to, on this service's own host | `@RolesAllowed(qits:ci-run)` at the **upgrade** — one credential, the run's `ci-run` token as the ingress gate hands it on — then one admission. The daemon presents that token as `Authorization: Bearer $QITS_TOKEN`; the ingress gate introspects it and hands the route a JWT with the token's subject as `sub` and `qits:ci-run` as its role. That opens the upgrade with the connection bound to no launch; any other role, `qits:system` included, is refused 403 at the handshake (qits-516), and no identity at all 401. The daemon names its launch in its first frame (`Hello.daemonId`), and `CiDaemonRegistry.admitByToken` checks that launch is recorded against the subject the connection arrived as, closing 1008 `WRONG_RUN` (a launch that is not this token's run's) or `UNKNOWN_DAEMON` (no such launch, or a first frame that is not `Hello`) otherwise. A dial of the launch's own run while its previous connection still reads open is the daemon re-dialling past a drop the host did not see, and supersedes that connection, which is closed 1001 `SUPERSEDED` (qits-1728); a bound connection silent past `qits.ci.daemon.silence-limit-seconds` is closed 1001 `SILENT` and waits out the reconnect grace. There is no per-container secret and no `X-Qits-Ci-Daemon-Id`/`-Secret` header (deleted in qits-515). |
| out | where the git host answers: ci reads a commit's pipeline config off its content routes — `<base>/git/<projectId>/<repoName>/blob/<rev>/<path>` and `…/tree/<rev>[/<path>]` for a run whose push carried the public pair, `<base>/git/<repoId>/…` for one that did not — and, with no `qits.ci.projects-url` set, its candidate listing off `GET <base>/git` → `{"repositories": [...]}` | `qits.ci.git-host-url` |
| out | `GET <git host>/githost/api/repository-records` → `{"repositories": [{id, projectId, name, mainBranch, …}]}` — the githost's repository rows (qits-3387; qits-projects' `GET /projects/api/repositories` until then): the candidate list an arriving event is evaluated against, and the only place the public `(projectId, name)` pair can be read. Read only while `qits.ci.projects-url` is set, which stays the kill switch: **unset by default** outside prod, and with no value ci falls back to the git host's storage listing, which is what a clone-alone build needs | `qits.ci.git-host-url`, switched by `qits.ci.projects-url` |
| out | `GET <base>/projects/api/repositories/{repoId}/release-requests` → `{"requests": [{id, qualifiedId, state, mergedSha, …}]}` — a `contracts.mirror` counterpart's release requests, whose open folds the pact parity check reads (qits-2604). Unset, the counterpart is read at its release alone | `qits.ci.projects-url` |
| out | `GET <base>/projects/api/projects` → `{"entries": [{"project": {id, slug, …}}]}` — each project's slug, which `BuildStatusChanged`, `BuildSuccessful`, `BuildFailed`, `SoftwareRelease` and `SoftwareReleaseUnchanged` name a project by (`projectId`, epic qits-2909, qits-2950). Read once and kept, re-read on an unknown id (at most once a minute) or after 15 minutes. Unset or unreadable, an event names its project by the id the run row holds | `qits.ci.projects-url` |
| out | the git host **as a step container clones from it**: `https://githost.qits.<domain>/git/<projectId>/<repoName>`, the public name | composed from `qits.ci.domain` (`QITS_DOMAIN`); no key of its own |
| out | where a step container downloads the daemon binary from: `https://registry.qits.<domain>/artifacts/daemons/qits-ci-daemon/<version>`, presenting the run's token | `qits.ci.domain` + the version of the pinned `qits-ci-daemon-protocol` dependency (or `qits.ci.daemon-version-override`, the emergency hatch) |
| out | `PUT /events/api/events/{uuid}` — one `BuildSuccessful` per **green** run, idempotent (the `RunAnnouncer` seam), and the **only** thing a green run announces | `qits.events.url`, `qits.eventstream.enabled` |
| out | the same route — one `SoftwareRelease` per artifact a green **release pipeline** declared (the `ReleaseAnnouncer` seam), and **only once an `SCMRelease` for the same (repository, version) has been seen** — see "The release join" | the same two keys |
| out | the same route — one `SoftwareReleaseUnchanged` per `publish: if-changed` artifact the join settled UNCHANGED (qits-3598): `version` is the release that declared it, `unchangedSince` the stored version it relies on, `packageType`/`packageName` spelled as `SoftwareRelease` would. Its own signature, so no `SoftwareRelease` consumer hears it; marked on `ci_release_announcement.unchanged_announced_at` (V48), and every row settled before that column existed is announced once by the boot sweep | the same two keys |
| out | `ws://…/events/stream` — dialled out and held open, carrying what qits-events broadcasts back | the same two keys; the address is derived, never configured twice |
| out | `POST/DELETE/GET /idp/api/tokens` — one `ci-run` TOKEN per run, minted at the run's first step and deleted when the run closes: every step clones, downloads, publishes and dials with it, and it is the step's only credential. It is minted before the run's lease is asked for | `quarkus.oidc-client.qits.auth-server-url` + `…client-id` / `…credentials.secret`, `quarkus.oidc-client.qits.client-enabled` |
| out | `GET/DELETE /idp/api/clients` and `/idp/api/tokens` once at boot (`LegacyRunnerClients`) — the retired runners' `ci-runner` clients and `ci-runner-registration` tokens given back. A run commissions no client (qits-515) | the same keys as the row above |
| out | `POST/GET/DELETE /system/api/leases` on qits-system — a run's one CI lease (`targethost/SystemLeases`), with this service's `qits` client bearer | `qits.system.url` |
| in | `TargetLeaseChanged` off qits-events, owner `qits-ci`, slot `CI` — a lease moved (`targethost/TargetLeaseEvents`); a reconcile every `qits.ci.target-leases.reconcile-interval` covers a missed one | the bus keys |
| out | `HEAD <origin>/v2/<name>/manifests/<tag>` on qits-artifacts — the digest a run's step image is pinned to, asked by this process from inside the swarm | `qits.artifacts.url`, else the origin of `qits.artifacts.maven.registry-url`; the pinned reference is addressed under the derived public name `registry.qits.<qits.ci.domain>` |
| out | the platform's public domain itself, bare, as `$QITS_DOMAIN` in **every** step container — the address input a recipe derives the platform's other addresses from (qits-731). `registry.qits.$QITS_DOMAIN` (the image registry, the hosted npm `/artifacts/npm/npm/` root, the docs store `/artifacts/docs/docs`, the daemons store the prelude fetches the qits CLI from) and `mirror.qits.$QITS_DOMAIN` (npmjs `/npm/npmjs/`) are code, spelled from it with those constant paths, and for everything a step WRITES or merely names (an image push, a publish, a lockfile's committed origins) **no URL variable carries either**: `$QITS_REGISTRY`, `$QITS_BUILD_REGISTRY`, `$QITS_DOCS_URL` and `$QITS_ARTIFACTS_URL` are not sent. The **five READ urls** are the exception, each composed in code from this same domain by `CiSlotAddresses`, never from configuration: the hosted **maven** `/artifacts/maven/maven` root and Maven Central's cache `/mirror/maven/central` as `$QITS_MAVEN_REPOSITORY_URL`/`$QITS_MAVEN_CENTRAL_URL` (qits-896: every repository's committed `.qits-maven-settings.xml` reads exactly those names), `$GOPROXY` (qits-3107), and — **sent again since qits-3004**, after qits-731 had dropped them as derivable — the hosted npm `/artifacts/npm/npm/` root and the npmjs cache `/npm/npmjs/` as `$QITS_NPM_REGISTRY_URL`/`$QITS_NPM_PROXY_URL`. qits-3004 is why: the node's runner may override all five in a CI lease's env with its node mirror's addresses, so a read url is no longer derivable from the domain alone. Recipes read them as `${QITS_NPM_REGISTRY_URL:-<the derived url>}` (and likewise for the rest) and hand all four maven/npm ones to every image build as build args; publishing, image push targets, `.npmrc` `_authToken` keys, the lockfile origin check and the bump automations that write a lockfile stay on `$QITS_DOMAIN`. `qits.mirror.maven-central.enabled`, the old empty-string kill switch, stays gone | `qits.ci.domain` |
| out | the namespace a published image goes under, as `$QITS_IMAGE_REPOSITORY` in **every** step container; the image is `registry.qits.$QITS_DOMAIN/$QITS_IMAGE_REPOSITORY/<application>:$QITS_VERSION` | `qits.artifacts.image-repository` |
| out | qits-workspaces, as `$QITS_WORKSPACES_URL` (`https://workspaces.qits.<domain>`) in **every** step container | `qits.ci.domain` |

**Every step row above is one plane.** A run's slot runs on a qits-system target and is told the
public name of each service, `https://<host>.qits.<domain>`, composed by `targethost/CiSlotAddresses`
from `qits.ci.domain` (`QITS_DOMAIN`) and the service's own path. It joins no docker network, is
given no extra host, and its credential is the run's `ci-run` token. The second plane — a step on
qits-net, told each service's wire alias — was deleted in qits-515, with the keys that spelled those
aliases: `qits.ci.container-daemon-url`, `qits.ci.container-git-url`, `qits.ci.network`,
`qits.ci.buildkit.enabled`, `qits.ci.buildkit.registry-host`, `qits.ci.docker-auth-hosts`,
`qits.ci.daemon-binary-url-template`, `qits.ci.workspaces-url`, `qits.artifacts.npm.hosted-url`,
`qits.artifacts.docs.url`, `qits.mirror.maven-central.build-url`,
`qits.mirror.maven-central.step-url`, `qits.ci.runner.internal-url` and
`qits.ci.runner.artifacts-internal-url`.

### Runs are CI leases on a qits-system target

**A run is one CI lease** (epic qits-1481, qits-1544). There are no runners any more: the runner
API (`/ci/api/runners…`), its install script, its socket (`/ci/runners/socket`), the `ci_runner`
table, the quarantine and health check, the runner lifecycle events and the `ci-runner` /
`ci-runner-registration` idp clients and tokens are deleted. `targethost/` is what replaced
`runnerhost/`:

- **`CiLeases`** asks qits-system for a run's lease when the run is queued, on one
  `ci-lease-requests` thread: it mints the run's `ci-run` token **first**, records the launch the
  slot's daemon will name (`CiDaemonRegistry.registerLaunch`), and `POST /system/api/leases`
  `{slotType: CI, ownerRef: <runId>, priority, spec}`. The priority is `CiRunOrdering.leasePriority`
  — 100 for a release run, plus 3 − the run's priority rank — so qits-system's `priority desc,
  requested_at asc` reproduces this service's tiers. The lease id and the launch go onto the row
  (`ci_run.lease_id`, `inflight_*`) in one conditional UPDATE; a lease that cannot be recorded is
  ended again and its token given back.
- **The spec** (`CiSlotSpecs`) is the `qits/build-images/ci-slot` image pinned by digest at accept
  (`pinStepImages`), on the registry's public name; the run's environment without any per-step part
  (`QITS_CI_STEP_INDEX` rides each `RunStep` instead); user `1001`; limits
  `qits.ci.slot.{memory,memory-swap,pids-limit,cpus}` (6g / 6g / 4096 / 2). qits-system refuses
  `BUILDKIT_HOST`, `HOME` and `CLAUDE_CONFIG_DIR` in a spec, and user 0; this service sends none of
  them. The slot's command rides the env too: the spec has no entrypoint field, so
  `QITS_CI_BOOTSTRAP` carries `CiSlotSettings.BOOTSTRAP` and the ci-slot image's entrypoint runs
  `/bin/sh -c "$QITS_CI_BOOTSTRAP"` as user 1001 with `HOME=/work/home`. It writes only under
  `/tmp`, `/work` and `$HOME`, fetches the pinned daemon with `$QITS_TOKEN` and execs it; the
  daemon's worktree is `/work/<runId>`.
- **The lease's progress** arrives as `TargetLeaseChanged` (owner `qits-ci`, slot `CI`) on the bus,
  as a read when the slot's daemon dials in, and from a reconcile every
  `qits.ci.target-leases.reconcile-interval` (`PT30S`). `GRANTED`/`RUNNING` claims the run
  (`RUNNING`, `target_id`) and drives it on a `ci-run-<id>` thread. A lease `FAILED` or `EXITED`
  before the daemon said `Initialized` is the run's first step `LAUNCH_FAILED` with the lease's
  detail. The reconcile also ends a lease no live run names (older than two minutes) and asks a
  lease for a queued run that has none.
- **`LeaseStepRunner`** is the step seam: every step is a `RunStep` over the one daemon connection,
  and the run's close is `Close`, the lease ended (`DELETE /system/api/leases/{id}`) and the token
  deleted — **except after a green release-request QA run whose slot can be held** (epic qits-732):
  that lease stays open, its token kept, for at most `qits.ci.release-hold.timeout`, and the release
  run that follows continues in it (`Continue`) and closes it at its own end. See "Holding the slot
  between the phases" in [`docs/step-execution-flow.md`](docs/step-execution-flow.md).
- **`LegacyRunnerClients`** is a boot one-shot that gives back every `ci-runner` client and
  `ci-runner-registration` token this service still owns at qits-idp.

**What a step may declare changed with it.** `image:` is ignored, with one line on the first step's
output: `step images are ignored: every step runs in qits/build-images/ci-slot`. `docker: true` is
`CONFIG_ERROR`: `docker steps are not supported: steps run in qits/build-images/ci-slot without
Docker`. `build: true` stays — an image build is the target's builder's.

**A run's credential is a `ci-run` TOKEN**, one per run, minted before its lease and deleted at its
close (and as soon as its lease is seen to have ended). The slot gets `$QITS_TOKEN` and
`$QITS_TOKEN_SUBJECT` (and `$QITS_MAVEN_AUTH_USR`/`_PSW`), and `CiSlotSettings.BOOTSTRAP` turns the
token into the daemon download's bearer, the git helper, maven settings, `~/.npmrc` and the docker
document (`token:<value>` per public registry host). On a qits-ci that commissions nothing
(`quarkus.oidc-client.qits.client-enabled` off, the shipped posture) no lease is asked for: the run
waits `QUEUED`. `CommissionReconciler` reaps a `ci-run` token whose run is no longer
`QUEUED`/`RUNNING` once it is ten minutes old.

**A slot is told the public name of every service.** `targethost/CiSlotAddresses` composes each
address from `qits.ci.domain` (`QITS_DOMAIN`): `$QITS_CI_DAEMON_URL`
`wss://ci.qits.<domain>/ci/daemon`, the daemon binary on `registry.qits.<domain>`, the clone url on
`githost.qits.<domain>`, `$QITS_WORKSPACES_URL`. With no public domain no lease is asked for.

**The slot's daemon is matched to its launch by the launch id it names, bound to the run's token**,
and its socket outlives the bearer it was opened with (`daemonhost/SocketBearerLifetime`): the JWT
the ingress gate hands on for the run's `qits_tok_` lives five minutes at most (idp's
`qits.idp.token-introspection-jwt-ttl-seconds=300`), and the connection lasts the whole run. A dropped connection waits
`qits.ci.daemon.reconnect-grace-seconds` for the daemon to dial again; the in-flight `RunStep` is
sent again and the daemon ignores a step index it already ran.

**A qits-ci restart ends no run** (qits-1192, kept for leases). The lease outlives the process; the
successor registers the recorded launch again and continues the run at the first step without a row.
A `RUNNING` row with no lease (a runner's, from before the cutover) is settled
`HELD_BY_A_RETIRED_RUNNER`.

A run read carries `leaseId` and `targetId` where it used to carry `runnerId` and `runnerName`.
`GET /ci/api/runs/queue` answers `{generatedAt, running, queued}`; its forecast counts as many slots
as there are runs running (at least one), since how many CI slots qits-system will grant is
qits-system's.

**Blocking consumers.** The pacts other repositories pin against `/ci/api/runners` (qits-bootstrap-cli's
`createRunner`, `listRunners`, `rotateRegistrationToken`, `greenlightRunner`, and
qits-maintenance-service's `getRunQueue` reading `runners[*]`) have to move with this change in their
own repositories.

The run listing takes the repository as a **query filter, not a path segment**. ci does not own
repositories, so `/repositories/{repoId}/runs` asserted a containment this context does not have —
and put three services under one gateway prefix. `runs` is the entity; `{runId}` stays in the path
because there it is identity rather than scope.

That filter is mandatory, which makes `GET /ci/api/repositories` the answer to the question it
raises: *which* repositories are there to filter by. It returns `repositoryIds` and not
`repositories` because ci holds no repository object — `ci_run.repo_id` is a plain string with no
relation to anything, and these are ids this instance **observed**. It is deliberately narrower than
the trigger engine's candidate list, which also counts whatever the git host lists: a repository ci
has only been told about has no run history to read. Without this endpoint, CI activity that no other
service claims is invisible to a client rather than merely unattributed — and on this platform, where
`qits-local-up.sh` seeds the platform's own repositories straight onto the git host with no
qits-projects row, that is the whole run history.

`?limit={n}` is optional and takes the newest `n`; absent, the listing is unbounded, so nothing that
predates it changes. The ordering (`createdAt desc, id desc`) is what makes "the newest n" a total
answer rather than an arbitrary sample. There is deliberately **no `?offset=` and no cursor** — an
offset over a list that grows at the head re-shows rows under concurrent inserts, and the two things
anyone wants (the newest n, then one specific run) are both already covered. A real history walk
wants `before=<createdAt>`, and that waits for a requirement.

**Two reads exist because the alternative was a request per repository.** `GET
/ci/api/repositories/summary` is `GET /ci/api/repositories` with, per id, the repository's newest run
on any branch (`lastRun`) and its newest run on `main` (`lastMainRun`, null when it has none, and
frequently the same run as `lastRun`). A client drawing "which repositories are there and how is each
doing" used to call the id listing and then one bounded run listing per id — n+1 round trips over the
gateway for one question. Both slots carry the **full** run object, minus `steps` and `live` as every
listing here is, because a second "run summary" type would drift from `CiRunDto` for nothing. The
older endpoint keeps returning bare `repositoryIds` and keeps its name: it names ids, this one names
objects about *runs*, and neither claims ci owns a repository.

`GET /ci/api/runs/active` is the other one: every run on the instance that is `QUEUED` or `RUNNING`,
across all repositories, newest first, no parameters. It is the only read here that is not scoped to
a repository *and* not a listing of them — "what is CI doing right now" has no repository to scope to,
and asking per repository would mean knowing the repositories first and still seeing a different
instant in each answer. It needs no `?limit=`: what is active is bounded by accepted work and the
CI slots qits-system grants, not by uptime. It became answerable only when a queued run became a row
(below).

### The queue, in claim order, with an ETA

`GET /ci/api/runs/queue` answers the question no other route here does: **which build is next, and
when does the queue get to mine.** `/active` is newest-first and that is a documented contract; the
order the queue is leased in was computed by `CiRunOrdering` and thrown away.

    { "generatedAt": "2026-09-19T12:00:00Z",
      "running": [ CiRunDto, … ],     # newest first, as /active is
      "queued":  [ CiRunDto, … ] }    # suggested claim order; index 0 is claimed next

**Queue-wait prediction is qits-ci's to compute, not a client's.** A client reconstructing the order
from a listing would be a second implementation of four ordering criteria, a topological pass and a
private priority rank table — against rows that do not carry half of what the decision reads. It
would not crash; it would quietly disagree with the order the leases are asked in, and be believed.
So the order travels on the rows, as `queuePosition`, and the reasoning travels beside it as
`ordering` (`{position, kindTier, priority, priorityRank, topologyBlockers: [{runId, repoName}],
selection}`) — because two runs sit in a given order for one of four completely different reasons and
the list itself distinguishes none of them.

**Every duration is relative and there is no predicted clock time anywhere.**
`expectedStartInMillis` and `expectedFinishInMillis` are milliseconds from `generatedAt`; a client
renders "in about 48 min". An absolute instant reads as a promise, is rendered in a timezone this
service knows nothing about, and is wrong by however long the page has been open. One stamp per
response is what makes two rows' durations comparable to each other.

**A prediction is an estimate and must never read as a promise, so an absence says why.**
`predictionUnavailable` carries one of three reasons rather than leaving a bare null:
`RUN_HAS_NO_PREDICTION` (this run's own pipeline has never been measured — about the reader's
repository, and it heals the first time it runs green), `RUN_AHEAD_HAS_NO_PREDICTION` (a run earlier
in the claim order has none, so nobody knows when the slot frees) and `RUNNING_RUN_HAS_NO_PREDICTION`
(a run in flight has none, so the whole timeline is unknown). Those are three different sentences to
the person waiting. **Nothing is silently skipped**: both lists are total, so their lengths really
are the queue's — a row that disappeared would read as "finished" to every client that has not read
the source, and a blank duration would read as "instant".

The rows are ordinary `CiRunDto`s. A queue-specific run shape would drift from `CiRunDto` exactly as
a second copy of the ordering math would, and for the same reason: nobody notices until they
disagree.

**The forecast is attached to every non-terminal row of a response and to no terminal one**,
whichever route produced it. So a `QUEUED` or `RUNNING` run carries its position and its ETAs in a
repository's own listing exactly as it does here — an ETA that depended on which page asked would be
a different number for the same fact — while a finished run carries none on any route, because it has
left the queue and there is no position it could hold. That is also what keeps it cheap: a response
holding nothing in flight reads no queue at all.

### Every run listing carries step boundaries now, and none carries step output

`GET /ci/api/runs?repositoryId=`, `GET /ci/api/runs/active` and `GET /ci/api/runs/finished` all carry
`steps` (as `{stepIndex, image, status, exitCode, startedAt, finishedAt}`, with `output` **null**)
and `live` (as `{stepIndex, startedAt}`, with `output` **null**). The single-run read,
`GET /ci/api/runs/{runId}`, is unchanged and still carries both outputs.

Their contract was always "without step **output**", and the output was the only reason the whole
object was dropped: it is unbounded, repository-controlled and the only heavy part of a row. A step's
two host-stamped instants and its index are a few dozen bytes, and they are what makes a segmented
progress bar *boundary-true* — one bubble per planned step, each filling against its own expected
duration, none of them beginning to fill before its step really started.

**Consumed by qits-ui-components.** `QitsStepProgress` in
`components/qits-ui-components/qits-ui-components-jslib` reads `expectedStepDurationsMillis` for the
widths and these two fields for the fills. It matches
a timing to its predicted step **by `stepIndex`, never by array position**, because qits-ci persists
a step at its end and a mid-run listing legitimately holds fewer step rows than the pipeline
declared. Both fields are optional on that side, so an older qits-ci draws a track of empty bubbles
showing only the expectations. **The field names above are the contract**: `stepIndex`, `startedAt`,
`finishedAt` on a step row and `stepIndex`, `startedAt` on `live`.

Carrying them on one listing and not the others was the worst of the three options — a run tree
drawing a *finished* run as an entirely empty bar is not a cautious answer but a wrong-looking one,
and a bar whose truthfulness depends on which page you are looking at is worse than either answer
applied consistently.

**The one real cost, stated rather than discovered.** `GET /ci/api/runs?repositoryId=` is unbounded
when `?limit=` is absent, and a client may re-ask without a limit once a limited
answer comes back full. So this widening is paid per historical run on that one route: one indexed
step read per run with a `startedAt`, plus a few dozen bytes per step on the wire. Still the right
trade — what is carried is a step's timings and not its logs — but weigh any *further* widening of
these rows against that multiplier rather than against the bounded listings'.

`GET /ci/api/repositories/summary` is deliberately outside all of this: its two run slots stay
step-free, since a summary is a rail of "how is each repository doing" and not a place a bar is
drawn.

### A run says which phase of a release it is

`CiRunDto.phase` is `RELEASE_REQUEST` (P1, the QA run at `release/<id>@mergedSha`), `RELEASE` (P2,
the publish run at `<version>@commitSha`) or **null** for a run that is not part of a release at all.
The column has existed since `V17__run_phase.sql`; the mapper simply never copied it, which left a
client holding a release request's runs unable to tell phase one from phase two except by matching
`triggerEventName` against two strings it had to know. Null means *no phase*, never *unknown phase*:
the decision is the trigger event's name and nothing else. There is no value for the deploy phase,
because qits-ci does not execute it.

**There is no push intake, and the two it used to be are both gone.** It was `POST
/ci/api/events/post-receive` — fire-and-forget, so a qits-ci that was down when a push landed simply
never built it — then `bus/ScmPublishCommitListener`, a durable consumption that read the same push
back off the log. On 2026-09-05 the listener went too: the platform runs no CI outside release
requests. Two consequences worth stating:

- **There is no address to keep in step.** Nothing in another repository spells a qits-ci path for
  pushes. What can silently stop CI is a listener that does not subscribe, which is why
  `EventstreamDarknessTest` asserts the trigger engine's bean exists.
- **`ci-push-runs` is a retired consumer id.** Its `consumed_event` rows and its watermark are left
  where they are rather than migrated away, and the id must never be handed to a new listener — one
  inheriting it would inherit a watermark saying every push ever announced had been handled.

**The arrangement does NOT repeat one hop down, and it used to.** A green run was announced to
[qits-deployments-platform-service](https://github.com/QuicklyIterateTheSoftware/qits-deployments-platform-service)'s
`/platform-deployments/api/events/build-succeeded` by `service/…/notify/PdBuildNotifier`, behind a
`PdNotifier` seam in `ci/control`, on every green run. **That whole idiom is retired** — the
notifier, the `PdBearer` credential it carried, the `qits.platform.deployments.intake-url` key and
the port itself.

What replaced it is the bus below: qits-ci publishes through the eventstream outbox and the deployer
consumes with a **durable** subscriber which calls its own announce path. Both halves are durable
where the POST was fire-and-forget — an unreachable qits-events leaves the event in this process's
outbox, and a disconnected or restarting deployer catches up from the log — so a deployment is
delayed by an outage rather than lost to one.

**Which event deploys has since changed, and it is no longer this one.** The deployer subscribed to
`BuildSuccessful` when the POST retired; it subscribes to `SoftwareRelease` now, because a green
build stopped being a reason to put anything live. So `BuildSuccessful` is a verdict about a commit —
qits-projects' release-request gate is what reads it — and a deployment follows this service's
`SoftwareRelease`, published once per artifact a release pipeline publishes. A repository whose
pipeline publishes nothing deploys nothing, however green it goes.

That is worth the whole paragraph because the loss was measured. The call was one POST whose failure
was swallowed at debug, and a bootstrap paid for it: qits-platform-idp was redeployed minutes before
a green run finished, the single attempt hit the refusal window that left behind, and the deployment
never happened with nothing anywhere saying so. The first answer was bounded retries in the notifier
— 5s, 15s, 45s, 2m, then a warning — which narrowed the window and kept the shape: still
at-most-once past three minutes, still a POST that only this process knew it owed. The bus pair has
no such window, and the retries retired with the notifier that grew them.

**The deployer's HTTP intake stays, at a different path.** `/events/build-succeeded` is gone at that
end too and answers 404; what takes its place is `POST /platform-deployments/api/events/software-released`,
the manual and recovery door a bootstrap replay knocks on by hand. What went away is qits-ci knocking
on any of it. So this repository configures no address for the deployer at all, and presents a
credential to nobody — the `quarkus.oidc-client` extension went with `PdBearer`.

**A green run is announced to nobody in particular.** The transition publishes a
`BuildSuccessful` event to [qits-events-platform-service](https://github.com/QuicklyIterateTheSoftware/qits-events-platform-service),
through the `RunAnnouncer` seam in `ci/control`, implemented by
`service/…/bus/BuildSuccessfulAnnouncer`. Only `SUCCESS` announces — a red run, a `TIMED_OUT` run, a
`CONFIG_ERROR` and a discarded run announce nothing. It is a *statement* anything on the platform may subscribe to
rather than a request addressed to one service, which is exactly why the deployer could move behind
it — and then off it again, to `SoftwareRelease` — without qits-ci learning anything about deploying
either time. What reads it today is qits-projects' commit ledger, and through it the release
request's quality gate. It is a
`PUT` at a UUID the publisher picks, so a retry is a replay rather than a duplicate; a delivery that
does not land goes to an outbox in this process and is retried on a schedule; and it carries the
run's own `finishedAt` as the event's `occurredAt`, plus `imageDigest` — which qits-ci never has,
since a step publishes an image from inside its own container and answers with an exit code.

**A green *release pipeline* announces one more thing per artifact it declared**: a
`SoftwareRelease`, through a third seam — `ReleaseAnnouncer` in `ci/control`, implemented by
`service/…/bus/SoftwareReleaseAnnouncer`. It is a separate port from `RunAnnouncer` because it says
something else: not "a build passed" but "this exact package is in qits-artifacts and you can
install it". It is also the one announcement that is **gated**: it waits for an `SCMRelease` for the
same `(repository, version)`, so a bootstrap replay restoring a release tag publishes silently. See
"The release pipeline, and what it declares" and "The release join".

qits-ci is also the **first consumer** of the same bus: `service/…/bus/BuildSuccessfulListener`
receives its own announcement back off `/events/stream` and logs it. Nothing hangs off that yet; it
is there because a producer nobody has ever seen consume is a bus with an untested second half.

Consuming has **three seams**, and qits-ci uses the third for all of its listeners.
`QitsEventListener<E>` names an event class and gets it deserialized; `QitsRawEventListener` names a
set of event *names* at runtime, may say `"*"` for all of them, and gets the frame itself. Both are
live-only and at-most-once: what is broadcast while a consumer is disconnected, restarting or
mid-cutover is gone. `QitsDurableEventListener` is the answer to that — the library claims each event
for each listener in one transaction with the handler, and pages a per-listener watermark forward
from the event log at startup and on a schedule, so a disconnect is a delay instead of a hole. The
subscribe frame is the union of all three, `"*"` collapsing it to `["*"]`.

**Every qits-ci listener is durable**, because each of them acts on something a lost event would
silently not do: a pipeline that never runs, a release train that stops triggering, a release nobody
announces, a repository whose new name never reaches the rows a release is addressed by. Their
consumer ids — the stable names their bookkeeping is keyed on — are `ci-event-triggers`,
`ci-release-train`, `ci-release-facts` and `ci-repository-rename`.

**Two consumer ids are abandoned and must never be reused**: `ci-push-runs`, which retired with
per-push CI, and `ci-daemon-adopt`, which retired with the daemon pin ladder. Their claim rows and
watermarks are left where they are; a new listener handed either name would inherit a watermark
saying everything it was ever offered had already been handled, and silently skip the log up to that
point.

**The last of them is a repair rather than an arrival, and it is the one consumer that starts at the
beginning of the log.** A run and a release announcement record the repository's public address
(`project_id`, `repo_name`) once, when they are written, and nothing re-derives it — so a repository
renamed in qits-projects leaves both stale. `service/…/bus/RepositoryRenamedListener` consumes
`RepositoryRenamed` and rewrites them, found by the storage id, which a rename does not move. The
visible symptom is a stale name in `GET /ci/api/repositories/summary`; the expensive one is an
announcement still owed at the moment of the rename, which would publish `SoftwareRelease` naming a
repository the git host no longer answers to and leave the deployment holding a spec read that 404s.
Because the renames it repairs are already on the log, this listener declares `replayFromEpoch` —
bounded by its one signature — where the other four consume from wherever they are.

**The trigger engine says `"*"` permanently**, so this service's
subscribe frame *is* `["*"]`: the event names it cares about live in other repositories' files and
change with every push, and a listener that waited to read config before naming anything would never
open the stream it reads config over. `BuildSuccessfulListener` no longer appears on the wire and is
unaffected, because dispatch filters and the wire never did.

**Every event carries a nullable `parentId`** — the event that caused it — so a release train is a
chain in the log rather than a set of rows distinguishable from coincidence only by their
timestamps. It is envelope data, stamped by `QitsEventBus.publish` and never declared by an event
class, and it is filled in from an explicit argument or from `CausationScope`, the ambient
thread-local the dispatcher establishes around each listener call. **Every run qits-ci records has a
cause and says so**: a run's `BuildSuccessful` carries the event that triggered it, which is what
makes release → build → deploy one chain rather than a set of halves with roots in the middle. A
root is what is left for a run nothing announced, which today means only a historical push row. The rules that bite are in AGENTS.md under "The event bus" and, for the library itself, in
qits-eventstream-javalib's own AGENTS.md.

Both halves are **dark in `%dev` and `%test`** (`qits.eventstream.enabled`), the same posture the
OTLP exporter takes, and a deployment without a qits-events is a supported configuration in exactly
the way a deployment with no deployer is.

ci never touches the bare origins on disk, and it clones nothing: it **reads the one file** off the
git host's content routes — `GET <qits.ci.git-host-url>/git/<projectId>/<repoName>/blob/<rev>/<path>`
for a run that carries the public pair and `…/git/<repoId>/blob/…` for one that does not, with `rev`
a sha or a ref name and the resolved commit answered in a `Git-Commit-Sha` header. So it runs on a
machine with no shared filesystem with qits, no local mirror and no `git` binary.

**The trigger path lists `.config/qits/` at `main`, takes the head from the header, and reads each
file at that sha**, so a push landing mid-evaluation cannot mix two commits into one run.

**There is one other read, and it is not about config at all.** When a step container reports it
could not check the run's commit out, ci asks the host whether the repository still *holds* that sha
(one tree read at the sha). Gone means the commit was force-pushed away after the run was accepted,
so the run is discarded rather than left red blaming a commit whose build was never broken; held
means the clone failed for some other reason and the red stays. A host that could not be asked says
neither, and is never read as gone. This used to be the second half of the push path's config read;
it is `CiConfigSource.commitHeld` now.

## The `steps:` grammar

Every pipeline on the platform is the `steps:` half of a `.config/qits/ci-event-*.yml`. It is a list
of steps and nothing else, and everything additive since has stayed additive over that core:

```yaml
steps:
  - image: qits/build-images/maven-base:latest # required — the container this step runs in
    user: build                                # optional — else the image's own user (root)
    script: ./mvnw -B -ntp verify              # required — bash, run in the checkout
  - image: qits/build-images/ci-base:latest
    docker: true                               # optional, default false — see the warning below
    timeout-seconds: 3600                      # optional — else 30 minutes (qits.ci.step-timeout-seconds)
    script: |
      ref="registry.qits.$QITS_DOMAIN/$QITS_IMAGE_REPOSITORY/qits-gateway:$QITS_CI_SHA"
      docker build -t "$ref" -f docker/Dockerfile .
      docker push "$ref"
      docker rmi "$ref" || true
```

Unknown **per-step** keys are never read, so a repo may carry config for a newer qits-ci; unknown
**top-level** keys are a parse error, because at that level an unread key is a selection that
silently widens (see "The file every repository commits"). Keys that *are* known and unreadable
(`timeout-seconds: soon`, `docker: yes-please`, `user: build:root`) name the file and record no run:
a repo that meant to bound a step, to ask for a socket or to drop root must find out. **`gating:` is
refused at both levels** rather than ignored — the key is retired (ticket 9441bc6e), every step of a
pipeline gates, and a run's verdict is its outcome; the refusal says so and names the ticket.

**A step could once declare `branches:`** — a list of matchers over the run's branch, absent meaning
every branch, with a skipped step recorded `[step not bound to branch <branch>]`. It was a
`ci-post-receive.yml` feature and always a parse error in a trigger file, because an event-triggered
run's branch is the trigger's single decision, made once before any step exists: a per-step filter
over it is decoration or a step that can never run, which reads exactly like one that never got its
turn. Per-push CI retired and the filter went with it on 2026-09-05. **The key is still refused**,
loudly and by name, so a repository that still carries one is told rather than having it ignored;
"release only if the tests passed" needs no filter anyway, because steps are sequential and a failing
one stops the loop. `SKIPPED` therefore means one thing again: the loop never reached this step.

### The image floats in the recipe and is fixed for the run

**Since epic qits-1481 a step's `image:` is ignored**: every step of a run runs in the run's one
`qits/build-images/ci-slot` container, and the first step's output says so once (`step images are
ignored: every step runs in qits/build-images/ci-slot`). What follows still holds, for that one
reference: the run pins `qits/build-images/ci-slot:latest` by digest at accept, and the lease's spec
names that digest.

**A recipe names `qits/build-images/*:latest` and that stays true.** A version named only in a
recipe gets no keep from qits-platform-maintenance's pins API, so docker GC would eventually evict
the image the whole estate boots from; and twenty repositories pinning by hand is twenty commits per
toolchain release. So the tag is the right thing for a repository to write.

**What is not right is a build resolving that tag more than once.** A step's image reference used to
be carried through to every container start verbatim, so each step asked the registry for `:latest`
at whatever minute it happened to start — and a publish from qits-build-images-oci landing between
step 2 and step 3 meant a run that verified against one toolchain and published from another, with
nothing anywhere saying which.

**So a RUN fixes what a recipe floats.** When a run is accepted, each *distinct* reference its steps
name is resolved once to an immutable digest — `HEAD <artifacts>/v2/<name>/manifests/<tag>`, and the
`Docker-Content-Digest` the OCI distribution spec makes the registry answer with — and every step of
that run is launched with that digest. Two steps naming one tag get one digest by construction, and
the mapping is recorded on the run (`ci_run.step_images`, `V21`) so a finished build says what it ran
inside. It is `archetype_rev`'s twin: that column says which recipe ran, this says which image ran
it.

Four answers, and each is a different sentence about the run:

- **Pinned** — the platform's own registry answered. The step boots `…/qits/build-images/ci-base@sha256:…`.
- **Already pinned** — the recipe named a digest itself. No registry is asked, and the reference is
  spent verbatim: re-resolving somebody's deliberate pin is this whole defect wearing the fix's name.
- **Foreign** — `alpine:3`, `docker:28-dind`, anything naming another registry. qits-ci holds no
  credential for those stores and no address to them, so the reference is launched as written and the
  run records **no** pin for it, which says "this reference floated" out loud rather than leaving it
  assumed.
- **Unresolvable** — it is ours and the registry did not answer, or answered that it holds no such
  tag. **The run is not accepted**, and the event is left OWED so a sweep asks again: nothing was
  learned about which tool the build would use, and starting it anyway is exactly the floating build
  this closes. A registry blip therefore delays a run instead of silently floating it — the same
  trade an unreadable `release.yml` already makes.

`ci_step.image` keeps the reference **as spelled** — `qits/build-images/ci-slot:latest`, no
registry host (qits-757) — deliberately: it is what the duration prediction samples history by, and
a digest there would reset every pipeline's history on every build-image publish. The step row is
the reference, the run row is the bytes. A bare reference is this platform's when its first path
segment is `qits.artifacts.image-repository`; its pin is addressed under the derived public name
`registry.qits.<domain>`. There is no registry host key and no switch turning resolution off any
more (qits-757); V41 stripped the host older step rows carried.

### Running a step as somebody

`user:` is a passwd name or a bare uid, and it becomes the container's `--user`. Absent means the
image's own user, which is root for every base image the platform builds on.

**It is a declaration rather than something a script does, because a script cannot do it.** A step
container is started `--cap-drop=ALL`: without CAP_SETUID and CAP_SETGID `su` cannot switch user at
all, and without CAP_CHOWN even root cannot `chown` the checkout. Measured 2026-08-12, on
qits-containers' first real run — `chown: /workspace: Operation not permitted`. The only moment a
user can be chosen is the launch, which is what this key reaches.

**The image has to back the name with a passwd entry.** Docker accepts an unknown uid happily, but
anything calling `getpwuid` fails for a user that exists only as a number — and that is the reason
this key exists at all: zonky's embedded postgres refuses to `initdb` as uid 0 and looks the user up.
`maven-base` carries `build` (uid 1001) and pre-creates `/workspace`, since a non-root container user
cannot make a directory at the root of the filesystem.

**Since epic qits-1481 every step runs as user `1001` in the run's ci-slot container**, which is
what the lease's spec states for the whole container; a step's `user:` still parses, and changes
nothing a step can observe (it was `build`, uid 1001, on every step that declared one).

**`docker: true` is a `CONFIG_ERROR`** — `docker steps are not supported: steps run in
qits/build-images/ci-slot without Docker`. No step gets a docker socket: the slot is a container on a
qits-system target and the socket would be that target's root. The run is recorded with the
declaring step failed and nothing is leased.

**`build: true` stays**, and is how an image is built: `$BUILDKIT_HOST` is the target's builder,
which the target sets in the slot (a lease spec may not), and a recipe calls `buildctl … --output
type=image,name=registry.qits.$QITS_DOMAIN/…,push=true`, passing its secrets in file form. A recipe's
`${BUILDKIT_HOST:?}` guard stops a step naming the cause when no builder is there.

**A registry that wants a login gets one, the credential is this run's own, and the step's script
says nothing about either.** The run's `ci-run` token is minted before its lease is asked for, and
the slot gets it as `$QITS_TOKEN`; the git credential helper the bootstrap writes answers the clone
host with `oauth2` and the token, and `$DOCKER_CONFIG` points at a `config.json` under `/tmp` — never
in the checkout — whose entries are `token:<the token>`, one per public registry host
(`registry.qits.<domain>`, `mirror.qits.<domain>`). The run's end deletes the token.

**There are no `qits.ci.registry-auth.*` keys any more.** The credential used to be one static pair
in a deployment's environment, shared by every run of every repository; a deployment still setting
them is setting nothing. What decides whether anything is commissioned is
`quarkus.oidc-client.qits.client-enabled` — off (the shipped default) and no lease is asked for: a
run's only credential is the token, so the run waits `QUEUED`.

**A commission that could not be made asks no lease**: the run waits `QUEUED` and the reconcile
tries again, rather than leasing a slot with no credential — an unreachable idp must not surface as a
mysterious push 401 minutes later.

**The commission states which Git refs the run may push.** qits-ci reads them from the event that
triggered the run and sends them as `gitRefs` on the token's commission, and qits-githost refuses a
push to any other ref.

| trigger | `gitRefs` |
|---|---|
| `MaintenanceBump` | `["refs/heads/<payload.branch>"]`, the one source branch of a TARGETED bump — the only kind this pipeline still applies (qits-1133). `[]` if `group` is not `targeted`, or the payload names no usable branch. |
| `ReleaseRequestAutomation` | `["refs/heads/<payload.branch>"]` only when it is a plain branch under `maintenance/automations/<payload.kind>/` and the kind is `[a-z0-9-]+`; `[]` otherwise. One arm for every automation kind. |
| `ReleaseRequestChanged`, `SCMRelease` | `[]`. No recipe on these events pushes. |
| `SoftwareRelease` | `[]`. No recipe selects it. The hop files (`ci-event-upstream-*.yml`) that force-pushed `maintenance/<payload.repository>` were deleted on 2026-09-02/03; qits-platform-maintenance follows releases through a `MaintenanceBump` run now. |
| any other event, or none | not stated. The token has no Git scope, as before. |

A qits-idp without the Git-scope contract ignores `gitRefs` and answers 201. So a 400 to a
commission that states refs means qits-idp refused the list. qits-ci then commissions again with
`gitRefs: []`, so the run may push nothing, and logs an error that names the run and qits-idp's
reason. It never commissions such a run without `gitRefs`: that would widen the credential. A 400 to
the `[]` commission fails the step. A run whose trigger states nothing is not affected.

**Two BuildKit variables ride the same scope.** A step declaring `docker: true` also gets
`DOCKER_BUILDKIT=1` and `BUILDX_NO_DEFAULT_ATTESTATIONS=1`. Every step image ships buildx, so the
first turns a silent fall back to the legacy builder into a loud error, and the second keeps a push a
single manifest rather than an attestation index the platform registry does not expect.

**Publishing an npm package needs none of that.** The two npm roots — hosted, where `@qits/*` is
published, and the pull-through cache of npmjs every install resolves through — are dialled by the
*step container itself*, at each service's own host, so an npm publish is an ordinary HTTP step with
no socket, no `docker: true` and no root-equivalence. **They are code, not configuration**
(qits-731): every step is told `$QITS_DOMAIN`, the platform's bare public domain, and the roots are
`https://registry.qits.$QITS_DOMAIN/artifacts/npm/npm/` and `https://mirror.qits.$QITS_DOMAIN/npm/npmjs/`
— two constant labels and two constant paths. No URL variable carries either.

**Both hosts answer 401 anonymously, and the credential is already in place.** qits-ci's bootstrap
appends `//registry.qits.$QITS_DOMAIN/:_authToken=$QITS_TOKEN` and the same line for the mirror host
to `~/.npmrc` before the step's script starts; npm walks a registry url up to its host when it looks
a token up, so one line per host covers every path under it. A step that writes its own `~/.npmrc`
from scratch has to write those lines too — `npm-library.yml`'s `write_npmrc` is the worked example:

```sh
qits_domain=${QITS_DOMAIN:?this step was told no QITS_DOMAIN}
npm_hosted_url="https://registry.qits.$qits_domain/artifacts/npm/npm/"
npm_proxy_url="https://mirror.qits.$qits_domain/npm/npmjs/"
( umask 077
  printf 'registry=%s\n@qits:registry=%s\n' "$npm_proxy_url" "$npm_hosted_url" > ~/.npmrc
  printf '%s:_authToken=%s\n%s:_authToken=%s\n' \
    "${npm_hosted_url#*:}" "$QITS_TOKEN" "${npm_proxy_url#*:}" "$QITS_TOKEN" >> ~/.npmrc )
```

`#*:` is parameter expansion, not a comment: it turns the url into the `//host/path/` form npm keys
credentials by. The `:?` fails fast rather than falling back: every qits-ci that runs a recipe sends
the domain, and the composed prelude demands it before the script starts.

Maven has the same network posture, and it is the one pair of these addresses qits-ci hands over as
URL variables rather than leaving to the recipe (qits-896). The hosted repository root is
`https://registry.qits.$QITS_DOMAIN/artifacts/maven/maven` and Maven Central's cache is
`https://mirror.qits.$QITS_DOMAIN/mirror/maven/central`; every step container gets them as
`$QITS_MAVEN_REPOSITORY_URL` and `$QITS_MAVEN_CENTRAL_URL`, composed from `$QITS_DOMAIN` by
`StepAddressPlane` rather than read from configuration — the names every repository's committed
`.qits-maven-settings.xml` already reads (`${env.QITS_MAVEN_REPOSITORY_URL}` as the mirror for
server id `qits-maven`, `${env.QITS_MAVEN_CENTRAL_URL}` to activate the central-proxy profile). The
maven recipes still export both themselves too — harmless, since the value is identical — because a
repository that overrides an archetype's slots (the runner daemons do) would otherwise have to
re-derive them by hand; a recipe that must bypass the mirror can `unset QITS_MAVEN_CENTRAL_URL`.

**A lockfile is installed as committed, and never rewritten** (qits-731). npm fetches every tarball
by the `resolved` URL its lockfile pins and never asks the configured registry, so a lockfile is an
address list; every one on the platform is committed resolving against
`https://registry.qits.$QITS_DOMAIN/` (the hosted `@qits` scope) or `https://mirror.qits.$QITS_DOMAIN/`
(everything else, through the npmjs cache). The recipes used to `sed` those origins in every step;
none does now. **The composed prelude checks it instead**: before a step's script, it runs
`/tmp/qits-lockfile-origins.sh` over every `package-lock.json` in the checkout outside
`node_modules`, and fails the step naming the file and up to five entries when a `resolved` URL starts
with neither origin. A recipe that materialises a submodule after the prelude (java-service's webui)
runs the same file again. To fix a lockfile it names, regenerate it with the two `npm_config_*`
variables below set and commit it.

**A Go module builds only from the checkout and from `GOPROXY`** (epic qits-3101). A `go.sum` names
no host — the go command fetches every module through `GOPROXY` and checks it against `go.sum` —
so the prelude's `/tmp/qits-go-origins.sh` checks what can get around that, reading each file with
`go mod edit -json`/`go work edit -json` and the environment with `go env` (so quoting, the go env
file and `GOROOT/go.env` are read as go reads them): a `replace` or `go.work`
`use` naming an absolute path or a directory outside the checkout, `GOFLAGS` with `-insecure`, `-modfile`
or `-mod=mod` in any spelling, `GOINSECURE`, a `GOPROXY` entry that is not `https://`, `direct` or `off` (unless it is exactly one of the
plain `http` entries of `QITS_NODE_GOPROXY`, below), a `GOSUMDB` other than
`sum.golang.org` (optionally through an https address under `qits.$QITS_DOMAIN`), a `GOWORK` other
than `off` or a go.work in the checkout, and a `GONOSUMDB`/`GOPRIVATE`/`GONOPROXY` naming anything but
the platform's own module prefix `qits.$QITS_DOMAIN`. It says nothing in a tree with no `go.mod`.
The lease sets `GONOSUMDB=qits.<domain>` for every step, and `GOPROXY` in the same place
(`CiSlotAddresses.Plane#goProxy`) once qits-mirror serves Go modules (qits-3107).

**On a node with the artifacts mirror on, Go reads through the node mirror** (qits-3308), like Maven
and npm (qits-3004). The node's runner replaces the lease's `GOPROXY` with the node mirror's two Go
paths, then `off`, and sets `QITS_NODE_GOPROXY` to the same value. The node mirror is plain
`http://<gateway>:47380`, so the origin check accepts a plain `http` entry only when it is exactly one
of `QITS_NODE_GOPROXY`'s, each `http://<IPv4>:<port>/artifacts/registry|mirror/<path>`; any other is
refused as before. Go takes an `http` GOPROXY entry without `GOINSECURE` (that is for direct VCS
fetches), and sends `GOAUTH` and netrc credentials over https only, so the node mirror gets none: it
reads upstream with its own credential. `go.sum` and the checksum database check every module as
before. A Go image build gets the value through its `GOPROXY` build arg. Go falls through to the next
entry only on 404 or 410, so a node mirror that fails mid-run fails that run's misses (502), as for
Maven and npm; the next lease is routed only after the runner reaches the mirror again.

**No credential goes to the node mirror from Maven or curl either** (qits-3401). A credential goes
only to an https host under `qits.$QITS_DOMAIN`. Measured on Maven 3.9.12 against a stand-in that
records headers: the `-gs` settings' `httpHeaders` are sent on every request (a library's own
settings declare no server, so all of its requests carried the bearer), and the
`QITS_MAVEN_AUTH_USR/PSW` pair of a repository's own settings is sent as Basic after a 401. So the
bootstrap gives `qits-maven-network`/`qits-central-proxy` the bearer only while their address is
https on the platform (or unset), and empties the pair while either Maven address is not. The
JaCoCo agent fetch in the three Maven QA recipes sends its bearer by the same rule, and the jar
must match the SHA-256 pinned beside its version, or the step fails. The pin ITs' downloads follow
the same rule (`QitsTokenAuth`). A Java image build reads the https addresses its Dockerfile names;
a Dockerfile that reads the routed `QITS_MAVEN_*` build args must empty its credential for a
non-platform address itself.

**The `~/.npmrc` form only works for a repository that commits no `.npmrc` of its own.** npm and
pnpm rank a project `.npmrc` above the user one, so in a repo that commits registry routing (a
frontend pointing developers at the host-published port), the preamble above is written and then
silently ignored. Such a repo's step uses the environment form instead, which outranks both files:

```sh
env npm_config_registry="https://mirror.qits.$QITS_DOMAIN/npm/npmjs/" \
    "npm_config_@qits:registry=https://registry.qits.$QITS_DOMAIN/artifacts/npm/npm/" \
    pnpm install --frozen-lockfile
```

**Every step container is told which repository it is building, in both coordinate systems.**
`$QITS_CI_REPO_ID` is the git host's storage id, exactly as it always was — after the identity
cutover an opaque UUID — and beside it are `$QITS_CI_PROJECT_ID` and `$QITS_CI_REPO_NAME`, the public
pair `/git/<projectId>/<repoName>` is built from and the one a person reads. The two new variables
are **empty rather than absent** when the run's push was announced id-addressed, so a step reads one
shape whichever way its run arrived. `$QITS_CI_REPOSITORY_URL` — what the checkout clones — follows
the same rule: the public address when the pair is there, the id-addressed one when it is not.

**`$QITS_WORKSPACES_URL` is injected on the same reading**, and it is qits-workspaces' root —
scheme, host and port, no path. It existed for one caller: a step that asked for its own repository
to be released POSTed to that service's release door once the tests it followed went green. **That
door is retired.** Releasing is a *release request* against qits-projects now — `POST
/projects/api/repositories/<repoId>/release-requests` — which folds the request's sources onto
`release/<id>`, gates the fold on the QA pipeline this engine runs, and lets Auto Release stamp the
version and announce `SCMRelease`. No pipeline step opens one, and no qits-projects address is
injected into a step container today. The variable stays because it is a step's only address for
qits-workspaces; like the npm pair it is dialled by the step container itself, and its value is
qits-workspaces' public name, `https://workspaces.qits.<domain>`.

**A step calling any platform service must carry a bearer.** Every address a step is told is a
service's own host, whose ingress gate answers an unauthenticated call 401. The credential is the run's
own `ci-run` token: `Authorization: Bearer $QITS_TOKEN`, which the gate introspects. A recipe that
wants the value printed runs `$QITS_PUBLISH_TOKEN_COMMAND`; `$QITS_PUBLISH_TOKEN` carries the same
value. There is no token endpoint to call and no audience to name: the client-credentials exchange
a step used to make at `$QITS_GIT_AUTH_TOKEN_URL` with
`$QITS_COMMISSIONED_CLIENT_ID:$QITS_COMMISSIONED_CLIENT_SECRET` was deleted with those variables
(qits-515).

**A step does not have to compose that exchange itself, and a publish must not.** Every step of a
commissioned run is handed the token twice over:

- **`$QITS_PUBLISH_TOKEN`** — an access token for this run's own client, audience `qits-platform`,
  minted by the container's bootstrap before the daemon starts.
- **`$QITS_PUBLISH_TOKEN_COMMAND`** (`/tmp/qits-publish-token`) — an executable script that mints a
  **fresh** one on every invocation and prints the raw token on stdout, with no `Bearer ` prefix. It
  exits non-zero and says why on stderr when it cannot; a publish that would otherwise continue
  anonymously therefore fails loudly.

Both, because `qits.idp.token-ttl-seconds` and a step's own `timeout-seconds` are both 3600: a
token minted when the container started can be expired by the time a long step reaches its publish,
which is always the last thing it does. Read the variable in a short recipe and run the command in
one that is far from its container's start — `curl -H "Authorization: Bearer $($QITS_PUBLISH_TOKEN_COMMAND)"`.
Neither is gated on the run's phase or on `docker:`: a release-request (QA) run publishes too. Both
are absent whole on a deployment that commissions nothing, which is how a recipe tells that it
cannot authenticate at all. The script is the **one** token exchange in a step container —
`qits-git-credential` calls it rather than carrying a second copy, and differs only in swallowing
its failure, because a missing credential must not break an unrelated fetch.

## The file every repository commits: `.config/qits/ci-event-*.yml`

This is the only thing that runs a pipeline. A repository commits **event triggers**: files that name
a domain event off the platform's bus and a selection over its payload, and run their own pipeline
when both hold. The motivating shape is the release train — a library
releases, every consuming SPA's event pipeline commits the version bump, each SPA's own release
fires the pipelines of the services embedding it — where each hop is one repository declaring, in
its own tree, which upstream events it cares about.

```yaml
# .config/qits/ci-event-ui-components-released.yml
event: BuildSuccessful          # the event NAME (its signature), matched exactly
when:                           # the selection — omit it to fire on every event of that name
  - repoId: { exact: qits-spa-ui-components }
    branch: { exact: main }
steps:                          # the `steps:` grammar above
  - image: qits/build-images/node-base:latest
    script: ./bump-ui-components.sh
```

- **The `*` is yours and is completely ignored.** It names the trigger for humans. A repository may
  have any number of these files; each is an independent trigger with its own pipeline, and two of
  them matching one event are two runs by design.
- **They are read from the head of `main`**, not from a commit — the trigger DECIDES at `main`, so
  a pushed branch cannot alter the CI that gates it. What the run *builds* is `main`'s head too,
  unless the file declares **`checkout:`** (below), in which case the run builds the commit the
  event names. Either way the run records the branch and sha it built.
- **The two release events are the exception, and they need no `checkout:` to be.** A
  `ReleaseRequestChanged` and an `SCMRelease` each name the revision they are about — the fold
  (`backingBranch`@`mergedSha`) and the tag (`version`@`commitSha`) — so a trigger file of
  theirs is recorded at that revision whether it declares the pair or not. A release run is
  never dispatched at `main`: the fold lives on a branch nobody pushed, a tag's commit need not
  be on `main` at all, and a pipeline that gates a revision runs at that revision. An event of
  those two names carrying no usable revision records **no run** and is reported as the broken
  invariant it is. Every OTHER event names no revision in this repository, so `main`'s head is
  not a fallback there but the only revision that exists.
- **Which repositories an event is evaluated against**: the union of what the git host lists (`GET
  <qits.ci.git-host-url>/git` → `{"repositories": [...]}`) and what qits-ci already knows — the
  repositories it has runs for. So a repository seeded straight onto the
  git host is a candidate before it has ever run anything, which is what makes bootstrapping by hand
  ("Triggering one by hand") work at all — and, since a push records nothing, it is now the only way
  a repository becomes one. If the listing cannot be read, that is one WARN naming the url and the
  known set answers alone: an unreachable git host never shrinks the candidate list and never fails
  an evaluation.
- **A file without `event:` is a parse error**, rather than a trigger that never matches: a trigger
  that names no event can never fire, and it must not look like one whose selection simply never
  held.
- `steps:` is the grammar above, `docker: true` and `timeout-seconds:` included. The two keys it
  refuses are **`branches:`** and **`gating:`** — see the notes there.
- The one key it **adds** is **`artifacts:`**, optional, which turns the file into a *release
  pipeline* — see below.
- The other added key is **`checkout:`**, optional, which makes the run build the event's own
  commit — see "Building the commit the event names".

### Building the commit the event names — `checkout:`

```yaml
event: SCMPublishCommit
when:
  - repoId: { exact: qits-githost }
checkout:
  branch: branch                     # payload dot-path — the run's ref
  sha: sha                           # payload dot-path — the commit the run checks out
steps:
  - image: qits/build-images/maven-base:latest
    script: ./mvnw -B -ntp verify
```

- **Both paths are mandatory.** The run row's ref is load-bearing everywhere (the step daemon
  clones `--branch $QITS_CI_BRANCH` and checks out `$QITS_CI_SHA`, `BuildSuccessful` carries the
  pair, the queue collapse keys on it), so an event with no ref in its payload —
  `SCMPublishTag` — cannot use `checkout:`; tag pipelines keep their script-level
  `git fetch refs/tags/…` dance.
- **`branch:` resolves to a ref name, and a tag is one.** The key is named for the run row's column,
  not for what the value may be. `checkout: { branch: version, sha: commitSha }` over an
  `SCMRelease` anchors a run at the released tag — see "The release pipeline" — because
  `clone --branch` takes a tag and `checkout --detach` takes the sha beside it. The engine holds no
  concept of a tag and should not grow one.
- **`optional: true` (default `false`) makes a missing coordinate a fallback rather than a refusal —
  and it is refused outright on the two release events.** Without it the bullet below applies and
  the file loses its run. With it, an event that carries neither value is built at `main`'s head —
  exactly what the file did before it declared a checkout — logged at INFO. Garbage is still
  refused; this arm is about **absence**.
  <br>**On `ReleaseRequestChanged` and `SCMRelease` the flag does nothing and the file gets no
  run**, one ERROR naming the event and the missing half. Those two events each name the revision
  they are *about*, so a run of them at `main` is a release run gating a commit nobody released —
  the defect the whole "read the pipeline from the revision it gates" rule exists to close, reached
  by the one door that was left open. It used to exist for the case where an event *grew* its
  coordinate (`SCMRelease` did not always carry `commitSha`), and that reading justified the defect
  with the defect: an older event is exactly the one whose release nothing should claim to have
  built.
  <br>**What the flag is for now is a file about SOMEBODY ELSE'S release** — repository B reacting
  to A's `SoftwareRelease`, a downstream bump. The coordinate on such a payload is A's, B has no
  revision on that event at all, and `main`'s head is not a fallback but the only revision there is
  — which is what every non-release event's default checkout already answers. Nothing composed from
  `release.yml` declares the flag any more.
- **Decide at main, build at the event's commit.** Discovery, parsing and `when:` still read
  `main`'s head — a branch cannot change its own event pipeline until merged. **This is about a
  committed `ci-event-*.yml` and is not the rule for `release.yml`**, whose slots are read at the
  revision the release event names ("the fourth file", below). Per-commit pipeline
  self-description is what the retired `ci-post-receive.yml` gave, since it read config at the pushed
  sha; nothing offers that trade any more, and nothing asked for it.
- **A payload the paths do not resolve in is one WARN and no run** — there is no truthful
  (ref, sha) pair to record — and only that file's: the repository's other triggers still
  evaluate. Unless the file says `optional: true`, above. Resolved values are validated as
  identifiers before they reach a row, a clone URL or an argv; garbage is refused the same way, and
  `optional:` does not soften that — a value that is *there* and hostile is a refusal, never a
  fallback.
- **A burst collapses per ref.** Queued runs of the same file, event name and ref are
  superseded by the newest accepted one (`DEDUPED`); a run already `RUNNING` keeps running. It is
  modelled on the per-branch collapse the push intake did at accept, which retired with it — a
  release request's re-folds are what burst now. Runs of triggers *without* `checkout:` are never
  collapsed this way — their "main" is a convention shared by distinct events — **and a run that
  took the `optional:` fallback counts as one of those**, because it is one: it is accepted with the
  checkout stripped, so nothing downstream has to remember the difference.
- **Not available in platform pipelines** (`ci/src/main/resources/platform-pipelines/*.yml`): a platform
  run's head comes from the candidate pass, and a checkout there would build an arbitrary sha of the
  repository the payload named. Declared anyway, it is one WARN per event and no run.

### Every step gates, and a red run is a red verdict

A run's verdict is its **outcome**: green announces `BuildSuccessful`, red announces `BuildFailed`,
and nothing qualifies either. A failing step fails the run, everything after it is `SKIPPED`, and
the row is `FAILED` whichever step it was.

**There was a `gating:` key, at two levels, and it is gone** — retired by ticket 9441bc6e, and
declaring it at either level is now a **parse error** naming the file and the ticket. A file or a
step could say `gating: false`, the run's announced verdict was the two flags ANDed, and a release
gate read the result. QA that does not gate is pointless, and it did not merely fail to gate: a run
whose gating step passed and whose non-gating step went red announced no `BuildSuccessful` at all,
only a `BuildFailed{gating:false}` that qits-projects' release gate could neither accept nor refuse,
so the release request parked on "Waiting for a gating CI verdict" indefinitely. Measured once at
fourteen hours, on a single flaky test.

**Work that must not block a release does not belong in a release-request pipeline.** That is the
replacement, and it is a placement decision rather than a flag. What does survive from the two-files-
into-one merge the flag was invented for is the ordering rule: the steps that must run first go
first, because everything after a failure is skipped.

It is a parse error rather than an ignored key deliberately. Unknown *per-step* keys are lenient
here, so deleting the declaration without leaving a refusal behind would have left every repository's
committed `gating: false` quietly read as nothing — which is exactly how the 2026-09-07 retirement of
this same flag came back. `branches:` is the precedent: the key is gone and its refusal stayed.

### The release-request QA phase

The platform runs **no CI outside release requests**. qits-projects keeps, per open release request,
a backing branch `release/<id>` — an octopus merge of the request's sources, refolded whenever the
set changes — and publishes **`ReleaseRequestChanged`** on every successful fold. That branch is
written by qits-githost's merge primitive, which fires no server-side hook and therefore publishes no
`SCMPublishCommit`: without this event the fold exists and nothing builds it. (And a push would build
nothing anyway — see the top of this file.)

**QA's only outputs are its reports to the release request and its verdict.** It publishes
nothing: no image, no package, no jar, no SBOM, and no staged copy of any of them in the registry or
any other store. Nothing a release ships leaves CI until everything is built, and then the publish
phase ships all of it together, so a release that fails halfway has published nothing. A QA step
that wants to keep something for the publish phase keeps it inside CI. (User decision 2026-10-11.)
One step does not follow this yet: the userflow bundle upload at the end of the
`java-service` recipe.

So a repository declares **one** QA pipeline, as the `release-request:` slot of
`.config/qits/release.yml` — see "The fourth file" below for the format. What qits-ci composes out of
it is an ordinary event trigger, and it is worth having the composed shape in front of you because
everything downstream reads it rather than the slot file:

```yaml
# composed from .config/qits/release.yml's release-request: slot
event: ReleaseRequestChanged
when:
  - repoName: { exact: qits-ci-service }
    preRun: { exists: false }    # a qits-projects with no pre-run
  - repoName: { exact: qits-ci-service }
    preRun: { exact: DONE }      # the request's automations are done on this fold
checkout:
  branch: backingBranch          # release/<id>
  sha: mergedSha                 # the fold this run is about
steps:
  - image: qits/build-images/maven-base:latest
    script: ./mvnw -B -ntp verify
  - image: qits/build-images/maven-base:latest
    script: ./publish-userflows.sh
```

**A fold announced with `preRun: PENDING` builds nothing** (qits-1133). A release request's
automations — qits-maintenance's dependency bump and regenerations, `ReleaseRequestAutomation` runs
below — run BEFORE its QA; their commits re-fold the request, so QA of a fold whose automations are
still to come would be a verdict about a fold that is about to be replaced. The selection is two
groups of the existing vocabulary rather than a negation: an absent field builds (the rollout arm,
and every event from before the field), `DONE` builds, and every other value — `PENDING`, or a word
this qits-ci does not know — builds nothing. The event is settled either way; the fold that is done
is announced on its own. `CiReleaseComposer.RELEASE_REQUEST_PRE_RUN_PATH` argues the shape.

**It used to be committed by hand, one `ci-event-release-request.yml` per repository, and there was
a `docs/` template to copy it from.** Both are gone: the template was a copy-paste macro pretending
to be documentation and the thing that made a change to the release cycle a 47-repository sweep, and
the hand-written pair itself was retired in the migration that finished on **2026-09-17**. Zero
repositories in the estate carry either half of it, and the engine has no code left that would read
one — the supersession rule, the fallback and the composed-versus-committed read all went with them
on 2026-09-18. A repository that wants a pipeline on a release event *outside* the slot file writes
an ordinary `ci-event-*.yml`, which is the generic grammar and not a special case.

- **The engine learns nothing new.** `event:` is matched against the frame's name as a string and
  `checkout:` resolves two dot-paths, so this is the existing grammar pointed at a new event —
  discovery, parsing and `when:` still read `main`'s head, and only the run's branch and sha come
  from the payload. A fold cannot alter the CI that gates it by merging in an edit to this file.
- **The payload's fields** are `projectId`, `repoId`, `repoName`, `releaseRequestId`,
  `backingBranch`, `mergedSha` and `changedAt` (which is the envelope's `occurredAt` as well). Only
  a real change is announced: a fold the git host answered `unchanged`, and one that conflicted,
  publish nothing.
- **The run records `releaseRequestId`**, and the API returns it. `mergedSha` names one fold and the
  next re-fold replaces it, so the request id is the handle a cancellation or a retry addresses the
  work by; the sha says which fold the verdict is about. Those two operations exist now:
  `POST /ci/api/runs/cancellations` withdraws a request's CI by that pair, and
  `POST /ci/api/runs/{runId}/retry` re-asks the same question at the same fold. See "Following a run,
  stopping one, and asking again".
- **A burst of re-folds collapses to the newest** with nothing added: the backing branch is stable
  per request, so the existing per-branch collapse (`checkout:`'s) supersedes the queued older folds
  as `DEDUPED`. A fold already `RUNNING` keeps running.
- **Across requests, the newest gating build of a repository wins**: another request's queued or
  running QA run of the same repository is cancelled as `SUPERSEDED_BY_RELEASE_REQUEST` (qits-552).
- **The verdict returns keyed on the fold**: `BuildSuccessful`/`BuildFailed` with `commitSha` =
  the `mergedSha` this run received, which is what qits-projects matches on together with `repoId`.
- **This one phase replaces `ci-event-build.yml` and `ci-event-userflows.yml`.** The two existed
  because a red userflow round must not cost the image and two files cannot share a verdict. The
  second half of that arrangement — a `gating: false` step inside the merged file — is retired
  (ticket 9441bc6e): every step of a release-request pipeline gates, so work that must not block a
  release does not belong in one. What survives is the ordering rule the merge also bought: the
  steps that must run first go first, because everything after a failure is `SKIPPED`.

### The selection

`when:` is a **list of match groups**, and groups are **OR**'d. A group is a **map of dot-path to
matcher**, and its entries are **AND**'d. So one group with two entries is "x and y", two groups are
"x or y", and there is no third nesting form to choose between. A map value may be a **list** of
matchers, also AND'd — the one thing a plain map cannot spell is two matchers on the same path.

```yaml
when:
  - repoId: { exact: qits-spa-ui-components }     # x AND y
    branch: { exact: main }
  - repoId:                                       # …OR: two matchers on one path
      - { prefix: qits-spa- }
      - { exists: true }
    imageDigest: { exists: false }
```

The whole matcher vocabulary is **`exact`**, **`prefix`** and **`exists`** (a boolean). There is no
`regex`, deliberately: `exact` and `prefix` cover the release train, and a regex invites the
complexity a data-only document exists to avoid. Add one when a real trigger needs one.

**Paths are dot-paths into the payload JSON** — navigation only, no wildcards, no filters, no
indexing (`repoId`, `repository.url`; `tags.0` is refused rather than resolved). A missing path is
`exists: false` and fails `exact`/`prefix`. **Values compare as strings**, so a non-string JSON
value compares by its literal: `count: { exact: "3" }` matches the number 3 and `green: { exact:
"true" }` matches the boolean. Quote them — bare `yes` is a YAML *boolean* and `exact: yes` is a
parse error rather than a comparison against `"yes"`.

**Two paths name the repository, and both read its NAME when the event carries one.** A condition on
`repoId` is evaluated against the payload's `repoName`, and a condition on `repository` against its
`repositoryName` — falling back to the literal field when the payload has no name beside it. That is
what keeps every `repoId: { exact: qits-blobstore }` and every `repository: { exact: qits-blobstore }`
in the estate working unedited after the identity cutover, where those id fields became opaque
storage UUIDs. Two spellings because two services publish them: `repoId`/`repoName` on an `SCM*`
event out of qits-githost, `repository`/`repositoryName` on an `SCMRelease` out of qits-projects.
The alias is the **exact top-level path only** — `repository.url` and `outer.repository` resolve
literally, so a payload that means something else by the word is untouched.

**An absent or empty `when:` means unconditional**: the trigger fires on every event of the name it
declared. That is the documented default, and it is why this file is **strict about unknown
top-level keys** where the step list is lenient about them — a mistyped `wehn:` would
otherwise parse as "no selection", and no selection means *every* event. Unknown matcher keys,
non-string match values, malformed structure and duplicate keys are all parse errors too, logged at
WARN naming the repository and the file. **One unparseable trigger file never disables the
repository's others.**

> **A `when:` that matches an event your own build publishes is an unbounded build loop.** A green
> run publishes `BuildSuccessful`; a trigger in the same repository selecting that event runs a
> build, which publishes another `BuildSuccessful`, and so on forever. Each hop is a *new* event id,
> so neither the durable claim nor the run-row dedupe engages — they stop replays, not descendants.
> A `SoftwareRelease`
> trigger has the same shape and one extra trap: an `exact:` on the upstream's repo id is the whole
> defense, and widening it to `prefix: qits-spa-` would close the circle by matching the repository's
> own releases.
>
> **A release pipeline selecting its own repository is the exception, and it is safe for a reason
> worth knowing.** It triggers on `SCMRelease` and publishes `SoftwareRelease` — two names, so the
> circle does not close. Widen that `when:` to the event it publishes and it does.
>
> **A second shape used to need no bus at all**: a *push* pipeline whose script force-pushed a ref
> re-triggered its own pipeline through the post-receive hook — a loop with no event, no trigger file
> and no dedupe anywhere near it. It is unreachable by construction now: an ordinary push triggers
> nothing, and the release train's own steps push no refs anyway — a release is a release request,
> and qits-projects is what folds it, tags it and announces it.
>
> **`checkout:` recreates that shape on the bus.** A
> `ci-event-*.yml` on `SCMPublishCommit` whose step pushes a commit re-triggers itself through the
> very event its own push publishes — the per-branch collapse thins a burst, it does not break the
> cycle (each hop is a new event id). A checkout trigger whose steps push nothing — an image build,
> a docs publish — closes no circle.
>
> **Review is the only guard for both.** Cycle and self-reference detection is a separate future
> feature that builds the graph of trigger declarations across repositories and finds cycles there,
> with its own UX; nothing in this feature guesses at it. The provenance columns a triggered run
> records are the trail it will consume.

### The release phase, and what it declares

A **release pipeline** is an ordinary event trigger with two things added: it selects its own
repository's `SCMRelease` — qits-projects publishes that the moment the release tag is created —
and it declares the artifacts it publishes. It is composed from `.config/qits/release.yml`'s
`release:` slot; the shape below is what that composition produces, which is what the engine, the
run row and the announcer all see.

> **Build the tag, never the event's branch.** The event's `branch` is the release request's backing
> branch, and that branch is deleted in the same operation that creates the tag, so it does not exist
> by the time this pipeline runs. The version, not the branch, is what every coordinate is derived
> from — and since `SCMRelease` grew **`commitSha`**, the version is something `checkout:` can point
> at: `{ branch: version, sha: commitSha }` anchors the run at the tag's own ref and the commit it
> points to. Before that field existed a release pipeline could declare no `checkout:` at all; its
> run was recorded at `main`, and every release run on the platform displayed as `main@<head>` while
> a step script went and found the released tree. **A file declaring no `checkout:` is anchored at
> the same pair now**, so that shape is gone rather than merely discouraged.

```yaml
# composed from .config/qits/release.yml's release: slot
event: SCMRelease
when:
  - repository: { exact: qits-spa-ui-components }   # its OWN id, exact — see the loop warning
checkout:
  branch: version        # the tag's name — a ref, which `clone --branch` resolves like any other
  sha: commitSha         # what it points at
                         # no `optional:` — an SCMRelease that carries neither records NO run, since
                         # a release run at main's head gates a commit nobody released
artifacts:
  - { type: npm, name: "@qits/ui-components" }
  - { type: maven, name: "eu.wohlben.qits:qits-eventstream" }
  - { type: docker, name: qits/qits-stt }
steps:
  - image: qits/build-images/node-base:latest
    script: |
      # Belt: the run is already anchored at the tag, so both lines are subsecond no-ops. They
      # are kept because a step that assumes its checkout is somebody else's promise.
      v="$(printf '%s' "$QITS_EVENT_PAYLOAD" | jq -r .version)"
      git fetch origin "refs/tags/$v:refs/tags/$v"
      git checkout --detach "$v"
      npm ci && npm publish --tag latest
```

**A tag is a ref, and that is the whole of the mechanism.** `checkout.branch` is a path to a *ref
name* — "branch" is what the run row has always called its ref — so pointing it at `version` needs no
tag knowledge anywhere in qits-ci: the daemon clones `--depth 50 --branch "$QITS_CI_BRANCH"`, which
git resolves against tags as readily as against heads (measured against the platform git host, which
advertises tags over smart-HTTP), and `git checkout --detach "$QITS_CI_SHA"` lands on the commit the
event named. Any event carrying a ref name plus a sha can do the same. qits-ci's triggering surface
is unchanged — a tag push is still not a CI trigger and deliberately never became one.

**Keep the two `git` lines.** They are measured working inside a step container and they cost two
subsecond invocations, because the run is always already at the tag: the fetch answers "up to date"
and the checkout is where HEAD is. They used to buy more than that — they were the whole of what
supplied the released tree on the `optional: true` fallback, where the run was dispatched at `main`
and `main` does not hold the released commit at that moment (the flow tags the backing branch,
deletes it, deploys, and finalizes `main` afterwards). **That fallback is gone**: a release event
carrying no usable pair records no run at all, so these lines are a belt over a checkout that has
already happened rather than a second mechanism.

`artifacts:` is a **non-empty list of mappings**, each exactly `{type, name}` plus an optional
`publish`:

- **`type`** is `npm`, `maven`, `docker` or `daemon`, and nothing else. The keyword is also the value
  on the wire. `daemon` names a **platform daemon binary** — `qits-ci-daemon` and its kind:
  executables qits-artifacts holds and the platform downloads and runs, rather than packages a
  third-party tool installs. It is a type so the release train can announce the one binary every CI
  run depends on; the PUT that publishes it is a step in that repository's own pipeline, exactly as
  `npm publish` is.
- **`name`** is the **exact package name**, non-blank. A scoped npm name has to be quoted — `@` is
  a reserved YAML indicator, so `name: "@qits/ui-components"`. A docker name is **unqualified**
  (`qits/qits-stt`, no registry host): the registry is `registry.qits.<domain>` to a step container
  and the origin of `qits.artifacts.maven.registry-url` (or `qits.artifacts.url`) to qits-ci itself,
  so no qualified reference is portable and the consumer is the one that knows which address it
  stands at.
  A Maven name is an unqualified `groupId:artifactId` GAV prefix; the event's `version` supplies
  the third coordinate and the consumer supplies the repository URL.
- **`publish`** is `always` or `if-changed`, on `maven` and `npm` entries only; on any other type
  the key itself is a parse error naming the entry. In a trigger file `always` is the default; in
  `release.yml` the default is the type's own (`CiArtifact.Type.releaseDefault`), which is
  `if-changed` for `maven` and `npm` (USER RULE 2026-10-09: a release whose content did not change
  publishes nothing). `publish: always` is the opt-out. See "`publish: if-changed`" under the
  fourth file below — a composed release document carries it because the release join reads it
  there. (`announce:` was the key before it; qits-648 deleted it, and it is an unknown key now,
  refused with a message naming `publish:` as its replacement.)
- Everything about it is strict, the way the rest of this file is: an empty list, an unknown type, a
  missing or blank name, an extra key in the mapping, or a wrong shape is a parse error naming the
  file. Omitting the key entirely is how a pipeline says it publishes nothing.

**What it declares is not what it observed.** qits-ci never learns how to publish anything, so it
cannot see what a step pushed; the declaration is a claim, and a green pipeline that quietly skipped
its publish announces an artifact that is not there. That is the accepted price, and it buys the
thing an emitted report could not: the declarations are **statically readable**, so a cross-repo
dependency graph can be built from the trigger files without running a single pipeline.

### `SoftwareRelease`, and why it is the one to trigger on

When a run whose trigger file declared artifacts goes **green**, qits-ci publishes **one
`SoftwareRelease` per declared artifact**:

| Field | What |
|---|---|
| `repository` | the repository whose pipeline published it — this repo, not the upstream. Unchanged since the event existed, and every committed selection reads it |
| `repoId` | the same value under the name the platform addresses a repository by: `ci_run.repo_id`, the git host's storage id |
| `projectId` | the project that repository belongs to, as qits-projects names it. **Absent** — no key at all — when the run's repository was known only by storage id |
| `version` | read out of the **triggering** event's payload: `version` on an `SCMRelease`, `tagName` on an `SCMPublishTag` (a release stamp IS the name of the tag the release push created) |
| `packageType` | `npm`, `maven` or `docker`, as declared |
| `packageName` | the declared name, verbatim |

**`projectId` and `repoId` are additive and exist for one reader: a consumer that has to *deploy*
what was published.** Addressing a repository on this platform takes `(projectId, repoId)`, and a
consumer that had to look that pair up — against qits-projects, on its own dispatch thread, for a
fact the publisher already held — would be adding a hop that can fail to a release that cannot.
Nothing was repointed to make room for them: `repository` carries exactly the bytes it always did,
which is what makes the addition free for every existing subscriber. `projectId` being **absent**
rather than null is the wire's own way of saying qits-ci does not know, and a consumer must read it
as "ask somebody" rather than as an id.

Each one carries the triggering event as its `parentId`, so N artifacts are N siblings under one
cause and the whole train is a chain in the event log.

It means **the package is in qits-artifacts and you can install it** — which is why a downstream
bump pipeline triggers on this rather than on the SCM release. `SCMRelease` fires when source
control has the version; the artifact does not exist until the upstream release pipeline has built
and published it, and the gap between the two is an entire build.

Three consequences worth stating plainly:

- **`BuildSuccessful` is untouched.** Every green run still announces itself exactly as before.
  `SoftwareRelease` is additional, never a replacement.
- **A repository with no release pipeline publishes nothing, and the train stops there.** That is
  not a failure mode, it is the design: an event nothing declares a trigger for is a `continue`.
- **A declaration whose trigger carries no version publishes nothing**, with a WARN naming the run
  and the event. The version belongs to the release the pipeline built and qits-ci will not invent
  one; a file declaring artifacts against an event that carries neither `version` nor `tagName` was
  written for a trigger that cannot feed it.
- **And a green pipeline is only half of it.** The announcement also needs an `SCMRelease` for the
  same `(repository, version)` — see the next section.

### The release join: a `SoftwareRelease` needs a real release

A green release pipeline is **not enough** to announce. qits-ci announces a `SoftwareRelease` for a
`(repository, version)` only when both of these exist, in either order:

1. a **green release-pipeline run** for that pair, and
2. an **`SCMRelease`** for that pair — the event one service publishes, and only for a real release.

The reason is the bootstrap. A rebootstrap restores each repository's release **tag** so the platform
re-derives its artifacts; that is a restore, not a release, and it produces `SCMPublishTag` alone.
Announcing off the tag made every replay impersonate a release: the train woke, every consumer ran a
bump, and each bump ended in a release call against a service the boot had not deployed yet.
A replay has no novelty to announce, and `SCMRelease` is exactly the platform's word for novelty.

**Who publishes it moved, and qits-ci did not notice.** It was qits-workspaces' release door; it is
qits-projects' release request now, which folds the request's sources onto `release/<id>`, tags it,
and announces the release. Same signature, same payload fields — and nothing on this side keys on the
producer: the consumer subscribes by **signature**, a frame carries no publisher, the join key is
`(repository, version)`, and causation is the frame's own id. The one value that did change is
`branch`, which now names the request's backing branch and is **deleted at tag creation**; no field
qits-ci reads is affected, and the release pipeline builds the tag rather than the branch (below).

Both halves are rows, so the two may arrive in any order and a restart between them costs nothing:

- an `SCMRelease`-triggered run carries both facts on one row and announces at green, with no lookup
  — which is also what keeps a hand-supplied event through `POST /ci/api/events/trigger` working;
- a tag-triggered run that finds the release already recorded announces at green;
- a tag-triggered run that finishes first leaves the announcement **owed**, and the `SCMRelease`
  makes it when it arrives;
- a tag-triggered run whose release never comes never announces. **No timeout and no fallback.**

The owed announcements live in `ci_release_announcement` (`announced_at` null is "still owed"), the
release facts in `ci_scm_release`, and `service/…/bus/ScmReleaseListener` is the durable consumer
that records them (`consumerId` `ci-release-facts`). A boot sweep pairs anything a crash left owed.
An announcement is published before its row is marked, so the failure this favours is announcing
twice rather than not at all.

**An UNCHANGED decision is announced too, under its own name** (qits-3598). A `publish: if-changed`
artifact the store already holds unchanged at an older version `v` is settled `UNCHANGED`,
`unchanged_since = v`, and publishes **`SoftwareReleaseUnchanged`** — never `SoftwareRelease`, because
no new version exists and every `SoftwareRelease` consumer acts on one. Its payload is the
`SoftwareRelease` coordinate (`repository`, `projectId`, `repoId`, `repoName`, `version`,
`packageType`, `packageName`) plus `unchangedSince`, `runId` and `releaseRequestQualifiedId`, so
qits-artifacts learns that a live repository relies on `v`. The row's own marker is
`unchanged_announced_at` (V48); the boot sweep announces every UNCHANGED row still owed — the backfill
of every row settled before the column, once each — and skips a row with no `unchanged_since`.

The event's name and its three payload fields are strings on this side — qits-projects publishes
no vocabulary jar — and `ScmReleaseContractTest` is what keeps them honest: a transcription of that
record, named against its source file, serialized by the real `CanonicalJson` and driven through the
real listener. Rename a field there and it is renamed here in the same campaign.

### What an event-triggered step container gets

The four `QITS_EVENT_*` variables, alongside everything every step container already receives:

| Variable | What |
|---|---|
| `QITS_EVENT_ID` | The event that caused this run — also its own events' `parentId` |
| `QITS_EVENT_NAME` | The event's name, the same one `event:` matched |
| `QITS_EVENT_OCCURRED_AT` | The event's own timestamp, ISO-8601 |
| `QITS_EVENT_PAYLOAD` | The canonical JSON payload, **verbatim** |
| `QITS_VERSION` | The released version this event is about, or **empty** when it names none |

The payload is not flattened into per-field variables: env names derived from payload paths invite
collisions and quoting bugs, and `jq` — which the step images carry — is already the platform's
answer inside a step. A push-triggered run gets none of these.

**`QITS_VERSION` is the one exception to that rule, and it is a measured one.** Thirty files in the
estate re-derived the same value out of `$QITS_EVENT_PAYLOAD`, in three mutually inconsistent `jq`
grammars, to do the one thing every release pipeline has to do. It is `CiRunService.releaseVersionOf`
— the method the release join has always used to choose between `SCMRelease`'s `version` and
`SCMPublishTag`'s `tagName` — so the value a step reads and the value its `SoftwareRelease` is
announced under are now the *same* derivation rather than two that agree today. **Empty, never
absent**: an event with no version leaves the variable set and blank, so a recipe reads one shape and
its own `set -u` guard fires where the author put it.

### Which repositories are asked

Every arriving event is evaluated against the union of **the platform's repository catalogue** and
**what qits-ci already knows** — its recorded runs' repo ids. The catalogue is what lets a repository
that has never pushed event-trigger at all; the known set is what still answers when the catalogue
cannot be read, because a read failure must never shrink the candidate set. It is one method
(`CiCandidateRepos`), which is how the catalogue was swapped: one class, nothing in the engine moved.

**Which catalogue is a kill switch.** With `qits.ci.projects-url` set, it is the githost's `GET
/githost/api/repository-records` (qits-projects' `GET /projects/api/repositories` until qits-3387) —
the only listing that answers the public `(projectId, name)` pair, and
after the identity cutover the only one qits-ci may read at all, since the git host's own `GET /git`
becomes an internal storage listing of UUIDs. With the key unset it is that git-host listing, exactly
as it was before this campaign. A catalogue entry with no `name` is skipped: no public address means
no content route to read its trigger files from.

The candidate unit is `(repoId, projectId, name)`, and the pair is what the trigger read is addressed
by. A candidate qits-ci knows only from its own run rows carries no pair and is read id-addressed.

### The fourth file: `.config/qits/release.yml`

**A repository's release cycle as configuration rather than as two hand-written pipelines.** The
measurement behind it: across 47 repositories and 78 pipeline files, after normalising repository
and image names, the 19 Java-service release files collapse to a handful of hashes and 13 of 15 SPA
QA files are byte-identical modulo one line. `event:`, `when:` and `checkout:` are identical in
*all* of them. That is platform process wearing a per-repository costume, and this file is what takes
the costume off.

```yaml
archetype: java-service        # optional; names a recipe — the repository's own, or one qits-ci packages
release-request:               # optional QA steps — the ordinary `steps:` schema
  - image: qits/build-images/maven-base:latest
    script: ./mvnw verify
release:                       # optional release steps, same schema
  - image: qits/build-images/ci-base:latest
    build: true
    script: buildctl build ...
artifacts:                     # as a trigger file's, plus an optional per-entry `sbom:` path
  - { type: docker, name: qits/qits-ci, sbom: out/sbom.json }
  - { type: maven, name: "eu.wohlben.qits:qits-ci-events", sbom: target/sbom.json, publish: if-changed }
userflows: true                # optional; true, or the site name the bundle publishes under
```

An SPA frontend's whole file is `archetype: spa-frontend`.

**Two step keys exist only in this file and in recipes** (qits-1179). A trigger file refuses both:
its steps run as written, so nothing would act on them.

- `qits-cli: true` — the pinned qits CLI is fetched onto `PATH` before the step's script, with the
  automation kinds' hard fetch: no CLI, no step. A release step already gets the CLI from its
  prelude; there the key also demands the package.
- `check-outputs: [entity-diagram, screenshot-baselines, cli-tapes]` — QA steps only. After the script exits 0,
  each kind's generator runs (the `script:` of `platform-pipelines/automations/<kind>.yml`, verbatim,
  so the check and the regeneration cannot disagree), then `git status --porcelain
  --untracked-files=all` over the kind's paths (`docs/database`; `**/__screenshots__/**`,
  `**/testing/browser/renderer.txt`, `**/testing/browser/routes.json` and
  `**/testing/browser/freezes/**`; `tapes/golden/**` and
  `tapes/recordings/**`). A change there fails the step with one line:
  `qits-ci: stale outputs: <kinds> — regenerate with: qits release-request regenerate --project <p>
  --repository <r> --kind <kind>`. A generator that fails (a failing spec) fails the step with its
  own code and is not called stale. Nothing is regenerated or committed, and the report hook still
  runs. A kind that needs the CLI gets it with the key: a kind file declaring `qits-cli: true`
  (`entity-diagram`, and `screenshot-baselines` since qits-3013) puts the pinned CLI on the step's
  `PATH` with the hard fetch, as if the step had declared it. So the `app` QA step's screenshot check
  runs the baselines pull and push for a repository with `.baselines/` (qits-3013): it downloads the
  referenced files, uploads what QA rendered — harmless, the store is content-addressed — and the
  `git status` compares the rewritten `.baselines/**/*.ref` references, which still sit under the
  kind's pathspecs, while the gitignored files never show. A failed pull or push is a failed
  generator, never a stale output. The packaged recipes set it where the kind
  applies (qits-1178): `java-service` checks `entity-diagram`, `app` checks `screenshot-baselines`,
  and `cli` checks `cli-tapes` in a second `build: true` step of its own (epic qits-881; a
  repository declaring its own `release-request:` adds that step to keep the check).
  The others do not, and their repositories keep qits-maintenance's pre-run. qits-maintenance reads
  the key from the recipe a repository's QA is composed from, so a repository's own `release-request:`
  slot or recipe copy without it also keeps the pre-run.

**A `java-service` or `go-service` QA half checks golden-master coverage** (qits-1940; Go since epic qits-3101). Composed, never declared:
on the QA slot's last step — the recipe's `build and test`, or the last step of a repository's own
`release-request:` — after the script exits 0 and after any output check, before the report hook,
`qits contracts coverage --out /tmp/qits-uncovered-operations.tsv` (plus `--no-golden-masters`
when `contracts:` declares none, `--index <from>index.json` for a `from:` other than
`golden-masters/`), exported as `QITS_CI_UNCOVERED_OPERATIONS` for the hook's
`golden-master-coverage` report. No release.yml key turns it off; the step gets the CLI with it.
`qits.ci.golden-master-coverage.gate` (default `true` since qits-1942) is the mode: `true` fails
the step on uncovered operations, a missing or malformed input, or a pinned CLI without the verb;
`false` reports only, and never changes the verdict — the platform's escape hatch.

**Two mirrored consumers keep pact parity** (qits-2465). `contracts:` takes a `mirror:` naming the
counterpart consumer that is meant to make the same calls — the landing app and the `qits` CLI:

```yaml
contracts:
  mirror:
    repository: qits-landing-app        # the counterpart consumer repository (required)
    framework: pact-jvm                 # THIS repository's pact framework: pact-go, pact-js or pact-jvm
    excluded:                           # counterpart operations this repository does not make
      qits-system-service: "<reason>"   # a string: the whole provider
      qits-workspaces-service:
        getAgentActiveProcess: "<reason>"   # a map: one operationId each
```

A blank reason is a parse error; an unknown or missing `framework` is not — it is a red QA run
naming the supported frameworks, since a parse error records no run at all. Without `mirror:`
nothing is checked. When a release request's QA half is composed, the repository's pacts at the
fold (`pacts/<repository>_<provider>.json` for every `contracts.pacts` key, read by the declared
framework's adapter from each interaction's `comments.references.qits-call.operationId`) are
compared with the counterpart's at its **newest release** (`refs/tags/<version>`) and, for what
the counterpart offers, at the folds of its **open release requests** too (qits-2604). "X's
operations must be made by Y" is checked only when Y declares `mirror.repository: X`: the
counterpart's operations must always be made here — its release's alone, so its unreleased work
never refuses this repository — while this repository's need be made by the counterpart only when
the counterpart's released `release.yml` mirrors it back — otherwise that direction is skipped
and the output says so. There an operation counts as made when the counterpart's release or the
fold of any of its open release requests (`PENDING`, `READY`, `REJECTED`, `CONFLICTED`,
`RELEASED`, read from qits-projects' `listRepositoryReleaseRequests` by the release's repository id)
records it, so two mirrors can gain an operation together: open the counterpart's request, then
`qits ci retry` this one. The fold is read at the pact paths the release declares; a file the fold
lacks or cannot parse adds nothing and fails nothing. The counterpart's `mirror` and exclusions stay
read at the release. Without `qits.ci.projects-url` the open requests are not read. Every operationId one side records against a provider must be recorded by
the other or excluded in the other's `mirror.excluded`. A failure is refused exactly like the
qits-1400 consistency check — the first QA step prints it and exits 1 — as a heading line, then one
line per missing operation, sorted:
`<provider> <operationId>: made by <X>, not by <Y> and not excluded`, then — when the counterpart
lacks one of this repository's — one line naming the release and the open release requests it was
read at and what to do. An interaction without an
operationId, a declared pact file that is missing, and a counterpart with no recorded release (or
no readable `release.yml` at it) fail too, naming what is missing; a read the git host could not
answer, or open release requests qits-projects could not list, keeps the release-request event owed
instead.

**Every release publishes a changelog** (qits-893). The last release step's publish block always
ends with `qits artifacts publish changelog --version "$QITS_VERSION"` and the provenance `--meta`
the docs bundle carries, and it is required: a red publish is a red release run and a failed PUBLISH
gate. A file — or file plus archetype — that declares no `release:` slot (`spa-frontend`, `cli`, a
repository declaring only `release-request:`) still composes a release half: one
`qits/build-images/ci-base:latest` step, 300 s, script `:`, which is the release prelude plus that
changelog. `artifacts:` or `contracts:` with no declared `release:` steps are still refused. A
hand-written `ci-event-*.yml` on `SCMRelease` is not composed and publishes no changelog; none exists.
The changelog reads the gate's reports through `GET /ci/api/runs/{runId}/gate/reports`, asked with
the publish run's own id: the newest green QA run of the run's release request, or `runId: null` and
`[]` when there is none.

**`publish: if-changed`** (qits-620) is the one artifact entry qits-ci checks rather than
believes. Allowed on `maven` and `npm` only — on `docker`, `daemon` and `docs` the key is a parse
error naming the entry — it needs an `sbom:`, and in `release.yml` it is the default for `maven`
and `npm`. Entries joined by `link:` share one `publish:` and publish together: each is asked with
`--dry-run` first, and if any changed, all publish. The composed postlude
uploads such an entry only when its content differs from the newest published version, so before the
release join announces it, it asks qits-artifacts which way that went: whether the artifact exists
at the release version — `GET <maven root>/<group path>/<artifactId>/<version>/<artifactId>-<version>.pom`
answering 200, or `GET <npm root>/<name>` listing `versions[<version>]`. Present: announced as
always. Absent (404): asked for the newest version (`GET /artifacts/content-hashes/<type>/<name>/-/newest`);
a newest version `v` settles the row `unchanged since v`, not announced, one INFO; none at all is
`absent`, not announced, one INFO. Anything else (5xx, timeout, unreachable): asked up to three
times within the same join with a short backoff, and if still inconclusive, not announced, one
ERROR naming the entry and the version. Either way the owed row is settled (`announced_at` plus
`skip_reason`), so a re-drive neither asks again nor announces later.
**Dropping is safe because it self-heals**: qits-maintenance's daily scan reads maven-metadata.xml /
the npm packument and moves `mt_latest` to what really exists, so a missed announcement delays a
bump by at most a day and never offers a version that does not exist. The store is asked at the
address qits-ci already reaches it at — `qits.artifacts.url`, else the origin of
`qits.artifacts.maven.registry-url`, the same derivation the image-digest pin uses — with no
credential, since qits-artifacts guards only its publish verbs. No new configuration key.

History: `announce: if-published` (qits-561) was the first checked entry, for a repository whose own
steps published conditionally. qits-648 deleted it in favour of `publish: if-changed`; it is an
unknown key in `release.yml` and in a trigger file alike. A row owed before the deletion still
carries V29's `announce` column and is decided exactly as an `if-changed` one.

**It is not a trigger file, and it must not become one.** qits-ci compiles it — at evaluation, at the
revision the release event is about, together with the archetype recipe — into **two ordinary trigger documents** in
the format above, and *those* are what land in `trigger_config`:

| | phase one — QA (`release-request:`) | phase two — publish (`release:`) |
|---|---|---|
| `event:` | `ReleaseRequestChanged` | `SCMRelease` |
| `when:` | `repoName: { exact: <this repository> }`, with `preRun` absent or `DONE` | `repository: { exact: <this repository> }` |
| `checkout:` | `{ branch: backingBranch, sha: mergedSha }` | `{ branch: version, sha: commitSha }` |

Neither half declares `optional:`, and the release half stopped doing so on 2026-09-22. The
compatibility it advertised — an `SCMRelease` published before `commitSha` existed — is unreachable
for a composed document anyway, since the slot file is read AT that sha and an event with none
composes nothing at all; what the flag really did was dispatch a release run at `main`'s head with
its checkout stripped, which gates a commit nobody released. An event that does not carry the pair
now records no run, exactly as a QA event naming no fold always did.

**Those two keys are the first two PHASES of one release pipeline, not two pipelines that happen to
share a file.** A release is one pipeline with three phases and four gates in it: **P1 QA**, a run at
`release/<id>@mergedSha`, behind the CI gate and then a person's approval gate; **P2 publish**, a run
at `<version>@commitSha`, behind the publish gate; **P3 deploy**, which is qits-deployments' own
release request, behind the deployment gate, and past it the request is FINALIZED. A **phase** is a
unit of work with a state and a rerun — a step is not a phase — and a **gate** is the condition
between two phases: **it delays, it does not fail.** Phase three is in no slot file because it is not this repository's work to declare.

**The pipeline itself is the release request in qits-projects, and qits-ci deliberately holds no
table of one.** What qits-ci learns is one word per run — which phase this run is — and it is decided
by the **triggering event**, never by which config file produced the document. A
`ReleaseRequestChanged` run is phase one whether its document was composed from `release-request:` or
written by hand as an ordinary `ci-event-*.yml`, and an `SCMRelease` run is phase two on the same
terms. That is what kept the migration invisible to every reader while it was running, and it is
still what keeps the escape hatch free: `config_path` says where the bytes came from, the phase says
what the run is for, and the two answers are independent.

Nothing downstream knows the document was composed. `config_path` is `.config/qits/release.yml` for
both derived runs — the dedupe is `(trigger_event_id, repo_id, config_path)` and the two runs come
from two different events, so it still yields at most one run per event per file — and a restart
reparses the composed text off the row exactly as it reparses a committed file.

**An archetype recipe is resolved in two steps.** First
`.config/qits/release-archetypes/<name>.yml` **in the repository the run is for**, read at the same
revision its `release.yml` was — the fold, or the released tag's commit. Otherwise the recipe
**packaged into the running qits-ci**: `ci/src/main/resources/release-archetypes/` in this repository
is built into the `qits-ci-domain` jar, ten recipes today (`app`, `cli`, `daemon`, `go-library`,
`go-service`, `java-service`, `maven-library`, `npm-library`, `oci`, `spa-frontend`). No other repository is read for a recipe.
(Until qits-583 the recipes lived in the wrapper and were read at its newest released tag.) A recipe is this same document minus `archetype:` — recipes do not chain.

**The defaults are not under `.config/qits/`** (qits-1155). A change there needs a person's
approval, because that directory is a repository's own configuration; the defaults are the
platform's templates, so editing one is an ordinary source change. A shadow in any other repository
is still a `.config/qits/` file, and still needs that approval.

**Shadowing is the design.** Any repository may carry its own copy of a packaged archetype, or one
of its own invention. That hands a branch nothing it did not have: the platform's share of a
composed pipeline is the prelude and postlude, which `CiReleaseComposer` emits and no file can
reach, and everything a recipe does contribute — slot steps, `artifacts:`, `userflows:` — a
repository could already replace in its own `release.yml`.

**So a change to a packaged recipe is one commit here and a qits-ci release.** This repository is a
`java-service`, and for this repository alone the local step reads the packaged set's source file
(`qits.ci.release-archetypes.source-repository` in `source-project`), so its own release request reads
`java-service.yml` from its fold and runs the changed recipe before it ships; the other nine are
covered by `PackagedReleaseArchetypesTest` (on the classpath byte-for-byte, parse, declare a QA
slot, compose, every script passes a shell syntax check).

**Two ways a recipe is not had, and they are opposite.** The repository could not be *asked* whether
it carries one (the git host did not answer): no run, and the triggering event is left **owed** for
the sweep — the packaged recipe is deliberately not used instead, because a blip must not decide
which of two pipelines a commit gets. The name exists **nowhere** — not in the repository at that
revision, not packaged — or the repository's own copy does not parse: no run, and the event is
**settled**, because those are committed bytes. A broken local copy never falls back to the packaged
one either. The run row records what was used, on `GET /ci/api/runs/{runId}`: `archetypeName` and
`archetypeConfigPath`, then `archetypeRev` for a local recipe (the revision it was read at, equal to
the run's `commitSha`; `archetypeVersion` null) or `archetypeVersion` for a packaged one (the
qits-ci-service version that carried it; `archetypeRev` null). All four are null on a run composed
from no recipe — a committed `ci-event-*.yml`, a platform pipeline, or a `release.yml` that names no
`archetype:`. A **retry** records its own re-composition rather than the source run's, so two rows at
one `commitSha` with different `archetypeVersion`s are the record of a recipe fix deployed between
them.

**A repository slot replaces the archetype's entirely.** Whole slot, never per-step merging: a merge
order is a thing nobody can read off a file. Parameterisation is environment only.

**What the composer adds to every step** is a platform prelude and, on the release phase, a postlude.
The repository's own script is written to `/tmp/qits-slot.sh` through a **quoted heredoc** and run as
a child shell under `-eu`, so it is data on its way in and cannot turn the wrapper's `set -eu` off; a
script containing the delimiter is a parse error naming the file, never a corrupted wrapper. Running
it as a child rather than sourcing it is what makes **SBOM-before-green structural**: a script that
calls `exit 0` ends itself, and the postlude still runs before the step's own exit code.

**Which shell is decided in the step, not by the composer** — `if command -v bash …; then bash -eu …;
else sh -eu …; fi` — because the composer cannot see inside an image. Nearly every step image is a
`qits/build-images/*` the platform builds and can guarantee; qits-build-images-oci is the one that
cannot be, since it *builds* those images, and runs on upstream `docker:28-dind`, which has `/bin/sh`
and no `/bin/bash`. The consequence is the repository's own: a declared script using a bashism fails
on an image with no bash, and the wrapper runs a script rather than translating one. A per-repository
flag was rejected — it asks an author to restate a fact about an image they usually did not build,
and it is wrong the moment that image changes underneath the declaration.

- always — `set -eu`, then `${QITS_DOMAIN:?}`: the one address input, demanded of every step
  (qits-731)
- release phase — `${QITS_VERSION:?}`, the tag fetch and `git checkout --detach`
- always, after the release checkout — the **lockfile origin check**: written to
  `/tmp/qits-lockfile-origins.sh` and run, it fails the step naming the file and up to five entries
  when any `package-lock.json` in the checkout (outside `node_modules`, submodule checkouts included)
  pins a `resolved` URL outside `https://registry.qits.$QITS_DOMAIN/` and
  `https://mirror.qits.$QITS_DOMAIN/`. POSIX `sh` with grep, sed and awk, so it runs on every step
  image. Nothing rewrites a lockfile any more; see "Publishing an npm package needs none of that"
- release phase — the qits CLI (also answers to `qits-publish`) fetched from
  `https://registry.qits.$QITS_DOMAIN/artifacts/daemons/` **at the version qits-ci pins** and put
  onto `PATH`, when `$QITS_ARTIFACTS_CLI_PACKAGE` names one. The download was always version-addressed; what changed
  is where the version comes from. It used to be read off qits-artifacts' own listing at every step
  start — so one CLI release was a shared, unversioned input to every composed release at once, and
  on 2026-09-13 one bad release broke all of them with no line anybody could revert. It is a pom pin
  now (`eu.wohlben.qits:qits-platform-access-cli-binary`), injected as
  `$QITS_ARTIFACTS_CLI_VERSION`, moved by qits-platform-maintenance and gated by this repository's
  own release request. A release step's image therefore no longer needs `jq` for the CLI's sake —
  there is no JSON left in the emitted text to parse. The fetch itself degrades the same way the
  runner does: `curl` where the image has it, `wget -O` where it does not, and a refusal **naming the
  image** where neither exists rather than an obscure `not found`. Only the fetch is at issue; the
  CLI is a static binary, so the postlude's `qits artifacts publish …` works whichever arm ran.
  **The fetch is retried and cached (qits-2101)**, in all three of its forms (this prelude, the QA
  report hook, and a `qits-cli: true` step or automation kind). Retried by the shell, not by curl:
  curl's `--retry` does not retry exit 18 (the connection closed mid-body), and live runs died on
  exactly that — `curl: (18) transfer closed with 37487784 bytes remaining to read`, then `the qits
  CLI could not be fetched`. So any failed attempt of either fetcher is retried, up to 5 attempts 3
  seconds apart, each failed one saying `qits-ci: could not fetch the qits CLI (attempt n),
  retrying`; only the last prints the form's own failure line and exits 1. curl gets the daemon
  bootstrap's stall bounds (`--connect-timeout 10 --speed-limit 10240 --speed-time 30`), wget `-T 20`.
  And the ~40 MB binary is cached per version in the target's `/caches/ci-daemon` volume — the one
  the bootstrap caches the ci daemon in, so no new mount — as `qits-cli-<version>`. Every lease on
  the target can write that volume, so nothing from it runs unchecked (qits-3425): the cache is used
  only when the step carries `$QITS_ARTIFACTS_CLI_SHA256` (the platform's 64-hex digest of that
  version) and has `sha256sum`. A hit is copied into place first and the COPY is hashed: a match is
  logged `qits-ci: using cached qits CLI <package> <version>`, a mismatch is removed and fetched
  again. A download goes straight into place and is checked against the digest whenever there is
  one — a mismatch is the form's failed download — and only then is copied into the cache through a
  part file renamed into place. `qits-cli-*` files unused for 14 days are pruned, and failing to fill
  the cache never fails the step. A target without the volume, or a step without the digest, fetches
  exactly as before.
- `build: true` — `${BUILDKIT_HOST:?}`, which fails the step naming the cause when the target did not
  fill the builder's address in
- `build:`/`docker:` — the run's token and its subject written to `/tmp/qits-client-*` under `umask 077`, in a
  subshell so the umask bounds those two files and nothing after them
- release phase, on EVERY step — one `qits artifacts publish sbom submit` per declared artifact
  carrying an `sbom:` path, guarded by `[ -f <path> ]` (the composer cannot see which step writes
  which document; a re-submit is idempotent). An `if-changed` entry's submit is the last step's
  alone, after its publish answered `published`
- release phase, on the last step — one `qits artifacts publish exists sbom <type>/<name>
  "$QITS_VERSION"` per such entry (an `if-changed` one only when it was published), failing the step
  with a message naming the entry and its declared path when no step produced it (qits-621)

**Composition-time interpolation is only ever an artifact's `type`, `name` and `sbom:` path.**
Everything else reaches a script as environment. Those three are held at parse time to
`[A-Za-z0-9._:/@+-]+` — an allow-list, so quotes, whitespace, `$` and backticks are refused rather
than escaped — and single-quoted in the composed text anyway.

**There is no precedence rule and no migration window left.** While the fleet was migrating, a
present `release.yml` *superseded* a still-committed `ci-event-release-request.yml` /
`ci-event-release.yml` — skipped with a WARN naming both paths, so the two could not fire beside each
other for one release. The migration finished on **2026-09-17** and zero repositories in the estate
carry either file; the supersession, the two path constants and the fallback were deleted on
**2026-09-18**. A composed document now supersedes nothing: every `ci-event-*.yml` evaluates beside
it under the ordinary "two files, two declared pipelines, two runs" rule, which is what makes the
generic mechanism a real escape hatch rather than a rule with an exception in it.

**What the slot file's three failures do, and the one that is not a failure of the file.** An unknown
archetype, a local recipe that does not parse or an unparseable slot file is a WARN and **no run**: those are the
repository's own committed bytes, the declaration is final, and the triggering event is settled
because re-asking cannot change anybody's mind. A read of `release.yml` that comes back
**UNREACHABLE** is the opposite case and is handled the opposite way — nothing was learned, so the
evaluation records no run **and leaves the event owed**, and the owed-event sweep evaluates it again
against a git host that has come back. The look for the repository's own copy of an archetype is the
same kind of read and is owed the same way. That direction is the retirement's own correction: with a
hand-written pair behind it, treating a blip as "no slot file" cost a migrated repository nothing,
because it had no such file for the fallback to find. With the pair gone, `release.yml` *is* the
release cycle, so the same reading answers "this repository declares no QA" about a release request
that is at that moment waiting for exactly that QA's verdict — and hangs it PENDING forever, since
nothing downstream re-asks.

**`ABSENT` stays a real answer and is settled**: a repository that commits no `release.yml` declares
no release cycle, which is honest and final, and its ordinary `ci-event-*.yml` files are evaluated as
they always were.

**Which revision the file is read at: the one the event is about.** A `ReleaseRequestChanged` reads
it at the request's fold (`payload.mergedSha`), an `SCMRelease` at the released tag's commit
(`payload.commitSha`) — the same commit the composed run checks out, so **the pipeline that gates a
revision is read from that revision** and nothing is composed from one commit and executed against
another. It used to be read at `main`'s head, which meant a repository could never ship its own first
`release.yml` (the tag declared a `release:` slot, the gate stamped the request publish-gated from
that tag, the run composed from a `main` that had no such file — no run, event settled, request
RELEASED forever) and that no edit to `release.yml` was ever exercised by the release carrying it.
A payload with no usable sha composes **nothing**: no read, no run, one ERROR naming the event and
the missing or refused field, and the event settled rather than left owed. There is no fallback to
`main`'s head — a pipeline composed from `main` gates a commit nobody released — and the state is
unreachable on the live path anyway, since a release request whose fold could not be made is
CONFLICTED and announces nothing at all. **An archetype the file names is looked for at that same
revision** in that same repository, and otherwise comes out of qits-ci's own jar.

**The extra blob read is gated on the two release event names**, so every other event on the bus
costs exactly what it cost before this feature existed.

### Platform pipelines: `ci/src/main/resources/platform-pipelines/*.yml`, this module's own

Pipelines for **every** repository live in this repository, as ordinary classpath resources of the
`ci` module under `ci/src/main/resources/platform-pipelines/` — no copy out of a repository's own
`.config/qits/`, since these are platform code rather than a repository's declaration about itself
(`CiPlatformPipelines`). They are evaluated against every arriving event, on top of each candidate's
own trigger files. One today:

- `maintenance-bump.yml` (`event: MaintenanceBump`): applies a TARGETED bump — qits-maintenance's
  `estate-pins` automation, writing a wrapper's gitlinks onto a release request's own source
  branch, is the only caller left — and pushes it. One step: the GROUP arm, naming its own
  `maintenance/<group>` branch and sometimes rebuilding it from an unmerged release's tag, is
  retired (qits-1133), and with it the maven step that arm needed; a non-`targeted` `group`, or a
  `maven` change in the payload, is refused rather than silently skipped.

`screenshot-baselines.yml` (`event: ScreenshotBaselines`) was its sibling — rendering a release
request's screenshot tests on `node-browser-base`, pruning references the way the kind file below
still does, and pushing `maintenance/baselines/<request>` — and is retired (qits-1007): qits-maintenance
sends `ReleaseRequestAutomation` now, for every kind, and nothing sends `ScreenshotBaselines` any
more. A `ScreenshotBaselines` event today matches no trigger file and starts no run.

**Release-request automations are composed from kind files.** Each
`ci/src/main/resources/platform-pipelines/automations/<kind>.yml` declares only `image`, `timeout-seconds`,
the regeneration `script` and, optionally, `qits-cli: true` (the pinned qits CLI on `PATH`, fetched
by the same emitter as the release prelude and the QA report hook — retried and cached the same way,
qits-2101 — but hard: a fetch that failed every attempt ends the step with `the qits CLI could not be
fetched`), optionally, `commit-type: <word>` (below) and,
optionally, `user: <name>` (the composed step's `user:`, qits-1516) and, optionally, `build: true`
(exactly a slot step's `build: true`: the composed step declares it, and its prelude carries the
slot step's own text — `$BUILDKIT_HOST` demanded, the run's credential written to
`/tmp/qits-client-id`/`/tmp/qits-client-secret` for a buildctl `--secret` — qits-1377); any other
key, or any other `qits-cli`, `commit-type`, `user` or `build` value, fails the boot naming the
file.
`CiAutomationComposer` turns it into a trigger on `event: ReleaseRequestAutomation` with `when:
[{kind: {exact: <kind>}}]` — the kind is the file's name — and one step: a prelude that refuses an
implausible payload (`kind`, `branch` under `maintenance/automations/<kind>/`, `baseRef` under
`release/`, a 40/64-hex `foldSha`, an optional `workItem`, a non-empty `commitPaths` of relative,
optionally `:(glob)`-prefixed paths), fetches `refs/heads/<baseRef>` and ends `superseded before
start` unless it is still `foldSha`; the kind's script, run as data; and a postlude that stages only
`commitPaths`, prints `unchanged` and exits 0 when the `--ignore-submodules=none` guard finds
nothing, else commits `chore(<item>): update <kind words>` and pushes plainly to `branch`, ending
`pushed <sha> to <branch>`. A kind declaring `commit-type: <word>` writes its own message instead:
the step exports `$QITS_AUTOMATION_MESSAGE`, the script writes the description on its first line
and an optional body after it, and the postlude commits `<word>(<item>): <description>` with that
body — the type stays the kind file's and the scope the prelude's; a changed tree with no
description fails the step. No `checkout:`: the run is recorded at the target's `main` head, so its
verdict is never the fold's. The kinds today: `screenshot-baselines` (`node-browser-base`, 1800 s,
`qits-cli: true` since qits-3013: a repository with a `.baselines/` directory at its root keeps its
screenshot references and freezes in qits-artifacts' blob store, gitignored, and commits one
`.baselines/<path>.ref` per file instead; for such a repository the script runs `qits artifacts
baselines pull` after `npm ci` and before the render, so the tree holds every referenced file as a
checkout of committed files did — a reference the run does not re-render (a test that skipped
itself, qits-2107) therefore stays, and only `screenshots:prune` decides what is deleted — and ends
with `qits artifacts baselines push --include '**/__screenshots__/**' --include
'**/testing/browser/freezes/**'`, which uploads what was rendered, rewrites the references and
deletes those whose file is gone, before the postlude commits; the references still match the
kind's commit paths, the gitignored files are never staged, and a failed pull or push fails the
run; a repository without `.baselines/` never calls the CLI and commits its files as before)
and `entity-diagram` (`maven-base`, 1800 s, `qits-cli: true`), which runs `test-compile` on the fold
(`-Dmaven.test.skip=true`, so a sibling module's test-jar resolves in the reactor and no test is
compiled or run), lists its runtime classpath (`dependency:build-classpath -DincludeScope=runtime`)
and runs `qits database diagram --root . --out docs/database` (qits-760). Its
committed path, `docs/database/**`, is never its own input, so the re-fold its commit causes is
carried without a second run. And `dependency-bump` (`node-browser-base`, 1800 s, `commit-type:
bump`, qits-1133): the request's dependency pin moves, applied in ONE step on its own automation
branch. Its payload adds `changes`, entries in exactly `maintenance-bump.yml`'s shape (`ecosystem`
maven|npm|docker|gitlink, `manifestPath`, `name`, `from`, `to`, `location`), and `commitPaths` is
their manifests; it commits `bump(<item>): <N> dependencies` with one body line per change. The
apply logic is `maintenance-bump.yml`'s own, lifted into one script — maven and docker are awk,
gitlink an index write (and, where the step's worktree populated the submodule — every run since
qits-1541 — a move of that checkout to the tag's commit, or the postlude's `git add -A` stages the
old one back; the arm fails the step unless the entry staged at the tag, qits-1696), npm `npm
install --package-lock-only` — so it needs node, npm, jq, git and awk and no maven at all, which is `node-browser-base` (no platform image carries node and maven
together, and none has to). It is the one kind that reads `$QITS_EVENT_PAYLOAD` itself (for
`changes` alone) and the one that fetches (a gitlink's sibling tag). The maven programs
(`bump-property.awk`, `bump-dependency.awk`) are this file's own copy now rather than a lift kept
in step with a twin: `maintenance-bump.yml`'s maven step retired with the GROUP arm (qits-1133),
since its one remaining caller, `estate-pins`, never bumps a `pom.xml`. The two docker programs
(`bump-from.awk`, `bump-arg.awk`) still are a lift — `maintenance-bump.yml` keeps applying docker
and gitlink changes for that caller — and `PackagedPlatformPipelinesTest` holds the two files equal
on those two programs so they cannot drift. And two that re-record a consumer's pacts after a bump
moved its `*-golden-masters` pin (qits-1516), each committing only `:(glob)pacts/*.json`:
`golden-recordings-maven` (`maven-base`, 2400 s, `user: build` because the suite's embedded postgres
refuses root) runs `./mvnw test` with `-Dgolden.update=true` and `QITS_GOLDEN_UPDATE=true`, and
`golden-recordings-npm` (`node-browser-base`, 1800 s) installs as `screenshot-baselines` does and runs
`npm run --if-present test` with `QITS_GOLDEN_UPDATE=true`. Neither has a `check-outputs:` arm: QA's
own test run, without the switch, is the check. Their Go sibling, `pacts-go` (1800 s, the ci-slot
image's own user, qits-3737), also committing only `:(glob)pacts/*.json`, runs `TestOwnPacts` alone
with `QITS_GOLDEN_UPDATE=true` and CGO on, from each package that declares it; a Go repository with
neither the test nor `pacts/*.json` records nothing and is green, one with pacts and no test fails.
It DOES have a `check-outputs:` arm: the `go-service` archetype's QA step skips `TestOwnPacts` in its
own `go test` run and declares `check-outputs: [pacts-go]`, so a stale pact there is a
`stale-outputs` report naming `pacts-go` and its regenerate command (`OUTPUT_CHECK_PATHS` checks
`:(glob)pacts/*.json`). And `cli-tapes` (`vhs-base` declared, 3600 s,
`build: true`, epic qits-881), committing `tapes/golden/` and `tapes/recordings/`: a repository with
no `tapes/prepare.sh` has no tapes and the run is green; otherwise the hook is SOURCED
(`. ./tapes/prepare.sh`, bash, `set -eu`, so what it exports — `PATH`, the CLI's `QITS_URL_*` — reaches
the tapes), every `tapes/<name>.tape` is played with `vhs` into `tapes/golden/<name>.txt` alone (its
own `Output` lines removed), and only a golden that changed, or a missing GIF, earns a second play
into `tapes/recordings/<name>.gif`; goldens and GIFs without a tape are deleted. The text is what QA
compares (the `cli` archetype's `check-outputs: [cli-tapes]` step), so GIF byte noise never fails
QA. Since step images are ignored, `vhs`, `ttyd`, `ffmpeg` and a chromium must be on the ci-slot
image's `PATH`; the script fails saying so when `vhs` is not.
And `entity-exposure` (`maven-base`, 1800 s, `user: build`, qits-1958), committing only
`docs/entities.json`, qits-1945's entity exposure map: it runs the one test that keeps the map,
`QITS_GOLDEN_UPDATE=true ./mvnw test -Dgolden.update=true -Dtest=EntityExposureTest
-Dsurefire.failIfNoSpecifiedTests=false`, with no flag besides those java-service's QA verify passes
(`-Dqits.maven.repository.url`, `-Dquarkus.quinoa=false`). In update mode the test writes the map
without reading it, so the re-fold its commit causes is carried without a second run, while the
test's other rules (EXPOSED, GAPS, MARKERS) still fail the run on a real violation and nothing is
committed. No `check-outputs:` arm: QA's own `EntityExposureTest.map`, without the switch, fails a
stale map.

Until 2026-10-02 they were `ci-platform-event-*.yml` files in the wrapper, read at its `main` head
per event: a fix shipped only with a wrapper release, which needs a person's approval. No repository
is read for a platform pipeline any more; `qits.ci.platform-pipelines-repository` is retired and only
logged as ignored. `qits.ci.platform-pipelines.enabled=false` turns the feature off.

The file format is the ordinary trigger format: same `event:`, same `when:`, same `steps:`, same
strictness. **What differs is which repository the run is about.** A platform pipeline records its
run against — and its steps clone — the repository the event's **payload** names in a `repository`
field. So one file bumps the whole catalogue instead of one file per repository per dependency.

Three ways it records nothing, each one WARN naming the event and the repository: the payload carries
no `repository`, it names one the catalogue does not hold, or that repository could not be read for
this evaluation so there is no head to record a run at. A read failure is not a run.

**Both kinds of file fire.** A repository with a local `ci-event-*.yml` and a platform pipeline
selecting the same event gets **two runs**, because the dedupe is per `(event, repository, config
path)` and the paths differ. The run row records which file declared it.

`PackagedPlatformPipelinesTest` holds the set equal to the files, byte for byte, checks each parses
and passes `bash -n`, and holds every `git diff --cached --quiet` commit guard to
`--ignore-submodules=none` (a repository with `ignore = all` hides a staged gitlink otherwise).

### Exactly one run per (event, trigger file)

However many groups of a `when:` match, matching is boolean rather than multiplicative. The
guarantee that survives a redelivery and a race is a **database unique constraint** on
`(trigger_event_id, repo_id, config_path)`: a second arrival of the same event — bus replays are
legal and catch-up redelivers on purpose — is dropped as already-triggered and records no second run.
It covers pushes too, since a push run is named by the `SCMPublishCommit` that announced it: one
announced push is one run. Every run records why it exists (`triggerType`, `triggerEventId`,
`triggerEventName`, `configPath` on `GET /ci/api/runs`), and its own
`BuildSuccessful` carries that event as its `parentId`, so a release train is a chain in
the event log rather than a set of rows distinguishable from coincidence only by their timestamps.

### One push of many tags: the newest tag, once

A trigger file may declare `event: SCMPublishTag`, and one push can write any number of tag refs.
The git host announces **every one of them** — a tag is a fact about the repository and qits-projects'
backup consumer needs them all — so a five-tag release push would otherwise be five runs of one
pipeline, four of them building a version nobody asked for.

qits-ci collapses them instead. When a tag-triggered run is accepted and another **queued** run
exists for the same repository and the same trigger file, the one with the **lower tag by version
sort** is marked `DEDUPED` — the same columns the per-branch collapse writes
(`status CANCELLED`, `cancellationReason DEDUPED`, `supersededByRunId`), and it may be the run that
was just accepted, since a fan-out arrives in no order. A push of N tags therefore leaves one run to
do. `CANCELLED` rather than `FAILED` for the reason every supersede settles that way: losing a queue
slot is a statement about the queue, not a verdict about the commit, and a red row there is a false
alarm in every listing.

- **Version sort, not string order.** Digit runs compare as numbers, so `2026.810.184518` is newer
  than `2026.810.98` — which plain string order gets backwards. The rules are in `VersionSort`, and
  it is hand-rolled rather than a dependency for the reason every client here is.
- **Only queued runs are touched.** A lower tag whose run has already started keeps running:
  cancelling a build to save the time it has already spent is the worse trade. What is guaranteed is
  that a multi-tag push converges, not that it never starts a second container.
- **Every announced tag still has a row**, so the record says what was announced and what became of
  it. Only one of them is `QUEUED`. A row's `supersededByRunId` names what beat it *at the time*, so
  tags arriving out of order leave a chain of them ending at the run that stands.
- **A tag that cannot be read out of a payload supersedes nothing**, because a failure to compare is
  not a lower version. **A tag equal to a queued one does** supersede it — that is a tag that moved,
  and the later announcement is the current one, which is the rule a second push to a branch gets.
- **Nothing but tags.** No other event on this bus carries a field that orders, so two
  `BuildSuccessful` events are two independent reasons to build and stay that way.

### Triggering one by hand

The bus is the primary trigger and stays that way. `POST /ci/api/events/trigger` is the second way
in: it runs the same evaluation against an event the **caller** supplies, for any domain-event
pipeline type. It is for the two things the bus cannot do — reruns ("run that release train again")
and bootstrapping ("this platform was seeded without ever publishing the events its pipelines wait
for"). A hand-supplied payload feeds `checkout:` exactly as a frame's does — the same identifier
validation applies, and the run builds whatever commit the payload names, so a rerun of a
`SCMPublishCommit` pipeline rebuilds that push's own sha rather than today's head.

```
POST /ci/api/events/trigger
{
  "name": "SoftwareRelease",
  "payload": {
    "repository": "qits-spa-ui-components",
    "repoId": "qits-spa-ui-components",
    "projectId": "qits",
    "version": "1.4.0",
    "packageType": "npm",
    "packageName": "@qits/ui-components"
  },
  "occurredAt": "2026-08-04T09:00:00Z",
  "eventId": "1b6f0d2a-4f0e-4b8a-9a12-2a3e6f8c0d11"
}

200 OK
{
  "eventId": "1b6f0d2a-4f0e-4b8a-9a12-2a3e6f8c0d11",
  "runIds": ["3f0c…"],
  "repositoriesRead": 8,
  "repositoriesSkipped": []
}
```

`name` and `payload` are required; `payload` must be a JSON object and is passed through as sent,
never bound to a type. `occurredAt` defaults to now and lands on the run row as the event snapshot's
timestamp, exactly as a bus arrival's does. A blank name, a missing payload, or an unparseable
`occurredAt` or `eventId` is a 400.

**It evaluates before it answers, and that is the guarantee.**

- **200** — the evaluation happened. Every id in `runIds` is a run row that exists now, findable by
  `triggerEventId` on `GET /ci/api/runs?repositoryId=…`. An empty `runIds` with an empty
  `repositoriesSkipped` means the event was offered to every candidate repository and matched none.
- **503** — it did not happen: no candidate repository could be read, or the evaluation threw.
  `Retry-After` says when to come back. Nothing was lost that a retry cannot recover, because
  nothing was accepted.

`repositoriesSkipped` names the candidates that did not answer — the git host did not reply, the
repository is gone, it has no `main`, or `qits.ci.trigger-deadline-seconds` arrived before its turn.
A skipped repository is not a repository that said no, and the two are reported apart so that
"nothing matched" is never a lie about an unreachable git host.

**This replaced a 202, and the replacement is the fix for a measured loss.** The call used to hand
the event to `ci-trigger-worker`'s bounded queue and answer "accepted" whatever came back. A bus
frame can afford that: unevaluated, it stays owed and the next catch-up sweep offers it again. A
caller-supplied event rides no bus, is on no log and holds no claim, so nothing anywhere will ever
offer it a second time — for this endpoint, "queued" and "lost" were the same answer. On 2026-08-10 a
bootstrap's release replay was answered 2xx for an event that was never evaluated: no run, and no
line at any level for thirty minutes. An event nobody can redeliver must be evaluated by the process
that accepts it, or refused.

The cost is that the call is as long as the evaluation — one git-host read per candidate repository
— and that a manual trigger fans out beside the trigger worker rather than behind it. That is the
right way round: the single worker exists to keep a burst of *machine* events from storming the git
host, and this is one request from one person.

**The id is the whole contract, and both of its behaviours are wanted.** The dedupe above is a
constraint on `(trigger_event_id, repo_id, config_path)`, so:

- **Omit `eventId`** and a fresh random UUID is minted. Nothing collides, so the same payload reruns
  as often as you ask. This is the default because a rerun is what a person wants.
- **Pass `eventId`** and you opt into the dedupe. The call is then idempotent — a second one records
  no run — which is what makes it safe in a bootstrap script that may run twice. Pass the *original*
  event's id to say "only if this never triggered". It is also what makes a **retry after a 503**
  free: an evaluation that reached some repositories before it gave up leaves rows the retry will
  not duplicate.

Nothing else about a triggered run changes: it reads the trigger files from the head of `main`, the
step containers get the same four `QITS_EVENT_*` variables, and a green release pipeline announces
its `SoftwareRelease`s under the supplied id as their `parentId`. So a hand-supplied event is a real
event as far as everything downstream is concerned — including the loop warning above.

**Who may call it, and what the call is evaluated against.** The door used to demand a machine token
granted `project=*`, on the reading that an event names no repository — so the narrowest honest grant
was every project, *because qits-ci could not name a project*. It can: a candidate carries
`(repoId, projectId, name)`, and with `qits.ci.projects-url` set the catalogue is qits-projects' own
listing. So:

- **An operator** presents their own bearer (the `qits` CLI's or the browser page's token,
  `credential_type=cli`) with `qits:admin`. It is a JWT, so it takes the machine arm; it carries no
  `project` claim, so the role admits it and the evaluation covers everything.
  This is a person's write, like the cancel and the retry.
- **`project=*`** is unchanged: the whole catalogue, platform pipelines included.
- **A project-scoped token** is admitted, and the evaluation is narrowed to the repositories the
  catalogue places in that project. Another project's repository is never asked, so it cannot match
  and cannot be made to run — a cross-project trigger is impossible rather than refused. Platform
  pipelines are *not* part of a scoped evaluation: one repository's file acting on the whole
  catalogue is a platform-wide act, and `project=*` is the honest grant for it.
- **A project this instance can place no repository in is a 403**, not an empty 200: the token covers
  nothing here. A candidate whose project qits-ci cannot name — one it knows only from its own run
  rows, or every one of them while the qits-projects listing is unreachable — is in **no** scope, so
  a listing outage narrows a scoped call to nothing rather than widening it to everybody. An unscoped
  call is unaffected: a read failure never shrinks the candidate set.
- **A token with no `project` claim at all** is not project-scoped, and the door then asks the other
  half of what qits-idp issues: a **platform-wide role** (`qits:system` or `qits:admin`) evaluates
  every project, and a token without one is a 403 naming what it is
  missing. That is not "absent means wildcard" — `MachineAuth.requireClaim` answers "does your claim
  cover *this target*", and for that question absence must never mean yes. This door asks "what may I
  evaluate *for* you", and the platform's answer, measured, is that its agent and operator
  credentials carry **no structured claims at all**: a commissioned workspace client's token holds
  `groups` of `qits:system` and `qits:admin` and nothing else, and it pushes
  protected refs at qits-githost on exactly that. A project-scoped client holding `qits:system` alone
  is still narrowed to its own claim.

Measured 2026-09-04: that commissioned client was 403 here while every other `/ci/api` read answered
the same bearer, which made the documented manual re-fire mechanism unusable by exactly the callers
that need it.

## How a run runs — one ci-slot container per run, qits-ci only talks to it

> **No code path in qits-ci runs repo-controlled code as a host process, and none runs it through
> `docker exec`.** A step's script reaches the slot only as the reply on the socket the slot's own
> daemon dialled, and executes only as that daemon's child inside the sandbox.

**One container per run** (epic qits-1481): every step of a run executes, in sequence, in the one
`qits/build-images/ci-slot` container its CI lease started, and the worktree carries from one step to
the next. The run:

1. **Lease.** qits-ci commissions the run's token, mints the launch an id bound to that token's
   subject, and asks qits-system for a CI lease whose spec (`targethost/CiSlotSpecs`, from what
   `targethost/CiSlotSettings` holds) is the pinned ci-slot image, the run's environment, user
   `1001` and the `qits.ci.slot.*` limits. A target grants it and starts the slot. The fixed,
   host-authored bootstrap (`CiSlotSettings.BOOTSTRAP`) fetches the daemon binary from
   `$QITS_CI_DAEMON_BINARY_URL` presenting `$QITS_TOKEN`, turns the token into the slot's git,
   maven, npm and docker credentials, `chmod +x`, `exec`. It is a constant with **zero
   interpolation**; the whole contract rides as environment.
2. **Register.** The daemon **dials out** to `wss://ci.qits.<domain>/ci/daemon`,
   presenting the run's token — which the ingress gate hands on as the token's subject with the role
   `qits:ci-run` — and names its launch id in its first frame. It is admitted when that launch is
   recorded against that subject. qits-ci never dials in and never learns an address from a
   container.
3. **Initialize.** The daemon clones and checks out the run's sha once, then says `Initialized` — or
   reports a structured failure. A checkout that cannot find the commit makes qits-ci re-read the
   config source and discard a run that describes a push which no longer exists. **The wait for it
   follows progress** (qits-2539): a daemon announcing capability 4 sends `InitProgress` (a phase
   and the pack bytes still being written) about every ten seconds, and is given up on only when no
   snapshot changes for `qits.ci.daemon-init-stall-seconds` (300) or after
   `qits.ci.daemon-init-max-seconds` (1800) in all — so a mirror thirteen minutes behind on a slow
   target finishes instead of being cut off and restarted from zero by every retry. A daemon below
   capability 4 says nothing while it works and keeps the flat
   `qits.ci.daemon-init-timeout-seconds` (120). The step output of a progress-aware failure names
   where it stood: `the run's ci-daemon never finished making its worktree: fetching the mirror,
   36.2 MiB received, no progress for 300 s`.
4. **Each step arrives as a `RunStep`** — `{correlationId, stepIndex, script, timeoutSeconds,
   env}`, the env carrying `QITS_CI_STEP_INDEX` — the first as the answer to `Initialized`, each
   later one after the previous `StepFinished`. The slot never receives the config file.
5. **Execute and stream.** The daemon runs the script in the worktree and streams stdout/stderr back
   as `StepChunk`s, then `StepFinished{stepIndex, exitCode, timedOut}`. Timestamps are stamped
   **here**, on receipt, never taken from the container.
6. **Persist at finish.** Chunks feed a bounded in-memory relay that `GET /ci/api/runs/{runId}`
   exposes as `live`; the step's **row is written once, already terminal**.
7. **Close.** After the last step — or the first red one, the rest recorded `SKIPPED` — qits-ci
   sends `Close`, ends the lease and deletes the run's token. **One exception** (epic qits-732): a
   green release-request QA run on a capability-3 daemon, whose repository's `release.yml`
   composition has a release half, is *held* instead — no `Close`, the lease and token kept, a
   `ci_slot_hold` row written before `BuildSuccessful` — until its release run continues in the
   same container (`Continue` → `Continued`, then steps from index 0, and that run's own close
   ends the lease) or a release trigger ends the hold. The QA run is `SUCCESS` and announced as
   ever either way; the hold is no run status. `qits.ci.release-hold.enabled=false` closes after
   every run.

The same flow as diagrams is in [`docs/step-execution-flow.md`](docs/step-execution-flow.md). The
prose above stays the contract; the diagrams illustrate it.

**qits-ci spawns no process at all, holds no docker socket and calls no orchestrator** — the config
read is an HTTP call, and the container is a lease at qits-system. A step gets no docker socket
either: `docker: true` is a `CONFIG_ERROR`, and an image build is the target's builder's
(`build: true`, `$BUILDKIT_HOST`).

A step's script is **repo-controlled code**, so the slot is a hostile-code sandbox: user `1001`, no
docker socket, and the `qits.ci.slot.*` memory/pids/cpu caps. The daemon lives *inside* that sandbox
and the script is its child, so everything arriving over the socket is attacker-influenced data
about the run: recorded, never trusted.

**The daemon version is the pom, and that is the whole of it.** `CiDaemonPins.answer()` is resolved
once when a run is created, recorded on the run row, and injected into the run's slot, so a deploy landing mid-run cannot change the daemon a run's lease downloads.
What it answers is `CiDaemonBinary.VERSION` — a constant filtered into the
`eu.wohlben.qits:qits-ci-daemon-protocol` jar at build time, naming the `qits-ci-daemon` binary the
same release published. So the wire contract both sides speak and the binary one side downloads are
**one artifact**: bumping the pin bumps both, and a deployment act cannot mismatch them. The bump is
gated by this repository's own release request, which runs that binary at that version against this
host before the merge. The download address is version-addressed —
`https://registry.qits.<domain>/artifacts/daemons/qits-ci-daemon/<version>`, the version resolved from
that same constant and the origin composed from `qits.ci.domain` — and the socket a daemon dials is
`wss://ci.qits.<domain>/ci/daemon`, composed the same way. Neither is a key
(`qits.ci.daemon-binary-url-template` and `qits.ci.container-daemon-url` were deleted in qits-515).

**There is one override and it is expected to be unset.** `qits.ci.daemon-version-override`, blank
as shipped, runs a binary no release request of this repository has run against this host — which is
the honest reading of an override and why it is not called a pin. Setting it shows up as
`source: "override"` on the read below, so a deviation is visible without asking a deployment what
it holds.

**What that replaced, because the failure is the reason for all of it.** Until the retirement the
version came off a **ladder**: a durable table of candidate versions (`ci_daemon_pin`, dropped in
`V18`) adopted straight from the `SoftwareRelease` event qits-ci-daemon's release pipeline publishes,
each proven by launching it in a throwaway container and keeping it if the container dialled back
and spoke a protocol version this host knew. An adopted rung outranked the deployment's own
`qits.ci.daemon-version`. So **a daemon release reached every CI step container on the platform
without qits-ci's own test suite ever having run against it**, and the only gate on a protocol break
was a probe the released service ran on itself, in production, against its own host — a container
that dials and states a version has shown that it starts, not that it can run a step this host
understands. `qits.ci.daemon-version`, `qits.ci.daemon-autoadopt-enabled` and
`qits.ci.daemon-probe-image` are all retired with it, and the `ci-daemon-adopt` consumption is
abandoned.

**None of those keys is deleted from any standing deployment, and the rename is what makes that
safe.** Nothing on this platform deletes a configuration entry — qits-configuration reports an orphan
and never cleans it up, and `DELETE …/entries/{key}` needs `qits:admin` or `qits:system` — so the
platform still holds `env.QITS_CI_DAEMON_VERSION` carrying a sha256 digest qits-bootstrap wrote.
Reading a *different name* is what stops that residue deciding, with no deletion required and no
window in which it still does; it also gives the hatch a name no automation has ever written, so a
value found in it was put there by a person. `RetiredDaemonKeys` WARNs once at boot naming each
retired key it finds, its stale value and the version really in use — and never refuses to start,
because the entry is harmless by construction and an outage over a tidy-up is the worse trade.

**The pin is queryable.** `GET /ci/api/daemon` answers
`{daemonName, daemonVersion, previousDaemonVersion, source}` — what a run started right now would
download — which is a different and much smaller question than what `ci_run.daemon_version` records,
since that is history and the run listing clamps at 100. qits-artifacts' daemon GC reads it when it
plans a sweep and aborts with nothing deleted if it cannot, the same fail-closed shape the docker
strategy has against qits-cd's deployments. `daemonVersion` is **never blank** — the constant refuses
to exist rather than resolve to `""` — and `previousDaemonVersion` is **always** blank: it named the
rung below the current one, and a pinned version has no rung below, the fallback for a bad pin being
a commit that changes it. The key stays on the wire because another repository's sweep binds this
document's shape, and an always-blank key costs it nothing while a removed one costs it a change.

**`/q/health/ready`'s daemon entry is a readout now, not a gate.** It is `ci-daemon-version` (it was
`ci-daemon-pin`), it is UP unconditionally, and it reports the name, version and source as health
data. It had a DOWN arm while the ladder could fall all the way through — every candidate rejected
and nothing configured — and that state no longer exists. Nothing is lost at qits-cd's `awaitHealthy`
gate. (`CiRunnerReadinessCheck`, `ci-runners`, went with the runners in epic qits-1481: readiness
depends on no target, no lease and no inbound connection.)

**Failures stay distinguishable.** A lease that ended `FAILED` or `EXITED` before its daemon said
`Initialized` (its detail becomes the step's output), a daemon that never dialled within
`qits.ci.daemon-register-timeout-seconds`, a daemon that registered and then went quiet (for a
capability-4 daemon: whose `InitProgress` stopped changing, or that was still not done at the cap —
the output says which, with the last phase and bytes), a structured setup failure, a lost socket and a genuine step timeout are different recorded outcomes —
none of them is "the step failed with exit −1".

### Screenshot records

A release request's `screenshot-baselines` automation may record the outputs of a complete render,
so a later run **of the same release request** with the same sources, kind script and renderer
skips the render (qits-3449). Records never leave their release request: a run of another request,
or of none, never sees them. Two APIs, both for the run's own ci-run token while the run is RUNNING
(the binding of `putRunStepReport`):

- `PUT /ci/api/runs/{runId}/screenshot-records/{key}` stores `{"sourcesTree", "scriptSha256",
  "references":[{path, sha256, size}], "files":[{path, content (base64)}]}`. The key must be
  `sha256("qits screenshot record 1\nsources <tree>\nscript <sha256>\n")`. References must be
  `.ref` files under `.baselines/` in `__screenshots__/` or `testing/browser/freezes/`; files must be
  `testing/browser/routes.json` or `renderer.txt`; no `.git*`, `node_modules` or `.config` segment.
  At most 16 MiB, 200,000 references, 10 files of 4 MiB each. Only a `screenshot-baselines`
  automation of a release request may write (403 for any other run). Each run keeps one row per key
  and replaces only its own. A write whose outputs differ from another row of the same request and
  key is stored all the same, logged and answered 409, so the disagreement blocks reuse.
- `GET` the same path answers the record for the reading run, with every run that wrote it. The
  request's QA runs, release runs and automation runs may read. 404 when there is no record, 409
  when the request's rows for the key disagree, 404 ("render again") when any row cannot be verified.

**What qits-ci checks itself**, never taking the run's word for it:

- **Release request**: the backing branch `release/<qualifiedId>`, from the run's row: a QA run's
  branch, an automation's `baseRef`, or a release run's request id. Stored as `release_branch` and
  matched exactly on read.
- **Sources**: at read time, EVERY row of the request for the key must have the reader's sources.
  Its writer commit (the automation's fold) is the reader's commit, or the git host's complete diff
  of the two (`GET /githost/api/repositories/{repoId}/commits/{reader}/changes?parent={writer}`)
  touches only outputs and no gitlink. The outputs are exactly these full paths:
  - `\.baselines/(?:[^/]+/)*__screenshots__/(?:[^/]+/)*[^/]+\.ref`
  - `\.baselines/(?:[^/]+/)*testing/browser/freezes/(?:[^/]+/)*[^/]+\.ref`
  - `(?:[^/]+/)*testing/browser/routes\.json`
  - `(?:[^/]+/)*testing/browser/renderer\.txt`

  Anything else is a source, a `.png` or script under a `__screenshots__/` directory included. A
  truncated diff or a git host error fails closed: the reader renders. There is never a partial
  answer.
- **Script**: `kind_script_sha256`, the sha256 of the `screenshot-baselines` kind file packaged in
  this qits-ci, stored at write time. Rows of another kind file are not served.
- **Renderer**: the ci-slot digest pinned by the run that started the lease (a continued run
  follows `continuedFromRunId` back). No digest, no record.

`sourcesTree` and `scriptSha256` stay the writer's claims, checked only against the key. **What
stays repository-controlled** is what QA already trusts: the repository's own code at those
sources, which the render runs and which can write any output, and what the writer uploads as the
outputs of its render.

Content is stored once per hash, gzip-compressed (`screenshot_record_content`). Settings:
`qits.ci.screenshot-records.enabled` (true; false answers every GET 404 and every PUT 409) and
`qits.ci.screenshot-records.retention-days` (30; a daily job deletes older records and unused
content).

## Following a run, stopping one, and asking again

`GET /ci/api/runs/{runId}` is the whole live surface: while the run is `RUNNING` it carries a `live`
object — the step index in flight and the bounded tail it has printed. **Poll it.** There is no SSE
and no WebSocket on the read side; the daemon makes live output possible, it does not oblige a push
transport. The relay is memory and dies with the process — the persisted tail on each step row is
the record.

`POST /ci/api/runs/{runId}/cancel` answers 202 and asks the in-flight container to stop. Its optional
JSON body is `{ "reason": "…" }`; absent or blank records `USER_CANCELLED`. The step it
was on is recorded `FAILED` with "cancelled" in its output and the rest `SKIPPED`; the run itself
finishes as `CANCELLED`, not as a failed pipeline verdict. A run still
`QUEUED` can be cancelled too, and it is the cheap case: there is no container to ask, so the run is
recorded `CANCELLED` with no steps and no lease ever claims it. Cancelling a run that has already
finished is a 409. Like every other operation this service serves, it is in `docs/openapi.yml`;
nothing is hidden there any more, since the one hidden operation was the machine-only push intake.
A queued run is also cancelled automatically when a newer one supersedes it — a re-fold of the same
release request, or a newer tag of the same push: it records `DEDUPED` and the newer run's id, which
the run detail links to. Runs of triggers *without* `checkout:` are excluded, because distinct events
sharing `main` by convention are independent pipelines rather than duplicates.

**One repository builds one release request at a time** (qits-552). When a release request's QA run
(phase `RELEASE_REQUEST`) is accepted for a repository — by its event or by a retry — every other
request's unfinished QA run of that repository is superseded: a queued one is settled `CANCELLED` at
once, a running one is stopped in its slot, and both record `SUPERSEDED_BY_RELEASE_REQUEST` and the
newer run's id. The newest wins. Publish runs (`RELEASE`), runs that are no part of a release, other
repositories and the same request's own runs are untouched, and a superseded run publishes no
`BuildSuccessful`/`BuildFailed`.

**Two more reasons exist and no live path produces the rows they settle.** A `QUEUED` row no engine
can execute — a `POST_RECEIVE` leftover from a deployment that predates the 2026-09-05 retirement, or
an event run whose trigger snapshot cannot be read — is settled `CANCELLED` with `TRIGGER_RETIRED` or
`TRIGGER_UNREADABLE` by the lease request that finds it, rather than left sitting in
`/ci/api/runs/active` waiting for an engine that does not exist. Nobody cancelled it; the engine that
would have run it is gone, and the row is where that is written down.

**A cancelled run announces nothing at all.** Not `BuildSuccessful`, not `BuildFailed` — a person
withdrawing a question is not an answer to it, and the release gate on the other side reads every
`BuildFailed` as "this commit is not releasable". That contract is what makes the next paragraph
safe.

`POST /ci/api/runs/cancellations` — body `{"repoId": "…", "releaseRequestId": "…"}` — cancels **every**
unfinished run that repository has for that release request and answers 202 with the ids it stopped.
It is qits-projects' door for a request that was withdrawn, closed or re-scoped, and it is addressed
by the pair rather than by run id because the runs it stops build a fold nobody pushed: the sha is
rewritten by the next re-fold and the caller never held a run id. **Both halves of the key are
required** — one request folds many repositories and one repository carries many open requests, so
either alone would cancel a sibling's build. Nothing left in flight is a 202 with an empty list
rather than a 404: the caller asked for a state, and that state holds, which makes the call
idempotent and safe to retry.

`POST /ci/api/runs/{runId}/retry` answers 202 with `{"runId": "…"}` and runs that run's pipeline
again — same repository, same trigger file, same commit, same release request. It is for the red
that is about the platform rather than about the code (a flaked container, a registry that was down,
a step that hit its deadline), where nothing needs re-folding and no new event needs waiting for. The
new run builds the very sha the old one built, so its verdict lands on the same commit. Retrying a
run that has not finished is a 409; everything terminal is retryable, cancelled runs included.

**A run the infrastructure failed is retried automatically, at once** (qits-440). When a run goes
`FAILED` on a step that ended `LAUNCH_FAILED`, `NEVER_STARTED` or `CONNECTION_LOST` — exactly the
set `InfraFailures.INFRA_OUTCOMES` names, so a build's own exit code, 137
included (with the one exception below), a timeout, a failed checkout and a cancellation never qualify — qits-ci re-fires it through
this same retry path, into the ordinary queue on a fresh lease, and announces **no
`BuildFailed`** for it: a release request's gate hears only the retry's verdict, which carries
`retryOfRunId`, so an outage no longer rejects the request. At most `CiRunService.AUTO_RETRY_MAX` (2)
automatic retries in a row per original run, counted along `retryOfRunId`; the next infra failure
settles as an ordinary red. The retry says so on the run — `autoRetry: true` and `retryReason`
(`V25__run_auto_retry.sql`); the failed run keeps its `FAILED` row, its failing step's output ends
with `[infra failure (the connection to the run's lease container was lost on target …) — retried automatically as run <id>]`. A retry a person presses is
not marked and starts the count again.

**One exit code is infrastructure too** (qits-556): a step that ran and exited non-zero whose output
ends with one of `InfraFailures.INFRA_SIGNATURES` — `mount callback failed`, `failed to Lchown`,
`subordinate IDs in /etc/subuid`, `potentially insufficient UIDs or GIDs`, the words buildkit uses when
its user namespace cannot map an id a layer owns. It fails on that target every time and builds green
anywhere else, so `InfraFailures.isInfra` counts it like an infra outcome, and the retry line names it
(`the builder could not map a file owner ("failed to Lchown") on target …`). Only the last 40 lines are read, so a signature a build
printed and survived is not one.

**A retry is not kept off the target that failed it.** It asks a fresh lease and qits-system grants
it wherever it grants it. (`ci_run.avoid_runner_ids`, from qits-556 and unread since qits-443, is
dropped in `V39__run_leases.sql`.)

**How it gets past the dedupe.** `unique (trigger_event_id, repo_id, config_path)` is the
at-most-one-run-per-(event, trigger file) guarantee, and a retry is by definition the same three
values — the shape that constraint exists to refuse. So a retry mints its own **synthetic** trigger
identity, `retry:<its own run id>`: unique by construction, unmistakably local, and impersonating no
event qits-events ever minted. The constraint is untouched, and adding a column to it was rejected
for a concrete reason — the column is null on every ordinary row, and SQL treats a tuple containing a
null as never colliding, so the dedupe would have stopped firing platform-wide. `retry_of_run_id`
(V9) is then pure provenance, and it is what the API returns as `retryOfRunId`. The **causation** is
inherited rather than re-minted: the retry copies `causation_id` from the run it re-fires, so its
`BuildSuccessful` still hangs off the domain event that started the whole thing and a re-fired
release request is one chain in the log rather than an unexplained root.

## What a restart costs

**A run is a row from the moment it is accepted.** The trigger engine `INSERT`s before it returns,
with status `QUEUED`, asks qits-system for its CI lease (`lease_id`), and the lease's grant flips it
to `RUNNING`, naming the target in `target_id`. Before that, a queued
run was a closure on a single-threaded executor and nothing else — invisible to every read surface,
and gone with the process. That was the lossy intake: a redeploy landing between acceptance and the
build lost the build with no row anywhere to say so, and the fix was to replay the event by hand.
**Both halves of that loss are closed now**, and by different mechanisms: the row covers a restart
between accept and execution, and the durable claim covers a restart before the event was ever
accepted — an event announced while this process was away is read back off the event log rather than
needing a replay.

**The third half was the one that was still open, and it cost three release requests.** A run row
covers a restart *after* the event was evaluated, and the durable claim covers a restart *before* the
event was ever offered — between them sat the accept: `CiEventTriggerListener` hands the frame to the
trigger worker and returns, so the claim committed when the event was accepted for evaluation rather
than when a run row existed. The evaluation is a git-host fan-out and deliberately runs outside the
claiming transaction, so that gap could not simply be closed by widening a bracket — and the claim
lives on the *eventstream* datasource while runs live on ci's, which one JTA transaction cannot both
take. On 2026-09-04 a qits-ci redeploy landed in it: three release requests created within a second
of the cutover had their `ReleaseRequestChanged` claimed by the dying instance, no QA run was ever
recorded, and under a release gate that strictly requires verdicts they hung `PENDING` until they
were withdrawn and recreated.

What is durable now is the **acceptance**. `ci_owed_event` takes one row per accepted event, written
on ci's own datasource in its own transaction *before* the acceptance is reported back to the bus,
and deleted the moment the evaluation returns — so the table is **empty in a healthy process**, the
eventstream outbox's property, and a row in it is an event some process accepted and never evaluated.
An event that could not be recorded is not accepted at all: the listener throws, the claim rolls back,
and the bus offers it again.

Two sweeps clear what a dead process left: one at **boot**, which takes every row whatever its age
(`update_order: stop-first` — one CI process at a time, so a row at boot belongs to a process that is
gone), and a **periodic** one taking whatever has been owed longer than `qits.ci.trigger-owed-grace`,
so a boot sweep that ran while postgres or the git host was still coming up is not the only chance.
Re-evaluating is safe by construction: the `(trigger_event_id, repo_id, config_path)` constraint
makes a second evaluation of an event that already recorded its runs a no-op. A sweep settles a row
whenever the evaluation *returns*, including one that reached no readable repository — that is the
git host's case and behaves exactly as a live frame's does; only a **throw** leaves the row owed.

A shutdown also gives the evaluations it has already accepted five seconds to finish. Not the
durability mechanism — the ledger is — but an evaluation that completes there still writes its
`QUEUED` rows, which the successor's boot sweep re-enqueues like any other.

On boot:

- push-triggered runs left `RUNNING` are marked `FAILED` — their in-flight step died with the
  process and CI cannot assume arbitrary repository-authored work is safe to repeat;
- event-triggered runs left `RUNNING` have partial step rows cleared and go back to `QUEUED`, to be
  re-run from their stored event/trigger snapshot on a fresh lease (a `RUNNING` run that holds a
  lease is inherited instead and continues where it was, qits-1192 — see "Runs are CI leases"). That
  restart is what recovers them: the event was claimed when it arrived, so catch-up will not offer it
  a second time. Event pipelines are an at-least-once boundary and their scripts must be idempotent;
- runs left `QUEUED` stay queued and each is asked a lease (a lease a previous process asked for is
  ended and asked again), because they
  never started and the row says everything needed to start them. Nothing is lost and nothing has to
  be replayed;
- qits-ci removes no container — a slot belongs to its lease, and a lease no live run names is ended
  by the reconcile — and a daemon from a previous life that dials in names a launch this process
  does not know and is closed 1008;
- every event left in `ci_owed_event` is **re-evaluated**, on its own thread so a slow git host
  cannot lose the container healthcheck's race — the runs a dead process accepted and never
  recorded.

For an event-triggered run the row includes the original event timestamp, its canonical payload and
the exact trigger-file content that matched. Recovery reparses that snapshot, preserving both the
pipeline and `$QITS_EVENT_*` environment even if `main` moved while CI was down. It asks the event
log for nothing.

No durability is added beyond the row by design — the launch table is still memory, and that is what
keeps the rest of the restart story free.

**So the recording rule is revised, deliberately.** It used to be "a run is only ever recorded when
it says something true about a commit", which was a statement about when the `INSERT` happens. It is
now: *a run row exists from the moment the work is accepted, and it is removed again if it turns out
to describe nothing that happened.* What a finished run leaves behind is unchanged outcome for
outcome — no config file, a vanished commit and an unreachable git host all still leave **no row** —
the difference is a transient `QUEUED` row in between, which `GET /ci/api/runs/active` and, briefly,
a repository's own listing will show.

## Deploying it

- **qits-ci needs no docker socket.** It holds none, mounts none, spawns no process and calls no
  orchestrator: every run's ci-slot container is started and removed by the qits-system target its
  CI lease is granted on (see "Runs are CI leases"). Set `qits.system.url` (`QITS_SYSTEM_URL`) where
  qits-system is not `http://<env>-qits-system:8080`. A deployment still mounting
  `/var/run/docker.sock` into qits-ci is giving it root on the host for no reason left in the code.
  `qits.containers.url`, `qits.containers.client.*`, `qits.ci.containers.owner`,
  `qits.ci.containers.boot-reap-patience` and `qits.ci.containers.launch-patience` are deleted with
  the in-process executor (qits-506); a leftover entry for any of them is never read.
- **Capacity is qits-system's, and nothing on qits-ci sizes it.** How many runs execute at once is
  how many CI leases qits-system grants; an accepted run waits `QUEUED` with its lease asked for
  until one is granted. Each slot is capped by `qits.ci.slot.memory`, `.memory-swap`, `.pids-limit`
  and `.cpus` (4g, 4g, 4096, 2). Steps remain sequential within one run. `qits.ci.concurrent-builds`,
  the runner slots and the `qits.ci.memory-limit`/`pids-limit`/`cpus` caps are deleted.
- **`/q/health/ready` waits for nothing outside the process**: no target, no lease, no connection.
- **The run queue is ordered, not FIFO** (since 2026-09-07), and nothing has to be configured for
  that. Queued runs are claimed by: a release build (`SCMRelease`-triggered) before anything else;
  then dependency order, so a run whose repository qits-projects named downstream of another queued
  run's waits for it; then priority (`BLOCKING` … `LOWEST`, as declared on a release request in
  qits-projects, with anything absent or unrecognised treated as `MEDIUM`); then acceptance time. A
  platform that states none of it is claimed oldest-first, exactly as before. A run's own value is on
  `GET /ci/api/runs/*` as `priority`, so an operator can read why the queue reordered.
- **Make sure the process has `QITS_DOMAIN`**, the platform's public domain, which qits-deployments
  writes into every container (`qits.ci.domain` reads it). Every address a slot is told is composed
  from it — `https://<host>.qits.<domain>` — and there is nothing to fall back to: without it qits-ci
  asks no lease, and a run waits `QUEUED`. A slot's addresses have no override.
- Set `qits.ci.git-host-url` to the git host as reachable from the ci host. **It ends at the
  service, not at `/git`** — ci appends `/git/<repoId>` itself, because `/git` is the codebase's
  segment for the git host while *which* service hosts it is a deployment fact. The git host is
  **qits-githost**, which serves `/git/**` at its root, so the value is scheme+host+port and nothing
  else, and a read lands on `/git/<repoId>`. It used to be `http://qits-artifacts:8080/artifacts`
  while the host lived inside qits-artifacts; a value that keeps that segment 404s every read, and a
  404 on the blob reads as "this commit declares no pipeline", so every push would report no
  pipeline instead of an error. A step container does not use this key: it clones from the git
  host's public name.
- Configure no audience. A machine token must carry `qits-platform`, the platform's one audience —
  qits-idp puts it on every token it mints, whatever the client — and the shared guard reads it from
  its own shipped `qits.auth.machine.platform-audience`; it is not a deployment fact, and a
  `QITS_AUTH_MACHINE_AUDIENCE` entry sets nothing. What a caller may do once it is in is decided by
  its roles.
- Turn the machine guard on with `QITS_AUTH_MACHINE_REQUIRED=true`, once qits-idp is reachable.
  That one platform-wide gate switches on both the bearer validation and every `MachineAuth` call in
  the code, and it ships **off**: with it off the endpoints behave exactly as they did under network
  trust, no bearer needed. There is no third state. Turning it on with no audience set fails at
  startup rather than accepting tokens addressed elsewhere.
- Grant `project=*` to whatever posts `/ci/api/events/trigger`. That is the only guarded write left,
  and an event names no repository, so a grant naming one is a 403 there. **The git host needs no
  qits-idp client at all any more** — it announces pushes on the bus instead of posting to a guarded
  intake.
- The `/ci/api/events/` exemption on qits-gateway's `PublicPaths` covered the push intake and can go
  with it. The manual trigger is a machine call and is expected to carry a bearer; nothing on that
  prefix needs unauthenticated access.
- Keep the run **read** surface behind the deployment's auth policy. It is not machine-guarded, and
  it returns build logs.
- **Configure nothing for the deployer, and know that this is a change.** A deployment used to point
  `QITS_PLATFORM_DEPLOYMENTS_INTAKE_URL` (`qits.platform.deployments.intake-url`) at
  qits-platform-deployments and hand this service qits-idp client credentials
  (`QUARKUS_OIDC_CLIENT_CLIENT_ENABLED`, `QUARKUS_OIDC_CLIENT_CREDENTIALS_SECRET`) so the POST could
  carry a bearer. **All three are gone, and none of them is aliased** — a deployment still setting
  any of them is setting nothing. Runs and releases announce themselves on the bus and
  qits-platform-deployments subscribes — to `SoftwareRelease`, not to `BuildSuccessful`: a green
  build is not a deployment any more, a published release is. So what makes a deployment happen is
  `QITS_EVENTS_URL` and `QITS_EVENTSTREAM_ENABLED` below, plus a deployer that is subscribing, plus a
  pipeline that publishes something. The deployer's HTTP intake still exists for a manual replay, at
  `/events/software-released`; nothing here calls it.
- `qits.artifacts.image-repository` is the image namespace a step reads as
  `$QITS_IMAGE_REPOSITORY`, and the namespace a bare step image is recognised as this platform's by.
  It is not an address: a step is told the registry's public name, and its target pulls the pinned
  ci-slot image from that public name. **There is no registry host key** (qits-757): a pinned
  reference is addressed under `registry.qits.<QITS_DOMAIN>`, derived like every other public name.
  A deployment still stating the retired key is told at boot that nothing reads it
  (`control/RetiredRegistryKeys`).
- `qits.artifacts.maven.registry-url` (and `qits.artifacts.url`, blank by default) is where qits-ci
  **itself** asks the registry for a step image's digest, from inside the swarm; the shipped default
  is qits-artifacts' alias. It is not handed to a step.
- **The qits oidc client is the deployer's `idp:client` resource, and without it no step runs.**
  `.config/qits/deployments.yml` declares it, and the deployer injects `QITS_RESOURCE_IDP_URL`,
  `QITS_RESOURCE_IDP_CLIENT_ID` and `QITS_RESOURCE_IDP_CLIENT_SECRET`; configure none of them, and
  the old `QUARKUS_OIDC_CLIENT_*` entries set nothing. A step's only credential is its run's
  `ci-run` token, which qits-ci commissions at qits-idp — at `<QITS_RESOURCE_IDP_URL>/api/tokens`,
  with its own client id and secret as HTTP Basic — at the run's first step, and deletes when the
  run closes. With the client off a step is recorded `LAUNCH_FAILED`. `qits.ci.registry-auth.*` is
  gone, and a deployment still setting it is setting nothing. The token is readable by the step's
  own script, which runs repo-authored code, and it is worth one run rather than every future one.
  The leftovers of a killed process are reaped at boot and hourly
  (`qits.ci.commission.reconcile-interval`); a commission that could not be made fails the step
  after `qits.ci.commission.patience`.
- **Delete these deployment entries; nothing reads them** (qits-515): `QITS_CI_CONTAINER_GIT_URL`,
  `QITS_CI_CONTAINER_DAEMON_URL`, `QITS_CI_NETWORK`, `QITS_CI_DOCKER_AUTH_HOSTS`,
  `QITS_CI_BUILDKIT_ENABLED`, `QITS_CI_BUILDKIT_REGISTRY_HOST`, `QITS_CI_WORKSPACES_URL`,
  `QITS_CI_DAEMON_BINARY_URL_TEMPLATE`, `QITS_ARTIFACTS_NPM_HOSTED_URL`, `QITS_ARTIFACTS_DOCS_URL`,
  `QITS_MIRROR_MAVEN_CENTRAL_BUILD_URL`, `QITS_MIRROR_MAVEN_CENTRAL_STEP_URL`,
  `QITS_CI_RUNNER_INTERNAL_URL` and `QITS_CI_RUNNER_ARTIFACTS_INTERNAL_URL`. Each spelled a qits-net
  address for a step or a runner. The application declares none of them any more, so a deployer
  that still sets one is carrying a stale extra.
- **Give the process its two databases, and the deployment spec is how.**
  `.config/qits/deployments.yml` declares

      resources: postgresql:db, postgresql:eventstream:qits_ci_eventstream

  and qits-platform-deployments creates a role and a database per entry on the tier's postgres
  before the container starts, then injects `QITS_RESOURCE_DB_URL` / `_USERNAME` / `_PASSWORD` and
  `QITS_RESOURCE_EVENTSTREAM_URL` / `_USERNAME` / `_PASSWORD`. The two jars read those variables in
  their own shipped defaults — the `ci` jar the first triple, the qits-eventstream jar the second —
  so a deployment sets no datasource key of its own. **The resource names are load-bearing**: the
  variable names follow them, and renaming either in that file silently stops matching the jar that
  reads it. There is no default behind any of the six, so an unset one leaves the expression
  unresolvable and the process refuses to boot at Flyway rather than opening a store nobody meant.
- Point `QITS_EVENTS_URL` (`qits.events.url`) at qits-events — scheme, host and port, **no path**:
  the client appends `/events/api/events/{id}` and `/events/stream` itself, and a path here yields a
  doubled one and a 404 nothing retries out of. The shipped default is the qits-net alias
  `http://qits-events:8080`, which is already right for a deployment on that network and wrong for a
  host-run process. `qits.eventstream.enabled=false` turns the whole thing off, which is what a
  deployment with no qits-events wants — the keys and their defaults are the qits-eventstream
  jar's, not this module's.
- The outbox is the second of those two databases, with its own Flyway lineage, holding exactly the
  events a publish could not deliver — empty in a healthy process. It used to be a single-writer H2
  under `${user.home}`, and that default cost a rollout: in a container with no `HOME` the native
  binary resolves `user.home` to `?`, H2 refuses a path implicitly relative to the working
  directory, and the process failed to boot at Flyway before anything served. What replaced it
  cannot fail that way, because there is nothing left to default to.

## Direct ingress (qits-3260)

`ci.qits.<domain>` was served by the private edge until qits-3261. With `qits-ingress-core` the
service takes its callers itself: `tls: wildcard` and `ingress: direct` are both set. How the two
switches behave:

| `deployments.yml` | What happens |
| --- | --- |
| no `tls` key | Plain HTTP on 8080, no gate. It worked only behind an edge. With the edges retired, it is no longer an option. |
| `tls: wildcard` alone | The deployer hands over the platform certificate. At run time the library turns on TLS on 443 (`certificate_reload: restart`), the gate on 8080 and 443, CORS, 421 for a TLS request to another name, and a 5 s shutdown delay. This was the step while an edge still owned the name; now `ingress: direct` is the only mode. |
| `tls: wildcard` and `ingress: direct` (now) | The cutover: qits-dns points the name at the service. Nothing changes inside it. |

**The gate** accepts a `qits-platform` JWT, a `qits_tok_` (as a bearer or a Basic password,
introspected at idp with this service's own idp client), `Basic oauth2:<JWT>` and a Basic client id
and secret. The routes always see `Authorization: Bearer <JWT>`, so `@RolesAllowed` judges as
before. Without a credential only `/ci/q/health/*` answers, and the paths below; anything else is
401. If idp cannot be reached, the answer is 503. Inbound `X-Qits-*` headers are dropped unless the
caller holds a `qits:system` JWT.

**No anonymous path; session paths for swagger-ui.** `/ci/q/swagger-ui` and `/ci/q/openapi` open
with the `qits-session` cookie alone, as the retired edge let them.

**Blast radius.** A wrong 401 here stops every build and every release: no daemon socket opens and
no trigger lands. qits-deployments is not affected, so a platform rollback of this service still
works. Release it outside a build window (`update_order: stop-first`).

**What the native image resolves.** A native image reads `application.properties` (and
`META-INF/microprofile-config.properties`) at ordinal 0; the JVM build at 250. A line there for one
of the library's keys could hold in every test and not ship. `NativeConfigResolutionTest` resolves
the configuration the way the native image does and fails on such a line.

**Every caller, proven on 8080 and 443** (`ingress/IngressCallersTest`), in the credential form its
code sends:

| Caller | Credential | What the test does |
| --- | --- | --- |
| Every build step's qits-ci-daemon (`/ci/daemon`) | a WebSocket with the run's `qits_tok_` in `Authorization` (a JWT, as the retired edge sent it) | both forms open the socket (101); without a credential it is 401 |
| A step's reports (`PUT /runs/{runId}/steps/{i}/reports/{kind}`) | the run's `qits_tok_` | reaches the route |
| A step's screenshot record (`PUT`/`GET /runs/{runId}/screenshot-records/{key}`, up to 16 MiB) | the run's `qits_tok_` | an 11 MiB record reaches the route; none is 401 |
| A step's screenshot record (`PUT|GET /runs/{runId}/screenshot-records/{key}`, up to 16 MiB) | the run's `qits_tok_` | an 11 MiB record reaches the route; none is 401 |
| qits-bootstrap (`POST /events/trigger`, wire alias) | `qits:system` JWT; a junk bearer as its readiness probe | the trigger reaches the route; the junk bearer still gets its 401 |
| qits-projects, qits-maintenance, qits-workspaces, qits-orchestrator | their client-credentials JWT (`qits:system`) | the run list |
| The landing app | a person's JWT, from the landing origin | CORS preflight and the run list |
| The `qits` CLI and its MCP service | a person's JWT; a `qits_tok_` | the run list |
| A signed-in browser (`api-docs`) | `qits-session` cookie | swagger-ui and the API document; the API stays refused |
| The deployer's probe | none | `/ci/q/health/ready`; everything else is 401 |

The gate's idp calls are in the idp pact, made by the library's own `IdpCalls` in
`IngressIdpPactTest`.

**Revert:** delete `tls: wildcard`, or set `QITS_INGRESS_TLS_ENABLED=false` with `qits deployments
settings set` and deploy again.

## What is deliberately *not* here

The git host and everything it publishes (qits-githost), the repository and workspace contexts, and
anything to do with running a pipeline inside a workspace container. Pipelines run in their own
throwaway containers; a workspace is never involved.

Retries, a non-advisory gate, and clone/dependency caching across the per-step containers are
follow-ups, not omissions of the extraction. Per-step timeouts are not: a step may declare
`timeout-seconds:` in its `.config/qits/` pipeline file, and one that declares none gets
`qits.ci.step-timeout-seconds` — **30 minutes**. A step that hits its deadline is aborted, recorded
`TIMED_OUT` rather than `FAILED`, and the rest are `SKIPPED`; the run finishes `TIMED_OUT` too,
because running out of time is not a pipeline verdict.
