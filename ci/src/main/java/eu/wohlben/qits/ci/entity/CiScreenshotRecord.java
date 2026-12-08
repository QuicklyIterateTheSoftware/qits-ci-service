package eu.wohlben.qits.ci.entity;

import eu.wohlben.qits.eventstream.Uncaused;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/**
 * One run's record of a complete screenshot render (qits-3449): for its repository, its release
 * request, a sources key and the renderer image, which content it produced. Unique per (run, key).
 *
 * <p>Every column but {@link #recordKey} comes from the run's own row, never from the caller.
 *
 * <p>{@code @Uncaused}: the run that wrote it carries the cause, as for {@link CiReport}.
 */
@Entity
@Table(name = "screenshot_record")
@Uncaused
public class CiScreenshotRecord extends PanacheEntityBase {

  @Id public UUID id;

  @Column(name = "project_id", nullable = false)
  public String projectId;

  @Column(name = "repo_name", nullable = false)
  public String repoName;

  /** The release request's backing branch, {@code release/<qualifiedId>}, from the writer run. */
  @Column(name = "release_branch", nullable = false)
  public String releaseBranch;

  /** The sources key the run computed: 64 lowercase hex. */
  @Column(name = "record_key", nullable = false, length = 64)
  public String recordKey;

  /** The ci-slot image the run's lease started with, pinned by digest. */
  @Column(name = "renderer_image", nullable = false, columnDefinition = "text")
  public String rendererImage;

  @Column(name = "content_sha256", nullable = false, length = 64)
  public String contentSha256;

  @Column(name = "run_id", nullable = false)
  public String runId;

  /** The commit the run's worktree was made at (the fold, for an automation run). */
  @Column(name = "commit_sha", nullable = false, length = 64)
  public String commitSha;

  /** sha256 of the screenshot-baselines kind file of the qits-ci that stored the row. */
  @Column(name = "kind_script_sha256", nullable = false, length = 64)
  public String kindScriptSha256;

  /** The sources tree the writer claimed; the key is derived from it and {@link #scriptSha256}. */
  @Column(name = "sources_tree", nullable = false, length = 64)
  public String sourcesTree;

  /** The kind script's sha256 the writer claimed. */
  @Column(name = "script_sha256", nullable = false, length = 64)
  public String scriptSha256;

  @Column(name = "created_at", nullable = false)
  public Instant createdAt;
}
