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

  /** The records for one repository, key, renderer and release request, newest first. */
  public List<CiScreenshotRecord> listFor(
      String projectId, String repoName, String key, String rendererImage, String releaseBranch) {
    return list(
        "projectId = ?1 and repoName = ?2 and recordKey = ?3 and rendererImage = ?4"
            + " and releaseBranch = ?5 order by createdAt desc, id desc",
        projectId,
        repoName,
        key,
        rendererImage,
        releaseBranch);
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
