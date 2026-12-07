package eu.wohlben.qits.ci.dto;

/**
 * The answer to storing a screenshot record (qits-3449). Every field but {@code key} comes from the
 * run's own row.
 *
 * @param references how many references the record holds
 * @param files how many files the record holds
 */
public record CiScreenshotRecordStoredDto(
    String key,
    String contentSha256,
    String commitSha,
    String rendererImage,
    String runId,
    int references,
    int files) {}
