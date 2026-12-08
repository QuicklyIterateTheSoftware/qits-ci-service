package eu.wohlben.qits.ci.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

import eu.wohlben.qits.ci.control.CiSlot;
import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiRunPhase;
import eu.wohlben.qits.ci.entity.CiRunStatus;
import eu.wohlben.qits.ci.entity.CiTriggerType;
import eu.wohlben.qits.ci.entity.StepImages;
import eu.wohlben.qits.ci.idp.RunCommissions;
import eu.wohlben.qits.ci.idp.ScriptedRunTokens;
import eu.wohlben.qits.ci.persistence.CiRunRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.oidc.Claim;
import io.quarkus.test.security.oidc.OidcSecurity;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * {@code qits.ci.screenshot-records.enabled=false} (qits-3449): every lookup answers 404 and every
 * write 409, both naming the switch.
 */
@QuarkusTest
@TestProfile(CiScreenshotRecordSwitchTest.SwitchedOff.class)
class CiScreenshotRecordSwitchTest {

  /** The machine gate on, as the other surface tests run, and the records switched off. */
  public static class SwitchedOff extends MachineGuardTest.GateOn {
    @Override
    public Map<String, String> getConfigOverrides() {
      Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
      overrides.put("qits.ci.screenshot-records.enabled", "false");
      return overrides;
    }
  }

  private static final String RUN_SUBJECT = "tok-ci-run-screenshot-switch";

  private static final String KEY = "9".repeat(64);

  @Inject CiRunRepository runs;

  private String runId;

  @AfterEach
  void clean() {
    if (runId != null) {
      QuarkusTransaction.requiringNew().run(() -> runs.deleteById(runId));
    }
  }

  @Test
  @TestSecurity(user = RUN_SUBJECT, roles = {"qits:ci-run"})
  @OidcSecurity(
      claims = {@Claim(key = "aud", value = "qits-platform"), @Claim(key = "sub", value = RUN_SUBJECT)})
  void switchedOffReadsAre404AndWritesAre409() {
    CiRun run = new CiRun();
    run.id = UUID.randomUUID().toString();
    run.repoId = "screenshot-switch-repo";
    run.projectId = "screenshot-switch-project";
    run.repoName = "screenshot-switch";
    run.branch = "release/rr";
    run.commitSha = "0".repeat(40);
    run.phase = CiRunPhase.RELEASE_REQUEST;
    run.status = CiRunStatus.RUNNING;
    run.triggerType = CiTriggerType.EVENT;
    run.triggerEventName = "ReleaseRequestChanged";
    run.triggerEventId = UUID.randomUUID().toString();
    run.configPath = ".config/qits/release.yml";
    run.createdAt = Instant.now();
    run.stepImages =
        StepImages.encode(
            Map.of(CiSlot.IMAGE_TAG, "registry.example/qits/ci-slot@sha256:" + "a".repeat(64)));
    QuarkusTransaction.requiringNew().run(() -> runs.persist(run));
    runId = run.id;
    ScriptedRunTokens tokens = new ScriptedRunTokens(RUN_SUBJECT);
    tokens.forRun(run.id, Map.of());
    QuarkusMock.installMockForType(tokens, RunCommissions.class);

    String path = "/ci/api/runs/" + run.id + "/screenshot-records/" + KEY;
    given()
        .when()
        .get(path)
        .then()
        .statusCode(404)
        .body("message", containsString("qits.ci.screenshot-records.enabled"));
    given()
        .header("Content-Type", MediaType.APPLICATION_JSON)
        .body("{\"references\":[],\"files\":[]}")
        .when()
        .put(path)
        .then()
        .statusCode(409)
        .body("message", containsString("qits.ci.screenshot-records.enabled"));
  }
}
