package eu.wohlben.qits.ci.dto;

import java.time.Instant;
import java.util.List;

/**
 * A screenshot record as a run reads it (qits-3449): the outputs recorded for its repository, a
 * sources key and its renderer image, and every run that recorded them.
 *
 * @param writers the runs that recorded this content, newest first
 * @param references the recorded references, sorted by path
 * @param files the recorded files, sorted by path
 */
public record CiScreenshotRecordDto(
    String key,
    String rendererImage,
    String contentSha256,
    List<Writer> writers,
    List<CiScreenshotRecordSubmission.Reference> references,
    List<CiScreenshotRecordSubmission.File> files) {

  /** A run that recorded the content, and the commit its worktree was at. */
  public record Writer(String runId, String commitSha, Instant recordedAt) {}
}
