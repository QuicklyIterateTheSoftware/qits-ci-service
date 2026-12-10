package eu.wohlben.qits.ci.contracts;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.ci.control.CiAutomationComposer;
import eu.wohlben.qits.ci.control.CiDaemonPins;
import eu.wohlben.qits.ci.control.CiEventTriggerService;
import eu.wohlben.qits.ci.control.CiRepoRef;
import eu.wohlben.qits.ci.control.CiRunService;
import eu.wohlben.qits.ci.control.CiScreenshotRecords;
import eu.wohlben.qits.ci.control.CiSlot;
import eu.wohlben.qits.ci.control.PlatformPipelineSwitch;
import eu.wohlben.qits.ci.daemonhost.CiStepRelay;
import eu.wohlben.qits.ci.entity.CiReleaseAnnouncement;
import eu.wohlben.qits.ci.entity.CiReport;
import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiRunPhase;
import eu.wohlben.qits.ci.entity.CiRunStatus;
import eu.wohlben.qits.ci.entity.CiScmRelease;
import eu.wohlben.qits.ci.entity.CiStep;
import eu.wohlben.qits.ci.entity.CiStepStatus;
import eu.wohlben.qits.ci.entity.CiTriggerType;
import eu.wohlben.qits.ci.dto.CiScreenshotRecordSubmission;
import eu.wohlben.qits.ci.entity.ExpectedStepDurations;
import eu.wohlben.qits.ci.entity.StepImages;
import eu.wohlben.qits.ci.githost.FakeGitHostRepoListing;
import eu.wohlben.qits.ci.githost.StubGitHost;
import eu.wohlben.qits.ci.idp.RunCommissions;
import eu.wohlben.qits.ci.idp.ScriptedRunTokens;
import eu.wohlben.qits.ci.persistence.CiReleaseAnnouncementRepository;
import eu.wohlben.qits.ci.persistence.CiReportRepository;
import eu.wohlben.qits.ci.persistence.CiRunRepository;
import eu.wohlben.qits.ci.persistence.CiScmReleaseRepository;
import eu.wohlben.qits.ci.persistence.CiScreenshotRecordContentRepository;
import eu.wohlben.qits.ci.persistence.CiScreenshotRecordRepository;
import eu.wohlben.qits.ci.persistence.CiStepRepository;
import eu.wohlben.qits.ci.registry.StagedImagePins;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * <b>The provider states qits-ci answers for</b> (epic qits-112, ticket qits-1149): a state name → a
 * setup that seeds rows and returns the state's parameters.
 *
 * <p>Two callers. {@link GoldenMasterRecordingTest} runs a state before it records each operation
 * that names it, and {@link ConsumerPactVerificationTest}'s {@code @State} methods delegate here.
 *
 * <p><b>The ids are fixed, and each one is already its frozen form</b> ({@link Freezer#frozenId}).
 * A consumer asks {@code GET /ci/api/runs?repositoryId=<id>} with the id the golden master recorded,
 * as a literal query value: a query cannot carry a provider-state expression. So the state must
 * seed that exact repository. The params are numbered in sorted-key order, the order the recorder
 * seeds the {@link Freezer} in, so freezing changes none of them ({@link #ids}).
 *
 * <p><b>A state removes what it wrote again</b> ({@link #cleanUp}): the suite shares one database,
 * and a {@code RUNNING} row left behind would show in every other class's queue. That includes what
 * the recorded call itself wrote — a retry's run — so the clean-up goes by repository, not only by
 * seeded id.
 *
 * <p><b>Test seams a state arms, and disarms in {@link #cleanUp}</b>: {@link ContractCandidateRepos}
 * (the trigger reads only the state's repository), {@link ContractBearers} (a consumer's bearer
 * becomes the machine identity the door judges) and {@link ScriptedRunTokens} behind {@link
 * RunCommissions} — the last through {@code QuarkusMock}, which holds for the test method the state
 * runs in.
 */
@ApplicationScoped
public class ProviderStates {

  public static final String A_REPOSITORY_WITH_THE_RUNS_OF_A_RELEASE_REQUEST =
      "a repository with the runs of a release request";

  public static final String A_RUN_WITH_REPORTS_FAILING_TESTS_AND_COVERAGE =
      "a run with reports: failing tests and coverage";

  public static final String A_GREEN_RELEASE_RUN = "a green release run";

  public static final String A_FAILED_RUN_THAT_RETRIES_ANOTHER =
      "a failed run that retries another";

  public static final String A_RUNNING_RUN = "a running run";

  public static final String A_REPOSITORY_WHOSE_RELEASE_RECIPE_SELECTS_SCM_RELEASE =
      "a repository whose release recipe selects SCMRelease";

  public static final String THE_MACHINE_GATE_IS_ON = "the machine gate is on";

  /**
   * One run running and one waiting: the queue {@code /ci/api/runs/queue} answers. It replaced
   * {@code runners with free slots} (epic qits-1481): a run is a CI lease, and the queue carries no
   * runners any more.
   */
  public static final String A_RUN_QUEUE_WITH_A_RUN_WAITING = "a run queue with a run waiting";

  public static final String A_PINNED_DAEMON = "a pinned daemon";

  public static final String A_RELEASED_VERSION_WITH_ARTIFACT_DECISIONS =
      "a released version with artifact decisions";

  public static final String A_RELEASE_REQUEST_WITH_RUNS_IN_FLIGHT =
      "a release request with runs in flight";

  public static final String A_RELEASE_REQUEST_WHOSE_QA_RUN_FAILED =
      "a release request whose QA run failed";

  public static final String A_REPOSITORY_THAT_DECLARES_A_RELEASE_PHASE =
      "a repository that declares a release phase";

  public static final String A_COMMIT_WITH_A_RUN_IN_FLIGHT = "a commit with a run in flight";

  public static final String A_RELEASE_RUN_WHOSE_GATE_RUN_HAS_REPORTS =
      "a release run whose gate run has reports";

  public static final String NO_RUN_WITH_THE_GIVEN_ID = "no run with the given id";

  public static final String A_FAILED_RUN_RETRIED_AUTOMATICALLY =
      "a failed run retried automatically";

  public static final String A_FAILED_RUN_AWAITING_A_DEFERRED_RETRY =
      "a failed run awaiting a deferred retry";

  public static final String A_RELEASE_REQUEST_WITH_QA_RUNS_IN_FLIGHT =
      "a release request with QA runs in flight";

  public static final String NO_CANDIDATE_REPOSITORY_CAN_BE_READ =
      "no candidate repository can be read";

  public static final String A_REPOSITORY_WITH_NO_PIPELINE_FOR_THE_EVENT =
      "a repository with no pipeline for the event";

  public static final String A_REPOSITORY_A_MAINTENANCE_BUMP_TARGETS =
      "a repository a maintenance bump targets";

  public static final String A_REPOSITORY_WITH_A_RELEASE_REQUEST_AUTOMATION_PLATFORM_PIPELINE =
      "a repository with a ReleaseRequestAutomation platform pipeline";

  public static final String A_REPOSITORY_WITH_RUNS_TO_FIND_BY_THE_START_OF_AN_ID =
      "a repository with runs to find by the start of an id";

  public static final String A_REPOSITORY_WITH_ITS_30_MOST_RECENT_RUNS =
      "a repository with its 30 most recent runs";

  public static final String A_FAILED_QA_RUN_WITH_STALE_OUTPUTS =
      "a failed qa run with stale outputs";

  /**
   * One repository whose newest run is a finished (SUCCESS) run on {@code main} — what {@code GET
   * /ci/api/repositories}, {@code GET /ci/api/repositories/summary} and {@code GET
   * /ci/api/runs/finished} each answer with (qits-1922).
   */
  public static final String A_REPOSITORY_WITH_A_FINISHED_RUN = "a repository with a finished run";

  /**
   * Four repositories of one project with runs: what qits-landing-app's {@code projects/:slug/ci}
   * page reads, {@code GET /ci/api/repositories/summary} and {@code GET /ci/api/runs/active}
   * (qits-2314). The project and repository ids are the ones qits-projects' golden master state
   * {@code a project with 3 repositories} records, with the same repository names, so the page joins
   * the two answers row by row.
   */
  public static final String A_PROJECT_WHOSE_REPOSITORIES_HAVE_RUNS =
      "a project whose repositories have runs";

  /** No run seeded: the same two reads answering empty lists (qits-2314). */
  public static final String NO_RUNS_RECORDED = "no runs recorded";

  /**
   * Runs only of repositories that are not {@link #A_PROJECT_WHOSE_REPOSITORIES_HAVE_RUNS}' ids:
   * qits-landing-app's empty {@code projects/:slug/ci} page, recorded with non-empty lists so a
   * consumer's pact can type-match them (qits-2314).
   */
  public static final String RUNS_ONLY_OF_REPOSITORIES_OUTSIDE_THE_PROJECT =
      "runs only of repositories outside the project";

  /**
   * One repository's run history: what qits-landing-app's {@code projects/:slug/ci/:repo} page
   * reads, {@code GET /ci/api/runs?repositoryId=…&limit=100} (qits-2320). The {@code repositoryId}
   * is {@code …0005}, the id qits-projects' golden master state {@code a project with 3
   * repositories} gives {@code contract-service}, and the runs carry that name, so the page joins
   * the answer with qits-projects' repository.
   */
  public static final String A_REPOSITORY_OF_THE_PROJECT_WITH_A_RUN_HISTORY =
      "a repository of the project with a run history";

  /**
   * The same repository with no run: the same read answering an empty list (qits-2320). The state
   * clears the repository's runs itself, so the empty answer holds against a shared database.
   */
  public static final String A_REPOSITORY_OF_THE_PROJECT_WITH_NO_RUNS =
      "a repository of the project with no runs";

  /**
   * The repository both qits-2320 states are about: qits-projects' {@code contract-service} in
   * {@code a project with 3 repositories}.
   */
  private static final String HISTORY_REPOSITORY_ID = Freezer.frozenId(5);

  /**
   * One finished run of {@code contract-service} (qits-2321), read whole by qits-landing-app's run
   * page: {@code GET /ci/api/runs/{runId}}, its reports, and a retry of it. A {@code FAILED} QA run
   * of a release request, composed from a packaged archetype, that is itself qits-ci's automatic
   * retry of an earlier run and whose last step the out-of-memory killer ended with {@code 137}.
   * {@code repositoryId} is {@link #HISTORY_REPOSITORY_ID}, so the page joins it with qits-projects'
   * repository.
   */
  public static final String A_FINISHED_RUN_OF_THE_PROJECT = "a finished run of the project";

  /**
   * One run of {@code contract-service} in flight (qits-2321): a release run continued in its gate
   * run's held CI slot, one step finished and the next one live, with its prediction — read by
   * {@code GET /ci/api/runs/{runId}} and stopped by {@code POST /ci/api/runs/{runId}/cancel}.
   */
  public static final String A_RUNNING_RUN_OF_THE_PROJECT = "a running run of the project";

  /**
   * One run of {@code contract-service} waiting in the queue behind a run in flight and another
   * queued one (qits-2321): its {@code queuePosition} and both ETAs, read by {@code GET
   * /ci/api/runs/{runId}}.
   */
  public static final String A_QUEUED_RUN_OF_THE_PROJECT = "a queued run of the project";

  /**
   * A QA run of release request {@code contract-rr} (branch {@code release/contract-rr}), RUNNING,
   * holding a ci-run token (the {@code authorization} param) and a pinned ci-slot digest. The same
   * request's screenshot-baselines automation ({@code writerRunId}, baseRef {@code
   * release/contract-rr}) recorded {@code key} at the QA run's commit, so the read needs no git host:
   * 2 references and 1 file (qits-3449).
   */
  public static final String A_RUNNING_QA_RUN_WITH_A_SCREENSHOT_RECORD =
      "a running release request QA run with a screenshot record";

  /** The same run with no screenshot record for {@code key}: GET 404 (qits-3449). */
  public static final String A_RUNNING_QA_RUN_WITH_NO_SCREENSHOT_RECORD =
      "a running release request QA run with no screenshot record";

  /**
   * A RUNNING screenshot-baselines automation run of release request {@code contract-rr} (baseRef
   * {@code release/contract-rr}), with a ci-run token and a pinned ci-slot digest, and no screenshot
   * record for {@code key}: PUT 200 (qits-3449). Only such a run may write.
   */
  public static final String A_RUNNING_SCREENSHOT_BASELINES_AUTOMATION_WITH_NO_SCREENSHOT_RECORD =
      "a running screenshot-baselines automation run with no screenshot record";

  /** The release request both screenshot states' runs belong to. */
  static final String SCREENSHOT_RELEASE_BRANCH = "release/contract-rr";

  /** The sources tree and script both screenshot record states' key is derived from. */
  static final String SCREENSHOT_TREE = "c".repeat(40);

  static final String SCREENSHOT_SCRIPT = "d".repeat(64);

  /** The sources key both screenshot record states use: 811f406e…ff7e8. */
  static final String SCREENSHOT_KEY =
      CiScreenshotRecords.keyOf(SCREENSHOT_TREE, SCREENSHOT_SCRIPT);

  /** The ci-slot digest both screenshot record states' runs pinned. */
  static final String SCREENSHOT_RENDERER =
      "registry.qits.example.test/qits/build-images/ci-slot@sha256:" + "b".repeat(64);

  /** The record the screenshot record state holds, and the body the PUT recordings send. */
  static final CiScreenshotRecordSubmission SCREENSHOT_RECORD =
      new CiScreenshotRecordSubmission(
          SCREENSHOT_TREE,
          SCREENSHOT_SCRIPT,
          List.of(
              new CiScreenshotRecordSubmission.Reference(
                  ".baselines/src/app/home/__screenshots__/home.spec.ts/home-desktop.png.ref",
                  "1".repeat(64),
                  48213),
              new CiScreenshotRecordSubmission.Reference(
                  ".baselines/src/app/home/__screenshots__/home.spec.ts/home-mobile.png.ref",
                  "2".repeat(64),
                  20117)),
          List.of(
              new CiScreenshotRecordSubmission.File(
                  "src/testing/browser/routes.json", "eyJyb3V0ZXMiOlsiLyJdfQ==")));

  /** The automation kind the ReleaseRequestAutomation state names: a packaged kind file. */
  static final String AUTOMATION_KIND = "entity-diagram";

  /** When the seeded runs were accepted: a fixed base, a minute apart per run. */
  private static final Instant SEEDED_AT = Instant.parse("2026-01-01T00:00:00Z");

  /** The released version the git-backed states tag, and the version their payloads name. */
  static final String VERSION = "2026.1001.1";

  /** The bearer a run's ci-run token is presented as, and its subject. */
  static final String RUN_BEARER = "Bearer qits_tok_contract-ci-run";

  static final String RUN_SUBJECT = "tok-ci-run-contract";

  /** A bearer no idp issued — what the machine gate's state refuses. */
  static final String JUNK_BEARER = "Bearer not-a-token-any-idp-issued";

  /**
   * What a state hands back.
   *
   * @param params the state's parameters, keys sorted — what a pact {@code @State} method returns.
   *     A UUID's frozen number in a param — the whole value or embedded in it — is sticky to the
   *     committed {@code golden-masters/index.json} ({@link Freezer#seed(Map, Map)}): adding or
   *     removing a param never renumbers the others
   * @param uniqueTokens strings the answer holds that differ per build — frozen to {@code frozen-token-N} (the
   *     daemon pin's version, which every dependency bump moves)
   */
  public record Setup(Map<String, String> params, List<String> uniqueTokens) {}

  @Inject CiRunRepository runs;

  @Inject CiStepRepository steps;

  @Inject CiReportRepository reports;

  @Inject CiScmReleaseRepository scmReleases;

  @Inject CiScreenshotRecords screenshotRecords;

  @Inject CiScreenshotRecordRepository screenshotRecordRows;

  @Inject CiScreenshotRecordContentRepository screenshotContents;

  @Inject CiReleaseAnnouncementRepository announcements;

  @Inject CiStepRelay relay;

  @Inject ContractCandidateRepos candidates;

  @Inject ContractBearers bearers;

  @Inject FakeGitHostRepoListing gitHostListing;

  @Inject CiDaemonPins daemonPins;

  @Inject ObjectMapper json;

  /** Whose platform pipelines the maintenance-bump state arms, and {@link #cleanUp} disarms. */
  @Inject CiEventTriggerService triggers;

  private final Map<String, Supplier<Setup>> states = new LinkedHashMap<>();

  /** Run ids the states wrote, removed again by {@link #cleanUp()} with their steps and reports. */
  private final List<String> seededRuns = new ArrayList<>();

  /** Repositories the states wrote runs for: every run of theirs goes, the recorded call's too. */
  private final List<String> seededRepos = new ArrayList<>();

  /** Release rows the states wrote, removed again by {@link #cleanUp()}. */
  private final List<String> seededReleases = new ArrayList<>();

  /** Whether a state armed the platform pipelines, disarmed again by {@link #cleanUp()}. */
  private boolean platformPipelinesArmed;

  public ProviderStates() {
    states.put(
        A_REPOSITORY_WITH_THE_RUNS_OF_A_RELEASE_REQUEST, this::aRepositoryWithTheRunsOfARequest);
    states.put(
        A_RUN_WITH_REPORTS_FAILING_TESTS_AND_COVERAGE, this::aRunWithReportsFailingTestsAndCoverage);
    states.put(A_GREEN_RELEASE_RUN, this::aGreenReleaseRun);
    states.put(A_FAILED_RUN_THAT_RETRIES_ANOTHER, this::aFailedRunThatRetriesAnother);
    states.put(A_RUNNING_RUN, this::aRunningRun);
    states.put(
        A_REPOSITORY_WHOSE_RELEASE_RECIPE_SELECTS_SCM_RELEASE,
        this::aRepositoryWhoseReleaseRecipeSelectsScmRelease);
    states.put(THE_MACHINE_GATE_IS_ON, this::theMachineGateIsOn);
    states.put(A_RUN_QUEUE_WITH_A_RUN_WAITING, this::aRunQueueWithARunWaiting);
    states.put(A_PINNED_DAEMON, this::aPinnedDaemon);
    states.put(
        A_RELEASED_VERSION_WITH_ARTIFACT_DECISIONS, this::aReleasedVersionWithArtifactDecisions);
    states.put(A_RELEASE_REQUEST_WITH_RUNS_IN_FLIGHT, this::aReleaseRequestWithRunsInFlight);
    states.put(A_RELEASE_REQUEST_WHOSE_QA_RUN_FAILED, this::aReleaseRequestWhoseQaRunFailed);
    states.put(
        A_REPOSITORY_THAT_DECLARES_A_RELEASE_PHASE, this::aRepositoryThatDeclaresAReleasePhase);
    states.put(A_COMMIT_WITH_A_RUN_IN_FLIGHT, this::aCommitWithARunInFlight);
    states.put(A_RELEASE_RUN_WHOSE_GATE_RUN_HAS_REPORTS, this::aReleaseRunWhoseGateRunHasReports);
    states.put(NO_RUN_WITH_THE_GIVEN_ID, this::noRunWithTheGivenId);
    states.put(A_FAILED_RUN_RETRIED_AUTOMATICALLY, this::aFailedRunRetriedAutomatically);
    states.put(A_FAILED_RUN_AWAITING_A_DEFERRED_RETRY, this::aFailedRunAwaitingADeferredRetry);
    states.put(A_RELEASE_REQUEST_WITH_QA_RUNS_IN_FLIGHT, this::aReleaseRequestWithRunsInFlight);
    states.put(NO_CANDIDATE_REPOSITORY_CAN_BE_READ, this::noCandidateRepositoryCanBeRead);
    states.put(
        A_REPOSITORY_WITH_NO_PIPELINE_FOR_THE_EVENT, this::aRepositoryWithNoPipelineForTheEvent);
    states.put(A_REPOSITORY_A_MAINTENANCE_BUMP_TARGETS, this::aRepositoryAMaintenanceBumpTargets);
    states.put(
        A_REPOSITORY_WITH_A_RELEASE_REQUEST_AUTOMATION_PLATFORM_PIPELINE,
        this::aRepositoryWithAReleaseRequestAutomationPlatformPipeline);
    states.put(
        A_REPOSITORY_WITH_RUNS_TO_FIND_BY_THE_START_OF_AN_ID, this::aRepositoryWithFinishedQaRuns);
    states.put(A_REPOSITORY_WITH_ITS_30_MOST_RECENT_RUNS, this::aRepositoryWithFinishedQaRuns);
    states.put(A_FAILED_QA_RUN_WITH_STALE_OUTPUTS, this::aFailedQaRunWithStaleOutputs);
    states.put(A_REPOSITORY_WITH_A_FINISHED_RUN, this::aRepositoryWithAFinishedRun);
    states.put(A_PROJECT_WHOSE_REPOSITORIES_HAVE_RUNS, this::aProjectWhoseRepositoriesHaveRuns);
    states.put(NO_RUNS_RECORDED, this::noRunsRecorded);
    states.put(
        RUNS_ONLY_OF_REPOSITORIES_OUTSIDE_THE_PROJECT,
        this::runsOnlyOfRepositoriesOutsideTheProject);
    states.put(
        A_REPOSITORY_OF_THE_PROJECT_WITH_A_RUN_HISTORY,
        this::aRepositoryOfTheProjectWithARunHistory);
    states.put(
        A_REPOSITORY_OF_THE_PROJECT_WITH_NO_RUNS, this::aRepositoryOfTheProjectWithNoRuns);
    states.put(A_FINISHED_RUN_OF_THE_PROJECT, this::aFinishedRunOfTheProject);
    states.put(A_RUNNING_RUN_OF_THE_PROJECT, this::aRunningRunOfTheProject);
    states.put(A_QUEUED_RUN_OF_THE_PROJECT, this::aQueuedRunOfTheProject);
    states.put(
        A_RUNNING_QA_RUN_WITH_A_SCREENSHOT_RECORD, this::aRunningQaRunWithAScreenshotRecord);
    states.put(
        A_RUNNING_QA_RUN_WITH_NO_SCREENSHOT_RECORD, this::aRunningQaRunWithNoScreenshotRecord);
    states.put(
        A_RUNNING_SCREENSHOT_BASELINES_AUTOMATION_WITH_NO_SCREENSHOT_RECORD,
        this::aRunningScreenshotBaselinesAutomationWithNoScreenshotRecord);
  }

  /** Every state name this provider answers for. */
  public Set<String> names() {
    return Collections.unmodifiableSet(states.keySet());
  }

  /** Runs the named state; an unknown name is a programming error, not an empty state. */
  public Setup setUp(String state) {
    Supplier<Setup> setup = states.get(state);
    if (setup == null) {
      throw new IllegalArgumentException(
          "No provider state '" + state + "' — this provider answers for " + states.keySet());
    }
    return setup.get();
  }

  /** {@link #setUp} for a pact {@code @State} method, which returns only the params. */
  public Map<String, String> params(String state) {
    return setUp(state).params();
  }

  /**
   * Removes what the states wrote and disarms the seams they armed. Callers run this after each
   * recording or verification.
   */
  public void cleanUp() {
    List<String> ids = List.copyOf(seededRuns);
    List<String> repos = List.copyOf(seededRepos);
    List<String> releases = List.copyOf(seededReleases);
    seededRuns.clear();
    seededRepos.clear();
    seededReleases.clear();
    ids.forEach(relay::drop);
    candidates.unpin();
    bearers.reset();
    gitHostListing.set();
    if (platformPipelinesArmed) {
      PlatformPipelineSwitch.set(triggers, false);
      platformPipelinesArmed = false;
    }
    if (ids.isEmpty() && repos.isEmpty() && releases.isEmpty()) {
      return;
    }
    QuarkusTransaction.requiringNew().run(() -> remove(ids, repos, releases));
  }

  /** Deletes the rows; joins the caller's transaction. */
  private void remove(List<String> runIds, List<String> repoIds, List<String> releaseIds) {
    List<String> all = new ArrayList<>(runIds);
    if (!repoIds.isEmpty()) {
      runs.list("repoId in ?1", repoIds).forEach(run -> all.add(run.id));
      announcements.delete("repoId in ?1", repoIds);
    }
    if (!all.isEmpty()) {
      steps.delete("runId in ?1", all);
      reports.delete("runId in ?1", all);
      if (screenshotRecordRows.deleteByRuns(all) > 0) {
        screenshotContents.deleteUnused();
      }
      runs.delete("id in ?1", all);
    }
    if (!releaseIds.isEmpty()) {
      scmReleases.delete("id in ?1", releaseIds);
    }
  }

  /**
   * The state's slug: the name lower-cased, every run of non-alphanumeric characters replaced by
   * {@code -}. It names the state's directory under {@code golden-masters/}.
   */
  public static String slug(String state) {
    return state.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
  }

  /**
   * The params, each id-valued key given the frozen id the recorder would give it: the keys sorted,
   * the id keys numbered in that order from 1. The other values stay as given. A fixed value that is
   * itself a UUID takes its place in that numbering, as the recorder's {@link Freezer} numbers it,
   * so it must be the frozen id of its position — which is how a state pins one param to an id
   * another provider's golden master records.
   */
  private static Map<String, String> ids(Map<String, String> fixed, String... idKeys) {
    Map<String, String> params = new TreeMap<>(fixed);
    for (String key : idKeys) {
      params.put(key, null);
    }
    int n = 0;
    for (Map.Entry<String, String> entry : params.entrySet()) {
      if (entry.getValue() == null) {
        entry.setValue(Freezer.frozenId(++n));
      } else if (Freezer.UUID.matcher(entry.getValue()).matches()
          && !entry.getValue().equals(Freezer.frozenId(++n))) {
        throw new IllegalStateException(
            entry.getKey() + " is fixed to " + entry.getValue() + ", but sorts to " + n);
      }
    }
    return params;
  }

  private static Setup setup(Map<String, String> params, String... uniqueTokens) {
    return new Setup(Collections.unmodifiableMap(params), List.of(uniqueTokens));
  }

  // --- the states ------------------------------------------------------------------------------

  /**
   * One repository with five runs, newest first as the listing answers:
   *
   * <ol>
   *   <li>an automation run on {@code main} ({@code ReleaseRequestAutomation}), succeeded. It names
   *       no request: the request names it;
   *   <li>the request's release run ({@code SCMRelease}, phase {@code RELEASE}), running;
   *   <li>the request's third QA run (phase {@code RELEASE_REQUEST}), succeeded;
   *   <li>its second QA run, cancelled — a newer fold superseded it;
   *   <li>its first QA run, failed.
   * </ol>
   *
   * <p>Every request run names the request by {@code releaseRequestId} and by its logical id,
   * {@code releaseRequestQualifiedId}. Together they show every
   * status the release request page draws: running, succeeded, failed and cancelled.
   */
  private Setup aRepositoryWithTheRunsOfARequest() {
    // Sorted-key order, so each id is the frozen form the recorder would give it.
    Map<String, String> params = new TreeMap<>();
    params.put("automationRunId", Freezer.frozenId(1));
    params.put("qaCancelledRunId", Freezer.frozenId(2));
    params.put("qaFailedRunId", Freezer.frozenId(3));
    params.put("qaSucceededRunId", Freezer.frozenId(4));
    params.put("releaseRequestId", Freezer.frozenId(5));
    params.put("releaseRunId", Freezer.frozenId(6));
    params.put("repositoryId", Freezer.frozenId(7));
    String repo = params.get("repositoryId");
    String request = params.get("releaseRequestId");
    String backing = "release/" + request;

    List<CiRun> seeded = new ArrayList<>();
    CiRun failed = run(params.get("qaFailedRunId"), repo, backing, 1, CiRunStatus.FAILED);
    qa(failed, request);
    seeded.add(failed);

    CiRun cancelled = run(params.get("qaCancelledRunId"), repo, backing, 2, CiRunStatus.CANCELLED);
    qa(cancelled, request);
    cancelled.cancellationReason = "superseded by a newer fold of the request";
    seeded.add(cancelled);

    CiRun succeeded = run(params.get("qaSucceededRunId"), repo, backing, 3, CiRunStatus.SUCCESS);
    qa(succeeded, request);
    seeded.add(succeeded);

    CiRun release =
        run(params.get("releaseRunId"), repo, "2026.101.120000", 4, CiRunStatus.RUNNING);
    release.phase = CiRunPhase.RELEASE;
    release.releaseRequestId = request;
    release.triggerEventName = "SCMRelease";
    release.configPath = ".config/qits/release.yml";
    release.finishedAt = null;
    seeded.add(release);

    CiRun automation = run(params.get("automationRunId"), repo, "main", 5, CiRunStatus.SUCCESS);
    automation.triggerEventName = "ReleaseRequestAutomation";
    automation.configPath = ".config/qits/ci-event-automation-dependencies.yml";
    seeded.add(automation);

    // The request's logical id (qits-1158), on every run that names the request. Its branch stays
    // release/<uuid>: a request opened before the logical id existed keeps the branch it had.
    seeded.stream()
        .filter(r -> request.equals(r.releaseRequestId))
        .forEach(r -> r.releaseRequestQualifiedId = "qits-ci-service-rr-5");

    List<String> ids = seeded.stream().map(r -> r.id).toList();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              // A run a failed earlier setup left behind would collide on the fixed id.
              runs.delete("id in ?1", ids);
              seeded.forEach(runs::persist);
            });
    seededRuns.addAll(ids);
    return new Setup(Collections.unmodifiableMap(params), List.of());
  }

  /**
   * One failed QA run of a release request with three reports from its step 1, and a baseline to
   * compare with: the repository released {@code 2026.101.120000} from another request, whose QA run
   * succeeded.
   *
   * <ul>
   *   <li>{@code test-results}: 128 tests, one assertion failure in {@code
   *       eu.wohlben.qits.contract.BillingServiceTest#refundsTheFullAmount} at {@code
   *       BillingServiceTest.java:42}, and one suite.
   *   <li>{@code coverage}: 81.3% of lines (−1.2 against the baseline's 82.5%), diff coverage 60%
   *       (6 of 10 changed lines), two uncovered changed ranges in one file.
   *   <li>{@code entity-changes}: one table changed since the baseline, with its highlights.
   * </ul>
   *
   * <p>The baseline run carries a {@code test-results} report of its own, which is what a step
   * reads to compare with ({@code GET /runs/{runId}/baseline/reports/test-results}).
   *
   * <p>{@code reportId} is the test-results report, the one whose payload is recorded.
   */
  private Setup aRunWithReportsFailingTestsAndCoverage() {
    // Sorted-key order, so each id is the frozen form the recorder would give it.
    Map<String, String> params = new TreeMap<>();
    params.put("baselineRequestId", Freezer.frozenId(1));
    params.put("baselineRunId", Freezer.frozenId(2));
    params.put("coverageReportId", Freezer.frozenId(3));
    params.put("entityChangesReportId", Freezer.frozenId(4));
    params.put("releaseRequestId", Freezer.frozenId(5));
    params.put("reportId", Freezer.frozenId(6));
    params.put("repositoryId", Freezer.frozenId(7));
    params.put("runId", Freezer.frozenId(8));
    String repo = params.get("repositoryId");
    String version = "2026.101.120000";

    CiRun baselineRun =
        run(
            params.get("baselineRunId"),
            repo,
            "release/" + params.get("baselineRequestId"),
            1,
            CiRunStatus.SUCCESS);
    qa(baselineRun, params.get("baselineRequestId"));

    CiScmRelease release = new CiScmRelease();
    release.id = "contract-release-" + version;
    release.repoId = repo;
    release.repoName = "contract-service";
    release.version = version;
    release.eventId = "contract-release-event";
    release.occurredAt = SEEDED_AT.plus(Duration.ofMinutes(2));
    release.seenAt = release.occurredAt;
    release.releaseRequestId = params.get("baselineRequestId");
    release.commitSha = String.format("%040x", 2);

    CiRun run =
        run(
            params.get("runId"),
            repo,
            "release/" + params.get("releaseRequestId"),
            3,
            CiRunStatus.FAILED);
    qa(run, params.get("releaseRequestId"));

    List<CiReport> seeded =
        List.of(
            report(params.get("reportId"), run.id, "test-results", testResults(run), version,
                baselineRun.id,
                List.of(
                    highlight("bad", "1 test failed", "tests.failed", 1.0, null),
                    highlight("info", "+3 tests vs " + version, "tests.total", 128.0, 3.0))),
            report(params.get("coverageReportId"), run.id, "coverage", coverage(version), version,
                baselineRun.id,
                List.of(
                    highlight("warn", "diff coverage 60.0% (6/10 changed lines)",
                        "coverage.diff", 60.0, null),
                    highlight("info", "coverage 81.3% (-1.2)", "coverage.total", 81.3, -1.2))),
            report(params.get("entityChangesReportId"), run.id, "entity-changes",
                entityChanges(version), version, baselineRun.id,
                List.of(
                    highlight(
                        "warn", "Entities changed since " + version + ": +0 ~1 \u22120 tables",
                        "entities.tables.changed", 1.0, null),
                    highlight("warn", "Columns removed or narrowed: 1",
                        "entities.columns.narrowed", 1.0, null))),
            // The baseline's own test results, which a step compares with
            // (listRunBaselineReports). The id is no param: the freezer numbers it after them.
            report(Freezer.frozenId(9), baselineRun.id, "test-results", testResults(baselineRun),
                null, null,
                List.of(highlight("info", "128 tests", "tests.total", 128.0, null))));

    List<String> ids = List.of(baselineRun.id, run.id);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              // Rows a failed earlier setup left behind would collide on the fixed ids.
              remove(ids, List.of(), List.of(release.id));
              runs.persist(baselineRun);
              runs.persist(run);
              scmReleases.persist(release);
              seeded.forEach(reports::persist);
            });
    seededRuns.addAll(ids);
    seededReleases.add(release.id);
    return new Setup(Collections.unmodifiableMap(params), List.of());
  }

  // --- the run states (qits-1149) --------------------------------------------------------------

  /**
   * One repository whose newest run is a green release run: an {@code EVENT} run of {@code
   * .config/qits/release.yml} for {@code SCMRelease}, {@code SUCCESS}, at {@code commitSha}.
   */
  private Setup aGreenReleaseRun() {
    String sha = sha(7);
    Map<String, String> params = ids(Map.of("commitSha", sha), "runId", "repositoryId");
    CiRun release = run(
        params.get("runId"), params.get("repositoryId"), VERSION, 7, CiRunStatus.SUCCESS);
    release.commitSha = sha;
    release.phase = CiRunPhase.RELEASE;
    release.triggerEventName = "SCMRelease";
    release.configPath = ".config/qits/release.yml";
    persist(List.of(release), List.of());
    return setup(params);
  }

  /**
   * One repository whose newest run finished {@code SUCCESS} on {@code main} — the row behind
   * {@code GET /ci/api/repositories}, {@code GET /ci/api/repositories/summary} and {@code GET
   * /ci/api/runs/finished} (qits-1922).
   *
   * <p>Stamped at {@link Instant#now()} rather than at {@link #SEEDED_AT} like every other state's
   * run: {@code listFinishedNewestFirst} orders by {@code finishedAt desc}, and every other state's
   * runs sit at 2026-01-01, so a run stamped there would never be among the newest finished runs in
   * the suite's shared database once another test class has run first. {@link Freezer} freezes
   * every instant to the same placeholder regardless of its real value, so the recording stays
   * byte-identical across runs even though {@code finishedAt} is not.
   */
  private Setup aRepositoryWithAFinishedRun() {
    Map<String, String> params = ids(Map.of(), "repositoryId", "runId");
    CiRun run =
        run(params.get("runId"), params.get("repositoryId"), "main", 0, CiRunStatus.SUCCESS);
    eventPipeline(run);
    Instant now = Instant.now();
    run.createdAt = now;
    run.startedAt = now;
    run.finishedAt = now;
    persist(List.of(run), List.of());
    return setup(params);
  }

  /**
   * One project ({@code projectId}) and four of its repositories, each newest run first:
   *
   * <ol>
   *   <li>{@code repository1Id}, {@code contract-00000001-contract-00000001}: a failed run on {@code
   *       main} after a green one — {@code lastRun} and {@code lastMainRun} are the failed run;
   *   <li>{@code repository2Id}, {@code contract-daemon}: one green run on {@code main};
   *   <li>{@code repository3Id}, {@code contract-frontend}: a failed run on {@code
   *       feature/csv-export} after a green one on {@code main} — {@code lastRun} is the branch run,
   *       {@code lastMainRun} the green one;
   *   <li>{@code repository4Id}, {@code contract-service}: a run {@code RUNNING} on {@code main}
   *       after a green one — the run {@code /ci/api/runs/active} answers with.
   * </ol>
   *
   * <p>The ids are qits-projects' {@code a project with 3 repositories} ids: the param keys sort
   * project, repositories, runs, so {@link #ids} numbers the project 1 and the repositories 2 to 5,
   * which is the numbering qits-projects' recording gives them. The running run carries no steps, so
   * the queue forecast has nothing in the shared database to read for it ({@link
   * #aCommitWithARunInFlight}'s shape).
   */
  private Setup aProjectWhoseRepositoriesHaveRuns() {
    Map<String, String> params =
        ids(
            Map.of(),
            "projectId",
            "repository1Id",
            "repository2Id",
            "repository3Id",
            "repository4Id",
            "runningRunId",
            "run1FailedRunId",
            "run1GreenRunId",
            "run2GreenRunId",
            "run3BranchRunId",
            "run3GreenRunId",
            "run4GreenRunId");
    String project = params.get("projectId");
    List<CiRun> seeded = new ArrayList<>();
    seeded.add(
        projectRun(params.get("run1GreenRunId"), params.get("repository1Id"), project,
            "contract-00000001-contract-00000001", "main", 10, CiRunStatus.SUCCESS));
    seeded.add(
        projectRun(params.get("run1FailedRunId"), params.get("repository1Id"), project,
            "contract-00000001-contract-00000001", "main", 11, CiRunStatus.FAILED));
    seeded.add(
        projectRun(params.get("run2GreenRunId"), params.get("repository2Id"), project,
            "contract-daemon", "main", 12, CiRunStatus.SUCCESS));
    seeded.add(
        projectRun(params.get("run3GreenRunId"), params.get("repository3Id"), project,
            "contract-frontend", "main", 13, CiRunStatus.SUCCESS));
    seeded.add(
        projectRun(params.get("run3BranchRunId"), params.get("repository3Id"), project,
            "contract-frontend", "feature/csv-export", 14, CiRunStatus.FAILED));
    seeded.add(
        projectRun(params.get("run4GreenRunId"), params.get("repository4Id"), project,
            "contract-service", "main", 15, CiRunStatus.SUCCESS));
    CiRun running =
        projectRun(params.get("runningRunId"), params.get("repository4Id"), project,
            "contract-service", "main", 16, CiRunStatus.RUNNING);
    running.finishedAt = null;
    seeded.add(running);
    // The pipelines the repositories' release.yml name (qits-3653): the summary's archetypeName is
    // the newest composed run's. repository3's newest run, on a branch, names none.
    seeded.get(0).archetypeName = "java-service";
    seeded.get(1).archetypeName = "java-service";
    seeded.get(2).archetypeName = "daemon";
    seeded.get(3).archetypeName = "spa-frontend";
    seeded.get(5).archetypeName = "java-service";
    persist(seeded, List.of());
    return setup(params);
  }

  /** One of {@link #aProjectWhoseRepositoriesHaveRuns}' runs: the project's, under the name. */
  private static CiRun projectRun(
      String id,
      String repo,
      String project,
      String repoName,
      String branch,
      int minute,
      CiRunStatus status) {
    CiRun run = run(id, repo, branch, minute, status);
    eventPipeline(run);
    run.projectId = project;
    run.repoName = repoName;
    return run;
  }

  /**
   * Two repositories of another project, so the summary and the active runs are non-empty while no
   * row names qits-projects' {@code a project with 3 repositories} — its project {@code …0001} and
   * repositories {@code …0002} to {@code …0005}:
   *
   * <ol>
   *   <li>{@code outsideRepository1Id}, {@code outside-frontend}: a failed run on {@code
   *       feature/csv-export} ({@code branchRunId}) after a green one on {@code main} ({@code
   *       greenRunId});
   *   <li>{@code outsideRepository2Id}, {@code outside-service}: green ({@code otherGreenRunId}),
   *       failed ({@code failedRunId}), green ({@code mainRunId}) on {@code main}, then {@code
   *       runningRunId} {@code RUNNING} — the run {@code /ci/api/runs/active} answers with.
   * </ol>
   *
   * <p><b>The key names are what keeps the ids out of that range.</b> {@link #ids} and the
   * recorder's {@link Freezer} number the params in sorted-key order, so the five run keys that
   * sort before {@code outside…} take {@code …0001} to {@code …0005}, and the project and its
   * repositories {@code …0006} to {@code …0008}. Once recorded, the committed index pins those
   * numbers ({@link Freezer#seed(Map, Map)}). Renaming a key so that it sorts differently, or adding
   * a run key that sorts before {@code outside…}, changes the numbering only for a state that is
   * not committed yet — but check the recording either way.
   */
  private Setup runsOnlyOfRepositoriesOutsideTheProject() {
    Map<String, String> params =
        ids(
            Map.of(),
            "branchRunId",
            "failedRunId",
            "greenRunId",
            "mainRunId",
            "otherGreenRunId",
            "outsideProjectId",
            "outsideRepository1Id",
            "outsideRepository2Id",
            "runningRunId");
    String project = params.get("outsideProjectId");
    String frontend = params.get("outsideRepository1Id");
    String service = params.get("outsideRepository2Id");
    List<CiRun> seeded = new ArrayList<>();
    seeded.add(
        projectRun(params.get("greenRunId"), frontend, project, "outside-frontend", "main", 20,
            CiRunStatus.SUCCESS));
    seeded.add(
        projectRun(params.get("branchRunId"), frontend, project, "outside-frontend",
            "feature/csv-export", 21, CiRunStatus.FAILED));
    seeded.add(
        projectRun(params.get("otherGreenRunId"), service, project, "outside-service", "main", 22,
            CiRunStatus.SUCCESS));
    seeded.add(
        projectRun(params.get("failedRunId"), service, project, "outside-service", "main", 23,
            CiRunStatus.FAILED));
    seeded.add(
        projectRun(params.get("mainRunId"), service, project, "outside-service", "main", 24,
            CiRunStatus.SUCCESS));
    CiRun running =
        projectRun(params.get("runningRunId"), service, project, "outside-service", "main", 25,
            CiRunStatus.RUNNING);
    running.finishedAt = null;
    seeded.add(running);
    persist(seeded, List.of());
    return setup(params);
  }

  /**
   * {@code contract-service}'s run history, newest first as {@code GET /ci/api/runs} answers:
   *
   * <ol>
   *   <li>{@code runningRunId}: {@code RUNNING} on {@code main}, started, not finished;
   *   <li>{@code mainSucceededRunId}: green on {@code main};
   *   <li>{@code triggeredByPushRunId}: green on {@code main}, a historical {@code POST_RECEIVE}
   *       run — no trigger event, {@code ci-post-receive.yml};
   *   <li>{@code mainFailedRunId}: failed on {@code main};
   *   <li>{@code dedupedRunId}: {@code CANCELLED} before it started, {@code DEDUPED} by {@code
   *       mainFailedRunId}, which {@code supersededByRunId} names;
   *   <li>{@code branchFailedRunId}: failed on {@code feature/csv-export}.
   * </ol>
   *
   * <p>The event runs carry {@code SoftwareRelease} and {@code ci-event-build.yml}. <b>The key names
   * are what puts {@code repositoryId} at {@code …0005}</b>: four run keys sort before it and two
   * after, so {@link #ids} and the recorder's {@link Freezer} number it fifth. The repository's runs
   * are cleared first: the recording keeps every run naming the repository id, and the id is one
   * other states share.
   */
  private Setup aRepositoryOfTheProjectWithARunHistory() {
    Map<String, String> params =
        ids(
            Map.of("repositoryId", HISTORY_REPOSITORY_ID),
            "branchFailedRunId",
            "dedupedRunId",
            "mainFailedRunId",
            "mainSucceededRunId",
            "runningRunId",
            "triggeredByPushRunId");
    String repo = params.get("repositoryId");
    clearRuns(repo);
    List<CiRun> seeded = new ArrayList<>();
    seeded.add(
        historyRun(params.get("branchFailedRunId"), repo, "feature/csv-export", 30,
            CiRunStatus.FAILED));
    CiRun deduped =
        historyRun(params.get("dedupedRunId"), repo, "main", 31, CiRunStatus.CANCELLED);
    CiRun mainFailed =
        historyRun(params.get("mainFailedRunId"), repo, "main", 32, CiRunStatus.FAILED);
    // What CiRunService's dedupe writes: the loser never started, and settles when the winner was
    // accepted.
    deduped.startedAt = null;
    deduped.finishedAt = mainFailed.createdAt;
    deduped.cancellationReason = CiRunService.DEDUPED;
    deduped.supersededByRunId = mainFailed.id;
    seeded.add(deduped);
    seeded.add(mainFailed);
    CiRun push =
        historyRun(params.get("triggeredByPushRunId"), repo, "main", 33, CiRunStatus.SUCCESS);
    push.triggerType = CiTriggerType.POST_RECEIVE;
    push.triggerEventId = null;
    push.triggerEventName = null;
    push.triggerEventPayload = null;
    push.configPath = ".config/qits/ci-post-receive.yml";
    seeded.add(push);
    seeded.add(
        historyRun(params.get("mainSucceededRunId"), repo, "main", 34, CiRunStatus.SUCCESS));
    CiRun running =
        historyRun(params.get("runningRunId"), repo, "main", 35, CiRunStatus.RUNNING);
    running.finishedAt = null;
    seeded.add(running);
    persist(seeded, List.of());
    return setup(params);
  }

  /**
   * {@link #aRepositoryOfTheProjectWithARunHistory}'s repository with its runs cleared and nothing
   * seeded: {@code GET /ci/api/runs} answers an empty list for it.
   *
   * <p>A lone {@code repositoryId} would freeze to {@code …0001}, so the state also names the rest
   * of qits-projects' {@code a project with 3 repositories}: {@code projectId} {@code …0001} and
   * {@code repository1Id} to {@code repository3Id} {@code …0002} to {@code …0004}, which sort before
   * {@code repositoryId} and leave it {@code …0005}. Nothing is seeded under them.
   */
  private Setup aRepositoryOfTheProjectWithNoRuns() {
    Map<String, String> params =
        ids(
            Map.of("repositoryId", HISTORY_REPOSITORY_ID),
            "projectId",
            "repository1Id",
            "repository2Id",
            "repository3Id");
    clearRuns(HISTORY_REPOSITORY_ID);
    return setup(params);
  }

  /**
   * {@code contract-service}'s run {@code runId}, finished {@code FAILED} with every field the run
   * page draws set (qits-2321): a QA run ({@code RELEASE_REQUEST}) of {@code releaseRequestId}
   * ({@code contract-service-rr-7}) on its backing branch, composed from {@code release.yml} with
   * the packaged {@code java-service} archetype, run in lease {@code leaseId} on target {@code
   * targetId} by a pinned daemon. It is qits-ci's automatic retry ({@code retryReason}, so {@code
   * autoRetry}) of {@code originalRunId}, whose only step lost its lease container. Three named
   * steps:
   *
   * <ol>
   *   <li>{@code build}: {@code SUCCESS}, exit 0, its output a kept tail starting with {@link
   *       CiRunService#TRUNCATION_MARKER};
   *   <li>{@code unit tests}: {@code SUCCESS}, exit 0, ANSI-coloured {@code PASS} lines, and the
   *       {@code test-results} report {@code reportId} it submitted;
   *   <li>{@code integration tests}: {@code FAILED}, exit 137, ANSI-coloured {@code PASS}/{@code
   *       FAIL} lines and the bracketed out-of-memory line — the run's {@code oomKills} is 1, its
   *       {@code oomScope} {@code LEASE}.
   * </ol>
   *
   * <p>Its stored pipeline replays as it is (the stub git host holds no {@code release.yml} to
   * re-compose from), so {@code retryRun} answers 202 with a new {@code QUEUED} run. <b>The key names
   * put {@code repositoryId} at {@code …0005}</b>, as {@link #aRepositoryOfTheProjectWithARunHistory}'s
   * do: four id keys sort before it and two after.
   */
  private Setup aFinishedRunOfTheProject() {
    Map<String, String> params =
        ids(
            Map.of("repositoryId", HISTORY_REPOSITORY_ID),
            "leaseId",
            "originalRunId",
            "releaseRequestId",
            "reportId",
            "runId",
            "targetId");
    String repo = params.get("repositoryId");
    String request = params.get("releaseRequestId");
    clearRuns(repo);
    CiRun original =
        run(params.get("originalRunId"), repo, REQUEST_BRANCH, 40, CiRunStatus.FAILED);
    composed(original, ComposedKind.QA, request);
    CiRun run = run(params.get("runId"), repo, REQUEST_BRANCH, 41, CiRunStatus.FAILED);
    composed(run, ComposedKind.QA, request);
    run.retryOfRunId = original.id;
    run.retryReason =
        "infra failure (the connection to the run's lease container was lost) on run "
            + original.id
            + " — automatic retry 1 of 2";
    run.leaseId = UUID.fromString(params.get("leaseId"));
    run.targetId = UUID.fromString(params.get("targetId"));
    run.daemonVersion = DAEMON_VERSION;
    run.oomKills = 1L;
    run.oomScope = "LEASE";
    persist(
        List.of(original, run),
        List.of(
            named(
                step(
                    original,
                    0,
                    CiStepStatus.FAILED,
                    1,
                    "[the connection to the run's lease container was lost]\nretried automatically"
                        + " as run "
                        + run.id
                        + "\n"),
                "build"),
            named(
                step(
                    run,
                    0,
                    CiStepStatus.SUCCESS,
                    0,
                    CiRunService.TRUNCATION_MARKER
                        + "[INFO] Compiling 214 source files with javac [debug release 21] to"
                        + " target/classes\n[INFO] BUILD SUCCESS\n"),
                "build"),
            named(
                step(
                    run,
                    1,
                    CiStepStatus.SUCCESS,
                    0,
                    "\u001b[32mPASS\u001b[0m BillingServiceTest (42 tests)\n"
                        + "\u001b[32mPASS\u001b[0m RefundServiceTest (86 tests)\n"
                        + "\u001b[1mTests run: 128, Failures: 0, Errors: 0, Skipped: 2\u001b[0m\n"),
                "unit tests"),
            named(
                step(
                    run,
                    2,
                    CiStepStatus.FAILED,
                    137,
                    "\u001b[32mPASS\u001b[0m BillingIT.chargesTheCard\n"
                        + "\u001b[1;31mFAIL\u001b[0m BillingIT.refundsInBulk — the JVM was killed\n"
                        + "[the out-of-memory killer killed 1 process in this run's lease (scope"
                        + " LEASE)]\n"),
                "integration tests")));
    Map<String, Object> totals =
        ordered(
            "tests", 128, "passed", 126, "failed", 0, "errored", 0, "skipped", 2, "durationMs",
            44400);
    Map<String, Object> suite =
        ordered(
            "language", "java", "tool", "surefire", "module", "service", "tests", 128, "failed", 0,
            "errored", 0, "skipped", 2, "durationMs", 44400);
    CiReport testResults =
        report(
            params.get("reportId"),
            run.id,
            "test-results",
            ordered(
                "totals", totals, "suites", List.of(suite), "failures", List.of(), "truncated",
                false),
            null,
            null,
            List.of(highlight("good", "128 tests, none failed", "tests.total", 128.0, null)));
    QuarkusTransaction.requiringNew().run(() -> reports.persist(testResults));
    return setup(params);
  }

  /**
   * {@code contract-service}'s run {@code runId} in flight (qits-2321): the publish run ({@code
   * RELEASE}, {@code SCMRelease}, on {@link #VERSION}) of {@code releaseRequestId}, continued in the
   * CI slot its gate run {@code gateRunId} held ({@code continuedFromRunId}) — so it runs in that run's
   * lease {@code leaseId} on target {@code targetId}. An earlier QA run of the request, {@code
   * failedRunId}, failed. Step {@code build} finished; step 1 is {@code live}, its output so far
   * ANSI-coloured. The run carries its prediction ({@code expectedStepDurationsMillis}), so it
   * forecasts an {@code expectedFinishInMillis}: the prediction less the time since {@code
   * startedAt}, floored at zero — and the seeded {@code startedAt} is long past, so it reads 0 on
   * every recording.
   *
   * <p>Four id keys sort before {@code repositoryId} and two after, which puts it at {@code …0005}.
   */
  private Setup aRunningRunOfTheProject() {
    Map<String, String> params =
        ids(
            Map.of("repositoryId", HISTORY_REPOSITORY_ID),
            "failedRunId",
            "gateRunId",
            "leaseId",
            "releaseRequestId",
            "runId",
            "targetId");
    String repo = params.get("repositoryId");
    String request = params.get("releaseRequestId");
    UUID lease = UUID.fromString(params.get("leaseId"));
    UUID target = UUID.fromString(params.get("targetId"));
    clearRuns(repo);
    CiRun failed = run(params.get("failedRunId"), repo, REQUEST_BRANCH, 42, CiRunStatus.FAILED);
    composed(failed, ComposedKind.QA, request);
    CiRun gate = run(params.get("gateRunId"), repo, REQUEST_BRANCH, 43, CiRunStatus.SUCCESS);
    composed(gate, ComposedKind.QA, request);
    gate.leaseId = lease;
    gate.targetId = target;
    gate.daemonVersion = DAEMON_VERSION;
    CiRun running = run(params.get("runId"), repo, VERSION, 44, CiRunStatus.RUNNING);
    composed(running, ComposedKind.RELEASE, request);
    running.continuedFromRunId = gate.id;
    running.leaseId = lease;
    running.targetId = target;
    running.daemonVersion = DAEMON_VERSION;
    running.finishedAt = null;
    persist(
        List.of(failed, gate, running),
        List.of(
            named(
                step(running, 0, CiStepStatus.SUCCESS, 0,
                    "[INFO] Building contract-service " + VERSION + "\n[INFO] BUILD SUCCESS\n"),
                "build")));
    relay.begin(running.id, 1);
    relay.started(running.id, running.startedAt.plusSeconds(10));
    relay.append(
        running.id,
        "\u001b[36mpushing\u001b[0m qits/contract-service:" + VERSION + "\n"
            + "\u001b[32mpushed\u001b[0m layer 3 of 7\n");
    return setup(params);
  }

  /**
   * {@code contract-service}'s run {@code runId} waiting (qits-2321): a QA run of {@code
   * releaseRequestId}, {@code QUEUED} with no steps, behind two other runs of the repository on
   * {@code main} — {@code inFlightRunId}, {@code RUNNING} in lease {@code leaseId} on target {@code
   * targetId} but not handed a step yet (no {@code startedAt}, so none of its prediction is spent),
   * and {@code aheadRunId}, {@code QUEUED} before it. Every one of the three carries a prediction, so
   * the queue forecasts the run: {@code queuePosition} 1, {@code expectedStartInMillis} 240000 (the
   * two one-step runs ahead, 120 s each, through the one slot the running lease implies) and {@code
   * expectedFinishInMillis} 705000 (its own 465 s on top). The forecast reads every active run, so
   * it holds for a database no other class left a run in flight in — the same footing {@code a run
   * queue with a run waiting} records on.
   *
   * <p>Four id keys sort before {@code repositoryId} and two after, which puts it at {@code …0005}.
   */
  private Setup aQueuedRunOfTheProject() {
    Map<String, String> params =
        ids(
            Map.of("repositoryId", HISTORY_REPOSITORY_ID),
            "aheadRunId",
            "inFlightRunId",
            "leaseId",
            "releaseRequestId",
            "runId",
            "targetId");
    String repo = params.get("repositoryId");
    clearRuns(repo);
    // One entry per step of the event pipeline both carry: a prediction is whole or absent.
    List<Long> oneStep = List.of(120_000L);
    CiRun inFlight = historyRun(params.get("inFlightRunId"), repo, "main", 45, CiRunStatus.RUNNING);
    inFlight.expectedStepDurations = ExpectedStepDurations.encode(oneStep);
    inFlight.leaseId = UUID.fromString(params.get("leaseId"));
    inFlight.targetId = UUID.fromString(params.get("targetId"));
    inFlight.startedAt = null;
    inFlight.finishedAt = null;
    CiRun ahead = historyRun(params.get("aheadRunId"), repo, "main", 46, CiRunStatus.QUEUED);
    ahead.expectedStepDurations = ExpectedStepDurations.encode(oneStep);
    ahead.startedAt = null;
    ahead.finishedAt = null;
    CiRun queued = run(params.get("runId"), repo, REQUEST_BRANCH, 47, CiRunStatus.QUEUED);
    composed(queued, ComposedKind.QA, params.get("releaseRequestId"));
    queued.startedAt = null;
    queued.finishedAt = null;
    persist(List.of(inFlight, ahead, queued), List.of());
    return setup(params);
  }

  /** The release request the qits-2321 runs serve, by its logical id, and its backing branch. */
  private static final String REQUEST_QUALIFIED_ID = "contract-service-rr-7";

  private static final String REQUEST_BRANCH = "release/" + REQUEST_QUALIFIED_ID;

  /** The daemon build the qits-2321 runs that launched a container record. */
  private static final String DAEMON_VERSION = "2026.1101.120000";

  /** The two release events a composed run is triggered by, with the steps each one runs. */
  private enum ComposedKind {
    QA(
        "ReleaseRequestChanged",
        CiRunPhase.RELEASE_REQUEST,
        List.of("build", "unit tests", "integration tests"),
        List.of(45_000L, 120_000L, 300_000L)),
    RELEASE(
        "SCMRelease",
        CiRunPhase.RELEASE,
        List.of("build", "publish", "announce"),
        List.of(30_000L, 240_000L, 60_000L));

    final String event;
    final CiRunPhase phase;
    final List<String> steps;
    final List<Long> durations;

    ComposedKind(
        String event, CiRunPhase phase, List<String> steps, List<Long> durations) {
      this.event = event;
      this.phase = phase;
      this.steps = steps;
      this.durations = durations;
    }
  }

  /**
   * A run of the request composed from {@code .config/qits/release.yml} with the packaged {@code
   * java-service} archetype — so {@code archetypeVersion} is qits-ci's own and {@code archetypeRev}
   * null — storing the composed document it runs and the prediction it was accepted with.
   */
  private static void composed(CiRun run, ComposedKind kind, String request) {
    run.phase = kind.phase;
    run.releaseRequestId = request;
    run.releaseRequestQualifiedId = REQUEST_QUALIFIED_ID;
    run.triggerEventName = kind.event;
    run.triggerEventPayload = "{}";
    run.configPath = ".config/qits/release.yml";
    run.archetypeName = "java-service";
    run.archetypeConfigPath = "ci/src/main/resources/release-archetypes/java-service.yml";
    run.archetypeVersion = "2026.1101.1";
    StringBuilder document = new StringBuilder("event: " + kind.event + "\nsteps:\n");
    for (String name : kind.steps) {
      document
          .append("  - name: ")
          .append(name)
          .append("\n    image: alpine:3\n    script: ./mvnw verify\n");
    }
    run.triggerConfig = document.toString();
    run.expectedStepDurations = ExpectedStepDurations.encode(kind.durations);
  }

  /** The step under its declared name. */
  private static CiStep named(CiStep step, String name) {
    step.name = name;
    return step;
  }

  /** One of {@link #aRepositoryOfTheProjectWithARunHistory}'s runs: an event run, under the name. */
  private static CiRun historyRun(
      String id, String repo, String branch, int minute, CiRunStatus status) {
    CiRun run = run(id, repo, branch, minute, status);
    eventPipeline(run);
    run.repoName = "contract-service";
    return run;
  }

  /** Deletes every run of the repository, with its steps and reports, in a transaction of its own. */
  private void clearRuns(String repo) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              List<String> ids = runs.list("repoId", repo).stream().map(r -> r.id).toList();
              if (!ids.isEmpty()) {
                steps.delete("runId in ?1", ids);
                reports.delete("runId in ?1", ids);
                runs.delete("id in ?1", ids);
              }
            });
  }

  /**
   * Nothing seeded. Its recordings filter their lists to the state's own entries, as every other
   * state's do, so the answer is the empty list whatever another test class left in the shared
   * database.
   */
  private Setup noRunsRecorded() {
    return setup(new TreeMap<>());
  }

  /**
   * A finished run that failed, and that is itself qits-ci's automatic retry of an earlier failed
   * run: {@code retryOfRunId} names that run, {@code autoRetry} is true. Two steps: step 0 succeeded,
   * step 1 failed with exit code 1 and its output. The earlier run is in the listing too.
   *
   * <p>Its stored pipeline is a plain {@code ci-event-*.yml}, so a retry ({@code retryRun}) re-fires
   * exactly that and needs no git host: the answer is a new run's id, which stays {@code QUEUED}.
   */
  private Setup aFailedRunThatRetriesAnother() {
    Map<String, String> params = ids(Map.of(), "repositoryId", "retryOfRunId", "runId");
    String repo = params.get("repositoryId");
    CiRun first = run(params.get("retryOfRunId"), repo, "main", 1, CiRunStatus.FAILED);
    eventPipeline(first);
    CiRun retry = run(params.get("runId"), repo, "main", 2, CiRunStatus.FAILED);
    eventPipeline(retry);
    retry.retryOfRunId = first.id;
    retry.retryReason = "the runner lost its connection during step 1";
    persist(
        List.of(first, retry),
        List.of(
            step(first, 0, CiStepStatus.FAILED, 1, "the runner went away\n"),
            step(retry, 0, CiStepStatus.SUCCESS, 0, "Cloning into 'contract-service'...\n"),
            step(retry, 1, CiStepStatus.FAILED, 1, "[ERROR] Tests run: 128, Failures: 1\n")));
    return setup(params);
  }

  /**
   * A run in flight: {@code RUNNING}, step 0 finished, step 1 live — its output so far is in {@code
   * live}. The run holds a ci-run token, presented as the {@code authorization} param, so its step
   * may submit a report ({@code putRunStepReport}).
   */
  private Setup aRunningRun() {
    Map<String, String> params =
        ids(Map.of("authorization", RUN_BEARER), "repositoryId", "runId");
    CiRun running = run(
        params.get("runId"), params.get("repositoryId"), "main", 3, CiRunStatus.RUNNING);
    eventPipeline(running);
    running.finishedAt = null;
    persist(
        List.of(running),
        List.of(step(running, 0, CiStepStatus.SUCCESS, 0, "Cloning into 'contract-service'...\n")));
    relay.begin(running.id, 1);
    relay.started(running.id, running.startedAt.plusSeconds(10));
    relay.append(running.id, "[INFO] Building contract-service\n");
    ScriptedRunTokens tokens = new ScriptedRunTokens(RUN_SUBJECT);
    tokens.forRun(running.id, Map.of());
    QuarkusMock.installMockForType(tokens, RunCommissions.class);
    bearers.grant(RUN_BEARER, RUN_SUBJECT, "qits:ci-run");
    return setup(params);
  }

  /** {@link #A_RUNNING_QA_RUN_WITH_A_SCREENSHOT_RECORD}. */
  private Setup aRunningQaRunWithAScreenshotRecord() {
    Map<String, String> params =
        ids(
            Map.of("authorization", RUN_BEARER, "key", SCREENSHOT_KEY),
            "repositoryId",
            "runId",
            "writerRunId");
    CiRun running = runningQaRun(params);
    // At the reader's commit, so the read needs no git host.
    CiRun writer =
        screenshotAutomation(
            params.get("writerRunId"), params.get("repositoryId"), 1, CiRunStatus.SUCCESS,
            running.commitSha);
    persist(List.of(writer, running), List.of());
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                screenshotRecords.put(
                    new CiScreenshotRecords.Binding(
                        writer.id, writer.projectId, writer.repoName, SCREENSHOT_RELEASE_BRANCH,
                        running.commitSha, SCREENSHOT_RENDERER),
                    SCREENSHOT_KEY,
                    SCREENSHOT_RECORD));
    bindRunToken(running);
    return setup(params);
  }

  /** {@link #A_RUNNING_QA_RUN_WITH_NO_SCREENSHOT_RECORD}. */
  private Setup aRunningQaRunWithNoScreenshotRecord() {
    Map<String, String> params =
        ids(Map.of("authorization", RUN_BEARER, "key", SCREENSHOT_KEY), "repositoryId", "runId");
    CiRun running = runningQaRun(params);
    persist(List.of(running), List.of());
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              screenshotRecordRows.delete(
                  "projectId = ?1 and repoName = ?2 and recordKey = ?3",
                  running.projectId,
                  running.repoName,
                  SCREENSHOT_KEY);
              screenshotContents.deleteUnused();
            });
    bindRunToken(running);
    return setup(params);
  }

  /** {@link #A_RUNNING_SCREENSHOT_BASELINES_AUTOMATION_WITH_NO_SCREENSHOT_RECORD}. */
  private Setup aRunningScreenshotBaselinesAutomationWithNoScreenshotRecord() {
    Map<String, String> params =
        ids(Map.of("authorization", RUN_BEARER, "key", SCREENSHOT_KEY), "repositoryId", "runId");
    CiRun running =
        screenshotAutomation(
            params.get("runId"), params.get("repositoryId"), 2, CiRunStatus.RUNNING,
            String.format("%040x", 2));
    running.finishedAt = null;
    persist(List.of(running), List.of());
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              screenshotRecordRows.delete(
                  "projectId = ?1 and repoName = ?2 and recordKey = ?3",
                  running.projectId,
                  running.repoName,
                  SCREENSHOT_KEY);
              screenshotContents.deleteUnused();
            });
    bindRunToken(running);
    return setup(params);
  }

  /**
   * A screenshot-baselines automation run of {@link #SCREENSHOT_RELEASE_BRANCH} at fold {@code
   * fold}, with the screenshot states' pinned ci-slot digest.
   */
  private static CiRun screenshotAutomation(
      String id, String repo, int minute, CiRunStatus status, String fold) {
    CiRun run =
        run(id, repo, "maintenance/automations/screenshot-baselines/contract", minute, status);
    run.triggerEventName = CiAutomationComposer.EVENT;
    run.configPath = "platform-pipelines/automations/screenshot-baselines.yml";
    run.triggerEventPayload =
        "{\"kind\":\"screenshot-baselines\",\"foldSha\":\""
            + fold
            + "\",\"baseRef\":\""
            + SCREENSHOT_RELEASE_BRANCH
            + "\"}";
    run.stepImages = StepImages.encode(Map.of(CiSlot.IMAGE_TAG, SCREENSHOT_RENDERER));
    return run;
  }

  /** A RUNNING QA run of a release request with the screenshot states' pinned ci-slot digest. */
  private static CiRun runningQaRun(Map<String, String> params) {
    CiRun running =
        run(params.get("runId"), params.get("repositoryId"), SCREENSHOT_RELEASE_BRANCH, 2,
            CiRunStatus.RUNNING);
    qa(running, "contract-rr");
    running.finishedAt = null;
    running.stepImages = StepImages.encode(Map.of(CiSlot.IMAGE_TAG, SCREENSHOT_RENDERER));
    return running;
  }

  /** The run's ci-run token answers as {@link #RUN_BEARER}, as {@link #aRunningRun} arms it. */
  private void bindRunToken(CiRun running) {
    ScriptedRunTokens tokens = new ScriptedRunTokens(RUN_SUBJECT);
    tokens.forRun(running.id, Map.of());
    QuarkusMock.installMockForType(tokens, RunCommissions.class);
    bearers.grant(RUN_BEARER, RUN_SUBJECT, "qits:ci-run");
  }

  /**
   * A repository whose {@code .config/qits/release.yml} declares a {@code release:} slot, tagged
   * {@link #VERSION} at {@code commitSha} on the git host. An {@code SCMRelease} naming it records
   * one release run, which stays {@code QUEUED}. The trigger reads this repository alone ({@link
   * ContractCandidateRepos}).
   */
  private Setup aRepositoryWhoseReleaseRecipeSelectsScmRelease() {
    Map<String, String> params =
        ids(
            Map.of("repositoryName", "contract-service", "version", VERSION),
            "projectId",
            "repositoryId");
    String sha = seedReleasedRepository(params.get("repositoryId"));
    params.put("commitSha", sha);
    params = new TreeMap<>(params);
    // Named, as qits-projects' catalogue names it: a release selects the payload's
    // repositoryName, and the git host is read name-addressed.
    StubGitHost.alias(
        params.get("projectId"), params.get("repositoryName"), params.get("repositoryId"));
    candidates.pin(
        CiRepoRef.of(
            params.get("repositoryId"), params.get("projectId"), params.get("repositoryName")));
    seededRepos.add(params.get("repositoryId"));
    return setup(params);
  }

  /** The machine gate on: a bearer no idp issued is refused 401. */
  private Setup theMachineGateIsOn() {
    bearers.refuseUnknown();
    return setup(new TreeMap<>(Map.of("authorization", JUNK_BEARER)));
  }

  // --- the queue (epic qits-1481) ------------------------------------------------------------

  /**
   * One run running and one waiting in the queue. The running run holds its lease on a target; the
   * waiting one is QUEUED with its lease asked for. What {@code /ci/api/runs/queue} answers about
   * them is the forecast — no runner is part of it any more.
   */
  private Setup aRunQueueWithARunWaiting() {
    Map<String, String> params =
        ids(Map.of(), "leaseId", "queuedRunId", "repositoryId", "runningRunId", "targetId");
    String repo = params.get("repositoryId");
    CiRun running = run(params.get("runningRunId"), repo, "main", 1, CiRunStatus.RUNNING);
    eventPipeline(running);
    running.finishedAt = null;
    running.leaseId = UUID.fromString(params.get("leaseId"));
    running.targetId = UUID.fromString(params.get("targetId"));
    CiRun queued = run(
        params.get("queuedRunId"), repo, "feature/csv-export", 2, CiRunStatus.QUEUED);
    eventPipeline(queued);
    queued.startedAt = null;
    queued.finishedAt = null;
    persist(List.of(running, queued), List.of());
    return setup(params);
  }

  /** The daemon pin, as configured: nothing to seed. Its version moves with every bump. */
  private Setup aPinnedDaemon() {
    return setup(new TreeMap<>(), daemonPins.answer().version());
  }

  // --- the release request states (qits-projects' calls) --------------------------------------

  /**
   * Release {@link #VERSION} of one repository, with a decision recorded for each of its four
   * artifacts: an image published, a maven artifact unchanged since an earlier version, an npm
   * package published, and a docs bundle still owed.
   */
  private Setup aReleasedVersionWithArtifactDecisions() {
    Map<String, String> params =
        ids(
            Map.of("version", VERSION, "repositoryName", "contract-service"), "repositoryId", "runId");
    String repo = params.get("repositoryId");
    Instant finished = SEEDED_AT.plus(Duration.ofMinutes(10));
    List<CiReleaseAnnouncement> rows =
        List.of(
            announcement(
                params, 0, "docker", "qits/contract-service", null, "PUBLISHED", null, finished),
            announcement(params, 1, "maven", "eu.wohlben.qits:contract-service-golden-masters",
                "if-changed", "UNCHANGED", "2026.901.1", finished),
            announcement(params, 2, "npm", "@qits/contract-service-golden-masters", "if-changed",
                "PUBLISHED", null, finished),
            announcement(params, 3, "docs", "@apidocs/contract-service", null, null, null, null));
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              announcements.delete("repoId", repo);
              rows.forEach(announcements::persist);
            });
    seededRepos.add(repo);
    return setup(params);
  }

  /**
   * A release request with a QA run waiting in the queue: the cancellation reaches it at once, as
   * no driver holds it.
   */
  private Setup aReleaseRequestWithRunsInFlight() {
    Map<String, String> params = ids(Map.of(), "queuedRunId", "releaseRequestId", "repositoryId");
    String repo = params.get("repositoryId");
    String request = params.get("releaseRequestId");
    CiRun queued = run(
        params.get("queuedRunId"), repo, "release/" + request, 2, CiRunStatus.QUEUED);
    qa(queued, request);
    queued.startedAt = null;
    queued.finishedAt = null;
    persist(List.of(queued), List.of());
    return setup(params);
  }

  /** A release request whose newest QA run failed: the QA phase may be asked again. */
  private Setup aReleaseRequestWhoseQaRunFailed() {
    Map<String, String> params = ids(Map.of(), "releaseRequestId", "repositoryId", "runId");
    String request = params.get("releaseRequestId");
    CiRun failed = run(
        params.get("runId"), params.get("repositoryId"), "release/" + request, 1, CiRunStatus.FAILED);
    qa(failed, request);
    failed.triggerConfig =
        "event: ReleaseRequestChanged\nsteps:\n  - image: alpine:3\n    script: ./mvnw verify\n";
    failed.triggerEventPayload = "{}";
    persist(
        List.of(failed), List.of(step(failed, 0, CiStepStatus.FAILED, 1, "[ERROR] BUILD FAILURE\n")));
    return setup(params);
  }

  /**
   * A repository on the git host whose {@code release.yml} at tag {@link #VERSION} declares a
   * {@code release:} slot; {@code rev} is that tag's ref.
   */
  private Setup aRepositoryThatDeclaresAReleasePhase() {
    Map<String, String> params = ids(Map.of("rev", "refs/tags/" + VERSION), "repositoryId");
    seedReleasedRepository(params.get("repositoryId"));
    gitHostListing.set(params.get("repositoryId"));
    return setup(params);
  }

  /** One commit of one repository with a run in flight: {@code RUNNING} at {@code commitSha}. */
  private Setup aCommitWithARunInFlight() {
    String sha = sha(5);
    Map<String, String> params = ids(Map.of("commitSha", sha), "repositoryId", "runId");
    CiRun running = run(
        params.get("runId"), params.get("repositoryId"), "main", 5, CiRunStatus.RUNNING);
    eventPipeline(running);
    running.finishedAt = null;
    persist(List.of(running), List.of());
    return setup(params);
  }

  /**
   * A release request's publish run in flight ({@code runId}: phase {@code RELEASE}, {@code
   * RUNNING}) and the green QA run that gated the request ({@code gateRunId}), with two reports
   * from its step 1: {@code test-results} ({@code reportId}) and {@code coverage} ({@code
   * coverageReportId}). An earlier QA run of the request failed; it is not the gate. What a publish
   * run's changelog reads ({@code listRunGateReports}).
   */
  private Setup aReleaseRunWhoseGateRunHasReports() {
    Map<String, String> params =
        ids(
            Map.of(),
            "coverageReportId",
            "failedRunId",
            "gateRunId",
            "releaseRequestId",
            "reportId",
            "repositoryId",
            "runId");
    String repo = params.get("repositoryId");
    String request = params.get("releaseRequestId");
    CiRun failed = run(params.get("failedRunId"), repo, "release/" + request, 1, CiRunStatus.FAILED);
    qa(failed, request);
    CiRun gate = run(params.get("gateRunId"), repo, "release/" + request, 2, CiRunStatus.SUCCESS);
    qa(gate, request);
    CiRun release = run(params.get("runId"), repo, VERSION, 3, CiRunStatus.RUNNING);
    release.phase = CiRunPhase.RELEASE;
    release.releaseRequestId = request;
    release.triggerEventName = "SCMRelease";
    release.configPath = ".config/qits/release.yml";
    release.finishedAt = null;
    persist(List.of(failed, gate, release), List.of());
    List<CiReport> seeded =
        List.of(
            report(params.get("reportId"), gate.id, "test-results", testResults(gate), null, null,
                List.of(highlight("info", "128 tests", "tests.total", 128.0, null))),
            report(params.get("coverageReportId"), gate.id, "coverage", coverage(VERSION), null,
                null,
                List.of(highlight("info", "coverage 81.3%", "coverage.total", 81.3, null))));
    QuarkusTransaction.requiringNew().run(() -> seeded.forEach(reports::persist));
    return setup(params);
  }

  /**
   * A release request's failed QA run ({@code runId}) whose output check found the committed
   * {@code cli-tapes} stale (qits-1920), with two reports from its step 1: {@code test-results}
   * ({@code reportId}) and {@code stale-outputs} ({@code staleOutputsReportId}, kind version 1). The
   * latter's one {@code bad} highlight reads {@code stale outputs: cli-tapes} (a highlight holds at
   * most 80 characters), and its payload lists the kind with its regenerate command, which
   * qits-projects-service reads back from {@code listRunReports}.
   */
  private Setup aFailedQaRunWithStaleOutputs() {
    Map<String, String> params =
        ids(
            Map.of(),
            "releaseRequestId",
            "reportId",
            "repositoryId",
            "runId",
            "staleOutputsReportId");
    String request = params.get("releaseRequestId");
    CiRun failed = run(
        params.get("runId"), params.get("repositoryId"), "release/" + request, 1, CiRunStatus.FAILED);
    qa(failed, request);
    persist(List.of(failed), List.of());
    String regenerate =
        "qits release-request regenerate --project " + failed.projectId + " --repository "
            + failed.repoName + " --kind cli-tapes";
    List<CiReport> seeded =
        List.of(
            report(params.get("reportId"), failed.id, "test-results", testResults(failed), null,
                null, List.of(highlight("info", "128 tests", "tests.total", 128.0, null))),
            report(params.get("staleOutputsReportId"), failed.id, "stale-outputs",
                ordered("kinds", List.of(ordered("kind", "cli-tapes", "regenerate", regenerate))),
                null, null, List.of(highlight("bad", "stale outputs: cli-tapes", null, null, null))));
    QuarkusTransaction.requiringNew().run(() -> seeded.forEach(reports::persist));
    return setup(params);
  }

  /** No run under {@code runId}: a read and a retry of it answer 404. */
  private Setup noRunWithTheGivenId() {
    return setup(ids(Map.of(), "runId"));
  }

  /**
   * A failed run ({@code runId}) whose step 0 lost its runner, and its automatic retry ({@code
   * retryRunId}, {@code QUEUED}): the original's step output ends with the line qits-ci appends
   * once the retry exists, {@code retried automatically as run <retryRunId>} — what a consumer reads
   * to find the retry from the original's side.
   */
  private Setup aFailedRunRetriedAutomatically() {
    Map<String, String> params = ids(Map.of(), "repositoryId", "retryRunId", "runId");
    String repo = params.get("repositoryId");
    CiRun original = run(params.get("runId"), repo, "main", 1, CiRunStatus.FAILED);
    eventPipeline(original);
    CiRun retry = run(params.get("retryRunId"), repo, "main", 2, CiRunStatus.QUEUED);
    eventPipeline(retry);
    retry.retryOfRunId = original.id;
    retry.retryReason = "the runner lost its connection during step 0";
    retry.startedAt = null;
    retry.finishedAt = null;
    persist(
        List.of(original, retry),
        List.of(
            step(
                original,
                0,
                CiStepStatus.FAILED,
                1,
                "Cloning into 'contract-service'...\nthe runner went away\nretried automatically as"
                    + " run "
                    + retry.id
                    + "\n")));
    return setup(params);
  }

  /**
   * A failed run ({@code runId}) whose step 0 lost its runner and whose automatic retry is deferred
   * (qits-2163/qits-2165): {@code autoRetryDeferredUntil} is set, no retry row exists, and the
   * failed step's output ends with the bracketed line qits-ci appends when it defers — what a
   * consumer reads to tell a run still owed its retry from a settled red. The suite's deferral sweep
   * is stretched to a day, so nothing settles or re-fires the row while the state stands.
   */
  private Setup aFailedRunAwaitingADeferredRetry() {
    Map<String, String> params = ids(Map.of(), "repositoryId", "runId");
    CiRun failed =
        run(params.get("runId"), params.get("repositoryId"), "main", 1, CiRunStatus.FAILED);
    eventPipeline(failed);
    failed.autoRetryDeferredUntil = DEFERRED_UNTIL;
    failed.autoRetryDeferredReason = "the runner lost its connection during step 0";
    persist(
        List.of(failed),
        List.of(
            step(
                failed,
                0,
                CiStepStatus.FAILED,
                1,
                "Cloning into 'contract-service'...\nthe runner went away\n[infra failure (the"
                    + " runner went away) — its automatic retry is deferred until "
                    + DEFERRED_UNTIL
                    + ": registry unreachable]\n")));
    return setup(params);
  }

  /**
   * One candidate repository the git host does not hold: the trigger reads nothing, so it answers
   * 503 — "could not evaluate yet" — rather than a verdict.
   */
  private Setup noCandidateRepositoryCanBeRead() {
    Map<String, String> params =
        ids(
            Map.of("branch", "maintenance/contract-bump", "repositoryName", "contract-service"),
            "eventId",
            "projectId",
            "repositoryId");
    try {
      deleteRecursively(StubGitHost.ROOT.resolve("git").resolve(params.get("repositoryId")));
    } catch (IOException e) {
      throw new IllegalStateException("could not clear the contract repository", e);
    }
    candidates.pin(
        CiRepoRef.of(
            params.get("repositoryId"), params.get("projectId"), params.get("repositoryName")));
    return setup(params);
  }

  /**
   * One readable candidate repository that declares no trigger for the event, and no platform
   * pipeline armed: the trigger read it and recorded nothing — 200 with an empty {@code runIds}.
   */
  private Setup aRepositoryWithNoPipelineForTheEvent() {
    return seededBumpTarget();
  }

  /**
   * The repository a {@code MaintenanceBump} names ({@code repositoryName}), readable on the git
   * host, with the packaged platform pipelines armed: {@code platform-pipelines/maintenance-bump.yml}
   * records one run against it, which stays {@code QUEUED}. Its step image is the platform's, so
   * the registry is staged ({@link StagedImagePins}) to answer a digest for it.
   */
  private Setup aRepositoryAMaintenanceBumpTargets() {
    Setup setup = seededBumpTarget();
    StagedImagePins.install("sha256:" + "b".repeat(64));
    PlatformPipelineSwitch.set(triggers, true);
    platformPipelinesArmed = true;
    return setup;
  }

  /**
   * The repository a {@code ReleaseRequestAutomation} names ({@code repositoryName}), readable on
   * the git host, with the packaged platform pipelines armed: the {@link #AUTOMATION_KIND} kind
   * file, composed by {@code CiAutomationComposer}, selects the payload's {@code kind} and records
   * one run against the repository, which stays {@code QUEUED}. The payload's own rules ({@code
   * branch} under {@code maintenance/automations/<kind>/}, a hex {@code foldSha}) are the composed
   * prelude's, checked when the step runs, not at the trigger. {@code bumpId} is the event id, as
   * qits-maintenance sends its {@code mt_bump} row id; the registry is staged as for the bump.
   */
  private Setup aRepositoryWithAReleaseRequestAutomationPlatformPipeline() {
    Map<String, String> params =
        ids(
            Map.of(
                "branch", "maintenance/automations/" + AUTOMATION_KIND + "/contract",
                "foldSha", sha(9),
                "kind", AUTOMATION_KIND,
                "repositoryName", "contract-service"),
            "bumpId",
            "projectId",
            "repositoryId",
            "requestId");
    seedReleasedRepository(params.get("repositoryId"));
    StubGitHost.alias(
        params.get("projectId"), params.get("repositoryName"), params.get("repositoryId"));
    candidates.pin(
        CiRepoRef.of(
            params.get("repositoryId"), params.get("projectId"), params.get("repositoryName")));
    seededRepos.add(params.get("repositoryId"));
    StagedImagePins.install("sha256:" + "b".repeat(64));
    PlatformPipelineSwitch.set(triggers, true);
    platformPipelinesArmed = true;
    return setup(params);
  }

  /**
   * One repository with two finished QA runs of one release request, newest first: the second
   * succeeded, the first failed. Every field a run row of a listing shows is set — the request by
   * id and by its logical id, the commit, all three instants. What a listing with no {@code limit}
   * answers (a lookup of a run by the start of its id reads every run of the repository) and what
   * one with {@code limit=30} answers (fewer runs than the limit, so all of them).
   */
  private Setup aRepositoryWithFinishedQaRuns() {
    Map<String, String> params =
        ids(Map.of(), "failedRunId", "releaseRequestId", "repositoryId", "succeededRunId");
    String repo = params.get("repositoryId");
    String request = params.get("releaseRequestId");
    CiRun failed = run(params.get("failedRunId"), repo, "release/" + request, 1, CiRunStatus.FAILED);
    qa(failed, request);
    CiRun succeeded =
        run(params.get("succeededRunId"), repo, "release/" + request, 2, CiRunStatus.SUCCESS);
    qa(succeeded, request);
    List.of(failed, succeeded).forEach(r -> r.releaseRequestQualifiedId = "qits-ci-service-rr-5");
    persist(List.of(failed, succeeded), List.of());
    return setup(params);
  }

  private Setup seededBumpTarget() {
    Map<String, String> params =
        ids(
            Map.of("branch", "maintenance/contract-bump", "repositoryName", "contract-service"),
            "eventId",
            "projectId",
            "repositoryId");
    seedReleasedRepository(params.get("repositoryId"));
    StubGitHost.alias(
        params.get("projectId"), params.get("repositoryName"), params.get("repositoryId"));
    candidates.pin(
        CiRepoRef.of(
            params.get("repositoryId"), params.get("projectId"), params.get("repositoryName")));
    seededRepos.add(params.get("repositoryId"));
    return setup(params);
  }

  // --- seeding helpers ---------------------------------------------------------------------------

  /** Writes the runs and steps, replacing any a failed earlier setup left under the same ids. */
  private void persist(List<CiRun> seeded, List<CiStep> seededSteps) {
    List<String> ids = seeded.stream().map(r -> r.id).toList();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              steps.delete("runId in ?1", ids);
              reports.delete("runId in ?1", ids);
              runs.delete("id in ?1", ids);
              seeded.forEach(runs::persist);
              seededSteps.forEach(steps::persist);
            });
    seededRuns.addAll(ids);
    seeded.stream().map(r -> r.repoId).distinct().forEach(seededRepos::add);
  }

  /** A pipeline a retry can re-fire as stored: a plain {@code ci-event-*.yml} with one step. */
  private static void eventPipeline(CiRun run) {
    run.triggerEventName = "SoftwareRelease";
    run.configPath = ".config/qits/ci-event-build.yml";
    run.triggerEventPayload = "{}";
    run.triggerConfig =
        "event: SoftwareRelease\nsteps:\n  - image: alpine:3\n    script: ./mvnw verify\n";
  }

  /** A finished step, a minute after its run was accepted, under an id derived from the run's. */
  private static CiStep step(
      CiRun run, int index, CiStepStatus status, int exitCode, String output) {
    CiStep step = new CiStep();
    step.id = UUID.nameUUIDFromBytes(
        (run.id + "/" + index).getBytes(StandardCharsets.UTF_8)).toString();
    step.runId = run.id;
    step.stepIndex = index;
    step.image = "alpine:3";
    step.status = status;
    step.exitCode = exitCode;
    step.startedAt = run.startedAt.plusSeconds(index * 10L);
    step.finishedAt = step.startedAt.plusSeconds(9);
    step.output = output;
    return step;
  }

  private static CiReleaseAnnouncement announcement(
      Map<String, String> params,
      int index,
      String type,
      String name,
      String publish,
      String decision,
      String unchangedSince,
      Instant announcedAt) {
    CiReleaseAnnouncement row = new CiReleaseAnnouncement();
    row.id = UUID.nameUUIDFromBytes(
        (params.get("runId") + "/" + index).getBytes(StandardCharsets.UTF_8)).toString();
    row.runId = params.get("runId");
    row.repoId = params.get("repositoryId");
    row.repoName = params.get("repositoryName");
    row.version = params.get("version");
    row.packageType = type;
    row.packageName = name;
    row.artifactIndex = index;
    row.createdAt = SEEDED_AT.plus(Duration.ofMinutes(5));
    row.finishedAt = row.createdAt;
    row.publish = publish;
    row.decision = decision;
    row.unchangedSince = unchangedSince;
    row.announcedAt = announcedAt;
    return row;
  }

  /** A 40-hex commit sha, {@code n} in its last digits — the form {@link #run} gives its runs. */
  private static String sha(int n) {
    return String.format("%040x", n);
  }

  /**
   * A bare on the stub git host under {@code repoId}: one commit, made at a fixed instant by a fixed
   * author so its sha is the same every run, holding a {@code release.yml} with a {@code release:}
   * slot, and tagged {@link #VERSION}. Answers the commit's sha.
   */
  private static String seedReleasedRepository(String repoId) {
    try {
      Path seed = Files.createTempDirectory("ci-contract-seed");
      git(seed, "init", "-q", "-b", "main");
      Path slot = seed.resolve(".config/qits/release.yml");
      Files.createDirectories(slot.getParent());
      Files.writeString(
          slot,
          """
          release-request:
            - image: alpine:3
              script: ./mvnw verify
          release:
            - image: alpine:3
              script: ./publish.sh
          """);
      git(seed, "add", ".");
      git(seed, "commit", "-q", "-m", "Declare the release slot");
      git(seed, "tag", VERSION);
      Path origin = StubGitHost.ROOT.resolve("git").resolve(repoId);
      deleteRecursively(origin);
      Files.createDirectories(origin.getParent());
      git(null, "clone", "-q", "--bare", seed.toString(), origin.toString());
      String sha = git(seed, "rev-parse", "HEAD").strip();
      deleteRecursively(seed);
      return sha;
    } catch (IOException e) {
      throw new IllegalStateException("could not seed the contract repository", e);
    }
  }

  private static String git(Path cwd, String... args) throws IOException {
    List<String> command = new ArrayList<>();
    command.add("git");
    command.addAll(List.of("-c", "user.email=ci@contract.test", "-c", "user.name=contract"));
    command.addAll(List.of(args));
    ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true);
    if (cwd != null) {
      pb.directory(cwd.toFile());
    }
    // A fixed instant and identity for author and committer, so the commit — and so its sha — is
    // reproducible. The identity is set in the environment too, because an ambient GIT_AUTHOR_* /
    // GIT_COMMITTER_* (an agent container carries them) outranks `-c user.*` and moved the recorded
    // sha between a workstation and a CI step; no global or system config is read either.
    Map<String, String> env = pb.environment();
    env.keySet().removeIf(name -> name.startsWith("GIT_"));
    env.put("GIT_AUTHOR_NAME", "contract");
    env.put("GIT_AUTHOR_EMAIL", "ci@contract.test");
    env.put("GIT_COMMITTER_NAME", "contract");
    env.put("GIT_COMMITTER_EMAIL", "ci@contract.test");
    env.put("GIT_AUTHOR_DATE", "2026-01-01T00:00:00Z");
    env.put("GIT_COMMITTER_DATE", "2026-01-01T00:00:00Z");
    env.put("GIT_CONFIG_GLOBAL", "/dev/null");
    env.put("GIT_CONFIG_NOSYSTEM", "1");
    Process p = pb.start();
    String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    try {
      if (p.waitFor() != 0) {
        throw new IOException("git " + String.join(" ", args) + " failed:\n" + out);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException(e);
    }
    return out;
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.delete(p);
      }
    }
  }

  /** A report row as {@code CiReportStore.submit} writes one, under a fixed id, from step 1. */
  private CiReport report(
      String id,
      String runId,
      String kind,
      Map<String, Object> payload,
      String baselineVersion,
      String baselineRunId,
      List<Map<String, Object>> highlights) {
    CiReport row = new CiReport();
    row.id = UUID.fromString(id);
    row.runId = runId;
    row.stepIndex = 1;
    row.kind = kind;
    row.kindVersion = 1;
    row.payload = write(payload);
    row.highlights = write(highlights);
    row.baselineRunId = baselineRunId;
    row.baselineVersion = baselineVersion;
    row.payloadBytes = row.payload.getBytes(StandardCharsets.UTF_8).length;
    row.submittedAt = SEEDED_AT.plus(Duration.ofMinutes(4));
    return row;
  }

  private String write(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException(e);
    }
  }

  /** One highlight, as the CLI writes it ({@code Highlight}: severity good/info/warn/bad). */
  private static Map<String, Object> highlight(
      String severity, String text, String metric, Double value, Double delta) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("severity", severity);
    out.put("text", text);
    out.put("metric", metric);
    out.put("value", value);
    out.put("delta", delta);
    return out;
  }

  /**
   * A map that keeps its keys in the order given, {@code key, value, key, value}: a stored payload
   * must serialise the same way every run, which {@code Map.of} does not promise.
   */
  private static Map<String, Object> ordered(Object... keysAndValues) {
    Map<String, Object> out = new LinkedHashMap<>();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      out.put((String) keysAndValues[i], keysAndValues[i + 1]);
    }
    return out;
  }

  /** A {@code test-results} v1 payload, shaped as the CLI's {@code TestResults}. */
  private static Map<String, Object> testResults(CiRun run) {
    Map<String, Object> coordinates = new LinkedHashMap<>();
    coordinates.put("language", "java");
    coordinates.put("tool", "surefire");
    coordinates.put("repository", ordered("projectId", run.projectId, "name", run.repoName));
    coordinates.put("commitSha", run.commitSha);
    coordinates.put(
        "file", "service/src/test/java/eu/wohlben/qits/contract/BillingServiceTest.java");
    coordinates.put("className", "eu.wohlben.qits.contract.BillingServiceTest");
    coordinates.put("testName", "refundsTheFullAmount");
    coordinates.put("lineStart", 42);
    coordinates.put("lineEnd", 58);
    Map<String, Object> failure = new LinkedHashMap<>();
    failure.put("coordinates", coordinates);
    failure.put("shape", "ASSERTION");
    failure.put("failureType", "org.opentest4j.AssertionFailedError");
    failure.put("message", "expected: <100.00> but was: <90.00>");
    failure.put(
        "stackTrace",
        "org.opentest4j.AssertionFailedError: expected: <100.00> but was: <90.00>\n"
            + "\tat eu.wohlben.qits.contract.BillingServiceTest.refundsTheFullAmount"
            + "(BillingServiceTest.java:51)");
    failure.put("durationMs", 37);
    Map<String, Object> totals = new LinkedHashMap<>();
    totals.put("tests", 128);
    totals.put("passed", 125);
    totals.put("failed", 1);
    totals.put("errored", 0);
    totals.put("skipped", 2);
    totals.put("durationMs", 44400);
    Map<String, Object> suite = new LinkedHashMap<>();
    suite.put("language", "java");
    suite.put("tool", "surefire");
    suite.put("module", "service");
    suite.put("tests", 128);
    suite.put("failed", 1);
    suite.put("errored", 0);
    suite.put("skipped", 2);
    suite.put("durationMs", 44400);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("totals", totals);
    out.put("suites", List.of(suite));
    out.put("failures", List.of(failure));
    out.put("truncated", false);
    return out;
  }

  /** A {@code coverage} v1 payload, shaped as the CLI's {@code Coverage}. */
  private static Map<String, Object> coverage(String version) {
    String file = "service/src/main/java/eu/wohlben/qits/contract/BillingService.java";
    Map<String, Object> total = new LinkedHashMap<>();
    total.put("linesCovered", 813);
    total.put("linesTotal", 1000);
    total.put("percent", 81.3);
    Map<String, Object> baseline = new LinkedHashMap<>();
    baseline.put("version", version);
    baseline.put("percent", 82.5);
    Map<String, Object> diff = new LinkedHashMap<>();
    diff.put("baselineVersion", version);
    diff.put("linesChanged", 10);
    diff.put("linesCovered", 6);
    diff.put("percent", 60.0);
    diff.put("uncovered", List.of(ordered("file", file, "ranges", List.of(List.of(57, 58),
        List.of(64, 65)))));
    Map<String, Object> fileCoverage = new LinkedHashMap<>();
    fileCoverage.put("file", file);
    fileCoverage.put("linesCovered", 40);
    fileCoverage.put("linesTotal", 52);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("sources", List.of(ordered("language", "java", "tool", "jacoco")));
    out.put("total", total);
    out.put("baselineTotal", baseline);
    out.put("diff", diff);
    out.put("files", List.of(fileCoverage));
    return out;
  }

  /** An {@code entity-changes} v1 payload, shaped as the CLI's {@code EntityChanges}. */
  private static Map<String, Object> entityChanges(String version) {
    Map<String, Object> change = new LinkedHashMap<>();
    change.put("name", "amount");
    change.put("before", "numeric(12,2)");
    change.put("after", "numeric(10,2)");
    Map<String, Object> columns = new LinkedHashMap<>();
    columns.put("added", List.of("refunded_at"));
    columns.put("removed", List.of());
    columns.put("changed", List.of(change));
    Map<String, Object> table = new LinkedHashMap<>();
    table.put("name", "refund");
    table.put("status", "CHANGED");
    table.put("origin", "flyway");
    table.put("columns", columns);
    Map<String, Object> unit = new LinkedHashMap<>();
    unit.put("file", "service/src/main/resources/db/migration");
    unit.put("unit", "billing");
    unit.put("status", "CHANGED");
    unit.put("tables", List.of(table));
    unit.put("relations", ordered("added", List.of(), "removed", List.of()));
    unit.put("before", null);
    unit.put("after", null);
    unit.put("notes", List.of());
    Map<String, Object> side = new LinkedHashMap<>();
    side.put("version", version);
    side.put("tagSha", String.format("%040x", 2));
    side.put("hadDiagram", true);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("baseline", side);
    out.put("units", List.of(unit));
    out.put("truncated", false);
    return out;
  }

  /** A QA run of the request: phase {@code RELEASE_REQUEST}, from {@code ReleaseRequestChanged}. */
  private static void qa(CiRun run, String request) {
    run.phase = CiRunPhase.RELEASE_REQUEST;
    run.releaseRequestId = request;
    run.triggerEventName = "ReleaseRequestChanged";
    run.configPath = ".config/qits/release-request.yml";
  }

  /** Until when {@link #aFailedRunAwaitingADeferredRetry}'s run waits for its retry. */
  private static final Instant DEFERRED_UNTIL = Instant.parse("2026-01-01T02:00:00Z");

  /** A finished event-triggered run, {@code minute} minutes after {@link #SEEDED_AT}. */
  private static CiRun run(String id, String repo, String branch, int minute, CiRunStatus status) {
    Instant at = SEEDED_AT.plus(Duration.ofMinutes(minute));
    CiRun run = new CiRun();
    run.id = id;
    run.repoId = repo;
    run.projectId = "contract-project";
    run.repoName = "contract-service";
    run.branch = branch;
    run.commitSha = String.format("%040x", minute);
    run.status = status;
    run.triggerType = CiTriggerType.EVENT;
    run.triggerEventId = String.format("contract-event-%d", minute);
    run.createdAt = at;
    run.startedAt = at.plusSeconds(5);
    run.finishedAt = at.plusSeconds(50);
    return run;
  }
}
