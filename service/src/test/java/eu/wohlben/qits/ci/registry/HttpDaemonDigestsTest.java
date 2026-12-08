package eu.wohlben.qits.ci.registry;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@link HttpDaemonDigests} on its own (qits-3425) — plain JUnit against a stub store on a real
 * socket, {@link HttpArtifactPresenceTest}'s shape: the url it asks, its strict reading of the
 * digest header, that no failure ever throws, and that a success is asked once while a failure is
 * asked again.
 */
public class HttpDaemonDigestsTest {

  private static final String HEX = "0123456789abcdef".repeat(4);

  private static final String VERSION = "2026.1001.120000";

  private Vertx vertx;
  private HttpServer server;
  private int port;

  /** Each request as {@code <method> <uri>}. */
  private final List<String> requests = Collections.synchronizedList(new ArrayList<>());

  private volatile int status = 200;
  private volatile String digest = "sha256:" + HEX;

  @BeforeEach
  void startStub() throws Exception {
    vertx = Vertx.vertx();
    server = vertx.createHttpServer();
    server.requestHandler(
        req -> {
          requests.add(req.method() + " " + req.uri());
          var response = req.response().setStatusCode(status);
          if (digest != null) {
            response.putHeader("Docker-Content-Digest", digest);
          }
          response.end();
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
  public void aPublishedVersionIsItsDigestsHexAskedWithAHeadAtTheDaemonsStore() {
    assertEquals(Optional.of(HEX), digests().sha256("qits-ci-daemon", VERSION));
    assertEquals(List.of("HEAD /artifacts/daemons/qits-ci-daemon/" + VERSION), requests);
  }

  @Test
  public void anUnknownVersionIsUnresolved() {
    status = 404;
    digest = null;
    assertEquals(Optional.empty(), digests().sha256("qits-ci-daemon", VERSION));
  }

  @Test
  public void anythingButSha256AndSixtyFourLowercaseHexIsUnresolved() {
    for (String malformed :
        List.of(
            HEX,
            "sha256:" + HEX.toUpperCase(),
            "sha256:" + HEX.substring(1),
            "sha256:" + HEX + "0",
            "sha512:" + HEX,
            " sha256:" + HEX,
            "sha256:" + HEX.substring(1) + "g")) {
      digest = malformed;
      assertEquals(Optional.empty(), digests().sha256("qits-ci-daemon", VERSION), malformed);
    }
    digest = null;
    assertEquals(Optional.empty(), digests().sha256("qits-ci-daemon", VERSION), "no header");
  }

  @Test
  public void aResolvedDigestIsAskedOnceAndAFailureIsAskedAgain() {
    HttpDaemonDigests digests = digests();

    status = 503;
    assertEquals(Optional.empty(), digests.sha256("qits-platform-access-cli", VERSION));
    status = 200;
    assertEquals(Optional.of(HEX), digests.sha256("qits-platform-access-cli", VERSION));
    assertEquals(Optional.of(HEX), digests.sha256("qits-platform-access-cli", VERSION));

    assertEquals(2, requests.size(), "the failure was asked again, the success only once");
    // Another coordinate is its own question.
    assertEquals(Optional.of(HEX), digests.sha256("qits-ci-daemon", VERSION));
    assertEquals(3, requests.size());
  }

  @Test
  public void anUnreachableOrUnconfiguredStoreIsUnresolvedAndNeverThrows() throws Exception {
    int closed;
    try (ServerSocket socket = new ServerSocket(0)) {
      closed = socket.getLocalPort();
    }
    assertEquals(
        Optional.empty(),
        RegistryClients.daemonDigests("http://127.0.0.1:" + closed)
            .sha256("qits-ci-daemon", VERSION));

    HttpDaemonDigests unconfigured = new HttpDaemonDigests();
    unconfigured.artifactsUrl = Optional.empty();
    unconfigured.artifactsMavenRegistryUrl = "";
    unconfigured.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    unconfigured.buildClient();
    assertEquals(Optional.empty(), unconfigured.sha256("qits-ci-daemon", VERSION));
  }

  @Test
  public void aCoordinateThatIsNotOneSafeSegmentEachIsNeverAsked() {
    HttpDaemonDigests digests = digests();
    assertEquals(Optional.empty(), digests.sha256("../v2", VERSION));
    assertEquals(Optional.empty(), digests.sha256("qits-ci-daemon", "1/../2"));
    assertEquals(Optional.empty(), digests.sha256("", VERSION));
    assertEquals(Optional.empty(), digests.sha256("qits-ci-daemon", null));
    assertEquals(List.of(), requests);
  }

  private HttpDaemonDigests digests() {
    return RegistryClients.daemonDigests("http://127.0.0.1:" + port);
  }
}
