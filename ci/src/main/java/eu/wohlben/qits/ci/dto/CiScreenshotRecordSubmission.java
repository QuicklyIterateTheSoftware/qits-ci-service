package eu.wohlben.qits.ci.dto;

import java.util.List;

/**
 * What a run sends to record a complete screenshot render (qits-3449): the screenshot references
 * and the other output files. Everything identifying is taken from the run, never from here.
 *
 * @param sourcesTree git's tree id of the writer's checkout without the outputs
 * @param scriptSha256 the sha256 of the kind script that rendered
 * @param references the {@code .png.ref} files: path, the sha256 and the size of the image each
 *     names
 * @param files the other outputs ({@code routes.json}, {@code renderer.txt}), base64
 */
public record CiScreenshotRecordSubmission(
    String sourcesTree, String scriptSha256, List<Reference> references, List<File> files) {

  /** One screenshot reference: its path in the repository and the image it names. */
  public record Reference(String path, String sha256, long size) {}

  /** One output file: its path in the repository and its bytes, base64. */
  public record File(String path, String content) {}
}
