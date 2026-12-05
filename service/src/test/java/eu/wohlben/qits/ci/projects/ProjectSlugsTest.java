package eu.wohlben.qits.ci.projects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link ProjectSlugs}: the project an event names, by its slug (epic qits-2909, qits-2950), and
 * {@link HttpProjectListing#parse}, the list it learns the slugs from.
 */
class ProjectSlugsTest {

  private static final String QITS_ID = "8273c743-e0bb-4d93-90d4-391aa10d9151";
  private static final String OTHER_ID = "01a24409-34d4-7035-89e7-3c620a6fd48c";

  /** A list answering what it is told, counting its reads. */
  static final class FakeListing extends HttpProjectListing {
    Map<String, String> answer;
    int reads;

    FakeListing(Map<String, String> answer) {
      this.answer = answer;
    }

    @Override
    public boolean configured() {
      return true;
    }

    @Override
    public Map<String, String> slugsById() {
      reads++;
      return answer;
    }
  }

  private Instant now = Instant.parse("2026-12-05T09:00:00Z");

  private ProjectSlugs slugs(FakeListing listing) {
    ProjectSlugs slugs = new ProjectSlugs();
    slugs.listing = listing;
    slugs.clock =
        new Clock() {
          @Override
          public ZoneOffset getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(java.time.ZoneId zone) {
            return this;
          }

          @Override
          public Instant instant() {
            return now;
          }
        };
    return slugs;
  }

  @Test
  void aProjectIdBecomesItsSlug() {
    ProjectSlugs slugs = slugs(new FakeListing(Map.of(QITS_ID, "qits")));
    assertEquals("qits", slugs.logicalId(QITS_ID));
    assertEquals("qits", slugs.logicalId(QITS_ID.toUpperCase()), "ids compare case-insensitively");
  }

  @Test
  void aValueThatIsNoIdGoesOutUnchangedAndAsksNobody() {
    FakeListing listing = new FakeListing(Map.of(QITS_ID, "qits"));
    ProjectSlugs slugs = slugs(listing);
    assertEquals("qits", slugs.logicalId("qits"));
    assertNull(slugs.logicalId(null));
    assertEquals("", slugs.logicalId(""));
    assertEquals(0, listing.reads);
  }

  @Test
  void aProjectNoListNamesKeepsItsIdAndTheListIsReReadAtMostOnceAMinute() {
    FakeListing listing = new FakeListing(Map.of(QITS_ID, "qits"));
    ProjectSlugs slugs = slugs(listing);
    assertEquals(OTHER_ID, slugs.logicalId(OTHER_ID));
    assertEquals(OTHER_ID, slugs.logicalId(OTHER_ID));
    assertEquals("qits", slugs.logicalId(QITS_ID));
    assertEquals(1, listing.reads, "one read stands for every lookup within the floor");

    listing.answer = Map.of(QITS_ID, "qits", OTHER_ID, "telemetry");
    now = now.plus(ProjectSlugs.REFRESH_FLOOR).plusSeconds(1);
    assertEquals("telemetry", slugs.logicalId(OTHER_ID), "a new project is learnt on the next read");
    assertEquals(2, listing.reads);
  }

  @Test
  void anUnreadableListLeavesTheIdAsItIs() {
    FakeListing listing = new FakeListing(null);
    ProjectSlugs slugs = slugs(listing);
    assertEquals(QITS_ID, slugs.logicalId(QITS_ID));
  }

  @Test
  void aStaleListIsReReadSoARenamedSlugIsLearnt() {
    FakeListing listing = new FakeListing(Map.of(QITS_ID, "qits"));
    ProjectSlugs slugs = slugs(listing);
    assertEquals("qits", slugs.logicalId(QITS_ID));

    listing.answer = Map.of(QITS_ID, "qits-renamed");
    now = now.plus(ProjectSlugs.MAX_AGE).plusSeconds(1);
    assertEquals("qits-renamed", slugs.logicalId(QITS_ID));

    listing.answer = null;
    now = now.plus(ProjectSlugs.MAX_AGE).plusSeconds(1);
    assertEquals("qits-renamed", slugs.logicalId(QITS_ID), "a failed re-read keeps the last list");
  }

  @Test
  void theListIsReadAsIdToSlugSkippingIncompleteEntries() {
    HttpProjectListing listing = new HttpProjectListing();
    listing.objectMapper = new ObjectMapper();
    Map<String, String> parsed =
        listing.parse(
            "u",
            """
            {"entries":[
              {"project":{"id":"8273C743-E0BB-4D93-90D4-391AA10D9151","slug":"qits","name":"qits"}},
              {"project":{"id":"01a24409-34d4-7035-89e7-3c620a6fd48c"}},
              {"project":{"slug":"orphan"}},
              {}
            ]}
            """);
    assertEquals(Map.of(QITS_ID, "qits"), parsed);
    assertNull(listing.parse("u", "{\"projects\":[]}"));
    assertNull(listing.parse("u", "not json"));
  }
}
