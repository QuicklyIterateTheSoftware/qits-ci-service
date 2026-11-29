package eu.wohlben.qits.ci.targethost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.control.CiDaemonPins;
import eu.wohlben.qits.ci.control.CiRepoRef;
import eu.wohlben.qits.ci.control.CiRunService;
import eu.wohlben.qits.ci.control.CiStepRunner;
import eu.wohlben.qits.ci.daemonhost.CiDaemonRegistry;
import eu.wohlben.qits.ci.daemonhost.CiStepRelay;
import eu.wohlben.qits.ci.daemonhost.ScriptedLeaseDaemon;
import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiRunStatus;
import eu.wohlben.qits.ci.entity.CiTriggerType;
import eu.wohlben.qits.ci.idp.RunCommissions;
import eu.wohlben.qits.ci.idp.StubIdp;
import eu.wohlben.qits.cidaemon.protocol.Ack;
import eu.wohlben.qits.cidaemon.protocol.CiDaemonMessage;
import eu.wohlben.qits.cidaemon.protocol.Close;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * <b>A green QA run's CI slot, held for its release</b> (epic qits-732, qits-1788): the seam's half
 * of entering a hold, every reason that ends one, and the lease bookkeeping that keeps a held lease
 * alive. Plain JUnit, {@link CiLeasesTest}'s wiring: a real {@link CiDaemonRegistry} with a scripted
 * daemon on one connection, a real {@link StubIdp} behind a real {@link RunCommissions}, a recording
 * qits-system, the run table stood in for, and the {@code ci_slot_hold} rows held in memory.
 *
 * <p>The run's half — which runs are offered, before the verdict, and that a held run is no active
 * run — is {@code CiSlotHoldOfferTest}'s, in the {@code ci} module.
 */
class CiSlotHoldTest {

  private static final String RUN = "8e1f0a2b-3c4d-4e5f-8a9b-0c1d2e3f4a5b";

  private static final String NEWER_RUN = "8e1f0a2b-3c4d-4e5f-8a9b-0c1d2e3f4a5c";

  /** The release run (phase 2) that continues in the held slot. */
  private static final String RELEASE_RUN = "8e1f0a2b-3c4d-4e5f-8a9b-0c1d2e3f4a5d";

  private static final String VERSION = "2026.1031.120000";

  private static final String TAG_SHA = "e".repeat(40);

  private static final String REPO = "5ca0e7e9-repo";

  private static final String REQUEST = "6c1f9a52-0000-4000-8000-000000000042";

  private static final String MERGED = "d".repeat(40);

  private static final Instant NOW = Instant.parse("2026-10-31T12:00:00Z");

  private StubIdp idp;

  private final List<String> calls = Collections.synchronizedList(new ArrayList<>());

  /** Each run's lease, by owner ref. */
  private final Map<String, UUID> leaseOf = new ConcurrentHashMap<>();

  /** What qits-system lists, for the reconcile. */
  private final List<SystemLeases.LeaseView> listed = Collections.synchronizedList(new ArrayList<>());

  /** What a read of one lease answers, by id; absent is a 404. */
  private final Map<UUID, SystemLeases.LeaseView> readable = new ConcurrentHashMap<>();

  private final Map<String, CiRun> rows = new ConcurrentHashMap<>();

  private final InMemoryRows holdRows = new InMemoryRows();

  private CiLeases leases;

  private LeaseStepRunner steps;

  private CiSlotHolds holds;

  private CiDaemonRegistry registry;

  private final List<ScriptedLeaseDaemon> daemons = new ArrayList<>();

  /** The held launch's token subject and daemon id, as {@link #held} found them. */
  private String phaseOneSubject;

  private String holdRowsDaemon;

  /** What the run table was asked to record about a continued launch: "<runId> <daemonId>". */
  private final List<String> recordedLaunches = Collections.synchronizedList(new ArrayList<>());

  @BeforeEach
  void wire() {
    idp = new StubIdp();
    registry = ScriptedLeaseDaemon.registry(Duration.ofSeconds(30));
    RunCommissions commissions = idp.runCommissions(Duration.ofMillis(200));

    holds = new CiSlotHolds();
    holds.system = new RecordingSystem();
    holds.daemons = registry;
    holds.commissions = commissions;
    holds.rows = holdRows;
    holds.enabled = true;
    holds.timeout = Duration.ofSeconds(60);
    holds.clock = Clock.fixed(NOW, ZoneOffset.UTC);

    leases = new CiLeases();
    leases.system = holds.system;
    leases.runs = new StandInRuns();
    leases.commissions = commissions;
    leases.daemons = registry;
    leases.settings = SlotFixtures.shippedSettings();
    leases.settings.pins = new CiDaemonPins();
    leases.settings.pins.versionOverride = Optional.empty();
    leases.addresses = CiSlotAddresses.forDomain(SlotFixtures.DOMAIN);
    leases.holds = holds;
    leases.trustAnchors = SlotFixtures.noTrustAnchors();

    steps = new LeaseStepRunner();
    steps.daemons = registry;
    steps.relay = new CiStepRelay();
    steps.commissions = commissions;
    steps.settings = leases.settings;
    steps.leases = leases;
    steps.holds = holds;
    steps.initTimeoutSeconds = 5;
    steps.stepTimeoutGraceSeconds = 5;
    leases.steps = steps;

    rows.put(RUN, queuedRun(RUN));
    rows.put(NEWER_RUN, queuedRun(NEWER_RUN));
  }

  @AfterEach
  void stop() {
    daemons.forEach(ScriptedLeaseDaemon::close);
    idp.close();
    leases.shutdown();
  }

  // --- entering ---------------------------------------------------------------------------------

  @Test
  public void aGreenQaRunOnACapabilityThreeDaemonKeepsItsLeaseDaemonAndToken() {
    ScriptedLeaseDaemon daemon = leasedAndDialled(RUN, 3);

    assertTrue(steps.holdSlot(candidate(RUN)), "held");

    UUID lease = leaseOf.get(RUN);
    assertTrue(holds.holds(lease));
    assertTrue(holdRows.rows.containsKey(lease), "the row is written");
    CiSlotHolds.Hold row = holdRows.rows.get(lease);
    assertEquals(RUN, row.heldFromRunId(), "still the lease's ownerRef");
    assertEquals(REQUEST, row.releaseRequestId());
    assertEquals(MERGED, row.mergedSha());
    assertEquals(NOW.plusSeconds(60), row.expiresAt());
    assertFalse(calls.contains("DELETE " + lease), "no lease ended: " + calls);
    assertFalse(sent(daemon).stream().anyMatch(Close.class::isInstance), "no Close");
    assertTrue(idp.deletedTokens.isEmpty(), "the phase-1 token is kept");
    assertTrue(leases.launchOf(RUN).isEmpty(), "the launch moved from the run to the hold");
    assertEquals(CiDaemonRegistry.Phase.INITIALIZED, registry.phaseOf(row.daemonId()));
    assertEquals(
        List.of(new Ack(3)),
        sent(daemon).stream().filter(Ack.class::isInstance).toList(),
        "a capability-3 daemon is answered in kind");
  }

  @Test
  public void aCapabilityTwoDaemonIsAckedInKindAndItsRunClosesAsBefore() {
    ScriptedLeaseDaemon daemon = leasedAndDialled(RUN, 2);

    assertEquals(
        List.of(new Ack(2)),
        sent(daemon).stream().filter(Ack.class::isInstance).toList(),
        "a v2 daemon from a pre-deploy lease exits on an Ack version it does not know");
    assertFalse(steps.holdSlot(candidate(RUN)), "a v2 launch is never held");
    steps.runClosed(RUN);
    awaitLeaseEnds();

    assertTrue(calls.contains("DELETE " + leaseOf.get(RUN)), calls.toString());
    assertTrue(sent(daemon).stream().anyMatch(Close.class::isInstance));
    assertTrue(idp.deletedTokens.contains("token-1"));
    assertTrue(holdRows.rows.isEmpty());
  }

  @Test
  public void withTheSwitchOffEveryRunClosesAsBefore() {
    holds.enabled = false;
    ScriptedLeaseDaemon daemon = leasedAndDialled(RUN, 3);

    assertFalse(steps.holdSlot(candidate(RUN)));
    steps.runClosed(RUN);
    awaitLeaseEnds();

    assertTrue(calls.contains("DELETE " + leaseOf.get(RUN)), calls.toString());
    assertTrue(sent(daemon).stream().anyMatch(Close.class::isInstance));
    assertTrue(holdRows.rows.isEmpty());
  }

  @Test
  public void aLaunchWhoseLeaseAlreadyEndedIsNotHeld() {
    leasedAndDialled(RUN, 3);
    steps.leaseEnded(RUN, "lease EXITED");

    assertFalse(steps.holdSlot(candidate(RUN)));
    assertTrue(holdRows.rows.isEmpty());
  }

  @Test
  public void aNewerHoldOfTheSameRequestReleasesTheOlder() {
    ScriptedLeaseDaemon older = leasedAndDialled(RUN, 3);
    assertTrue(steps.holdSlot(candidate(RUN)));
    leasedAndDialled(NEWER_RUN, 3);

    assertTrue(steps.holdSlot(candidate(NEWER_RUN)));

    assertFalse(holds.holds(leaseOf.get(RUN)), "superseded");
    assertTrue(holds.holds(leaseOf.get(NEWER_RUN)));
    assertEquals(Set.of(leaseOf.get(NEWER_RUN)), holdRows.rows.keySet());
    assertTrue(calls.contains("DELETE " + leaseOf.get(RUN)), calls.toString());
    assertFalse(calls.contains("DELETE " + leaseOf.get(NEWER_RUN)));
    assertTrue(sent(older).stream().anyMatch(Close.class::isInstance));
    assertTrue(idp.deletedTokens.contains("token-1"), "the older run's token goes");
    assertFalse(idp.deletedTokens.contains("token-2"), "the newer one's stays");
  }

  // --- ending -----------------------------------------------------------------------------------

  @Test
  public void noEventWithinTheWindowEndsTheLease() {
    ScriptedLeaseDaemon daemon = held(RUN);
    UUID lease = leaseOf.get(RUN);

    holds.sweep();
    assertTrue(holds.holds(lease), "not yet");

    holds.clock = Clock.fixed(NOW.plusSeconds(60), ZoneOffset.UTC);
    holds.sweep();

    assertReleased(lease, daemon, "token-1");
  }

  /**
   * qits-2572: the daemon flushes its last telemetry on the phase-1 token from inside the held lease
   * after its Close, so the lease and the token go only once it has hung up — and the reconcile's
   * orphan sweep leaves the lease alone meanwhile.
   */
  @Test
  public void aReleasedHoldEndsItsLeaseAndTokenOnlyOnceItsDaemonHasHungUp() throws Exception {
    ScriptedLeaseDaemon.closeGrace(registry, Duration.ofSeconds(30));
    ScriptedLeaseDaemon daemon = held(RUN);
    daemon.keepOpenOnClose();
    UUID lease = leaseOf.get(RUN);

    assertTrue(holds.release(lease, CiSlotHolds.TIMEOUT));

    assertTrue(sent(daemon).stream().anyMatch(Close.class::isInstance), "Close at once");
    assertFalse(holds.holds(lease), "the hold is gone at once");
    listed.add(
        new SystemLeases.LeaseView(lease, RUN, "RUNNING", null, null, null, NOW.minusSeconds(600)));
    leases.reconcile();
    Thread.sleep(300);
    assertFalse(calls.contains("DELETE " + lease), "not ended, by the release or the reconcile");
    assertTrue(idp.deletedTokens.isEmpty(), "and the token the daemon flushes on is kept");
    assertEquals(Set.of(lease), holds.closingLeases());

    daemon.hangUp();

    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    while (!(calls.contains("DELETE " + lease) && idp.deletedTokens.contains("token-1"))) {
      assertTrue(System.nanoTime() < deadline, "torn down once it hung up: " + calls);
      Thread.sleep(10);
    }
    assertEquals(1L, calls.stream().filter(("DELETE " + lease)::equals).count(), "ended once");
    assertTrue(holds.closingLeases().isEmpty());
    assertEquals(0, registry.size(), "and its launch reaped");
  }

  @Test
  public void aGatesUnmetStateEndsTheHoldAtOnce() {
    ScriptedLeaseDaemon daemon = held(RUN);
    UUID lease = leaseOf.get(RUN);

    holds.onReleaseRequestStateChanged(REPO, REQUEST, "RELEASED");
    holds.onReleaseRequestStateChanged(REPO, REQUEST, "READY");
    holds.onReleaseRequestStateChanged("another-repo", REQUEST, "REJECTED");
    holds.onReleaseRequestStateChanged(REPO, "another-request", "REJECTED");
    assertTrue(holds.holds(lease), "a request that releases, or another one, ends nothing");

    holds.onReleaseRequestStateChanged(REPO, REQUEST, "REJECTED");

    assertReleased(lease, daemon, "token-1");
    // Idempotent: a second arrival ends nothing a second time.
    calls.clear();
    holds.onReleaseRequestStateChanged(REPO, REQUEST, "REJECTED");
    assertTrue(calls.isEmpty(), calls.toString());
  }

  @Test
  public void anOpenApprovalOnTheHeldFoldEndsTheHoldAndAnotherFoldsDoesNot() {
    ScriptedLeaseDaemon daemon = held(RUN);
    UUID lease = leaseOf.get(RUN);

    holds.onApprovalRequirementChanged(REPO, REQUEST, "e".repeat(40), "OPEN");
    holds.onApprovalRequirementChanged(REPO, REQUEST, MERGED, "SATISFIED");
    assertTrue(holds.holds(lease), "another fold's requirement, or a satisfied one, ends nothing");

    holds.onApprovalRequirementChanged(REPO, REQUEST, MERGED, "OPEN");

    assertReleased(lease, daemon, "token-1");
  }

  @Test
  public void aHeldLeaseSeenExitedEndsTheHold() {
    ScriptedLeaseDaemon daemon = held(RUN);
    UUID lease = leaseOf.get(RUN);

    // Its ownerRef is still the phase-1 run, which this process no longer drives.
    leases.observe(
        new SystemLeases.LeaseView(lease, RUN, "RUNNING", null, null, null, NOW.minusSeconds(300)));
    assertTrue(holds.holds(lease));

    leases.observe(
        new SystemLeases.LeaseView(lease, RUN, "EXITED", null, 0, "the daemon exited", null));

    assertReleased(lease, daemon, "token-1");
    assertTrue(steps.endedLeases().isEmpty(), "no run was told its lease ended: the run is over");
  }

  @Test
  public void aLostDaemonEndsTheHold() {
    ScriptedLeaseDaemon daemon = held(RUN);
    UUID lease = leaseOf.get(RUN);
    String daemonId = holdRows.rows.get(lease).daemonId();

    registry.reap(daemonId);
    holds.sweep();

    assertFalse(holds.holds(lease));
    assertTrue(calls.contains("DELETE " + lease), calls.toString());
    assertTrue(holdRows.rows.isEmpty());
    assertTrue(daemon.closed());
  }

  @Test
  public void theReconcileNeverEndsAHeldLeaseOlderThanTheOrphanWindow() {
    held(RUN);
    UUID lease = leaseOf.get(RUN);
    listed.add(
        new SystemLeases.LeaseView(
            lease, RUN, "RUNNING", null, null, null, NOW.minus(CiLeases.ORPHAN_AFTER).minusSeconds(600)));

    leases.reconcile();

    assertFalse(calls.contains("DELETE " + lease), "a held lease is named: " + calls);
    assertTrue(holds.holds(lease));

    // And a held lease qits-system no longer lists is a slot that is gone.
    listed.clear();
    leases.reconcile();

    assertFalse(holds.holds(lease));
    assertTrue(holdRows.rows.isEmpty());
  }

  /**
   * A held lease the listing lacks but a read of it answers is a listing older than the lease, not a
   * slot that is gone (qits-1827): the hold stays, and the lease's state is observed as ever.
   */
  @Test
  public void aHeldLeaseTheListingLacksButAReadAnswersIsKept() {
    held(RUN);
    UUID lease = leaseOf.get(RUN);
    readable.put(
        lease, new SystemLeases.LeaseView(lease, RUN, "RUNNING", null, null, null, NOW));

    leases.reconcile();

    assertTrue(holds.holds(lease), "the hold is kept");
    assertFalse(holdRows.rows.isEmpty());
    assertFalse(calls.contains("DELETE " + lease), calls.toString());

    // The read is what is observed: an ended lease releases the hold.
    readable.put(lease, new SystemLeases.LeaseView(lease, RUN, "ENDED", null, null, null, NOW));
    leases.reconcile();

    assertFalse(holds.holds(lease));
    assertTrue(holdRows.rows.isEmpty());
  }

  @Test
  public void aStartingProcessEndsEveryHoldItFinds() {
    UUID leftover = UUID.fromString("00000000-0000-4000-8000-000000000732");
    holdRows.rows.put(
        leftover,
        new CiSlotHolds.Hold(
            leftover, REPO, REQUEST, "qits-ci-service-rr-42", RUN, "ci-daemon-gone", null, null,
            null, MERGED, NOW.minusSeconds(30), NOW.plusSeconds(30)));

    holds.releaseLeftovers();

    assertTrue(holdRows.rows.isEmpty());
    assertTrue(calls.contains("DELETE " + leftover), calls.toString());
  }

  @Test
  public void aTakenHoldIsHandedOverWithoutATeardown() {
    ScriptedLeaseDaemon daemon = held(RUN);
    UUID lease = leaseOf.get(RUN);

    Optional<CiSlotHolds.Hold> taken = holds.take(REPO, REQUEST);

    assertEquals(lease, taken.orElseThrow().leaseId());
    assertTrue(taken.get().tokenSubject() != null, "what an adoption re-keys the launch with");
    assertFalse(holds.holds(lease));
    assertTrue(holdRows.rows.isEmpty());
    assertFalse(calls.contains("DELETE " + lease));
    assertFalse(sent(daemon).stream().anyMatch(Close.class::isInstance));
    assertTrue(holds.take(REPO, REQUEST).isEmpty(), "taken once");
    assertFalse(holds.release(lease, "late"), "and nothing is left to release");
  }

  // --- continuing in the held slot (qits-1789) ----------------------------------------------------

  @Test
  public void aReleaseRunContinuesOnTheHeldLeaseAndClosesItOnceAtItsEnd() throws Exception {
    ScriptedLeaseDaemon daemon = held(RUN);
    UUID lease = leaseOf.get(RUN);

    CiStepRunner.HeldSlot slot = steps.takeHeldSlot(REPO, REQUEST).orElseThrow();
    assertEquals(lease, slot.leaseId());
    assertEquals(RUN, slot.heldFromRunId());
    assertFalse(holds.holds(lease), "taken: no reason to release it can reach it any more");

    assertEquals("continued", continueOn(slot));

    eu.wohlben.qits.cidaemon.protocol.Continue next = sentContinue(daemon);
    assertEquals(RELEASE_RUN, next.runId());
    assertEquals(VERSION, next.branch(), "the version is the release run's ref");
    assertEquals(TAG_SHA, next.sha());
    // The frame's map comes back from the codec unordered: the keys, as a set.
    java.util.Set<String> expectedKeys = new java.util.HashSet<>(CiSlotSpecs.RUN_SCOPED_KEYS);
    expectedKeys.add("QITS_VERSION");
    assertEquals(expectedKeys, next.env().keySet(), "the run-scoped keys and the run's own extras");
    assertEquals(VERSION, next.env().get("QITS_VERSION"), "the release run's version, not the QA run's blank");
    assertEquals(RELEASE_RUN, next.env().get("QITS_CI_RUN_ID"));
    assertEquals(next.token(), next.env().get("QITS_TOKEN"), "the release run's own token");
    CiLeases.Launch launch = leases.launchOf(RELEASE_RUN).orElseThrow();
    assertEquals(lease, launch.leaseId(), "the same lease");
    assertEquals(next.env().get("QITS_TOKEN_SUBJECT"), launch.tokenSubject());
    assertEquals(List.of(RELEASE_RUN + " " + launch.daemonId()), recordedLaunches);
    assertFalse(
        idp.deletedTokens.contains("token-1"),
        "the phase-1 token outlives Continued: the shared builder may hold an authorizer made with it");
    assertFalse(idp.deletedTokens.contains("token-2"));

    // The daemon counts the release run's steps from 0 again, and so does the host.
    CiStepRunner.StepResult result = steps.run(step(RELEASE_RUN, 0), new Quiet());
    assertEquals(CiStepRunner.StepOutcome.OK, result.outcome());
    List<CiDaemonMessage> afterContinue =
        sent(daemon).subList(sent(daemon).indexOf(next), sent(daemon).size());
    assertEquals(
        List.of(0),
        afterContinue.stream()
            .filter(eu.wohlben.qits.cidaemon.protocol.RunStep.class::isInstance)
            .map(m -> ((eu.wohlben.qits.cidaemon.protocol.RunStep) m).stepIndex())
            .toList());

    steps.runClosed(RELEASE_RUN);
    awaitLeaseEnds();
    assertEquals(
        1, calls.stream().filter(("DELETE " + lease)::equals).count(), "one DELETE, after phase 2");
    assertTrue(idp.deletedTokens.contains("token-2"), "and the release run's token with it");
    assertTrue(idp.deletedTokens.contains("token-1"), "the phase-1 token goes with the lease");
    assertEquals(0, registry.size());
  }

  @Test
  public void theDaemonsRedialWithTheNewTokenIsAdmittedAfterContinue() throws Exception {
    ScriptedLeaseDaemon daemon = held(RUN);
    String oldSubject = phaseOneSubject;
    CiStepRunner.HeldSlot slot = steps.takeHeldSlot(REPO, REQUEST).orElseThrow();

    assertEquals("continued", continueOn(slot));

    String newSubject = leases.launchOf(RELEASE_RUN).orElseThrow().tokenSubject();
    assertEquals(CiDaemonRegistry.Admission.WRONG_RUN, daemon.redial(oldSubject),
        "the phase-1 token opens nothing once the daemon continued");
    assertEquals(CiDaemonRegistry.Admission.ADMITTED, daemon.redial(newSubject));
  }

  @Test
  public void aContinueFailedEndsTheHeldLeaseAndHandsTheRunBack() throws Exception {
    ScriptedLeaseDaemon daemon = held(RUN);
    daemon.answerContinue(
        next ->
            new eu.wohlben.qits.cidaemon.protocol.ContinueFailed(
                next.runId(),
                eu.wohlben.qits.cidaemon.protocol.ContinueFailed.Reason.FETCH_FAILED,
                "no such tag"));
    CiStepRunner.HeldSlot slot = steps.takeHeldSlot(REPO, REQUEST).orElseThrow();

    assertEquals("failed", continueOn(slot));

    assertAbandoned(slot, daemon);
  }

  @Test
  public void noAnswerWithinTheInitTimeoutEndsTheHeldLeaseAndHandsTheRunBack() throws Exception {
    steps.initTimeoutSeconds = 1;
    ScriptedLeaseDaemon daemon = held(RUN);
    daemon.answerContinue(null);
    CiStepRunner.HeldSlot slot = steps.takeHeldSlot(REPO, REQUEST).orElseThrow();

    assertEquals("failed", continueOn(slot));

    assertAbandoned(slot, daemon);
  }

  @Test
  public void aDaemonLostBetweenTheTakeAndTheContinueHandsTheRunBack() throws Exception {
    ScriptedLeaseDaemon daemon = held(RUN);
    CiStepRunner.HeldSlot slot = steps.takeHeldSlot(REPO, REQUEST).orElseThrow();
    registry.reap(holdRowsDaemon);

    assertEquals("failed", continueOn(slot));
    awaitLeaseEnds();

    assertTrue(calls.contains("DELETE " + slot.leaseId()), calls.toString());
    assertTrue(idp.deletedTokens.contains("token-1"));
    assertFalse(
        sent(daemon).stream().anyMatch(eu.wohlben.qits.cidaemon.protocol.Continue.class::isInstance));
  }

  @Test
  public void aReleaseRunWhoseRequestHoldsNothingTakesNothing() {
    leasedAndDialled(RUN, 3);

    assertTrue(steps.takeHeldSlot(REPO, REQUEST).isEmpty(), "not held: it queues as ever");
  }

  @Test
  public void aTakenSlotGivenBackEndsItsLease() {
    held(RUN);
    CiStepRunner.HeldSlot slot = steps.takeHeldSlot(REPO, REQUEST).orElseThrow();

    steps.giveBackHeldSlot(slot, "its release run was already triggered");

    assertTrue(calls.contains("DELETE " + slot.leaseId()), calls.toString());
    assertTrue(idp.deletedTokens.contains("token-1"));
  }

  /**
   * A run's lease end, and the token give-back after it, run on {@code ci-lease-requests}
   * (qits-2845): waited for before they are read.
   */
  private void awaitLeaseEnds() {
    assertTrue(leases.awaitRequests(Duration.ofSeconds(10)), "the lease requests ran");
  }

  private void assertAbandoned(CiStepRunner.HeldSlot slot, ScriptedLeaseDaemon daemon) {
    awaitLeaseEnds();
    assertTrue(calls.contains("DELETE " + slot.leaseId()), "the held lease is ended: " + calls);
    assertTrue(sent(daemon).stream().anyMatch(Close.class::isInstance), "Close after the Continue");
    assertTrue(daemon.closed());
    assertTrue(leases.launchOf(RELEASE_RUN).isEmpty(), "no launch left for the run to find");
    assertTrue(idp.deletedTokens.contains("token-1"), "the phase-1 token is revoked");
    assertTrue(idp.deletedTokens.contains("token-2"), "and the release run's new one");
  }

  /** Continues the release run on {@code slot}; "continued" or "failed", whichever it answers. */
  private String continueOn(CiStepRunner.HeldSlot slot) throws Exception {
    java.util.concurrent.CompletableFuture<String> outcome =
        new java.util.concurrent.CompletableFuture<>();
    steps.continueOnHeldSlot(
        new CiStepRunner.Continuation(
            RELEASE_RUN,
            CiRepoRef.of(REPO, "qits", "qits-ci-service"),
            VERSION,
            TAG_SHA,
            Map.of("QITS_VERSION", VERSION),
            slot),
        () -> outcome.complete("continued"),
        () -> outcome.complete("failed"));
    return outcome.get(20, java.util.concurrent.TimeUnit.SECONDS);
  }

  private static eu.wohlben.qits.cidaemon.protocol.Continue sentContinue(ScriptedLeaseDaemon daemon) {
    return sent(daemon).stream()
        .filter(eu.wohlben.qits.cidaemon.protocol.Continue.class::isInstance)
        .map(eu.wohlben.qits.cidaemon.protocol.Continue.class::cast)
        .findFirst()
        .orElseThrow();
  }

  private static CiStepRunner.StepSpec step(String runId, int index) {
    return new CiStepRunner.StepSpec(
        runId,
        index,
        CiRepoRef.of(REPO, "qits", "qits-ci-service"),
        VERSION,
        TAG_SHA,
        SlotFixtures.PINNED,
        "echo release",
        "/artifacts/daemons/qits-ci-daemon/2026.1",
        60,
        false,
        false,
        "",
        Map.of());
  }

  /** A step listener that records nothing. */
  private static final class Quiet implements CiStepRunner.StepListener {
    @Override
    public void onStarted() {}

    @Override
    public void onChunk(String text) {}

    @Override
    public void onFinished() {}
  }

  // --- helpers ----------------------------------------------------------------------------------

  /** A run leased, its daemon dialled announcing {@code capability}, and its worktree ready. */
  private ScriptedLeaseDaemon leasedAndDialled(String runId, int capability) {
    leases.requestNow(runId);
    CiLeases.Launch launch = leases.launchOf(runId).orElseThrow();
    ScriptedLeaseDaemon daemon =
        ScriptedLeaseDaemon.dial(registry, launch.daemonId(), launch.tokenSubject(), capability);
    daemons.add(daemon);
    return daemon;
  }

  /** {@link #leasedAndDialled} on capability 3, then held. */
  private ScriptedLeaseDaemon held(String runId) {
    ScriptedLeaseDaemon daemon = leasedAndDialled(runId, 3);
    CiLeases.Launch launch = leases.launchOf(runId).orElseThrow();
    phaseOneSubject = launch.tokenSubject();
    holdRowsDaemon = launch.daemonId();
    assertTrue(steps.holdSlot(candidate(runId)));
    calls.removeIf(call -> call.startsWith("DELETE"));
    return daemon;
  }

  private static CiStepRunner.SlotHold candidate(String runId) {
    return new CiStepRunner.SlotHold(
        runId, REPO, REQUEST, "qits-ci-service-rr-42", MERGED, null, "2026.1031.732000");
  }

  private void assertReleased(UUID lease, ScriptedLeaseDaemon daemon, String token) {
    assertFalse(holds.holds(lease), "the hold is gone");
    assertFalse(holdRows.rows.containsKey(lease), "and its row");
    assertTrue(calls.contains("DELETE " + lease), "the lease is ended: " + calls);
    assertTrue(sent(daemon).stream().anyMatch(Close.class::isInstance), "the daemon is told Close");
    assertTrue(daemon.closed(), "and its launch reaped");
    assertTrue(idp.deletedTokens.contains(token), "the phase-1 token is deleted");
  }

  private static List<CiDaemonMessage> sent(ScriptedLeaseDaemon daemon) {
    return daemon.received();
  }

  private static CiRun queuedRun(String id) {
    CiRun run = new CiRun();
    run.id = id;
    run.repoId = REPO;
    run.projectId = "qits";
    run.repoName = "qits-ci-service";
    run.branch = "release/" + REQUEST;
    run.commitSha = MERGED;
    run.status = CiRunStatus.QUEUED;
    run.triggerType = CiTriggerType.EVENT;
    run.triggerEventName = "ReleaseRequestChanged";
    run.createdAt = NOW;
    return run;
  }

  /** qits-system: one lease per run, ended on request, listed as the test says. */
  private final class RecordingSystem extends SystemLeases {
    @Override
    public LeaseView create(CreateLease request) {
      UUID id = UUID.nameUUIDFromBytes(request.ownerRef().getBytes());
      leaseOf.put(request.ownerRef(), id);
      return new LeaseView(id, request.ownerRef(), "QUEUED", null, null, null, NOW);
    }

    @Override
    public Optional<LeaseView> get(UUID leaseId) {
      return Optional.ofNullable(readable.get(leaseId));
    }

    @Override
    public List<LeaseView> list() {
      synchronized (listed) {
        return List.copyOf(listed);
      }
    }

    @Override
    public Optional<LeaseView> end(UUID leaseId) {
      calls.add("DELETE " + leaseId);
      return Optional.empty();
    }
  }

  /** The run table, answering for the two queued runs and leasing nothing else. */
  private final class StandInRuns extends CiRunService {
    @Override
    public Optional<Reservation> leaseCandidate(String runId) {
      CiRun row = rows.get(runId);
      return row == null ? Optional.empty() : Optional.of(new Reservation(row, request(row)));
    }

    @Override
    public boolean recordLease(
        String runId, UUID leaseId, String daemonId, String tokenSubject, String daemonVersion) {
      rows.get(runId).leaseId = leaseId;
      return true;
    }

    @Override
    public Optional<Reservation> claimLeased(String runId, UUID leaseId, UUID targetId) {
      return Optional.empty();
    }

    @Override
    public CiRun runRow(String runId) {
      return rows.get(runId);
    }

    @Override
    public boolean recordContinuedLaunch(
        String runId, UUID leaseId, String daemonId, String tokenSubject) {
      recordedLaunches.add(runId + " " + daemonId);
      return true;
    }

    @Override
    public List<CiRun> leasedRuns() {
      return List.of();
    }

    @Override
    public List<String> queuedWithoutLease() {
      return List.of();
    }

    private EventRun request(CiRun row) {
      return new EventRun(
          CiRepoRef.of(row.repoId, row.projectId, row.repoName),
          row.branch,
          row.commitSha,
          null,
          "0b5f3c1e-0000-4000-8000-" + row.id.substring(row.id.length() - 12),
          "ReleaseRequestChanged",
          NOW,
          "{\"releaseRequestId\":\"" + REQUEST + "\"}",
          "",
          null);
    }
  }

  /** The {@code ci_slot_hold} rows, in memory, unique per request as the index is. */
  private static final class InMemoryRows extends CiSlotHoldRows {
    final Map<UUID, CiSlotHolds.Hold> rows = new ConcurrentHashMap<>();

    @Override
    public void insert(CiSlotHolds.Hold hold) {
      boolean taken =
          rows.values().stream()
              .anyMatch(
                  h ->
                      h.repoId().equals(hold.repoId())
                          && h.releaseRequestId().equals(hold.releaseRequestId()));
      if (taken || rows.putIfAbsent(hold.leaseId(), hold) != null) {
        throw new IllegalStateException("ci_slot_hold_rr");
      }
    }

    @Override
    public Optional<CiSlotHolds.Hold> remove(UUID leaseId) {
      return Optional.ofNullable(rows.remove(leaseId));
    }

    @Override
    public Optional<CiSlotHolds.Hold> remove(String repoId, String releaseRequestId) {
      Optional<CiSlotHolds.Hold> found =
          rows.values().stream()
              .filter(h -> h.repoId().equals(repoId) && h.releaseRequestId().equals(releaseRequestId))
              .findFirst();
      found.ifPresent(h -> rows.remove(h.leaseId()));
      return found;
    }

    @Override
    public List<CiSlotHolds.Hold> removeAllExcept(Set<UUID> kept) {
      List<CiSlotHolds.Hold> left =
          rows.values().stream().filter(h -> !kept.contains(h.leaseId())).toList();
      left.forEach(h -> rows.remove(h.leaseId()));
      return left;
    }
  }
}
