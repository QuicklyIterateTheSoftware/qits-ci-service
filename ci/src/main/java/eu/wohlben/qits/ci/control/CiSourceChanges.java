package eu.wohlben.qits.ci.control;

import java.util.List;
import java.util.Optional;

/**
 * The files that differ between two commits of a repository, as the git host's {@code git
 * diff-tree -r -M} answers them (qits-3449). Screenshot records use it to check that a writer's
 * commit has the same sources as the reader's.
 *
 * <p>The client is {@code githost/HttpGitHostChanges}; {@code ci/} stays free of {@code
 * java.net.http}.
 */
public interface CiSourceChanges {

  /** One changed file. {@code oldPath} is set for a rename or copy; a mode is null when absent. */
  record Change(String path, String oldPath, String oldMode, String newMode) {}

  /** The changes, and whether the host cut the list short. */
  record Changes(List<Change> files, boolean truncated) {}

  /**
   * The files that changed from {@code parent} to {@code commit} in the repository. Empty when the
   * host did not answer 200 with a readable list: a missing commit, an error, no host.
   */
  Optional<Changes> between(String repoId, String commit, String parent);
}
