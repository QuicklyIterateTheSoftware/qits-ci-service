package eu.wohlben.qits.ci.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.control.CiConfigSource.EventTriggerFile;
import eu.wohlben.qits.ci.entity.CiReleaseAnnouncement;
import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiScmRelease;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The release join: a {@code SoftwareRelease} is announced for a {@code (repository, version)} only
 * when a green release pipeline <b>and</b> an {@code SCMRelease} for that pair both exist, in either
 * order — and never for a bootstrap replay, which produces the tag alone.
 *
 * <p>{@link ReleaseAnnounceSeamTest} is the sibling and the two divide cleanly: that one is about
 * <em>what</em> a green release pipeline announces (one event per declared artifact, with which
 * fields), this one is about <em>whether</em> it may. The four arrival orders below are the whole
 * contract, and the fifth case — a tag with no release behind it, announcing nothing, forever — is
 * the defect this class exists to close.
 *
 * <p>The release fact is fed in through {@link ReleaseJoin#onScmRelease} directly rather than off the
 * bus. The arriving is {@code ScmReleaseListener}'s and is asserted in the service module, where the
 * frame exists; what belongs here is the join itself, which is why this test can state all four
 * orders without a socket.
 */
@QuarkusTest
public class ReleaseJoinTest extends CiTestSupport {

  private static final String TAG_TRIGGER_PATH = ".config/qits/ci-event-release.yml";

  private static final String RELEASE_TRIGGER_PATH = ".config/qits/ci-event-own-release.yml";

  private static final String QA_TRIGGER_PATH = ".config/qits/ci-event-release-request.yml";

  private static final String HEAD = "c".repeat(40);

  private static final String VERSION = "2026.812.101500";

  /**
   * The release recipe as bootstrap-replay-plan.md's WP1 leaves it: it reacts to the release TAG,
   * which a replay pushes too. The version it publishes under is the tag's own name.
   */
  private static final String TAG_TRIGGER =
      """
      event: SCMPublishTag
      artifacts:
        - { type: docker, name: qits/qits-thing }
      steps:
        - image: alpine:3
          script: ./publish-tag.sh
      """;

  /** The same recipe before that switch — still in the fleet, and it must not regress. */
  /** The commit the released tag points at — what a release run is anchored at. */
  private static final String RELEASED_SHA = "c".repeat(40);

  private static final String RELEASE_TRIGGER =
      """
      event: SCMRelease
      artifacts:
        - { type: docker, name: qits/qits-thing }
      steps:
        - image: alpine:3
          script: ./publish-tag.sh
      """;

  /**
   * The repository's QA pipeline, as the rollout stamped it: it reacts to the release request's
   * re-fold, it is green before the release is even approved, and it declares <b>no</b> {@code
   * artifacts:} — it builds and tests a fold and pushes nothing.
   */
  private static final String QA_TRIGGER =
      """
      event: ReleaseRequestChanged
      steps:
        - image: alpine:3
          script: ./verify.sh
      """;

  @Inject CiEventTriggerService engine;
  @Inject CiRunService runService;
  @Inject ReleaseJoin join;
  @Inject FakeReleaseAnnouncer releaseAnnouncer;
  @Inject FakeArtifactPresence artifactPresence;

  private String repoId;

  @BeforeEach
  void resetJoinState() {
    repoId = "releaser-" + UUID.randomUUID().toString().substring(0, 8);
    fakeCandidates.set(repoId);
    releaseAnnouncer.reset();
    artifactPresence.reset();
    join.presenceBackoff(Duration.ofMillis(1));
  }

  // --- the four arrival orders ------------------------------------------------------------------

  /**
   * The path that must not regress: every release recipe in the fleet declared {@code event:
   * SCMRelease} until WP1, and a run triggered by the release itself carries both halves of the join
   * on one row. No lookup, no owed row waiting on anything — announced at green, exactly as before
   * this class existed.
   */
  @Test
  public void anScmReleaseTriggeredRunAnnouncesAtGreen() throws Exception {
    String eventId = releaseRun(releasePayload());

    assertEquals(1, releaseAnnouncer.published().size());
    FakeReleaseAnnouncer.Published published = releaseAnnouncer.published().get(0);
    assertEquals(VERSION, published.version(), "the version comes off the SCMRelease payload");
    assertEquals("qits/qits-thing", published.packageName());
    assertEquals(eventId, published.triggerEventId());
    assertTrue(owedFor(repoId, VERSION).isEmpty(), "nothing is left owed");
  }

  /**
   * Tag first. The run publishes and the announcement waits; the {@code SCMRelease} arriving later is
   * what makes it. This is the ordinary shape of a real release once WP1 has moved the recipes onto
   * the tag: qits-workspaces pushes the tag and publishes the event, and which of the two the build
   * finishes before is a race.
   */
  @Test
  public void aTagTriggeredRunAnnouncesWhenTheReleaseArrivesAfterIt() throws Exception {
    String tagEventId = tagRun();

    assertEquals(
        List.of(),
        releaseAnnouncer.published(),
        "a green tag build alone is a restore, not a release");
    assertEquals(1, owedFor(repoId, VERSION).size(), "the announcement is owed, durably");

    releaseArrives(repoId, repoId, VERSION);

    assertEquals(1, releaseAnnouncer.published().size(), "the release closes the join");
    FakeReleaseAnnouncer.Published published = releaseAnnouncer.published().get(0);
    assertEquals(VERSION, published.version(), "the tag name IS the version string");
    assertEquals(repoId, published.repoId());
    assertEquals(
        tagEventId,
        published.triggerEventId(),
        "the parent is the event that caused the run, carried on the owed row");
    assertTrue(owedFor(repoId, VERSION).isEmpty(), "and the row records that it was made");
  }

  /**
   * Release first. The fact is durable, so the tag build that finishes minutes later finds it and
   * announces at green with nothing owed in between.
   */
  @Test
  public void aTagTriggeredRunAnnouncesAtGreenWhenTheReleaseArrivedFirst() throws Exception {
    releaseArrives(repoId, repoId, VERSION);

    tagRun();

    assertEquals(1, releaseAnnouncer.published().size());
    assertEquals(VERSION, releaseAnnouncer.published().get(0).version());
    assertTrue(owedFor(repoId, VERSION).isEmpty());
  }

  /**
   * The replay, which is the whole point. A bootstrap pushes the release tag to restore SCM state;
   * the recipe builds and publishes; no {@code SCMRelease} is ever produced, because nothing was
   * released. So nothing is announced — <b>no timeout and no fallback</b> — and the train stays
   * asleep against the half-deployed platform the replay is rebuilding.
   */
  @Test
  public void aReplayPublishesSilentlyAndNeverAnnounces() throws Exception {
    tagRun();

    // A release for the same repository at a DIFFERENT version must not close this one's join
    // either: the key is the pair, not the repository.
    releaseArrives(repoId, repoId, "2026.101.010101");
    // And a release of a different repository at this version must not either.
    releaseArrives("somebody-else", null, VERSION);

    assertEquals(List.of(), releaseAnnouncer.published());
    List<CiReleaseAnnouncement> owed = owedFor(repoId, VERSION);
    assertEquals(1, owed.size(), "the obligation stays on the record rather than being forgotten");
    assertNull(owed.get(0).announcedAt);
  }

  // --- durability -------------------------------------------------------------------------------

  /**
   * The crash window. A process that recorded the release and died before announcing what it
   * unblocked leaves an owed row and a fact row; the boot sweep is what pairs them again. It is
   * driven directly here because {@code onStart} skips test mode — the {@code sweepInterrupted}
   * arrangement, for the same reason.
   *
   * <p>The staged fact row states a priority, so this is also the third resolution path: the sweep
   * knows the repository by the run's id alone (its keys come out of the owed rows) and still reads
   * the value off the release. A process that died between the two facts must not cost the
   * announcement anything it would have carried.
   */
  @Test
  public void theBootSweepAnnouncesWhatACrashLeftOwed() throws Exception {
    tagRun();
    recordReleaseWithoutDriving();

    assertEquals(List.of(), releaseAnnouncer.published(), "staged: the fact is in, nobody drove it");

    join.sweepOwed();

    assertEquals(1, releaseAnnouncer.published().size());
    assertEquals(
        "HIGH",
        releaseAnnouncer.published().get(0).priority(),
        "the sweep reads the priority off the fact row it paired, like every other drive");
    assertTrue(owedFor(repoId, VERSION).isEmpty());
  }

  /**
   * And the sweep is not a second announcement. Everything it finds is already-owed work; a row that
   * has been announced carries the stamp and is out of the query by construction, so a boot after a
   * quiet week says nothing at all.
   */
  @Test
  public void aSecondDriveOfAClosedJoinAnnouncesNothingMore() throws Exception {
    tagRun();
    releaseArrives(repoId, repoId, VERSION);
    assertEquals(1, releaseAnnouncer.published().size());

    releaseArrives(repoId, repoId, VERSION);
    join.sweepOwed();

    assertEquals(1, releaseAnnouncer.published().size(), "announced once, whatever drives the join");
  }

  /**
   * A red release pipeline owes nothing, so a release arriving afterwards has nothing to announce.
   * The gate is additional to the terminal-transition rule rather than a replacement for it: a build
   * that failed published no artifact, and no amount of release novelty makes one exist.
   */
  @Test
  public void aRedReleasePipelineOwesNothingForAReleaseToClose() throws Exception {
    fakeRunner.script(0, new CiStepRunner.StepResult(1, false, CiStepRunner.StepOutcome.OK, "boom"));
    tagRun();

    releaseArrives(repoId, repoId, VERSION);

    assertEquals(List.of(), releaseAnnouncer.published());
    assertEquals(List.of(), owedFor(repoId, VERSION));
  }

  /**
   * The registered name is the second spelling of the same repository, and the join matches either.
   * A run is named by the git host's repository id; {@code SCMRelease} carries an id and, optionally,
   * a name. They agree on this platform and the event does not promise it, so a join comparing only
   * one of them would be a release nobody announces.
   */
  @Test
  public void aReleaseNamingTheRepositoryOnlyByNameStillClosesTheJoin() throws Exception {
    tagRun();

    releaseArrives("a-uuid-nobody-here-knows", repoId, VERSION);

    assertEquals(1, releaseAnnouncer.published().size());
  }

  // --- who may satisfy the join, and when --------------------------------------------------------

  /**
   * <b>The release request's QA run is not the release pipeline, and no {@code SCMRelease} may make
   * it one.</b>
   *
   * <p>This is the shape the platform actually runs in since per-push CI retired, and it is the one
   * a false announcement would be cheapest in. qits-projects folds a request onto {@code
   * release/<id>}, publishes {@code ReleaseRequestChanged}, and the repository's QA pipeline builds
   * that fold and goes green. Minutes later the request is approved: the tag is created and {@code
   * SCMRelease} is published — while the release pipeline that builds and pushes {@code
   * qits/<app>:<version>} is still QUEUED behind the single run worker. If the arriving release
   * could close a join against <em>that</em> green run, qits-deployments would be told about an
   * image that does not exist for another half hour, and the real announcement would arrive after
   * the deployer had already recorded the version.
   *
   * <p>It cannot, and the reason is one line rather than a guard: {@code artifacts:} is a
   * DECLARATION, so a run owes an announcement only for what its own trigger file declared, and the
   * QA pipeline declares nothing. {@code CiRunService.announceRelease} returns on the null and
   * {@link ReleaseJoin} is never called at all — which is why the payload below carries a {@code
   * version} the pipeline could have been announced under. The version was never the gate; the
   * declaration is.
   */
  @Test
  public void aGreenQaRunOfTheSameRepositoryOwesNothingForAReleaseToClose() throws Exception {
    qaRun();

    releaseArrives(repoId, repoId, VERSION);

    assertEquals(
        List.of(),
        releaseAnnouncer.published(),
        "a green QA run published no artifact, so the release has nothing of its to announce");
    assertEquals(List.of(), owedFor(repoId, VERSION), "and nothing was ever owed");
  }

  /**
   * And the whole sequence, in the order a real release runs it: green QA run, then the tag and its
   * {@code SCMRelease}, then — minutes later — the release pipeline. <b>Exactly one announcement,
   * made at the finish of the run that pushed the image.</b>
   *
   * <p>The {@code finishedAt} assertion is what makes this a claim about <em>timing</em> rather than
   * about a count: the announcement carries the release pipeline run's own terminal timestamp, so an
   * announcement made at tag time could not produce it. That is the invariant qits-deployments
   * depends on — a {@code SoftwareRelease} for {@code qits/<app>:<version>} is published once, by
   * the run that really pushed it, after it succeeds.
   */
  @Test
  public void theReleaseIsAnnouncedOnceAndOnlyWhenTheReleasePipelineSucceeds() throws Exception {
    qaRun();

    // The tag moment: qits-projects created the tag and published SCMRelease. Nothing has been
    // built yet, and nothing may be announced yet.
    releaseArrives(repoId, repoId, VERSION);
    assertEquals(
        List.of(), releaseAnnouncer.published(), "no artifact exists at tag time, so no announcement");

    // And now the release pipeline, which is what actually pushes qits/<app>:<version>.
    releaseRun(releasePayload());

    assertEquals(1, releaseAnnouncer.published().size(), "announced once, by the run that built it");
    FakeReleaseAnnouncer.Published published = releaseAnnouncer.published().get(0);
    assertEquals("qits/qits-thing", published.packageName());
    assertEquals(VERSION, published.version());
    CiRun releasePipeline = releaseRunRow();
    assertEquals(
        releasePipeline.finishedAt,
        published.finishedAt(),
        "the announcement is stamped with the release pipeline's own finish, which is what makes"
            + " announcing it at tag time impossible rather than merely unusual");
    assertTrue(owedFor(repoId, VERSION).isEmpty());
  }

  // --- what the announcement carries about the repository ----------------------------------------

  /**
   * The project rides on the <b>owed row</b>, which is what makes it survive the gap the join exists
   * for.
   *
   * <p>{@code SoftwareRelease} carries {@code projectId}, {@code repoId} and {@code repoName} so a
   * deploy consumer can address the repository without asking qits-projects on its own dispatch
   * thread — and the name half is what makes the address usable at all, since the id-addressed read
   * is refused to everyone but qits-projects. The run knows all three; the announcement is made by
   * whoever closes the join, and in the tag-first order that is the
   * {@code SCMRelease} arriving later — a different thread, possibly a different process after a
   * restart, with no access to the run. So the value is copied onto the obligation at green, and this
   * is the order that proves it: had it been read from the run at announce time, this case would
   * publish a null and the {@code SCMRelease}-triggered case one directory up would still pass.
   */
  @Test
  public void theOwedAnnouncementCarriesTheProjectItWasOwedFor() throws Exception {
    fakeCandidates.setRefs(CiRepoRef.of(repoId, "p-42", "qits-thing-service"));

    tagRun();
    releaseArrives(repoId, repoId, VERSION);

    assertEquals(1, releaseAnnouncer.published().size());
    FakeReleaseAnnouncer.Published published = releaseAnnouncer.published().get(0);
    assertEquals("p-42", published.projectId(), "the project the run recorded, off the owed row");
    assertEquals(
        "qits-thing-service",
        published.repoName(),
        "and the name beside it — the two are one address, so one surviving the gap without the"
            + " other would be an address the deployer cannot use");
    assertEquals(repoId, published.repoId(), "and the repository that published it");
  }

  /**
   * An id-addressed run has neither project nor name, and the announcement says so by carrying
   * neither.
   *
   * <p>That is the shipped answer for a repository the candidate listing knows only by storage id —
   * every pre-cutover row, and any platform running without {@code qits.ci.projects-url}. The wire
   * form then omits both keys entirely (NON_NULL inclusion), which is the honest spelling of "qits-ci
   * does not know" and is what stops a consumer reading an invented id or building an address it
   * would be refused on.
   */
  @Test
  public void anIdAddressedRunAnnouncesNoProjectRatherThanAGuessedOne() throws Exception {
    releaseRun(releasePayload());

    assertEquals(1, releaseAnnouncer.published().size());
    assertNull(releaseAnnouncer.published().get(0).projectId());
    assertNull(releaseAnnouncer.published().get(0).repoName());
  }

  // --- the priority, carried through and acted on nowhere ----------------------------------------

  /**
   * <b>Tag first: the priority the release states reaches the announcement made after it.</b>
   *
   * <p>This is the order that proves the value is resolved at ANNOUNCE time. The owed row is written
   * when the run goes green — before any release exists — so nothing about the priority can be on it,
   * and the {@code SCMRelease} arriving later is both what closes the join and what says what the
   * release was worth. Had the value been carried on the obligation instead, this case would publish
   * null and the release-first case below would still pass.
   */
  @Test
  public void thePriorityAReleaseStatesReachesAnAnnouncementOwedBeforeIt() throws Exception {
    tagRun();

    join.onScmRelease(
        repoId, repoId, VERSION, UUID.randomUUID().toString(), Instant.now(), "BLOCKING");

    assertEquals(1, releaseAnnouncer.published().size());
    assertEquals(
        "BLOCKING",
        releaseAnnouncer.published().get(0).priority(),
        "the release said what it was worth, and the announcement it unblocked says the same");
  }

  /**
   * Release first, and the same answer. The fact row is durable, so a run finishing minutes later
   * announces at green with the priority read straight back off it — the arrival order is a race and
   * neither side of it may change what the wire carries.
   */
  @Test
  public void thePriorityIsCarriedWhenTheReleaseArrivedBeforeTheRun() throws Exception {
    join.onScmRelease(repoId, repoId, VERSION, UUID.randomUUID().toString(), Instant.now(), "LOW");

    tagRun();

    assertEquals(1, releaseAnnouncer.published().size());
    assertEquals("LOW", releaseAnnouncer.published().get(0).priority());
  }

  /**
   * <b>No fact row, no priority — and that is the manual door's ordinary shape rather than a
   * failure.</b>
   *
   * <p>A run whose own trigger IS the release closes the join by construction and takes no lookup at
   * all (see the class javadoc), so a hand-supplied {@code SCMRelease} — which rides no bus and
   * leaves no fact row — announces with nothing to read a priority off. Null is the honest answer,
   * and {@code CanonicalJson}'s NON_NULL inclusion turns it into an absent key rather than a value a
   * consumer could act on. The same is true of every release published before the field existed.
   */
  @Test
  public void aRunWithNoReleaseFactBehindItAnnouncesNoPriority() throws Exception {
    releaseRun(releasePayload());

    assertEquals(1, releaseAnnouncer.published().size());
    assertNull(
        releaseAnnouncer.published().get(0).priority(),
        "nothing recorded what this release was worth, so nothing may be invented for it");
  }

  /**
   * A release that states no priority is an ordinary release, and the announcement says so by
   * carrying none. The join's key is {@code (repository, version)} and the priority is no part of
   * it — so an older publisher's event closes the join exactly as a new one's does.
   */
  @Test
  public void aReleaseStatingNoPriorityAnnouncesNone() throws Exception {
    tagRun();

    releaseArrives(repoId, repoId, VERSION);

    assertEquals(1, releaseAnnouncer.published().size());
    assertNull(releaseAnnouncer.published().get(0).priority());
  }

  /**
   * <b>The column's own rule, and the only judgement this service passes on the value.</b>
   *
   * <p>{@code ci_scm_release.priority} is 32 characters; a longer one is recorded as NONE with a
   * WARN rather than truncated or thrown — {@code ci_run.release_request_id}'s rule verbatim. The
   * release fact is the point: a release must not fail to be recorded, and therefore must not fail to
   * be announced, over a field nothing here reads. Note what is NOT asserted: no value is rejected
   * for being unknown, because the vocabulary is qits-projects' and this service holds no copy of it.
   */
  @Test
  public void anOverlongPriorityIsRecordedAsNoneAndTheReleaseStillAnnounces() throws Exception {
    tagRun();

    join.onScmRelease(
        repoId,
        repoId,
        VERSION,
        UUID.randomUUID().toString(),
        Instant.now(),
        "B".repeat(ReleaseJoin.MAX_PRIORITY_LENGTH + 1));

    assertEquals(
        1, releaseAnnouncer.published().size(), "the release is recorded and the join still closes");
    assertNull(
        releaseAnnouncer.published().get(0).priority(),
        "a value the column cannot hold is none, not a truncation somebody could act on");
  }

  /**
   * A word this service has never heard of rides through untouched, which is the whole of "verbatim".
   * qits-ci has no enum for the vocabulary and compares the value to nothing, so a priority added in
   * qits-projects reaches a consumer the day it is published rather than the day this repository is
   * released again.
   */
  @Test
  public void anUnknownPriorityIsCarriedRatherThanJudged() throws Exception {
    tagRun();

    join.onScmRelease(
        repoId, repoId, VERSION, UUID.randomUUID().toString(), Instant.now(), "CATASTROPHIC");

    assertEquals("CATASTROPHIC", releaseAnnouncer.published().get(0).priority());
  }

  // --- the deploy hold and the request's qualified id, carried through and acted on nowhere
  // (qits-2268) ----------------------------------------------------------------------------------

  /**
   * <b>Tag first: the hold a release asks for reaches the announcement made after it.</b> Same
   * order, same reasoning as {@link #thePriorityAReleaseStatesReachesAnAnnouncementOwedBeforeIt}:
   * the owed row is written when the run goes green, before any release exists, so the hold can
   * only be read off the fact row the later {@code SCMRelease} writes.
   */
  @Test
  public void theHoldAReleaseAsksForReachesAnAnnouncementOwedBeforeIt() throws Exception {
    tagRun();

    join.onScmRelease(
        repoId,
        repoId,
        VERSION,
        UUID.randomUUID().toString(),
        Instant.now(),
        null,
        null,
        null,
        null,
        true);

    assertEquals(1, releaseAnnouncer.published().size());
    assertEquals(
        Boolean.TRUE,
        releaseAnnouncer.published().get(0).deployHold(),
        "the release asked for the hold, and the announcement it unblocked says so too");
  }

  /** Release first, and the same answer — the fact row is durable, so the arrival order is a race. */
  @Test
  public void theHoldIsCarriedWhenTheReleaseArrivedBeforeTheRun() throws Exception {
    join.onScmRelease(
        repoId,
        repoId,
        VERSION,
        UUID.randomUUID().toString(),
        Instant.now(),
        null,
        null,
        null,
        null,
        true);

    tagRun();

    assertEquals(1, releaseAnnouncer.published().size());
    assertEquals(Boolean.TRUE, releaseAnnouncer.published().get(0).deployHold());
  }

  /**
   * A release that did not ask for the hold announces {@code null}, never {@code Boolean.FALSE} —
   * the wire's NON_NULL rule, applied by this class rather than merely stated by it.
   */
  @Test
  public void aReleaseNotAskingForTheHoldAnnouncesNullNeverFalse() throws Exception {
    tagRun();

    releaseArrives(repoId, repoId, VERSION);

    assertEquals(1, releaseAnnouncer.published().size());
    assertNull(releaseAnnouncer.published().get(0).deployHold());
  }

  /**
   * No fact row, no hold — the manual door's ordinary shape, exactly as
   * {@link #aRunWithNoReleaseFactBehindItAnnouncesNoPriority} states for priority.
   */
  @Test
  public void aRunWithNoReleaseFactBehindItAnnouncesNoHold() throws Exception {
    releaseRun(releasePayload());

    assertEquals(1, releaseAnnouncer.published().size());
    assertNull(releaseAnnouncer.published().get(0).deployHold());
  }

  /**
   * The release request's logical id travels the same way, read off the same fact row the hold is
   * read off — for people to read on the far side, exactly as it already does on {@code
   * ci_run.releaseRequestQualifiedId}.
   */
  @Test
  public void theRequestsQualifiedIdReachesTheAnnouncement() throws Exception {
    tagRun();

    join.onScmRelease(
        repoId,
        repoId,
        VERSION,
        UUID.randomUUID().toString(),
        Instant.now(),
        null,
        "9f2c1a7e-4b31-4c8e-9a11-6d0f5c2e8b44",
        "releaser-rr-3",
        null,
        false);

    assertEquals(1, releaseAnnouncer.published().size());
    assertEquals("releaser-rr-3", releaseAnnouncer.published().get(0).releaseRequestQualifiedId());
  }

  /** No fact row, no qualified id — the manual door's shape, same as priority and the hold. */
  @Test
  public void aRunWithNoReleaseFactBehindItAnnouncesNoReleaseRequestQualifiedId()
      throws Exception {
    releaseRun(releasePayload());

    assertEquals(1, releaseAnnouncer.published().size());
    assertNull(releaseAnnouncer.published().get(0).releaseRequestQualifiedId());
  }

  // --- the store check: publish: if-changed (qits-620; announce: if-published until qits-648)

  private static final String MAVEN_NAME = "eu.wohlben.qits:qits-thing-javalib";

  @Test
  public void anIfChangedEntryThatIsAbsentIsSkippedAndNeverCheckedAgain() throws Exception {
    artifactPresence.answer(CiArtifactPresence.Probe.absent("404"));

    ifChangedRun();

    assertEquals(
        List.of("qits/qits-thing"),
        publishedNames(),
        "absent: no SoftwareRelease for it, and the always-entry is unaffected");
    CiReleaseAnnouncement skipped = rowFor(MAVEN_NAME);
    assertEquals(CiReleaseAnnouncement.SKIPPED_ABSENT, skipped.skipReason);
    assertEquals(CiReleaseAnnouncement.DECISION_ABSENT, skipped.decision);
    assertNull(skipped.unchangedSince);
    assertNotNull(skipped.announcedAt, "settled like an announced row, so nothing owes it");
    assertTrue(owedFor(repoId, VERSION).isEmpty());

    releaseArrives(repoId, repoId, VERSION);
    join.sweepOwed();

    assertEquals(1, artifactPresence.asked().size(), "a re-drive does not check it again");
    assertEquals(List.of("qits/qits-thing"), publishedNames(), "and does not announce it later");
  }

  @Test
  public void anIfChangedEntryTheStoreNeverAnswersIsDroppedWithAnError() throws Exception {
    artifactPresence.otherwise(CiArtifactPresence.Probe.inconclusive("HTTP 503"));
    List<LogRecord> errors = new ArrayList<>();
    Handler capture = errorCapture(errors);
    Logger log = Logger.getLogger(ReleaseJoin.class.getName());
    log.addHandler(capture);
    try {
      ifChangedRun();
    } finally {
      log.removeHandler(capture);
    }

    assertEquals(List.of("qits/qits-thing"), publishedNames(), "inconclusive: not announced");
    assertEquals(
        ReleaseJoin.PRESENCE_ATTEMPTS, artifactPresence.asked().size(), "asked three times, no more");
    assertEquals(1, errors.size(), "one ERROR for the dropped entry: " + errors);
    String message = render(errors.get(0));
    assertTrue(message.contains(MAVEN_NAME), message);
    assertTrue(message.contains(VERSION), message);
    assertTrue(message.contains("publish: if-changed"), message);
    assertEquals(CiReleaseAnnouncement.SKIPPED_UNVERIFIED, rowFor(MAVEN_NAME).skipReason);
    assertTrue(owedFor(repoId, VERSION).isEmpty(), "and settled, so no re-drive announces it");
  }

  @Test
  public void anIfChangedEntryThatAnswersOnTheSecondAttemptIsAnnounced() throws Exception {
    artifactPresence.answer(
        CiArtifactPresence.Probe.inconclusive("HTTP 502"), CiArtifactPresence.Probe.present("200"));

    ifChangedRun();

    assertEquals(List.of(MAVEN_NAME, "qits/qits-thing"), publishedNames());
    assertEquals(2, artifactPresence.asked().size());
  }

  @Test
  public void anIfChangedEntryOwedBeforeTheReleaseIsCheckedWhenTheReleaseArrives()
      throws Exception {
    fakeConfig.putTriggers(
        repoId,
        "main",
        HEAD,
        new EventTriggerFile(
            TAG_TRIGGER_PATH, IF_CHANGED_TRIGGER.replace("SCMRelease", "SCMPublishTag")));
    tagRunWithInstalledTrigger();
    assertEquals(List.of(), artifactPresence.asked(), "nothing is asked while the join is open");

    artifactPresence.answer(CiArtifactPresence.Probe.absent("404"));
    releaseArrives(repoId, repoId, VERSION);

    assertEquals(
        1, artifactPresence.asked().size(), "the policy rode the owed row to the later drive");
    assertEquals(List.of("qits/qits-thing"), publishedNames());
  }

  // --- the decision record (qits-640, V30) -------------------------------------------------------

  @Test
  public void anAlwaysRowIsRecordedPublishedWhenAnnouncedAndPendingWhileOwed() throws Exception {
    tagRun();
    CiReleaseAnnouncement owed = rowFor("qits/qits-thing");
    assertNull(owed.decision, "nothing is decided while the join is open");
    assertNull(owed.publish, "an always-entry states no publish policy on the row");
    assertEquals(
        List.of(
            new ReleaseJoin.ReleasedArtifact(
                "docker", "qits/qits-thing", "always", "pending", null, owed.runId, null)),
        join.releasedArtifacts(repoId, VERSION));

    releaseArrives(repoId, repoId, VERSION);

    CiReleaseAnnouncement settled = rowFor("qits/qits-thing");
    assertEquals(CiReleaseAnnouncement.DECISION_PUBLISHED, settled.decision);
    assertNull(settled.skipReason);
    assertEquals(1, releaseAnnouncer.published().size(), "SoftwareRelease exactly as before");
    ReleaseJoin.ReleasedArtifact read = join.releasedArtifacts(repoId, VERSION).get(0);
    assertEquals("published", read.decision());
    assertEquals(settled.announcedAt, read.decidedAt());
    assertEquals(
        read, join.releasedArtifacts(repoId, VERSION).get(0), "and the read is stable");
    assertTrue(join.releasedArtifacts(repoId, "2026.1.1").isEmpty(), "another version owes nothing");
  }

  @Test
  public void theReadKeepsTheNewestRunsWordPerArtifact() throws Exception {
    artifactPresence.answer(CiArtifactPresence.Probe.absent("404"));
    ifChangedRun();
    String older = rowFor(MAVEN_NAME).runId;
    // A second green release run of the same version — a retry, say — owes its rows again.
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              CiReleaseAnnouncement newer = new CiReleaseAnnouncement();
              newer.id = UUID.randomUUID().toString();
              newer.runId = "newer-" + older;
              newer.repoId = repoId;
              newer.repoName = repoId;
              newer.version = VERSION;
              newer.packageType = "maven";
              newer.packageName = MAVEN_NAME;
              newer.artifactIndex = 0;
              newer.finishedAt = Instant.now();
              newer.createdAt = Instant.now().plusSeconds(60);
              announcements.persist(newer);
            });

    List<ReleaseJoin.ReleasedArtifact> read = join.releasedArtifacts(repoId, VERSION);

    assertEquals(
        List.of(MAVEN_NAME, "qits/qits-thing"),
        read.stream().map(ReleaseJoin.ReleasedArtifact::name).toList(),
        "one entry per artifact");
    assertEquals("newer-" + older, read.get(0).runId());
    assertEquals("pending", read.get(0).decision(), "the newest run's word, not the older absent");
    assertEquals("published", read.get(1).decision());
  }

  @Test
  public void aRowSettledBeforeV30ReadsFromItsSkipReason() {
    CiReleaseAnnouncement row = new CiReleaseAnnouncement();
    assertEquals("pending", ReleaseJoin.decisionOf(row));
    row.announcedAt = Instant.now();
    assertEquals("published", ReleaseJoin.decisionOf(row));
    row.skipReason = CiReleaseAnnouncement.SKIPPED_ABSENT;
    assertEquals("absent", ReleaseJoin.decisionOf(row));
    row.skipReason = CiReleaseAnnouncement.SKIPPED_UNVERIFIED;
    assertEquals("unverified", ReleaseJoin.decisionOf(row));
    row.decision = CiReleaseAnnouncement.DECISION_UNCHANGED;
    assertEquals("unchanged", ReleaseJoin.decisionOf(row), "a recorded decision wins");
  }

  // --- publish: if-changed (qits-620) -----------------------------------------------------------

  private static final String IF_CHANGED_TRIGGER =
      """
      event: SCMRelease
      artifacts:
        - { type: 'maven', name: 'eu.wohlben.qits:qits-thing-javalib', publish: 'if-changed' }
        - { type: 'docker', name: 'qits/qits-thing' }
      steps:
        - image: alpine:3
          script: ./publish-tag.sh
      """;

  private void ifChangedRun() throws Exception {
    deliver(
        RELEASE_TRIGGER_PATH, IF_CHANGED_TRIGGER, ReleaseJoin.RELEASE_EVENT_NAME, releasePayload());
  }

  @Test
  public void anIfChangedEntryPublishedAtTheReleaseVersionIsAnnouncedOnce() throws Exception {
    artifactPresence.answer(CiArtifactPresence.Probe.present("200"));

    ifChangedRun();

    assertEquals(List.of(MAVEN_NAME, "qits/qits-thing"), publishedNames());
    CiReleaseAnnouncement row = rowFor(MAVEN_NAME);
    assertEquals("if-changed", row.publish, "the policy rode the composed document onto the row");
    assertEquals(CiReleaseAnnouncement.DECISION_PUBLISHED, row.decision);
    assertNull(row.skipReason);
    assertNull(row.unchangedSince);
    assertEquals(
        List.of(new FakeArtifactPresence.Asked(CiArtifact.Type.MAVEN, MAVEN_NAME, VERSION)),
        artifactPresence.asked());
    assertTrue(artifactPresence.askedNewest().isEmpty(), "present needs no second question");
  }

  @Test
  public void anIfChangedEntryAbsentWithAnOlderVersionIsUnchangedAndNotAnnounced()
      throws Exception {
    artifactPresence.answer(CiArtifactPresence.Probe.absent("404"));
    artifactPresence.answerNewest(CiArtifactPresence.Probe.newest("2026.811.90000", "200"));
    List<LogRecord> infos = new ArrayList<>();
    Handler capture = levelCapture(infos, Level.INFO);
    Logger log = Logger.getLogger(ReleaseJoin.class.getName());
    log.addHandler(capture);
    try {
      ifChangedRun();
    } finally {
      log.removeHandler(capture);
    }

    assertEquals(
        List.of("qits/qits-thing"), publishedNames(), "no SoftwareRelease for an unchanged entry");
    CiReleaseAnnouncement row = rowFor(MAVEN_NAME);
    assertEquals(CiReleaseAnnouncement.DECISION_UNCHANGED, row.decision);
    assertEquals("2026.811.90000", row.unchangedSince);
    assertEquals(CiReleaseAnnouncement.SKIPPED_UNCHANGED, row.skipReason);
    assertNotNull(row.announcedAt, "settled, so no later drive decides it again");
    assertEquals(
        List.of(new FakeArtifactPresence.Asked(CiArtifact.Type.MAVEN, MAVEN_NAME, null)),
        artifactPresence.askedNewest());
    assertTrue(
        infos.stream()
            .map(ReleaseJoinTest::render)
            .anyMatch(
                line ->
                    line.contains(MAVEN_NAME)
                        && line.contains("unchanged since 2026.811.90000 — not announcing")),
        "an INFO line names the entry and the version it is unchanged since");

    ReleaseJoin.ReleasedArtifact read =
        join.releasedArtifacts(repoId, VERSION).stream()
            .filter(artifact -> artifact.name().equals(MAVEN_NAME))
            .findFirst()
            .orElseThrow();
    assertEquals("if-changed", read.publish());
    assertEquals("unchanged", read.decision());
    assertEquals("2026.811.90000", read.unchangedSince());

    releaseArrives(repoId, repoId, VERSION);
    join.sweepOwed();
    assertEquals(1, artifactPresence.asked().size(), "a re-drive asks nothing again");
    assertEquals(List.of("qits/qits-thing"), publishedNames());
  }

  @Test
  public void anIfChangedEntryWithNoVersionAtAllIsAbsent() throws Exception {
    artifactPresence.answer(CiArtifactPresence.Probe.absent("404"));
    artifactPresence.answerNewest(CiArtifactPresence.Probe.absent("newest answered 404"));

    ifChangedRun();

    assertEquals(List.of("qits/qits-thing"), publishedNames());
    CiReleaseAnnouncement row = rowFor(MAVEN_NAME);
    assertEquals(CiReleaseAnnouncement.DECISION_ABSENT, row.decision);
    assertEquals(CiReleaseAnnouncement.SKIPPED_ABSENT, row.skipReason);
    assertNull(row.unchangedSince);
  }

  @Test
  public void anIfChangedEntryTheStoreNeverAnswersIsUnverified() throws Exception {
    artifactPresence.otherwise(CiArtifactPresence.Probe.inconclusive("HTTP 503"));

    ifChangedRun();

    assertEquals(List.of("qits/qits-thing"), publishedNames());
    assertEquals(CiReleaseAnnouncement.DECISION_UNVERIFIED, rowFor(MAVEN_NAME).decision);
    assertEquals(ReleaseJoin.PRESENCE_ATTEMPTS, artifactPresence.asked().size());
    assertTrue(artifactPresence.askedNewest().isEmpty(), "an inconclusive first answer stops there");
  }

  @Test
  public void anIfChangedEntryWhoseNewestNeverAnswersIsUnverified() throws Exception {
    artifactPresence.answer(CiArtifactPresence.Probe.absent("404"));
    artifactPresence.otherwiseNewest(CiArtifactPresence.Probe.inconclusive("HTTP 502"));

    ifChangedRun();

    assertEquals(List.of("qits/qits-thing"), publishedNames());
    CiReleaseAnnouncement row = rowFor(MAVEN_NAME);
    assertEquals(CiReleaseAnnouncement.DECISION_UNVERIFIED, row.decision);
    assertEquals(CiReleaseAnnouncement.SKIPPED_UNVERIFIED, row.skipReason);
    assertEquals(
        ReleaseJoin.PRESENCE_ATTEMPTS,
        artifactPresence.askedNewest().size(),
        "the second question gets the same three attempts");
  }

  /**
   * A row owed before qits-648 under the deleted {@code announce: if-published} (V29's column, no
   * {@code publish}) folds into the if-changed decision rather than keeping a path of its own: it
   * keeps its store check, and absent with a newest version reads unchanged.
   */
  @Test
  public void aRowOwedUnderTheDeletedAnnounceKeyIsDecidedAsIfChanged() {
    artifactPresence.answer(CiArtifactPresence.Probe.absent("404"));
    artifactPresence.answerNewest(CiArtifactPresence.Probe.newest("2026.811.90000", "200"));
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              CiReleaseAnnouncement legacy = new CiReleaseAnnouncement();
              legacy.id = UUID.randomUUID().toString();
              legacy.runId = "run-before-qits-648";
              legacy.repoId = repoId;
              legacy.repoName = repoId;
              legacy.version = VERSION;
              legacy.packageType = "maven";
              legacy.packageName = MAVEN_NAME;
              legacy.artifactIndex = 0;
              legacy.finishedAt = Instant.now();
              legacy.createdAt = Instant.now();
              legacy.announce = CiReleaseAnnouncement.LEGACY_IF_PUBLISHED;
              announcements.persist(legacy);
            });

    releaseArrives(repoId, repoId, VERSION);

    assertEquals(List.of(), publishedNames(), "not announced: the store did not hold the version");
    assertEquals(
        List.of(new FakeArtifactPresence.Asked(CiArtifact.Type.MAVEN, MAVEN_NAME, VERSION)),
        artifactPresence.asked());
    CiReleaseAnnouncement row = rowFor(MAVEN_NAME);
    assertEquals(CiReleaseAnnouncement.DECISION_UNCHANGED, row.decision);
    assertEquals("2026.811.90000", row.unchangedSince);
    ReleaseJoin.ReleasedArtifact read = join.releasedArtifacts(repoId, VERSION).get(0);
    assertEquals("unchanged", read.decision(), "and it reads through the door like any other");
    assertEquals("always", read.publish(), "it never stated a publish policy");
  }

  // --- the UNCHANGED decision is announced under its own name (qits-3598) -------------------------

  /**
   * An UNCHANGED decision is announced once as {@code SoftwareReleaseUnchanged} — carrying the
   * release version, the artifact spelled as a {@code SoftwareRelease} would spell it, and the
   * version it relies on — and never as a {@code SoftwareRelease}.
   */
  @Test
  public void anUnchangedDecisionIsAnnouncedOnceUnderItsOwnName() throws Exception {
    artifactPresence.answer(CiArtifactPresence.Probe.absent("404"));
    artifactPresence.answerNewest(CiArtifactPresence.Probe.newest("2026.811.90000", "200"));

    ifChangedRun();

    assertEquals(
        List.of("qits/qits-thing"), publishedNames(), "no SoftwareRelease for the unchanged entry");
    CiReleaseAnnouncement row = rowFor(MAVEN_NAME);
    assertEquals(1, unchangedFor(repoId).size(), "one announcement for one UNCHANGED row");
    FakeReleaseAnnouncer.Unchanged announced = unchangedFor(repoId).get(0);
    assertEquals(row.runId, announced.runId());
    assertEquals(repoId, announced.repoId());
    assertEquals(row.projectId, announced.projectId());
    assertEquals(row.repoName, announced.repoName());
    assertEquals(VERSION, announced.version(), "the release version that declared it unchanged");
    assertEquals("maven", announced.packageType());
    assertEquals(MAVEN_NAME, announced.packageName());
    assertEquals("2026.811.90000", announced.unchangedSince());
    assertEquals(row.finishedAt, announced.finishedAt());
    assertEquals(row.triggerEventId, announced.triggerEventId());
    assertNull(announced.releaseRequestQualifiedId(), "no release fact behind an SCMRelease run");
    assertNotNull(row.unchangedAnnouncedAt, "marked, so nothing announces it again");

    releaseArrives(repoId, repoId, VERSION);
    join.sweepOwed();
    join.sweepUnchanged();
    assertEquals(1, unchangedFor(repoId).size(), "neither a re-drive nor a sweep repeats it");
    assertEquals(List.of("qits/qits-thing"), publishedNames());
  }

  /** The request's logical id rides along, read off the release fact as a live drive reads it. */
  @Test
  public void anUnchangedDecisionCarriesTheRequestsQualifiedId() {
    artifactPresence.answer(CiArtifactPresence.Probe.absent("404"));
    artifactPresence.answerNewest(CiArtifactPresence.Probe.newest("2026.811.90000", "200"));
    QuarkusTransaction.requiringNew()
        .run(() -> announcements.persist(owedIfChangedRow(MAVEN_NAME)));

    join.onScmRelease(
        repoId,
        repoId,
        VERSION,
        UUID.randomUUID().toString(),
        Instant.now(),
        null,
        null,
        "releaser-rr-7",
        null,
        false);

    assertEquals(List.of(), publishedNames());
    assertEquals(1, unchangedFor(repoId).size());
    assertEquals("releaser-rr-7", unchangedFor(repoId).get(0).releaseRequestQualifiedId());
  }

  /** A PUBLISHED decision — checked or believed — announces only its SoftwareRelease. */
  @Test
  public void aPublishedDecisionAnnouncesNoUnchanged() throws Exception {
    artifactPresence.answer(CiArtifactPresence.Probe.present("200"));

    ifChangedRun();

    assertEquals(List.of(MAVEN_NAME, "qits/qits-thing"), publishedNames());
    assertTrue(unchangedFor(repoId).isEmpty(), "a published row is no unchanged decision");
    assertNull(rowFor(MAVEN_NAME).unchangedAnnouncedAt);
    join.sweepUnchanged();
    assertTrue(unchangedFor(repoId).isEmpty());
  }

  /** An announcer that throws leaves the row owed, and the sweep announces it exactly once. */
  @Test
  public void anUnchangedAnnouncementThatFailsIsLeftOwedAndSweptOnce() throws Exception {
    artifactPresence.answer(CiArtifactPresence.Probe.absent("404"));
    artifactPresence.answerNewest(CiArtifactPresence.Probe.newest("2026.811.90000", "200"));
    releaseAnnouncer.failUnchanged(true);

    ifChangedRun();

    CiReleaseAnnouncement row = rowFor(MAVEN_NAME);
    assertEquals(CiReleaseAnnouncement.DECISION_UNCHANGED, row.decision, "still decided");
    assertNotNull(row.announcedAt, "still settled");
    assertNull(row.unchangedAnnouncedAt, "but its announcement is owed");

    releaseAnnouncer.failUnchanged(false);
    join.sweepUnchanged();
    join.sweepUnchanged();

    assertEquals(1, unchangedFor(repoId).size());
    assertNotNull(rowFor(MAVEN_NAME).unchangedAnnouncedAt);
    assertEquals(List.of("qits/qits-thing"), publishedNames());
  }

  /**
   * The backfill: rows settled before V48 read {@code unchanged_announced_at} null. The sweep
   * announces each UNCHANGED one with an {@code unchanged_since} once, and nothing else — not the
   * UNCHANGED row with no version, not a PUBLISHED row, never a {@code SoftwareRelease}, and nothing
   * at all the second time.
   */
  @Test
  public void theSweepBackfillsEachPreExistingUnchangedRowOnce() {
    Instant settled = Instant.parse("2026-12-01T10:00:00Z");
    CiReleaseAnnouncement unchanged = owedIfChangedRow("eu.wohlben.qits:backfilled");
    unchanged.announcedAt = settled;
    unchanged.decision = CiReleaseAnnouncement.DECISION_UNCHANGED;
    unchanged.skipReason = CiReleaseAnnouncement.SKIPPED_UNCHANGED;
    unchanged.unchangedSince = "2026.1126.230805";
    CiReleaseAnnouncement noSince = owedIfChangedRow("eu.wohlben.qits:no-since");
    noSince.announcedAt = settled;
    noSince.decision = CiReleaseAnnouncement.DECISION_UNCHANGED;
    noSince.skipReason = CiReleaseAnnouncement.SKIPPED_UNCHANGED;
    CiReleaseAnnouncement published = owedIfChangedRow("eu.wohlben.qits:published");
    published.announcedAt = settled;
    published.decision = CiReleaseAnnouncement.DECISION_PUBLISHED;
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              announcements.persist(unchanged);
              announcements.persist(noSince);
              announcements.persist(published);
              CiScmRelease release = new CiScmRelease();
              release.id = UUID.randomUUID().toString();
              release.repoId = repoId;
              release.repoName = repoId;
              release.version = VERSION;
              release.eventId = UUID.randomUUID().toString();
              release.occurredAt = settled;
              release.seenAt = settled;
              release.releaseRequestQualifiedId = "releaser-rr-2";
              scmReleases.persist(release);
            });

    join.sweepUnchanged();

    assertEquals(1, unchangedFor(repoId).size(), "one event for the one owed UNCHANGED row");
    FakeReleaseAnnouncer.Unchanged announced = unchangedFor(repoId).get(0);
    assertEquals("eu.wohlben.qits:backfilled", announced.packageName());
    assertEquals("2026.1126.230805", announced.unchangedSince());
    assertEquals(VERSION, announced.version());
    assertEquals("run-settled-before-v48", announced.runId());
    assertEquals("releaser-rr-2", announced.releaseRequestQualifiedId());
    assertEquals(List.of(), publishedNames(), "a sweep of decisions never re-announces a release");
    assertNotNull(rowFor("eu.wohlben.qits:backfilled").unchangedAnnouncedAt);
    assertNull(rowFor("eu.wohlben.qits:no-since").unchangedAnnouncedAt, "skipped, not announced");
    assertNull(rowFor("eu.wohlben.qits:published").unchangedAnnouncedAt);

    join.sweepUnchanged();
    join.sweepOwed();

    assertEquals(1, unchangedFor(repoId).size(), "and not again");
    assertEquals(List.of(), publishedNames());
  }

  private List<FakeReleaseAnnouncer.Unchanged> unchangedFor(String repoId) {
    return releaseAnnouncer.unchanged().stream()
        .filter(announced -> repoId.equals(announced.repoId()))
        .toList();
  }

  /** An owed {@code if-changed} maven row of this test's repository, as a run before it left it. */
  private CiReleaseAnnouncement owedIfChangedRow(String packageName) {
    CiReleaseAnnouncement row = new CiReleaseAnnouncement();
    row.id = UUID.randomUUID().toString();
    row.runId = "run-settled-before-v48";
    row.repoId = repoId;
    row.repoName = repoId;
    row.version = VERSION;
    row.packageType = "maven";
    row.packageName = packageName;
    row.artifactIndex = 0;
    row.finishedAt = Instant.parse("2026-12-01T09:59:00Z");
    row.createdAt = Instant.now();
    row.publish = CiArtifact.Publish.IF_CHANGED.declared();
    return row;
  }

  private void tagRunWithInstalledTrigger() throws Exception {
    String eventId = UUID.randomUUID().toString();
    engine.evaluate(
        new CiEventTriggerService.Arrival(
            eventId,
            CiRunService.TAG_EVENT_NAME,
            Instant.parse("2026-08-12T09:00:00Z"),
            "{\"repoId\":\"" + repoId + "\",\"tagName\":\"" + VERSION + "\"}"));
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
  }

  private List<String> publishedNames() {
    return releaseAnnouncer.published().stream()
        .map(FakeReleaseAnnouncer.Published::packageName)
        .toList();
  }

  private CiReleaseAnnouncement rowFor(String packageName) {
    forgetLoadedEntities();
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                announcements.list("repoId = ?1 and packageName = ?2", repoId, packageName).stream()
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("no row for " + packageName)));
  }

  private static Handler levelCapture(List<LogRecord> into, Level level) {
    return new Handler() {
      @Override
      public void publish(LogRecord record) {
        if (record.getLevel().intValue() >= level.intValue()) {
          synchronized (into) {
            into.add(record);
          }
        }
      }

      @Override
      public void flush() {}

      @Override
      public void close() {}
    };
  }

  private static Handler errorCapture(List<LogRecord> into) {
    return new Handler() {
      @Override
      public void publish(LogRecord record) {
        if (record.getLevel().intValue() >= Level.SEVERE.intValue()) {
          synchronized (into) {
            into.add(record);
          }
        }
      }

      @Override
      public void flush() {}

      @Override
      public void close() {}
    };
  }

  /** A printf-style record keeps its parameters apart from the format, so render both. */
  private static String render(LogRecord record) {
    Object[] parameters = record.getParameters();
    if (parameters == null || parameters.length == 0) {
      return record.getMessage();
    }
    try {
      return String.format(record.getMessage(), parameters);
    } catch (RuntimeException notPrintf) {
      return record.getMessage() + " " + Arrays.toString(parameters);
    }
  }

  // --- section and runId (qits-666) ---------------------------------------------------------------

  /**
   * A composed release document as the composer writes it when {@code contracts:} is declared: the
   * repository's own entry, then the contract package marked {@code section: 'contracts'}.
   */
  private static final String CONTRACTS_TRIGGER =
      """
      event: SCMRelease
      artifacts:
        - { type: 'docker', name: 'qits/qits-thing' }
        - { type: 'maven', name: 'eu.wohlben.qits:qits-thing-pacts-qits-projects', publish: 'if-changed', section: 'contracts' }
      steps:
        - image: alpine:3
          script: ./publish-tag.sh
      """;

  @Test
  public void anAnnouncementCarriesItsSectionAndTheRunThatPublishedIt() throws Exception {
    artifactPresence.answer(CiArtifactPresence.Probe.present("200"));

    deliver(
        RELEASE_TRIGGER_PATH, CONTRACTS_TRIGGER, ReleaseJoin.RELEASE_EVENT_NAME, releasePayload());

    String runId = releaseRunRow().id;
    List<FakeReleaseAnnouncer.Published> published = releaseAnnouncer.published();
    assertEquals(2, published.size(), String.valueOf(published));
    FakeReleaseAnnouncer.Published image = published.get(0);
    assertEquals("qits/qits-thing", image.packageName());
    assertEquals("artifacts", image.section(), "an artifacts: entry says so");
    assertEquals(runId, image.runId());
    FakeReleaseAnnouncer.Published contract = published.get(1);
    assertEquals("eu.wohlben.qits:qits-thing-pacts-qits-projects", contract.packageName());
    assertEquals("contracts", contract.section(), "the composer's mark rode the owed row");
    assertEquals(runId, contract.runId());
    assertEquals("contracts", rowFor(contract.packageName()).section);
  }

  // --- fixtures ---------------------------------------------------------------------------------

  /** A green run of the tag-triggered release recipe, and the id of the tag event that caused it. */
  private String tagRun() throws Exception {
    return deliver(
        TAG_TRIGGER_PATH,
        TAG_TRIGGER,
        CiRunService.TAG_EVENT_NAME,
        "{\"repoId\":\"" + repoId + "\",\"tagName\":\"" + VERSION + "\"}");
  }

  /** A green run of the SCMRelease-triggered recipe — the pre-WP1 shape. */
  private String releaseRun(String payload) throws Exception {
    return deliver(
        RELEASE_TRIGGER_PATH, RELEASE_TRIGGER, ReleaseJoin.RELEASE_EVENT_NAME, payload);
  }

  /**
   * A green run of the repository's QA pipeline — the release request's fold, built and passed. It
   * declares no {@code artifacts:}, which is the whole of why it can close no release join, and its
   * payload names the version anyway so the test cannot pass for the wrong reason.
   */
  private String qaRun() throws Exception {
    return deliver(
        QA_TRIGGER_PATH,
        QA_TRIGGER,
        CiRunService.RELEASE_REQUEST_EVENT_NAME,
        "{\"repoName\":\""
            + repoId
            + "\",\"releaseRequestId\":\""
            + UUID.randomUUID()
            + "\",\"backingBranch\":\"release/r-1\",\"mergedSha\":\""
            + "f".repeat(40)
            + "\",\"version\":\""
            + VERSION
            + "\"}");
  }

  /** The run of the release recipe, of everything this repository has recorded. */
  private CiRun releaseRunRow() {
    forgetLoadedEntities();
    return runService.runsFor(repoId).stream()
        .filter(run -> RELEASE_TRIGGER_PATH.equals(run.configPath))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no release pipeline run was recorded"));
  }

  /**
   * The release event, carrying the commit its tag points at.
   *
   * <p><b>{@code commitSha} is not decoration here.</b> A release event states the revision it is
   * about, and a trigger file declaring no {@code checkout:} is recorded at exactly that pair now —
   * where it used to be recorded at {@code main}'s head, composing and gating a commit the release
   * was not about. An event without it composes no run at all, so every release payload in this
   * class states one.
   */
  private String releasePayload() {
    return "{\"repository\":\""
        + repoId
        + "\",\"repositoryName\":\""
        + repoId
        + "\",\"branch\":\"main\",\"commitSha\":\""
        + RELEASED_SHA
        + "\",\"version\":\""
        + VERSION
        + "\"}";
  }

  private String deliver(String path, String trigger, String eventName, String payload)
      throws Exception {
    fakeConfig.putTriggers(repoId, "main", HEAD, new EventTriggerFile(path, trigger));
    String eventId = UUID.randomUUID().toString();
    engine.evaluate(
        new CiEventTriggerService.Arrival(
            eventId, eventName, Instant.parse("2026-08-12T09:00:00Z"), payload));
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    CiRun run = runService.runsFor(repoId).get(0);
    assertNotNull(run.finishedAt, "the run finished before anything about the join is asserted");
    return eventId;
  }

  /**
   * An {@code SCMRelease} arriving, stating no priority — the shape every case above but the priority
   * ones is about, and the shape a publisher that predates the field produces.
   */
  private void releaseArrives(String repoId, String repoName, String version) {
    join.onScmRelease(
        repoId, repoName, version, UUID.randomUUID().toString(), Instant.now(), null);
  }

  /** The release fact, written the way the listener writes it but with nothing driven off it — the
   *  state a crash between the two leaves behind. */
  private void recordReleaseWithoutDriving() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              CiScmRelease release = new CiScmRelease();
              release.id = UUID.randomUUID().toString();
              release.repoId = repoId;
              release.repoName = repoId;
              release.version = VERSION;
              release.eventId = UUID.randomUUID().toString();
              release.occurredAt = Instant.now();
              release.seenAt = Instant.now();
              release.priority = "HIGH";
              scmReleases.persist(release);
            });
  }

  private List<CiReleaseAnnouncement> owedFor(String repoId, String version) {
    forgetLoadedEntities();
    return QuarkusTransaction.requiringNew().call(() -> announcements.listOwed(repoId, version));
  }
}
