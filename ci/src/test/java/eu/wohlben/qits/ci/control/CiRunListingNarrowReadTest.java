package eu.wohlben.qits.ci.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiRunStatus;
import eu.wohlben.qits.ci.entity.CiStep;
import eu.wohlben.qits.ci.entity.CiStepStatus;
import eu.wohlben.qits.ci.entity.CiTriggerType;
import eu.wohlben.qits.ci.error.BadRequestException;
import eu.wohlben.qits.ci.persistence.CiRunRepository;
import eu.wohlben.qits.ci.persistence.CiStepRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A repository's run listing reads a bounded page of narrow rows, newest first (qits-3468).
 *
 * <p>The listing of qits-platform-access-monorepo ran qits-ci out of heap: it selected every run of
 * the repository as a full row — trigger payload, trigger file, pinned step images, downstream
 * repositories — and every step of every run with its whole log. Every large column below is
 * written with a value, so a read that selected it would hand it back; a null is the proof that
 * the column never left the database.
 */
@QuarkusTest
public class CiRunListingNarrowReadTest {

  @Inject CiRunService service;
  @Inject CiRunRepository runs;
  @Inject CiStepRepository steps;

  private final List<String> seededRepos = new ArrayList<>();

  @AfterEach
  void cleanUp() {
    if (!seededRepos.isEmpty()) {
      QuarkusTransaction.requiringNew()
          .run(
              () -> {
                List<String> runIds =
                    runs.find("repoId in ?1", seededRepos).stream().map(run -> run.id).toList();
                if (!runIds.isEmpty()) {
                  steps.delete("runId in ?1", runIds);
                }
                runs.delete("repoId in ?1", seededRepos);
              });
      seededRepos.clear();
    }
  }

  @Test
  public void theListingReadsNoLargeRunColumnAndKeepsEverythingItServes() {
    String repo = seedRepo(3);

    List<CiRun> listed = service.runsFor(repo, null);

    assertEquals(3, listed.size());
    for (CiRun run : listed) {
      assertNull(run.triggerEventPayload, "trigger_event_payload must not be read");
      assertNull(run.triggerConfig, "trigger_config must not be read");
      assertNull(run.stepImages, "step_images must not be read");
      assertNull(run.downstreamRepos, "downstream_repos must not be read");
      // What the listing DTO serves is still there.
      assertEquals(repo, run.repoId);
      assertEquals("main", run.branch);
      assertEquals(".config/qits/ci-event-build.yml", run.configPath);
      assertEquals("[1000,2000]", run.expectedStepDurations);
      assertEquals(CiRunStatus.SUCCESS, run.status);
      assertEquals(CiTriggerType.EVENT, run.triggerType);
      assertEquals("SCMRelease", run.triggerEventName);
      assertNotNull(run.createdAt);
      assertNotNull(run.startedAt);
    }
  }

  @Test
  public void theListingIsNewestFirstAndTakesTheHeadForALimit() {
    String repo = seedRepo(4);
    List<CiRun> all = service.runsFor(repo, null);

    for (int i = 1; i < all.size(); i++) {
      assertEquals(
          true,
          all.get(i - 1).createdAt.isAfter(all.get(i).createdAt),
          "newest first: row " + (i - 1) + " is newer than row " + i);
    }
    List<CiRun> two = service.runsFor(repo, 2);
    assertEquals(List.of(all.get(0).id, all.get(1).id), two.stream().map(run -> run.id).toList());
    assertThrows(BadRequestException.class, () -> service.runsFor(repo, 0));
  }

  @Test
  public void anAbsentOrOverLargeLimitIsTheCapNotTheWholeHistory() {
    String repo = seedRepo(CiRunService.MAX_REPOSITORY_RUNS_LIMIT + 1);

    assertEquals(CiRunService.MAX_REPOSITORY_RUNS_LIMIT, service.runsFor(repo, null).size());
    assertEquals(CiRunService.MAX_REPOSITORY_RUNS_LIMIT, service.runsFor(repo, 100_000).size());
  }

  @Test
  public void theListingsStepsCarryTheirBoundariesButNotTheirOutput() {
    String repo = seedRepo(2);
    List<CiRun> listed = service.runsFor(repo, null);

    Map<String, List<CiStep>> byRun = service.stepsForAll(listed);

    assertEquals(2, byRun.size());
    for (CiRun run : listed) {
      List<CiStep> ofRun = byRun.get(run.id);
      assertEquals(List.of(0, 1), ofRun.stream().map(step -> step.stepIndex).toList());
      for (CiStep step : ofRun) {
        assertNull(step.output, "a listing never reads a step's log");
        assertEquals(run.id, step.runId);
        assertEquals("alpine:3", step.image);
        assertEquals(CiStepStatus.SUCCESS, step.status);
        assertEquals(0, step.exitCode);
        assertNotNull(step.startedAt);
        assertNotNull(step.finishedAt);
      }
    }
  }

  /** {@code count} finished runs of a fresh repository, one second apart, each with two steps. */
  private String seedRepo(int count) {
    String repo = UUID.randomUUID().toString();
    seededRepos.add(repo);
    Instant base = Instant.parse("2026-12-01T00:00:00Z");
    String large = "x".repeat(10_000);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              for (int i = 0; i < count; i++) {
                CiRun run = new CiRun();
                run.id = UUID.randomUUID().toString();
                run.repoId = repo;
                run.branch = "main";
                run.commitSha = "a".repeat(40);
                run.status = CiRunStatus.SUCCESS;
                run.createdAt = base.plusSeconds(i);
                run.startedAt = base.plusSeconds(i);
                run.finishedAt = base.plusSeconds(i + 1);
                run.triggerType = CiTriggerType.EVENT;
                run.triggerEventId = UUID.randomUUID().toString();
                run.triggerEventName = "SCMRelease";
                run.triggerEventPayload = large;
                run.triggerConfig = large;
                run.stepImages = large;
                run.downstreamRepos = large;
                run.expectedStepDurations = "[1000,2000]";
                run.configPath = ".config/qits/ci-event-build.yml";
                runs.persist(run);
                for (int index = 0; index < 2; index++) {
                  CiStep step = new CiStep();
                  step.id = UUID.randomUUID().toString();
                  step.runId = run.id;
                  step.stepIndex = index;
                  step.image = "alpine:3";
                  step.status = CiStepStatus.SUCCESS;
                  step.exitCode = 0;
                  step.startedAt = base.plusSeconds(i);
                  step.finishedAt = base.plusSeconds(i + 1);
                  step.output = large;
                  steps.persist(step);
                }
              }
            });
    return repo;
  }
}
