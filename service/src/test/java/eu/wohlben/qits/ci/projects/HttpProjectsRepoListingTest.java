package eu.wohlben.qits.ci.projects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.ci.control.CiRepoRef;
import eu.wohlben.qits.http.QitsHttpClients;
import io.opentelemetry.api.OpenTelemetry;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link HttpProjectsRepoListing} on its own — plain JUnit against a real server on a real socket,
 * no Quarkus, since its only collaborators are a plain {@code ObjectMapper} and two config values.
 * The same shape as {@code githost/HttpGitHostRepoListingTest}: since qits-3387 the stub stands in
 * for the githost's repository rows.
 *
 * <p>Two contracts are under test rather than one. The <b>read</b>: every way it can fail answers
 * the empty list, because the caller turns that into "the repositories qits-ci already knows" and a
 * throw or a shrunk set would cost the trigger engine its evaluation. And the <b>kill switch</b>: an
 * unset {@code qits.ci.projects-url} is not a failed read but a deployment that has not moved to the
 * catalogue, which must open no socket at all.
 */
public class HttpProjectsRepoListingTest {

  private Vertx vertx;
  private HttpServer server;
  private int port;

  /** Every request the stub answered — the cache's assertion is a count. */
  private final AtomicInteger reads = new AtomicInteger();

  /** Every path and bearer header seen, so the url shape and the identity are asserted, not assumed. */
  private final List<String> paths = Collections.synchronizedList(new ArrayList<>());

  private final List<String> authorizations = Collections.synchronizedList(new ArrayList<>());

  private volatile int status = 200;
  private volatile String body = "{\"repositories\":[]}";

  @BeforeEach
  void startStub() throws Exception {
    vertx = Vertx.vertx();
    server = vertx.createHttpServer();
    server.requestHandler(
        req -> {
          reads.incrementAndGet();
          paths.add(req.path());
          authorizations.add(req.getHeader("Authorization"));
          req.response()
              .setStatusCode(status)
              .putHeader("Content-Type", "application/json")
              .end(body);
        });
    port =
        server
            .listen(0, "127.0.0.1")
            .toCompletionStage()
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS)
            .actualPort();
  }

  @AfterEach
  void stopStub() {
    server.close();
    vertx.close();
  }

  @Test
  public void theCatalogueIsReadFromTheGithostsRowsAndCarriesTheQitsOidcClientsBearer() {
    body =
        "{\"repositories\":["
            + "{\"id\":\"a1\",\"projectId\":\"qits\",\"name\":\"qits-ci\",\"mainBranch\":\"main\","
            + "\"shortSlug\":\"qcis\",\"names\":[\"qits-ci\"]},"
            + "{\"id\":\"b2\",\"projectId\":\"qits\",\"name\":\"qits-blobstore\"}]}";

    assertEquals(
        List.of(
            new CiRepoRef("a1", "qits", "qits-ci"), new CiRepoRef("b2", "qits", "qits-blobstore")),
        listing().repositories());
    assertEquals(List.of("/githost/api/repository-records"), paths);
    assertEquals(
        List.of("Bearer machine-token"),
        authorizations,
        "the qits oidc client's bearer, never an X-Qits-User/X-Qits-Roles pair");
  }

  @Test
  public void archivedFlagIsParsedAndDefaultsToFalseWhenAbsent() {
    // qits-3743: githost includes archived on repository records; absent defaults to false for
    // rolling-deploy compatibility.
    body =
        "{\"repositories\":["
            + "{\"id\":\"a1\",\"projectId\":\"qits\",\"name\":\"qits-active\",\"archived\":false},"
            + "{\"id\":\"b2\",\"projectId\":\"qits\",\"name\":\"qits-archived\",\"archived\":true},"
            + "{\"id\":\"c3\",\"projectId\":\"qits\",\"name\":\"qits-legacy\"}]}";

    List<CiRepoRef> refs = listing().repositories();
    assertEquals(
        List.of(
            CiRepoRef.of("a1", "qits", "qits-active", false),
            CiRepoRef.of("b2", "qits", "qits-archived", true),
            CiRepoRef.of("c3", "qits", "qits-legacy", false)),
        refs);
    assertFalse(refs.get(0).archived());
    assertTrue(refs.get(1).archived());
    assertFalse(refs.get(2).archived());
  }

  @Test
  public void withNoBearerTheCallFailsClosedAndOpensNoSocket() {
    // Owner ruling 2026-10-18: no pair as a fallback when the client is off.
    assertTrue(listing("http://127.0.0.1:" + port, null).repositories().isEmpty());
    assertEquals(0, reads.get(), "no socket is opened with no bearer from the qits oidc client");
  }

  @Test
  public void aTrailingSlashOnTheConfiguredBaseDoesNotDoubleTheSegment() {
    body = "{\"repositories\":[{\"id\":\"a1\",\"projectId\":\"qits\",\"name\":\"qits-ci\"}]}";

    assertEquals(1, listing("http://127.0.0.1:" + port + "/").repositories().size());
    assertEquals(List.of("/githost/api/repository-records"), paths);
  }

  @Test
  public void anEntryWithNoNameIsSkippedBecauseItHasNoPublicAddress() {
    // No name ⇒ no content route to read trigger files from. Answering it id-addressed would be a
    // read against the scheme that belongs to qits-projects alone after the cutover.
    body =
        "{\"repositories\":["
            + "{\"id\":\"a1\",\"projectId\":\"qits\",\"name\":\"qits-ci\"},"
            + "{\"id\":\"b2\",\"projectId\":\"qits\",\"name\":null},"
            + "{\"id\":\"c3\",\"projectId\":\"qits\"}]}";

    assertEquals(List.of(new CiRepoRef("a1", "qits", "qits-ci")), listing().repositories());
  }

  @Test
  public void anEntryThatCouldEscapeAUrlIsSkippedRatherThanFailingTheListing() {
    // All three values reach a url, so they are filtered exactly as the git host's ids are — and one
    // bad entry must not cost the rest of the page.
    body =
        "{\"repositories\":["
            + "{\"id\":\"a1\",\"projectId\":\"qits\",\"name\":\"qits-ci\"},"
            + "{\"id\":\"../etc\",\"projectId\":\"qits\",\"name\":\"x\"},"
            + "{\"id\":\"b2\",\"projectId\":\"../etc\",\"name\":\"x\"},"
            + "{\"id\":\"c3\",\"projectId\":\"qits\",\"name\":\"has space\"}]}";

    assertEquals(List.of(new CiRepoRef("a1", "qits", "qits-ci")), listing().repositories());
  }

  @Test
  public void anUnsetUrlIsNotConfiguredAndOpensNoSocket() {
    HttpProjectsRepoListing unset = new HttpProjectsRepoListing();
    unset.projectsUrl = Optional.empty();
    unset.objectMapper = new ObjectMapper();
    unset.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    unset.buildClient();

    assertFalse(unset.configured(), "an unset key is the fallback arm, not a broken deployment");
    assertTrue(unset.repositories().isEmpty());
    assertEquals(0, reads.get());
  }

  @Test
  public void anUnsetGithostIsNotCalledAtAll() {
    HttpProjectsRepoListing listing = listing("http://127.0.0.1:" + port);
    listing.gitHostUrl = null;

    assertTrue(listing.configured(), "the kill switch is qits.ci.projects-url alone");
    assertTrue(listing.repositories().isEmpty());
    assertEquals(0, reads.get());
  }

  @Test
  public void anUnreachableGithostAnswersEmptyRatherThanThrowing() throws Exception {
    int deadPort;
    try (ServerSocket socket = new ServerSocket(0)) {
      deadPort = socket.getLocalPort();
    } // closed immediately — nothing listens here now, so the connection is refused

    assertTrue(listing("http://127.0.0.1:" + deadPort).repositories().isEmpty());
  }

  @Test
  public void aFailedReadAnswersEmpty() {
    // The contract says a failed read is a 5xx, and that is what must not shrink the candidate set.
    status = 503;
    body = "{\"repositories\":[{\"id\":\"a1\",\"projectId\":\"qits\",\"name\":\"qits-ci\"}]}";

    assertTrue(listing().repositories().isEmpty());
  }

  @Test
  public void aBodyThatIsNotJsonAnswersEmpty() {
    body = "not json at all";

    assertTrue(listing().repositories().isEmpty());
  }

  @Test
  public void aBodyWithoutARepositoriesArrayAnswersEmpty() {
    body = "{\"repos\":[]}";

    assertTrue(listing().repositories().isEmpty());
  }

  @Test
  public void aGithostUrlThatIsNotHttpIsNotCalledAtAll() {
    assertTrue(listing("file:///tmp/qits-githost").repositories().isEmpty());
    assertEquals(0, reads.get(), "no socket is opened for a scheme that cannot answer");
  }

  @Test
  public void aSuccessfulListingStandsInForTheNextReadWithinItsTtl() {
    body = "{\"repositories\":[{\"id\":\"a1\",\"projectId\":\"qits\",\"name\":\"qits-ci\"}]}";
    HttpProjectsRepoListing listing = listing();

    assertEquals(1, listing.repositories().size());
    body =
        "{\"repositories\":["
            + "{\"id\":\"a1\",\"projectId\":\"qits\",\"name\":\"qits-ci\"},"
            + "{\"id\":\"b2\",\"projectId\":\"qits\",\"name\":\"qits-cd\"}]}";
    assertEquals(1, listing.repositories().size(), "still the cached answer");
    assertEquals(1, reads.get());
  }

  @Test
  public void aFailedReadIsNotCached() {
    // Otherwise a githost that came back up would stay invisible for the whole window.
    status = 503;
    HttpProjectsRepoListing listing = listing();
    assertTrue(listing.repositories().isEmpty());

    status = 200;
    body = "{\"repositories\":[{\"id\":\"a1\",\"projectId\":\"qits\",\"name\":\"qits-ci\"}]}";
    assertEquals(1, listing.repositories().size());
    assertEquals(2, reads.get());
  }

  private HttpProjectsRepoListing listing() {
    return listing("http://127.0.0.1:" + port);
  }

  private HttpProjectsRepoListing listing(String gitHostUrl) {
    return listing(gitHostUrl, "machine-token");
  }

  /** The kill switch set, the catalogue read from {@code gitHostUrl}. */
  private HttpProjectsRepoListing listing(String gitHostUrl, String bearer) {
    HttpProjectsRepoListing listing = new HttpProjectsRepoListing();
    listing.projectsUrl = Optional.of("https://projects.qits.example.test");
    listing.gitHostUrl = gitHostUrl;
    listing.objectMapper = new ObjectMapper();
    listing.gitHostBearer = () -> Optional.ofNullable(bearer);
    listing.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    listing.buildClient();
    return listing;
  }
}
