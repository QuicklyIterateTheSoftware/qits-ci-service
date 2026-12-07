package eu.wohlben.qits.ci.control;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.Optional;

/**
 * {@link CiSourceChanges} for the ci suite: the git host never answers, so only a writer at the
 * reader's own commit is verified. The production client is {@code
 * service/…/githost/HttpGitHostChanges}; this module has none, as {@code FakeStepImagePins} says.
 */
@ApplicationScoped
public class FakeSourceChanges implements CiSourceChanges {

  @Override
  public Optional<Changes> between(String repoId, String commit, String parent) {
    return Optional.empty();
  }
}
