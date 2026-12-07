package eu.wohlben.qits.ci.contracts;

import static io.restassured.RestAssured.given;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.eventstream.contracts.PublishedEvents;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * <b>Records qits-ci's provider golden masters</b> (epic qits-112) — {@code golden-masters/} at the
 * repository root, which the release publishes as {@code @qits/ci-golden-masters} and {@code
 * eu.wohlben.qits:qits-ci-golden-masters}, and which consumers write their pacts against. It works
 * as qits-projects' and qits-events' recorders do.
 *
 * <p>For each (state, operation) pair in {@link #INTERACTIONS} it runs the state ({@link
 * ProviderStates}), calls the endpoint through REST-assured as the {@code %test} dev user, keeps
 * only the list entries the state created, freezes ids and instants ({@link Freezer}) and renders
 * {@code golden-masters/<state-slug>/<operationId>.json}; then it renders {@code
 * golden-masters/index.json} describing all of them.
 *
 * <p><b>A query value may name a state param</b> ({@code {repositoryId}}), as a path can. The index
 * records the value sent, frozen. A consumer's pact matches that query literally, so the frozen
 * value must be the value sent: a state whose ids freeze to something else fails here.
 *
 * <p>An answer with no body (a 204, a 401) is recorded as JSON {@code null}: only its status is the
 * contract.
 *
 * <p>It <b>compares by default</b> and fails with a unified diff per differing file — including a
 * committed {@code .json} no interaction produces any more. {@code -Dgolden.update=true} (or {@code
 * QITS_GOLDEN_UPDATE=true}) rewrites instead, and deletes such stale files; see {@link
 * GoldenFiles}.
 *
 * <p><b>Each operation's entry names the events its request published</b> (qits-3315, epic
 * qits-3178): {@code "publishes"}, the sorted distinct {@code QitsEvent.name()}s {@link
 * PublishedEvents} saw between the state being set up and the response being read — one request's
 * window, so nothing the state itself published counts, and nothing published after the response
 * returned is recorded. Written only where the list is not empty; {@code "publishesRecorded":
 * true} at the top says the index carries the key at all.
 */
@QuarkusTest
class GoldenMasterRecordingTest {

  static final int FORMAT_VERSION = 1;

  /** The provider as the index names it: the application name. A pact names the repository. */
  static final String PROVIDER = "qits-ci";

  /**
   * One recorded interaction.
   *
   * @param query the query sent; a value {@code {name}} is the state's param of that name
   * @param listFilteredTo the arrays ({@code $.a.b} paths, comma-separated) reduced to the entries
   *     the state created, or null — the index's {@code frozen.listFilteredTo}
   * @param requestBody the JSON a write sends, recorded into the index as the operation's {@code
   *     body} so a consumer's pact sends the same; null for a read and for a write whose operation
   *     takes no body (the openapi says which — the recording fails on a mismatch). A {@code {param}}
   *     in it is expanded from the state's params as a path's is, and recorded unexpanded
   * @param headers request headers a consumer sends because the answer depends on them — the
   *     bearer a door judges ({@link ContractBearers}); a {@code {param}} in a value is expanded and
   *     recorded unexpanded, as the index's {@code headers}
   */
  record Interaction(
      String state,
      String operationId,
      String method,
      String path,
      Map<String, String> query,
      int status,
      String listFilteredTo,
      String requestBody,
      Map<String, String> headers) {

    /** A read: no body, no header. */
    Interaction(
        String state,
        String operationId,
        String method,
        String path,
        Map<String, String> query,
        int status,
        String listFilteredTo) {
      this(state, operationId, method, path, query, status, listFilteredTo, null, Map.of());
    }
  }

  private static Interaction read(String state, String operationId, String path) {
    return new Interaction(state, operationId, "GET", path, Map.of(), 200, null);
  }

  private static Interaction write(
      String state, String operationId, String method, String path, int status, String body) {
    return new Interaction(
        state, operationId, method, path, Map.of(), status, null, body, Map.of());
  }

  /** The header a door that judges the caller's token reads: the state's {@code authorization}. */
  private static final Map<String, String> BEARER = Map.of("Authorization", "{authorization}");

  private static final String REPORTS =
      ProviderStates.A_RUN_WITH_REPORTS_FAILING_TESTS_AND_COVERAGE;

  private static final String RETRIES = ProviderStates.A_FAILED_RUN_THAT_RETRIES_ANOTHER;

  /**
   * qits-maintenance's targeted bump trigger, as its {@code CiClient.trigger} sends it: the bump's
   * row id as {@code eventId} (the dedupe key), the repository by name, no changes.
   */
  private static final String MAINTENANCE_BUMP =
      """
      {"name":"MaintenanceBump","eventId":"{eventId}","payload":{"repository":"{repositoryName}",\
      "group":"targeted","branch":"{branch}","baseRef":"main","changes":[]}}""";

  /**
   * qits-maintenance's release-request automation trigger, as its {@code
   * CiClient.triggerAutomation} sends it: the bump's row id as {@code eventId}, the kind, the
   * repository by name, the request and its fold, the base ref and the automation's branch, and the
   * paths its postlude may stage.
   */
  private static final String RELEASE_REQUEST_AUTOMATION =
      """
      {"name":"ReleaseRequestAutomation","eventId":"{bumpId}","payload":{"kind":"{kind}",\
      "repository":"{repositoryName}","requestId":"{requestId}","foldSha":"{foldSha}",\
      "baseRef":"main","branch":"{branch}","commitPaths":["docs/"]}}""";

  /** The body the screenshot record PUT sends: {@link ProviderStates#SCREENSHOT_RECORD}. */
  private static final String SCREENSHOT_RECORD_BODY =
      """
      {"sourcesTree":"cccccccccccccccccccccccccccccccccccccccc",\
      "scriptSha256":"dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd",\
      "references":[\
      {"path":".baselines/src/app/home/__screenshots__/home.spec.ts/home-desktop.png.ref",\
      "sha256":"1111111111111111111111111111111111111111111111111111111111111111","size":48213},\
      {"path":".baselines/src/app/home/__screenshots__/home.spec.ts/home-mobile.png.ref",\
      "sha256":"2222222222222222222222222222222222222222222222222222222222222222","size":20117}],\
      "files":[{"path":"src/testing/browser/routes.json","content":"eyJyb3V0ZXMiOlsiLyJdfQ=="}]}""";

  /**
   * Every (state, operation) a consumer reads. The first three are qits-landing-app's release request
   * page; the rest are qits-1149's: qits-bootstrap-cli, qits-platform-access-cli,
   * qits-maintenance-service, qits-projects-service, qits-artifacts-service,
   * qits-orchestrator-service (and qits-ci-runner-daemon, whose register door went with the CI
   * runner in epic qits-1481, with every /ci/api/runners read). Which consumer asked for which is the
   * round-2 states table's ({@code qits-ci-service-states.md}).
   */
  static final List<Interaction> INTERACTIONS =
      List.of(
          new Interaction(
              ProviderStates.A_REPOSITORY_WITH_THE_RUNS_OF_A_RELEASE_REQUEST,
              "listRuns",
              "GET",
              "/ci/api/runs",
              Map.of("repositoryId", "{repositoryId}", "limit", "100"),
              200,
              "$.runs"),
          read(REPORTS, "listRunReports", "/ci/api/runs/{runId}/reports"),
          read(REPORTS, "getRunReport", "/ci/api/runs/{runId}/reports/{reportId}"),
          read(REPORTS, "getRunBaseline", "/ci/api/runs/{runId}/baseline"),
          read(
              REPORTS,
              "listRunBaselineReports",
              "/ci/api/runs/{runId}/baseline/reports/test-results"),
          new Interaction(
              ProviderStates.A_GREEN_RELEASE_RUN,
              "listRuns",
              "GET",
              "/ci/api/runs",
              Map.of("repositoryId", "{repositoryId}", "limit", "20"),
              200,
              "$.runs"),
          read(RETRIES, "getRun", "/ci/api/runs/{runId}"),
          write(RETRIES, "retryRun", "POST", "/ci/api/runs/{runId}/retry", 202, null),
          new Interaction(
              RETRIES,
              "listRuns",
              "GET",
              "/ci/api/runs",
              Map.of("repositoryId", "{repositoryId}", "limit", "100"),
              200,
              "$.runs"),
          read(ProviderStates.A_RUNNING_RUN, "getRun", "/ci/api/runs/{runId}"),
          new Interaction(
              ProviderStates.A_RUNNING_RUN,
              "putRunStepReport",
              "PUT",
              "/ci/api/runs/{runId}/steps/1/reports/test-results",
              Map.of(),
              204,
              null,
              """
              {"kindVersion":1,\
              "highlights":[{"severity":"bad","text":"1 test failed","metric":"tests.failed",\
              "value":1.0,"delta":null}],"baseline":null,\
              "payload":{"totals":{"tests":128,"passed":127,"failed":1,"errored":0,"skipped":0,\
              "durationMs":44400}}}""",
              BEARER),
          write(
              ProviderStates.A_RUNNING_RUN,
              "cancelRun",
              "POST",
              "/ci/api/runs/{runId}/cancel",
              202,
              """
              {"reason":"..."}"""),
          new Interaction(
              ProviderStates.A_REPOSITORY_WHOSE_RELEASE_RECIPE_SELECTS_SCM_RELEASE,
              "triggerEvent",
              "POST",
              "/ci/api/events/trigger",
              Map.of(),
              200,
              null,
              """
              {"name":"SCMRelease","payload":{"branch":"{version}","commitSha":"{commitSha}",\
              "projectId":"{projectId}","repository":"{repositoryId}",\
              "repositoryName":"{repositoryName}","version":"{version}"}}""",
              Map.of()),
          new Interaction(
              ProviderStates.THE_MACHINE_GATE_IS_ON,
              "triggerEvent",
              "POST",
              "/ci/api/events/trigger",
              Map.of(),
              401,
              null,
              "{}",
              BEARER),
          new Interaction(
              ProviderStates.A_RUN_QUEUE_WITH_A_RUN_WAITING,
              "getRunQueue",
              "GET",
              "/ci/api/runs/queue",
              Map.of(),
              200,
              "$.running,$.queued"),
          read(ProviderStates.A_PINNED_DAEMON, "getDaemonPin", "/ci/api/daemon"),
          read(
              ProviderStates.A_RELEASED_VERSION_WITH_ARTIFACT_DECISIONS,
              "listReleaseArtifacts",
              "/ci/api/repositories/{repositoryId}/releases/{version}/artifacts"),
          write(
              ProviderStates.A_RELEASE_REQUEST_WITH_RUNS_IN_FLIGHT,
              "cancelReleaseRequestRuns",
              "POST",
              "/ci/api/runs/cancellations",
              202,
              """
              {"repoId":"{repositoryId}","releaseRequestId":"{releaseRequestId}"}"""),
          write(
              ProviderStates.A_RELEASE_REQUEST_WHOSE_QA_RUN_FAILED,
              "rerunReleaseRequestPhase",
              "POST",
              "/ci/api/runs/rerun",
              202,
              """
              {"repoId":"{repositoryId}","releaseRequestId":"{releaseRequestId}",\
              "phase":"RELEASE_REQUEST"}"""),
          new Interaction(
              ProviderStates.A_REPOSITORY_THAT_DECLARES_A_RELEASE_PHASE,
              "getReleasePhase",
              "GET",
              "/ci/api/repositories/{repositoryId}/release-phase",
              Map.of("rev", "{rev}"),
              200,
              null),
          new Interaction(
              ProviderStates.A_COMMIT_WITH_A_RUN_IN_FLIGHT,
              "listActiveRuns",
              "GET",
              "/ci/api/runs/active",
              Map.of(),
              200,
              "$.runs"),
          read(
              ProviderStates.A_RELEASE_RUN_WHOSE_GATE_RUN_HAS_REPORTS,
              "listRunGateReports",
              "/ci/api/runs/{runId}/gate/reports"),
          // --- qits-1149's second round: what the callers on that ticket read and had no state for
          new Interaction(
              ProviderStates.NO_RUN_WITH_THE_GIVEN_ID,
              "getRun",
              "GET",
              "/ci/api/runs/{runId}",
              Map.of(),
              404,
              null),
          write(
              ProviderStates.NO_RUN_WITH_THE_GIVEN_ID,
              "retryRun",
              "POST",
              "/ci/api/runs/{runId}/retry",
              404,
              null),
          write(ProviderStates.A_RUNNING_RUN, "retryRun", "POST", "/ci/api/runs/{runId}/retry", 409, null),
          read(ProviderStates.A_FAILED_RUN_RETRIED_AUTOMATICALLY, "getRun", "/ci/api/runs/{runId}"),
          read(
              ProviderStates.A_FAILED_RUN_AWAITING_A_DEFERRED_RETRY,
              "getRun",
              "/ci/api/runs/{runId}"),
          write(
              ProviderStates.A_RELEASE_REQUEST_WITH_QA_RUNS_IN_FLIGHT,
              "cancelReleaseRequestRuns",
              "POST",
              "/ci/api/runs/cancellations",
              202,
              """
              {"repoId":"{repositoryId}","releaseRequestId":"{releaseRequestId}",\
              "phase":"RELEASE_REQUEST"}"""),
          write(
              ProviderStates.NO_CANDIDATE_REPOSITORY_CAN_BE_READ,
              "triggerEvent",
              "POST",
              "/ci/api/events/trigger",
              503,
              MAINTENANCE_BUMP),
          write(
              ProviderStates.A_REPOSITORY_WITH_NO_PIPELINE_FOR_THE_EVENT,
              "triggerEvent",
              "POST",
              "/ci/api/events/trigger",
              200,
              MAINTENANCE_BUMP),
          write(
              ProviderStates.A_REPOSITORY_A_MAINTENANCE_BUMP_TARGETS,
              "triggerEvent",
              "POST",
              "/ci/api/events/trigger",
              200,
              MAINTENANCE_BUMP),
          // --- qits-1149's third round
          write(
              ProviderStates.A_REPOSITORY_WITH_A_RELEASE_REQUEST_AUTOMATION_PLATFORM_PIPELINE,
              "triggerEvent",
              "POST",
              "/ci/api/events/trigger",
              200,
              RELEASE_REQUEST_AUTOMATION),
          new Interaction(
              ProviderStates.A_REPOSITORY_WITH_RUNS_TO_FIND_BY_THE_START_OF_AN_ID,
              "listRuns",
              "GET",
              "/ci/api/runs",
              Map.of("repositoryId", "{repositoryId}"),
              200,
              "$.runs"),
          new Interaction(
              ProviderStates.A_REPOSITORY_WITH_ITS_30_MOST_RECENT_RUNS,
              "listRuns",
              "GET",
              "/ci/api/runs",
              Map.of("repositoryId", "{repositoryId}", "limit", "30"),
              200,
              "$.runs"),
          // --- qits-1920: qits-projects-service reads a failed QA run's stale-outputs report: the
          // listing for its highlight, the report itself for the payload's regenerate commands
          read(
              ProviderStates.A_FAILED_QA_RUN_WITH_STALE_OUTPUTS,
              "listRunReports",
              "/ci/api/runs/{runId}/reports"),
          read(
              ProviderStates.A_FAILED_QA_RUN_WITH_STALE_OUTPUTS,
              "getRunReport",
              "/ci/api/runs/{runId}/reports/{staleOutputsReportId}"),
          // --- qits-1922: the three no-golden-master operations
          new Interaction(
              ProviderStates.A_REPOSITORY_WITH_A_FINISHED_RUN,
              "listRepositoryIds",
              "GET",
              "/ci/api/repositories",
              Map.of(),
              200,
              "$.repositoryIds"),
          new Interaction(
              ProviderStates.A_REPOSITORY_WITH_A_FINISHED_RUN,
              "listRepositorySummaries",
              "GET",
              "/ci/api/repositories/summary",
              Map.of(),
              200,
              "$.repositories"),
          new Interaction(
              ProviderStates.A_REPOSITORY_WITH_A_FINISHED_RUN,
              "listFinishedRuns",
              "GET",
              "/ci/api/runs/finished",
              Map.of("limit", "100"),
              200,
              "$.runs"),
          // --- qits-2314: qits-landing-app's projects/:slug/ci page, populated and empty
          new Interaction(
              ProviderStates.A_PROJECT_WHOSE_REPOSITORIES_HAVE_RUNS,
              "listRepositorySummaries",
              "GET",
              "/ci/api/repositories/summary",
              Map.of(),
              200,
              "$.repositories"),
          new Interaction(
              ProviderStates.A_PROJECT_WHOSE_REPOSITORIES_HAVE_RUNS,
              "listActiveRuns",
              "GET",
              "/ci/api/runs/active",
              Map.of(),
              200,
              "$.runs"),
          new Interaction(
              ProviderStates.NO_RUNS_RECORDED,
              "listRepositorySummaries",
              "GET",
              "/ci/api/repositories/summary",
              Map.of(),
              200,
              "$.repositories"),
          new Interaction(
              ProviderStates.NO_RUNS_RECORDED,
              "listActiveRuns",
              "GET",
              "/ci/api/runs/active",
              Map.of(),
              200,
              "$.runs"),
          new Interaction(
              ProviderStates.RUNS_ONLY_OF_REPOSITORIES_OUTSIDE_THE_PROJECT,
              "listRepositorySummaries",
              "GET",
              "/ci/api/repositories/summary",
              Map.of(),
              200,
              "$.repositories"),
          new Interaction(
              ProviderStates.RUNS_ONLY_OF_REPOSITORIES_OUTSIDE_THE_PROJECT,
              "listActiveRuns",
              "GET",
              "/ci/api/runs/active",
              Map.of(),
              200,
              "$.runs"),
          // --- qits-2320: qits-landing-app's projects/:slug/ci/:repo page, populated and empty
          new Interaction(
              ProviderStates.A_REPOSITORY_OF_THE_PROJECT_WITH_A_RUN_HISTORY,
              "listRuns",
              "GET",
              "/ci/api/runs",
              Map.of("repositoryId", "{repositoryId}", "limit", "100"),
              200,
              "$.runs"),
          new Interaction(
              ProviderStates.A_REPOSITORY_OF_THE_PROJECT_WITH_NO_RUNS,
              "listRuns",
              "GET",
              "/ci/api/runs",
              Map.of("repositoryId", "{repositoryId}", "limit", "100"),
              200,
              "$.runs"),
          // --- qits-2321: qits-landing-app's run page, a run of contract-service finished, running
          // and queued, with what the page can press on each
          read(ProviderStates.A_FINISHED_RUN_OF_THE_PROJECT, "getRun", "/ci/api/runs/{runId}"),
          read(
              ProviderStates.A_FINISHED_RUN_OF_THE_PROJECT,
              "listRunReports",
              "/ci/api/runs/{runId}/reports"),
          write(
              ProviderStates.A_FINISHED_RUN_OF_THE_PROJECT,
              "retryRun",
              "POST",
              "/ci/api/runs/{runId}/retry",
              202,
              null),
          read(ProviderStates.A_RUNNING_RUN_OF_THE_PROJECT, "getRun", "/ci/api/runs/{runId}"),
          write(
              ProviderStates.A_RUNNING_RUN_OF_THE_PROJECT,
              "cancelRun",
              "POST",
              "/ci/api/runs/{runId}/cancel",
              202,
              """
              {"reason":"..."}"""),
          read(ProviderStates.A_QUEUED_RUN_OF_THE_PROJECT, "getRun", "/ci/api/runs/{runId}"),
          // --- qits-3449: the CLI's screenshot records, read and written with the run's own token
          new Interaction(
              ProviderStates.A_RUNNING_QA_RUN_WITH_A_SCREENSHOT_RECORD,
              "getRunScreenshotRecord",
              "GET",
              "/ci/api/runs/{runId}/screenshot-records/{key}",
              Map.of(),
              200,
              null,
              null,
              BEARER),
          new Interaction(
              ProviderStates.A_RUNNING_QA_RUN_WITH_NO_SCREENSHOT_RECORD,
              "getRunScreenshotRecord",
              "GET",
              "/ci/api/runs/{runId}/screenshot-records/{key}",
              Map.of(),
              404,
              null,
              null,
              BEARER),
          new Interaction(
              ProviderStates.A_RUNNING_SCREENSHOT_BASELINES_AUTOMATION_WITH_NO_SCREENSHOT_RECORD,
              "putRunScreenshotRecord",
              "PUT",
              "/ci/api/runs/{runId}/screenshot-records/{key}",
              Map.of(),
              200,
              null,
              SCREENSHOT_RECORD_BODY,
              BEARER));


  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Pattern TEMPLATE_PARAM = Pattern.compile("\\{([A-Za-z][A-Za-z0-9]*)}");

  @Inject ProviderStates states;

  /** The bus's test observer: which events one recorded request published (qits-3315). */
  @Inject PublishedEvents published;

  /**
   * The committed index's frozen params, slug → param → frozen value: what pins a param's frozen id
   * numbers ({@link Freezer#seed(Map, Map)}), read once before recording.
   */
  private Map<String, Map<String, String>> committedParams = Map.of();

  @Test
  void goldenMastersMatchTheProvider() throws IOException {
    Path dir = GoldenFiles.repositoryRoot().resolve("golden-masters");
    boolean update = GoldenFiles.updating();
    List<String> failures = new ArrayList<>();
    Set<String> written = new TreeSet<>();

    // slug -> recorded state, sorted by slug; operations sorted by operationId below
    Map<String, ObjectNode> indexStates = new TreeMap<>();
    Map<String, Map<String, ObjectNode>> indexOperations = new TreeMap<>();

    committedParams = committedParams(dir.resolve("index.json"));
    Set<String> takesBody = operationsTakingABody();
    for (Interaction interaction : INTERACTIONS) {
      if ((interaction.requestBody() != null) != takesBody.contains(interaction.operationId())) {
        failures.add(
            interaction.operationId()
                + (interaction.requestBody() != null
                    ? " takes no request body, but the recording sends one: record null."
                    : " takes a request body, but the recording sends none."));
      }
      Recorded recorded = record(interaction);
      String slug = ProviderStates.slug(interaction.state());
      String file = slug + "/" + interaction.operationId() + ".json";

      ObjectNode state = indexStates.get(slug);
      if (state == null) {
        state = JsonNodeFactory.instance.objectNode();
        state.put("name", interaction.state());
        state.put("slug", slug);
        state.set("params", recorded.params());
        state.set("dependsOn", JsonNodeFactory.instance.arrayNode());
        indexStates.put(slug, state);
      } else if (!state.get("params").equals(recorded.params())) {
        failures.add("State '" + interaction.state() + "' froze to different params per operation");
      }

      ObjectNode operation = JsonNodeFactory.instance.objectNode();
      operation.put("operationId", interaction.operationId());
      operation.put("method", interaction.method());
      operation.put("path", interaction.path());
      if (!recorded.query().isEmpty()) {
        ObjectNode query = operation.putObject("query");
        recorded.query().forEach(query::put);
      }
      if (!interaction.headers().isEmpty()) {
        ObjectNode headers = operation.putObject("headers");
        new TreeMap<>(interaction.headers()).forEach(headers::put);
      }
      if (interaction.requestBody() != null) {
        operation.set("body", JSON.readTree(interaction.requestBody()));
      }
      operation.put("status", interaction.status());
      operation.put("file", file);
      ObjectNode frozen = operation.putObject("frozen");
      frozen.set("ids", strings(recorded.freezer().idPaths()));
      frozen.set("instants", strings(recorded.freezer().instantPaths()));
      frozen.set("strings", strings(recorded.freezer().stringPaths()));
      if (interaction.listFilteredTo() == null) {
        frozen.putNull("listFilteredTo");
      } else {
        frozen.put("listFilteredTo", interaction.listFilteredTo());
      }
      putPublishes(operation, recorded.publishes());
      if (indexOperations
              .computeIfAbsent(slug, k -> new TreeMap<>())
              .put(interaction.operationId(), operation)
          != null) {
        failures.add("Duplicate interaction " + file);
      }

      written.add(file);
      check(dir.resolve(file), GoldenJson.render(recorded.body()), update, failures);
    }

    ObjectNode index = JsonNodeFactory.instance.objectNode();
    index.put("formatVersion", FORMAT_VERSION);
    index.put("provider", PROVIDER);
    index.put("publishesRecorded", true);
    ArrayNode stateArray = index.putArray("states");
    indexStates.forEach(
        (slug, state) -> {
          ArrayNode operations = state.putArray("operations");
          indexOperations.get(slug).values().forEach(operations::add);
          stateArray.add(state);
        });
    written.add("index.json");
    check(dir.resolve("index.json"), GoldenJson.render(index), update, failures);

    for (String stale : committedJson(dir)) {
      if (written.contains(stale)) {
        continue;
      }
      if (update) {
        Files.delete(dir.resolve(stale));
      } else {
        failures.add(
            dir.resolve(stale)
                + " is committed but no interaction records it any more — rerun with"
                + " -Dgolden.update=true to delete it.");
      }
    }

    if (!failures.isEmpty()) {
      throw new AssertionError(String.join("\n\n", failures));
    }
  }

  /** Whether {@code e}'s cause chain holds a socket read timeout. */
  private static boolean readTimedOut(Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof SocketTimeoutException) {
        return true;
      }
    }
    return false;
  }

  /**
   * The threads inside this application's own code at the moment of a timed-out call, each with
   * its state and its innermost frames, innermost first: where the unanswered request is stuck.
   */
  static String stuckRequestThreads() {
    StringBuilder out = new StringBuilder();
    for (Map.Entry<Thread, StackTraceElement[]> entry : Thread.getAllStackTraces().entrySet()) {
      Thread thread = entry.getKey();
      StackTraceElement[] frames = entry.getValue();
      if (thread == Thread.currentThread()
          || Stream.of(frames).noneMatch(f -> f.getClassName().startsWith("eu.wohlben.qits.ci."))) {
        continue;
      }
      out.append(out.isEmpty() ? "" : " || ")
          .append(thread.getName())
          .append(" [")
          .append(thread.getState())
          .append("]: ");
      for (int i = 0; i < Math.min(frames.length, 25); i++) {
        out.append(i == 0 ? "" : " < ").append(frames[i]);
      }
    }
    return out.isEmpty() ? "no thread is inside qits-ci's code" : out.toString();
  }

  private static void check(Path golden, String actual, boolean update, List<String> failures) {
    String failure = GoldenFiles.check(golden, actual, update, UnaryOperator.identity());
    if (failure != null) {
      failures.add(failure);
    }
  }

  /**
   * One interaction's frozen answer, its frozen params, the frozen query (keys sorted) and what was
   * frozen where.
   */
  record Recorded(
      JsonNode body,
      ObjectNode params,
      Map<String, String> query,
      Freezer freezer,
      List<String> publishes) {}

  /**
   * An operation's {@code publishes}: the sorted distinct event names its request published, and no
   * key at all when it published none. Package-private for the machinery test.
   */
  static void putPublishes(ObjectNode operation, List<String> publishes) {
    if (!publishes.isEmpty()) {
      operation.set("publishes", strings(new TreeSet<>(publishes).stream().toList()));
    }
  }

  private Recorded record(Interaction interaction) throws IOException {
    ProviderStates.Setup setup = states.setUp(interaction.state());
    try {
      return recordIn(interaction, setup);
    } finally {
      states.cleanUp();
    }
  }

  private Recorded recordIn(Interaction interaction, ProviderStates.Setup setup)
      throws IOException {
    Map<String, String> params = setup.params();
    Map<String, String> sent = new TreeMap<>();
    interaction.query().forEach((k, v) -> sent.put(k, expand(v, params)));

    var request = given().queryParams(sent);
    for (Map.Entry<String, String> header : interaction.headers().entrySet()) {
      request = request.header(header.getKey(), expand(header.getValue(), params));
    }
    if (!interaction.headers().containsKey("Authorization")) {
      // A recorded call without a bearer names no caller of its own, so the suite names one rather
      // than leaning on a forward-auth dev user (epic qits-543, qits-1359): the daemon pin is a
      // platform peer's read (qits:system), everything else a signed-in operator's. The header is
      // sent, not recorded, so the golden master stays the consumer's shape.
      request =
          request.header(
              "Authorization",
              interaction.path().startsWith("/ci/api/daemon")
                  ? ContractBearers.bearer("a-platform-service", "qits:system")
                  : ContractBearers.bearer("an-operator", "qits:admin"));
    }
    if (interaction.requestBody() != null) {
      request =
          request.contentType("application/json").body(expand(interaction.requestBody(), params));
    } else {
      // As a browser sends a body-less call: RestAssured would otherwise add a form content type.
      request = request.noContentType();
    }
    Response response;
    String raw;
    List<String> publishes;
    // The window is this one request: opened after the state is set up (record() ran setUp before
    // this), so nothing the state published counts, and closed once the answer is read — before
    // record()'s cleanUp() deletes what the state made.
    published.start();
    try {
      try {
        response = request.when().request(interaction.method(), expand(interaction.path(), params));
      } catch (Exception e) {
        // Exception, not RuntimeException: REST-assured runs on Groovy, which throws the checked
        // SocketTimeoutException undeclared, so a RuntimeException catch never sees it (qits-2832).
        if (!readTimedOut(e)) {
          throw e;
        }
        // qits-2832: a bare `SocketTimeout Read timed out` at this line named neither the call nor
        // where the provider sat, and a CI run keeps only the log's tail. Say both, in the one line
        // surefire's summary prints, while the stuck request is still running server-side.
        throw new AssertionError(
            interaction.method()
                + " "
                + interaction.path()
                + " in state '"
                + interaction.state()
                + "' got no answer within the client's read timeout; "
                + stuckRequestThreads(),
            e);
      }
      raw = response.asString();
    } finally {
      publishes = published.stop();
    }
    if (response.statusCode() != interaction.status()) {
      throw new AssertionError(
          interaction.method()
              + " "
              + interaction.path()
              + " in state '"
              + interaction.state()
              + "' answered "
              + response.statusCode()
              + ", expected "
              + interaction.status()
              + ": "
              + raw);
    }
    // An answer with no body (204, a 401 challenge) is recorded as JSON null: there is nothing to
    // bind, only the status.
    JsonNode parsed = raw == null || raw.isBlank() ? NullNode.getInstance() : JSON.readTree(raw);
    // Only the ids: a sha or a version param could match another suite's rows by accident.
    List<String> created =
        params.values().stream().filter(v -> Freezer.UUID.matcher(v).matches()).toList();
    JsonNode body = recordable(parsed, interaction, created);

    Freezer freezer =
        new Freezer()
            .seed(
                params,
                committedParams.getOrDefault(ProviderStates.slug(interaction.state()), Map.of()))
            .uniqueTokens(setup.uniqueTokens());
    ObjectNode frozenParams = JsonNodeFactory.instance.objectNode();
    params.forEach((k, v) -> frozenParams.put(k, freezer.freezeParam(v)));
    Map<String, String> query = new TreeMap<>();
    sent.forEach(
        (k, v) -> {
          String frozen = freezer.freezeParam(v);
          if (!frozen.equals(v)) {
            // A pact matches the query literally, so it would ask for a repository nobody seeded.
            throw new IllegalStateException(
                "State '"
                    + interaction.state()
                    + "' sent "
                    + k
                    + "="
                    + v
                    + ", which freezes to "
                    + frozen
                    + ": seed ids that are already frozen (Freezer.frozenId)");
          }
          query.put(k, frozen);
        });
    return new Recorded(freezer.freeze(body), frozenParams, query, freezer, publishes);
  }

  /**
   * The answer reduced to what the state controls: the {@code listFilteredTo} array keeps only the
   * entries mentioning an id the state created (its param values).
   */
  static JsonNode recordable(
      JsonNode body, Interaction interaction, Collection<String> createdIds) {
    JsonNode out = body.deepCopy();
    if (interaction.listFilteredTo() == null) {
      return out;
    }
    for (String path : interaction.listFilteredTo().split(",")) {
      ArrayNode list = array(out, path.strip());
      ArrayNode kept = JsonNodeFactory.instance.arrayNode();
      for (JsonNode entry : list) {
        String text = entry.toString();
        if (createdIds.stream().anyMatch(text::contains)) {
          kept.add(entry);
        }
      }
      list.removeAll();
      list.addAll(kept);
    }
    return out;
  }

  /** The array at a {@code $.a.b} path — the only JSONPath shape the table uses. */
  private static ArrayNode array(JsonNode root, String path) {
    if (!path.startsWith("$.")) {
      throw new IllegalArgumentException("Only $.a.b paths are supported: " + path);
    }
    JsonNode node = root;
    for (String segment : path.substring(2).split("\\.")) {
      node = node.path(segment);
    }
    if (!node.isArray()) {
      throw new IllegalStateException(path + " is not an array in " + root);
    }
    return (ArrayNode) node;
  }

  /** The operationIds whose operation declares a request body, read off the served openapi. */
  private static Set<String> operationsTakingABody() throws IOException {
    JsonNode paths =
        JSON.readTree(
                given()
                    .when()
                    .get("/ci/q/openapi?format=json")
                    .then()
                    .statusCode(200)
                    .extract()
                    .asString())
            .path("paths");
    Set<String> ids = new TreeSet<>();
    paths.forEach(
        path ->
            path.forEach(
                operation -> {
                  if (operation.has("operationId") && operation.has("requestBody")) {
                    ids.add(operation.get("operationId").asText());
                  }
                }));
    return ids;
  }

  /** The template with every {@code {param}} replaced by the state's value. */
  private static String expand(String template, Map<String, String> params) {
    Matcher m = TEMPLATE_PARAM.matcher(template);
    StringBuilder out = new StringBuilder();
    while (m.find()) {
      String value = params.get(m.group(1));
      if (value == null) {
        throw new IllegalStateException(
            template + " names {" + m.group(1) + "}, which the state does not return");
      }
      m.appendReplacement(out, Matcher.quoteReplacement(value));
    }
    m.appendTail(out);
    return out.toString();
  }

  private static ArrayNode strings(List<String> values) {
    ArrayNode out = JsonNodeFactory.instance.arrayNode();
    values.forEach(out::add);
    return out;
  }

  /**
   * slug → frozen params of every state in the committed index ({@code states[].slug}, {@code
   * states[].params}); empty when there is no index yet.
   */
  static Map<String, Map<String, String>> committedParams(Path index) throws IOException {
    if (!Files.isRegularFile(index)) {
      return Map.of();
    }
    Map<String, Map<String, String>> out = new TreeMap<>();
    for (JsonNode state : JSON.readTree(index.toFile()).path("states")) {
      Map<String, String> params = new TreeMap<>();
      state
          .path("params")
          .fields()
          .forEachRemaining(p -> params.put(p.getKey(), p.getValue().asText()));
      out.put(state.path("slug").asText(), params);
    }
    return out;
  }

  /** Every committed {@code .json} under the directory, relative and {@code /}-separated. */
  private static List<String> committedJson(Path dir) throws IOException {
    if (!Files.isDirectory(dir)) {
      return List.of();
    }
    try (Stream<Path> files = Files.walk(dir)) {
      return files
          .filter(Files::isRegularFile)
          .filter(p -> p.getFileName().toString().endsWith(".json"))
          .map(p -> dir.relativize(p).toString().replace('\\', '/'))
          .sorted()
          .toList();
    }
  }
}
