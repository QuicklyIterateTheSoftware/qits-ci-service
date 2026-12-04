package eu.wohlben.qits.ci.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.ci.control.CiRunService;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * <b>The two strings the tag supersede is written against, checked against the record itself.</b>
 *
 * <p>{@code CiRunService.supersedeByVersion} recognises a tag event by NAME and reads its tag out of
 * a payload FIELD, and both are literals in the {@code ci} module. If qits-githost renamed the event
 * or the field, this service would compile and the supersede would quietly stop firing: a
 * multi-tag push would build every tag again, with nothing in any log to say why.
 *
 * <p>So the literals are held here to the git host's wire form, transcribed in {@link GitHostWire}:
 * this service depends on no vocabulary jar of the git host's (qits-3177). A rename upstream has
 * to be transcribed there.
 *
 * <p>It reads the field off the <b>canonical payload</b> rather than off the record's components,
 * because the canonical form is the wire contract and the field name a consumer walks is whatever
 * {@code CanonicalJson} wrote — a component renamed only in Java would still be caught, and so
 * would one the canonical form omits.
 */
public class ScmPublishTagContractTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static GitHostWire.Event tag(String tagName) {
    return GitHostWire.publishTag(
        "qits-ci",
        null,
        null,
        tagName,
        "a".repeat(40),
        "b".repeat(40),
        "A Tagger",
        "tagger@example.invalid",
        "release " + tagName,
        true,
        Instant.parse("2026-08-11T09:00:00Z"));
  }

  @Test
  public void theEventNameTheSupersedeMatchesIsTheOneThisEventRidesUnder() {
    // The wire name — what the trigger engine compares a file's `event:` against.
    assertEquals(GitHostWire.SCM_PUBLISH_TAG, CiRunService.TAG_EVENT_NAME);
  }

  @Test
  public void theFieldTheSupersedeOrdersByIsInTheCanonicalPayload() throws Exception {
    JsonNode payload = MAPPER.readTree(tag("2026.811.10").payload());
    assertTrue(
        payload.has(CiRunService.TAG_NAME_FIELD),
        "the canonical payload carries no " + CiRunService.TAG_NAME_FIELD);
    assertEquals("2026.811.10", payload.get(CiRunService.TAG_NAME_FIELD).asText());
  }
}
