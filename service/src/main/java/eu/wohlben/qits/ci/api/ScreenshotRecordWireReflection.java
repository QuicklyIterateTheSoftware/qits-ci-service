package eu.wohlben.qits.ci.api;

import eu.wohlben.qits.ci.dto.CiScreenshotRecordDto;
import eu.wohlben.qits.ci.dto.CiScreenshotRecordStoredDto;
import eu.wohlben.qits.ci.dto.CiScreenshotRecordSubmission;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Native-image registration for the screenshot record answers (qits-3449), {@link
 * ReportWireReflection}'s pattern. The body is read as a tree and needs none; the answers and
 * their nested records are listed so serialisation does not depend on how deep the build-time scan
 * reaches.
 */
@RegisterForReflection(
    targets = {
      CiScreenshotRecordSubmission.class,
      CiScreenshotRecordSubmission.Reference.class,
      CiScreenshotRecordSubmission.File.class,
      CiScreenshotRecordStoredDto.class,
      CiScreenshotRecordDto.class,
      CiScreenshotRecordDto.Writer.class
    })
public final class ScreenshotRecordWireReflection {

  private ScreenshotRecordWireReflection() {}
}
