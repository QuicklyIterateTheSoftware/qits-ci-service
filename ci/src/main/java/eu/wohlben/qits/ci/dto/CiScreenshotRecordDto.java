package eu.wohlben.qits.ci.dto;

import java.time.Instant;
import java.util.List;

/**
 * A screenshot record as a run reads it (qits-3449): the outputs recorded for its repository, its
 * release request, a sources key and its renderer image, and every run that recorded them.
 *
 * @param releaseBranch the release request's backing branch the record belongs to
 * @param sourcesTree the sources tree the key was derived from
 * @param scriptSha256 the script hash the key was derived from
 * @param writers every run of the request that recorded this content, newest first
 * @param references the recorded references, sorted by path
 * @param files the recorded files, sorted by path
 */
public record CiScreenshotRecordDto(
    String key,
    String rendererImage,
    String releaseBranch,
    String sourcesTree,
    String scriptSha256,
    String contentSha256,
    List<Writer> writers,
    List<CiScreenshotRecordSubmission.Reference> references,
    List<CiScreenshotRecordSubmission.File> files) {

  /** A run that recorded the content, the commit its worktree was at and the tree it claimed. */
  public record Writer(String runId, String commitSha, String sourcesTree, Instant recordedAt) {}
}
