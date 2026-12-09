package eu.wohlben.qits.ci.control;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiRunPhase;
import eu.wohlben.qits.ci.entity.CiScmRelease;
import eu.wohlben.qits.ci.error.ConflictException;
import eu.wohlben.qits.ci.error.UnavailableException;
import eu.wohlben.qits.ci.persistence.CiRunRepository;
import eu.wohlben.qits.ci.persistence.CiScmReleaseRepository;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import org.jboss.logging.Logger;

/**
 * <b>The publish run a release was owed and never got</b> (qits-3217): a PUBLISH rerun of a release
 * request with no {@link CiRunPhase#RELEASE} run asks the trigger engine about that release's own
 * {@code SCMRelease} again.
 *
 * <p>Why the rerun door needs this. A publish run is caused by {@code SCMRelease} and nothing else.
 * When the engine settles that event without recording a run, nothing ever asks again, and the door
 * a person reaches for answered 409 "nothing to ask again until that phase has run once". That is
 * what happened to qits-landing-app 2026.1205.104121: qits-ci read {@code release.yml} at the tag
 * from a git host the sync had not copied the tag to yet, read the 404 as "no release pipeline" (the
 * case qits-3142 has since closed), and settled the event. The request stayed RELEASED with its
 * PUBLISH gate PENDING until somebody replayed the event by hand through {@code POST
 * /ci/api/events/trigger}. This class is that replay, behind the button that should have done it.
 *
 * <p><b>The original event id, so it is idempotent.</b> The engine's at-most-once guarantee is
 * {@code unique (trigger_event_id, repo_id, config_path)}. Replaying under the id the release was
 * announced with can only add a run the first evaluation did not record. A run it did record, here
 * or on any other candidate or platform pipeline, is refused a second time. Two presses, or a press
 * racing the owed-event sweep, end in one run.
 *
 * <p><b>The payload is rebuilt from {@link CiScmRelease}</b>, the release fact {@code
 * ScmReleaseListener} wrote when the event arrived. The verbatim bytes are not kept anywhere: the owed
 * row that held them is deleted when the evaluation settles. The fact carries every field the
 * composed release pipeline reads ({@code repository} for its {@code when:}, {@code version} and
 * {@code commitSha} for its checkout, the request pair for the run's phase) and the ones qits-ci
 * carries on to {@code SoftwareRelease}. It lacks {@code projectId} and the deleted {@code branch},
 * which nothing in the engine reads.
 */
@ApplicationScoped
public class CiPublishReplay {

  private static final Logger LOG = Logger.getLogger(CiPublishReplay.class);

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Inject CiScmReleaseRepository releases;
  @Inject CiRunRepository runs;
  @Inject CiEventTriggerService triggers;

  /**
   * Evaluate the release's recorded {@code SCMRelease} again and answer the publish run it now has.
   *
   * @return empty when qits-ci recorded no release for this request in this repository, so there is
   *     nothing to replay and the caller's own 409 stands
   * @throws UnavailableException when the evaluation could not read the release's declaration, or
   *     reached no repository at all. The event then stays exactly as owed as it was, and asking
   *     again is right.
   * @throws ConflictException when the declaration was read and selected no publish pipeline: the
   *     release declares none, and a rerun cannot change that
   */
  public Optional<CiRun> replay(String repoId, String releaseRequestId) {
    CiScmRelease fact =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    releases
                        .findByReleaseRequest(releaseRequestId)
                        .filter(found -> belongsTo(found, repoId, releaseRequestId))
                        .orElse(null));
    if (fact == null) {
      return Optional.empty();
    }
    String name =
        fact.releaseRequestQualifiedId != null ? fact.releaseRequestQualifiedId : releaseRequestId;
    LOG.infof(
        "Release request %s has no %s run in %s: evaluating its %s %s of %s again",
        name, CiRunPhase.RELEASE, repoId, ReleaseJoin.RELEASE_EVENT_NAME, fact.eventId, fact.version);
    CiEventTriggerService.Evaluation done;
    try {
      done =
          triggers.evaluateNow(
              new CiEventTriggerService.Arrival(
                  fact.eventId, ReleaseJoin.RELEASE_EVENT_NAME, fact.occurredAt, payloadOf(fact)));
    } catch (RuntimeException notEvaluated) {
      // The manual door's rule: an evaluation that did not happen is never an answer about the
      // release, so the caller is told to come back rather than that nothing was declared.
      LOG.errorf(
          notEvaluated,
          "Replaying %s %s for release request %s failed",
          ReleaseJoin.RELEASE_EVENT_NAME,
          fact.eventId,
          name);
      throw new UnavailableException(
          "Release request "
              + name
              + " has no "
              + CiRunPhase.RELEASE
              + " run, and its "
              + ReleaseJoin.RELEASE_EVENT_NAME
              + " could not be evaluated again to start one. Ask again");
    }
    Optional<CiRun> run =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    runs.findNewestForReleaseRequestPhase(
                        repoId, releaseRequestId, CiRunPhase.RELEASE));
    if (run.isPresent()) {
      return run;
    }
    if (!done.answered() || !done.repositoriesUnreadable().isEmpty()) {
      throw new UnavailableException(
          "Release request "
              + name
              + " has no "
              + CiRunPhase.RELEASE
              + " run, and what "
              + fact.version
              + " declares could not be read to start one: its "
              + ReleaseJoin.RELEASE_EVENT_NAME
              + " stays owed. Ask again");
    }
    throw new ConflictException(
        "Release request "
            + name
            + " has no "
            + CiRunPhase.RELEASE
            + " run in "
            + repoId
            + ", and evaluating its "
            + ReleaseJoin.RELEASE_EVENT_NAME
            + " "
            + fact.eventId
            + " of "
            + fact.version
            + " again selected no publish pipeline: nothing its declaration holds selects this"
            + " release");
  }

  /**
   * Whether the recorded release is this repository's. The fact spells the repository the way the
   * event did, its id and maybe its name, and the run rows may spell it the other way. So a release
   * is this repository's when the fact names it, or when the request's QA run ran here: a request
   * belongs to one repository. Anything else is another repository's release, and a caller scoped
   * to this one must not start it.
   */
  /**
   * Whether this request released in this repository, as far as qits-ci knows: the version of its
   * recorded {@code SCMRelease}, {@code ""} when it has a publish run but no recorded fact, or empty
   * when neither — no tag was cut that qits-ci heard of (qits-3633). The rerun door reads it to say
   * why a green QA verdict cannot be asked again, rather than claiming a tag nobody cut.
   */
  public Optional<String> releasedVersion(String repoId, String releaseRequestId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              Optional<CiScmRelease> fact =
                  releases
                      .findByReleaseRequest(releaseRequestId)
                      .filter(found -> belongsTo(found, repoId, releaseRequestId));
              if (fact.isPresent()) {
                return Optional.of(fact.get().version == null ? "" : fact.get().version);
              }
              return runs.findNewestForReleaseRequestPhase(
                      repoId, releaseRequestId, CiRunPhase.RELEASE)
                  .map(run -> "");
            });
  }

  private boolean belongsTo(CiScmRelease fact, String repoId, String releaseRequestId) {
    return repoId.equals(fact.repoId)
        || repoId.equals(fact.repoName)
        || runs.findNewestForReleaseRequestPhase(
                repoId, releaseRequestId, CiRunPhase.RELEASE_REQUEST)
            .isPresent();
  }

  /** The {@code SCMRelease} payload, as qits-projects published it, from the fact row. */
  static String payloadOf(CiScmRelease fact) {
    ObjectNode payload = MAPPER.createObjectNode();
    payload.put("repository", fact.repoId);
    putIfSet(payload, "repositoryName", fact.repoName);
    payload.put("version", fact.version);
    putIfSet(payload, "commitSha", fact.commitSha);
    putIfSet(payload, "releaseRequestId", fact.releaseRequestId);
    putIfSet(payload, "occurredAt", fact.occurredAt == null ? null : fact.occurredAt.toString());
    putIfSet(payload, "priority", fact.priority);
    putIfSet(payload, "releaseRequestQualifiedId", fact.releaseRequestQualifiedId);
    if (fact.deployHold) {
      // TRUE or absent, as qits-projects publishes it (qits-2268).
      payload.put("deployHold", true);
    }
    return payload.toString();
  }

  private static void putIfSet(ObjectNode payload, String field, String value) {
    if (value != null && !value.isBlank()) {
      payload.put(field, value);
    }
  }
}
