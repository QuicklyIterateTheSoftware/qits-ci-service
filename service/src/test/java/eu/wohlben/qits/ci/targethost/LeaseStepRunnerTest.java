package eu.wohlben.qits.ci.targethost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.control.CiRepoRef;
import eu.wohlben.qits.ci.control.CiStepRunner;
import eu.wohlben.qits.ci.control.CiStepRunner.InheritedRun.FirstStepWait;
import eu.wohlben.qits.ci.daemonhost.CiDaemonRegistry;
import eu.wohlben.qits.ci.daemonhost.CiStepRelay;
import eu.wohlben.qits.ci.daemonhost.ScriptedLeaseDaemon;
import eu.wohlben.qits.ci.idp.IdpCommissioner;
import eu.wohlben.qits.ci.idp.RunCommissions;
import eu.wohlben.qits.cidaemon.protocol.Ack;
import eu.wohlben.qits.cidaemon.protocol.CiDaemonMessage;
import eu.wohlben.qits.cidaemon.protocol.Close;
import eu.wohlben.qits.cidaemon.protocol.ContinueFailed;
import eu.wohlben.qits.cidaemon.protocol.Continued;
import eu.wohlben.qits.cidaemon.protocol.InitProgress;
import eu.wohlben.qits.cidaemon.protocol.RunStep;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * <b>The run driver over one lease</b> (epic qits-1481, qits-1544): every step of a run is a {@code
 * RunStep} on the one connection of the lease's daemon, and the run's close is a {@code Close} and
 * the lease ended. Plain JUnit against a real {@link CiDaemonRegistry}, with a scripted daemon
 * ({@link ScriptedLeaseDaemon}) answering each step on its one connection, and the lease seam's own
 * bookkeeping ({@link CiLeases}) stood in for.
 */
class LeaseStepRunnerTest {

  private static final String RUN = "3c0d2f4e-7a5b-4c6d-8e9f-0a1b2c3d4e5f";

  private static final String SUBJECT = "tok-ci-run-" + RUN + "-1";

  private static final UUID LEASE = UUID.fromString("7d0c0f6e-2a1b-4c3d-9e8f-0a1b2c3d4e5f");

  private final CiDaemonRegistry registry = ScriptedLeaseDaemon.registry(Duration.ofSeconds(30));

  private final List<String> ended = Collections.synchronizedList(new ArrayList<>());

  /** The reason each ended lease was ended with, "none" for a bare end (qits-1809). */
  private final List<String> endReasons = Collections.synchronizedList(new ArrayList<>());

  /** The run's teardown, in order: "lease <id>" ended, "token <id>" given back (qits-2572). */
  private final List<String> teardown = Collections.synchronizedList(new ArrayList<>());

  private final StandInLeases leases = new StandInLeases();

  private final LeaseStepRunner runner = runner();

  private ScriptedLeaseDaemon daemon;

  /** {@link CiLeases}, holding exactly one launch and recording the lease it is asked to end. */
  private final class StandInLeases extends CiLeases {
    volatile Launch launch;

    @Override
    public Optional<Launch> launchOf(String runId) {
      return RUN.equals(runId) ? Optional.ofNullable(launch) : Optional.empty();
    }

    @Override
    public void end(String runId, String reason, Runnable then) {
      ended.add(runId);
      endReasons.add(reason == null ? "none" : reason);
      teardown.add("lease of " + runId);
      if (then != null) {
        then.run();
      }
    }

    /** The closed run's lease, ended by its id once its daemon is gone (qits-2572). */
    @Override
    void endClosed(String runId, UUID leaseId, String reason, Runnable then) {
      ended.add(runId);
      endReasons.add(reason == null ? "none" : reason);
      teardown.add("lease " + leaseId);
      if (then != null) {
        then.run();
      }
    }

    @Override
    void forgetLaunch(String runId) {
      launch = null;
    }

    @Override
    public boolean drives(String runId) {
      return false;
    }

    /** An inherited launch, held as the one launch (qits-1192). */
    @Override
    void adopt(String runId, UUID leaseId, String daemonId, String tokenSubject) {
      launch = new Launch(leaseId, daemonId, tokenSubject);
    }

    @Override
    void driveInherited(String runId, Runnable adopted) {
      Thread driver = new Thread(adopted, "ci-run-" + runId);
      driver.setDaemon(true);
      driver.start();
    }
  }

  /**
   * qits-idp's listing of the run's live tokens, naming the one its launch was recorded with; the
   * run's own token, which its close takes off it and gives back (qits-2572), recorded.
   */
  private final class ListedCommissions extends RunCommissions {
    @Override
    public Optional<Set<String>> liveSubjectsOf(String runId) {
      return Optional.of(Set.of(SUBJECT));
    }

    @Override
    public IdpCommissioner.CommissionedToken detach(String runId) {
      return new IdpCommissioner.CommissionedToken("token-" + runId, "qits_tok_x", SUBJECT);
    }

    @Override
    public void release(IdpCommissioner.CommissionedToken token) {
      if (token != null) {
        teardown.add("token " + token.tokenId());
      }
    }
  }

  private LeaseStepRunner runner() {
    LeaseStepRunner runner = new LeaseStepRunner();
    runner.daemons = registry;
    runner.relay = new CiStepRelay();
    runner.commissions = new ListedCommissions();
    runner.settings = SlotFixtures.shippedSettings();
    runner.leases = leases;
    runner.registerTimeoutSeconds = 5;
    runner.leaseStartTimeoutSeconds = 5;
    runner.initTimeoutSeconds = 5;
    runner.stepTimeoutGraceSeconds = 5;
    runner.builderWaitMaxSeconds = 3600;
    return runner;
  }

  @AfterEach
  void hangUp() {
    if (daemon != null) {
      daemon.close();
    }
  }

  private static CiStepRunner.StepSpec step(int index, String script) {
    return new CiStepRunner.StepSpec(
        RUN,
        index,
        CiRepoRef.of("5ca0e7e9-repo", "qits", "qits-ci-service"),
        "main",
        "c".repeat(40),
        SlotFixtures.PINNED,
        script,
        "/artifacts/daemons/qits-ci-daemon/2026.1",
        60,
        false,
        index == 2,
        "",
        Map.of());
  }

  /** Records what the seam reports about one step, and the launch it was recorded under. */
  private static final class Listened implements CiStepRunner.StepListener {
    final List<String> chunks = new ArrayList<>();
    String launchedAs;
    boolean started;
    boolean finished;

    @Override
    public void onStarted() {
      started = true;
    }

    @Override
    public void onChunk(String text) {
      chunks.add(text);
    }

    @Override
    public void onFinished() {
      finished = true;
    }

    @Override
    public void onLaunched(String daemonId, String tokenSubject) {
      launchedAs = daemonId + "/" + tokenSubject;
    }
  }

  @Test
  void theBackstopIsTheStepsTimeoutPlusTheBuilderWaitMaxPlusTheGrace() {
    // step(2, …) declares a 60s timeout; the fixture's grace is 5s and builderWaitMaxSeconds 3600s
    // (qits-1807): the host's backstop must cover a daemon legitimately paused at the target's
    // shared builder, not just the daemon's own shutdown.
    assertEquals(
        Duration.ofSeconds(60 + 3600 + 5), runner.backstopOf(step(2, "./step-2.sh")));
  }

  @Test
  void threeStepsRunOverOneDaemonConnectionAndTheCloseEndsTheLease() {
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);
    daemon = ScriptedLeaseDaemon.dial(registry, daemonId, SUBJECT);

    List<CiStepRunner.StepResult> results = new ArrayList<>();
    for (int index = 0; index < 3; index++) {
      Listened listened = new Listened();
      results.add(runner.run(step(index, "./step-" + index + ".sh"), listened));
      assertEquals(List.of("step " + index + " ran\n"), listened.chunks);
      assertTrue(listened.started && listened.finished);
      assertEquals(daemonId + "/" + SUBJECT, listened.launchedAs, "the run's one launch, every step");
    }

    for (CiStepRunner.StepResult result : results) {
      assertEquals(CiStepRunner.StepOutcome.OK, result.outcome());
      assertEquals(0, result.exitCode());
    }
    // ONE connection carried every step, in order, each naming its index and its own env.
    List<RunStep> sent =
        daemon.received().stream()
            .filter(RunStep.class::isInstance)
            .map(RunStep.class::cast)
            .toList();
    assertEquals(List.of(0, 1, 2), sent.stream().map(RunStep::stepIndex).toList());
    assertEquals(
        List.of("./step-0.sh", "./step-1.sh", "./step-2.sh"),
        sent.stream().map(RunStep::script).toList());
    for (RunStep each : sent) {
      assertEquals(
          Map.of(
              "QITS_CI_STEP_INDEX", String.valueOf(each.stepIndex()),
              "QITS_CI_BUILDER_WAIT_MAX_SECONDS", "3600"),
          each.env());
    }
    assertEquals(1, registry.size(), "one launch for the whole run, not one per step");

    runner.runClosed(RUN);

    List<CiDaemonMessage> all = daemon.received();
    assertInstanceOf(Close.class, all.getLast(), "the run's close is a Close to its daemon");
    assertTrue(daemon.closed(), "and its connection is let go");
    assertEquals(0, registry.size());
    assertEquals(List.of(RUN), ended, "and the lease is ended");
    assertEquals(List.of("none"), endReasons, "with no reason: its daemon dialled");
  }

  @Test
  void aLeaseThatFailedBeforeItsDaemonDialledIsTheFirstStepsLaunchFailedWithTheLeasesWords() {
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);

    runner.leaseEnded(RUN, "lease " + LEASE + " FAILED: image not allowed");
    CiStepRunner.StepResult result = runner.run(step(0, "./verify.sh"), new Listened());

    assertEquals(CiStepRunner.StepOutcome.LAUNCH_FAILED, result.outcome());
    assertEquals("lease " + LEASE + " FAILED: image not allowed", result.output());
  }

  @Test
  void aRunWithNoLeaseLaunchIsLaunchFailedRatherThanAWait() {
    CiStepRunner.StepResult result = runner.run(step(0, "./verify.sh"), new Listened());
    assertEquals(CiStepRunner.StepOutcome.LAUNCH_FAILED, result.outcome());
    assertEquals(LeaseStepRunner.NO_LEASE, result.output());
  }

  // --- the two clocks (qits-1544) -----------------------------------------------------------------
  //
  // Scaled down: the register clock is 1s here where it is 180s on the platform, so "granted for
  // longer than the register clock" stands for the five minutes a cold ci-slot pull takes.

  /** The first step of the run, on a driver thread of its own, as {@link CiLeases} drives it. */
  private CompletableFuture<CiStepRunner.StepResult> firstStep() {
    return CompletableFuture.supplyAsync(() -> runner.run(step(0, "./verify.sh"), new Listened()));
  }

  @Test
  void aLeaseGrantedForLongerThanTheRegisterClockThatThenRunsAndDialsContinuesTheRun()
      throws Exception {
    runner.registerTimeoutSeconds = 1;
    runner.leaseStartTimeoutSeconds = 30;
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);

    CompletableFuture<CiStepRunner.StepResult> result = firstStep();
    // GRANTED, the target pulling: well past the register clock, and the run is still waiting.
    Thread.sleep(2500);
    assertFalse(result.isDone(), "a granted lease's pull does not count against the register clock");
    assertTrue(ended.isEmpty(), "and the lease is kept, not ended and asked again");

    // RUNNING (the TargetLeaseChanged CiLeases consumes); the daemon dials inside the register clock.
    runner.leaseRunning(RUN);
    Thread.sleep(300);
    daemon = ScriptedLeaseDaemon.dial(registry, daemonId, SUBJECT);

    CiStepRunner.StepResult first = result.get(10, TimeUnit.SECONDS);
    assertEquals(CiStepRunner.StepOutcome.OK, first.outcome(), first.output());
    assertEquals(0, first.exitCode());
  }

  @Test
  void aDaemonThatDialsWhileTheLeaseStillReadsGrantedEndsTheStartWaitToo() throws Exception {
    runner.registerTimeoutSeconds = 1;
    runner.leaseStartTimeoutSeconds = 30;
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);

    CompletableFuture<CiStepRunner.StepResult> result = firstStep();
    Thread.sleep(1500);
    // qits-system has not said RUNNING yet; the dial proves the container runs.
    daemon = ScriptedLeaseDaemon.dial(registry, daemonId, SUBJECT);

    assertEquals(CiStepRunner.StepOutcome.OK, result.get(10, TimeUnit.SECONDS).outcome());
  }

  @Test
  void aLeaseStillGrantedPastTheLeaseStartClockIsLaunchFailedNotNeverStarted() throws Exception {
    runner.registerTimeoutSeconds = 30;
    runner.leaseStartTimeoutSeconds = 1;
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);

    long began = System.nanoTime();
    CiStepRunner.StepResult result = firstStep().get(10, TimeUnit.SECONDS);
    long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);

    assertEquals(CiStepRunner.StepOutcome.LAUNCH_FAILED, result.outcome());
    assertEquals(runner.leaseNeverStarted(), result.output());
    assertTrue(result.output().contains("qits.ci.lease-start-timeout-seconds"), result.output());
    assertTrue(tookMillis < 10_000, "the lease-start clock, not the register clock: " + tookMillis);
  }

  @Test
  void aRunningLeaseWhoseDaemonNeverDialsIsNeverStartedOnTheRegisterClock() throws Exception {
    runner.registerTimeoutSeconds = 1;
    runner.leaseStartTimeoutSeconds = 30;
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);

    CompletableFuture<CiStepRunner.StepResult> result = firstStep();
    Thread.sleep(1500);
    assertFalse(result.isDone(), "still granted: waiting");
    long began = System.nanoTime();
    runner.leaseRunning(RUN);

    CiStepRunner.StepResult first = result.get(10, TimeUnit.SECONDS);
    long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
    assertEquals(CiStepRunner.StepOutcome.NEVER_STARTED, first.outcome());
    assertTrue(first.output().contains("of its lease running"), first.output());
    assertTrue(tookMillis >= 900 && tookMillis < 5_000, "counted from RUNNING: " + tookMillis);

    // qits-1809: the run's close tells qits-system why, so the target can be held to account.
    runner.runClosed(RUN);
    assertEquals(List.of(RUN), ended);
    assertEquals(List.of(SystemLeases.NEVER_DIALLED_BACK), endReasons);
  }

  @Test
  void aLeaseThatFailedBeforeTheFirstStepWasEvenAskedForIsEndedWithNoReason() {
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);

    runner.leaseEnded(RUN, "lease " + LEASE + " FAILED: image not allowed");
    assertEquals(
        CiStepRunner.StepOutcome.LAUNCH_FAILED,
        runner.run(step(0, "./verify.sh"), new Listened()).outcome());
    runner.runClosed(RUN);

    // The lease had already ended before the driver ever called run() for the first step, so this
    // never reaches awaitReady and its daemon's dialling is never in question — qits.ci's own first
    // check (launch gone) answers LAUNCH_FAILED directly. No reason travels with it (qits-2382): this
    // is not the "ran and never dialled back" fact qits-system counts, and nothing here claims it is.
    assertEquals(List.of("none"), endReasons, "LAUNCH_FAILED is the lease's own failure");
  }

  @Test
  void aLeaseThatFailsWhileGrantedIsLaunchFailedWithItsDetailAtOnce() throws Exception {
    runner.leaseStartTimeoutSeconds = 30;
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);

    CompletableFuture<CiStepRunner.StepResult> result = firstStep();
    Thread.sleep(500);
    runner.leaseEnded(RUN, "lease " + LEASE + " FAILED: pull access denied");

    CiStepRunner.StepResult first = result.get(5, TimeUnit.SECONDS);
    assertEquals(CiStepRunner.StepOutcome.LAUNCH_FAILED, first.outcome());
    assertEquals("lease " + LEASE + " FAILED: pull access denied", first.output());

    // qits-2382: this lease never reported running (leaseRunning was never called), so this is the
    // GRANTED-to-FAILED transition qits-system's own bump counts without being told — but this code
    // cannot tell that apart from "ran and exited before registering" once the lease has been reaped
    // out from under awaitRegistered, so it is ended with the same reason. That is harmless: qits-
    // system's counting reads the lease's own FAILED/EXITED state, not this field, on a lease that
    // never ran.
    runner.runClosed(RUN);
    assertEquals(List.of(RUN), ended);
    assertEquals(List.of(SystemLeases.NEVER_DIALLED_BACK), endReasons);
  }

  @Test
  void aLeaseThatRanThenExitedBeforeItsDaemonRegisteredIsEndedWithNeverDialledBack()
      throws Exception {
    runner.registerTimeoutSeconds = 30;
    runner.leaseStartTimeoutSeconds = 30;
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);

    CompletableFuture<CiStepRunner.StepResult> result = firstStep();
    Thread.sleep(500);
    runner.leaseRunning(RUN);
    runner.leaseEnded(RUN, "lease " + LEASE + " EXITED: exit status 3");

    CiStepRunner.StepResult first = result.get(5, TimeUnit.SECONDS);
    assertEquals(CiStepRunner.StepOutcome.LAUNCH_FAILED, first.outcome());
    assertEquals("lease " + LEASE + " EXITED: exit status 3", first.output());

    // qits-2382: the lease ran and then ended by itself before its ci-daemon ever dialled back to
    // register — exit 3, the daemon could not reach the host — so qits-system is told
    // NEVER_DIALLED_BACK, the same reason a register timeout ends a lease with, rather than no
    // reason at all. qits-system counts this against the target's quarantine the same way.
    runner.runClosed(RUN);
    assertEquals(List.of(RUN), ended);
    assertEquals(List.of(SystemLeases.NEVER_DIALLED_BACK), endReasons);
  }

  // --- the close waits for the daemon to hang up (qits-2572) -------------------------------------
  //
  // The daemon flushes its last telemetry on the run's token, from inside the lease's container,
  // between the Close and its own socket close: the lease and the token go only after that.

  /** Polls {@code done} for up to five seconds. */
  private static void eventually(BooleanSupplier done, String what) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!done.getAsBoolean()) {
      assertTrue(System.nanoTime() < deadline, what);
      Thread.sleep(10);
    }
  }

  @Test
  void theLeaseAndTheTokenGoOnlyOnceTheDaemonHasHungUpAfterItsClose() throws Exception {
    ScriptedLeaseDaemon.closeGrace(registry, Duration.ofSeconds(30));
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);
    daemon = ScriptedLeaseDaemon.dial(registry, daemonId, SUBJECT);
    daemon.keepOpenOnClose();

    runner.runClosed(RUN);

    assertInstanceOf(Close.class, daemon.received().getLast(), "the daemon is told Close at once");
    assertTrue(leases.launchOf(RUN).isEmpty(), "and the run lets go of its launch at once");
    Thread.sleep(300);
    assertTrue(teardown.isEmpty(), "no lease ended and no token given back yet: " + teardown);
    assertEquals(1, registry.size(), "the launch waits for its daemon");

    daemon.hangUp();

    eventually(() -> teardown.size() == 2, "torn down once the daemon hung up: " + teardown);
    assertEquals(List.of("lease " + LEASE, "token token-" + RUN), teardown, "lease, then token");
    assertEquals(List.of("none"), endReasons);
    assertEquals(0, registry.size(), "and the launch is reaped");
  }

  @Test
  void aDaemonThatNeverHangsUpIsTornDownWhenTheCloseGracePasses() throws Exception {
    ScriptedLeaseDaemon.closeGrace(registry, Duration.ofMillis(500));
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);
    daemon = ScriptedLeaseDaemon.dial(registry, daemonId, SUBJECT);
    daemon.keepOpenOnClose();

    long began = System.nanoTime();
    runner.runClosed(RUN);
    assertTrue(teardown.isEmpty(), "not at once: " + teardown);

    eventually(() -> teardown.size() == 2, "torn down at the close grace: " + teardown);
    long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
    assertTrue(tookMillis >= 450, "at the grace, not before: " + tookMillis);
    assertEquals(List.of("lease " + LEASE, "token token-" + RUN), teardown);
    assertEquals(0, registry.size());
    assertTrue(daemon.closed(), "the host closes the socket the daemon kept open");
  }

  @Test
  void aLaunchWhoseDaemonNeverDialledIsTornDownAtOnce() {
    ScriptedLeaseDaemon.closeGrace(registry, Duration.ofSeconds(30));
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);

    runner.runClosed(RUN);

    assertEquals(List.of("lease " + LEASE, "token token-" + RUN), teardown, "before it returned");
    assertEquals(0, registry.size());
  }

  @Test
  void aLaunchWhoseDaemonIsAwayIsTornDownAtOnce() {
    ScriptedLeaseDaemon.closeGrace(registry, Duration.ofSeconds(30));
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);
    daemon = ScriptedLeaseDaemon.dial(registry, daemonId, SUBJECT);
    // Dropped and inside its reconnect grace: there is no socket to say Close on, nor to wait for.
    daemon.hangUp();

    runner.runClosed(RUN);

    assertEquals(List.of("lease " + LEASE, "token token-" + RUN), teardown, "before it returned");
    assertFalse(daemon.received().stream().anyMatch(Close.class::isInstance));
    assertEquals(0, registry.size());
  }

  // --- an inherited run (qits-1192, qits-1893) ----------------------------------------------------
  //
  // The previous process left the run RUNNING in its lease; this one registers the launch again and
  // waits for the daemon to re-dial. What the run is driven with once it is back is the adopted
  // callback, on a driver thread of its own, as CiRunService.executeInherited drives it.

  /** The launch id the previous process recorded on the run row. */
  private static final String INHERITED_DAEMON = "5b1f0c1e-6a43-4f3e-9d1a-0c8b2f7e1a11";

  /**
   * Inherits {@code run} and answers what {@code drive} made of it once its daemon was back — or a
   * failed future when it was not taken back.
   */
  private CompletableFuture<CiStepRunner.StepResult> inherit(
      CiStepRunner.InheritedRun run,
      java.util.function.Supplier<CiStepRunner.StepResult> drive) {
    CompletableFuture<CiStepRunner.StepResult> driven = new CompletableFuture<>();
    runner.inherit(
        run,
        () -> {
          try {
            driven.complete(drive.get());
          } catch (Throwable t) {
            driven.completeExceptionally(t);
          }
        },
        () -> driven.completeExceptionally(new AssertionError("the run was not taken back")));
    return driven;
  }

  /** Waits for the inherited launch to be registered again, so its daemon's dial is admitted. */
  private void awaitReattached() throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (registry.phaseOf(INHERITED_DAEMON) == null) {
      assertTrue(System.nanoTime() < deadline, "the inherited launch was never registered again");
      Thread.sleep(20);
    }
  }

  private static CiStepRunner.InheritedRun inheritedBeforeTheFirstStep() {
    return new CiStepRunner.InheritedRun(RUN, LEASE, INHERITED_DAEMON, SUBJECT, null, FirstStepWait.INITIALIZED);
  }

  private List<RunStep> runStepsSent() {
    return daemon.received().stream()
        .filter(RunStep.class::isInstance)
        .map(RunStep.class::cast)
        .toList();
  }

  @Test
  void anInheritedRunBeforeItsFirstStepWhoseDaemonNeverInitializesIsNeverInitializedOnTheInitClock()
      throws Exception {
    // qits-ci 650ee0a2: the successor's sweep took the run back before its first step, sent RunStep
    // 0 to a daemon that had just dialled for the first time, and waited out the 2h01m backstop.
    // The daemon announces capability 4 and reports nothing, so the clock is its stall window
    // (qits-2539); the flat budget is set as short for a daemon that would announce less.
    runner.initTimeoutSeconds = 1;
    runner.initStallSeconds = 1;
    CompletableFuture<CiStepRunner.StepResult> first =
        inherit(inheritedBeforeTheFirstStep(), () -> runner.run(step(0, "./verify.sh"), new Listened()));
    awaitReattached();
    long began = System.nanoTime();
    daemon = ScriptedLeaseDaemon.dialUninitialized(registry, INHERITED_DAEMON, SUBJECT);

    CiStepRunner.StepResult result = first.get(10, TimeUnit.SECONDS);
    long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);

    assertEquals(CiStepRunner.StepOutcome.NEVER_INITIALIZED, result.outcome(), result.output());
    assertTrue(tookMillis < 5_000, "the init clock, not the step's backstop: " + tookMillis);
    assertTrue(runStepsSent().isEmpty(), "no step goes to a daemon that has no worktree");
    assertTrue(
        daemon.received().stream().anyMatch(Ack.class::isInstance), "it was admitted and Acked");
  }

  @Test
  void anInheritedRunBeforeItsFirstStepSendsItOnlyOnceItsDaemonSaysInitialized() throws Exception {
    runner.initTimeoutSeconds = 30;
    CompletableFuture<CiStepRunner.StepResult> first =
        inherit(inheritedBeforeTheFirstStep(), () -> runner.run(step(0, "./verify.sh"), new Listened()));
    awaitReattached();
    daemon = ScriptedLeaseDaemon.dialUninitialized(registry, INHERITED_DAEMON, SUBJECT);

    // Back, and still making its worktree (or about to resend the Initialized nobody read).
    Thread.sleep(500);
    assertFalse(first.isDone(), "the first step waits for the worktree");
    assertTrue(runStepsSent().isEmpty(), "and nothing is sent before it");

    daemon.sayInitialized();
    CiStepRunner.StepResult result = first.get(10, TimeUnit.SECONDS);

    assertEquals(CiStepRunner.StepOutcome.OK, result.outcome(), result.output());
    assertEquals(0, result.exitCode());
    assertEquals(List.of(0), runStepsSent().stream().map(RunStep::stepIndex).toList());
    List<CiDaemonMessage> received = daemon.received();
    int ack = received.indexOf(received.stream().filter(Ack.class::isInstance).findFirst().orElseThrow());
    int runStep = received.indexOf(runStepsSent().getFirst());
    assertTrue(ack < runStep, "the Ack precedes the step: " + received);
  }

  @Test
  void anInheritedRunBetweenTwoStepsSendsTheNextAtOnce() throws Exception {
    // Between two steps the daemon has run one in its worktree and resends no Initialized: waiting
    // for one would fail a sound run on the init clock.
    runner.initTimeoutSeconds = 30;
    CompletableFuture<CiStepRunner.StepResult> next =
        inherit(
            new CiStepRunner.InheritedRun(RUN, LEASE, INHERITED_DAEMON, SUBJECT, null, FirstStepWait.NOTHING),
            () -> runner.run(step(1, "./step-1.sh"), new Listened()));
    awaitReattached();
    daemon = ScriptedLeaseDaemon.dialUninitialized(registry, INHERITED_DAEMON, SUBJECT);

    CiStepRunner.StepResult result = next.get(5, TimeUnit.SECONDS);
    assertEquals(CiStepRunner.StepOutcome.OK, result.outcome(), result.output());
    // Once or twice: a step sent between the dial and its Hello is sent again after the Ack
    // (CiDaemonRegistry#resume), and a daemon ignores a step index it already has.
    assertEquals(
        List.of(1), runStepsSent().stream().map(RunStep::stepIndex).distinct().toList());
  }

  // --- an inherited run continued in a held slot, before its first step (qits-2576) -------------
  //
  // The phase-2 run's row is written before its Continue goes out, so a restart can leave the daemon
  // mid-Continue — fetching, checking out, its step count still phase 1's — and a RunStep 0 sent
  // then is dropped as a repeat. The first step waits for the Continue's answer instead.

  private static CiStepRunner.InheritedRun continuedBeforeTheFirstStep() {
    return new CiStepRunner.InheritedRun(
        RUN, LEASE, INHERITED_DAEMON, SUBJECT, null, FirstStepWait.CONTINUED);
  }

  @Test
  void anInheritedContinuedRunSendsItsFirstStepOnlyOnceItsDaemonSaysContinued() throws Exception {
    runner.initTimeoutSeconds = 30;
    CompletableFuture<CiStepRunner.StepResult> first =
        inherit(
            continuedBeforeTheFirstStep(), () -> runner.run(step(0, "./release.sh"), new Listened()));
    awaitReattached();
    daemon = ScriptedLeaseDaemon.dialUninitialized(registry, INHERITED_DAEMON, SUBJECT);

    // Back, and still moving its worktree to the release's commit.
    Thread.sleep(500);
    assertFalse(first.isDone(), "the first step waits for the Continue's answer");
    assertTrue(runStepsSent().isEmpty(), "and nothing is sent before it");

    int sentBeforeContinued = daemon.received().size();
    daemon.say(new Continued(RUN));
    CiStepRunner.StepResult result = first.get(10, TimeUnit.SECONDS);

    assertEquals(CiStepRunner.StepOutcome.OK, result.outcome(), result.output());
    assertEquals(0, result.exitCode());
    assertEquals(List.of(0), runStepsSent().stream().map(RunStep::stepIndex).toList());
    assertTrue(
        daemon.received().indexOf(runStepsSent().getFirst()) >= sentBeforeContinued,
        "step 0 left only after Continued: " + daemon.received());
  }

  @Test
  void anInheritedContinuedRunWhoseContinueFailedFailsItsFirstStepWithTheDaemonsReason()
      throws Exception {
    runner.initTimeoutSeconds = 30;
    CompletableFuture<CiStepRunner.StepResult> first =
        inherit(
            continuedBeforeTheFirstStep(), () -> runner.run(step(0, "./release.sh"), new Listened()));
    awaitReattached();
    daemon = ScriptedLeaseDaemon.dialUninitialized(registry, INHERITED_DAEMON, SUBJECT);

    daemon.say(
        new ContinueFailed(
            RUN, ContinueFailed.Reason.CHECKOUT_FAILED, "error: pathspec 'v1' did not match"));
    CiStepRunner.StepResult result = first.get(10, TimeUnit.SECONDS);

    assertEquals(CiStepRunner.StepOutcome.INIT_FAILED, result.outcome(), result.output());
    assertEquals("CHECKOUT_FAILED: error: pathspec 'v1' did not match", result.output());
    assertTrue(runStepsSent().isEmpty(), "no step goes to a daemon whose Continue failed");
  }

  @Test
  void anInheritedContinuedRunWhoseDaemonNeverAnswersIsNeverInitializedOnTheInitClock()
      throws Exception {
    runner.initTimeoutSeconds = 1;
    runner.initStallSeconds = 1;
    CompletableFuture<CiStepRunner.StepResult> first =
        inherit(
            continuedBeforeTheFirstStep(), () -> runner.run(step(0, "./release.sh"), new Listened()));
    awaitReattached();
    long began = System.nanoTime();
    daemon = ScriptedLeaseDaemon.dialUninitialized(registry, INHERITED_DAEMON, SUBJECT);

    CiStepRunner.StepResult result = first.get(10, TimeUnit.SECONDS);
    long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);

    assertEquals(CiStepRunner.StepOutcome.NEVER_INITIALIZED, result.outcome(), result.output());
    assertTrue(
        result.output().startsWith(LeaseStepRunner.NEVER_INITIALIZED), result.output());
    assertTrue(tookMillis < 5_000, "the init clock, not the step's backstop: " + tookMillis);
    assertTrue(runStepsSent().isEmpty(), "no step goes to a daemon still continuing");
  }

  @Test
  void anInheritedRunWithAStepInFlightTakesItBackAndRunsTheNextWithoutWaiting() throws Exception {
    runner.initTimeoutSeconds = 30;
    CiStepRunner.InFlightStep inFlight =
        new CiStepRunner.InFlightStep(
            0, INHERITED_DAEMON, SUBJECT, Instant.parse("2026-11-05T10:00:00Z"), "./verify.sh", 60);
    CompletableFuture<CiStepRunner.StepResult> taken =
        inherit(
            new CiStepRunner.InheritedRun(RUN, LEASE, INHERITED_DAEMON, SUBJECT, inFlight, FirstStepWait.NOTHING),
            () -> {
              CiStepRunner.StepResult back = runner.reattach(step(0, "./verify.sh"), new Listened());
              assertEquals(CiStepRunner.StepOutcome.OK, back.outcome(), back.output());
              return runner.run(step(1, "./step-1.sh"), new Listened());
            });
    awaitReattached();
    daemon = ScriptedLeaseDaemon.dialUninitialized(registry, INHERITED_DAEMON, SUBJECT);

    CiStepRunner.StepResult result = taken.get(5, TimeUnit.SECONDS);
    assertEquals(CiStepRunner.StepOutcome.OK, result.outcome(), result.output());
    assertEquals(
        List.of(0, 1),
        runStepsSent().stream().map(RunStep::stepIndex).toList(),
        "the in-flight step resent after the Ack, then the next one");
  }

  // --- the worktree budget follows progress (qits-2539) -----------------------------------------

  @Test
  void aCapabilityFourDaemonThatStopsReportingProgressNamesWhereItStoodInTheStepOutput() {
    runner.initTimeoutSeconds = 1;
    runner.initStallSeconds = 1;
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);
    daemon = ScriptedLeaseDaemon.dialUninitialized(registry, daemonId, SUBJECT, 4);
    daemon.say(new InitProgress(InitProgress.Phase.MIRROR_FETCH, 37_958_042L));

    CiStepRunner.StepResult result = runner.run(step(0, "./verify.sh"), new Listened());

    assertEquals(CiStepRunner.StepOutcome.NEVER_INITIALIZED, result.outcome(), result.output());
    assertEquals(
        "the run's ci-daemon never finished making its worktree: fetching the mirror, 36.2 MiB"
            + " received, no progress for 1 s",
        result.output());
    assertTrue(runStepsSent().isEmpty(), "no step goes to a daemon that has no worktree");
  }

  @Test
  void aCapabilityFourDaemonThatKeepsMovingPastTheFlatBudgetIsWaitedForAndRunsItsStep()
      throws Exception {
    runner.initTimeoutSeconds = 1;
    runner.initStallSeconds = 1;
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);
    daemon = ScriptedLeaseDaemon.dialUninitialized(registry, daemonId, SUBJECT, 4);
    Thread feeder =
        new Thread(
            () -> {
              try {
                for (long bytes = 1; bytes <= 8; bytes++) {
                  daemon.say(new InitProgress(InitProgress.Phase.MIRROR_FETCH, bytes << 20));
                  Thread.sleep(300);
                }
                daemon.sayInitialized();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
    long began = System.nanoTime();
    feeder.start();

    CiStepRunner.StepResult result = runner.run(step(0, "./verify.sh"), new Listened());
    long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);
    feeder.join(10_000);

    assertEquals(CiStepRunner.StepOutcome.OK, result.outcome(), result.output());
    assertTrue(tookMillis > 2_000, "waited past the 1 s flat budget: " + tookMillis);
    assertEquals(List.of(0), runStepsSent().stream().map(RunStep::stepIndex).toList());
  }

  @Test
  void aCapabilityThreeDaemonKeepsTheFlatBudgetAndTheOldSentence() {
    runner.initTimeoutSeconds = 1;
    String daemonId = registry.registerLaunch(RUN, SUBJECT);
    leases.launch = new CiLeases.Launch(LEASE, daemonId, SUBJECT);
    daemon = ScriptedLeaseDaemon.dialUninitialized(registry, daemonId, SUBJECT, 3);
    long began = System.nanoTime();

    CiStepRunner.StepResult result = runner.run(step(0, "./verify.sh"), new Listened());
    long tookMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began);

    assertEquals(CiStepRunner.StepOutcome.NEVER_INITIALIZED, result.outcome(), result.output());
    assertEquals("the run's ci-daemon never finished making its worktree", result.output());
    assertTrue(tookMillis < 5_000, "the flat 1 s, not the 300 s stall window: " + tookMillis);
    assertEquals(
        List.of(new Ack(3)),
        daemon.received().stream().filter(Ack.class::isInstance).toList(),
        "the daemon in production now is answered in kind, so it never sends InitProgress");
  }

  @Test
  void theNeverInitializedSentenceNamesThePhaseTheBytesAndTheBoundThatEndedIt() {
    InitProgress fetching = new InitProgress(InitProgress.Phase.MIRROR_FETCH, 37_958_042L);
    assertEquals(
        "the run's ci-daemon never finished making its worktree: fetching the mirror, 36.2 MiB"
            + " received, no progress for 300 s",
        LeaseStepRunner.neverInitialized(
            new CiDaemonRegistry.Overrun(
                fetching, CiDaemonRegistry.Overrun.Kind.STALLED, Duration.ofSeconds(300))));
    assertEquals(
        "the run's ci-daemon never finished making its worktree: fetching the mirror, 512.0 MiB"
            + " received, still not done after 1800 s",
        LeaseStepRunner.neverInitialized(
            new CiDaemonRegistry.Overrun(
                new InitProgress(InitProgress.Phase.MIRROR_FETCH, 512L << 20),
                CiDaemonRegistry.Overrun.Kind.NOT_DONE,
                Duration.ofSeconds(1800))));
    assertEquals(
        "the run's ci-daemon never finished making its worktree: it reported no progress within"
            + " 300 s",
        LeaseStepRunner.neverInitialized(
            new CiDaemonRegistry.Overrun(
                null, CiDaemonRegistry.Overrun.Kind.STALLED, Duration.ofSeconds(300))));
    assertEquals(
        "the run's ci-daemon never finished making its worktree",
        LeaseStepRunner.neverInitialized(null),
        "the flat budget's outcome reads as it always did");

    assertEquals("waiting for the mirror's lock", LeaseStepRunner.phaseWords(InitProgress.Phase.LOCK_WAIT));
    assertEquals("cloning the mirror", LeaseStepRunner.phaseWords(InitProgress.Phase.MIRROR_CLONE));
    assertEquals("adding the worktree", LeaseStepRunner.phaseWords(InitProgress.Phase.WORKTREE));
    assertEquals("updating submodules", LeaseStepRunner.phaseWords(InitProgress.Phase.SUBMODULES));
    assertEquals("0 B", LeaseStepRunner.bytes(0));
    assertEquals("1023 B", LeaseStepRunner.bytes(1023));
    assertEquals("1.0 KiB", LeaseStepRunner.bytes(1024));
    assertEquals("4.7 GiB", LeaseStepRunner.bytes(5_000_000_000L));
  }

  @Test
  void theInitDeadlineIsComposedFromTheThreeKeys() {
    runner.initTimeoutSeconds = 120;
    runner.initStallSeconds = 300;
    runner.initMaxSeconds = 1800;
    assertEquals(
        new CiDaemonRegistry.InitDeadline(
            Duration.ofSeconds(120), Duration.ofSeconds(300), Duration.ofSeconds(1800)),
        runner.initDeadline());
  }
}
