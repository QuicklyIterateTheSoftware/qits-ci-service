package eu.wohlben.qits.ci.toggles;

import eu.wohlben.qits.ci.githost.GitHostBearer;
import eu.wohlben.qits.http.CallerHeader;
import eu.wohlben.qits.http.QitsHttpClients;
import eu.wohlben.qits.http.RetryPolicy;
import io.opentelemetry.api.OpenTelemetry;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Reads a githost toggle from qits-toggles at call time: {@code GET
 * <qits.toggles.url>/toggles/api/toggle/<slug>/boolean}, which answers JSON {@code true} or {@code
 * false}, with the service's own qits:system bearer.
 *
 * <p>An answer is kept for {@link #CACHE_TTL} only, so a flip back takes effect at once. Anything
 * but a clear {@code true} is off: no URL configured, no bearer, a timeout, a non-200, a body that
 * is not {@code true}. A failure is logged at WARN at most once a minute.
 *
 * <p>Temporary: remove with the toggles after the cutover (qits-3168).
 */
@ApplicationScoped
public class HttpGithostToggles implements GithostToggles {

  private static final Logger LOG = Logger.getLogger(HttpGithostToggles.class);

  static final Duration TIMEOUT = Duration.ofSeconds(2);
  static final Duration CACHE_TTL = Duration.ofSeconds(3);
  static final Duration WARN_EVERY = Duration.ofMinutes(1);

  @ConfigProperty(name = "qits.toggles.url")
  Optional<String> togglesUrl;

  @Inject GitHostBearer bearer;
  @Inject Instance<OpenTelemetry> openTelemetry;

  HttpClient client;
  LongSupplier clock = System::nanoTime;

  private record Answer(boolean on, long expiresAt) {}

  private final Map<String, Answer> answers = new ConcurrentHashMap<>();
  private volatile long nextWarnAt = Long.MIN_VALUE;

  /**
   * Wrapped for the caller header and tracing, but with no retries: the standard policy rides out a
   * refused connection for 30 s, and a toggle read must fall back to "off" within about 2 s.
   */
  @PostConstruct
  void buildClient() {
    OpenTelemetry telemetry =
        openTelemetry != null && openTelemetry.isResolvable()
            ? openTelemetry.get()
            : OpenTelemetry.noop();
    client =
        QitsHttpClients.wrap(
            HttpClient.newBuilder().connectTimeout(TIMEOUT).build(),
            telemetry,
            CallerHeader.value().orElse(null),
            RetryPolicy.none());
  }

  @Override
  public boolean on(String slug) {
    long now = clock.getAsLong();
    Answer cached = answers.get(slug);
    if (cached != null && now - cached.expiresAt() < 0) {
      return cached.on();
    }
    boolean on = read(slug);
    answers.put(slug, new Answer(on, now + CACHE_TTL.toNanos()));
    return on;
  }

  private boolean read(String slug) {
    String base = togglesUrl == null ? "" : togglesUrl.map(String::trim).orElse("");
    if (base.isEmpty()) {
      return false; // not configured: today's githost, and nothing worth a warning
    }
    String url = base.replaceAll("/+$", "") + "/toggles/api/toggle/" + slug + "/boolean";
    Optional<String> token = bearer == null ? Optional.empty() : bearer.token();
    if (token.isEmpty()) {
      warn("no bearer from the qits oidc client to read toggle %s; treating it as off", slug);
      return false;
    }
    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(url))
              .timeout(TIMEOUT)
              .header("Authorization", "Bearer " + token.get())
              .header("Accept", "application/json")
              .GET()
              .build();
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        warn("toggle %s answered HTTP %d at %s; treating it as off", slug, response.statusCode(), url);
        return false;
      }
      return "true".equals(response.body() == null ? "" : response.body().trim());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    } catch (Exception e) {
      warn("could not read toggle %s at %s: %s; treating it as off", slug, url, e.toString());
      return false;
    }
  }

  private void warn(String format, Object... params) {
    long now = clock.getAsLong();
    if (nextWarnAt != Long.MIN_VALUE && now - nextWarnAt < 0) {
      return;
    }
    nextWarnAt = now + WARN_EVERY.toNanos();
    LOG.warnf(format, params);
  }
}
