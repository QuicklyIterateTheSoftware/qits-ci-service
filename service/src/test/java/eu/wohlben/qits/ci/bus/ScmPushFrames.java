package eu.wohlben.qits.ci.bus;

import eu.wohlben.qits.eventstream.control.EventFrame;
import java.time.Instant;
import java.util.List;

/**
 * A push, as it arrives: one {@link EventFrame} carrying an {@code SCMPublishCommit} payload.
 *
 * <p>This is what every suite here used to build as a JSON body for {@code POST
 * /ci/api/events/post-receive}. The endpoint is gone, so a test drives the listeners instead, and
 * the frame's payload is canonicalized by the real {@code CanonicalJson} from the git host's wire
 * fields ({@link GitHostWire}), so what a test hands a listener is byte for byte what qits-githost
 * publishes. This service reads the payload by name and keeps no record of it (qits-3177).
 *
 * <p>Shared across packages ({@code api} drives it too) rather than copied per test class, which is
 * the opposite of what this repo does with {@code FakeCiStepRunner} — those are duplicated because
 * the two MODULES do not share a test classpath, and everything here is one module.
 */
public final class ScmPushFrames {

  /** The all-zero sha git reports as the old id of a newly created branch. */
  public static final String ZERO_SHA = "0".repeat(40);

  private ScmPushFrames() {}

  /** An ordinary push: the branch moved, and CI is meant to build it. */
  public static EventFrame push(String repoId, String branch, String oldSha, String sha) {
    return commit(repoId, null, null, branch, oldSha, sha).frame();
  }

  /**
   * A push that arrived on the <b>name-addressed</b> route: the same payload, with the {@code
   * projectId}/{@code repoName} the git host fills in from the address.
   */
  public static EventFrame named(
      String repoId, String projectId, String repoName, String branch, String oldSha, String sha) {
    return commit(repoId, projectId, repoName, branch, oldSha, sha).frame();
  }

  /**
   * The event, with the head-commit metadata a real push carries filled in. None of it reaches a
   * run row today; it is here because a payload that omitted it would not be the payload under
   * test. {@code projectId}/{@code repoName} are null for an id-addressed push and set for a
   * name-addressed one.
   */
  public static GitHostWire.Event commit(
      String repoId,
      String projectId,
      String repoName,
      String branch,
      String oldSha,
      String sha) {
    Instant receivedAt = Instant.parse("2026-08-10T09:00:00Z");
    return GitHostWire.publishCommit(
        repoId, projectId, repoName, branch, oldSha, sha,
        ZERO_SHA.equals(oldSha) ? List.of() : List.of(oldSha),
        "A Pusher", "pusher@example.invalid", receivedAt, receivedAt, "a commit", receivedAt);
  }
}
