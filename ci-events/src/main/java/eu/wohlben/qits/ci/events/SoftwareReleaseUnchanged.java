package eu.wohlben.qits.ci.events;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * A release declared an artifact <b>unchanged</b>: this repository's release at {@code version}
 * declared {@code packageType}/{@code packageName} with {@code publish: if-changed}, the content
 * equalled the newest stored version's, so nothing was uploaded — and the version this release
 * relies on for that artifact is {@code unchangedSince} (qits-3598).
 *
 * <p><b>It is deliberately NOT a {@link SoftwareRelease}, and must never become one.</b> {@code
 * SoftwareRelease} means "this exact package, at this exact version, is in qits-artifacts": every
 * consumer of it — qits-maintenance's bump, qits-deployments, qits-system, qits-release — acts on a
 * new version existing. No new version exists here, so a consumer of that name must not hear about
 * it. A separate signature is what keeps every existing subscription exactly as selective as it
 * was.
 *
 * <p><b>Who it is for.</b> Before this event the decision was recorded only on qits-ci's own
 * {@code ci_release_announcement} row and announced nowhere, so qits-artifacts could not know that a
 * live repository had declared an older version — originally published by another repository, or
 * by an earlier release of this one — as its current one; a decommission purge of the original
 * publisher then deleted a version that was still relied on. This is the statement of that
 * reliance.
 *
 * <p><b>One event per settled UNCHANGED row</b>, emitted when the release join settles the row and
 * — for rows settled before the event existed — once by the join's boot sweep. Rows settled UNCHANGED
 * before {@code unchanged_since} existed carry no version to rely on and are never announced.
 *
 * <p><b>The shape follows {@link SoftwareRelease}'s on purpose</b>: {@code repository} and {@code
 * repoId} are the same storage id, {@code projectId} is the project's slug, {@code projectId} and
 * {@code repoName} are absent (not null) on an id-addressed run, {@code packageType}/{@code
 * packageName} are spelled exactly as {@code SoftwareRelease} would spell the same artifact, and
 * {@code occurredAt} is the release run's terminal timestamp, carried in the envelope alone. {@code
 * runId} and {@code releaseRequestQualifiedId} are nullable and absent when unknown.
 */
public record SoftwareReleaseUnchanged(
    UUID eventId,
    String repository,
    String projectId,
    String repoId,
    String repoName,
    String version,
    String packageType,
    String packageName,
    String unchangedSince,
    Instant occurredAt,
    String runId,
    String releaseRequestQualifiedId)
    implements QitsEvent {

  public SoftwareReleaseUnchanged {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  /** The constructor a publisher uses: the facts, with the identity taken care of. */
  public SoftwareReleaseUnchanged(
      String repository,
      String projectId,
      String repoId,
      String repoName,
      String version,
      String packageType,
      String packageName,
      String unchangedSince,
      Instant occurredAt,
      String runId,
      String releaseRequestQualifiedId) {
    this(
        null,
        repository,
        projectId,
        repoId,
        repoName,
        version,
        packageType,
        packageName,
        unchangedSince,
        occurredAt,
        runId,
        releaseRequestQualifiedId);
  }
}
