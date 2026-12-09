package eu.wohlben.qits.ci.control;

import io.quarkus.test.Mock;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Records what {@link CiRunService} announces through the {@link ReleaseAnnouncer} port. Same shape
 * and same proxy caveat as {@link FakeRunAnnouncer}: state is read through <b>methods</b>, because a
 * field read on an injected CDI client proxy sees the proxy's fields rather than the bean's.
 */
@Mock
@ApplicationScoped
public class FakeReleaseAnnouncer implements ReleaseAnnouncer {

  public record Published(
      String runId,
      String repoId,
      String projectId,
      String repoName,
      String version,
      String packageType,
      String packageName,
      Instant finishedAt,
      String triggerEventId,
      String priority,
      String section,
      Boolean deployHold,
      String releaseRequestQualifiedId) {}

  /** One {@link #onArtifactUnchanged} call (qits-3598). */
  public record Unchanged(
      String runId,
      String repoId,
      String projectId,
      String repoName,
      String version,
      String packageType,
      String packageName,
      String unchangedSince,
      Instant finishedAt,
      String triggerEventId,
      String releaseRequestQualifiedId) {}

  private final List<Published> published = Collections.synchronizedList(new ArrayList<>());
  private final List<Unchanged> unchanged = Collections.synchronizedList(new ArrayList<>());
  private volatile boolean failUnchanged;

  public List<Published> published() {
    return List.copyOf(published);
  }

  public List<Unchanged> unchanged() {
    return List.copyOf(unchanged);
  }

  /** Makes every {@link #onArtifactUnchanged} throw (after recording nothing) until reset. */
  public void failUnchanged(boolean fail) {
    failUnchanged = fail;
  }

  public void reset() {
    published.clear();
    unchanged.clear();
    failUnchanged = false;
  }

  @Override
  public void onArtifactUnchanged(
      String runId,
      String repoId,
      String projectId,
      String repoName,
      String version,
      String packageType,
      String packageName,
      String unchangedSince,
      Instant finishedAt,
      String triggerEventId,
      String releaseRequestQualifiedId) {
    if (failUnchanged) {
      throw new IllegalStateException("scripted failure");
    }
    unchanged.add(
        new Unchanged(
            runId,
            repoId,
            projectId,
            repoName,
            version,
            packageType,
            packageName,
            unchangedSince,
            finishedAt,
            triggerEventId,
            releaseRequestQualifiedId));
  }

  @Override
  public void onArtifactPublished(
      String runId,
      String repoId,
      String projectId,
      String repoName,
      String version,
      String packageType,
      String packageName,
      Instant finishedAt,
      String triggerEventId,
      String priority,
      String section,
      Boolean deployHold,
      String releaseRequestQualifiedId) {
    published.add(
        new Published(
            runId,
            repoId,
            projectId,
            repoName,
            version,
            packageType,
            packageName,
            finishedAt,
            triggerEventId,
            priority,
            section,
            deployHold,
            releaseRequestQualifiedId));
  }
}
