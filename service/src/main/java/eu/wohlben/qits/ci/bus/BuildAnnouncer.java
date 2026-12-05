package eu.wohlben.qits.ci.bus;

import eu.wohlben.qits.ci.control.RunAnnouncer;
import eu.wohlben.qits.ci.events.BuildFailed;
import eu.wohlben.qits.ci.events.BuildStatusChanged;
import eu.wohlben.qits.ci.events.BuildSuccessful;
import eu.wohlben.qits.ci.projects.ProjectSlugs;
import eu.wohlben.qits.eventstream.QitsEventBus;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;

/**
 * Turns a finished run into the platform's build event — {@code BuildSuccessful} for a green one,
 * {@code BuildFailed} for a red one — and hands it to the bus. The producing end of this service's
 * event-bus wiring; {@link BuildSuccessfulListener} is the other. It was {@code
 * BuildSuccessfulAnnouncer} while a green run was the only thing announced; the name widened when
 * the failure event joined, the seam did not.
 *
 * <p>It lives in {@code service/} because the {@code ci} module knows nothing of the bus; the seam
 * it implements is {@link RunAnnouncer} in {@code ci/control}, and zero implementations is a
 * supported configuration.
 *
 * <p><b>{@code imageDigest} is null, and that is a fact about qits-ci rather than a gap here.</b>
 * A pipeline that publishes an image does it inside its own step container, with its own CLI,
 * against a registry this process never talks to — all that comes back over the daemon socket is an
 * exit code and output. There is no digest at the SUCCESS transition to pass on, so the field is
 * omitted from the canonical payload entirely (an absent field is not written as an explicit null).
 * The event class carries it because the shape of the announcement is the platform's rather than
 * this service's, and the day a step reports what it pushed, this is the single line that changes.
 * {@code BuildFailed} carries no digest at all: a failed run published nothing worth naming.
 *
 * <p><b>It blocks, briefly, and that was the trade.</b> {@link QitsEventBus#publish} attempts the
 * PUT inline, never throws, and gives up after the publish timeout — after which the outbox owns
 * delivery. The caller is a run worker, so a qits-events that is down costs one build slot on every
 * finished run those few seconds once and nothing after; see {@link RunAnnouncer}.
 *
 * <p><b>This is where the platform's first automatic causation edge is drawn</b>, and {@link
 * CausingEvent} is the whole of how: the {@code triggerEventId} the port carries is the event that
 * caused the run, read off the run's own row, and it is handed to {@code publish(event, parent)} as
 * an explicit argument. So an event-triggered run's build event names the event that
 * triggered it, and a release train is a chain in the log rather than a set of rows distinguishable
 * from coincidence only by their timestamps.
 *
 * <p><b>It announces every terminal run that says something about its commit, and only those.</b>
 * The caller decides which do — cancelled and superseded rows never reach this port, see {@link
 * RunAnnouncer#onRunFailed} — and {@link SoftwareReleaseAnnouncer} is the other producer on this
 * bus and is additional, never a replacement: a release pipeline's green run publishes {@code
 * BuildSuccessful} and then one {@code SoftwareRelease} per artifact it declared.
 *
 * <p><b>{@code BuildStatusChanged} is the exception to the paragraph above, and it is an exception
 * by design rather than a leak in it.</b> The two build events are statements about a commit and are
 * selective for that reason; the third is a statement about the run's own row, so it publishes on
 * <em>every</em> transition — queued, running, and every terminal state including the cancelled and
 * superseded ones the others deliberately never see. Nothing about that widens what a per-commit
 * subscriber is told: those readers subscribe by name, and a name they do not subscribe to costs
 * them nothing. See {@link RunAnnouncer#onRunStatusChanged} for the reader it exists for.
 *
 * <p><b>Every component is passed straight through, and null straight through with it.</b> The phase
 * and the release request id arrive from the port already null-together-or-set-together — the engine
 * derives the phase from the id it read — so nothing here has to reconcile them, and nothing here
 * may: a defaulting or a validation at this seam would be a second opinion about a fact the run row
 * already holds. The phase in particular is the word {@code CiRunPhase} spells, already turned into
 * a plain {@code String} by the caller, so nothing here maps, defaults or validates it — a wire
 * vocabulary that held an opinion about another module's enum would be the coupling {@code
 * ci-events/} exists to avoid. Null is a run that is no part of a release, which is most of them,
 * and {@code CanonicalJson}'s NON_NULL inclusion leaves the key out entirely: such a build's payload
 * is byte-identical to what it was before the component existed.
 *
 * <p><b>{@code projectId} is the one component that is translated</b> (epic qits-2909, qits-2950):
 * the run row holds the project as the catalogue named it, mostly its UUID, and every event names
 * a project by its logical id, the slug. {@link ProjectSlugs} turns the one into the other; a
 * project it cannot name goes out as it arrived, which every consumer reads too.
 *
 * <p>There was one component this class did not pass through, {@code gating}, mapped by a private
 * {@code wireGating} onto a null-means-gating convention. Both went with the concept (ticket
 * 9441bc6e): every step of a pipeline gates and a run's verdict is its outcome, so there is nothing
 * left to qualify one with.
 */
@ApplicationScoped
public class BuildAnnouncer implements RunAnnouncer {

  @Inject QitsEventBus bus;
  @Inject ProjectSlugs projects;

  @Override
  public void onRunSucceeded(
      String runId,
      String retryOfRunId,
      String repoId,
      String projectId,
      String repoName,
      String branch,
      String commitSha,
      String phase,
      String releaseRequestId,
      String releaseRequestQualifiedId,
      Instant finishedAt,
      String triggerEventId) {
    bus.publish(
        new BuildSuccessful(
            runId, retryOfRunId, repoId, projects.logicalId(projectId), repoName, branch,
            commitSha, null, phase, releaseRequestId, releaseRequestQualifiedId, finishedAt),
        CausingEvent.parentOf(triggerEventId, runId));
  }

  @Override
  public void onRunFailed(
      String runId,
      String retryOfRunId,
      String repoId,
      String projectId,
      String repoName,
      String branch,
      String commitSha,
      String phase,
      String releaseRequestId,
      String releaseRequestQualifiedId,
      String outcome,
      Instant finishedAt,
      String triggerEventId) {
    bus.publish(
        new BuildFailed(
            runId, retryOfRunId, repoId, projects.logicalId(projectId), repoName, branch,
            commitSha, phase, releaseRequestId, releaseRequestQualifiedId, outcome, finishedAt),
        CausingEvent.parentOf(triggerEventId, runId));
  }

  @Override
  public void onRunStatusChanged(
      String runId,
      String repoId,
      String projectId,
      String repoName,
      String branch,
      String commitSha,
      String phase,
      String releaseRequestId,
      String releaseRequestQualifiedId,
      String status,
      String previousStatus,
      Instant occurredAt,
      String triggerEventId) {
    bus.publish(
        new BuildStatusChanged(
            runId, repoId, projects.logicalId(projectId), repoName, branch, commitSha, phase,
            releaseRequestId,
            releaseRequestQualifiedId, status, previousStatus, occurredAt),
        CausingEvent.parentOf(triggerEventId, runId));
  }
}
