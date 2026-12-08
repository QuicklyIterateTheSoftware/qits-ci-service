package eu.wohlben.qits.ci.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.control.CiScreenshotRecords;
import eu.wohlben.qits.ci.control.CiSlot;
import eu.wohlben.qits.ci.control.CiSourceChanges;
import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiRunPhase;
import eu.wohlben.qits.ci.entity.CiRunStatus;
import eu.wohlben.qits.ci.entity.CiScreenshotRecord;
import eu.wohlben.qits.ci.entity.CiTriggerType;
import eu.wohlben.qits.ci.entity.StepImages;
import eu.wohlben.qits.ci.idp.RunCommissions;
import eu.wohlben.qits.ci.idp.ScriptedRunTokens;
import eu.wohlben.qits.ci.persistence.CiRunRepository;
import eu.wohlben.qits.ci.persistence.CiScreenshotRecordContentRepository;
import eu.wohlben.qits.ci.persistence.CiScreenshotRecordRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.oidc.Claim;
import io.quarkus.test.security.oidc.OidcSecurity;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The screenshot record APIs (qits-3449): the run binding, the release request scope, who may write
 * and read, the key check, the path allowlist, the server-derived fields, the renderer of a
 * continued run, the fail-closed sources check against a stubbed git host, disagreements, dedupe and
 * retention. Runs on {@code
 * MachineGuardTest}'s profile, so it costs no extra Quarkus start.
 */
@QuarkusTest
@TestProfile(MachineGuardTest.GateOn.class)
class CiScreenshotRecordSurfaceTest {

  private static final String OWN_AUDIENCE = "qits-platform";

  private static final String RUN_SUBJECT = "tok-ci-run-screenshot-records";

  private static final String DIGEST =
      "registry.qits.example.test/qits/build-images/ci-slot@sha256:" + "c".repeat(64);

  private static final String OTHER_DIGEST =
      "registry.qits.example.test/qits/build-images/ci-slot@sha256:" + "d".repeat(64);

  private static final String TREE = "e".repeat(40);

  private static final String SCRIPT = "f".repeat(64);

  private static final String KEY = CiScreenshotRecords.keyOf(TREE, SCRIPT);

  private static final String REF_A = ".baselines/src/app/__screenshots__/a.spec.ts/a.png.ref";

  private static final String REF_B = ".baselines/src/app/__screenshots__/a.spec.ts/b.png.ref";

  private static final String ROUTES = "src/testing/browser/routes.json";

  private static final String RR_1 = "release/screenshot-app-rr-1";

  private static final String RR_2 = "release/screenshot-app-rr-2";

  /** A release request QA run's trigger. */
  private static final String QA_TRIGGER = "ReleaseRequestChanged";

  private static final String AUTOMATION_TRIGGER = "ReleaseRequestAutomation";

  private static final String RELEASE_TRIGGER = "SCMRelease";

  private static final String BODY =
      body(
          TREE,
          refEntry(REF_B, "2".repeat(64), 20) + "," + refEntry(REF_A, "1".repeat(64), 10),
          fileEntry(ROUTES, "e30="));

  @Inject CiRunRepository runs;

  @Inject CiScreenshotRecordRepository recordRows;

  @Inject CiScreenshotRecordContentRepository contents;

  @Inject CiScreenshotRecords records;

  private final List<String> seededRuns = new ArrayList<>();

  private String project;

  private ScriptedRunTokens tokens;

  private int minute;

  private ScriptedGitHost gitHost;

  @BeforeEach
  void seed() {
    project = "screenshot-project-" + UUID.randomUUID();
    tokens = new ScriptedRunTokens(RUN_SUBJECT);
    QuarkusMock.installMockForType(tokens, RunCommissions.class);
    gitHost = new ScriptedGitHost();
    QuarkusMock.installMockForType(gitHost, eu.wohlben.qits.ci.githost.HttpGitHostChanges.class);
  }

  @AfterEach
  void clean() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              recordRows.delete("projectId", project);
              contents.deleteUnused();
              seededRuns.forEach(runs::deleteById);
            });
    seededRuns.clear();
  }

  // --- writing and reading ----------------------------------------------------------------------

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void theRequestsAutomationWritesAndItsRunsReadAtTheSameCommit() {
    CiRun writer = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    // Identifying fields in the body are ignored: the run's row wins.
    String body =
        BODY.substring(0, BODY.length() - 1)
            + ",\"runId\":\"x\",\"commitSha\":\"x\",\"rendererImage\":\"x\",\"projectId\":\"x\""
            + ",\"releaseBranch\":\"release/x\"}";
    put(writer, KEY, body)
        .statusCode(200)
        .body("key", equalTo(KEY))
        .body("runId", equalTo(writer.id))
        .body("commitSha", equalTo(writer.commitSha))
        .body("rendererImage", equalTo(DIGEST))
        .body("references", equalTo(2))
        .body("files", equalTo(1));
    CiScreenshotRecord row = recordRows.list("runId", writer.id).get(0);
    assertEquals(records.kindScriptSha256(), row.kindScriptSha256);
    assertEquals(RR_1, row.releaseBranch);

    // The request's QA run at the fold.
    get(runAt(QA_TRIGGER, "{}", writer.commitSha), KEY)
        .statusCode(200)
        .body("key", equalTo(KEY))
        .body("rendererImage", equalTo(DIGEST))
        .body("releaseBranch", equalTo(RR_1))
        .body("sourcesTree", equalTo(TREE))
        .body("scriptSha256", equalTo(SCRIPT))
        .body("writers.size()", equalTo(1))
        .body("writers[0].runId", equalTo(writer.id))
        .body("writers[0].commitSha", equalTo(writer.commitSha))
        .body("writers[0].sourcesTree", equalTo(TREE))
        .body("references.size()", equalTo(2))
        .body("references[0].path", equalTo(REF_A))
        .body("references[0].sha256", equalTo("1".repeat(64)))
        .body("references[0].size", equalTo(10))
        .body("references[1].path", equalTo(REF_B))
        .body("files[0].path", equalTo(ROUTES))
        .body("files[0].content", equalTo("e30="));
    // The request's release run, and another automation of the request.
    get(releaseRun("screenshot-app-rr-1", writer.commitSha), KEY).statusCode(200);
    CiRun entityDiagram =
        runAt(AUTOMATION_TRIGGER,
            "{\"kind\":\"entity-diagram\",\"baseRef\":\"" + RR_1 + "\"}", writer.commitSha);
    get(entityDiagram, KEY).statusCode(200);
    assertEquals(0, gitHost.calls.size());
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void theRequestsQaRunAtACommitThatChangedOnlyOutputsReadsIt() {
    CiRun writer = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    put(writer, KEY, BODY).statusCode(200);
    CiRun reader = qaRun(CiRunStatus.RUNNING, DIGEST);
    gitHost.answer(
        reader.commitSha,
        writer.commitSha,
        changes(
            false,
            change(REF_A, null, "100644", "100644"),
            change(
                ".baselines/src/testing/browser/freezes/y.json.ref",
                ".baselines/src/testing/browser/freezes/x.json.ref",
                "100644",
                "100644"),
            change("src/testing/browser/routes.json", null, "100644", "100644"),
            change("src/testing/browser/renderer.txt", null, null, "100644")));
    get(reader, KEY)
        .statusCode(200)
        .body("writers.size()", equalTo(1))
        .body("writers[0].runId", equalTo(writer.id));
    assertEquals(List.of(reader.commitSha + ".." + writer.commitSha), gitHost.calls);
    // A freeze reference alone.
    CiRun freezeReader = qaRun(CiRunStatus.RUNNING, DIGEST);
    gitHost.answer(
        freezeReader.commitSha,
        writer.commitSha,
        changes(
            false,
            change(".baselines/src/testing/browser/freezes/src/a.html.ref", null, "100644", "100644")));
    get(freezeReader, KEY).statusCode(200);
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void anotherRequestsRecordIsNeverReturned() {
    CiRun writer = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    put(writer, KEY, BODY).statusCode(200);
    // Another request's QA run, release run and automation, all at the writer's commit.
    CiRun otherQa = runAt(QA_TRIGGER, "{}", writer.commitSha);
    QuarkusTransaction.requiringNew()
        .run(() -> runs.update("branch = ?1 where id = ?2", RR_2, otherQa.id));
    get(otherQa, KEY)
        .statusCode(404)
        .body("message", equalTo("no screenshot record of these sources in " + RR_2));
    get(releaseRun("screenshot-app-rr-2", writer.commitSha), KEY).statusCode(404);
    get(automationAt(RR_2, writer.commitSha), KEY).statusCode(404);
    // Runs of no request: a branch build, and a release run with no request id.
    CiRun branchBuild = runAt(null, null, writer.commitSha);
    get(branchBuild, KEY).statusCode(404).body("message", containsString("no release request"));
    CiRun bareRelease = runAt(RELEASE_TRIGGER, "{}", writer.commitSha);
    get(bareRelease, KEY).statusCode(404).body("message", containsString("no release request"));
    assertEquals(0, gitHost.calls.size());
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void onlyTheScreenshotBaselinesAutomationWrites() {
    put(qaRun(CiRunStatus.RUNNING, DIGEST), KEY, BODY)
        .statusCode(403)
        .body("message", containsString("screenshot-baselines"));
    CiRun branchBuild = run(null, null, CiRunStatus.RUNNING, DIGEST, null);
    QuarkusTransaction.requiringNew()
        .run(() -> runs.update("triggerType = ?1 where id = ?2", CiTriggerType.POST_RECEIVE,
            branchBuild.id));
    put(branchBuild, KEY, BODY).statusCode(403);
    put(releaseRun("screenshot-app-rr-1", "a".repeat(40)), KEY, BODY).statusCode(403);
    CiRun otherKind =
        run(AUTOMATION_TRIGGER, "{\"kind\":\"entity-diagram\",\"baseRef\":\"" + RR_1 + "\"}",
            CiRunStatus.RUNNING, DIGEST, null);
    put(otherKind, KEY, BODY).statusCode(403);
    // A screenshot-baselines automation of no release request has nowhere to record.
    put(automation(CiRunStatus.RUNNING, DIGEST, "main"), KEY, BODY)
        .statusCode(409)
        .body("message", containsString("no release request"));
    put(automation(CiRunStatus.RUNNING, DIGEST, "release/"), KEY, BODY).statusCode(409);
    assertEquals(0, recordRows.count("projectId", project));
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void aRowThatCannotBeVerifiedMeansRender() {
    CiRun writer = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    put(writer, KEY, BODY).statusCode(200);
    CiRun reader = qaRun(CiRunStatus.RUNNING, DIGEST);
    Map<String, Optional<CiSourceChanges.Changes>> answers = new LinkedHashMap<>();
    answers.put("a source file", changes(false, change("src/app/chip.ts", null, "100644", "100644")));
    answers.put("package-lock.json", changes(false, change("package-lock.json", null, "100644", "100644")));
    answers.put(".config", changes(false, change(".config/qits/release.yml", null, "100644", "100644")));
    answers.put("a source renamed into the outputs",
        changes(false, change("src/__screenshots__/x.ts", "src/app/x.ts", "100644", "100644")));
    answers.put("a gitlink", changes(false, change("lib/__screenshots__/sub", null, "160000", "160000")));
    answers.put("truncated", changes(true, change(REF_A, null, "100644", "100644")));
    answers.put("an error or no git host", Optional.empty());
    // Only the files the kind writes are outputs; anything else under their directories is a source.
    for (String source :
        List.of(
            "src/app/x/__screenshots__/evil.ts",
            "src/app/x/__screenshots__/a.png",
            ".baselines/src/app/x/__screenshots__/run.sh",
            "src/testing/browser/freezes/manifest.json")) {
      answers.put(source, changes(false, change(source, null, "100644", "100644")));
    }
    for (Map.Entry<String, Optional<CiSourceChanges.Changes>> answer : answers.entrySet()) {
      gitHost.answers.put(reader.commitSha + ".." + writer.commitSha, answer.getValue());
      get(reader, KEY)
          .statusCode(404)
          .body("message", containsString("render again"))
          .body("message", containsString(writer.commitSha));
    }
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void oneUnverifiableRowOfTwoIsNoPartialAnswer() {
    CiRun first = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    CiRun second = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    put(first, KEY, BODY).statusCode(200);
    put(second, KEY, BODY).statusCode(200);
    CiRun reader = qaRun(CiRunStatus.RUNNING, DIGEST);
    gitHost.answer(reader.commitSha, first.commitSha, changes(false, change(REF_A, null, "100644", "100644")));
    // The second writer's check fails: the git host does not answer for it.
    get(reader, KEY).statusCode(404).body("message", containsString(second.commitSha));
    gitHost.answer(reader.commitSha, second.commitSha, changes(false));
    get(reader, KEY)
        .statusCode(200)
        .body("writers.size()", equalTo(2))
        .body("writers[0].runId", equalTo(second.id))
        .body("writers[1].runId", equalTo(first.id));
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void anotherKindScriptIsNotServed() {
    CiRun writer = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    put(writer, KEY, BODY).statusCode(200);
    QuarkusTransaction.requiringNew()
        .run(() -> recordRows.update(
            "kindScriptSha256 = ?1 where runId = ?2", "0".repeat(64), writer.id));
    get(runAt(QA_TRIGGER, "{}", writer.commitSha), KEY).statusCode(404);
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void aContinuedRunRecordsTheRendererItsLeaseStartedWith() {
    CiRun starter = qaRun(CiRunStatus.SUCCESS, OTHER_DIGEST, false);
    CiRun middle = run(RELEASE_TRIGGER, "{}", CiRunStatus.SUCCESS, DIGEST, starter.id, false);
    String fold = String.format("%040x", minute + 1);
    CiRun continued =
        run(AUTOMATION_TRIGGER, automationPayload(RR_1, fold), CiRunStatus.RUNNING, DIGEST,
            middle.id);
    put(continued, KEY, BODY).statusCode(200).body("rendererImage", equalTo(OTHER_DIGEST));
    // A run at the same commit whose own lease pinned DIGEST does not find it.
    get(runAt(QA_TRIGGER, "{}", fold), KEY).statusCode(404);
    CiRun sameRenderer = qaRun(CiRunStatus.RUNNING, OTHER_DIGEST);
    QuarkusTransaction.requiringNew()
        .run(() -> runs.update("commitSha = ?1 where id = ?2", fold, sameRenderer.id));
    get(sameRenderer, KEY).statusCode(200);
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void theBindingIsSubmitsAndTheRunMustBeRunning() {
    // No token held for the run: 403, on both APIs.
    CiRun unbound = run(AUTOMATION_TRIGGER, automationPayload(RR_1, "a".repeat(40)),
        CiRunStatus.RUNNING, DIGEST, null, false);
    put(unbound, KEY, BODY).statusCode(403);
    get(unbound, KEY).statusCode(403);
    // Another subject answers for the run: 403.
    tokens.adoptInherited(unbound.id, "tok-ci-run-somebody-else");
    put(unbound, KEY, BODY).statusCode(403);
    // An unknown run: 404. A bad key: 400 before the run is looked up.
    given().header("Content-Type", MediaType.APPLICATION_JSON).body(BODY)
        .when().put("/ci/api/runs/no-such-run/screenshot-records/" + KEY)
        .then().statusCode(404);
    given().when().get("/ci/api/runs/no-such-run/screenshot-records/" + KEY.toUpperCase())
        .then().statusCode(400);
    // A finished run: 409.
    CiRun done = automation(CiRunStatus.SUCCESS, DIGEST, RR_1);
    put(done, KEY, BODY).statusCode(409);
    get(done, KEY).statusCode(409);
    assertEquals(0, recordRows.count("projectId", project));
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void aRunWithNoDigestPinRecordsNothingAndFindsNothing() {
    put(automation(CiRunStatus.RUNNING, CiSlot.IMAGE_TAG, RR_1), KEY, BODY)
        .statusCode(409)
        .body("message", containsString("pinned no renderer image digest"));
    get(qaRun(CiRunStatus.RUNNING, CiSlot.IMAGE_TAG), KEY)
        .statusCode(404)
        .body("message", containsString("pinned no renderer image"));
    put(automation(CiRunStatus.RUNNING, null, RR_1), KEY, BODY).statusCode(409);
  }

  // --- the body ---------------------------------------------------------------------------------

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void badBodiesAre400AndAnOversizedOneIs413() {
    CiRun run = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    String sha = "ab".repeat(32);
    String okFile = fileEntry(ROUTES, "e30=");
    Map<String, String> bad = new LinkedHashMap<>();
    bad.put("not JSON", "not json");
    bad.put("not an object", "[]");
    bad.put("no references", "{\"sourcesTree\":\"" + TREE + "\",\"scriptSha256\":\"" + SCRIPT
        + "\",\"files\":[]}");
    bad.put("no files", "{\"sourcesTree\":\"" + TREE + "\",\"scriptSha256\":\"" + SCRIPT
        + "\",\"references\":[]}");
    bad.put("no sourcesTree", "{\"scriptSha256\":\"" + SCRIPT + "\",\"references\":[],\"files\":[]}");
    bad.put("no scriptSha256", "{\"sourcesTree\":\"" + TREE + "\",\"references\":[],\"files\":[]}");
    bad.put("a short tree", body("abc", "", ""));
    bad.put("..", refBody("../x/__screenshots__/a.png.ref", sha, 1));
    bad.put("leading /", refBody("/.baselines/__screenshots__/a.png.ref", sha, 1));
    bad.put("backslash", refBody(".baselines/__screenshots__/a\\\\b.png.ref", sha, 1));
    bad.put("empty segment", refBody(".baselines//__screenshots__/a.png.ref", sha, 1));
    bad.put("upper-case sha", refBody(REF_A, sha.toUpperCase(), 1));
    bad.put("short sha", refBody(REF_A, "abc", 1));
    bad.put("negative size", refBody(REF_A, sha, -1));
    bad.put("a path in both lists",
        body(TREE, refEntry(REF_A, sha, 1), fileEntry(REF_A, "e30=")));
    bad.put("bad base64", body(TREE, "", fileEntry(ROUTES, "not base64!")));
    // The path allowlist.
    bad.put("a reference outside .baselines", refBody("src/__screenshots__/a.png.ref", sha, 1));
    bad.put("a reference without .ref", refBody(".baselines/src/__screenshots__/a.png", sha, 1));
    bad.put("a reference not under __screenshots__ or freezes",
        refBody(".baselines/src/shots/a.png.ref", sha, 1));
    bad.put("a file other than routes.json or renderer.txt",
        body(TREE, "", fileEntry("src/testing/browser/other.json", "e30=")));
    bad.put("a .git segment", refBody(".baselines/.git/__screenshots__/a.png.ref", sha, 1));
    bad.put(".gitmodules", body(TREE, "", fileEntry(".gitmodules/testing/browser/routes.json", "e30=")));
    bad.put("node_modules",
        body(TREE, "", fileEntry("Node_Modules/x/testing/browser/routes.json", "e30=")));
    bad.put(".config", refBody(".baselines/.CONFIG/__screenshots__/a.png.ref", sha, 1));
    StringBuilder eleven = new StringBuilder();
    for (int i = 0; i < 11; i++) {
      eleven.append(i == 0 ? "" : ",").append(fileEntry("p" + i + "/" + ROUTES, "e30="));
    }
    bad.put("eleven files", body(TREE, "", eleven.toString()));
    String big = Base64.getEncoder().encodeToString(new byte[CiScreenshotRecords.MAX_FILE_BYTES + 1]);
    bad.put("a file over 4 MiB", body(TREE, "", fileEntry(ROUTES, big)));
    for (Map.Entry<String, String> body : bad.entrySet()) {
      assertEquals(400, put(run, KEY, body.getValue()).extract().statusCode(), body.getKey());
    }
    // A known-good body under a key its tree and script do not give.
    put(run, CiScreenshotRecords.keyOf("0".repeat(40), SCRIPT), BODY)
        .statusCode(400)
        .body("message", containsString("not the key of sourcesTree and scriptSha256"));
    put(run, "short", BODY).statusCode(400);
    // Freezes and renderer.txt are allowed.
    put(run, KEY,
            body(TREE, refEntry(".baselines/src/testing/browser/freezes/x.json.ref", sha, 1),
                okFile + "," + fileEntry("src/testing/browser/renderer.txt", "eA==")))
        .statusCode(200);
    QuarkusTransaction.requiringNew().run(() -> recordRows.delete("projectId", project));

    StringBuilder huge = new StringBuilder(body(TREE, "", fileEntry(ROUTES, "")));
    huge.insert(huge.length() - 4, "A".repeat(CiScreenshotRecordController.MAX_BODY_BYTES));
    put(run, KEY, huge.toString()).statusCode(413);
    assertEquals(0, recordRows.count("projectId", project));
  }

  // --- disagreements and dedupe ---------------------------------------------------------------

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void contentIsStoredOnceAndEachRunKeepsItsOwnRow() {
    CiRun first = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    CiRun second = automationAt(RR_1, first.commitSha);
    String a = put(first, KEY, BODY).statusCode(200).extract().path("contentSha256");
    // The same outputs in another order are the same content, and a second writer.
    String reordered =
        "{\"files\":[" + fileEntry(ROUTES, "e30=") + "],\"scriptSha256\":\"" + SCRIPT
            + "\",\"references\":[" + refEntry(REF_A, "1".repeat(64), 10) + ","
            + refEntry(REF_B, "2".repeat(64), 20) + "],\"sourcesTree\":\"" + TREE + "\"}";
    String b = put(second, KEY, reordered).statusCode(200).extract().path("contentSha256");
    assertEquals(a, b);
    assertEquals(1, contents.count("contentSha256", a));
    // The same run again keeps one row.
    put(first, KEY, BODY).statusCode(200);
    assertEquals(1, recordRows.count("runId", first.id));
    get(first, KEY).statusCode(200).body("writers.size()", equalTo(2));
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void aRunReplacesOnlyItsOwnRow() {
    CiRun run = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    put(run, KEY, BODY).statusCode(200);
    String other = refBody(REF_A, "3".repeat(64), 3);
    String c = put(run, KEY, other).statusCode(200).extract().path("contentSha256");
    List<CiScreenshotRecord> rows = recordRows.list("runId", run.id);
    assertEquals(1, rows.size());
    assertEquals(c, rows.get(0).contentSha256);
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void disagreeingContentsBlockReuse() {
    CiRun first = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    String a = put(first, KEY, BODY).statusCode(200).extract().path("contentSha256");
    CiRun second = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    // Another request's different outputs are no disagreement.
    put(automation(CiRunStatus.RUNNING, DIGEST, RR_2), KEY, refBody(REF_A, "5".repeat(64), 5))
        .statusCode(200);
    List<String> warnings = new CopyOnWriteArrayList<>();
    Handler capture =
        new Handler() {
          @Override
          public void publish(LogRecord record) {
            if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
              warnings.add(String.valueOf(record.getMessage()) + " " + java.util.Arrays.toString(record.getParameters()));
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    java.util.logging.Logger log = java.util.logging.Logger.getLogger(CiScreenshotRecords.class.getName());
    log.addHandler(capture);
    try {
      put(second, KEY, refBody(REF_A, "3".repeat(64), 3))
          .statusCode(409)
          .body("message", containsString("recorded, but other outputs are recorded for this key"))
          .body("message", containsString(first.id));
      // Stored all the same, so the disagreement blocks reuse.
      assertEquals(1, recordRows.count("runId", second.id));
      assertEquals(1, recordRows.count("runId", first.id));
      // Even at the first writer's own commit, before any git host check.
      get(runAt(QA_TRIGGER, "{}", first.commitSha), KEY)
          .statusCode(409)
          .body("message", containsString("the screenshot records of these sources disagree"))
          .body("message", containsString(a));
    } finally {
      log.removeHandler(capture);
    }
    assertEquals(0, gitHost.calls.size());
    assertTrue(
        warnings.stream().anyMatch(w -> w.contains(first.id) && w.contains(second.id)),
        warnings.toString());
    assertEquals(2, warnings.size(), warnings.toString());
  }

  // --- retention ------------------------------------------------------------------------------

  @Test
  void retentionDeletesOldRecordsAndTheContentNoRecordUses() {
    CiRun old = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    CiRun fresh = automation(CiRunStatus.RUNNING, DIGEST, RR_1);
    String oldTree = "1".repeat(40);
    String oldKey = CiScreenshotRecords.keyOf(oldTree, SCRIPT);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              records.put(
                  binding(old),
                  oldKey,
                  records.parse(
                      body(oldTree, refEntry(REF_A, "4".repeat(64), 4), "").getBytes()));
              records.put(binding(fresh), KEY, records.parse(BODY.getBytes()));
            });
    String oldContent = recordRows.list("runId", old.id).get(0).contentSha256;
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                recordRows.update(
                    "createdAt = ?1 where runId = ?2",
                    Instant.now().minus(Duration.ofDays(31)),
                    old.id));

    records.purge(Instant.now());

    assertEquals(0, recordRows.count("runId", old.id));
    assertEquals(1, recordRows.count("runId", fresh.id));
    assertFalse(contents.findByIdOptional(oldContent).isPresent());
    assertTrue(
        contents.findByIdOptional(recordRows.list("runId", fresh.id).get(0).contentSha256)
            .isPresent());
  }

  // --- helpers --------------------------------------------------------------------------------

  private CiScreenshotRecords.Binding binding(CiRun run) {
    return new CiScreenshotRecords.Binding(
        run.id, project, run.repoName, RR_1, run.commitSha, DIGEST);
  }

  private static String automationPayload(String baseRef, String fold) {
    return "{\"kind\":\"screenshot-baselines\",\"foldSha\":\"" + fold + "\",\"baseRef\":\""
        + baseRef + "\"}";
  }

  /** A bound screenshot-baselines automation of {@code baseRef}, at a fold of its own. */
  private CiRun automation(CiRunStatus status, String pin, String baseRef) {
    String fold = String.format("%040x", minute + 1);
    CiRun run = run(AUTOMATION_TRIGGER, automationPayload(baseRef, fold), status, pin, null);
    assertEquals(fold, run.commitSha);
    return run;
  }

  /** A RUNNING screenshot-baselines automation of {@code baseRef} at fold {@code fold}. */
  private CiRun automationAt(String baseRef, String fold) {
    return runAt(AUTOMATION_TRIGGER, automationPayload(baseRef, fold), fold);
  }

  /** A RUNNING release run of request {@code qualifiedId} at {@code commit}. */
  private CiRun releaseRun(String qualifiedId, String commit) {
    CiRun run = runAt(RELEASE_TRIGGER, "{}", commit);
    QuarkusTransaction.requiringNew()
        .run(() -> runs.update(
            "releaseRequestQualifiedId = ?1, phase = ?2 where id = ?3",
            qualifiedId, CiRunPhase.RELEASE, run.id));
    return run;
  }

  private static String body(String tree, String refs, String files) {
    return "{\"sourcesTree\":\"" + tree + "\",\"scriptSha256\":\"" + SCRIPT
        + "\",\"references\":[" + refs + "],\"files\":[" + files + "]}";
  }

  private static String refEntry(String path, String sha, long size) {
    return "{\"path\":\"" + path + "\",\"sha256\":\"" + sha + "\",\"size\":" + size + "}";
  }

  private static String fileEntry(String path, String content) {
    return "{\"path\":\"" + path + "\",\"content\":\"" + content + "\"}";
  }

  private static String refBody(String path, String sha, long size) {
    return body(TREE, refEntry(path, sha, size), "");
  }

  private ValidatableResponse put(CiRun run, String key, String body) {
    return given()
        .header("Content-Type", MediaType.APPLICATION_JSON)
        .body(body)
        .when()
        .put("/ci/api/runs/" + run.id + "/screenshot-records/" + key)
        .then();
  }

  private ValidatableResponse get(CiRun run, String key) {
    return given().when().get("/ci/api/runs/" + run.id + "/screenshot-records/" + key).then();
  }

  private CiRun qaRun(CiRunStatus status, String pin) {
    return qaRun(status, pin, true);
  }

  private CiRun qaRun(CiRunStatus status, String pin, boolean bound) {
    return run(QA_TRIGGER, "{}", status, pin, null, bound);
  }

  private CiRun qaRun(CiRunStatus status, String pin, String branch) {
    CiRun run = qaRun(status, pin, true);
    run.branch = branch;
    QuarkusTransaction.requiringNew()
        .run(() -> runs.update("branch = ?1 where id = ?2", branch, run.id));
    return run;
  }

  /** A RUNNING run of {@code trigger}, bound and pinned to DIGEST, at {@code commit}. */
  private CiRun runAt(String trigger, String payload, String commit) {
    CiRun run = run(trigger, payload, CiRunStatus.RUNNING, DIGEST, null);
    run.commitSha = commit;
    QuarkusTransaction.requiringNew()
        .run(() -> runs.update("commitSha = ?1 where id = ?2", commit, run.id));
    return run;
  }

  private static CiSourceChanges.Change change(
      String path, String oldPath, String oldMode, String newMode) {
    return new CiSourceChanges.Change(path, oldPath, oldMode, newMode);
  }

  private static Optional<CiSourceChanges.Changes> changes(
      boolean truncated, CiSourceChanges.Change... files) {
    return Optional.of(new CiSourceChanges.Changes(List.of(files), truncated));
  }

  /**
   * The git host's changes, scripted per (commit, parent); unknown pairs answer nothing. A subclass
   * of the client, as {@code QuarkusMock} needs; {@code @Vetoed} so it is no second bean.
   */
  @jakarta.enterprise.inject.Vetoed
  static final class ScriptedGitHost extends eu.wohlben.qits.ci.githost.HttpGitHostChanges {

    final Map<String, Optional<Changes>> answers = new java.util.concurrent.ConcurrentHashMap<>();

    final List<String> calls = new CopyOnWriteArrayList<>();

    void answer(String commit, String parent, Optional<Changes> changes) {
      answers.put(commit + ".." + parent, changes);
    }

    @Override
    public Optional<Changes> between(String repoId, String commit, String parent) {
      calls.add(commit + ".." + parent);
      return answers.getOrDefault(commit + ".." + parent, Optional.empty());
    }
  }

  private CiRun run(
      String trigger, String payload, CiRunStatus status, String pin, String continuedFrom) {
    return run(trigger, payload, status, pin, continuedFrom, true);
  }

  private CiRun run(
      String trigger,
      String payload,
      CiRunStatus status,
      String pin,
      String continuedFrom,
      boolean bound) {
    minute++;
    CiRun run = new CiRun();
    run.id = UUID.randomUUID().toString();
    run.repoId = "screenshot-repo-" + project;
    run.projectId = project;
    run.repoName = "screenshot-app";
    run.branch = RR_1;
    run.commitSha = String.format("%040x", minute);
    run.phase = CiRunPhase.RELEASE_REQUEST;
    run.status = status;
    run.triggerType = CiTriggerType.EVENT;
    run.triggerEventName = trigger;
    run.triggerEventPayload = payload;
    run.configPath = ".config/qits/release.yml";
    run.triggerEventId = UUID.randomUUID().toString();
    run.createdAt = Instant.parse("2026-12-01T00:00:00Z").plusSeconds(60L * minute);
    run.startedAt = run.createdAt;
    run.stepImages = pin == null ? null : StepImages.encode(Map.of(CiSlot.IMAGE_TAG, pin));
    run.continuedFromRunId = continuedFrom;
    QuarkusTransaction.requiringNew().run(() -> runs.persist(run));
    seededRuns.add(run.id);
    if (bound) {
      tokens.forRun(run.id, Map.of());
    }
    return run;
  }
}
