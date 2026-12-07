package eu.wohlben.qits.ci.persistence;

import eu.wohlben.qits.ci.entity.CiScreenshotRecordContent;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;

/** Panache DAO for {@link CiScreenshotRecordContent}, keyed by its content hash. */
@ApplicationScoped
public class CiScreenshotRecordContentRepository
    implements PanacheRepositoryBase<CiScreenshotRecordContent, String> {

  /**
   * Stores a content row unless one with this hash exists. One statement, so two runs storing the
   * same content at once do not collide.
   */
  public void insertIfAbsent(
      String contentSha256, byte[] body, int referenceCount, int fileCount, Instant at) {
    getEntityManager()
        .createNativeQuery(
            "insert into screenshot_record_content"
                + " (content_sha256, body, reference_count, file_count, created_at)"
                + " values (?1, ?2, ?3, ?4, ?5) on conflict (content_sha256) do nothing")
        .setParameter(1, contentSha256)
        .setParameter(2, body)
        .setParameter(3, referenceCount)
        .setParameter(4, fileCount)
        .setParameter(5, at)
        .executeUpdate();
  }

  /** Deletes every content row no record names; answers how many went. */
  public int deleteUnused() {
    return getEntityManager()
        .createNativeQuery(
            "delete from screenshot_record_content c where not exists"
                + " (select 1 from screenshot_record r where r.content_sha256 = c.content_sha256)")
        .executeUpdate();
  }
}
