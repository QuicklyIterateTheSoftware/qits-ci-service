package eu.wohlben.qits.ci.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.eventstream.control.CanonicalJson;
import eu.wohlben.qits.eventstream.control.EventEnvelope;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * qits-3598's event on the wire: an UNCHANGED release decision, under a signature of its own so
 * that no {@code SoftwareRelease} consumer hears it. Plain JUnit, as {@link SoftwareReleaseTest}.
 */
class SoftwareReleaseUnchangedTest {

  private static final Instant FINISHED = Instant.parse("2026-12-09T19:33:00Z");

  private static SoftwareReleaseUnchanged anEvent() {
    return new SoftwareReleaseUnchanged(
        "repo-1",
        "qits",
        "repo-1",
        "qits-workspaces-goservice",
        "2026.1209.1933",
        "maven",
        "eu.wohlben.qits:qits-workspaces-golden-masters",
        "2026.1126.230805",
        FINISHED,
        "run-1",
        "qits-workspaces-goservice-rr-4");
  }

  @Test
  void theSignatureIsItsOwnAndNotSoftwareRelease() {
    SoftwareReleaseUnchanged event = anEvent();

    assertEquals("SoftwareReleaseUnchanged", event.signature());
    assertEquals("SoftwareReleaseUnchanged", event.name());
    assertNotEquals("SoftwareRelease", event.signature());
  }

  @Test
  void theEventIdIsMintedOnceAndStable() {
    SoftwareReleaseUnchanged event = anEvent();

    UUID first = event.eventId();
    assertEquals(7, first.version());
    assertSame(first, event.eventId());
    assertNotEquals(first, anEvent().eventId());
  }

  @Test
  void theEnvelopeCarriesTheDecisionAndThePayloadItsFacts() {
    JsonNode json = CanonicalJson.parse(CanonicalJson.envelope(EventEnvelope.of(anEvent())));

    EnvelopeKeys.assertThePlansKeys(json);
    assertEquals("SoftwareReleaseUnchanged", json.get("name").asText());
    assertEquals("2026-12-09T19:33:00Z", json.get("occurredAt").asText());
    assertEquals(
        "{\"packageName\":\"eu.wohlben.qits:qits-workspaces-golden-masters\","
            + "\"packageType\":\"maven\",\"projectId\":\"qits\","
            + "\"releaseRequestQualifiedId\":\"qits-workspaces-goservice-rr-4\","
            + "\"repoId\":\"repo-1\",\"repoName\":\"qits-workspaces-goservice\","
            + "\"repository\":\"repo-1\",\"runId\":\"run-1\","
            + "\"unchangedSince\":\"2026.1126.230805\",\"version\":\"2026.1209.1933\"}",
        json.get("payload").asText());
  }

  @Test
  void theArtifactIsSpelledExactlyAsSoftwareReleaseWouldSpellIt() {
    SoftwareReleaseUnchanged unchanged = anEvent();
    SoftwareRelease published =
        new SoftwareRelease(
            unchanged.repository(),
            unchanged.projectId(),
            unchanged.repoId(),
            unchanged.repoName(),
            unchanged.version(),
            unchanged.packageType(),
            unchanged.packageName(),
            FINISHED);

    JsonNode a = CanonicalJson.parse(CanonicalJson.payload(unchanged));
    JsonNode b = CanonicalJson.parse(CanonicalJson.payload(published));
    for (String key :
        new String[] {
          "repository", "projectId", "repoId", "repoName", "version", "packageType", "packageName"
        }) {
      assertEquals(b.get(key), a.get(key), key);
    }
  }

  @Test
  void anUnaddressedRunAndAnUnknownRequestAreAbsentKeys() {
    SoftwareReleaseUnchanged event =
        new SoftwareReleaseUnchanged(
            "legacy-repo",
            null,
            "legacy-repo",
            null,
            "1.4.0",
            "npm",
            "@qits/ui-components",
            "1.3.0",
            FINISHED,
            null,
            null);

    assertEquals(
        "{\"packageName\":\"@qits/ui-components\",\"packageType\":\"npm\","
            + "\"repoId\":\"legacy-repo\",\"repository\":\"legacy-repo\","
            + "\"unchangedSince\":\"1.3.0\",\"version\":\"1.4.0\"}",
        CanonicalJson.payload(event));
  }

  @Test
  void theIdentityAndTheTimestampNeverReachThePayload() {
    SoftwareReleaseUnchanged event = anEvent();
    String payload = CanonicalJson.payload(event);

    assertFalse(payload.contains("eventId"), payload);
    assertFalse(payload.contains(event.eventId().toString()), payload);
    assertFalse(payload.contains("occurredAt"), payload);
    assertFalse(payload.contains("signature"), payload);
  }

  @Test
  void aSubscriberReadsThePayloadBack() {
    SoftwareReleaseUnchanged published = anEvent();

    SoftwareReleaseUnchanged received =
        CanonicalJson.payloadTo(
            CanonicalJson.payload(published), SoftwareReleaseUnchanged.class);

    assertEquals(published.repository(), received.repository());
    assertEquals(published.packageName(), received.packageName());
    assertEquals(published.unchangedSince(), received.unchangedSince());
    assertEquals(published.runId(), received.runId());
    assertEquals(published.releaseRequestQualifiedId(), received.releaseRequestQualifiedId());
  }
}
