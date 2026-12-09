package eu.wohlben.qits.ci.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.ci.githost.StubGitHost;
import eu.wohlben.qits.ci.projects.ProjectSlugs;
import io.quarkus.test.common.TestResourceScope;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Every build and release event names its project by the slug (epic qits-2909, qits-2950): the run
 * row's project id goes through {@link ProjectSlugs} at each of the four publishes, asserted on the
 * bytes that reach the bus. {@link ProjectSlugs} itself, and the list it reads, are {@code
 * ProjectSlugsTest}'s; here it is replaced by one that knows a single project, so what is pinned is
 * that every announcer asks it.
 *
 * <p>Shares {@link BuildAnnouncerRetryLineageTest}'s profile and test resources, so it costs no
 * second Quarkus start.
 */
@QuarkusTest
@WithTestResource(value = StubGitHost.class, scope = TestResourceScope.GLOBAL)
@TestProfile(BuildSuccessfulPublishTest.EventstreamOn.class)
@WithTestResource(StubEventsServer.class)
public class AnnouncedProjectSlugTest {

  private static final String PROJECT_ID = "8273c743-e0bb-4d93-90d4-391aa10d9151";
  private static final String SLUG = "qits";
  private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
  private static final Instant AT = Instant.parse("2026-12-05T09:00:00Z");

  @Inject BuildAnnouncer builds;
  @Inject SoftwareReleaseAnnouncer releases;

  private final ObjectMapper json = new ObjectMapper();

  @BeforeEach
  void oneKnownProject() {
    StubEventsServer.reset();
    QuarkusMock.installMockForType(
        new ProjectSlugs() {
          @Override
          public String logicalId(String projectId) {
            return PROJECT_ID.equals(projectId) ? SLUG : projectId;
          }
        },
        ProjectSlugs.class);
  }

  @Test
  public void everyBuildEventNamesItsProjectBySlug() throws Exception {
    String green = UUID.randomUUID().toString();
    String red = UUID.randomUUID().toString();
    String moved = UUID.randomUUID().toString();

    builds.onRunSucceeded(
        green, null, "repo", PROJECT_ID, "qits-ci-service", "main", SHA, null, null, null, AT, null);
    builds.onRunFailed(
        red, null, "repo", PROJECT_ID, "qits-ci-service", "main", SHA, null, null, null, "FAILED",
        AT, null);
    builds.onRunStatusChanged(
        moved, "repo", PROJECT_ID, "qits-ci-service", "main", SHA, null, null, null, "RUNNING",
        "QUEUED", AT, null);

    assertEquals(SLUG, awaitPayloadOf(green, "BuildSuccessful").get("projectId").asText());
    assertEquals(SLUG, awaitPayloadOf(red, "BuildFailed").get("projectId").asText());
    assertEquals(SLUG, awaitPayloadOf(moved, "BuildStatusChanged").get("projectId").asText());
  }

  @Test
  public void aReleaseNamesItsProjectBySlug() throws Exception {
    String runId = UUID.randomUUID().toString();

    releases.onArtifactPublished(
        runId, "repo", PROJECT_ID, "qits-ci-service", "2026.1205.90000", "docker",
        "qits/qits-ci", AT, null, null, "artifacts", null, "qits-ci-service-rr-1");

    assertEquals(SLUG, awaitPayloadOf(runId, "SoftwareRelease").get("projectId").asText());
  }

  /**
   * qits-3598: an UNCHANGED decision reaches the bus as {@code SoftwareReleaseUnchanged}, naming its
   * project by slug like every other publish here, and as no {@code SoftwareRelease} at all.
   */
  @Test
  public void anUnchangedDecisionIsItsOwnEventAndNamesItsProjectBySlug() throws Exception {
    String runId = UUID.randomUUID().toString();

    releases.onArtifactUnchanged(
        runId, "repo", PROJECT_ID, "qits-workspaces-goservice", "2026.1209.1933", "maven",
        "eu.wohlben.qits:qits-workspaces-golden-masters", "2026.1126.230805", AT, null,
        "qits-workspaces-goservice-rr-4");

    JsonNode payload = awaitPayloadOf(runId, "SoftwareReleaseUnchanged");
    assertEquals(SLUG, payload.get("projectId").asText());
    assertEquals("repo", payload.get("repository").asText());
    assertEquals("repo", payload.get("repoId").asText());
    assertEquals("qits-workspaces-goservice", payload.get("repoName").asText());
    assertEquals("2026.1209.1933", payload.get("version").asText());
    assertEquals("maven", payload.get("packageType").asText());
    assertEquals(
        "eu.wohlben.qits:qits-workspaces-golden-masters", payload.get("packageName").asText());
    assertEquals("2026.1126.230805", payload.get("unchangedSince").asText());
    assertEquals(
        "qits-workspaces-goservice-rr-4", payload.get("releaseRequestQualifiedId").asText());
    assertTrue(payloadsOf(runId, "SoftwareRelease").isEmpty(), "never a SoftwareRelease");
  }

  @Test
  public void aRunWithNoProjectStillNamesNone() throws Exception {
    String runId = UUID.randomUUID().toString();

    builds.onRunStatusChanged(
        runId, "repo", null, null, "main", SHA, null, null, null, "RUNNING", "QUEUED", AT, null);

    assertFalse(awaitPayloadOf(runId, "BuildStatusChanged").has("projectId"));
  }

  /** The canonical payload of the one PUT carrying this name and this run's id. */
  private JsonNode awaitPayloadOf(String runId, String name) throws Exception {
    long deadline = System.currentTimeMillis() + 10_000;
    List<JsonNode> matching = new ArrayList<>();
    while (System.currentTimeMillis() < deadline) {
      matching = payloadsOf(runId, name);
      if (!matching.isEmpty()) {
        break;
      }
      Thread.sleep(50);
    }
    if (matching.isEmpty()) {
      return fail("no " + name + " reached the bus for run " + runId + " within the deadline");
    }
    assertEquals(1, matching.size(), "one announcement is one event");
    return matching.get(0);
  }

  private List<JsonNode> payloadsOf(String runId, String name) throws Exception {
    List<JsonNode> matching = new ArrayList<>();
    for (StubEventsServer.Put put : StubEventsServer.puts()) {
      JsonNode envelope = json.readTree(put.body());
      if (!name.equals(envelope.get("name").asText())) {
        continue;
      }
      JsonNode payload = json.readTree(envelope.get("payload").asText());
      if (payload.has("runId") && runId.equals(payload.get("runId").asText())) {
        matching.add(payload);
      }
    }
    return matching;
  }
}
