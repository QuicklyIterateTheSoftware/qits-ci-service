package eu.wohlben.qits.ci.targethost;

import eu.wohlben.qits.ci.control.CiDaemonDigests;
import eu.wohlben.qits.ci.control.CiRunOrdering;
import eu.wohlben.qits.ci.control.CiRunService;
import eu.wohlben.qits.ci.control.CiSlot;
import eu.wohlben.qits.ci.daemonhost.CiDaemonRegistry;
import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiRunStatus;
import eu.wohlben.qits.ci.entity.StepImages;
import eu.wohlben.qits.ci.idp.IdpCommissioner;
import eu.wohlben.qits.ci.idp.RunCommissions;
import eu.wohlben.qits.cidaemon.protocol.CiDaemonBinary;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * <b>A CI run is one CI lease on an execution target</b> (epic qits-1481, "CI in a slot",
 * qits-1544). This class is the run's half of that: it asks for the lease, follows it, starts the
 * run's driver once it is granted, and ends it.
 *
 * <h2>Asking ({@link #request})</h2>
 *
 * <p>When a run is queued — accepted, retried, or put back by the boot sweep — {@link
 * CiRunService#leaseCandidate} answers its row and pipeline (settling a row nothing can run on the
 * way, a {@code docker: true} pipeline as {@code CONFIG_ERROR}). Then, in this order:
 *
 * <ol>
 *   <li>the run's {@code ci-run} token is minted ({@link RunCommissions#forRun} — it moved here from
 *       the run's first step, so the token exists before anything can present it);
 *   <li>the run's one launch is registered with {@link CiDaemonRegistry}, bound to that token's
 *       subject;
 *   <li>the spec is composed ({@link CiSlotSpecs}): the ci-slot image as the run pinned it at accept,
 *       the run's environment, user {@value CiSlot#USER} and the {@code qits.ci.slot.*} limits;
 *   <li>{@code POST /system/api/leases} with {@code slotType CI}, {@code ownerRef <runId>} and the
 *       priority {@link CiRunOrdering#leasePriority} gives the run, and {@code builds: true} when
 *       a step of its pipeline declares {@code build: true} ({@link #buildsImages}, qits-2568);
 *   <li>the lease and the launch are recorded on the run's row, and a lease that cannot be recorded
 *       is ended again at once.
 * </ol>
 *
 * <p>Every request runs on one thread of its own ({@code ci-lease-requests}), so an accept never
 * waits for qits-system, and two requests for one run never race. A request that could not be made
 * — qits-system or qits-idp did not answer — leaves the run {@code QUEUED} with no lease, and the
 * reconcile asks again.
 *
 * <h2>Following ({@link #observe})</h2>
 *
 * <p>qits-system's {@code TargetLeaseChanged} ({@link TargetLeaseEvents}) and a reconcile of {@code
 * GET /system/api/leases} every {@code qits.ci.target-leases.reconcile-interval} (PT30S) both hand
 * a lease here, and so does the daemon's first dial ({@link CiDaemonRegistry.DaemonDialled}), which
 * is usually first of all:
 *
 * <ul>
 *   <li>{@code GRANTED} or {@code RUNNING}: the run is claimed ({@link CiRunService#claimLeased},
 *       one conditional UPDATE, so the three sources racing claim it once) and driven on a thread of
 *       its own, {@code ci-run-<runId>}. A granted lease's container is not there yet — the target
 *       pulls the ci-slot image first — so the driver's first step waits for {@code RUNNING} (or the
 *       daemon's dial) under {@code qits.ci.lease-start-timeout-seconds}, and only then starts the
 *       register clock: {@code RUNNING} and the dial are handed to {@link
 *       LeaseStepRunner#leaseRunning} (qits-1544).
 *   <li>A lease this process already drives can be reported {@code GRANTED} again (qits-1829):
 *       qits-system moves a {@code GRANTED} lease back to {@code QUEUED} ({@code targetId null},
 *       detail naming the target that went away) when its target disconnects past a grace or its
 *       runner stops acting, then grants the same lease id again, possibly on another target. The
 *       run keeps its driver throughout and the lease-start clock keeps counting from the original
 *       claim; only the row's own record of which target it runs on is stale, and {@link #start}
 *       catches that up ({@link CiRunService#regrantTarget}) rather than claiming or driving the run
 *       a second time.
 *   <li>{@code FAILED}, {@code EXITED}, or gone — a lease the reconcile's listing lacks is gone only
 *       once a read of it answers 404 (qits-1827): the run's token is deleted, and the step seam is
 *       told ({@link LeaseStepRunner#leaseEnded}). A run that was still waiting is claimed anyway, so
 *       its first step answers {@code LAUNCH_FAILED} with the lease's detail and the run is settled
 *       — and retried automatically — like any infra failure.
 *   <li>In any state, a positive {@code oomKills} (qits-1818): the run records the highest count
 *       seen for its lease and the scope that raised it, and a rise is noted on the step in flight.
 * </ul>
 *
 * <h2>Ending ({@link #end})</h2>
 *
 * <p>When the run closes, {@code DELETE /system/api/leases/{id}} — on {@code ci-lease-requests}, not
 * the closing thread (qits-2845), so a cancel answers at once while qits-system is unreachable;
 * the lease id is taken on the caller, and the run's tokens are given back after the end. The
 * reconcile also ends every lease of this service's that no live run names, once it is older than {@link #ORPHAN_AFTER} — a
 * request that crashed between asking and recording.
 *
 * <h2>The queued sweep ({@link #sweepQueued}, qits-3032)</h2>
 *
 * <p>A run left {@code QUEUED} past {@code qits.ci.target-leases.queued-reask-after} is looked at on
 * its own, apart from the reconcile: asked again when it holds no lease this process asked, and
 * asked a new one when qits-system answers 404 for the one it holds — a lease request qits-system
 * lost is never waited on until a restart.
 */
@ApplicationScoped
public class CiLeases {

  private static final Logger LOG = Logger.getLogger(CiLeases.class);

  /** How old an unnamed lease has to be before the reconcile ends it: a request's write window. */
  static final Duration ORPHAN_AFTER = Duration.ofMinutes(2);

  @Inject SystemLeases system;

  @Inject CiRunService runs;

  @Inject RunCommissions commissions;

  @Inject CiDaemonRegistry daemons;

  @Inject CiSlotSettings settings;

  @Inject CiSlotAddresses addresses;

  @Inject LeaseStepRunner steps;

  @Inject CiSlotHolds holds;

  /** The reconcile's interval: what "the reconcile has stalled" is measured in (qits-3032). */
  @ConfigProperty(name = "qits.ci.target-leases.reconcile-interval")
  Duration reconcileInterval = Duration.ofSeconds(30);

  /** How long a run waits QUEUED before the queued sweep looks at it (qits-3032). */
  @ConfigProperty(name = "qits.ci.target-leases.queued-reask-after")
  Duration queuedReaskAfter = Duration.ofMinutes(2);

  /**
   * The platform's PEM trust bundle, empty until one is held (epic qits-2524, "anchor delivery").
   * Read once per lease ASKED — never per lease observed, compared or re-sent, since there is no
   * such door — so {@link CiSlotSpecs#compose} carries the bundle this process holds at the moment
   * it composes a brand-new spec and nothing afterwards ever revisits that choice for the same
   * lease. {@code envEntry()} never throws.
   */
  @Inject eu.wohlben.qits.trust.TrustAnchors trustAnchors;

  /**
   * The digests of the daemon and the CLI a lease caches on its target's shared volume (qits-3425),
   * read once per lease asked, like {@link #trustAnchors}. Never throws; a version once resolved is
   * remembered by the adapter, so this costs a request only for a version no lease has asked yet.
   */
  @Inject CiDaemonDigests digests;

  /** One run's lease and the launch its daemon names. */
  public record Launch(UUID leaseId, String daemonId, String tokenSubject) {}

  private final ConcurrentHashMap<String, Launch> launches = new ConcurrentHashMap<>();

  private final ConcurrentHashMap<String, Thread> drivers = new ConcurrentHashMap<>();

  /** The one thread every lease request runs on. */
  private final ExecutorService requests =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "ci-lease-requests");
            t.setDaemon(true);
            return t;
          });

  private volatile boolean stopping;

  void onShutdown(@Observes ShutdownEvent event) {
    stopping = true;
  }

  @PreDestroy
  void shutdown() {
    stopping = true;
    requests.shutdownNow();
  }

  // --- asking -----------------------------------------------------------------------------------

  /** Ask for a queued run's lease, on the request thread. Never blocks and never throws. */
  public void request(String runId) {
    if (stopping) {
      return;
    }
    try {
      requests.execute(() -> requestNow(runId));
    } catch (RejectedExecutionException shuttingDown) {
      LOG.debugf("CI run %s: no lease asked for, this process is stopping", runId);
    }
  }

  /** {@link #request}, on the caller's thread — what the request thread runs, and what a suite calls. */
  void requestNow(String runId) {
    try {
      ask(runId);
    } catch (RuntimeException e) {
      LOG.warnf(e, "CI run %s: its lease could not be asked for; the reconcile asks again", runId);
    }
  }

  private void ask(String runId) {
    Optional<CiRunService.Reservation> candidate = runs.leaseCandidate(runId);
    if (candidate.isEmpty()) {
      return;
    }
    CiRun row = candidate.get().run();
    if (row.leaseId != null) {
      Launch held = launches.get(runId);
      if (held != null && held.leaseId().equals(row.leaseId)) {
        return; // asked already, by this process
      }
      // A lease a previous process asked for: nothing here holds its launch, so it is ended, the
      // tokens of the run that process minted are deleted, and a fresh one is asked for.
      LOG.infof("CI run %s: ending lease %s a previous process asked for", runId, row.leaseId);
      endQuietly(row.leaseId);
      commissions.revokeOrphaned(runId);
      if (!runs.forgetLease(runId, row.leaseId)) {
        return;
      }
    }
    Optional<CiSlotAddresses.Plane> plane = addresses.plane();
    if (plane.isEmpty()) {
      LOG.warnf(
          "CI run %s waits: this qits-ci knows no public domain (QITS_DOMAIN), so a lease has no"
              + " address to be told",
          runId);
      return;
    }
    IdpCommissioner.CommissionedToken token;
    try {
      token = commissions.forRun(runId, CiRunService.runEnv(candidate.get().request()));
    } catch (IdpCommissioner.CommissionFailedException notCommissioned) {
      LOG.warnf("CI run %s waits: %s", runId, notCommissioned.getMessage());
      return;
    }
    if (token == null) {
      LOG.warnf(
          "CI run %s waits: this qits-ci commissions no credentials"
              + " (quarkus.oidc-client.qits.client-enabled is off), so a lease would hold no token",
          runId);
      return;
    }
    String version = settings.daemonVersion();
    String daemonId = daemons.registerLaunch(runId, token.subject());
    CiSlotSpecs.Settings slot = settings.settings();
    CiSlotSpecs.LeaseRun leaseRun =
        new CiSlotSpecs.LeaseRun(
            runId,
            CiRunService.repoRefOf(row),
            row.branch,
            row.commitSha,
            daemonId,
            settings.resolveBinaryUrl(version),
            slotImageOf(row),
            CiRunService.runEnv(candidate.get().request()));
    SystemLeases.LeaseSpec spec =
        CiSlotSpecs.compose(
            slot,
            plane.get(),
            leaseRun,
            token,
            trustAnchors.envEntry(),
            digestsFor(digests, slot, leaseRun));
    SystemLeases.LeaseView lease;
    try {
      lease =
          system.create(
              new SystemLeases.CreateLease(
                  SystemLeases.SLOT_TYPE,
                  runId,
                  CiRunOrdering.leasePriority(row),
                  spec,
                  avoidTargetIdFor(row),
                  buildsImages(candidate.get().request())));
    } catch (SystemLeases.SystemUnavailable unavailable) {
      daemons.reap(daemonId);
      if (unavailable.status() == 409) {
        // LEASE_EXISTS: a live lease for this run nobody here recorded. It is ended, and the next
        // reconcile asks again.
        system.liveLeaseOf(runId).ifPresent(existing -> endQuietly(existing.id()));
      }
      LOG.warnf("CI run %s waits: %s", runId, unavailable.getMessage());
      return;
    }
    boolean recorded;
    try {
      recorded = runs.recordLease(runId, lease.id(), daemonId, token.subject(), version);
    } catch (RuntimeException unrecorded) {
      LOG.warnf("CI run %s: %s — ending lease %s", runId, unrecorded.getMessage(), lease.id());
      recorded = false;
    }
    if (!recorded) {
      // Settled or cancelled meanwhile, or the row could not be written: nothing could take this
      // lease back, so it does not stay.
      daemons.reap(daemonId);
      endQuietly(lease.id());
      commissions.release(runId);
      return;
    }
    launches.put(runId, new Launch(lease.id(), daemonId, token.subject()));
    LOG.infof(
        "CI run %s asked lease %s (priority %d, %s)",
        runId, lease.id(), CiRunOrdering.leasePriority(row), spec.image());
    observe(lease);
  }

  /**
   * The two digests a lease is told (qits-3425), each looked up at exactly the version the spec
   * sends: the daemon at the version its binary path ends with ({@link
   * CiSlotSpecs#daemonVersionOf}, which carries {@code qits.ci.daemon-version-override}), the CLI
   * at {@link CiSlotSpecs.Settings#artifactsCliVersion} (which carries {@code
   * qits.ci.artifacts-cli-version-override}) under the package the lease downloads, {@code
   * /artifacts/daemons/<package>/<version>}. A blank package is the CLI's off state: no lookup, and
   * the key goes empty. A lookup that throws despite its contract costs only its digest.
   */
  static CiSlotSpecs.Digests digestsFor(
      CiDaemonDigests port, CiSlotSpecs.Settings settings, CiSlotSpecs.LeaseRun run) {
    String daemonVersion = CiSlotSpecs.daemonVersionOf(run.daemonBinaryPath());
    String daemon =
        daemonVersion.isEmpty() ? "" : lookup(port, CiDaemonBinary.DAEMON_NAME, daemonVersion);
    String cliPackage =
        settings.artifactsCliPackage() == null ? "" : settings.artifactsCliPackage().trim();
    String cliVersion =
        settings.artifactsCliVersion() == null ? "" : settings.artifactsCliVersion();
    String cli =
        cliPackage.isEmpty() || cliVersion.isEmpty() ? "" : lookup(port, cliPackage, cliVersion);
    return new CiSlotSpecs.Digests(daemon, cli);
  }

  private static String lookup(CiDaemonDigests port, String name, String version) {
    if (port == null) {
      return "";
    }
    try {
      return port.sha256(name, version).orElse("");
    } catch (RuntimeException e) {
      LOG.warnf(e, "no digest for daemon %s/%s", name, version);
      return "";
    }
  }

  /**
   * Whether the run sends image builds to its target's shared builder (qits-2568): a step of its
   * pipeline declares {@code build: true}. qits-system caps the leases that do at the builder gate's
   * width plus one per target, so the memory a lease waiting at the gate would hold goes to the runs
   * that build nothing. A step that calls {@code buildctl} without declaring it is not counted; the
   * gate still queues its build.
   */
  static boolean buildsImages(CiRunService.EventRun request) {
    if (request == null || request.trigger() == null || request.trigger().pipeline() == null) {
      return false;
    }
    return request.trigger().pipeline().steps().stream()
        .anyMatch(eu.wohlben.qits.ci.control.CiPipeline.CiStepDecl::build);
  }

  /**
   * The target to steer this run's lease away from, when it has one (qits-2382): a retry's
   * predecessor's target, so an automatic re-fire does not land back on a target whose lease just
   * ran and never dialled back. Null for a run that is not a retry, for a predecessor whose row
   * cannot be read, or for one that recorded no target of its own — avoiding nothing is the correct
   * fallback for every one of those, never a reason to leave the run waiting.
   */
  private UUID avoidTargetIdFor(CiRun row) {
    if (row.retryOfRunId == null) {
      return null;
    }
    try {
      CiRun predecessor = runs.runRow(row.retryOfRunId);
      return predecessor == null ? null : predecessor.targetId;
    } catch (RuntimeException e) {
      LOG.debugf(
          "CI run %s: its predecessor %s could not be read to avoid its target: %s",
          row.id, row.retryOfRunId, e.getMessage());
      return null;
    }
  }

  /**
   * The ci-slot image a run's lease is asked with: the digest the run pinned at accept, or the tag
   * when it pinned nothing. Looked up under the bare tag, as spelled (qits-757); a run pinned under
   * a registry host before that reads back under it too ({@link StepImages#decode}).
   */
  static String slotImageOf(CiRun row) {
    String pinned = StepImages.decode(row.stepImages).get(CiSlot.IMAGE_TAG);
    return pinned != null ? pinned : CiSlot.IMAGE_TAG;
  }

  // --- following --------------------------------------------------------------------------------

  /** The lease states qits-system reports, as this service reads them. */
  enum State {
    QUEUED,
    GRANTED,
    RUNNING,
    EXITED,
    FAILED,
    ENDING,
    ENDED;

    static State parse(String value) {
      if (value == null) {
        return null;
      }
      for (State state : values()) {
        if (state.name().equalsIgnoreCase(value.trim())) {
          return state;
        }
      }
      return null;
    }
  }

  /**
   * What one lease of this service's says now — from the event, the reconcile or a read.
   *
   * <p><b>Resolved by the lease id first, the owner ref last</b> (epic qits-732). A lease's {@code
   * ownerRef} is the run it was asked for and stays that for the lease's whole life, while a slot
   * held for a release ({@link CiSlotHolds}) outlives that run, and the run a held slot is adopted
   * by is another. So: the run whose launch this process holds on that lease; else the hold of it,
   * whose own death handling answers ({@link CiSlotHolds#leaseObserved}); and only when neither
   * exists the owner ref, which is every lease a run asked for and nothing has claimed yet.
   */
  void observe(SystemLeases.LeaseView lease) {
    if (lease == null || lease.id() == null) {
      return;
    }
    String runId = runHolding(lease.id());
    if (runId == null) {
      if (holds.holds(lease.id())) {
        holds.leaseObserved(lease);
        return;
      }
      runId = lease.ownerRef();
    }
    if (runId == null) {
      return;
    }
    recordOomKills(runId, lease);
    State state = State.parse(lease.state());
    if (state == null) {
      LOG.debugf("Lease %s of run %s reports an unknown state %s", lease.id(), runId, lease.state());
      return;
    }
    switch (state) {
      case QUEUED, ENDING -> {
        /* waiting, or going: nothing for the run to do */
      }
      case GRANTED -> start(runId, lease);
      case RUNNING -> {
        running(runId, lease.id());
        start(runId, lease);
      }
      case EXITED, FAILED, ENDED -> ended(runId, lease.id(), describe(lease));
    }
  }

  /**
   * <b>The lease's out-of-memory kills, onto its run</b> (qits-1818). Whatever state the lease
   * reports — a running lease's count moves while it runs, and an exited one keeps its last sample —
   * a positive count is recorded on the run that holds the lease when it raises what the row holds
   * ({@link CiRunService#recordOomKills}: never lowered, only for the lease the row still names).
   * A rise is also noted on the run's step in flight ({@link LeaseStepRunner#noteInFlight}), so the
   * step that ended {@code 137} says why; a rise between steps or after the last one is on the run
   * alone. Never throws: the next event or reconcile reports the count again.
   */
  private void recordOomKills(String runId, SystemLeases.LeaseView lease) {
    Long kills = lease.oomKills();
    if (kills == null || kills <= 0) {
      return;
    }
    String scope = oomScopeOf(lease.oomScope());
    long rise;
    try {
      rise = runs.recordOomKills(runId, lease.id(), kills, scope);
    } catch (RuntimeException e) {
      LOG.debugf(
          "CI run %s: lease %s's %d out-of-memory kills could not be recorded (%s); the next report"
              + " records them",
          runId, lease.id(), kills, e.getMessage());
      return;
    }
    if (rise <= 0) {
      return;
    }
    String note = oomNote(rise, scope);
    LOG.infof("CI run %s: lease %s %s", runId, lease.id(), note);
    steps.noteInFlight(runId, note);
  }

  /** The line a rise of {@code rise} out-of-memory kills puts on the step in flight. */
  static String oomNote(long rise, String scope) {
    return "[the out-of-memory killer killed "
        + rise
        + (rise == 1 ? " process" : " processes")
        + " in this run's lease (scope "
        + (scope == null ? "unknown" : scope)
        + ")]";
  }

  /**
   * qits-system's scope word as the run records it: {@code LEASE} or {@code NODE}, in any case;
   * anything else, or nothing, is null — the column holds a word this service can read back.
   */
  static String oomScopeOf(String scope) {
    if (scope == null) {
      return null;
    }
    String word = scope.strip().toUpperCase(java.util.Locale.ROOT);
    return word.equals("LEASE") || word.equals("NODE") ? word : null;
  }

  /** The run whose launch this process holds on {@code leaseId}, or null. */
  private String runHolding(UUID leaseId) {
    for (Map.Entry<String, Launch> each : launches.entrySet()) {
      if (leaseId.equals(each.getValue().leaseId())) {
        return each.getKey();
      }
    }
    return null;
  }

  /**
   * The lease's container runs: the run's register clock starts now (qits-1544). Only for the lease
   * this process holds the launch of, so a late report of an earlier lease starts nothing.
   */
  private void running(String runId, UUID leaseId) {
    Launch launch = launches.get(runId);
    if (launch != null && launch.leaseId().equals(leaseId)) {
      steps.leaseRunning(runId);
    }
  }

  /** A granted lease's run: claimed once and driven. */
  private void start(String runId, SystemLeases.LeaseView lease) {
    if (stopping) {
      return;
    }
    if (drivers.containsKey(runId)) {
      regrant(runId, lease);
      return;
    }
    Optional<CiRunService.Reservation> claimed =
        runs.claimLeased(runId, lease.id(), lease.targetId());
    claimed.ifPresent(this::drive);
  }

  /**
   * A run this process already drives, reported {@code GRANTED} or {@code RUNNING} again on a
   * target that may not be the one its row names (qits-1829): qits-system can move a lease back to
   * {@code QUEUED} and grant it again elsewhere without this process ever losing the run's driver.
   * Only for the lease the launch this process holds names — a stale report of a lease this run no
   * longer holds changes nothing — and only with a target at all; the actual write is one
   * conditional UPDATE ({@link CiRunService#regrantTarget}) that is a no-op when the row already
   * names that target.
   */
  private void regrant(String runId, SystemLeases.LeaseView lease) {
    Launch launch = launches.get(runId);
    if (launch == null || !launch.leaseId().equals(lease.id()) || lease.targetId() == null) {
      return;
    }
    runs.regrantTarget(runId, lease.id(), lease.targetId());
  }

  /** A lease that ended while its run did not. */
  private void ended(String runId, UUID leaseId, String detail) {
    Launch launch = launches.get(runId);
    if (launch == null || !launch.leaseId().equals(leaseId)) {
      return;
    }
    LOG.infof("CI run %s: its lease %s ended — %s", runId, leaseId, detail);
    // The rule for every slot type: the lease's token goes the moment the lease reports it ended.
    commissions.release(runId);
    steps.leaseEnded(runId, detail);
    // A run still waiting is claimed anyway: its first step answers LAUNCH_FAILED with the detail,
    // and the run is settled — and retried — like any infra failure.
    if (!drivers.containsKey(runId) && !stopping) {
      runs.claimLeased(runId, leaseId, null).ifPresent(this::drive);
    }
  }

  /** The lease's own words for how it ended. */
  static String describe(SystemLeases.LeaseView lease) {
    StringBuilder words = new StringBuilder("lease " + lease.id() + " " + lease.state());
    if (lease.exitCode() != null) {
      words.append(" (exit ").append(lease.exitCode()).append(')');
    }
    if (lease.targetId() != null) {
      words.append(" on target ").append(lease.targetId());
    }
    if (lease.oomKills() != null && lease.oomKills() > 0) {
      words
          .append(", the out-of-memory killer killed ")
          .append(lease.oomKills())
          .append(lease.oomKills() == 1 ? " process" : " processes");
      String scope = oomScopeOf(lease.oomScope());
      if (scope != null) {
        words.append(" (scope ").append(scope).append(')');
      }
    }
    if (lease.detail() != null && !lease.detail().isBlank()) {
      words.append(": ").append(lease.detail().strip());
    }
    return words.toString();
  }

  /** The daemon of a run dialled in: its lease is running, whatever qits-system has said so far. */
  void onDialled(@Observes CiDaemonRegistry.DaemonDialled dialled) {
    Launch launch = launches.get(dialled.runId());
    if (launch != null && launch.daemonId().equals(dialled.daemonId())) {
      // A daemon that dialled runs in a container that runs: its register wait is over anyway.
      steps.leaseRunning(dialled.runId());
    }
    if (launch == null || drivers.containsKey(dialled.runId()) || stopping) {
      return;
    }
    try {
      system.get(launch.leaseId()).ifPresent(this::observe);
    } catch (RuntimeException e) {
      LOG.debugf(
          "CI run %s: its lease could not be read when its daemon dialled in (%s); the reconcile"
              + " claims it",
          dialled.runId(), e.getMessage());
    }
  }

  // --- driving ----------------------------------------------------------------------------------

  /** Runs a claimed run on a thread of its own. */
  private void drive(CiRunService.Reservation reservation) {
    String runId = reservation.run().id;
    driveOn(runId, () -> runs.executeReserved(reservation));
  }

  /** An inherited run, continued on a driver thread of its own ({@link LeaseStepRunner#inherit}). */
  void driveInherited(String runId, Runnable adopted) {
    driveOn(runId, adopted);
  }

  private void driveOn(String runId, Runnable work) {
    Thread driver =
        new Thread(
            () -> {
              try {
                work.run();
              } catch (eu.wohlben.qits.ci.control.CiStepRunner.ProcessStopping left) {
                LOG.infof("CI run %s: %s", runId, left.getMessage());
              } catch (Throwable t) {
                LOG.errorf(t, "CI run %s: its driver ended unexpectedly", runId);
              } finally {
                drivers.remove(runId, Thread.currentThread());
              }
            },
            "ci-run-" + runId);
    driver.setDaemon(true);
    if (drivers.putIfAbsent(runId, driver) != null) {
      return;
    }
    driver.start();
  }

  /**
   * A run continuing in a held slot (epic qits-732): {@code work} — the {@code Continue} and, once
   * answered, the run itself — on the run's own driver thread, {@code ci-run-<runId>}.
   */
  void driveContinued(String runId, Runnable work) {
    driveOn(runId, work);
  }

  /** {@link CiRunService#recordContinuedLaunch}, for the seam. */
  boolean recordContinuedLaunch(String runId, UUID leaseId, String daemonId, String tokenSubject) {
    return runs.recordContinuedLaunch(runId, leaseId, daemonId, tokenSubject);
  }

  /** The address plane a lease's environment is composed from, or empty with no public domain. */
  Optional<CiSlotAddresses.Plane> plane() {
    return addresses.plane();
  }

  /** Whether a driver of this process holds the run. */
  public boolean drives(String runId) {
    return drivers.containsKey(runId);
  }

  /** The run's lease and launch, as this process holds them. */
  public Optional<Launch> launchOf(String runId) {
    return Optional.ofNullable(launches.get(runId));
  }

  /** An inherited run's launch, held again (qits-1192). */
  void adopt(String runId, UUID leaseId, String daemonId, String tokenSubject) {
    launches.put(runId, new Launch(leaseId, daemonId, tokenSubject));
  }

  /**
   * Forgets a launch an inheritance gave up on. The lease stays on the row: the run's close, or the
   * request a re-queued run makes, ends it from there.
   */
  void forgetLaunch(String runId) {
    launches.remove(runId);
  }

  // --- ending -----------------------------------------------------------------------------------

  /**
   * Ends the run's lease: the one this process holds, or the one its row names, both read now and the
   * {@code DELETE} made on {@code ci-lease-requests} (qits-2845). Never throws and never waits for
   * qits-system: a lease that could not be ended is the reconcile's, which ends every lease no live
   * run names.
   */
  public void end(String runId) {
    end(runId, null);
  }

  /**
   * {@link #end(String)}, telling qits-system why: {@link SystemLeases#NEVER_DIALLED_BACK} when the
   * run's daemon never dialled back (qits-1809), null for every other end.
   */
  public void end(String runId, String reason) {
    end(runId, reason, null);
  }

  /**
   * {@link #end(String, String)}, then {@code then} — once the {@code DELETE} was attempted, on the
   * same thread, so what follows a lease's end (the run's tokens given back) still follows it; at
   * once on the caller when the run names no lease.
   */
  public void end(String runId, String reason, Runnable then) {
    Launch launch = launches.remove(runId);
    UUID leaseId = launch == null ? null : launch.leaseId();
    if (leaseId == null) {
      try {
        CiRun row = runs.runRow(runId);
        leaseId = row == null ? null : row.leaseId;
      } catch (RuntimeException e) {
        LOG.debugf("CI run %s: its row could not be read to end its lease: %s", runId, e.getMessage());
      }
    }
    if (leaseId == null) {
      runQuietly(then);
      return;
    }
    UUID ending = leaseId;
    offRequestThread(
        ending,
        () -> {
          try {
            endQuietly(ending, reason);
          } finally {
            runQuietly(then);
          }
        });
  }

  /**
   * Leases whose run closed (or whose held slot was abandoned) and whose daemon is still finishing
   * up after its {@code Close} (qits-2572): no longer any run's launch, and still named, so the
   * reconcile's orphan sweep does not end one under the daemon's telemetry flush. {@link #endClosed}
   * ends and forgets each.
   */
  private final Set<UUID> closing = ConcurrentHashMap.newKeySet();

  /**
   * A lease whose run is done with it, kept named until {@link #endClosed} ends it once its daemon
   * has hung up. The caller forgets the run's launch beside it ({@link #forgetLaunch}), so a
   * re-queued run of the same id asks a lease of its own and is never confused with this one.
   */
  void closing(UUID leaseId) {
    closing.add(leaseId);
  }

  /**
   * Ends a lease {@link #closing} kept, by its id — never by the run's, which may name a newer one by
   * now — with {@code reason} as {@link #end(String, String)} takes it. Never throws.
   */
  void endClosed(String runId, UUID leaseId, String reason) {
    endClosed(runId, leaseId, reason, null);
  }

  /**
   * {@link #endClosed(String, UUID, String)}, then {@code then}, as {@link #end(String, String,
   * Runnable)} runs it.
   */
  void endClosed(String runId, UUID leaseId, String reason, Runnable then) {
    offRequestThread(
        leaseId,
        () -> {
          try {
            endQuietly(leaseId, reason);
          } finally {
            closing.remove(leaseId);
            runQuietly(then);
          }
        });
  }

  private static void runQuietly(Runnable then) {
    if (then == null) {
      return;
    }
    try {
      then.run();
    } catch (RuntimeException e) {
      LOG.warnf(e, "What follows a lease's end failed");
    }
  }

  /**
   * A run's lease end, on {@code ci-lease-requests} rather than the caller (qits-2845). Its callers
   * are a run's close, and that is often an HTTP request thread — {@code POST
   * /ci/api/runs/{id}/cancel}, qits-projects cancelling a release request's runs, a superseded run's
   * cancel at accept — while
   * {@link SystemLeases} retries a qits-system it cannot connect to for about 30 s: the cancel held
   * its request that long before it answered. Here the close answers at once, the end is still
   * attempted straight after, a failed one is the reconcile's ({@link #endQuietly}), and the one
   * thread keeps every lease request in order — a lease asked for after this end is asked after it.
   * While this process stops the end runs on the caller, as it always did.
   */
  private void offRequestThread(UUID leaseId, Runnable end) {
    if (!stopping) {
      try {
        requests.execute(end);
        return;
      } catch (RejectedExecutionException shuttingDown) {
        LOG.debugf("Lease %s is ended on the caller: this process is stopping", leaseId);
      }
    }
    end.run();
  }

  private void endQuietly(UUID leaseId) {
    endQuietly(leaseId, null);
  }

  private void endQuietly(UUID leaseId, String reason) {
    try {
      if (reason == null) {
        system.end(leaseId);
      } else {
        system.end(leaseId, reason);
      }
    } catch (RuntimeException e) {
      LOG.warnf("Could not end lease %s (%s); the reconcile ends it", leaseId, e.getMessage());
    }
  }

  // --- the reconcile ----------------------------------------------------------------------------

  @Scheduled(
      every = "{qits.ci.target-leases.reconcile-interval}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
      skipExecutionIf = Scheduled.ApplicationNotRunning.class)
  void reconcileOnSchedule() {
    reconcile();
  }

  /**
   * One pass: every lease of this service's, against every run that holds one. A lease that moved is
   * observed, a run whose lease is gone is told so, a lease no live run names is ended, and a queued
   * run with no lease is asked one. A listing that could not be read changes nothing about a lease —
   * it must never read as "every lease is gone" — but the queued runs with no lease are asked one
   * all the same, as they are when one run's handling throws (qits-3032).
   *
   * <p><b>A lease missing from the listing is confirmed gone by a read of its own</b> (qits-1827).
   * The listing is taken first and the run table read after it, and {@code ci-lease-requests} can
   * ask a lease, record it on the run's row and hold its launch in between — so a run, or a held
   * slot, can name a lease newer than the listing it is compared with. Absence there is a stale
   * snapshot, not a verdict: {@code GET /system/api/leases/{id}} decides. A 404 is gone (the run is
   * told, the hold released); a lease it answers is observed like any listed one; and a read that
   * could not be made changes nothing for that run or hold this pass, the listing's own rule.
   */
  void reconcile() {
    if (stopping) {
      return;
    }
    try {
      reconcileLeases();
    } finally {
      // Not behind the listing (qits-3032): a run that holds no lease is asked one whatever the
      // listing did, and whatever one run's handling threw above.
      if (!stopping) {
        for (String runId : runs.queuedWithoutLease()) {
          request(runId);
        }
      }
    }
  }

  /** When the reconcile last read the listing and walked every run against it (qits-3032). */
  private volatile Instant lastPass = Instant.now();

  /** Why the listing could not be read, while it cannot; null once it can again. */
  private volatile String listingFailure;

  /** Whether the sweep has already said the reconcile stalled, so it says so once per stall. */
  private volatile boolean stallReported;

  private void reconcileLeases() {
    List<SystemLeases.LeaseView> listed;
    try {
      listed = system.list();
    } catch (RuntimeException e) {
      if (listingFailure == null) {
        LOG.warnf(
            "Could not list this service's leases; every pass asks again until it can: %s",
            e.getMessage());
      } else {
        LOG.debugf("Could not list this service's leases; the next pass asks again: %s", e.getMessage());
      }
      listingFailure = e.getMessage();
      return;
    }
    if (listingFailure != null) {
      LOG.infof("This service's leases can be listed again");
      listingFailure = null;
    }
    Map<UUID, SystemLeases.LeaseView> byId = new HashMap<>();
    for (SystemLeases.LeaseView lease : listed) {
      if (lease.id() != null) {
        byId.put(lease.id(), lease);
      }
    }
    Map<UUID, String> named = new HashMap<>();
    // A slot held for a release names its lease, so the orphan sweep below never ends it, and a held
    // lease qits-system no longer has is a slot that is gone (epic qits-732) — "no longer has" asked
    // of the lease itself, since the listing may predate it (qits-1827).
    for (UUID heldLease : holds.heldLeases()) {
      SystemLeases.LeaseView lease = byId.get(heldLease);
      if (lease == null) {
        Optional<SystemLeases.LeaseView> read;
        try {
          read = system.get(heldLease);
        } catch (RuntimeException e) {
          LOG.debugf(
              "Held lease %s is not listed and could not be read; the next pass asks again: %s",
              heldLease, e.getMessage());
          continue;
        }
        if (read.isEmpty()) {
          holds.release(heldLease, CiSlotHolds.LEASE_ENDED);
          continue;
        }
        lease = read.get();
      }
      named.put(heldLease, lease.ownerRef());
      holds.leaseObserved(lease);
    }
    // A closed run's lease whose daemon is still hanging up (qits-2572), and a released hold's: the
    // teardown waiting on the daemon ends them.
    for (UUID closed : closing) {
      named.put(closed, "closing");
    }
    for (UUID closed : holds.closingLeases()) {
      named.put(closed, "closing");
    }
    for (CiRun run : runs.leasedRuns()) {
      named.put(run.leaseId, run.id);
      // One run's trouble is that run's (qits-3032): it never ends the pass for every other run,
      // nor the orphan sweep and the queued runs' asks after it.
      try {
        reconcileRun(run, byId.get(run.leaseId));
      } catch (RuntimeException e) {
        LOG.warnf(e, "CI run %s: the lease reconcile could not settle it this pass", run.id);
      }
    }
    Instant now = Instant.now();
    for (SystemLeases.LeaseView lease : listed) {
      State state = State.parse(lease.state());
      if (state == null || state == State.ENDED || state == State.ENDING) {
        continue;
      }
      String runId = named.get(lease.id());
      boolean young =
          lease.requestedAt() != null && lease.requestedAt().isAfter(now.minus(ORPHAN_AFTER));
      if (runId == null && !young) {
        LOG.infof("Ending lease %s of run %s: no live run names it", lease.id(), lease.ownerRef());
        endQuietly(lease.id());
      }
    }
    lastPass = Instant.now();
    stallReported = false;
  }

  /** One run that holds a lease, against the listing's view of it (null: not listed). */
  private void reconcileRun(CiRun run, SystemLeases.LeaseView lease) {
    if (run.status == CiRunStatus.QUEUED && !launches.containsKey(run.id)) {
      // A lease a previous process asked for: the request ends it and asks a fresh one.
      request(run.id);
    } else if (lease != null) {
      observe(lease);
    } else if (launches.containsKey(run.id)
        && Objects.equals(launches.get(run.id).leaseId(), run.leaseId)) {
      confirmGone(run);
    }
  }

  /**
   * A run whose lease the listing lacks: asked of the lease itself before the run is told it is gone
   * (qits-1827). The lease may have been asked, recorded and launched after the listing was taken —
   * live, a just-retried run's {@code QUEUED} lease was reported gone 1.5s after it was asked and
   * the run failed {@code LAUNCH_FAILED} at once. A 404 is gone; an answer is observed, so a {@code
   * QUEUED} lease waits and an ended one ends the run in its own words; no answer changes nothing.
   *
   * <p>Gone is two things (qits-3032). A run that is still {@code QUEUED} was never granted the
   * lease, so nothing of it ever ran: qits-system lost the request — a restart, an OOM kill — and
   * the run is asked a new lease ({@link #leaseLost}) rather than failed. A run that holds a driver
   * is told its lease ended, as before.
   */
  private void confirmGone(CiRun run) {
    Optional<SystemLeases.LeaseView> read;
    try {
      read = system.get(run.leaseId);
    } catch (RuntimeException e) {
      LOG.debugf(
          "CI run %s: lease %s is not listed and could not be read; the next pass asks again: %s",
          run.id, run.leaseId, e.getMessage());
      return;
    }
    if (read.isPresent()) {
      observe(read.get());
    } else if (run.status == CiRunStatus.QUEUED && !drivers.containsKey(run.id)) {
      leaseLost(run.id, run.leaseId);
    } else {
      ended(run.id, run.leaseId, "lease " + run.leaseId + " is gone from qits-system");
    }
  }

  /**
   * A {@code QUEUED} run's lease that qits-system holds no more — it answers 404 for it — and that
   * was never granted (qits-3032): the launch is let go (its daemon reaped, its token given back),
   * the row forgets the lease, and a new one is asked for. Only for the lease the launch this process
   * holds names, so a stale read of an older lease changes nothing.
   */
  private void leaseLost(String runId, UUID leaseId) {
    Launch launch = launches.get(runId);
    if (launch == null || !launch.leaseId().equals(leaseId) || !launches.remove(runId, launch)) {
      return;
    }
    LOG.infof(
        "CI run %s: qits-system no longer holds its lease %s, which was never granted; asking a new"
            + " one",
        runId, leaseId);
    daemons.reap(launch.daemonId());
    commissions.release(runId);
    if (runs.forgetLease(runId, leaseId)) {
      request(runId);
    }
  }

  // --- the queued sweep (qits-3032) -------------------------------------------------------------

  @Scheduled(
      every = "{qits.ci.target-leases.queued-sweep-interval}",
      delayed = "{qits.ci.target-leases.queued-sweep-interval}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
      skipExecutionIf = Scheduled.ApplicationNotRunning.class)
  void sweepQueuedOnSchedule() {
    sweepQueued(Instant.now());
  }

  /** Runs the sweep has said it asks again, so it says so once per run, not once per pass. */
  private final Set<String> reasked = ConcurrentHashMap.newKeySet();

  /**
   * <b>No run waits QUEUED on a lease request nobody holds</b> (qits-3032). On 2026-12-02/03 runs
   * sat {@code QUEUED} for 8.5 h and again for 9 h with every CI slot free and no lease ever asked
   * for them at qits-system, while runs queued after them were asked and ran; only a qits-ci restart
   * — its boot sweep — asked them again. The reconcile is meant to, but it asks only behind a
   * listing it could read and a pass that completed.
   *
   * <p>So, apart from the reconcile and on a thread of its own, every run {@code QUEUED} for longer
   * than {@code qits.ci.target-leases.queued-reask-after} is looked at on its own:
   *
   * <ul>
   *   <li>no lease, or a lease this process holds no launch of: asked again ({@link #request}, whose
   *       one thread makes an ask already pending a no-op);
   *   <li>the lease this process asked: read ({@code GET /system/api/leases/{id}}). A 404 is a lease
   *       qits-system lost, and a new one is asked ({@link #leaseLost}); any answer is observed like a
   *       {@code TargetLeaseChanged}, so a grant whose event was lost starts the run; a read that
   *       could not be made changes nothing this pass.
   * </ul>
   *
   * <p>It also says, once per stall, when the reconcile has not completed a pass for five of its
   * intervals — the condition that left those runs waiting, which until now logged nothing above
   * DEBUG. Never throws.
   */
  void sweepQueued(Instant now) {
    if (stopping) {
      return;
    }
    reportStalledReconcile(now);
    List<CiRun> queued;
    try {
      queued = runs.queuedRuns();
    } catch (RuntimeException e) {
      LOG.warnf("The queued sweep could not read the queued runs; the next pass asks again: %s", e.getMessage());
      return;
    }
    Set<String> stillQueued = ConcurrentHashMap.newKeySet();
    for (CiRun run : queued) {
      stillQueued.add(run.id);
      if (run.createdAt != null && run.createdAt.isAfter(now.minus(queuedReaskAfter))) {
        continue;
      }
      try {
        sweepQueuedRun(run);
      } catch (RuntimeException e) {
        LOG.warnf(e, "CI run %s: the queued sweep could not look at it this pass", run.id);
      }
    }
    reasked.retainAll(stillQueued);
  }

  private void sweepQueuedRun(CiRun run) {
    if (stopping || drivers.containsKey(run.id)) {
      return;
    }
    Launch launch = launches.get(run.id);
    if (run.leaseId == null || launch == null || !launch.leaseId().equals(run.leaseId)) {
      String why =
          run.leaseId == null
              ? "holds no lease"
              : "this process holds no launch of its lease " + run.leaseId;
      if (reasked.add(run.id)) {
        LOG.infof(
            "CI run %s has been QUEUED since %s and %s; asking for its lease again",
            run.id, run.createdAt, why);
      } else {
        LOG.debugf("CI run %s is still QUEUED and %s; asking for its lease again", run.id, why);
      }
      request(run.id);
      return;
    }
    Optional<SystemLeases.LeaseView> read;
    try {
      read = system.get(run.leaseId);
    } catch (RuntimeException e) {
      LOG.debugf(
          "CI run %s: its lease %s could not be read; the next sweep asks again: %s",
          run.id, run.leaseId, e.getMessage());
      return;
    }
    if (read.isEmpty()) {
      leaseLost(run.id, run.leaseId);
    } else {
      observe(read.get());
    }
  }

  /** Says once per stall that the reconcile has not completed a pass for five of its intervals. */
  private void reportStalledReconcile(Instant now) {
    Duration bound = reconcileInterval.multipliedBy(5);
    Instant last = lastPass;
    if (stallReported || !last.isBefore(now.minus(bound))) {
      return;
    }
    stallReported = true;
    String failure = listingFailure;
    LOG.warnf(
        "The lease reconcile has not completed a pass since %s%s; the queued sweep asks queued runs"
            + " their leases meanwhile",
        last, failure == null ? "" : " (the listing fails: " + failure + ")");
  }

  /** For a suite: wait until no lease request is pending on the request thread. */
  boolean awaitRequests(Duration timeout) {
    java.util.concurrent.CompletableFuture<Void> marker = new java.util.concurrent.CompletableFuture<>();
    try {
      requests.execute(() -> marker.complete(null));
      marker.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
      return true;
    } catch (Exception e) {
      return false;
    }
  }

  /** For a suite: whether the run's row is RUNNING. */
  boolean running(String runId) {
    CiRun row = runs.runRow(runId);
    return row != null && row.status == CiRunStatus.RUNNING;
  }
}
