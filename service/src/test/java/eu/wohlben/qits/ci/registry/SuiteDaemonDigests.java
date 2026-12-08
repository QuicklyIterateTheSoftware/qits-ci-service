package eu.wohlben.qits.ci.registry;

import io.quarkus.test.Mock;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.Optional;

/**
 * <b>The daemons store's digest answer for the service suite</b> (qits-3425), {@link
 * SuiteImagePins}' reason: no store answers in the suite, so a lease asked there is told no digest,
 * without HTTP, rather than every lease waiting out a lookup of an address nothing serves. {@link
 * HttpDaemonDigestsTest} holds the real client.
 */
@Mock
@ApplicationScoped
public class SuiteDaemonDigests extends HttpDaemonDigests {

  @Override
  public Optional<String> sha256(String name, String version) {
    return Optional.empty();
  }
}
