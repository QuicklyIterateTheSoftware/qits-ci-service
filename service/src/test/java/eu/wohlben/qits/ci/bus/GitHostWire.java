package eu.wohlben.qits.ci.bus;

import eu.wohlben.qits.eventstream.control.CanonicalJson;
import eu.wohlben.qits.eventstream.control.EventFrame;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The git host's four ref-move events as they cross the wire: a name and the payload's fields,
 * canonicalized by the real {@link CanonicalJson}. A hand-kept transcription of the git host's
 * events (qits-githost-service README, "Events"; the Go githost publishes the same), as {@code
 * ScmReleaseContractTest} keeps {@code SCMRelease}: this service reads these payloads by name with
 * {@code readTree} and keeps no record of them, and it no longer depends on the git host's
 * vocabulary jar, which has no home once the Java git host retires (qits-3177).
 */
public final class GitHostWire {

  public static final String SCM_PUBLISH_COMMIT = "SCMPublishCommit";
  public static final String SCM_PUBLISH_TAG = "SCMPublishTag";
  public static final String SCM_DELETE_BRANCH = "SCMDeleteBranch";
  public static final String SCM_DELETE_TAG = "SCMDeleteTag";

  /** One event: its wire name, when it happened, and its payload fields. */
  public record Event(String name, Instant occurredAt, Map<String, Object> fields) {

    /** The canonical payload, byte for byte what qits-events stores. */
    public String payload() {
      return CanonicalJson.canonicalize(fields);
    }

    /** The frame a consumer is handed. */
    public EventFrame frame() {
      return new EventFrame(UUID.randomUUID().toString(), name, occurredAt, payload(), null, null, null);
    }
  }

  private GitHostWire() {}

  public static Event publishCommit(
      String repoId,
      String projectId,
      String repoName,
      String branch,
      String oldSha,
      String sha,
      List<String> parents,
      String authorName,
      String authorEmail,
      Instant authoredAt,
      Instant committedAt,
      String message,
      Instant receivedAt) {
    return new Event(
        SCM_PUBLISH_COMMIT,
        receivedAt,
        fields(
            "repoId", repoId, "projectId", projectId, "repoName", repoName, "branch", branch,
            "oldSha", oldSha, "sha", sha, "parents", parents == null ? List.of() : parents,
            "authorName", authorName, "authorEmail", authorEmail, "authoredAt", authoredAt,
            "committedAt", committedAt, "message", message, "receivedAt", receivedAt));
  }

  public static Event publishTag(
      String repoId,
      String projectId,
      String repoName,
      String tagName,
      String sha,
      String targetSha,
      String taggerName,
      String taggerEmail,
      String message,
      boolean annotated,
      Instant receivedAt) {
    return new Event(
        SCM_PUBLISH_TAG,
        receivedAt,
        fields(
            "repoId", repoId, "projectId", projectId, "repoName", repoName, "tagName", tagName,
            "sha", sha, "targetSha", targetSha, "taggerName", taggerName, "taggerEmail",
            taggerEmail, "message", message, "annotated", annotated, "receivedAt", receivedAt));
  }

  public static Event deleteBranch(
      String repoId, String projectId, String repoName, String branch, String sha, Instant at) {
    return new Event(
        SCM_DELETE_BRANCH,
        at,
        fields(
            "repoId", repoId, "projectId", projectId, "repoName", repoName, "branch", branch,
            "sha", sha, "receivedAt", at));
  }

  public static Event deleteTag(
      String repoId, String projectId, String repoName, String tagName, String sha, Instant at) {
    return new Event(
        SCM_DELETE_TAG,
        at,
        fields(
            "repoId", repoId, "projectId", projectId, "repoName", repoName, "tagName", tagName,
            "sha", sha, "receivedAt", at));
  }

  /** A field map in the order given; a null value is left out, as the canonical form leaves it. */
  private static Map<String, Object> fields(Object... keysAndValues) {
    Map<String, Object> fields = new LinkedHashMap<>();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      if (keysAndValues[i + 1] != null) {
        fields.put((String) keysAndValues[i], keysAndValues[i + 1]);
      }
    }
    return fields;
  }
}
