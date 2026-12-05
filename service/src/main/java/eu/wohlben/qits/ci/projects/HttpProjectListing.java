package eu.wohlben.qits.ci.projects;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * qits-projects' project list, read for one fact: which slug each project id has. {@code GET
 * {qits.ci.projects-url}/projects/api/projects} → {@code {"entries":[{"project":{"id","slug",…}},
 * …]}}. {@link ProjectSlugs} is the one reader; it keeps the answer and decides when to ask again.
 *
 * <p>It exists for epic qits-2909 (qits-2950): every event names a project by its logical id, the
 * slug, and qits-ci's run rows hold the project as the repository catalogue and the arriving events
 * named it — the UUID, mostly. The build and release events are where that id becomes the slug.
 *
 * <p>Everything else is {@link HttpProjectsRepoListing}'s, for its reasons: the same key ({@code
 * qits.ci.projects-url}, unset means not {@link #configured()}), the same bearer and nothing beside
 * it (no bearer fails closed and opens no socket), the same timeouts, an instance {@code
 * HttpClient} wrapped through {@link QitsHttpClients}, and a {@code readTree} walk so nothing needs
 * registering for the native image. <b>It never throws</b>: a failed read is one WARN and null.
 */
@ApplicationScoped
public class HttpProjectListing {

  private static final Logger LOG = Logger.getLogger(HttpProjectListing.class);

  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

  static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(3);

  /** The path qits-projects serves its project list under. */
  static final String LISTING_PATH = "/projects/api/projects";

  private HttpClient client;

  @ConfigProperty(name = "qits.ci.projects-url")
  Optional<String> projectsUrl;

  @Inject ObjectMapper objectMapper;
  @Inject QitsHttpClients clients;
  @Inject GitHostBearer gitHostBearer;

  @PostConstruct
  void buildClient() {
    client = clients.wrap(HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build());
  }

  /** Whether {@code qits.ci.projects-url} is set; no request is made. */
  public boolean configured() {
    return projectsUrl.filter(url -> !url.isBlank()).isPresent();
  }

  /**
   * Every project's id mapped to its slug, or null when the list could not be read (not
   * configured, no bearer, unreachable, not 200, not the expected body). An entry without both an
   * id and a slug is skipped.
   */
  public Map<String, String> slugsById() {
    if (!configured()) {
      return null;
    }
    String url = listingUrl();
    if (!isHttp(url)) {
      LOG.debugf("%s is not an HTTP qits-projects — no project list to read", url);
      return null;
    }
    Optional<String> token = gitHostBearer.token();
    if (token.isEmpty()) {
      LOG.warnf(
          "No bearer from the qits oidc client (quarkus.oidc-client.qits) — not reading the"
              + " project list from %s",
          url);
      return null;
    }
    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(url))
              .timeout(REQUEST_TIMEOUT)
              .header("Authorization", "Bearer " + token.get())
              .header("Accept", "application/json")
              .GET()
              .build();
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        LOG.warnf("Could not read the project list from %s: HTTP %d", url, response.statusCode());
        return null;
      }
      return parse(url, response.body());
    } catch (Exception e) {
      LOG.warnf("Could not read the project list from %s: %s", url, e.toString());
      return null;
    }
  }

  Map<String, String> parse(String url, String body) {
    JsonNode root;
    try {
      root = objectMapper.readTree(body);
    } catch (Exception notJson) {
      LOG.warnf("The project list at %s is not JSON: %s", url, notJson.toString());
      return null;
    }
    JsonNode entries = root == null ? null : root.get("entries");
    if (entries == null || !entries.isArray()) {
      LOG.warnf("The project list at %s carries no \"entries\" array", url);
      return null;
    }
    Map<String, String> slugs = new HashMap<>();
    for (JsonNode entry : entries) {
      JsonNode project = entry == null ? null : entry.get("project");
      String id = text(project, "id");
      String slug = text(project, "slug");
      if (id != null && slug != null) {
        slugs.put(id.toLowerCase(Locale.ROOT), slug);
      }
    }
    return Map.copyOf(slugs);
  }

  private static String text(JsonNode node, String field) {
    JsonNode at = node == null ? null : node.get(field);
    return at == null || !at.isTextual() || at.textValue().isBlank() ? null : at.textValue();
  }

  /** {@code <base>/projects/api/projects}. */
  String listingUrl() {
    return projectsUrl.orElse("").replaceAll("/+$", "") + LISTING_PATH;
  }

  private static boolean isHttp(String url) {
    try {
      String scheme = URI.create(url).getScheme();
      return scheme != null
          && switch (scheme.toLowerCase(Locale.ROOT)) {
            case "http", "https" -> true;
            default -> false;
          };
    } catch (RuntimeException notAUrl) {
      return false;
    }
  }
}
