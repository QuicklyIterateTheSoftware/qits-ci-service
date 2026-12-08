package eu.wohlben.qits.ci.registry;

import eu.wohlben.qits.ci.control.CiDaemonDigests;
import eu.wohlben.qits.ci.githost.GitHostBearer;
import eu.wohlben.qits.http.QitsHttpClients;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * The sole production {@link CiDaemonDigests} (qits-3425): one {@code HEAD
 * <origin>/artifacts/daemons/<name>/<version>} against qits-artifacts' daemons store, read off the
 * {@code Docker-Content-Digest} header that route answers with — the digest of the very bytes a
 * lease downloads from it. A CI lease caches the {@code qits-ci-daemon} and the qits CLI on a volume
 * every lease can write, so it checks each against the digest this names rather than trusting a
 * file name.
 *
 * <p><b>Strict, and never a throw.</b> Only {@code sha256:} and exactly 64 lowercase hex characters
 * is a digest; a 404, any other status, a missing or malformed header, a timeout, a refused
 * connection or an unconfigured origin is empty, and the lease goes on without one. A HEAD sends no
 * body, so the 43 MB binary is never transferred to answer it.
 *
 * <p><b>A success is remembered for the life of the process, a failure is not.</b> A version in the
 * daemons store is immutable — a re-publish is a 409 — so its digest can never change, and every
 * lease after the first costs no request. A failure is asked again by the next lease.
 *
 * <p>The origin, the bearer, the timeouts and the client are {@link HttpArtifactPresence}'s exactly,
 * for its reasons: {@link ArtifactsOrigin}'s derivation, the {@code qits} bearer when there is one,
 * and an instance client wrapped through {@link QitsHttpClients} because native-image refuses a
 * static one.
 */
@ApplicationScoped
public class HttpDaemonDigests implements CiDaemonDigests {

  private static final Logger LOG = Logger.getLogger(HttpDaemonDigests.class);

  /** Bound on opening the socket. */
  static final Duration CONNECT_TIMEOUT = HttpArtifactPresence.CONNECT_TIMEOUT;

  /** Bound on the whole exchange: a HEAD has no body to wait for. */
  static final Duration REQUEST_TIMEOUT = HttpArtifactPresence.REQUEST_TIMEOUT;

  /** qits-artifacts' daemons store under its root — the route a lease downloads both binaries from. */
  static final String DAEMONS_PATH = "/artifacts/daemons";

  /** The header the store answers a daemon binary's digest in. */
  static final String DIGEST_HEADER = "Docker-Content-Digest";

  /** The only digest accepted: {@code sha256:} and 64 lowercase hex characters, nothing around it. */
  private static final Pattern DIGEST = Pattern.compile("sha256:([0-9a-f]{64})");

  /** One path segment of the store's {@code <name>/<version>}: nothing to encode, no {@code ..}. */
  private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9._+-]+");

  /** {@code <name>/<version>} to its digest, successes only. */
  private final Map<String, String> resolved = new ConcurrentHashMap<>();

  private HttpClient client;

  @ConfigProperty(name = "qits.artifacts.url")
  Optional<String> artifactsUrl;

  @ConfigProperty(name = "qits.artifacts.maven.registry-url")
  String artifactsMavenRegistryUrl;

  @Inject QitsHttpClients clients;

  /** The {@code qits} oidc client's bearer ({@code IdpGitHostBearer}), sent when there is one. */
  @Inject GitHostBearer bearer;

  /** Built here rather than at the field — see {@code HttpGitConfigSource#buildClient}. */
  @PostConstruct
  void buildClient() {
    client = clients.wrap(HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build());
  }

  @Override
  public Optional<String> sha256(String name, String version) {
    if (!segment(name) || !segment(version)) {
      return Optional.empty();
    }
    String key = name + "/" + version;
    String known = resolved.get(key);
    if (known != null) {
      return Optional.of(known);
    }
    Optional<String> asked = ask(key);
    asked.ifPresent(digest -> resolved.putIfAbsent(key, digest));
    return asked;
  }

  private Optional<String> ask(String key) {
    String origin;
    try {
      origin = origin();
    } catch (RuntimeException unreadable) {
      origin = "";
    }
    if (origin.isBlank()) {
      LOG.debugf("no digest for daemon %s: this deployment states no qits-artifacts origin", key);
      return Optional.empty();
    }
    String url = origin + DAEMONS_PATH + "/" + key;
    try {
      HttpResponse<Void> response =
          client.send(
              ArtifactsOrigin.withBearer(
                      HttpRequest.newBuilder(URI.create(url))
                          .timeout(REQUEST_TIMEOUT)
                          .method("HEAD", HttpRequest.BodyPublishers.noBody()),
                      bearer)
                  .build(),
              HttpResponse.BodyHandlers.discarding());
      if (response.statusCode() != 200) {
        LOG.warnf(
            "no digest for daemon %s: HEAD %s answered HTTP %d", key, url, response.statusCode());
        return Optional.empty();
      }
      String header = response.headers().firstValue(DIGEST_HEADER).orElse("");
      Matcher digest = DIGEST.matcher(header);
      if (!digest.matches()) {
        LOG.warnf(
            "no digest for daemon %s: HEAD %s answered 200 with no usable %s",
            key, url, DIGEST_HEADER);
        return Optional.empty();
      }
      return Optional.of(digest.group(1));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    } catch (Exception e) {
      LOG.warnf("no digest for daemon %s: HEAD %s could not be asked: %s", key, url, e);
      return Optional.empty();
    }
  }

  /** The store's origin, {@code ""} when none is stated. */
  String origin() {
    return ArtifactsOrigin.of(artifactsUrl, artifactsMavenRegistryUrl);
  }

  private static boolean segment(String value) {
    return value != null && SEGMENT.matcher(value).matches() && !value.contains("..");
  }
}
