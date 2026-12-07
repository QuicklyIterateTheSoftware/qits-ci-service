package eu.wohlben.qits.ci.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.control.CiScreenshotRecords;
import eu.wohlben.qits.ci.control.CiSlot;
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
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The screenshot record APIs (qits-3449): the run binding, who may write, the server-derived
 * fields, the renderer image of a continued run, the body's rules, dedupe, the lookup and
 * retention. Runs on {@code MachineGuardTest}'s profile, so it costs no extra Quarkus start.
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

  private static final String KEY = "e".repeat(64);

  private static final String BODY =
      """
      {"references":[\
      {"path":".baselines/src/b.png.ref","sha256":"%s","size":20},\
      {"path":".baselines/src/a.png.ref","sha256":"%s","size":10}],\
      "files":[{"path":"src/testing/browser/routes.json","content":"e30="}]}"""
          .formatted("2".repeat(64), "1".repeat(64));

  @Inject CiRunRepository runs;

  @Inject CiScreenshotRecordRepository recordRows;

  @Inject CiScreenshotRecordContentRepository contents;

  @Inject CiScreenshotRecords records;

  private final List<String> seededRuns = new ArrayList<>();

  private String project;

  private ScriptedRunTokens tokens;

  private int minute;

  @BeforeEach
  void seed() {
    project = "screenshot-project-" + UUID.randomUUID();
    tokens = new ScriptedRunTokens(RUN_SUBJECT);
    QuarkusMock.installMockForType(tokens, RunCommissions.class);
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

  // --- writing --------------------------------------------------------------------------------

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void aQaRunRecordsAndAnotherRunOfTheRepositoryReadsItBack() {
    CiRun writer = qaRun(CiRunStatus.RUNNING, DIGEST);
    // Identifying fields in the body are ignored: the run's row wins.
    String body =
        BODY.substring(0, BODY.length() - 1)
            + ",\"runId\":\"x\",\"commitSha\":\"x\",\"rendererImage\":\"x\",\"projectId\":\"x\"}";
    put(writer, KEY, body)
        .statusCode(200)
        .body("key", equalTo(KEY))
        .body("runId", equalTo(writer.id))
        .body("commitSha", equalTo(writer.commitSha))
        .body("rendererImage", equalTo(DIGEST))
        .body("references", equalTo(2))
        .body("files", equalTo(1));

    CiRun reader = qaRun(CiRunStatus.RUNNING, DIGEST);
    get(reader, KEY)
        .statusCode(200)
        .body("key", equalTo(KEY))
        .body("rendererImage", equalTo(DIGEST))
        .body("writers.size()", equalTo(1))
        .body("writers[0].runId", equalTo(writer.id))
        .body("writers[0].commitSha", equalTo(writer.commitSha))
        .body("references.size()", equalTo(2))
        .body("references[0].path", equalTo(".baselines/src/a.png.ref"))
        .body("references[0].sha256", equalTo("1".repeat(64)))
        .body("references[0].size", equalTo(10))
        .body("references[1].path", equalTo(".baselines/src/b.png.ref"))
        .body("files[0].path", equalTo("src/testing/browser/routes.json"))
        .body("files[0].content", equalTo("e30="));
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void aScreenshotBaselinesAutomationRecordsAtItsFoldAndOtherRunsMayNot() {
    String fold = "f".repeat(40);
    CiRun automation =
        run("ReleaseRequestAutomation",
            "{\"kind\":\"screenshot-baselines\",\"foldSha\":\"" + fold + "\"}",
            CiRunStatus.RUNNING, DIGEST, null);
    put(automation, KEY, BODY).statusCode(200).body("commitSha", equalTo(fold));

    CiRun otherKind =
        run("ReleaseRequestAutomation", "{\"kind\":\"entity-diagram\"}", CiRunStatus.RUNNING,
            DIGEST, null);
    put(otherKind, KEY, BODY)
        .statusCode(403)
        .body("message", containsString("screenshot-baselines"));
    CiRun release = run("SCMRelease", "{}", CiRunStatus.RUNNING, DIGEST, null);
    put(release, KEY, BODY).statusCode(403);
    // Reading has no trigger restriction.
    get(release, KEY).statusCode(200).body("writers[0].runId", equalTo(automation.id));
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void theBindingIsSubmitsAndTheRunMustBeRunning() {
    // No token held for the run: 403, on both APIs.
    CiRun unbound = qaRun(CiRunStatus.RUNNING, DIGEST, false);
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
    CiRun done = qaRun(CiRunStatus.SUCCESS, DIGEST);
    put(done, KEY, BODY).statusCode(409);
    get(done, KEY).statusCode(409);
    assertEquals(0, recordRows.count("projectId", project));
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void aRunWithNoDigestPinRecordsNothingAndFindsNothing() {
    CiRun tagOnly = qaRun(CiRunStatus.RUNNING, CiSlot.IMAGE_TAG);
    put(tagOnly, KEY, BODY)
        .statusCode(409)
        .body("message", containsString("pinned no renderer image digest"));
    get(tagOnly, KEY).statusCode(404).body("message", containsString("pinned no renderer image"));
    CiRun none = qaRun(CiRunStatus.RUNNING, null);
    put(none, KEY, BODY).statusCode(409);
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void aContinuedRunRecordsTheRendererItsLeaseStartedWith() {
    CiRun starter = qaRun(CiRunStatus.SUCCESS, OTHER_DIGEST, false);
    CiRun middle = run("SCMRelease", "{}", CiRunStatus.SUCCESS, DIGEST, starter.id, false);
    CiRun continued =
        run(QA_TRIGGER, "{}", CiRunStatus.RUNNING, DIGEST, middle.id);
    put(continued, KEY, BODY).statusCode(200).body("rendererImage", equalTo(OTHER_DIGEST));
    // A run of the same repository whose own lease pinned DIGEST does not find it.
    get(qaRun(CiRunStatus.RUNNING, DIGEST), KEY).statusCode(404);
    get(qaRun(CiRunStatus.RUNNING, OTHER_DIGEST), KEY).statusCode(200);
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void badBodiesAre400AndAnOversizedOneIs413() {
    CiRun run = qaRun(CiRunStatus.RUNNING, DIGEST);
    String sha = "ab".repeat(32);
    List<String> bad =
        List.of(
            "not json",
            "[]",
            "{\"files\":[]}",
            "{\"references\":[]}",
            ref("../x.png.ref", sha, 1),
            ref("/abs.png.ref", sha, 1),
            ref("a\\\\b.png.ref", sha, 1),
            ref("a//b.png.ref", sha, 1),
            ref("a/", sha, 1),
            ref("", sha, 1),
            ref("a.png.ref", sha.toUpperCase(), 1),
            ref("a.png.ref", "abc", 1),
            ref("a.png.ref", sha, -1),
            "{\"references\":[{\"path\":\"a\",\"sha256\":\"" + sha + "\",\"size\":1}],"
                + "\"files\":[{\"path\":\"a\",\"content\":\"e30=\"}]}",
            "{\"references\":[],\"files\":[{\"path\":\"f\",\"content\":\"not base64!\"}]}");
    for (String body : bad) {
      assertEquals(400, put(run, KEY, body).extract().statusCode(), body);
    }
    put(run, "short", BODY).statusCode(400);
    StringBuilder huge = new StringBuilder("{\"references\":[],\"files\":[{\"path\":\"f\",\"content\":\"");
    huge.append("A".repeat(CiScreenshotRecordController.MAX_BODY_BYTES)).append("\"}]}");
    put(run, KEY, huge.toString()).statusCode(413);
    assertEquals(0, recordRows.count("projectId", project));
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = OWN_AUDIENCE), @Claim(key = "sub", value = RUN_SUBJECT)})
  void contentIsStoredOnceAndARePutReplacesTheRunsRow() {
    CiRun first = qaRun(CiRunStatus.RUNNING, DIGEST);
    CiRun second = qaRun(CiRunStatus.RUNNING, DIGEST);
    String a = put(first, KEY, BODY).statusCode(200).extract().path("contentSha256");
    // The same outputs in another order are the same content.
    String reordered =
        """
        {"files":[{"path":"src/testing/browser/routes.json","content":"e30="}],"references":[\
        {"path":".baselines/src/a.png.ref","sha256":"%s","size":10},\
        {"path":".baselines/src/b.png.ref","sha256":"%s","size":20}]}"""
            .formatted("1".repeat(64), "2".repeat(64));
    String b = put(second, KEY, reordered).statusCode(200).extract().path("contentSha256");
    assertEquals(a, b);
    assertEquals(1, contents.count("contentSha256", a));
    get(first, KEY).statusCode(200).body("writers.size()", equalTo(2));

    // The first run records again with other outputs: its row is replaced, not added.
    String other = ref("x.png.ref", "3".repeat(64), 3);
    String c = put(first, KEY, other).statusCode(200).extract().path("contentSha256");
    List<CiScreenshotRecord> rows = recordRows.list("runId", first.id);
    assertEquals(1, rows.size());
    assertEquals(c, rows.get(0).contentSha256);

    // Now the two runs disagree: the lookup refuses.
    get(second, KEY)
        .statusCode(409)
        .body("message", containsString("the screenshot records for this key disagree"));
  }

  @Test
  void retentionDeletesOldRecordsAndTheContentNoRecordUses() {
    CiRun old = qaRun(CiRunStatus.RUNNING, DIGEST);
    CiRun fresh = qaRun(CiRunStatus.RUNNING, DIGEST);
    String oldKey = "1".repeat(64);
    String freshKey = "2".repeat(64);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              records.put(binding(old), oldKey, records.parse(ref("old.png.ref", "4".repeat(64), 4).getBytes()));
              records.put(binding(fresh), freshKey, records.parse(BODY.getBytes()));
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

  /** A release request QA run's trigger. */
  private static final String QA_TRIGGER = "ReleaseRequestChanged";

  private CiScreenshotRecords.Binding binding(CiRun run) {
    return new CiScreenshotRecords.Binding(run.id, project, run.repoName, run.commitSha, DIGEST);
  }

  private static String ref(String path, String sha, long size) {
    return "{\"references\":[{\"path\":\"" + path + "\",\"sha256\":\"" + sha + "\",\"size\":"
        + size + "}],\"files\":[]}";
  }

  private io.restassured.response.ValidatableResponse put(CiRun run, String key, String body) {
    return given()
        .header("Content-Type", MediaType.APPLICATION_JSON)
        .body(body)
        .when()
        .put("/ci/api/runs/" + run.id + "/screenshot-records/" + key)
        .then();
  }

  private io.restassured.response.ValidatableResponse get(CiRun run, String key) {
    return given().when().get("/ci/api/runs/" + run.id + "/screenshot-records/" + key).then();
  }

  private CiRun qaRun(CiRunStatus status, String pin) {
    return qaRun(status, pin, true);
  }

  private CiRun qaRun(CiRunStatus status, String pin, boolean bound) {
    return run(QA_TRIGGER, "{}", status, pin, null, bound);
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
    run.branch = "release/rr-screens";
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
