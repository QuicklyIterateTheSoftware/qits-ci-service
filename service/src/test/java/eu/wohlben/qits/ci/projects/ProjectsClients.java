package eu.wohlben.qits.ci.projects;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.http.QitsHttpClients;
import io.opentelemetry.api.OpenTelemetry;
import java.util.Optional;

/**
 * {@link HttpProjectsRepoListing}, {@link HttpProjectsReleaseRequestListing} and {@link
 * HttpProjectListing} wired by hand
 * against one base url, for tests outside this package — the consumer pacts (qits-1149) point them
 * at a pact mock server.
 */
public final class ProjectsClients {

  private ProjectsClients() {}

  /**
   * The catalogue read from the githost at {@code gitHostUrl} (qits-3387), with the kill switch
   * {@code qits.ci.projects-url} set.
   */
  public static HttpProjectsRepoListing repoListing(String gitHostUrl, String bearer) {
    HttpProjectsRepoListing listing = new HttpProjectsRepoListing();
    listing.projectsUrl = Optional.of("https://projects.qits.example.test");
    listing.gitHostUrl = gitHostUrl;
    listing.objectMapper = new ObjectMapper();
    listing.gitHostBearer = () -> Optional.ofNullable(bearer);
    listing.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    listing.buildClient();
    return listing;
  }

  /** {@link #repoListing(String, String)} with a bearer every pact row may present. */
  public static HttpProjectsRepoListing repoListing(String gitHostUrl) {
    return repoListing(gitHostUrl, "machine-token");
  }

  public static HttpProjectsReleaseRequestListing releaseRequestListing(
      String projectsUrl, String bearer) {
    HttpProjectsReleaseRequestListing listing = new HttpProjectsReleaseRequestListing();
    listing.projectsUrl = Optional.ofNullable(projectsUrl);
    listing.objectMapper = new ObjectMapper();
    listing.gitHostBearer = () -> Optional.ofNullable(bearer);
    listing.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    listing.buildClient();
    return listing;
  }

  /** {@link #releaseRequestListing(String, String)} with a bearer every pact row may present. */
  public static HttpProjectsReleaseRequestListing releaseRequestListing(String projectsUrl) {
    return releaseRequestListing(projectsUrl, "machine-token");
  }

  public static HttpProjectListing projectListing(String projectsUrl, String bearer) {
    HttpProjectListing listing = new HttpProjectListing();
    listing.projectsUrl = Optional.ofNullable(projectsUrl);
    listing.objectMapper = new ObjectMapper();
    listing.gitHostBearer = () -> Optional.ofNullable(bearer);
    listing.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    listing.buildClient();
    return listing;
  }

  /** {@link #projectListing(String, String)} with a bearer every pact row may present. */
  public static HttpProjectListing projectListing(String projectsUrl) {
    return projectListing(projectsUrl, "machine-token");
  }
}
