package eu.wohlben.qits.ci.entity;

import eu.wohlben.qits.db.exposure.Technical;
import eu.wohlben.qits.eventstream.Uncaused;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * The outputs of one screenshot render, stored once per content hash (qits-3449): the gzip of the
 * canonical JSON document of references and files.
 *
 * <p>{@code @Uncaused}: it is written with a {@link CiScreenshotRecord}, whose run carries the
 * cause.
 */
@Entity
@Table(name = "screenshot_record_content")
@Uncaused
@Technical(
    reason =
        "Deduplicated storage behind screenshot records; its lists are served through the record"
            + " that names it, never on their own.")
public class CiScreenshotRecordContent extends PanacheEntityBase {

  /** sha256 of the canonical document's UTF-8 bytes, 64 lowercase hex. */
  @Id
  @Column(name = "content_sha256", length = 64)
  public String contentSha256;

  /** gzip of the canonical document. */
  @Column(name = "body", nullable = false)
  public byte[] body;

  @Column(name = "reference_count", nullable = false)
  public int referenceCount;

  @Column(name = "file_count", nullable = false)
  public int fileCount;

  @Column(name = "created_at", nullable = false)
  public Instant createdAt;
}
