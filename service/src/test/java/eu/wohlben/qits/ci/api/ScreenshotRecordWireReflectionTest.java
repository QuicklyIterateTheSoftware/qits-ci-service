package eu.wohlben.qits.ci.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import eu.wohlben.qits.ci.dto.CiScreenshotRecordDto;
import eu.wohlben.qits.ci.dto.CiScreenshotRecordStoredDto;
import eu.wohlben.qits.ci.dto.CiScreenshotRecordSubmission;
import io.quarkus.runtime.annotations.RegisterForReflection;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The screenshot record answers are registered for the native image (qits-3449). */
class ScreenshotRecordWireReflectionTest {

  @Test
  void everyScreenshotRecordRecordIsRegistered() {
    RegisterForReflection registration =
        ScreenshotRecordWireReflection.class.getAnnotation(RegisterForReflection.class);
    assertNotNull(registration);
    assertEquals(
        Set.of(
            CiScreenshotRecordSubmission.class,
            CiScreenshotRecordSubmission.Reference.class,
            CiScreenshotRecordSubmission.File.class,
            CiScreenshotRecordStoredDto.class,
            CiScreenshotRecordDto.class,
            CiScreenshotRecordDto.Writer.class),
        Set.of(registration.targets()));
  }
}
