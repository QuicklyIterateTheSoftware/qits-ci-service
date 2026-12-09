package eu.wohlben.qits.ci.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.control.CiConfigSource.EventTriggerFile;
import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiRunStatus;
import eu.wohlben.qits.ci.entity.CiTriggerType;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The engine's half of the release-slot feature: a repository that commits {@code
 * .config/qits/release.yml} gets its two release pipelines <b>composed</b>, and nothing else about
 * the generic trigger grammar changes around it.
 *
 * <p>Everything below the bus is real, exactly as in {@code CiEventTriggerServiceTest}: the slot
 * parser, the archetype resolution (the repository's own copy through the {@link CiConfigSource}
 * port, otherwise the recipes really packaged into this module's jar), the composer, the trigger parser reading the composed text back, the run service and the unique
 * constraint. What is faked is the git host and the frame.
 *
 * <p><b>The contrast this class exists to hold is the last two sections' against each other.</b>
 * Broken committed content — an archetype that exists nowhere, a local recipe or a slot file that
 * will not parse — is settled: a person declared that, the declaration is final, and retrying it
 * forever would be asking a git host to change somebody's mind. On a release request's fold it is
 * a red QA run that refuses the fold (qits-3658), since the request is owed a verdict; on a release
 * it is no run. A slot file that could
 * not be READ — or a look for a local recipe that could not be made — is no run and the event
 * <em>stays owed</em>: nothing was learned, and every repository
 * in the estate now keeps its whole release cycle in that one file, so settling on a blip is what
 * silently costs a release request its QA verdict.
 *
 * <h2>Which revision a fixture seeds, and why it is not {@code main}</h2>
 *
 * <p><b>The pipeline that gates a revision is read from that revision.</b> A repository's {@code
 * .config/qits/release.yml} is read at the commit the arriving release event is about — the
 * request's fold for a {@code ReleaseRequestChanged}, the released tag's commit for an {@code
 * SCMRelease} — which is the same commit the composed run checks out. So {@link #seedSlots} seeds
 * the file at those two revisions and <b>deliberately not at {@code main}</b>: a fixture that seeded
 * main would keep passing against the old read and say nothing about the new one.
 *
 * <p>This class used to argue the opposite — "decide at main, so a release request cannot alter the
 * CI that gates it" — and that rule is <b>withdrawn by owner ruling</b>, because it was neither true
 * of what it protected nor free. It was not free: a repository could never ship its own first
 * release cycle (the tag declared a {@code release:} slot, qits-projects stamped the request
 * publish-gated from that tag, and the run composed from a {@code main} with no such file — no run,
 * event settled, request RELEASED forever; measured on qits-landing-app), and no change to {@code
 * release.yml} was ever exercised by the release that carried it. And it did not protect what it
 * claimed: the half of a composed pipeline that is <em>platform process</em> — the prelude and the
 * postlude — is {@code CiReleaseComposer}'s, in Java, and no file in any repository can reach it.
 *
 * <h2>Where a recipe comes from, which is what the last sections are about</h2>
 *
 * <p><b>An archetype is the repository's own {@code .config/qits/release-archetypes/<name>.yml} at
 * the event's revision, and otherwise the recipe packaged into this qits-ci.</b> {@link
 * #seedArchetype} therefore seeds the <em>candidate</em>, at the fold and the tag — a shadow — and
 * a test that seeds none composes from the real packaged set, which is on this module's classpath
 * exactly as it is on the service's.
 *
 * <p><b>The platform-pipelines repository is never read for a recipe</b>, where until qits-583 it
 * was the only place one came from (at its newest released tag). The wrapper is still armed in every
 * fixture here, and {@link #noReadOfThePlatformPipelinesRepositoryIsEverMadeForAnArchetype} seeds
 * readable decoy recipes in it at every revision the old reads used: a regression composes
 * successfully from them, and only an assertion about WHICH bytes ran and which reads were made
 * can catch it.
 */
@QuarkusTest
public class CiReleaseSlotTriggerTest extends CiTestSupport {

  private static final String HEAD = "c".repeat(40);

  /**
   * The platform-pipelines repository's {@code main} head. Its platform trigger listing resolves
   * here; no archetype recipe is ever read from that repository, at this revision or any other.
   */
  private static final String WRAPPER_HEAD = "d".repeat(40);

  /** The commit the release event names, and therefore the ref a composed release run builds. */
  private static final String RELEASED_SHA = "f".repeat(40);

  /**
   * The fold a release request announces — the commit its QA run builds, and therefore the commit
   * its QA pipeline is composed from.
   */
  private static final String MERGED_SHA = "e".repeat(40);

  /**
   * A repository's own hand-written trigger file, which is the escape hatch the generic grammar
   * still is: a bespoke pipeline on a release event, declared on purpose, beside whatever {@code
   * release.yml} composes. Nothing supersedes it and nothing ever did except the two canonical
   * release paths, which no repository commits any more.
   */
  private static final String BESPOKE_PATH = ".config/qits/ci-event-upstream.yml";

  private static final String BESPOKE =
      """
      event: ReleaseRequestChanged
      when:
        - repoName: { exact: qits-target }
      checkout:
        branch: backingBranch
        sha: mergedSha
      steps:
        - image: alpine:3
          script: echo bespoke
      """;

  /**
   * A repository's OWN recipe under a name the platform also packages — a shadow. The script is one
   * the packaged {@code spa-frontend} does not contain, so which of the two composed a run is
   * readable off the run's stored document.
   */
  private static final String SPA_FRONTEND =
      """
      release-request:
        - image: qits/build-images/node-base:latest
          script: npm ci && npm run build-the-shadow
      """;

  /** What a wrapper-seeded decoy recipe runs, so a composition from one is unmistakable. */
  private static final String DECOY =
      """
      release-request:
        - image: alpine:3
          script: echo read-from-the-wrapper
      """;

  /** This qits-ci's own version, which is what a packaged recipe is recorded as. */
  private static String thisVersion() {
    return org.eclipse.microprofile.config.ConfigProvider.getConfig()
        .getOptionalValue("quarkus.application.version", String.class)
        .orElse(null);
  }

  @Inject CiEventTriggerService engine;
  @Inject CiRunService runService;
  @Inject FakeRunAnnouncer announcer;

  private String repoId;
  private String wrapperId;

  @BeforeEach
  void armTheCandidates() {
    repoId = "target-" + UUID.randomUUID().toString().substring(0, 8);
    wrapperId = "wrapper-" + UUID.randomUUID().toString().substring(0, 8);
    fakeCandidates.setRefs(
        CiRepoRef.of(repoId, "qits", "qits-target"),
        CiRepoRef.of(wrapperId, "qits", "qits-qits"));
    fakeConfig.putTriggers(repoId, "main", HEAD);
    fakeConfig.putTriggers(wrapperId, "main", WRAPPER_HEAD);
    // THE WRAPPER'S OWN LISTING, which is the platform TRIGGER half and the only thing the engine
    // reads that repository for: a ci-platform-event-*.yml is a trigger, discovered at main's head.
    // It is armed in every test here so that "the wrapper is never read for a recipe" is asserted
    // against a wrapper that is really there.
    fakeConfig.putTriggers(wrapperId, "main", CiTriggerScope.PLATFORM, WRAPPER_HEAD);
    engine.platformPipelines(true);
    announcer.reset();
  }

  @AfterEach
  void disarm() {
    engine.platformPipelines(false);
  }

  private CiEventTriggerService.Arrival releaseRequest() {
    return releaseRequest(null);
  }

  /**
   * A re-fold stating its pre-run state, or none when {@code preRun} is null — the shape every
   * qits-projects before qits-1133 publishes.
   */
  private CiEventTriggerService.Arrival releaseRequest(String preRun) {
    return releaseRequest(preRun, "a1b2c3");
  }

  /** The same, for a request of another id — a fold of its own at the same sha. */
  private CiEventTriggerService.Arrival releaseRequest(String preRun, String releaseRequestId) {
    return new CiEventTriggerService.Arrival(
        UUID.randomUUID().toString(),
        CiReleaseComposer.RELEASE_REQUEST_EVENT,
        Instant.parse("2026-09-06T09:00:00Z"),
        "{\"repoName\":\"qits-target\",\"backingBranch\":\"release/abc\",\"mergedSha\":\""
            + MERGED_SHA
            + "\",\"releaseRequestId\":\""
            + releaseRequestId
            + "\""
            + (preRun == null ? "" : ",\"preRun\":\"" + preRun + "\"")
            + "}");
  }

  private CiEventTriggerService.Arrival release() {
    return release(Instant.parse("2026-09-06T10:00:00Z"));
  }

  private CiEventTriggerService.Arrival release(Instant occurredAt) {
    return new CiEventTriggerService.Arrival(
        UUID.randomUUID().toString(),
        CiReleaseComposer.RELEASE_EVENT,
        occurredAt,
        "{\"repository\":\"qits-target\",\"version\":\"2026.906.100732\",\"commitSha\":\""
            + RELEASED_SHA
            + "\"}");
  }

  /**
   * The repository's release cycle, <b>at the two revisions the two release events name</b> — the
   * fold and the released tag — and at neither {@code main} nor anything else.
   *
   * <p>That is the whole fixture-level statement of the invariant: the file is only ever where the
   * run will look, so a read that went back to a branch head composes nothing and every test in this
   * class goes red rather than one of them.
   */
  private void seedSlots(String content) {
    fakeConfig.putFile(repoId, MERGED_SHA, CiReleaseSlotParser.CONFIG_PATH, content);
    fakeConfig.putFile(repoId, RELEASED_SHA, CiReleaseSlotParser.CONFIG_PATH, content);
  }

  /**
   * The repository's OWN copy of a recipe, at the two revisions the two release events name — the
   * same two {@link #seedSlots} uses, because a local recipe is read at the revision its {@code
   * release.yml} was.
   */
  private void seedArchetype(String name, String content) {
    fakeConfig.putFile(repoId, MERGED_SHA, CiReleaseSlotParser.archetypePath(name), content);
    fakeConfig.putFile(repoId, RELEASED_SHA, CiReleaseSlotParser.archetypePath(name), content);
  }

  /** The key {@code FakeCiConfigSource} records a local recipe read under. */
  private String archetypeReadAt(String rev, String name) {
    return repoId + "@" + rev + "/" + CiReleaseSlotParser.archetypePath(name);
  }

  /**
   * Every read of a RECIPE made against the platform-pipelines repository. Its own {@code
   * release.yml} is not one: the wrapper is a candidate like any other and is asked for its slot
   * file at the event's revision like any other.
   */
  private List<String> wrapperFileReads() {
    return fakeConfig.fileReads().stream()
        .filter(read -> read.startsWith(wrapperId + "@"))
        .filter(read -> read.contains(CiReleaseSlotParser.ARCHETYPE_DIR))
        .toList();
  }

  private void seedTrigger(String path, String content) {
    fakeConfig.putTriggers(repoId, "main", HEAD, new EventTriggerFile(path, content));
  }

  private void deliver(CiEventTriggerService.Arrival arrival) throws Exception {
    engine.evaluate(arrival);
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
  }

  /**
   * The same evaluation <b>through the owed-event ledger</b>, which is the only way to see whether
   * an event was settled.
   *
   * <p>{@link #deliver} calls {@code evaluate} directly and the ledger never hears about it — right
   * for every case that is about which runs were recorded, and useless for the ones below that are
   * about whether the event is still owed afterwards. This goes in at {@code onEvent}, which is the
   * door the bus listener uses: the row is written before the acceptance is reported, the evaluation
   * happens on {@code ci-trigger-worker}, and whether the row survives is the assertion.
   */
  private void deliverThroughTheLedger(CiEventTriggerService.Arrival arrival) throws Exception {
    assertTrue(engine.onEvent(arrival), "the accept writes the owed row and reports it");
    engine.awaitIdle();
    suiteRunner.awaitIdle();
    forgetLoadedEntities();
  }

  /** Whether the ledger still owes this event — the whole subject of the last two sections. */
  private boolean stillOwed(String eventId) {
    return QuarkusTransaction.requiringNew().call(() -> owedEvents.findById(eventId) != null);
  }

  // --- the composed run ---------------------------------------------------------------------------

  @Test
  public void aPackagedArchetypeRecordsItsNameItsPathAndThisQitsCisVersionAndNoRev()
      throws Exception {
    // THE ORDINARY CASE ON THE ESTATE: the slot file is one line and the repository carries no
    // recipe of its own, so the one built into this qits-ci composes. Nothing is seeded but the slot
    // file — the recipe is the real packaged spa-frontend, off this module's classpath.
    seedSlots("archetype: spa-frontend\n");

    deliver(releaseRequest());

    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(1, recorded.size(), "the packaged recipe composes: " + fakeConfig.fileReads());
    CiRun run = recorded.get(0);
    assertEquals("spa-frontend", run.archetypeName);
    assertEquals(CiReleaseArchetypes.sourcePath("spa-frontend"), run.archetypeConfigPath);
    assertNull(run.archetypeRev, "no revision of any repository: it was not read from one");
    assertNotNull(thisVersion(), "this suite can name the application's version");
    assertEquals(
        thisVersion(),
        run.archetypeVersion,
        "and the qits-ci release whose jar carried the recipe, which is what tells two rows apart");
    assertEquals(
        List.of(archetypeReadAt(MERGED_SHA, "spa-frontend")),
        fakeConfig.fileReads().stream()
            .filter(read -> read.contains(CiReleaseSlotParser.ARCHETYPE_DIR))
            .toList(),
        "the repository is asked ONCE whether it shadows the recipe, at the fold, and nothing else"
            + " is read for it: "
            + fakeConfig.fileReads());
  }

  /**
   * qits-1940/qits-1942: the coverage check's mode is qits-ci's property, read here and composed
   * into the run's text — gate by default, report when the platform says so — for a java-service QA
   * half.
   */
  @Test
  public void theCoverageGatePropertyReachesTheComposedJavaServiceQaRun() throws Exception {
    seedSlots("archetype: java-service\n");
    deliver(releaseRequest());
    List<CiRun> reported = runService.runsFor(repoId);
    assertEquals(1, reported.size(), "the packaged java-service recipe composes");
    String text = reported.get(0).triggerConfig;
    assertTrue(text.contains("qits contracts coverage --out"), text);
    assertTrue(text.contains("golden-master coverage failed"), "the default gates: " + text);
    assertFalse(text.contains("golden-master coverage is report-only"), text);

    engine.goldenMasterCoverageGate(false);
    try {
      deliver(releaseRequest(null, "d4e5f6"));
    } finally {
      engine.goldenMasterCoverageGate(true);
    }
    List<CiRun> both = runService.runsFor(repoId);
    assertEquals(2, both.size(), "a second request's fold records its own run");
    assertTrue(
        both.stream()
            .anyMatch(run -> run.triggerConfig.contains("golden-master coverage is report-only")),
        "report mode composes the report-only arm");
  }

  @Test
  public void aComposedQaRunWaitsForThePreRun() throws Exception {
    // qits-1133: the hold sits before trigger matching, so a composed archetype obeys it exactly
    // as a hand-written ci-event-release-request.yml does. The DONE announce of the same fold runs.
    seedSlots("archetype: spa-frontend\n");
    CiEventTriggerService.Arrival plain = releaseRequest();
    String pending = plain.payload().replace("}", ",\"preRun\":\"PENDING\"}");
    String done = plain.payload().replace("}", ",\"preRun\":\"DONE\"}");

    deliver(new CiEventTriggerService.Arrival(
        plain.eventId(), plain.eventName(), plain.occurredAt(), pending));
    assertEquals(List.of(), runService.runsFor(repoId), "no QA run while the pre-run is PENDING");

    deliver(new CiEventTriggerService.Arrival(
        UUID.randomUUID().toString(), plain.eventName(), plain.occurredAt(), done));
    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(1, recorded.size());
    assertEquals(MERGED_SHA, recorded.get(0).commitSha);
  }

  @Test
  public void aSlotFileNamingAnArchetypeTheRepositoryCarriesRecordsAComposedQaRunFromItsOwnCopy()
      throws Exception {
    seedSlots("archetype: spa-frontend\n");
    seedArchetype("spa-frontend", SPA_FRONTEND);
    CiEventTriggerService.Arrival arrival = releaseRequest();

    deliver(arrival);

    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(1, recorded.size());
    CiRun run = recorded.get(0);
    assertEquals(CiRunStatus.SUCCESS, run.status);
    assertEquals(CiTriggerType.EVENT, run.triggerType);
    assertEquals(arrival.eventId(), run.triggerEventId);
    // THE ROW NAMES THE SLOT FILE, not a composed pseudo-path. It is one third of the dedupe key and
    // it is what a person reading the run sees, so it has to be the file somebody can open.
    assertEquals(CiReleaseSlotParser.CONFIG_PATH, run.configPath);
    // Composed FROM the fold and built AT the fold — one revision, which is the invariant. The
    // checkout resolves out of the payload exactly as a committed trigger's does, through the same
    // code, and the slot file the document came from was read at that same sha.
    assertEquals("release/abc", run.branch);
    assertEquals(MERGED_SHA, run.commitSha);
    assertTrue(
        fakeConfig
            .fileReads()
            .contains(repoId + "@" + MERGED_SHA + "/" + CiReleaseSlotParser.CONFIG_PATH),
        "the slot file is read at the fold: " + fakeConfig.fileReads());
    assertEquals("a1b2c3", run.releaseRequestId, "the provenance column is unaffected by composition");
    // WHICH RECIPE, AND WHOSE. The repository carries its own copy, so the row records the revision
    // that copy was read at — the fold, which is the run's own commit — and NO version: a version
    // is what a packaged recipe has, and rev non-null is how a reader tells "shadowed locally".
    assertEquals("spa-frontend", run.archetypeName);
    assertEquals(CiReleaseSlotParser.archetypePath("spa-frontend"), run.archetypeConfigPath);
    assertEquals(MERGED_SHA, run.archetypeRev);
    assertEquals(run.commitSha, run.archetypeRev, "declaration and recipe are one commit's bytes");
    assertNull(run.archetypeVersion, "a local recipe is not any qits-ci release's");
    // trigger_config is the COMPOSED text, which is what restart-reparse will read back.
    assertNotNull(run.triggerConfig);
    assertTrue(run.triggerConfig.contains("event: ReleaseRequestChanged"), run.triggerConfig);
    assertTrue(
        run.triggerConfig.contains("npm ci && npm run build-the-shadow"),
        "the LOCAL recipe wins over the packaged one of the same name: " + run.triggerConfig);
    // And every step runs in the run's ci-slot image, whatever the recipe declared (epic qits-1481).
    assertTrue(
        fakeRunner.executed().get(0).image().endsWith("qits/build-images/ci-slot:latest"),
        fakeRunner.executed().get(0).image());
  }

  @Test
  public void theComposedReleaseRunAnchorsAtTheTagAndSeedsTheVersion() throws Exception {
    seedSlots(
        """
        release:
          - image: qits/build-images/ci-base:latest
            build: true
            script: buildctl build
        artifacts:
          - { type: docker, name: qits/qits-target, sbom: out/sbom.json }
        """);

    deliver(release());

    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(1, recorded.size());
    assertEquals("2026.906.100732", recorded.get(0).branch, "the tag's own name is the run's ref");
    assertEquals(RELEASED_SHA, recorded.get(0).commitSha);

    Map<String, String> env = fakeRunner.executed().get(0).env();
    // The one thing 30 files in the estate re-parse for themselves, seeded once by the platform.
    assertEquals("2026.906.100732", env.get("QITS_VERSION"));

    // And the declaration survives composition, so the green run announces the release.
    assertEquals(1, announcer.announced().size());
  }

  @Test
  public void bothReleaseEventsRecordARunAgainstTheOneSlotFile() throws Exception {
    // THE DEDUPE QUESTION, asserted rather than argued. config_path is the same string for both
    // derived runs, and the unique key is (trigger_event_id, repo_id, config_path) — so the two
    // runs coexist because they come from two DIFFERENT events, which is exactly what a repository
    // with two legacy files already relied on.
    seedSlots(
        """
        release-request:
          - image: alpine:3
            script: echo qa
        release:
          - image: alpine:3
            script: echo publish
        """);

    deliver(releaseRequest());
    deliver(release());

    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(2, recorded.size());
    assertTrue(
        recorded.stream().allMatch(run -> CiReleaseSlotParser.CONFIG_PATH.equals(run.configPath)));
    assertEquals(
        2, recorded.stream().map(run -> run.triggerEventName).distinct().count());
  }

  // --- the pre-run: a fold whose automations are still to come builds nothing (qits-1133) ---------

  @Test
  public void aFoldAnnouncedWithItsPreRunPendingRecordsNoQaRunAndIsSettled() throws Exception {
    // The automations run BEFORE QA: their commits re-fold the request, so QA of this fold would be
    // a verdict about a fold that is about to be replaced. Nothing builds, and the event is SETTLED
    // rather than owed — the bytes say PENDING forever, and the fold that is DONE is announced on
    // its own.
    seedSlots("release-request:\n  - image: alpine:3\n    script: echo qa\n");
    CiEventTriggerService.Arrival pending = releaseRequest(CiReleaseComposer.PRE_RUN_PENDING);

    deliverThroughTheLedger(pending);

    assertEquals(List.of(), runService.runsFor(repoId), "a PENDING pre-run starts no QA run");
    assertFalse(stillOwed(pending.eventId()), "and the event is settled, not left owed");
  }

  @Test
  public void aFoldWhosePreRunIsDoneOrUnstatedBuildsItsQaRunAsBefore() throws Exception {
    seedSlots("release-request:\n  - image: alpine:3\n    script: echo qa\n");

    deliver(releaseRequest(CiReleaseComposer.PRE_RUN_DONE));
    assertEquals(1, runService.runsFor(repoId).size(), "DONE builds");

    // The rollout arm: a qits-projects that has not shipped the field states none, and its QA runs
    // exactly as it did before the field existed. Another request, because the same fold has one
    // gating run whatever the event id (qits-1250) and would answer the DONE one.
    deliver(releaseRequest(null, "d4e5f6"));
    assertEquals(2, runService.runsFor(repoId).size(), "an absent preRun builds too");
  }

  @Test
  public void aPreRunStateThisQitsCiDoesNotKnowIsNotTakenForDone() throws Exception {
    // An allow-list of one, on purpose: an unknown word is not known to be finished.
    seedSlots("release-request:\n  - image: alpine:3\n    script: echo qa\n");

    deliver(releaseRequest("RUNNING"));

    assertEquals(List.of(), runService.runsFor(repoId));
  }

  // --- the revision the pipeline is read from ------------------------------------------------------

  @Test
  public void aRepositoryWhoseMainCarriesNoSlotFileStillGetsItsQaPipelineFromTheFold()
      throws Exception {
    // THE DEADLOCK, exactly. A repository that has never released carries no .config/qits/release.yml
    // on main and carries one on the branch that is asking to be released. Reading main composed
    // nothing, so the QA run the gate was waiting for was never recorded, the event settled with
    // nothing left to re-drive it, and the request could never finalize — so main never moved and
    // the file could never arrive there. A repository could not ship its own first release cycle.
    // Measured 2026-09-22 on qits-landing-app.
    fakeConfig.putFile(
        repoId,
        MERGED_SHA,
        CiReleaseSlotParser.CONFIG_PATH,
        """
        release-request:
          - image: alpine:3
            script: echo qa
        """);
    // main declares nothing, and is left that way on purpose: this is the whole fixture.

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(1, recorded.size(), "the QA pipeline the fold declares: " + fakeConfig.fileReads());
    assertEquals(CiReleaseSlotParser.CONFIG_PATH, recorded.get(0).configPath);
    assertEquals(MERGED_SHA, recorded.get(0).commitSha, "composed from and built at one revision");
    assertFalse(stillOwed(arrival.eventId()), "and the event is settled: it was fully evaluated");
  }

  @Test
  public void aTagDeclaringAReleaseSlotMainLacksStillGetsItsPublishPipeline() throws Exception {
    // The publish half of the same defect, and the half qits-projects' gate sees first: it asks
    // releasePhaseAt(repo, refs/tags/<version>), which has always composed at the rev it was asked
    // about, and stamps the request publish-gated on the strength of the TAG's declaration. The run
    // composition read main, found no `release:` slot there, recorded nothing — and the request sat
    // RELEASED behind a gate nothing would ever answer. The two sides read one revision now.
    fakeConfig.putFile(
        repoId,
        RELEASED_SHA,
        CiReleaseSlotParser.CONFIG_PATH,
        """
        release:
          - image: alpine:3
            script: echo publish
        """);

    CiEventTriggerService.Arrival arrival = release();
    deliverThroughTheLedger(arrival);

    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(
        1, recorded.size(), "the publish pipeline the tag declares: " + fakeConfig.fileReads());
    assertEquals(RELEASED_SHA, recorded.get(0).commitSha);
    assertEquals("2026.906.100732", recorded.get(0).branch, "the tag's own name is the run's ref");
    assertFalse(stillOwed(arrival.eventId()));
  }

  @Test
  public void theSlotFileIsNeverReadAtMainForAReleaseEventAndALocalRecipeIsReadAtTheFold()
      throws Exception {
    // Asserted as an absence because nothing else catches the regression: a read of the
    // repository's release.yml at main passes every other test in this class the day somebody
    // re-seeds main. And the recipe half of the same invariant — a local recipe is read at the
    // revision the declaration was, never at the repository's main head.
    seedSlots("archetype: spa-frontend\n");
    seedArchetype("spa-frontend", SPA_FRONTEND);
    fakeConfig.putFile(repoId, HEAD, CiReleaseSlotParser.CONFIG_PATH, "archetype: spa-frontend\n");
    fakeConfig.putFile(repoId, HEAD, CiReleaseSlotParser.archetypePath("spa-frontend"), DECOY);

    deliver(releaseRequest());

    assertEquals(1, runService.runsFor(repoId).size());
    assertFalse(
        fakeConfig
            .fileReads()
            .contains(repoId + "@" + HEAD + "/" + CiReleaseSlotParser.CONFIG_PATH),
        "the repository's own declaration is read at the fold and nowhere else: "
            + fakeConfig.fileReads());
    assertEquals(
        List.of(archetypeReadAt(MERGED_SHA, "spa-frontend")),
        fakeConfig.fileReads().stream()
            .filter(read -> read.contains(CiReleaseSlotParser.ARCHETYPE_DIR))
            .toList(),
        "and its recipe at that same fold: " + fakeConfig.fileReads());
  }

  @Test
  public void noReadOfThePlatformPipelinesRepositoryIsEverMadeForAnArchetype() throws Exception {
    // THE WHOLE OF qits-583, asserted as an ABSENCE with decoys, because a regression here passes
    // every other test in this class. The wrapper carries a perfectly readable recipe under BOTH
    // names at every revision the old reads ever used — the branch name, main's head, the fold's
    // sha, and a released tag's commit — so an engine that still went there would compose
    // successfully, and only "which bytes ran" and "which reads were made" can tell.
    String wrapperTagSha = "a".repeat(40);
    for (String rev : List.of("main", WRAPPER_HEAD, MERGED_SHA, wrapperTagSha)) {
      fakeConfig.putFile(wrapperId, rev, CiReleaseSlotParser.archetypePath("spa-frontend"), DECOY);
      fakeConfig.putFile(wrapperId, rev, CiReleaseSlotParser.archetypePath("wrapper-only"), DECOY);
    }

    // A name the platform packages: composed from the packaged recipe, not the wrapper's decoy.
    seedSlots("archetype: spa-frontend\n");
    deliver(releaseRequest());

    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(1, recorded.size());
    assertFalse(
        recorded.get(0).triggerConfig.contains("read-from-the-wrapper"),
        "the wrapper's recipe composed this run: " + recorded.get(0).triggerConfig);
    assertNull(recorded.get(0).archetypeRev);
    assertEquals(
        List.of(), wrapperFileReads(), "no recipe is read from the wrapper: " + fakeConfig.fileReads());

    // And a name ONLY the wrapper carries is no archetype at all — no run, and settled, where an
    // engine that still read the wrapper would have composed the decoy.
    seedSlots("archetype: wrapper-only\n");
    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    assertEquals(1, runService.runsFor(repoId).size(), "no second run: the name exists nowhere");
    assertFalse(stillOwed(arrival.eventId()), "an unknown archetype is final, not retryable");
    assertEquals(
        List.of(), wrapperFileReads(), "still none: " + fakeConfig.fileReads());
  }

  // --- the composed pipeline beside a repository's own ---------------------------------------------

  @Test
  public void anUnrelatedTriggerFileIsUnaffected() throws Exception {
    // A composed pipeline supersedes nothing. The generic mechanism survives as the escape hatch it
    // is — two files, two declared pipelines, two runs — and a repository's bespoke pipeline on a
    // release event is nobody's business but its own.
    seedSlots("archetype: spa-frontend\n");
    seedArchetype("spa-frontend", SPA_FRONTEND);
    seedTrigger(BESPOKE_PATH, BESPOKE);

    deliver(releaseRequest());

    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(2, recorded.size(), "the composed pipeline and the repository's own bespoke one");
    assertTrue(recorded.stream().anyMatch(run -> BESPOKE_PATH.equals(run.configPath)));
    assertTrue(
        recorded.stream()
            .anyMatch(run -> CiReleaseSlotParser.CONFIG_PATH.equals(run.configPath)));
  }

  @Test
  public void anOrdinaryEventNeitherReadsTheSlotFileNorSkipsAnything() throws Exception {
    // The gate that keeps this feature free for the other 99% of the bus: no blob read at all —
    // not the slot file, and so not the look for a local recipe behind it either.
    seedSlots("archetype: spa-frontend\n");
    seedTrigger(
        ".config/qits/ci-event-upstream.yml",
        """
        event: BuildSuccessful
        steps:
          - image: alpine:3
            script: echo bump
        """);

    deliver(
        new CiEventTriggerService.Arrival(
            UUID.randomUUID().toString(),
            "BuildSuccessful",
            Instant.parse("2026-09-06T11:00:00Z"),
            "{}"));

    assertEquals(1, runService.runsFor(repoId).size());
    assertTrue(
        fakeConfig.fileReads().stream()
            .noneMatch(read -> read.contains(CiReleaseSlotParser.CONFIG_PATH)),
        "a BuildSuccessful must cost exactly the reads it cost before this feature existed: "
            + fakeConfig.fileReads());
    assertTrue(
        fakeConfig.fileReads().stream()
            .noneMatch(read -> read.contains(CiReleaseSlotParser.ARCHETYPE_DIR)),
        "and no recipe is looked for either: " + fakeConfig.fileReads());
  }

  // --- no slot file: the generic grammar, untouched -------------------------------------------------

  @Test
  public void aRepositoryWithNoSlotFileStillRunsItsOwnTriggerFiles() throws Exception {
    // release.yml is additive and always was: a repository that commits none is evaluated by the
    // generic grammar exactly as it was before the feature existed, and its file reaches the row
    // verbatim rather than through a composer.
    seedTrigger(BESPOKE_PATH, BESPOKE);

    deliver(releaseRequest());

    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(1, recorded.size());
    assertEquals(BESPOKE_PATH, recorded.get(0).configPath);
    assertEquals(BESPOKE, recorded.get(0).triggerConfig, "the file, verbatim, as it always was");
    assertTrue(
        fakeRunner.executed().get(0).image().contains("qits/build-images/ci-slot"),
        "a declared image is ignored: " + fakeRunner.executed().get(0).image());
  }

  // --- a read that did not happen: no run, and the event STAYS OWED ---------------------------------

  @Test
  public void anUnreadableSlotFileRecordsNoRunAndLeavesTheEventOwedForTheSweep() throws Exception {
    // THE CASE THE SPLIT PIPELINE'S RETIREMENT TURNED INTO A DEFECT. While every repository still
    // committed a hand-written pair, an UNREACHABLE read of release.yml was read as "this repository
    // has not migrated" and the evaluation fell through to those files — costing a migrated
    // repository nothing, because it had no such file for the fallback to find. There is no fallback
    // and no such file anywhere now: release.yml IS the release pipeline, so the old reading answers
    // "this repository declares no QA" about a repository whose release request is at that moment
    // waiting for exactly that QA's verdict, settles the owed row, and hangs it PENDING forever with
    // nothing anywhere to re-drive it. One blip, one release.
    seedSlots("archetype: spa-frontend\n");
    seedArchetype("spa-frontend", SPA_FRONTEND);
    fakeConfig.putFileUnreachable(repoId, MERGED_SHA, CiReleaseSlotParser.CONFIG_PATH);

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId), "nothing was learned, so nothing ran");
    assertTrue(
        stillOwed(arrival.eventId()),
        "and the event is NOT settled — the whole point: a sweep is what recovers the QA run");

    // The git host comes back, and the sweep is what a deployed qits-ci runs at boot and on a tick.
    seedSlots("archetype: spa-frontend\n");
    engine.sweepOwed(Instant.now().plusSeconds(60));
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    List<CiRun> recovered = runService.runsFor(repoId);
    assertEquals(1, recovered.size(), "the composed QA run the release request was owed");
    assertEquals(CiReleaseSlotParser.CONFIG_PATH, recovered.get(0).configPath);
    assertEquals(arrival.eventId(), recovered.get(0).triggerEventId, "under the original event");
    assertFalse(stillOwed(arrival.eventId()), "and the ledger is clear again");
  }

  // A tag the reading git host does not hold YET (qits-3142). With two git hosts, qits-projects tags
  // on one and qits-ci reads from the other a second before the sync copies the tag. The 404 for
  // release.yml was read as "this repository declares no release cycle", the event was settled, and
  // the release never got its publish run, with no log line.

  @Test
  public void aReleaseWhoseCommitTheGitHostDoesNotHoldYetStaysOwedAndIsBuiltOnceItDoes()
      throws Exception {
    // First probe: not held. Every probe after it: held — the sync has copied the tag.
    fakeConfig.putCommit(repoId, RELEASED_SHA, CiConfigSource.CommitHeld.GONE);
    fakeConfig.putCommit(repoId, RELEASED_SHA, CiConfigSource.CommitHeld.HELD);

    CiEventTriggerService.Arrival arrival = release(Instant.now());
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId), "release.yml was not readable yet");
    assertTrue(stillOwed(arrival.eventId()), "and the event is NOT settled");

    seedSlots(
        """
        release:
          - image: alpine:3
            script: echo publish
        """);
    engine.sweepOwed(Instant.now().plusSeconds(60));
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    List<CiRun> recovered = runService.runsFor(repoId);
    assertEquals(1, recovered.size(), "the publish run the release was owed");
    assertEquals(RELEASED_SHA, recovered.get(0).commitSha);
    assertEquals(arrival.eventId(), recovered.get(0).triggerEventId, "under the original event");
    assertFalse(stillOwed(arrival.eventId()), "and the ledger is clear again");
  }

  @Test
  public void aReleaseWhoseCommitTheGitHostCannotBeAskedAboutStaysOwed() throws Exception {
    fakeConfig.putCommit(repoId, RELEASED_SHA, CiConfigSource.CommitHeld.UNKNOWN);

    CiEventTriggerService.Arrival arrival = release(Instant.now());
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId));
    assertTrue(stillOwed(arrival.eventId()), "nothing was learned, so the event stays owed");
  }

  @Test
  public void aReleaseOfAHeldCommitWithNoSlotFileIsSettled() throws Exception {
    // The host holds the commit and it carries no release.yml: the repository declares no release
    // cycle, which is final.
    CiEventTriggerService.Arrival arrival = release(Instant.now());
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId));
    assertFalse(stillOwed(arrival.eventId()), "a held commit without release.yml is final");
    assertTrue(
        fakeConfig.commitProbes().contains(repoId + "@" + RELEASED_SHA),
        "the named repository was asked whether it holds the commit");
    assertFalse(
        fakeConfig.commitProbes().contains(wrapperId + "@" + RELEASED_SHA),
        "a candidate the event does not name is never asked");
  }

  @Test
  public void aReleaseWhoseCommitStaysMissingPastThePatienceIsSettled() throws Exception {
    fakeConfig.putCommit(repoId, RELEASED_SHA, CiConfigSource.CommitHeld.GONE);

    CiEventTriggerService.Arrival arrival =
        release(
            Instant.now()
                .minus(CiEventTriggerService.UNHELD_REVISION_PATIENCE)
                .minusSeconds(60));
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId));
    assertFalse(stillOwed(arrival.eventId()), "gone rather than late: settled, not owed forever");
  }

  // The same case one read EARLIER (qits-1080): the named repository's trigger listing does not
  // answer, so its release.yml is never asked for — and the old rule saw nothing unreadable, settled
  // the row and lost the release run for good.

  @Test
  public void aReleaseWhoseRepositoryCannotBeListedRecordsNoRunAndStaysOwedForTheSweep()
      throws Exception {
    seedSlots(
        """
        release:
          - image: alpine:3
            script: echo publish
        """);
    fakeConfig.putTriggersUnreachable(repoId, "main");

    CiEventTriggerService.Arrival arrival = release();
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId), "nothing was learned, so nothing ran");
    assertTrue(stillOwed(arrival.eventId()), "and the publish run is still owed");

    // The git host comes back.
    fakeConfig.putTriggers(repoId, "main", HEAD);
    engine.sweepOwed(Instant.now().plusSeconds(60));
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    List<CiRun> recovered = runService.runsFor(repoId);
    assertEquals(1, recovered.size(), "the composed publish run the release was owed");
    assertEquals(CiReleaseSlotParser.CONFIG_PATH, recovered.get(0).configPath);
    assertEquals(RELEASED_SHA, recovered.get(0).commitSha);
    assertEquals(arrival.eventId(), recovered.get(0).triggerEventId, "under the original event");
    assertFalse(stillOwed(arrival.eventId()), "and the ledger is clear again");
  }

  @Test
  public void aReleaseRequestWhoseRepositoryCannotBeListedRecordsNoRunAndStaysOwedForTheSweep()
      throws Exception {
    seedSlots("archetype: spa-frontend\n");
    seedArchetype("spa-frontend", SPA_FRONTEND);
    fakeConfig.putTriggersUnreachable(repoId, "main");

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId), "nothing was learned, so nothing ran");
    assertTrue(stillOwed(arrival.eventId()), "and the QA run is still owed");

    fakeConfig.putTriggers(repoId, "main", HEAD);
    engine.sweepOwed(Instant.now().plusSeconds(60));
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    List<CiRun> recovered = runService.runsFor(repoId);
    assertEquals(1, recovered.size(), "the composed QA run the release request was owed");
    assertEquals(CiReleaseSlotParser.CONFIG_PATH, recovered.get(0).configPath);
    assertEquals(MERGED_SHA, recovered.get(0).commitSha);
    assertEquals(arrival.eventId(), recovered.get(0).triggerEventId, "under the original event");
    assertFalse(stillOwed(arrival.eventId()), "and the ledger is clear again");
  }

  @Test
  public void aReleaseEventSettlesWhenOnlyACandidateItDoesNotNameCannotBeListed()
      throws Exception {
    // A deleted repository stays a candidate. If ITS silence kept release events owed, every
    // release on the platform would be re-evaluated forever.
    seedSlots("archetype: spa-frontend\n");
    seedArchetype("spa-frontend", SPA_FRONTEND);
    fakeConfig.putTriggersUnreachable(wrapperId, "main");

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    assertEquals(1, runService.runsFor(repoId).size(), "the named repository's QA run");
    assertFalse(stillOwed(arrival.eventId()), "settled: the silent candidate is not the named one");
  }

  @Test
  public void anOrdinaryEventSettlesEvenWhenNoCandidateCanBeListed() throws Exception {
    fakeConfig.putTriggersUnreachable(repoId, "main");
    fakeConfig.putTriggersUnreachable(wrapperId, "main");

    CiEventTriggerService.Arrival arrival =
        new CiEventTriggerService.Arrival(
            UUID.randomUUID().toString(),
            "BuildSuccessful",
            Instant.parse("2026-09-06T11:00:00Z"),
            "{\"repository\":\"qits-target\",\"repoName\":\"qits-target\"}");
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId));
    assertFalse(stillOwed(arrival.eventId()), "only a release event is owed on a silent listing");
  }

  @Test
  public void aLocalArchetypeThatCannotBeLookedForIsOwedAndIsNotAnsweredFromThePackagedCopy()
      throws Exception {
    // The slot file's own case, one read later. The name IS packaged — so an engine that fell
    // through on a blip would compose a run here, from a recipe the repository may have replaced,
    // and which pipeline a commit got would depend on whether the git host answered. Nothing was
    // learned about whether the repository shadows the recipe, so nothing is composed and the event
    // stays owed.
    seedSlots("archetype: spa-frontend\n");
    fakeConfig.putFileUnreachable(
        repoId, MERGED_SHA, CiReleaseSlotParser.archetypePath("spa-frontend"));

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    assertEquals(
        List.of(), runService.runsFor(repoId), "NOT the packaged recipe: nothing was learned");
    assertTrue(stillOwed(arrival.eventId()), "owed, so a sweep asks the git host again");

    // The git host comes back and says the repository carries its own recipe after all.
    seedArchetype("spa-frontend", SPA_FRONTEND);
    engine.sweepOwed(Instant.now().plusSeconds(60));
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    List<CiRun> recovered = runService.runsFor(repoId);
    assertEquals(1, recovered.size(), "the QA run the release request was owed");
    assertEquals(MERGED_SHA, recovered.get(0).archetypeRev, "composed from the shadow it has");
    assertFalse(stillOwed(arrival.eventId()), "and the ledger is clear again");
  }

  // --- an event that names no revision: nothing is read, nothing composes, and it IS settled -------

  /**
   * <b>A release event with no sha composes nothing and reads nothing</b>, where it used to compose
   * a release pipeline out of {@code main}.
   *
   * <p>That fallback invented the scenario it then resolved wrongly. qits-projects announces a
   * release request from the fold path alone, and a request whose fold could not be made is
   * CONFLICTED — frozen, never re-folded, never re-announced until a push clears it — so nothing on
   * the live path emits an event with no revision. What the fallback did was turn "nothing should
   * run" into "a pipeline composed from {@code main} ran against a tree this release is not, and
   * reported a verdict about it".
   *
   * <p>The assertion is therefore an ABSENCE as much as a count: no read at {@code main}, no read
   * anywhere, no run. A fallback passes the run count of a suite that only asserts what ran.
   */
  @Test
  public void aReleaseEventThatNamesNoShaComposesNothingAndIsSettled() throws Exception {
    seedSlots("archetype: spa-frontend\n");
    seedArchetype("spa-frontend", SPA_FRONTEND);
    // And the slot file at main too, so a fallback to main's head would SUCCEED and compose a run.
    // Only the assertions below stand between that and a green suite.
    fakeConfig.putFile(repoId, HEAD, CiReleaseSlotParser.CONFIG_PATH, "archetype: spa-frontend\n");

    CiEventTriggerService.Arrival arrival =
        new CiEventTriggerService.Arrival(
            UUID.randomUUID().toString(),
            CiReleaseComposer.RELEASE_REQUEST_EVENT,
            Instant.parse("2026-09-06T09:00:00Z"),
            "{\"repoName\":\"qits-target\",\"backingBranch\":\"release/abc\","
                + "\"releaseRequestId\":\"a1b2c3\"}");
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId), "no revision, no pipeline, no run");
    assertFalse(
        fakeConfig
            .fileReads()
            .contains(repoId + "@" + HEAD + "/" + CiReleaseSlotParser.CONFIG_PATH),
        "and NOTHING is read at main's head — the fallback this removed: " + fakeConfig.fileReads());
    assertTrue(
        fakeConfig.fileReads().stream()
            .noneMatch(read -> read.contains(CiReleaseSlotParser.CONFIG_PATH)),
        "there is nowhere to read the declaration AT, so it is not read at all: "
            + fakeConfig.fileReads());
    assertFalse(
        stillOwed(arrival.eventId()),
        "and the event is settled: a payload cannot grow the field later, so an owed row for it"
            + " would be a row nothing could ever clear");
  }

  /**
   * The same answer for a sha that is THERE and refused, which is the half a "the field is missing"
   * check would miss. {@code CiIdentifiers.requireSha} refuses it, and a refused value must not be
   * quietly downgraded to {@code main}'s head — that is the fallback arriving through the other
   * door, and it would let a hostile payload choose to have main gated in place of the commit it
   * claims to be about.
   */
  @Test
  public void aReleaseEventWhoseShaIsMalformedComposesNothingAndIsSettled() throws Exception {
    seedSlots("archetype: spa-frontend\n");
    seedArchetype("spa-frontend", SPA_FRONTEND);
    fakeConfig.putFile(repoId, HEAD, CiReleaseSlotParser.CONFIG_PATH, "archetype: spa-frontend\n");

    CiEventTriggerService.Arrival arrival =
        new CiEventTriggerService.Arrival(
            UUID.randomUUID().toString(),
            CiReleaseComposer.RELEASE_EVENT,
            Instant.parse("2026-09-06T10:00:00Z"),
            "{\"repository\":\"qits-target\",\"version\":\"2026.906.100732\","
                + "\"commitSha\":\"$(rm -rf /)\"}");
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId), "a refused sha is no revision at all");
    assertFalse(
        fakeConfig
            .fileReads()
            .contains(repoId + "@" + HEAD + "/" + CiReleaseSlotParser.CONFIG_PATH),
        "and never at main's head instead: " + fakeConfig.fileReads());
    assertFalse(stillOwed(arrival.eventId()), "settled, for the same reason the missing half is");
  }

  // --- broken committed content: a refusing QA run, and the event IS settled -----------------------

  /**
   * A release request's fold whose {@code release.yml} is refused as committed content (qits-3658):
   * one red QA run at the fold whose one executed step printed the refusal and {@code expected},
   * one {@code BuildFailed}, and the event settled. It used to be no run at all, which left the
   * request's CI PENDING forever with nothing a phase retry could re-fire.
   */
  private CiRun assertRefusedFold(CiEventTriggerService.Arrival arrival, String expected) {
    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(1, recorded.size(), "a refusal is a verdict, not silence");
    CiRun run = recorded.get(0);
    assertEquals(MERGED_SHA, run.commitSha, "at the fold the file was read at");
    assertEquals(CiRunStatus.FAILED, run.status, "red, so the request is REJECTED");
    assertEquals(CiReleaseSlotParser.CONFIG_PATH, run.configPath);
    assertEquals("a1b2c3", run.releaseRequestId);
    assertNull(run.archetypeName, "nothing was composed from any recipe");
    assertEquals(1, fakeRunner.executed().size(), "the one QA step refuses");
    String output = runService.stepsFor(run.id).get(0).output;
    assertTrue(output.contains("qits-ci: this fold is refused: "), output);
    assertTrue(output.contains(expected), output);
    assertEquals(1, announcer.failed().size(), "BuildFailed is what qits-projects rejects on");
    assertEquals(List.of(), announcer.announced());
    assertFalse(stillOwed(arrival.eventId()), "broken committed content is final, not retryable");
    return run;
  }

  @Test
  public void anUnknownArchetypeIsRefusedByARedQaRunAndIsSettled() throws Exception {
    // The contrast with the case above, and it is the whole reason that one needs a ledger seam to
    // be asserted at all. This failure is a person's declaration: the slot file names an archetype
    // that is neither in the repository at the fold nor packaged into this qits-ci, and it will name
    // it just as wrongly on the next sweep and the one after. So the event is settled, because
    // retrying it is asking a git host to change somebody's mind — and the request gets its verdict.
    seedSlots("archetype: does-not-exist\n");
    runTheScripts();

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    assertRefusedFold(arrival, "names release archetype 'does-not-exist'");
  }

  @Test
  public void aLocalArchetypeThatDoesNotParseIsRefusedSettledAndNotThePackagedCopy()
      throws Exception {
    // A BROKEN SHADOW IS FINAL. The repository replaced spa-frontend and the replacement is not a
    // recipe; the platform packages a perfectly good one under that name. Composing from it instead
    // would run a pipeline the repository explicitly did not ask for and report it green — so the
    // fold is refused, and settled, because these bytes are committed at the fold and a sweep cannot
    // change them.
    seedSlots("archetype: spa-frontend\n");
    seedArchetype("spa-frontend", "archetype: another\n");
    runTheScripts();

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    CiRun run = assertRefusedFold(arrival, "names release archetype 'spa-frontend'");
    assertFalse(
        run.triggerConfig.contains(CiReleaseArchetypes.sourcePath("spa-frontend")),
        "not the packaged recipe in its place: " + run.triggerConfig);
    assertFalse(run.triggerConfig.contains("npm_hosted_origin"), run.triggerConfig);
  }

  @Test
  public void aRecipeOnlyTheRepositoryCarriesComposes() throws Exception {
    // An archetype of the repository's own invention: a name this qits-ci packages nothing under.
    seedSlots("archetype: house-recipe\n");
    seedArchetype("house-recipe", SPA_FRONTEND);

    deliver(releaseRequest());

    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(1, recorded.size());
    assertEquals("house-recipe", recorded.get(0).archetypeName);
    assertEquals(MERGED_SHA, recorded.get(0).archetypeRev);
  }

  @Test
  public void anUnparseableSlotFileIsRefusedByARedQaRunAndIsSettled() throws Exception {
    // The same contrast, one failure earlier: these bytes are committed and will not parse today or
    // on any sweep. The fix is a commit, and a commit arrives as its own event.
    seedSlots("archetpye: spa-frontend\n");
    runTheScripts();

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    assertRefusedFold(arrival, "is not a usable release slot file");
  }

  @Test
  public void aContractsSectionDeclaringNoTreeIsRefusedByARedQaRun() throws Exception {
    // THE REPORTED CASE (qits-3658): `contracts:` naming an application and none of the trees it
    // publishes. The parser refuses it with a good sentence, and that sentence is what the request
    // shows — rather than a CI gate PENDING forever.
    seedSlots("archetype: spa-frontend\ncontracts:\n  application: qits-target\n");
    runTheScripts();

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    assertRefusedFold(arrival, "declares none of");
  }

  @Test
  public void anUnparseableSlotFileOnAReleaseIsStillNoRunAndIsSettled() throws Exception {
    // A release of a tag has no gate left to answer: the refusing QA run is a release request's.
    seedSlots("archetpye: spa-frontend\n");

    CiEventTriggerService.Arrival arrival = release();
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId));
    assertEquals(List.of(), announcer.failed());
    assertFalse(stillOwed(arrival.eventId()), "broken committed content is final, not retryable");
  }

  @Test
  public void aSlotFileDeclaringNoReleaseSlotStillRecordsItsChangelogRelease() throws Exception {
    // An SPA frontend publishes no artifact, and used to get no release document and so no run.
    // Every release publishes a changelog now (qits-893): the composer synthesises a one-step
    // release half for it, and the release event records that run. It announces nothing — the
    // composed document declares no artifacts: — so no version is offered that was not published.
    seedSlots("archetype: spa-frontend\n");
    seedArchetype("spa-frontend", SPA_FRONTEND);

    deliver(release());

    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(1, recorded.size());
    assertEquals(CiReleaseSlotParser.CONFIG_PATH, recorded.get(0).configPath);
    assertTrue(
        recorded.get(0).triggerConfig.contains("qits artifacts publish changelog"),
        recorded.get(0).triggerConfig);
    assertFalse(recorded.get(0).triggerConfig.contains("artifacts:"), recorded.get(0).triggerConfig);
  }

  // --- retrying a composed run ----------------------------------------------------------------------

  /** The repository's own release slot: one step, one script, and nothing platform-shaped in it. */
  private static final String OWN_RELEASE_SLOT =
      """
      archetype: java-service
      release:
        - image: alpine:3
          script: ./publish.sh
      """;

  private static String javaService(String sbomPath) {
    return "artifacts:\n  - { type: docker, name: qits/qits-target, sbom: "
        + sbomPath
        + " }\n";
  }

  @Test
  public void aRetryOfAComposedRunRecomposesAndReReadsTheLocalArchetypeAtTheRunsCommit()
      throws Exception {
    // A retry does not replay its stored document: it re-composes, so that a fix to the platform's
    // half — the prelude and postlude in CiReleaseComposer, and a packaged recipe — reaches an
    // earlier failed release. What this pins is the REPOSITORY's half of that: the slot file and the
    // local recipe are both read again, at the run's own commit and nowhere else.
    //
    // The fixture changes the recipe's bytes at that commit between the two runs, which no git host
    // can do — a commit's bytes do not move. It is the only way a test can SEE that the retry read
    // the file again rather than reusing what the source run was composed with.
    seedSlots(OWN_RELEASE_SLOT);
    seedArchetype("java-service", javaService("out/sbom.json"));

    deliver(release());
    CiRun original = runService.runsFor(repoId).get(0);
    assertEquals(CiRunStatus.SUCCESS, original.status);
    assertTrue(original.triggerConfig.contains("out/sbom.json"), original.triggerConfig);
    assertEquals(RELEASED_SHA, original.archetypeRev);

    seedArchetype("java-service", javaService("target/sbom.json"));
    CiRun retry = runService.retry(original.id);
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    CiRun refired = runService.requireRun(retry.id);
    assertTrue(
        refired.triggerConfig.contains("target/sbom.json"),
        "the retry was composed again, from what the commit carries now: " + refired.triggerConfig);
    assertFalse(
        refired.triggerConfig.contains("out/sbom.json"),
        "and not replayed from the source run's stored document");
    // The repository's own slot is the released commit's too.
    assertTrue(refired.triggerConfig.contains("./publish.sh"), refired.triggerConfig);
    assertEquals(CiReleaseSlotParser.CONFIG_PATH, refired.configPath);
    assertEquals(RELEASED_SHA, refired.commitSha, "a retry still builds the commit its source built");
    assertEquals(RELEASED_SHA, refired.archetypeRev, "and reads its local recipe at that commit");
    assertNull(refired.archetypeVersion);
    assertEquals(
        2,
        fakeConfig.fileReads().stream()
            .filter(read -> read.equals(archetypeReadAt(RELEASED_SHA, "java-service")))
            .count(),
        "one read for the run, one for its retry, both at the run's commit: "
            + fakeConfig.fileReads());
  }

  @Test
  public void aRetryOfAPackagedCompositionIsComposedFromThisQitsCisRecipeAndRecordsItsVersion()
      throws Exception {
    // The platform's half of a retry is TODAY's: the packaged recipe is this process's, not
    // whatever the source run was composed with. Inside one process the two are the same bytes, so
    // what is assertable here is the provenance — the retry records its own composition (a null rev
    // and this qits-ci's version) rather than copying the source row's columns, which is what makes
    // a differing archetype_version on the two rows mean "a newer qits-ci composed the retry".
    seedSlots(
        """
        archetype: spa-frontend
        release:
          - image: alpine:3
            script: ./publish.sh
        """);

    deliver(release());
    CiRun original = runService.runsFor(repoId).get(0);
    assertNull(original.archetypeRev);
    assertEquals(thisVersion(), original.archetypeVersion);

    // The source row is rewritten to look like an older qits-ci composed it.
    QuarkusTransaction.requiringNew()
        .run(() -> runs.update("archetypeVersion = ?1 where id = ?2", "2026.101.1", original.id));
    forgetLoadedEntities();

    CiRun retry = runService.retry(original.id);
    suiteRunner.awaitIdle();
    forgetLoadedEntities();

    CiRun refired = runService.requireRun(retry.id);
    assertEquals("spa-frontend", refired.archetypeName);
    assertNull(refired.archetypeRev);
    assertEquals(
        thisVersion(), refired.archetypeVersion, "the retry names the qits-ci that composed IT");
    assertEquals("2026.101.1", runService.requireRun(original.id).archetypeVersion);
    assertEquals(RELEASED_SHA, refired.commitSha, "one commit, two compositions");
  }

  // --- what the row records ------------------------------------------------------------------------

  @Test
  public void aBespokeRunRecordsNoArchetypeAtAll() throws Exception {
    // Null is a statement here and not a gap: this run was composed from nothing, so there is no
    // recipe and no revision for it to name. The same four nulls a composed run whose slot file
    // declares its own slots carries — see below — and never "unknown".
    seedTrigger(BESPOKE_PATH, BESPOKE);

    deliver(releaseRequest());

    CiRun run = runService.runsFor(repoId).get(0);
    assertEquals(BESPOKE_PATH, run.configPath);
    assertNull(run.archetypeName);
    assertNull(run.archetypeConfigPath);
    assertNull(run.archetypeRev);
    assertNull(run.archetypeVersion);
  }

  @Test
  public void aComposedRunNamingNoArchetypeRecordsNoneEither() throws Exception {
    // A slot file that declares its slots itself, as the wrapper's own does. It composes, it runs, and it names no recipe — which must not be read as "qits-ci
    // could not work out which recipe this was".
    seedSlots(
        """
        release-request:
          - image: alpine:3
            script: echo qa
        """);

    deliver(releaseRequest());

    CiRun run = runService.runsFor(repoId).get(0);
    assertEquals(CiReleaseSlotParser.CONFIG_PATH, run.configPath);
    assertNull(run.archetypeName, "a composition with no archetype names none");
    assertNull(run.archetypeConfigPath);
    assertNull(run.archetypeRev);
    assertNull(run.archetypeVersion);
  }

  @Test
  public void aRetryOfAComposedRunWhoseSlotFileCannotBeReadReplaysTheStoredPipeline()
      throws Exception {
    // A retry that refused because the platform could not recompose is worse than a retry of the old
    // document: the run being re-fired is the one thing the caller definitely has.
    seedSlots(OWN_RELEASE_SLOT);
    seedArchetype("java-service", javaService("out/sbom.json"));

    deliver(release());
    CiRun original = runService.runsFor(repoId).get(0);
    String composed = original.triggerConfig;

    fakeConfig.putFileUnreachable(repoId, RELEASED_SHA, CiReleaseSlotParser.CONFIG_PATH);
    CiRun retry = runService.retry(original.id);
    assertEquals(
        CiRunStatus.QUEUED,
        retry.status,
        "the retry is accepted regardless — the fallback is the stored document, not a refusal");

    suiteRunner.awaitIdle();
    forgetLoadedEntities();
    CiRun refired = runService.requireRun(retry.id);
    assertEquals(composed, refired.triggerConfig, "byte for byte, the pipeline the source ran");
    assertEquals(CiRunStatus.SUCCESS, refired.status);
  }

  // --- the QA consistency check (qits-1400): a fold that disagrees with itself is refused in QA ----

  /** A slot file whose one docker entry names {@code image}, with a QA slot and a release slot. */
  private static String dockerSlots(String image) {
    return """
        release-request:
          - image: qits/build-images/ci-base:latest
            script: echo qa-ran
        release:
          - image: qits/build-images/ci-base:latest
            build: true
            script: buildctl build
        artifacts:
          - { type: docker, name: %s, sbom: out/sbom.json }
        """
        .formatted(image);
  }

  private void seedDeployments(String content) {
    fakeConfig.putFile(repoId, MERGED_SHA, CiReleaseConsistency.DEPLOYMENTS_PATH, content);
    fakeConfig.putFile(repoId, RELEASED_SHA, CiReleaseConsistency.DEPLOYMENTS_PATH, content);
  }

  /** Every step really runs its composed script under {@code sh}, with nothing it is handed. */
  private void runTheScripts() {
    fakeRunner.answer(
        spec -> {
          try {
            ProcessBuilder builder =
                new ProcessBuilder("sh", "-c", spec.script()).redirectErrorStream(true);
            builder.environment().clear();
            builder.environment().put("PATH", System.getenv("PATH"));
            Process process = builder.start();
            String output =
                new String(
                    process.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            process.waitFor();
            return new CiStepRunner.StepResult(
                process.exitValue(), false, CiStepRunner.StepOutcome.OK, output);
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
        });
  }

  @Test
  public void aFoldWhoseDockerArtifactDisagreesWithItsApplicationIsRefusedByARedQaRun()
      throws Exception {
    seedSlots(dockerSlots("qits/qits-wrong"));
    seedDeployments("application: qits-target\nroutes: /target\n");
    runTheScripts();

    deliver(releaseRequest());

    List<CiRun> recorded = runService.runsFor(repoId);
    assertEquals(1, recorded.size(), "the QA run is recorded — a refusal is a verdict, not silence");
    CiRun run = recorded.get(0);
    assertEquals(MERGED_SHA, run.commitSha, "at the fold, the commit both files were read at");
    assertEquals(CiRunStatus.FAILED, run.status, "red, so the request is REJECTED before any tag");
    assertTrue(
        fakeConfig
            .fileReads()
            .contains(repoId + "@" + MERGED_SHA + "/" + CiReleaseConsistency.DEPLOYMENTS_PATH),
        "deployments.yml is read at the fold: " + fakeConfig.fileReads());
    assertEquals(1, fakeRunner.executed().size(), "the first QA step refuses; nothing after it runs");
    String sentence =
        "release.yml's docker artifact is `qits/qits-wrong` but deployments.yml's application is"
            + " `qits-target`: they must move together (qits/qits-target)";
    // The stored document carries it shell-quoted; what the step PRINTED is the sentence verbatim.
    assertTrue(run.triggerConfig.contains("this fold is refused"), run.triggerConfig);
    String output = runService.stepsFor(run.id).get(0).output;
    assertTrue(output.contains("qits-ci: this fold is refused: " + sentence), output);
    assertEquals(1, announcer.failed().size(), "BuildFailed is what qits-projects rejects on");
    assertEquals(List.of(), announcer.announced(), "and nothing is announced as released");
  }

  @Test
  public void aConsistentFoldComposesNoRefusal() throws Exception {
    seedSlots(dockerSlots("qits/qits-target"));
    seedDeployments("routes: /target\n"); // no application: — the repository name is the answer

    deliver(releaseRequest());

    CiRun run = runService.runsFor(repoId).get(0);
    assertEquals(CiRunStatus.SUCCESS, run.status);
    assertFalse(run.triggerConfig.contains("this fold is refused"), run.triggerConfig);
  }

  @Test
  public void aRepositoryWithoutDeploymentsYmlIsSkipped() throws Exception {
    // The same mismatch with no deployments.yml at all: nothing deploys, so nothing is compared.
    seedSlots(dockerSlots("qits/qits-wrong"));

    deliver(releaseRequest());

    CiRun run = runService.runsFor(repoId).get(0);
    assertEquals(CiRunStatus.SUCCESS, run.status);
    assertFalse(run.triggerConfig.contains("this fold is refused"), run.triggerConfig);
  }

  @Test
  public void anUnreadableDeploymentsYmlRecordsNoQaRunAndLeavesTheEventOwed() throws Exception {
    // A blip must never compose the QA run WITHOUT the check: that is the one way a fold that
    // disagrees with itself would go green.
    seedSlots(dockerSlots("qits/qits-wrong"));
    fakeConfig.putFileUnreachable(repoId, MERGED_SHA, CiReleaseConsistency.DEPLOYMENTS_PATH);

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId), "nothing was learned, so nothing ran");
    assertTrue(stillOwed(arrival.eventId()), "owed, so a sweep asks the git host again");
  }

  @Test
  public void theReleaseHalfNeverReadsDeploymentsYml() throws Exception {
    seedSlots(dockerSlots("qits/qits-wrong"));
    seedDeployments("application: qits-target\n");

    deliver(release());

    assertEquals(CiRunStatus.SUCCESS, runService.runsFor(repoId).get(0).status);
    assertFalse(
        fakeConfig.fileReads().stream()
            .anyMatch(read -> read.endsWith(CiReleaseConsistency.DEPLOYMENTS_PATH)),
        "the check is QA's, before the tag: " + fakeConfig.fileReads());
  }

  // --- the pact parity check (qits-2465): a fold whose pacts drift from its mirror's is refused --

  private static final String MIRROR = "qits-mirror-app";
  private static final String MIRROR_VERSION = "2026.1123.1";
  private static final String MIRROR_TAG = "refs/tags/" + MIRROR_VERSION;

  /** A slot file pacting with qits-ci-service, mirroring {@link #MIRROR}, or {@code mirrors}. */
  private static String pactSlots(String mirrors) {
    return """
        release-request:
          - image: qits/build-images/ci-base:latest
            script: echo qa-ran
        release:
          - image: qits/build-images/ci-base:latest
            script: echo released
        contracts:
          application: %s
          pacts:
            qits-ci-service: { packages: [maven] }
          mirror:
            repository: %s
            framework: pact-js
        """
        .formatted("qits-x", mirrors);
  }

  private static String pact(String... operationIds) {
    StringBuilder interactions = new StringBuilder();
    for (String id : operationIds) {
      interactions
          .append(interactions.isEmpty() ? "" : ",")
          .append("{\"description\":\"")
          .append(id)
          .append("\",\"comments\":{\"references\":{\"qits-call\":{\"operationId\":\"")
          .append(id)
          .append("\"}}}}");
    }
    return "{\"provider\":{\"name\":\"qits-ci-service\"},\"interactions\":["
        + interactions
        + "]}";
  }

  /** The gated repository's pact at the fold, and the counterpart released with its own. */
  private String seedMirror(String[] ours, String[] theirs) {
    seedSlots(pactSlots(MIRROR));
    fakeConfig.putFile(
        repoId, MERGED_SHA, CiContracts.pactPath("qits-target", "qits-ci-service"), pact(ours));
    String mirrorId = "mirror-" + UUID.randomUUID().toString().substring(0, 8);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              eu.wohlben.qits.ci.entity.CiScmRelease release =
                  new eu.wohlben.qits.ci.entity.CiScmRelease();
              release.id = UUID.randomUUID().toString();
              release.repoId = mirrorId;
              release.repoName = MIRROR;
              release.version = MIRROR_VERSION;
              release.eventId = UUID.randomUUID().toString();
              release.occurredAt = Instant.now();
              release.seenAt = Instant.now();
              scmReleases.persist(release);
            });
    fakeConfig.putFile(
        mirrorId,
        MIRROR_TAG,
        CiReleaseSlotParser.CONFIG_PATH,
        pactSlots("qits-target").replace("qits-x", MIRROR));
    fakeConfig.putFile(
        mirrorId, MIRROR_TAG, CiContracts.pactPath(MIRROR, "qits-ci-service"), pact(theirs));
    return mirrorId;
  }

  @Test
  public void aFoldWhosePactsDriftFromItsMirrorsReleaseIsRefusedByARedQaRun() throws Exception {
    seedMirror(new String[] {"listRuns", "getRun"}, new String[] {"listRuns", "retryRun"});
    runTheScripts();

    deliver(releaseRequest());

    CiRun run = runService.runsFor(repoId).get(0);
    assertEquals(CiRunStatus.FAILED, run.status, "red, so the request is REJECTED before any tag");
    assertEquals(1, fakeRunner.executed().size(), "the first QA step refuses; nothing after it runs");
    String output = runService.stepsFor(run.id).get(0).output;
    assertTrue(
        output.contains(
            "qits-ci: this fold is refused: pact parity between qits-target and qits-mirror-app"
                + " fails (contracts.mirror):\n"
                + "qits-ci-service getRun: made by qits-target, not by qits-mirror-app and not"
                + " excluded\n"
                + "qits-ci-service retryRun: made by qits-mirror-app, not by qits-target and not"
                + " excluded"),
        output);
  }

  @Test
  public void aFoldInParityWithItsMirrorComposesNoRefusalAndReadsTheMirrorAtItsTag()
      throws Exception {
    String mirrorId = seedMirror(new String[] {"listRuns"}, new String[] {"listRuns"});

    deliver(releaseRequest());

    CiRun run = runService.runsFor(repoId).get(0);
    assertEquals(CiRunStatus.SUCCESS, run.status);
    assertFalse(run.triggerConfig.contains("this fold is refused"), run.triggerConfig);
    assertTrue(
        fakeConfig
            .fileReads()
            .contains(mirrorId + "@" + MIRROR_TAG + "/" + CiReleaseSlotParser.CONFIG_PATH),
        "the counterpart is read at its newest release: " + fakeConfig.fileReads());
    assertTrue(
        fakeConfig.addressed().stream()
            .anyMatch(ref -> mirrorId.equals(ref.repoId()) && MIRROR.equals(ref.name())),
        "by name, in the gated repository's project: " + fakeConfig.addressed());
  }

  @Test
  public void anUnreadableMirrorRecordsNoQaRunAndLeavesTheEventOwed() throws Exception {
    String mirrorId = seedMirror(new String[] {"listRuns"}, new String[] {"listRuns"});
    fakeConfig.putFileUnreachable(mirrorId, MIRROR_TAG, CiReleaseSlotParser.CONFIG_PATH);

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId), "nothing was learned, so nothing ran");
    assertTrue(stillOwed(arrival.eventId()), "owed, so a sweep asks the git host again");
  }

  @Test
  public void aMirrorWithNoReleaseIsARefusalNotASilentPass() throws Exception {
    seedSlots(pactSlots(MIRROR));
    fakeConfig.putFile(
        repoId, MERGED_SHA, CiContracts.pactPath("qits-target", "qits-ci-service"), pact("a"));
    runTheScripts();

    deliver(releaseRequest());

    CiRun run = runService.runsFor(repoId).get(0);
    assertEquals(CiRunStatus.FAILED, run.status);
    String output = runService.stepsFor(run.id).get(0).output;
    assertTrue(
        output.contains("qits-mirror-app has no release this qits-ci recorded"), output);
  }

  // --- qits-2604: what the mirror offers includes its open release requests' folds ------------

  private static final String OPEN_FOLD = "1".repeat(40);
  private static final String WITHDRAWN_FOLD = "2".repeat(40);

  private static CiReleaseRequestListing.Request request(
      String qualifiedId, String state, String mergedSha) {
    return new CiReleaseRequestListing.Request(
        UUID.randomUUID().toString(), qualifiedId, state, mergedSha);
  }

  @Test
  public void anOperationTheMirrorMakesOnAnOpenReleaseRequestIsNotRefused() throws Exception {
    // The deadlock qits-2490 hit: both mirrors gain getRun at once, neither has released it.
    String mirrorId = seedMirror(new String[] {"listRuns", "getRun"}, new String[] {"listRuns"});
    fakeConfig.putFile(
        mirrorId,
        OPEN_FOLD,
        CiContracts.pactPath(MIRROR, "qits-ci-service"),
        pact("listRuns", "getRun", "retryRun"));
    fakeReleaseRequests.set(request("qits-mirror-app-rr-7", "PENDING", OPEN_FOLD));

    deliver(releaseRequest());

    CiRun run = runService.runsFor(repoId).get(0);
    assertEquals(CiRunStatus.SUCCESS, run.status);
    assertFalse(run.triggerConfig.contains("this fold is refused"), run.triggerConfig);
    assertEquals(List.of(mirrorId), fakeReleaseRequests.asked(), "asked by the release's repo id");
    assertTrue(
        fakeConfig
            .fileReads()
            .contains(
                mirrorId + "@" + OPEN_FOLD + "/" + CiContracts.pactPath(MIRROR, "qits-ci-service")),
        "the fold's pact is read at the fold: " + fakeConfig.fileReads());
  }

  @Test
  public void aRequestNotOpenOrWithoutAFoldOffersNothingAndTheRefusalNamesWhereItLooked()
      throws Exception {
    String mirrorId = seedMirror(new String[] {"listRuns", "getRun"}, new String[] {"listRuns"});
    fakeConfig.putFile(
        mirrorId,
        WITHDRAWN_FOLD,
        CiContracts.pactPath(MIRROR, "qits-ci-service"),
        pact("listRuns", "getRun"));
    fakeReleaseRequests.set(
        request("qits-mirror-app-rr-5", "WITHDRAWN", WITHDRAWN_FOLD),
        request("qits-mirror-app-rr-6", "PENDING", null));
    runTheScripts();

    deliver(releaseRequest());

    CiRun run = runService.runsFor(repoId).get(0);
    assertEquals(CiRunStatus.FAILED, run.status);
    String output = runService.stepsFor(run.id).get(0).output;
    assertTrue(
        output.contains(
            "qits-ci-service getRun: made by qits-target, not by qits-mirror-app and not excluded\n"
                + "qits-mirror-app was read at release "
                + MIRROR_VERSION
                + " and open release requests none; open a release request on qits-mirror-app"
                + " that makes the operation and retry this run with qits ci retry"),
        output);
    assertFalse(
        fakeConfig.fileReads().stream().anyMatch(read -> read.contains(WITHDRAWN_FOLD)),
        "a withdrawn request's fold is never read: " + fakeConfig.fileReads());
  }

  @Test
  public void unlistableReleaseRequestsRecordNoQaRunAndLeaveTheEventOwed() throws Exception {
    seedMirror(new String[] {"listRuns"}, new String[] {"listRuns"});
    fakeReleaseRequests.unreachable("HTTP 503");

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId), "nothing was learned, so nothing ran");
    assertTrue(stillOwed(arrival.eventId()), "owed, so a sweep asks qits-projects again");
  }

  @Test
  public void anUnreadableOpenFoldRecordsNoQaRunAndLeavesTheEventOwed() throws Exception {
    String mirrorId = seedMirror(new String[] {"listRuns"}, new String[] {"listRuns"});
    fakeConfig.putFileUnreachable(
        mirrorId, OPEN_FOLD, CiContracts.pactPath(MIRROR, "qits-ci-service"));
    fakeReleaseRequests.set(request("qits-mirror-app-rr-7", "READY", OPEN_FOLD));

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId));
    assertTrue(stillOwed(arrival.eventId()));
  }

  @Test
  public void withNoQitsProjectsTheMirrorIsReadAtItsReleaseAlone() throws Exception {
    seedMirror(new String[] {"listRuns", "getRun"}, new String[] {"listRuns"});
    runTheScripts();

    deliver(releaseRequest());

    CiRun run = runService.runsFor(repoId).get(0);
    assertEquals(CiRunStatus.FAILED, run.status);
    assertEquals(List.of(), fakeReleaseRequests.asked(), "an unset listing is never asked");
    String output = runService.stepsFor(run.id).get(0).output;
    assertTrue(
        output.contains(
            "qits-mirror-app was read at release "
                + MIRROR_VERSION
                + " only, as this qits-ci has no qits-projects to list its open release requests"),
        output);
  }

  // --- qits-2732: an open fold is read at the pact paths its own release.yml declares ----------

  @Inject CiPactParityInputs pactParityInputs;

  private static final String LANDING_APP = "qits-landing-app";
  private static final String ACCESS = "qits-platform-access-monorepo";
  private static final String TOGGLES = "qits-toggles-service";
  private static final List<String> TOGGLE_OPS = List.of("getToggle", "getToggles", "putToggleRules");
  private static final String GATED_FOLD = "c".repeat(40);
  private static final String UNPARSEABLE = "contracts: [not, closed";

  /** The landing app pacts with pact-js, the CLI with pact-jvm — as on the estate. */
  private static String framework(String repository) {
    return LANDING_APP.equals(repository) ? "pact-js" : "pact-jvm";
  }

  /**
   * A mirrored consumer's release.yml: pacting with qits-ci-service and, when {@code toggles},
   * qits-toggles-service, mirroring {@code other}, with {@code excluded} under the mirror or none.
   */
  private static String mirroredSlots(
      String self, String other, boolean toggles, String excluded) {
    return "release-request:\n"
        + "  - image: qits/build-images/ci-base:latest\n"
        + "    script: echo qa-ran\n"
        + "release:\n"
        + "  - image: qits/build-images/ci-base:latest\n"
        + "    script: echo released\n"
        + "contracts:\n"
        + "  application: "
        + self
        + "\n  pacts:\n"
        + "    qits-ci-service: { packages: [maven] }\n"
        + (toggles ? "    " + TOGGLES + ": { packages: [maven] }\n" : "")
        + "  mirror:\n"
        + "    repository: "
        + other
        + "\n    framework: "
        + framework(self)
        + "\n"
        + (excluded == null ? "" : "    excluded:\n" + excluded);
  }

  private static String pactOf(String provider, List<String> operationIds) {
    StringBuilder interactions = new StringBuilder();
    for (String id : operationIds) {
      interactions
          .append(interactions.isEmpty() ? "" : ",")
          .append("{\"description\":\"")
          .append(id)
          .append("\",\"comments\":{\"references\":{\"qits-call\":{\"operationId\":\"")
          .append(id)
          .append("\"}}}}");
    }
    return "{\"provider\":{\"name\":\"" + provider + "\"},\"interactions\":[" + interactions + "]}";
  }

  /**
   * One open release request of the counterpart.
   *
   * @param releaseYml its fold's release.yml, or null when the fold carries none
   * @param toggles the toggles operations its fold's pact makes, or null when it carries no such pact
   */
  private record Fold(String label, String state, String releaseYml, List<String> toggles) {}

  /**
   * One row of the toggles deadlock.
   *
   * @param gatedToggles what the gated fold makes against qits-toggles-service; empty declares none
   * @param refused the toggles operations the verdict refuses, or null when parity holds
   * @param lookedFor a fragment the refusal's looked-for line carries, or null
   */
  private record Row(
      String name,
      String gated,
      List<String> gatedToggles,
      String counterpart,
      String version,
      List<Fold> folds,
      List<String> refused,
      String lookedFor) {}

  private record Outcome(CiPactParity.Verdict verdict, String mirrorId, List<String> foldShas) {}

  /** Seeds one row afresh — its own repo ids and its own counterpart release — and checks it. */
  private Outcome check(Row row) {
    String gatedId = "gated-" + UUID.randomUUID().toString().substring(0, 8);
    String mirrorId = "mirror-" + UUID.randomUUID().toString().substring(0, 8);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              scmReleases.deleteAll();
              eu.wohlben.qits.ci.entity.CiScmRelease release =
                  new eu.wohlben.qits.ci.entity.CiScmRelease();
              release.id = UUID.randomUUID().toString();
              release.repoId = mirrorId;
              release.repoName = row.counterpart();
              release.version = row.version();
              release.eventId = UUID.randomUUID().toString();
              release.occurredAt = Instant.now();
              release.seenAt = Instant.now();
              scmReleases.persist(release);
            });
    String tag = "refs/tags/" + row.version();
    fakeConfig.putFile(
        mirrorId,
        tag,
        CiReleaseSlotParser.CONFIG_PATH,
        mirroredSlots(row.counterpart(), row.gated(), false, null));
    fakeConfig.putFile(
        mirrorId,
        tag,
        CiContracts.pactPath(row.counterpart(), "qits-ci-service"),
        pactOf("qits-ci-service", List.of("listRuns")));
    List<CiReleaseRequestListing.Request> requests = new java.util.ArrayList<>();
    List<String> shas = new java.util.ArrayList<>();
    for (int i = 0; i < row.folds().size(); i++) {
      Fold fold = row.folds().get(i);
      String sha = Integer.toHexString(3 + i).repeat(40);
      shas.add(sha);
      if (fold.releaseYml() != null) {
        fakeConfig.putFile(mirrorId, sha, CiReleaseSlotParser.CONFIG_PATH, fold.releaseYml());
      }
      fakeConfig.putFile(
          mirrorId,
          sha,
          CiContracts.pactPath(row.counterpart(), "qits-ci-service"),
          pactOf("qits-ci-service", List.of("listRuns")));
      if (fold.toggles() != null) {
        fakeConfig.putFile(
            mirrorId,
            sha,
            CiContracts.pactPath(row.counterpart(), TOGGLES),
            pactOf(TOGGLES, fold.toggles()));
      }
      requests.add(request(fold.label(), fold.state(), sha));
    }
    fakeReleaseRequests.set(requests.toArray(CiReleaseRequestListing.Request[]::new));
    boolean gatedToggles = !row.gatedToggles().isEmpty();
    CiContracts contracts =
        new CiReleaseSlotParser()
            .parse(
                CiReleaseSlotParser.CONFIG_PATH,
                mirroredSlots(row.gated(), row.counterpart(), gatedToggles, null))
            .contracts();
    fakeConfig.putFile(
        gatedId,
        GATED_FOLD,
        CiContracts.pactPath(row.gated(), "qits-ci-service"),
        pactOf("qits-ci-service", List.of("listRuns")));
    if (gatedToggles) {
      fakeConfig.putFile(
          gatedId,
          GATED_FOLD,
          CiContracts.pactPath(row.gated(), TOGGLES),
          pactOf(TOGGLES, row.gatedToggles()));
    }
    CiPactParityInputs.Inputs inputs =
        pactParityInputs.load(CiRepoRef.of(gatedId, "qits", row.gated()), GATED_FOLD, contracts);
    assertNull(inputs.unreachable(), row.name() + ": " + inputs.unreachable());
    return new Outcome(
        CiPactParity.check(inputs.gated(), inputs.counterpart()), mirrorId, shas);
  }

  @Test
  public void theToggleDeadlockOfQits2732IsReadFromEachOpenFoldsOwnReleaseYml() {
    String accessDeclaresToggles = mirroredSlots(ACCESS, LANDING_APP, true, null);
    String landingDeclaresToggles = mirroredSlots(LANDING_APP, ACCESS, true, null);
    List<Row> table =
        List.of(
            new Row(
                "1 landing rr-310 against the CLI's REJECTED rr-265, which adds the provider",
                LANDING_APP,
                TOGGLE_OPS,
                ACCESS,
                "2026.1126.180400",
                List.of(
                    new Fold(
                        "qits-platform-access-monorepo-rr-265",
                        "REJECTED",
                        accessDeclaresToggles,
                        TOGGLE_OPS)),
                null,
                null),
            new Row(
                "2 the mirror image: the CLI rr-265 against landing rr-309 and rr-310",
                ACCESS,
                TOGGLE_OPS,
                LANDING_APP,
                "2026.1127.94826",
                List.of(
                    new Fold(
                        "qits-landing-app-rr-309",
                        "PENDING",
                        mirroredSlots(LANDING_APP, ACCESS, false, null),
                        null),
                    new Fold(
                        "qits-landing-app-rr-310", "REJECTED", landingDeclaresToggles, TOGGLE_OPS)),
                null,
                null),
            new Row(
                "3 the open fold makes two of the three",
                LANDING_APP,
                TOGGLE_OPS,
                ACCESS,
                "2026.1126.180400",
                List.of(
                    new Fold(
                        "qits-platform-access-monorepo-rr-265",
                        "REJECTED",
                        accessDeclaresToggles,
                        List.of("getToggle", "getToggles"))),
                List.of("putToggleRules"),
                "open release requests qits-platform-access-monorepo-rr-265;"),
            new Row(
                "4 a withdrawn request offers nothing",
                LANDING_APP,
                TOGGLE_OPS,
                ACCESS,
                "2026.1126.180400",
                List.of(
                    new Fold(
                        "qits-platform-access-monorepo-rr-265",
                        "WITHDRAWN",
                        accessDeclaresToggles,
                        TOGGLE_OPS)),
                TOGGLE_OPS,
                "open release requests none;"),
            new Row(
                "5 an open fold whose release.yml does not parse is read at the release's paths",
                LANDING_APP,
                TOGGLE_OPS,
                ACCESS,
                "2026.1126.180400",
                List.of(
                    new Fold(
                        "qits-platform-access-monorepo-rr-265", "PENDING", UNPARSEABLE, TOGGLE_OPS)),
                TOGGLE_OPS,
                "open release requests qits-platform-access-monorepo-rr-265;"),
            new Row(
                "6 an open fold's exclusion admits nothing",
                LANDING_APP,
                TOGGLE_OPS,
                ACCESS,
                "2026.1126.180400",
                List.of(
                    new Fold(
                        "qits-platform-access-monorepo-rr-265",
                        "PENDING",
                        mirroredSlots(
                            ACCESS,
                            LANDING_APP,
                            false,
                            "      " + TOGGLES + ": \"the CLI has no toggles\"\n"),
                        null)),
                TOGGLE_OPS,
                null),
            new Row(
                "7 the counterpart's unreleased operations are never demanded",
                LANDING_APP,
                List.of(),
                ACCESS,
                "2026.1126.180400",
                List.of(
                    new Fold(
                        "qits-platform-access-monorepo-rr-265",
                        "PENDING",
                        accessDeclaresToggles,
                        TOGGLE_OPS)),
                null,
                null));

    for (Row row : table) {
      Outcome outcome = check(row);
      String refusal = outcome.verdict().refusal();
      if (row.refused() == null) {
        assertNull(refusal, row.name() + ": " + refusal);
      } else {
        assertNotNull(refusal, row.name());
        for (String operationId : TOGGLE_OPS) {
          String line =
              TOGGLES
                  + " "
                  + operationId
                  + ": made by "
                  + row.gated()
                  + ", not by "
                  + row.counterpart()
                  + " and not excluded";
          assertEquals(
              row.refused().contains(operationId), refusal.contains(line), row.name() + ": " + refusal);
        }
        assertFalse(refusal.contains("does not parse"), row.name() + ": " + refusal);
        if (row.lookedFor() != null) {
          assertTrue(refusal.contains(row.lookedFor()), row.name() + ": " + refusal);
        }
      }
      List<String> reads = fakeConfig.fileReads();
      String fold = outcome.mirrorId() + "@" + outcome.foldShas().get(outcome.foldShas().size() - 1);
      if (row.name().startsWith("1 ")) {
        assertTrue(
            reads.contains(fold + "/" + CiReleaseSlotParser.CONFIG_PATH),
            "the fold's own release.yml is read: " + reads);
        assertTrue(
            reads.contains(fold + "/" + CiContracts.pactPath(ACCESS, TOGGLES)),
            "the fold's new pact is read at the fold: " + reads);
      }
      if (row.name().startsWith("4 ")) {
        assertFalse(
            reads.stream().anyMatch(read -> read.startsWith(fold)),
            "a withdrawn request's fold is never read: " + reads);
      }
    }
  }

  @Test
  public void anUnreadableOpenFoldReleaseYmlRecordsNoQaRunAndLeavesTheEventOwed() throws Exception {
    String mirrorId = seedMirror(new String[] {"listRuns"}, new String[] {"listRuns"});
    fakeConfig.putFileUnreachable(mirrorId, OPEN_FOLD, CiReleaseSlotParser.CONFIG_PATH);
    fakeReleaseRequests.set(request("qits-mirror-app-rr-7", "READY", OPEN_FOLD));

    CiEventTriggerService.Arrival arrival = releaseRequest();
    deliverThroughTheLedger(arrival);

    assertEquals(List.of(), runService.runsFor(repoId), "nothing was learned, so nothing ran");
    assertTrue(stillOwed(arrival.eventId()), "owed, so a sweep asks qits-projects again");
  }
}
