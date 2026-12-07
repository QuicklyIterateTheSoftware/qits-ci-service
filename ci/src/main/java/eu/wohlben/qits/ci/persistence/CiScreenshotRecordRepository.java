package eu.wohlben.qits.ci.persistence;

import eu.wohlben.qits.ci.entity.CiScreenshotRecord;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Panache DAO for {@link CiScreenshotRecord}. */
@ApplicationScoped
public class CiScreenshotRecordRepository
    implements PanacheRepositoryBase<CiScreenshotRecord, UUID> {

  /** The records of one repository, release branch, key, renderer and kind script, newest first. */
  public List<CiScreenshotRecord> listFor(
      String projectId,
      String repoName,
      String releaseBranch,
      String key,
      String rendererImage,
      String kindScript) {
    return list(
        "projectId = ?1 and repoName = ?2 and releaseBranch = ?3 and recordKey = ?4"
            + " and rendererImage = ?5 and kindScriptSha256 = ?6 order by createdAt desc, id desc",
        projectId,
        repoName,
        releaseBranch,
        key,
        rendererImage,
        kindScript);
  }

  /** A run's record for one key, or empty. */
  public Optional<CiScreenshotRecord> findByRunAndKey(String runId, String key) {
    return find("runId = ?1 and recordKey = ?2", runId, key).firstResultOptional();
  }

  /** Deletes every record created before {@code cutoff}; answers how many went. */
  public long deleteCreatedBefore(Instant cutoff) {
    return delete("createdAt < ?1", cutoff);
  }

  /** Deletes the records of these runs; answers how many went. */
  public long deleteByRuns(List<String> runIds) {
    return delete("runId in ?1", runIds);
  }
}
