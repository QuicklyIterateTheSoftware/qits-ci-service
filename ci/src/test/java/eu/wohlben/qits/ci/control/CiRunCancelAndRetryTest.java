package eu.wohlben.qits.ci.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiRunPhase;
import eu.wohlben.qits.ci.entity.CiRunStatus;
import eu.wohlben.qits.ci.error.BadRequestException;
import eu.wohlben.qits.ci.error.ConflictException;
import eu.wohlben.qits.ci.error.NotFoundException;
import eu.wohlben.qits.ci.error.UnavailableException;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The two machine-guarded things a release request can have done to its CI: <b>withdraw</b> it, and
 * <b>re-ask</b> it.
 *
 * <p>Both exist because {@code ci_run.release_request_id} does. The commit those runs build is a
 * fold nobody pushed — the tip of {@code release/<id>}, rewritten by the next re-fold — so neither
 * qits-projects nor an operator has a sha that stays true or a run id that survives. The request id
 * is the handle, and these are the two operations that hold it.
 *
 * <p>Three properties are the point of the file, and each one is a way the feature could be quietly
 * wrong:
 *
 * <ul>
 *   <li><b>a cancellation is scoped to one request in one repository</b> — a sibling request open
 *       against the same repository must keep building, or withdrawing one request takes down work
 *       nobody withdrew;
 *   <li><b>a cancelled run publishes no verdict at all</b> — the release gate on the other side
 *       reads {@code BuildFailed} as "this commit is not releasable", and a withdrawn question
 *       answered that way would hold a commit for a build somebody stopped on purpose;
 *   <li><b>a retry is a second run of the same work</b>, past the dedupe that exists to refuse
 *       exactly that shape, and carrying the same request id, the same sha and the same cause — so
 *       its verdict correlates as if the first run had gone the other way.
 * </ul>
 *
 * <p>Queued states are staged against a <b>genuinely occupied worker</b>, {@code CiQueuedRunTest}'s
 * arrangement: the run worker is single-threaded, so parking one run inside its first step is what
 * makes the next ones queue, at an instant the test controls rather than one it hopes to catch.
 */
@QuarkusTest
public class CiRunCancelAndRetryTest extends CiTestSupport {

  private static final String QA_PATH = ".config/qits/ci-event-release-request.yml";

  /** The reference QA file's shape: a build, then a publish. Both gate, because every step does. */
  private static final String QA_TRIGGER =
      """
      event: ReleaseRequestChanged
      checkout:
        branch: backingBranch
        sha: mergedSha
      steps:
        - image: alpine:3
          script: ./mvnw verify
        - image: alpine:3
          script: ./publish-userflows.sh
      """;

  private static final String MERGED = "b".repeat(40);

  @Inject CiRunService service;
  @Inject FakeRunAnnouncer announcer;

  /** Opened by the test, awaited on the worker inside the blocking run's first step. */
  private final CountDownLatch release = new CountDownLatch(1);

  @BeforeEach
  void forgetAnnouncements() {
    // The announcer is a @Mock rather than one of CiTestSupport's fakes, so it is this file's to
    // reset — and every assertion below is about what was or was not announced.
    announcer.reset();
  }

  @AfterEach
  void releaseTheWorker() throws Exception {
    release.countDown();
    suiteRunner.awaitIdle();
  }

  // --- withdrawing a release request -------------------------------------------------------------

  @Test
  public void cancellingOneRequestsRunsLeavesASiblingRequestAndAnotherRepositoryAlone()
      throws Exception {
    occupyTheWorker();
    String repo = "consumer-" + UUID.randomUUID();
    String sibling = "consumer-" + UUID.randomUUID();

    String withdrawn = accept(repo, "rr-a");
    // The sibling request's PUBLISH run rather than its QA run: a second request's gating build of
    // the same repository would supersede the first's (qits-552, CiReleaseBuildSupersedeTest), and
    // this case is about the door, not about that rule.
    String otherRequest = service.onEventTrigger(publishRun(repo, "rr-b"));
    String otherRepo = accept(sibling, "rr-a");

    List<String> stopped = service.cancelReleaseRequestRuns(repo, "rr-a", null);

    assertEquals(List.of(withdrawn), stopped, "only this repository's runs for this request");
    forgetLoadedEntities();
    CiRun cancelled = service.requireRun(withdrawn);
    assertEquals(CiRunStatus.CANCELLED, cancelled.status);
    assertEquals(CiRunService.RELEASE_REQUEST_CANCELLED, cancelled.cancellationReason);
    assertNull(cancelled.startedAt, "a run cancelled in the queue never started");

    // The two halves of the key, each proved to be load-bearing: one request folds many
    // repositories, and one repository carries many open requests.
    assertEquals(
        CiRunStatus.QUEUED,
        service.requireRun(otherRequest).status,
        "another request open against the same repository is not this cancellation's business");
    assertEquals(
        CiRunStatus.QUEUED,
        service.requireRun(otherRepo).status,
        "the same request in another repository is folded separately and builds separately");
  }

  @Test
  public void aCancelledQueuedRunNeverStartsAndAnnouncesNoVerdictEitherWay() throws Exception {
    occupyTheWorker();
    String repo = "consumer-" + UUID.randomUUID();
    String withdrawn = accept(repo, "rr-a");

    service.cancelReleaseRequestRuns(repo, "rr-a", null);
    release.countDown();
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    assertEquals(CiRunStatus.CANCELLED, service.requireRun(withdrawn).status);
    assertEquals(0, service.stepsFor(withdrawn).size(), "a run that never started has no steps");
    assertFalse(
        fakeRunner.executed().stream().anyMatch(spec -> spec.runId().equals(withdrawn)),
        "the worker's claim reads the status back and drops a run that is no longer QUEUED");

    // The property qits-projects' release gate depends on. Not "announced as green" and not
    // "announced as red" — announced as nothing, because a withdrawn question has no answer.
    assertTrue(
        announcer.announced().stream().noneMatch(a -> a.runId().equals(withdrawn)),
        "a cancelled run is not a passing build");
    assertTrue(
        announcer.failed().stream().noneMatch(f -> f.runId().equals(withdrawn)),
        "and it is not a failing one either — the gate must never read it as a verdict");
  }

  @Test
  public void cancellingARequestWithNothingInFlightIsAnEmptyAnswerRatherThanAFailure()
      throws Exception {
    String repo = "consumer-" + UUID.randomUUID();
    String finished = accept(repo, "rr-a");
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    assertEquals(CiRunStatus.SUCCESS, service.requireRun(finished).status);

    // The caller asked for a state — this request's work is not running — and that state holds. So
    // repeating the call is safe, which is what makes it usable from a retried outbound hop.
    assertEquals(List.of(), service.cancelReleaseRequestRuns(repo, "rr-a", null));
    assertEquals(List.of(), service.cancelReleaseRequestRuns(repo, "never-existed", null));
    assertEquals(CiRunStatus.SUCCESS, service.requireRun(finished).status, "and it changed nothing");
  }

  @Test
  public void releasedCancelsTheRequestsQaRunsAndLeavesItsOwnPublishRunStanding()
      throws Exception {
    // THE ORDER IN qits-1264: the tag push lands first, so the request's publish run is already
    // queued when RELEASED arrives and asks for the QA runs to stop. Both carry the request id, so
    // the pair alone reached the publish run too and cancelled the release it was announcing.
    occupyTheWorker();
    String repo = "consumer-" + UUID.randomUUID();
    String publish = service.onEventTrigger(publishRun(repo, "rr-a"));
    String qa = accept(repo, "rr-a");

    List<String> stopped =
        service.cancelReleaseRequestRuns(repo, "rr-a", CiRunPhase.RELEASE_REQUEST);

    assertEquals(List.of(qa), stopped, "only the named phase's run");
    forgetLoadedEntities();
    CiRun cancelled = service.requireRun(qa);
    assertEquals(CiRunStatus.CANCELLED, cancelled.status);
    assertEquals(CiRunService.RELEASE_REQUEST_CANCELLED, cancelled.cancellationReason);
    CiRun untouched = service.requireRun(publish);
    assertEquals(CiRunPhase.RELEASE, untouched.phase);
    assertEquals(CiRunStatus.QUEUED, untouched.status, "the release's own publish run goes on");
    assertNull(untouched.cancellationReason);
  }

  @Test
  public void withNoPhaseEveryPhaseOfTheRequestIsCancelled() throws Exception {
    // A withdrawal or a supersession: the whole release is no longer wanted, and a sender that
    // predates the field names no phase. Both phases stop, exactly as before qits-1264.
    occupyTheWorker();
    String repo = "consumer-" + UUID.randomUUID();
    String publish = service.onEventTrigger(publishRun(repo, "rr-a"));
    String qa = accept(repo, "rr-a");

    List<String> stopped = service.cancelReleaseRequestRuns(repo, "rr-a", null);

    assertEquals(List.of(publish, qa), stopped, "oldest first, both phases");
    forgetLoadedEntities();
    assertEquals(CiRunStatus.CANCELLED, service.requireRun(publish).status);
    assertEquals(CiRunStatus.CANCELLED, service.requireRun(qa).status);
  }

  // --- a cancellation can say why (qits-899) ------------------------------------------------------

  @Test
  public void aCancellationWithNoReasonRecordsReleaseRequestCancelled() throws Exception {
    occupyTheWorker();
    String repo = "consumer-" + UUID.randomUUID();
    String withdrawn = accept(repo, "rr-a");

    List<String> stopped = service.cancelReleaseRequestRuns(repo, "rr-a", null, null);

    assertEquals(List.of(withdrawn), stopped);
    forgetLoadedEntities();
    assertEquals(
        CiRunService.RELEASE_REQUEST_CANCELLED,
        service.requireRun(withdrawn).cancellationReason,
        "an old caller naming no reason keeps today's behaviour");
  }

  @Test
  public void aCancellationHeldByPreRunGateRecordsThatReasonAndAnnouncesNoVerdict()
      throws Exception {
    occupyTheWorker();
    String repo = "consumer-" + UUID.randomUUID();
    String withdrawn = accept(repo, "rr-a");

    List<String> stopped =
        service.cancelReleaseRequestRuns(repo, "rr-a", null, CiRunService.HELD_BY_PRE_RUN_GATE);

    assertEquals(List.of(withdrawn), stopped);
    forgetLoadedEntities();
    assertEquals(
        CiRunService.HELD_BY_PRE_RUN_GATE, service.requireRun(withdrawn).cancellationReason);
    release.countDown();
    suiteRunner.awaitIdle();

    // Same contract as every other cancellation reason: no verdict either way.
    assertTrue(
        announcer.announced().stream().noneMatch(a -> a.runId().equals(withdrawn)),
        "held by a pre-run gate is not a passing build");
    assertTrue(
        announcer.failed().stream().noneMatch(f -> f.runId().equals(withdrawn)),
        "and not a failing one either — a gate deciding is not a verdict");
  }

  @Test
  public void aCancellationWithAnUnknownReasonIsRefusedAndCancelsNothing() throws Exception {
    occupyTheWorker();
    String repo = "consumer-" + UUID.randomUUID();
    String queued = accept(repo, "rr-a");

    assertThrows(
        BadRequestException.class,
        () -> service.cancelReleaseRequestRuns(repo, "rr-a", null, "SOMETHING_ELSE"));

    forgetLoadedEntities();
    assertEquals(
        CiRunStatus.QUEUED,
        service.requireRun(queued).status,
        "an unknown reason is refused before any run is touched");
    assertNull(service.requireRun(queued).cancellationReason);
  }

  // --- re-asking the same question ---------------------------------------------------------------

  @Test
  public void aRetryIsANewRunOfTheSameWorkThatTheDedupeWouldHaveRefused() throws Exception {
    String repo = "consumer-" + UUID.randomUUID();
    fakeRunner.script(0, new CiStepRunner.StepResult(1, false, CiStepRunner.StepOutcome.OK, "flake"));
    String eventId = UUID.randomUUID().toString();
    String original = accept(repo, "rr-a", eventId);
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    assertEquals(CiRunStatus.FAILED, service.requireRun(original).status);

    // The same event, offered again, is the replay the constraint refuses — which is exactly why a
    // retry cannot simply re-accept it, and why this assertion belongs beside the retry. The answer
    // is the run that exists (qits-1183), and no second one is recorded.
    assertEquals(
        original,
        service.onEventTrigger(eventRun(repo, "rr-a", eventId)),
        "the dedupe still refuses a second run for one event, and names the first");
    assertEquals(1, service.runsFor(repo).size());

    fakeRunner.reset();
    CiRun retry = service.retry(original);
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    assertNotEquals(original, retry.id, "a retry is a new run, never a rewritten row");
    assertEquals(2, service.runsFor(repo).size());
    CiRun refired = service.requireRun(retry.id);
    assertEquals(original, refired.retryOfRunId, "and it says which run it re-fires");

    // Same work, so the verdict correlates exactly as the first one's would have.
    assertEquals(MERGED, refired.commitSha, "the retry builds the sha the original built");
    assertEquals("release/rr-a", refired.branch);
    assertEquals("rr-a", refired.releaseRequestId);
    assertEquals(QA_PATH, refired.configPath);

    // The bypass: a synthetic, unmistakably local trigger identity, unique by construction.
    assertTrue(
        refired.triggerEventId.startsWith(CiRunService.RETRY_TRIGGER_PREFIX),
        "a retry names no event qits-events minted: " + refired.triggerEventId);
    assertNotEquals(eventId, refired.triggerEventId);

    assertEquals(CiRunStatus.SUCCESS, refired.status, "and it really ran, on a runner that is green");
  }

  @Test
  public void aRetriedRunsVerdictHangsOffTheEventThatStartedTheWholeThing() throws Exception {
    // The causation edge is the reason the synthetic trigger id is not simply announced: a retry's
    // BuildSuccessful must name the domain event the original run was fired by, or a re-fired
    // release request becomes an unexplained root in the event log.
    String repo = "consumer-" + UUID.randomUUID();
    String eventId = UUID.randomUUID().toString();
    String original = accept(repo, "rr-a", eventId);
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    CiRun retry = service.retry(original);
    suiteRunner.awaitIdle();

    FakeRunAnnouncer.Announced announced =
        announcer.announced().stream()
            .filter(a -> a.runId().equals(retry.id))
            .findFirst()
            .orElseThrow();
    assertEquals(eventId, announced.triggerEventId(), "the cause is inherited, not re-minted");
    assertEquals(MERGED, announced.commitSha());
  }

  @Test
  public void aRetrysGreenVerdictSaysWhichRunItSupersedesAndAnOrdinaryRunSaysNothing()
      throws Exception {
    // The lineage the causation edge above cannot carry. A retry inherits the original's cause, so
    // the parent says nothing about which RUN was re-asked — and qits-projects records one verdict
    // per runId over a fold and reads any-red-wins, so without this the re-fire's green lands beside
    // the original's red and the release request stays refused forever.
    String repo = "consumer-" + UUID.randomUUID();
    String original = accept(repo, "rr-a");
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    CiRun retry = service.retry(original);
    suiteRunner.awaitIdle();

    assertEquals(
        original,
        announcedFor(retry.id).retryOfRunId(),
        "the retry's green names the run whose verdict it supersedes");
    assertNull(
        announcedFor(original).retryOfRunId(),
        "and an ordinary run supersedes nothing, so it carries nothing");
  }

  @Test
  public void aRetryThatGoesRedCarriesTheLineageToo() throws Exception {
    // The failure twin, and the case that bites: a red run is what somebody retries, so a retry that
    // comes back red still has to say whose verdict it replaces — or the two reds stack and the
    // second one is indistinguishable from a second repository failing.
    String repo = "consumer-" + UUID.randomUUID();
    fakeRunner.script(0, new CiStepRunner.StepResult(1, false, CiStepRunner.StepOutcome.OK, "boom"));
    String original = accept(repo, "rr-a");
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    assertEquals(CiRunStatus.FAILED, service.requireRun(original).status);

    CiRun retry = service.retry(original);
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    assertEquals(CiRunStatus.FAILED, service.requireRun(retry.id).status, "red again, on purpose");

    assertEquals(original, failureFor(retry.id).retryOfRunId());
    assertNull(failureFor(original).retryOfRunId());
  }

  @Test
  public void aRetryOfAFailedRunIsAnOrdinaryRunAndItsVerdictIsItsOwnOutcome() throws Exception {
    // This case used to be about re-deriving `gating` from the trigger file instead of copying the
    // source run's column, because that column held what the FINISHED run's verdict had been worth.
    // Both went with the concept (ticket 9441bc6e), and what is left is the fact the re-derivation
    // was protecting: a retry of a red run that goes green announces a plain BuildSuccessful.
    String repo = "consumer-" + UUID.randomUUID();
    fakeRunner.script(1, new CiStepRunner.StepResult(1, false, CiStepRunner.StepOutcome.OK, "boom"));
    String original = accept(repo, "rr-a");
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    assertEquals(CiRunStatus.FAILED, service.requireRun(original).status);

    fakeRunner.reset();
    CiRun retry = service.retry(original);
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    assertEquals(CiRunStatus.SUCCESS, service.requireRun(retry.id).status);
    assertTrue(
        announcer.announced().stream().anyMatch(a -> a.runId().equals(retry.id)),
        "a green retry is a green verdict, and there is nothing left to qualify it with");
  }

  @Test
  public void aRetryOfAHandWrittenPipelineReplaysItsStoredBytesAndReadsNothing() throws Exception {
    // The other side of the re-composition rule. A repository that commits its own
    // `ci-event-*.yml` has no platform half in its document — every byte of it is the repository's
    // word about its own pipeline — so the snapshot is replayed exactly, and no git-host read is
    // made to find that out.
    String repo = "consumer-" + UUID.randomUUID();
    String original = accept(repo, "rr-a");
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    fakeConfig.reset();

    CiRun retry = service.retry(original);
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    assertEquals(QA_TRIGGER, service.requireRun(retry.id).triggerConfig, "the file, verbatim");
    assertEquals(List.of(), fakeConfig.fileReads(), "and nothing was read to compose it");
  }

  @Test
  public void aRunThatHasNotFinishedIsNotRetryableAndAnUnknownOneIsNotFound() throws Exception {
    occupyTheWorker();
    String repo = "consumer-" + UUID.randomUUID();
    String queued = accept(repo, "rr-a");

    // The question is still being answered; two runs racing for one verdict is not what was asked.
    assertThrows(ConflictException.class, () -> service.retry(queued));
    assertThrows(NotFoundException.class, () -> service.retry("no-such-run"));
    assertEquals(1, service.runsFor(repo).size(), "a refused retry records nothing");
  }

  @Test
  public void aCancelledRunIsRetryableAndARetryIsItselfRetryable() throws Exception {
    // Everything terminal is fair game: a re-fire is precisely what a cancellation invites, and the
    // synthetic identity is unique per retry rather than per source run, so retrying twice is two
    // runs rather than a constraint violation.
    occupyTheWorker();
    String repo = "consumer-" + UUID.randomUUID();
    String original = accept(repo, "rr-a");
    service.cancelReleaseRequestRuns(repo, "rr-a", null);
    release.countDown();
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    CiRun first = service.retry(original);
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    CiRun second = service.retry(first.id);
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    assertEquals(3, service.runsFor(repo).size());
    assertEquals(first.id, service.requireRun(second.id).retryOfRunId, "a chain, not a star");
    assertEquals("rr-a", service.requireRun(second.id).releaseRequestId);
  }

  // --- one standing retry per run (qits-2164) --------------------------------------------------

  @Test
  public void aRunWithAQueuedOrGreenRetryRefusesASecondOneNamingTheFirst() throws Exception {
    // Run c83fea5b, a red publish, was retried twice 13 s apart: the first went green, the second
    // built the same version again and the store refused it. Its first retry is the answer to the
    // second press, whether it is still queued or already green.
    String repo = "consumer-" + UUID.randomUUID();
    fakeRunner.script(1, new CiStepRunner.StepResult(1, false, CiStepRunner.StepOutcome.OK, "boom"));
    String original = accept(repo, "rr-a");
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    assertEquals(CiRunStatus.FAILED, service.requireRun(original).status);

    fakeRunner.reset();
    occupyTheWorker();
    CiRun first = service.retry(original);

    ConflictException whileQueued =
        assertThrows(ConflictException.class, () -> service.retry(original));
    assertTrue(whileQueued.getMessage().contains(first.id), whileQueued.getMessage());
    assertTrue(whileQueued.getMessage().contains("QUEUED"), whileQueued.getMessage());

    release.countDown();
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    assertEquals(CiRunStatus.SUCCESS, service.requireRun(first.id).status);

    ConflictException onceGreen =
        assertThrows(ConflictException.class, () -> service.retry(original));
    assertTrue(onceGreen.getMessage().contains(first.id), onceGreen.getMessage());
    assertTrue(onceGreen.getMessage().contains("SUCCESS"), onceGreen.getMessage());
    assertEquals(2, service.runsFor(repo).size(), "a refused retry records nothing");
  }

  @Test
  public void aRetryThatWentRedLeavesItsSourceRetryableAgain() throws Exception {
    // A red retry answered nothing the source had not already answered, so the question is open:
    // the source may be re-fired again, a star of red retries with at most one standing among them,
    // and the red retry itself stays retryable as before — the chain is the same work either way.
    String repo = "consumer-" + UUID.randomUUID();
    fakeRunner.script(1, new CiStepRunner.StepResult(1, false, CiStepRunner.StepOutcome.OK, "boom"));
    String original = accept(repo, "rr-a");
    suiteRunner.awaitIdle();
    CiRun first = service.retry(original);
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    assertEquals(CiRunStatus.FAILED, service.requireRun(first.id).status);

    fakeRunner.reset();
    CiRun second = service.retry(original);
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    assertEquals(original, service.requireRun(second.id).retryOfRunId);
    assertEquals(CiRunStatus.SUCCESS, service.requireRun(second.id).status);
    assertEquals(3, service.runsFor(repo).size());
  }

  @Test
  public void twoConcurrentRetriesOfOneRunCreateOneRun() throws Exception {
    // Both presses must get past the unlocked pre-check before either inserts, which is the race
    // the row lock exists for. Holding the source row from here makes that certain rather than
    // likely: each retry passes its pre-check and then parks on the lock, and only once both are
    // parked is the row let go.
    String repo = "consumer-" + UUID.randomUUID();
    fakeRunner.script(1, new CiStepRunner.StepResult(1, false, CiStepRunner.StepOutcome.OK, "boom"));
    String original = accept(repo, "rr-a");
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    fakeRunner.reset();
    occupyTheWorker();

    List<Object> outcomes = raceTwoPressesOnTheRowOf(original, () -> service.retry(original).id);

    assertOneAcceptedAndOneRefusedNamingIt(outcomes);
    assertEquals(2, service.runsFor(repo).size(), "two presses, one retry");
  }

  @Test
  public void twoConcurrentRerunsOfOnePhaseCreateOneRun() throws Exception {
    // The rerun door's newest-run check is the same read-then-insert, and serialises on the same
    // row: the phase's newest run, which is the source of the retry it asks for.
    String repo = "consumer-" + UUID.randomUUID();
    fakeRunner.script(1, new CiStepRunner.StepResult(1, false, CiStepRunner.StepOutcome.OK, "boom"));
    String original = accept(repo, "rr-a");
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    CiRunPhase phase = service.requireRun(original).phase;
    fakeRunner.reset();
    occupyTheWorker();

    List<Object> outcomes =
        raceTwoPressesOnTheRowOf(
            original, () -> service.retryReleaseRequestPhase(repo, "rr-a", phase).id);

    assertOneAcceptedAndOneRefusedNamingIt(outcomes);
    assertEquals(2, service.runsFor(repo).size(), "two presses, one rerun");
  }

  /**
   * Runs {@code press} on two threads while this test holds {@code runId}'s row lock, lets go once
   * both are waiting on it, and answers each press's run id or the exception it threw.
   */
  private List<Object> raceTwoPressesOnTheRowOf(String runId, Callable<String> press)
      throws Exception {
    CountDownLatch locked = new CountDownLatch(1);
    CountDownLatch letGo = new CountDownLatch(1);
    // Threads of its own: the common pool can be one thread wide on a small host, and the holder
    // parks in it.
    ExecutorService threads = Executors.newFixedThreadPool(3);
    CompletableFuture<Void> holder =
        CompletableFuture.runAsync(
            () ->
                QuarkusTransaction.requiringNew()
                    .run(
                        () -> {
                          runs.findByIdLocked(runId);
                          locked.countDown();
                          try {
                            letGo.await(30, TimeUnit.SECONDS);
                          } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                          }
                        }),
            threads);
    try {
      assertTrue(locked.await(20, TimeUnit.SECONDS), "the test took the row lock");
      List<CompletableFuture<Object>> presses = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        presses.add(
            CompletableFuture.supplyAsync(
                () -> {
                  try {
                    return press.call();
                  } catch (Exception e) {
                    return e;
                  }
                },
                threads));
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (waitingOnALock() < 2) {
        assertTrue(System.nanoTime() < deadline, "both presses reached the row lock");
        assertTrue(presses.stream().noneMatch(CompletableFuture::isDone), "a press got past the lock");
        Thread.sleep(20);
      }
      letGo.countDown();
      holder.get(20, TimeUnit.SECONDS);
      List<Object> outcomes = new ArrayList<>();
      for (CompletableFuture<Object> each : presses) {
        outcomes.add(each.get(20, TimeUnit.SECONDS));
      }
      forgetLoadedEntities();
      return outcomes;
    } finally {
      letGo.countDown();
      threads.shutdown();
    }
  }

  private static long waitingOnALock() {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                ((Number)
                        CiRun.getEntityManager()
                            .createNativeQuery(
                                "select count(*) from pg_stat_activity where wait_event_type ="
                                    + " 'Lock' and datname = current_database()")
                            .getSingleResult())
                    .longValue());
  }

  private static void assertOneAcceptedAndOneRefusedNamingIt(List<Object> outcomes) {
    List<String> accepted =
        outcomes.stream().filter(String.class::isInstance).map(String.class::cast).toList();
    List<ConflictException> refused =
        outcomes.stream()
            .filter(ConflictException.class::isInstance)
            .map(ConflictException.class::cast)
            .toList();
    assertEquals(1, accepted.size(), "exactly one press is accepted: " + outcomes);
    assertEquals(1, refused.size(), "and the other is a 409: " + outcomes);
    assertTrue(
        refused.get(0).getMessage().contains(accepted.get(0)),
        "naming the run the first press made: " + refused.get(0).getMessage());
  }

  @Test
  public void aRetryWhoseStepImageCannotBePinnedIsRefusedAndRecordsNoRun() throws Exception {
    // The registry answered when the source run was accepted, so the original really ran — then the
    // tag's digest becomes unresolvable before the retry re-pins it (CiStepImagePinTest's own
    // registryReference arrangement: the ci-slot tag as spelled, no registry host). A retry re-pins
    // rather than copying, exactly so a broken registry is caught again.
    String repo = "consumer-" + UUID.randomUUID();
    // The one image a run pins is the ci-slot image (epic qits-1481), whatever its step declares.
    String reference = CiSlot.IMAGE_TAG;
    fakeImagePins.pins(reference, "sha256:" + "1".repeat(64));
    String original =
        service.onEventTrigger(
            eventRun(
                repo,
                "main",
                "a".repeat(40),
                """
                steps:
                  - image: qits/build-images/ci-base:latest
                    script: "true"
                """));
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    assertEquals(CiRunStatus.SUCCESS, service.requireRun(original).status);

    fakeImagePins.unresolvable(reference);

    UnavailableException thrown =
        assertThrows(UnavailableException.class, () -> service.retry(original));
    assertTrue(
        thrown.getMessage().contains(reference),
        "the caller needs to know which image, not merely that one did not resolve: "
            + thrown.getMessage());

    assertEquals(
        1,
        service.runsFor(repo).size(),
        "the pin is asked before any row of the retry exists, so a refusal writes nothing");
  }

  // --- a release-request automation's run is regenerated, not retried (qits-1816) ---------------

  @Test
  public void aPersonsRetryOfAnAutomationRunIsRefusedWithTheRegenerateCommandAndWritesNothing()
      throws Exception {
    // qits-maintenance follows only its own run ids and qits-ci's automatic retries of them, so a
    // person's re-fire never counted: it pushed a stray commit and left the request REJECTED.
    String repo = "target-" + UUID.randomUUID();
    String automation = service.onEventTrigger(automationRun(repo));
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    assertEquals(CiRunStatus.SUCCESS, service.requireRun(automation).status);

    ConflictException refused =
        assertThrows(ConflictException.class, () -> service.retry(automation));
    assertTrue(
        refused.getMessage().contains("qits release-request regenerate --kind dependency-bump"),
        "the refusal names the command that does what was meant: " + refused.getMessage());
    assertTrue(refused.getMessage().contains(automation), refused.getMessage());
    assertEquals(1, service.runsFor(repo).size(), "a refused retry records nothing");
  }

  @Test
  public void anAutomationRunsKindFallsBackToItsPayloadThenToAPlaceholder() {
    CiRun run = new CiRun();
    run.configPath = "ci/src/main/resources/platform-pipelines/automations/cli-tapes.yml";
    assertEquals("cli-tapes", CiRunService.automationKindOf(run));
    run.configPath = null;
    run.triggerEventPayload = "{\"kind\":\"entity-diagram\"}";
    assertEquals("entity-diagram", CiRunService.automationKindOf(run));
    run.triggerEventPayload = "not json";
    assertEquals("<kind>", CiRunService.automationKindOf(run));
  }

  // --- fixture -----------------------------------------------------------------------------------

  private FakeRunAnnouncer.Announced announcedFor(String runId) {
    return announcer.announced().stream()
        .filter(a -> a.runId().equals(runId))
        .findFirst()
        .orElseThrow();
  }

  private FakeRunAnnouncer.AnnouncedFailure failureFor(String runId) {
    return announcer.failed().stream()
        .filter(f -> f.runId().equals(runId))
        .findFirst()
        .orElseThrow();
  }

  /**
   * Accepts a run that parks inside its first step until {@link #release}, so everything accepted
   * after this call is genuinely queued. It uses a repository of its own, so it never appears in a
   * listing an assertion reads.
   */
  private void occupyTheWorker() throws Exception {
    String repo = "blocker-" + UUID.randomUUID();
    CompletableFuture<String> inStepZero = new CompletableFuture<>();
    fakeRunner.during(
        0,
        spec -> {
          inStepZero.complete(spec.runId());
          try {
            release.await(20, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
    accept(repo, "rr-blocker");
    inStepZero.get(20, TimeUnit.SECONDS);
  }

  // --- archived repositories (qits-3743) ---------------------------------------------------------

  @Test
  public void retryingARunInAnArchivedRepositoryIsRefusedWith409() throws Exception {
    String repo = "archived-" + UUID.randomUUID();
    fakeRunner.script(0, new CiStepRunner.StepResult(1, false, CiStepRunner.StepOutcome.OK, "red"));
    String failedId = accept(repo, "rr-a");
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    assertEquals(CiRunStatus.FAILED, service.requireRun(failedId).status);

    fakeCandidates.setRefs(CiRepoRef.of(repo, "qits", "qits-archived-service", true));

    ConflictException refused =
        assertThrows(ConflictException.class, () -> service.retry(failedId));
    assertEquals(409, refused.statusCode());
    assertTrue(
        refused.getMessage().contains("qits-archived-service"),
        "refusal message must name the repository: " + refused.getMessage());
    assertTrue(
        refused.getMessage().contains("archived"),
        "refusal message must state why: " + refused.getMessage());
    assertEquals(1, service.runsFor(repo).size(), "no retry row was written");
  }

  @Test
  public void rerunningAReleaseRequestPhaseInAnArchivedRepositoryIsRefusedWith409()
      throws Exception {
    String repo = "archived-" + UUID.randomUUID();
    fakeRunner.script(0, new CiStepRunner.StepResult(1, false, CiStepRunner.StepOutcome.OK, "red"));
    String qaId = accept(repo, "rr-a");
    suiteRunner.awaitIdle();
    fakeRunner.script(0, new CiStepRunner.StepResult(1, false, CiStepRunner.StepOutcome.OK, "red"));
    String publishId = service.onEventTrigger(publishRun(repo, "rr-a"));
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    assertEquals(CiRunStatus.FAILED, service.requireRun(qaId).status);
    assertEquals(CiRunStatus.FAILED, service.requireRun(publishId).status);

    fakeCandidates.setRefs(CiRepoRef.of(repo, "qits", "qits-archived-service", true));

    ConflictException qaRefused =
        assertThrows(
            ConflictException.class,
            () -> service.retryReleaseRequestPhase(repo, "rr-a", CiRunPhase.RELEASE_REQUEST));
    assertEquals(409, qaRefused.statusCode());
    assertTrue(qaRefused.getMessage().contains("qits-archived-service"), qaRefused.getMessage());
    assertTrue(qaRefused.getMessage().contains("archived"), qaRefused.getMessage());

    ConflictException publishRefused =
        assertThrows(
            ConflictException.class,
            () -> service.retryReleaseRequestPhase(repo, "rr-a", CiRunPhase.RELEASE));
    assertEquals(409, publishRefused.statusCode());
    assertTrue(
        publishRefused.getMessage().contains("qits-archived-service"),
        publishRefused.getMessage());

    ConflictException onlyIfMissingRefused =
        assertThrows(
            ConflictException.class,
            () -> service.retryReleaseRequestPhase(repo, "rr-missing", CiRunPhase.RELEASE, true));
    assertEquals(409, onlyIfMissingRefused.statusCode());
    assertTrue(
        onlyIfMissingRefused.getMessage().contains("qits-archived-service"),
        onlyIfMissingRefused.getMessage());

    assertEquals(2, service.runsFor(repo).size(), "no rerun row was written");
  }

  private String accept(String repoId, String requestId) {
    return accept(repoId, requestId, UUID.randomUUID().toString());
  }

  private String accept(String repoId, String requestId, String eventId) {
    return service.onEventTrigger(eventRun(repoId, requestId, eventId));
  }

  /** One matched {@code SCMRelease} naming {@code requestId}: that request's publish phase. */
  private CiRunService.EventRun publishRun(String repoId, String requestId) {
    String released = "c".repeat(40);
    String trigger =
        """
        event: SCMRelease
        checkout:
          branch: version
          sha: commitSha
        steps:
          - image: alpine:3
            script: ./publish.sh
        """;
    return new CiRunService.EventRun(
        CiRepoRef.of(repoId, "qits", "qits-ci-service"),
        "2026.903.90706",
        released,
        triggerParser.parse(".config/qits/ci-event-release.yml", trigger),
        UUID.randomUUID().toString(),
        ReleaseJoin.RELEASE_EVENT_NAME,
        Instant.parse("2026-09-03T10:07:06Z"),
        "{\"repository\":\"qits-ci-service\",\"version\":\"2026.903.90706\",\"commitSha\":\""
            + released
            + "\",\"releaseRequestId\":\""
            + requestId
            + "\"}",
        trigger,
        null);
  }

  /** The dependency-bump automation's run, as qits-maintenance's event starts it: main's head. */
  static CiRunService.EventRun automationRun(String repoId) {
    String path = "ci/src/main/resources/platform-pipelines/automations/dependency-bump.yml";
    String trigger =
        """
        event: ReleaseRequestAutomation
        steps:
          - image: alpine:3
            script: ./bump.sh
        """;
    return new CiRunService.EventRun(
        CiRepoRef.of(repoId, "qits", "qits-target"),
        "main",
        "d".repeat(40),
        new CiEventTrigger(
            path,
            CiAutomationComposer.EVENT,
            null,
            new CiPipeline(
                List.of(new CiPipeline.CiStepDecl("alpine:3", "./bump.sh", null, false, false, ""))),
            List.of(),
            null),
        UUID.randomUUID().toString(),
        CiAutomationComposer.EVENT,
        Instant.parse("2026-11-02T09:00:00Z"),
        "{\"kind\":\"dependency-bump\",\"repository\":\"qits-target\",\"requestId\":\"abc\"}",
        trigger,
        null);
  }

  /**
   * One matched {@code ReleaseRequestChanged}, as {@code CiEventTriggerService} resolves it: the
   * backing branch and the merged sha already taken off the payload by {@code checkout:}, and the
   * payload itself preserved on the row.
   */
  private CiRunService.EventRun eventRun(String repoId, String requestId, String eventId) {
    return new CiRunService.EventRun(
        CiRepoRef.of(repoId, "qits", "qits-ci-service"),
        "release/" + requestId,
        MERGED,
        new CiEventTrigger(
            QA_PATH,
            CiRunService.RELEASE_REQUEST_EVENT_NAME,
            null, // the selection already matched; nothing below this seam reads it
            new CiPipeline(
                List.of(
                    new CiPipeline.CiStepDecl(
                        "alpine:3", "./mvnw verify", null, false, false, ""),
                    new CiPipeline.CiStepDecl(
                        "alpine:3", "./publish-userflows.sh", null, false, false, ""))),
            List.of(), // declares no artifact: a QA run announces a build and nothing more
            // Not optional: a release REQUEST event that names no fold is a refusal, never a run at
            // main's head — the fold is the entire subject of the gate.
            new CiEventTrigger.Checkout("backingBranch", "mergedSha", false)),
        eventId,
        CiRunService.RELEASE_REQUEST_EVENT_NAME,
        Instant.parse("2026-09-03T09:07:06Z"),
        "{\"releaseRequestId\":\""
            + requestId
            + "\",\"backingBranch\":\"release/"
            + requestId
            + "\",\"mergedSha\":\""
            + MERGED
            + "\"}",
        QA_TRIGGER,
        null);
  }
}
