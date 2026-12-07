package eu.wohlben.qits.ci.githost;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.ci.control.CiSourceChanges;
import eu.wohlben.qits.http.QitsHttpClients;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * {@link CiSourceChanges} over the git host's browse API: {@code GET
 * <qits.ci.git-host-url>/githost/api/repositories/{repoId}/commits/{commit}/changes?parent=…}, with
 * {@link GitHostBearer}'s token, as {@link HttpGitConfigSource} reads. Never throws: anything but a
 * readable 200 is empty. The body is read as a tree, so it needs no native registration.
 */
@ApplicationScoped
public class HttpGitHostChanges implements CiSourceChanges {

  private static final Logger LOG = Logger.getLogger(HttpGitHostChanges.class);

  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

  /** A list of up to 2000 files can take the host a moment. */
  static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

  /** The largest answer read: 2000 entries are far below it. */
  static final int MAX_BYTES = 4 * 1024 * 1024;

  private static final Pattern REPO_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]{0,63}");

  private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}|[0-9a-f]{64}");

  @ConfigProperty(name = "qits.ci.git-host-url")
  String gitHostUrl;

  @Inject ObjectMapper objectMapper;

  @Inject GitHostBearer gitHostBearer;

  @Inject QitsHttpClients clients;

  private HttpClient client;

  @PostConstruct
  void buildClient() {
    client = clients.wrap(HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build());
  }

  @Override
  public Optional<Changes> between(String repoId, String commit, String parent) {
    if (repoId == null || !REPO_ID.matcher(repoId).matches()
        || commit == null || !SHA.matcher(commit).matches()
        || parent == null || !SHA.matcher(parent).matches()) {
      return Optional.empty();
    }
    String url =
        gitHostUrl.replaceAll("/+$", "")
            + "/githost/api/repositories/"
            + repoId
            + "/commits/"
            + commit
            + "/changes?parent="
            + URLEncoder.encode(parent, StandardCharsets.UTF_8);
    try {
      HttpRequest.Builder building =
          HttpRequest.newBuilder(URI.create(url)).timeout(REQUEST_TIMEOUT).GET();
      gitHostBearer
          .token()
          .filter(value -> !value.isBlank())
          .ifPresent(token -> building.header("Authorization", "Bearer " + token));
      HttpResponse<java.io.InputStream> response =
          client.send(building.build(), HttpResponse.BodyHandlers.ofInputStream());
      byte[] body;
      try (java.io.InputStream in = response.body()) {
        body = in.readNBytes(MAX_BYTES + 1);
      }
      if (response.statusCode() != 200) {
        LOG.infof("The git host answered %d for %s", response.statusCode(), url);
        return Optional.empty();
      }
      if (body.length > MAX_BYTES) {
        LOG.warnf("The git host's change list for %s is over %d bytes", url, MAX_BYTES);
        return Optional.empty();
      }
      return parse(objectMapper.readTree(body));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    } catch (Exception e) {
      LOG.infof("Could not read %s from the git host: %s", url, e.toString());
      return Optional.empty();
    }
  }

  static Optional<Changes> parse(JsonNode root) {
    if (root == null || !root.path("files").isArray() || !root.path("truncated").isBoolean()) {
      return Optional.empty();
    }
    List<Change> files = new ArrayList<>();
    for (JsonNode file : root.get("files")) {
      if (!file.path("path").isTextual()) {
        return Optional.empty();
      }
      files.add(
          new Change(
              file.get("path").asText(),
              text(file.get("oldPath")),
              text(file.get("oldMode")),
              text(file.get("newMode"))));
    }
    return Optional.of(new Changes(files, root.get("truncated").asBoolean()));
  }

  private static String text(JsonNode node) {
    return node != null && node.isTextual() ? node.asText() : null;
  }
}
