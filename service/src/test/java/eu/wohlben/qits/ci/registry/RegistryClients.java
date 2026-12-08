package eu.wohlben.qits.ci.registry;

import eu.wohlben.qits.http.QitsHttpClients;
import io.opentelemetry.api.OpenTelemetry;
import java.util.Optional;

/**
 * The qits-artifacts clients wired by hand against one origin, for tests outside this package —
 * the consumer pacts (qits-1149) point them at a pact mock server through {@code qits.artifacts.url}.
 */
public final class RegistryClients {

  private RegistryClients() {}

  /**
   * {@link HttpImagePins} for a platform whose public domain is {@code domain} — images bare under
   * {@code qits/} or under {@code registry.qits.<domain>} — asking {@code artifactsUrl}.
   */
  public static HttpImagePins imagePins(String domain, String artifactsUrl) {
    HttpImagePins pins = new HttpImagePins();
    pins.artifactsImageRepository = "qits";
    pins.addresses = eu.wohlben.qits.ci.targethost.CiSlotAddresses.forDomain(domain);
    pins.artifactsUrl = Optional.of(artifactsUrl);
    pins.artifactsMavenRegistryUrl = "";
    pins.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    pins.buildClient();
    return pins;
  }

  /** {@link HttpDaemonDigests} asking {@code artifactsUrl} (qits-3425). */
  public static HttpDaemonDigests daemonDigests(String artifactsUrl) {
    HttpDaemonDigests digests = new HttpDaemonDigests();
    digests.artifactsUrl = Optional.of(artifactsUrl);
    digests.artifactsMavenRegistryUrl = "";
    digests.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    digests.buildClient();
    return digests;
  }

  /** {@link HttpArtifactPresence} asking {@code artifactsUrl}. */
  public static HttpArtifactPresence presence(String artifactsUrl) {
    HttpArtifactPresence presence = new HttpArtifactPresence();
    presence.artifactsUrl = Optional.of(artifactsUrl);
    presence.artifactsMavenRegistryUrl = "";
    // qits-artifacts records its go modules under a clone's prefix, qits.localhost/… (qits-3197).
    presence.domain = Optional.of("localhost");
    presence.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    presence.buildClient();
    return presence;
  }
}
