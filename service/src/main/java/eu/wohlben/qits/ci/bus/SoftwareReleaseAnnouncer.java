package eu.wohlben.qits.ci.bus;

import eu.wohlben.qits.ci.control.ReleaseAnnouncer;
import eu.wohlben.qits.ci.events.SoftwareRelease;
import eu.wohlben.qits.ci.events.SoftwareReleaseUnchanged;
import eu.wohlben.qits.ci.projects.ProjectSlugs;
import eu.wohlben.qits.eventstream.QitsEventBus;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;

/**
 * Turns one published artifact into the platform's {@code SoftwareRelease} event and hands it to the
 * bus. The {@link ReleaseAnnouncer} port's sole production implementation, and the sibling of {@link
 * BuildAnnouncer} in every structural respect: it lives here because the {@code ci} module
 * knows nothing of the bus, and zero implementations is a supported configuration.
 *
 * <p><b>One artifact, one call, one event.</b> The fan-out is the caller's — {@code CiRunService}
 * calls this once per declaration — so nothing here knows the events are siblings and nothing has to.
 * The bus already supports the shape: the outbox enqueues one row per event in its own transaction,
 * and the parent is an explicit argument rather than an ambient value that a first publish could
 * consume.
 *
 * <p><b>{@code repository} and {@code repoId} are handed the same string, deliberately.</b> The port
 * has always given this method the run's {@code repo_id} — the git host's storage id of the
 * repository whose pipeline published — and that is what {@code repository} has carried on the wire
 * since the event existed. Naming the same value twice is what makes the pair additive: every
 * existing consumer's field keeps its exact bytes, and a consumer that needs to address a repository
 * reads a field whose name says what it holds, instead of guessing whether {@code repository} is an
 * id or a name on the platform it happens to be running on. The genuinely new facts are {@code
 * projectId} and {@code repoName}, which no consumer could have derived from this event at all —
 * and which together are the only address a deploy consumer can read a released repository's files
 * at, since the id-addressed scheme is refused to everyone but qits-projects.
 *
 * <p><b>{@code projectId} is the project's slug</b> (epic qits-2909, qits-2950), translated from the
 * run row's id by {@link ProjectSlugs}; a project it cannot name goes out as it arrived.
 *
 * <p><b>{@code priority} is handed on exactly as it arrived and is read nowhere in between.</b> The
 * value is a release request's effective priority, declared in qits-projects, carried on {@code
 * SCMRelease} and recorded on the fact row the join reads it back off. Nothing in this service
 * compares it, orders by it or parses it into an enum — the queue is FIFO and stays FIFO — so what
 * this method does with it is name it on the wire. Null means the release stated none, and {@code
 * CanonicalJson}'s {@code NON_NULL} inclusion leaves the key out rather than writing a null, the
 * same spelling {@code projectId} and {@code repoName} already use.
 *
 * <p><b>{@code section} and {@code runId} (qits-666) are the owed row's own facts.</b> {@code runId}
 * is the run the port has always named for traceability and now also names on the wire; {@code
 * section} is {@code artifacts} or {@code contracts}, which the composer marked on the composed
 * trigger document and the join copied onto the owed row. Null in either is a missing key.
 *
 * <p><b>{@code deployHold} and {@code releaseRequestQualifiedId} (qits-2268) are handed on exactly as
 * {@link eu.wohlben.qits.ci.control.ReleaseJoin} resolved them, and read nowhere in between.</b> {@code deployHold} is already
 * {@code Boolean.TRUE} or {@code null} by the time it reaches this method — never {@code
 * Boolean.FALSE} — so there is nothing left for this class to decide beyond naming it on the wire.
 * qits-deployments is the reader; this service orders no queue by it and holds no lease over it.
 *
 * <p><b>qits-ci publishes this name and subscribes to nothing under it.</b> The wire name is the
 * simple class name, and qits-workspaces is simultaneously renaming <em>its</em> release event
 * {@code SoftwareRelease → SCMRelease} — the two halves of one cutover, after which this is the only
 * producer of the name on the platform. A repository that wants to hear it declares a trigger file;
 * this service listens for nothing new.
 */
@ApplicationScoped
public class SoftwareReleaseAnnouncer implements ReleaseAnnouncer {

  @Inject QitsEventBus bus;
  @Inject ProjectSlugs projects;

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
    bus.publish(
        new SoftwareRelease(
            repoId,
            projects.logicalId(projectId),
            repoId,
            repoName,
            version,
            packageType,
            packageName,
            finishedAt,
            priority,
            section,
            runId,
            deployHold,
            releaseRequestQualifiedId),
        CausingEvent.parentOf(triggerEventId, runId));
  }

  /**
   * The UNCHANGED decision, as {@code SoftwareReleaseUnchanged} (qits-3598) — the same coordinate
   * spelling and the same parent as {@link #onArtifactPublished}, under a signature no {@code
   * SoftwareRelease} consumer subscribes to.
   */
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
    bus.publish(
        new SoftwareReleaseUnchanged(
            repoId,
            projects.logicalId(projectId),
            repoId,
            repoName,
            version,
            packageType,
            packageName,
            unchangedSince,
            finishedAt,
            runId,
            releaseRequestQualifiedId),
        CausingEvent.parentOf(triggerEventId, runId));
  }
}
