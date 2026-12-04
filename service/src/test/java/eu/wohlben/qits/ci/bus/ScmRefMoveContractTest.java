package eu.wohlben.qits.ci.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.ci.control.CiTriggerListingCache;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * <b>The strings the trigger-listing cache forgets by, checked against the records themselves</b>
 * (qits-168).
 *
 * <p>{@link CiTriggerListingCache} recognises a ref move by event NAME and reads the repository out
 * of a payload FIELD, and both are literals in the {@code ci} module. They are held here to the git
 * host's wire form, transcribed in {@link GitHostWire} (this service no longer depends on the git
 * host's vocabulary jar, qits-3177): the names are the wire names, and the field is read off the
 * <b>canonical payload</b>, which is the wire contract. A rename upstream has to be transcribed
 * there; the git host's README names its events.
 */
public class ScmRefMoveContractTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String REPO_ID = "4c9a985f-0000-4000-8000-000000000001";
  private static final String SHA = "a".repeat(40);
  private static final Instant AT = Instant.parse("2026-10-11T12:00:00Z");

  private static List<GitHostWire.Event> everyRefMove() {
    return List.of(
        GitHostWire.publishCommit(
            REPO_ID, "qits", "qits-ci-service", "main", "0".repeat(40), SHA, List.of(), "A",
            "a@example.invalid", AT, AT, "message", AT),
        GitHostWire.deleteBranch(REPO_ID, "qits", "qits-ci-service", "feature", SHA, AT),
        GitHostWire.publishTag(
            REPO_ID, "qits", "qits-ci-service", "2026.1011.1", SHA, SHA, "A", "a@example.invalid",
            "release", true, AT),
        GitHostWire.deleteTag(REPO_ID, "qits", "qits-ci-service", "2026.1011.1", SHA, AT));
  }

  @Test
  public void theEventNamesTheCacheForgetsByAreQitsGithostsRefMoveEvents() {
    Set<String> simpleNames =
        everyRefMove().stream().map(GitHostWire.Event::name).collect(Collectors.toSet());
    assertEquals(simpleNames, CiTriggerListingCache.REF_MOVE_EVENTS);
  }

  @Test
  public void everyRefMoveCarriesTheStorageIdInTheFieldTheCacheReads() throws Exception {
    for (GitHostWire.Event event : everyRefMove()) {
      JsonNode payload = MAPPER.readTree(event.payload());
      assertTrue(
          payload.has(CiTriggerListingCache.REPO_ID_FIELD),
          event.name()
              + "'s canonical payload carries no "
              + CiTriggerListingCache.REPO_ID_FIELD);
      assertEquals(REPO_ID, payload.get(CiTriggerListingCache.REPO_ID_FIELD).asText());
    }
  }
}
