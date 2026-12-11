package eu.wohlben.qits.ci.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiRunStatus;
import eu.wohlben.qits.ci.entity.CiTriggerType;
import eu.wohlben.qits.ci.persistence.CiRunRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The union {@link CiCandidateRepos} the engine gets: the platform's catalogue added to what qits-ci
 * already knows, and the known set alone when neither listing answers anything.
 *
 * <p>It also pins <b>which</b> catalogue answers. qits-projects is preferred because it is the only
 * one that can say a repository's public name; the git host's storage listing is the fallback for a
 * deployment that names no qits-projects, which is the campaign's kill switch and what keeps a
 * pre-cutover platform triggering.
 *
 * <p>A {@code @QuarkusTest} because the union's whole content is which beans it composes — {@link
 * KnownCiRepos} by its own type past its {@code @DefaultBean}, both ports through an {@code
 * Instance} — and a hand-wired instance would prove none of that. The HTTP halves are {@code
 * service/…/githost/HttpGitHostRepoListingTest} and {@code
 * service/…/projects/HttpProjectsRepoListingTest}; that it closes the production gap end to end is
 * {@code service/…/api/CiManualTriggerTest}.
 */
@QuarkusTest
public class ListedAndKnownCiReposTest {

  @Inject ListedAndKnownCiRepos candidates;

  @Inject KnownCiRepos known;

  @Inject FakeGitHostRepoListing listing;

  @Inject FakeProjectsRepoListing projects;

  @Inject CiRunRepository runs;

  @AfterEach
  void clearListings() {
    // The candidate list is shared by every evaluation in this JVM — leaving an entry in it would
    // make that repository a candidate for every other test's events.
    listing.set();
    projects.unset();
    if (!persisted.isEmpty()) {
      QuarkusTransaction.requiringNew().run(() -> runs.delete("repoId in ?1", persisted));
      persisted.clear();
    }
  }

  /** The repo ids a test wrote run rows for — removed after it, so no other class sees them. */
  private final List<String> persisted = new ArrayList<>();

  private static String someId(String prefix) {
    return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  private List<String> candidateIds() {
    return candidates.candidates().stream().map(CiRepoRef::repoId).toList();
  }

  @Test
  public void aListingThatAnswersNothingLeavesTheKnownSetExactlyAsItWas() {
    listing.set();

    assertEquals(known.candidates(), candidates.candidates());
  }

  @Test
  public void aRepositoryOnlyTheGitHostListsIsACandidate() {
    String onlyListed = someId("listed");
    listing.set(onlyListed);

    List<String> all = candidateIds();
    assertTrue(all.contains(onlyListed), all.toString());
    assertTrue(
        all.containsAll(known.candidates().stream().map(CiRepoRef::repoId).toList()),
        "union, not replacement: " + all);
  }

  @Test
  public void theProjectsCatalogueAnswersWithNamesAndTheGitHostListingStandsDown() {
    // The cutover arm: qits-projects is configured, so its entries — which carry the public
    // coordinate — are the catalogue, and the git host's storage ids do not join them.
    String uuid = someId("uuid");
    String stale = someId("stale");
    listing.set(stale);
    projects.set(new CiRepoRef(uuid, "qits", "qits-blobstore"));

    List<CiRepoRef> all = candidates.candidates();
    CiRepoRef named =
        all.stream().filter(ref -> ref.repoId().equals(uuid)).findFirst().orElseThrow();
    assertEquals("qits", named.projectId());
    assertEquals("qits-blobstore", named.name());
    assertTrue(named.named());
    assertFalse(
        all.stream().anyMatch(ref -> ref.repoId().equals(stale)),
        "a configured catalogue is the authority; the storage listing does not add to it");
  }

  @Test
  public void anUnsetProjectsUrlFallsBackToTheGitHostListing() {
    // The kill switch, which is also every pre-cutover deployment: no qits-projects configured, so
    // the git host's own listing is what the engine evaluates — exactly as it did before names.
    String onlyListed = someId("fallback");
    projects.unset();
    listing.set(onlyListed);

    CiRepoRef found =
        candidates.candidates().stream()
            .filter(ref -> ref.repoId().equals(onlyListed))
            .findFirst()
            .orElseThrow();
    assertFalse(found.named(), "the storage listing knows no names: " + found);
  }

  @Test
  public void aCatalogueThatCouldNotBeReadNeverShrinksTheCandidateSet() {
    // Configured and empty is what an unreachable qits-projects answers. The known set must survive
    // it whole — a read failure must never shrink the candidate set.
    projects.configuredButEmpty();

    assertEquals(known.candidates(), candidates.candidates());
  }

  @Test
  public void aRepositoryKnownOnlyFromItsRunRowsIsReadByTheNameTheRowsRecord() {
    // qits-3440: a repository the catalogue no longer lists used to come back from the known set as
    // a bare storage id, and was read /git/<uuid>/tree/main — a route the git host does not serve —
    // on every event. The run row carries the name pair; the candidate must too.
    String uuid = someId("retired");
    persistRun(uuid, null, null); // a row from before the identity campaign
    persistRun(uuid, "qits", "qits-retired-service");
    String legacy = someId("legacy");
    persistRun(legacy, null, null);
    projects.configuredButEmpty();

    CiRepoRef named =
        candidates.candidates().stream()
            .filter(ref -> ref.repoId().equals(uuid))
            .findFirst()
            .orElseThrow();
    assertTrue(named.named(), "the named row wins over the unnamed one: " + named);
    assertEquals("qits", named.projectId());
    assertEquals("qits-retired-service", named.name());
    CiRepoRef unnamed =
        known.candidates().stream()
            .filter(ref -> ref.repoId().equals(legacy))
            .findFirst()
            .orElseThrow();
    assertFalse(unnamed.named(), "a row with no pair still answers its id: " + unnamed);
    // ...but a run row addresses, it does not place: the catalogue does not list it, so no scope
    // check may find it in "qits" — an agent must not cancel or retry its runs on that word.
    assertTrue(
        candidates.placed().stream().noneMatch(ref -> ref.repoId().equals(uuid)),
        "a repository the catalogue cannot place is in no project: " + candidates.placed());
    assertTrue(known.placed().isEmpty(), "the known set places nothing");
  }

  @Test
  public void anArchivedRepositoryIsExcludedFromCandidatesEvenWhenPresentInKnownCiRepos() {
    // qits-3743: KnownCiRepos holds every repoId that ever ran CI. Filtering archived entries out
    // of the listing alone would let KnownCiRepos re-add them; ListedAndKnownCiRepos must remove
    // any repoId whose catalogue entry is archived while still placing it for scope & retry checks.
    String archivedUuid = someId("archived");
    String activeUuid = someId("active");
    persistRun(archivedUuid, "qits", "qits-archived-service");
    persistRun(activeUuid, "qits", "qits-active-service");
    projects.set(
        CiRepoRef.of(archivedUuid, "qits", "qits-archived-service", true),
        CiRepoRef.of(activeUuid, "qits", "qits-active-service", false));

    List<CiRepoRef> all = candidates.candidates();
    assertFalse(
        all.stream().anyMatch(ref -> ref.repoId().equals(archivedUuid)),
        "archived repository must not be a trigger candidate even though KnownCiRepos knows it: "
            + all);
    assertTrue(
        all.stream().anyMatch(ref -> ref.repoId().equals(activeUuid) && !ref.archived()),
        "active repository remains a trigger candidate: " + all);

    assertTrue(
        candidates.archived(archivedUuid).isPresent(),
        "placed catalogue still reports archived status for retry/rerun refusal");
    assertEquals("qits-archived-service", candidates.archived(archivedUuid).orElseThrow().display());
    assertTrue(candidates.archived(activeUuid).isEmpty(), "active repo is not archived");
  }

  private void persistRun(String repoId, String projectId, String repoName) {
    CiRun run = new CiRun();
    run.id = UUID.randomUUID().toString();
    run.repoId = repoId;
    run.projectId = projectId;
    run.repoName = repoName;
    run.branch = "main";
    run.commitSha = "0".repeat(40);
    run.status = CiRunStatus.SUCCESS;
    run.triggerType = CiTriggerType.EVENT;
    run.configPath = ".config/qits/ci-event-build.yml";
    run.triggerEventId = UUID.randomUUID().toString();
    run.createdAt = Instant.now();
    persisted.add(repoId);
    QuarkusTransaction.requiringNew().run(() -> runs.persist(run));
  }
}
