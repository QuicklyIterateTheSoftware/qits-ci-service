package eu.wohlben.qits.ci.registry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.control.CiArtifact;
import eu.wohlben.qits.ci.control.CiArtifactPresence.Probe;
import eu.wohlben.qits.ci.control.CiArtifactPresence.Verdict;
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
 * {@link HttpArtifactPresence} on its own — plain JUnit against a real store on a real socket, no
 * Quarkus, for {@link HttpImagePinsTest}'s reason: everything under test is one hand-rolled client's
 * url shape and its reading of each answer. The three-attempt retry is the join's and is asserted in
 * {@code ReleaseJoinTest}.
 */
public class HttpArtifactPresenceTest {

  private static final String VERSION = "2026.1001.120000";

  private Vertx vertx;
  private HttpServer server;
  private int port;

  /** Raw request uris, so an encoded scope is visible as sent. */
  private final List<String> uris = Collections.synchronizedList(new ArrayList<>());

  /** The Authorization header of each request, {@code "null"} when none was sent. */
  private final List<String> authorizations = Collections.synchronizedList(new ArrayList<>());

  private volatile int status = 200;
  private volatile String body = "";

  @BeforeEach
  void startStub() throws Exception {
    vertx = Vertx.vertx();
    server = vertx.createHttpServer();
    server.requestHandler(
        req -> {
          uris.add(req.uri());
          authorizations.add(String.valueOf(req.getHeader("Authorization")));
          req.response().setStatusCode(status).end(body);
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
  public void aMavenVersionIsAskedAtItsPomUnderTheConfiguredMavenRoot() {
    Probe probe = presence().probe(CiArtifact.Type.MAVEN, "eu.wohlben.qits:qits-thing", VERSION);

    assertEquals(Verdict.PRESENT, probe.verdict(), probe.detail());
    assertEquals(
        List.of(
            "/artifacts/maven/maven/eu/wohlben/qits/qits-thing/"
                + VERSION
                + "/qits-thing-"
                + VERSION
                + ".pom"),
        uris);
  }

  @Test
  public void aMavenFourOhFourIsAbsent() {
    status = 404;
    assertEquals(
        Verdict.ABSENT,
        presence().probe(CiArtifact.Type.MAVEN, "eu.wohlben.qits:qits-thing", VERSION).verdict());
  }

  @Test
  public void aServerErrorIsInconclusiveAndNamesTheStatus() {
    status = 503;
    Probe probe = presence().probe(CiArtifact.Type.MAVEN, "eu.wohlben.qits:qits-thing", VERSION);
    assertEquals(Verdict.INCONCLUSIVE, probe.verdict());
    assertTrue(probe.detail().contains("503"), probe.detail());
  }

  @Test
  public void anNpmPackumentListingTheVersionIsPresentAndAScopeIsOneEncodedSegment() {
    body = "{\"name\":\"@qits/ui\",\"versions\":{\"" + VERSION + "\":{},\"1.0.0\":{}}}";

    Probe probe = presence().probe(CiArtifact.Type.NPM, "@qits/ui", VERSION);

    assertEquals(Verdict.PRESENT, probe.verdict(), probe.detail());
    assertEquals(List.of("/artifacts/npm/npm/@qits%2fui"), uris);
  }

  @Test
  public void anNpmPackumentWithoutTheVersionIsAbsent() {
    body = "{\"name\":\"@qits/ui\",\"versions\":{\"1.0.0\":{}}}";
    assertEquals(Verdict.ABSENT, presence().probe(CiArtifact.Type.NPM, "@qits/ui", VERSION).verdict());
  }

  @Test
  public void anNpmFourOhFourIsAbsentAndAnUnreadablePackumentIsInconclusive() {
    status = 404;
    assertEquals(Verdict.ABSENT, presence().probe(CiArtifact.Type.NPM, "@qits/ui", VERSION).verdict());
    status = 200;
    body = "<html>not a packument</html>";
    assertEquals(
        Verdict.INCONCLUSIVE, presence().probe(CiArtifact.Type.NPM, "@qits/ui", VERSION).verdict());
  }

  @Test
  public void anUnreachableStoreIsInconclusive() throws Exception {
    int closed;
    try (ServerSocket socket = new ServerSocket(0)) {
      closed = socket.getLocalPort();
    }
    HttpArtifactPresence presence = new HttpArtifactPresence();
    presence.artifactsUrl = Optional.empty();
    presence.artifactsMavenRegistryUrl = "http://127.0.0.1:" + closed + "/artifacts/maven/maven";
    presence.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    presence.buildClient();

    assertEquals(
        Verdict.INCONCLUSIVE,
        presence.probe(CiArtifact.Type.MAVEN, "eu.wohlben.qits:x", VERSION).verdict());
    assertEquals(Verdict.INCONCLUSIVE, presence.probe(CiArtifact.Type.NPM, "x", VERSION).verdict());
  }

  @Test
  public void anExplicitOriginWinsAndBothRootsHangOffIt() {
    HttpArtifactPresence presence = new HttpArtifactPresence();
    presence.artifactsUrl = Optional.of("http://127.0.0.1:" + port + "/");
    presence.artifactsMavenRegistryUrl = "http://elsewhere.invalid:1/artifacts/maven/maven";
    presence.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    presence.buildClient();
    body = "{\"versions\":{\"" + VERSION + "\":{}}}";

    assertEquals(
        Verdict.PRESENT, presence.probe(CiArtifact.Type.MAVEN, "a.b:c", VERSION).verdict());
    assertEquals(Verdict.PRESENT, presence.probe(CiArtifact.Type.NPM, "c", VERSION).verdict());
    assertEquals(
        List.of(
            "/artifacts/maven/maven/a/b/c/" + VERSION + "/c-" + VERSION + ".pom",
            "/artifacts/npm/npm/c"),
        uris);
  }

  @Test
  public void aTypeTheStoreIsNotAskedAboutAndAMalformedCoordinateAreInconclusiveWithoutASocket() {
    assertEquals(
        Verdict.INCONCLUSIVE, presence().probe(CiArtifact.Type.DOCKER, "qits/x", VERSION).verdict());
    assertEquals(
        Verdict.INCONCLUSIVE,
        presence().probe(CiArtifact.Type.MAVEN, "no-colon-here", VERSION).verdict());
    assertEquals(List.of(), uris);
  }

  // --- newest (qits-620) -------------------------------------------------------------------------

  @Test
  public void theNewestIsAskedAtTheContentHashDoorWithTheNameAsDeclared() {
    body =
        "{\"ecosystem\":\"maven\",\"name\":\"eu.wohlben.qits:qits-thing\",\"version\":\"2026.1001.1\","
            + "\"contentHash\":null}";

    Probe maven = presence().newest(CiArtifact.Type.MAVEN, "eu.wohlben.qits:qits-thing");
    Probe npm = presence().newest(CiArtifact.Type.NPM, "@qits/projects-golden-masters");

    assertEquals(Verdict.PRESENT, maven.verdict(), maven.detail());
    assertEquals("2026.1001.1", maven.version());
    assertEquals(Verdict.PRESENT, npm.verdict(), npm.detail());
    // The coordinate as declared — the store's NAME grammar and the qits CLI's own spelling — so
    // the `:` and the scope's `/` stay literal.
    assertEquals(
        List.of(
            "/artifacts/content-hashes/maven/eu.wohlben.qits:qits-thing/-/newest",
            "/artifacts/content-hashes/npm/@qits/projects-golden-masters/-/newest"),
        uris);
  }

  @Test
  public void aNewestFourOhFourIsAbsentAndAnythingElseIsInconclusive() {
    status = 404;
    assertEquals(
        Verdict.ABSENT, presence().newest(CiArtifact.Type.MAVEN, "a.b:c").verdict());
    status = 503;
    Probe failed = presence().newest(CiArtifact.Type.MAVEN, "a.b:c");
    assertEquals(Verdict.INCONCLUSIVE, failed.verdict());
    assertTrue(failed.detail().contains("503"), failed.detail());
    status = 200;
    body = "{\"version\":null}";
    assertEquals(
        Verdict.INCONCLUSIVE, presence().newest(CiArtifact.Type.NPM, "@qits/x").verdict());
    body = "not json";
    assertEquals(
        Verdict.INCONCLUSIVE, presence().newest(CiArtifact.Type.NPM, "@qits/x").verdict());
  }

  @Test
  public void aNewestOfAnotherTypeOrAHostileNameIsInconclusiveWithoutASocket() {
    assertEquals(
        Verdict.INCONCLUSIVE, presence().newest(CiArtifact.Type.DOCKER, "qits/x").verdict());
    assertEquals(
        Verdict.INCONCLUSIVE, presence().newest(CiArtifact.Type.MAVEN, "a:../../b").verdict());
    assertEquals(
        Verdict.INCONCLUSIVE, presence().newest(CiArtifact.Type.NPM, "@qits/x?y=1").verdict());
    assertEquals(List.of(), uris);
  }

  // --- go (qits-3197) ----------------------------------------------------------------------------

  @Test
  public void aGoVersionIsAskedAtItsInfoUnderTheHostedGoproxyInGoSpelling() {
    body = "{\"Version\":\"v0.20261204.81632\",\"Time\":\"2026-12-04T08:16:32Z\"}";

    Probe probe = presence().probe(CiArtifact.Type.GO, "qits-eventstream-golib", "2026.1204.81632");

    assertEquals(Verdict.PRESENT, probe.verdict(), probe.detail());
    assertEquals(
        List.of("/artifacts/go/go/qits.example.test/qits-eventstream-golib/@v/v0.20261204.81632.info"),
        uris);
  }

  @Test
  public void aGoFourOhFourOrFourTenIsAbsentAndAServerErrorInconclusive() {
    status = 404;
    assertEquals(
        Verdict.ABSENT, presence().probe(CiArtifact.Type.GO, "lib", "2026.906.1").verdict());
    status = 410;
    assertEquals(
        Verdict.ABSENT, presence().probe(CiArtifact.Type.GO, "lib", "2026.906.1").verdict());
    status = 503;
    Probe failed = presence().probe(CiArtifact.Type.GO, "lib", "2026.906.1");
    assertEquals(Verdict.INCONCLUSIVE, failed.verdict());
    assertTrue(failed.detail().contains("503"), failed.detail());
    assertEquals("/artifacts/go/go/qits.example.test/lib/@v/v0.20260906.1.info", uris.get(0));
  }

  @Test
  public void aGoModulePathIsEscapedPerTheModuleProxyProtocol() {
    presence().probe(CiArtifact.Type.GO, "Team/MyLib", "2026.1204.0");
    presence().newest(CiArtifact.Type.GO, "Team/MyLib");

    assertEquals(
        List.of(
            "/artifacts/go/go/qits.example.test/!team/!my!lib/@v/v0.20261204.0.info",
            "/artifacts/go/go/qits.example.test/!team/!my!lib/@v/list"),
        uris);
  }

  @Test
  public void theGoSpellingOfACalverPadsTheDateAndNeverTheTime() {
    assertEquals("v0.20261204.81632", HttpArtifactPresence.goVersionOf("2026.1204.81632"));
    assertEquals("v0.20260906.1", HttpArtifactPresence.goVersionOf("2026.906.1"));
    assertEquals("v0.20261204.0", HttpArtifactPresence.goVersionOf("2026.1204.0"));
    assertEquals(null, HttpArtifactPresence.goVersionOf("2026.1301.1"));
    assertEquals(null, HttpArtifactPresence.goVersionOf("1.2.3"));
    assertEquals("2026.1204.81632", HttpArtifactPresence.calverOfGo("v0.20261204.81632"));
    assertEquals("2026.919.40352", HttpArtifactPresence.calverOfGo("v0.20260919.40352"));
    assertEquals(null, HttpArtifactPresence.calverOfGo("v1.2.3"));
    assertEquals(null, HttpArtifactPresence.calverOfGo("v0.0.0-20261204081632-abcdefabcdef"));
  }

  @Test
  public void aGoVersionThatIsNotACalverOrAGoModuleWithoutADomainIsInconclusiveWithoutASocket() {
    assertEquals(
        Verdict.INCONCLUSIVE, presence().probe(CiArtifact.Type.GO, "lib", "1.2.3").verdict());
    assertEquals(
        Verdict.INCONCLUSIVE, presence().probe(CiArtifact.Type.GO, "../lib", "2026.906.1").verdict());
    assertEquals(
        Verdict.INCONCLUSIVE, presence().probe(CiArtifact.Type.GO, "/lib", "2026.906.1").verdict());
    HttpArtifactPresence noDomain = presence();
    noDomain.domain = Optional.of(" . ");
    assertEquals(
        Verdict.INCONCLUSIVE, noDomain.probe(CiArtifact.Type.GO, "lib", "2026.906.1").verdict());
    noDomain.domain = Optional.empty();
    assertEquals(Verdict.INCONCLUSIVE, noDomain.newest(CiArtifact.Type.GO, "lib").verdict());
    assertEquals(List.of(), uris);
  }

  @Test
  public void theGoNewestIsTheNewestReleaseOnTheListAnsweredAsItsCalver() {
    body =
        "v0.20261204.175030\nv0.20261204.201138\nv0.20261204.81632\nv0.20260919.999999\n"
            + "v0.0.0-20991231000000-abcdefabcdef\nv1.0.0\n";

    Probe newest = presence().newest(CiArtifact.Type.GO, "qits-eventstream-golib");

    assertEquals(Verdict.PRESENT, newest.verdict(), newest.detail());
    assertEquals("2026.1204.201138", newest.version());
    assertEquals(List.of("/artifacts/go/go/qits.example.test/qits-eventstream-golib/@v/list"), uris);
  }

  @Test
  public void aGoNewestOfAnUnknownModuleOrAnEmptyListIsAbsentAndAnErrorInconclusive() {
    status = 404;
    assertEquals(Verdict.ABSENT, presence().newest(CiArtifact.Type.GO, "lib").verdict());
    status = 200;
    body = "";
    assertEquals(Verdict.ABSENT, presence().newest(CiArtifact.Type.GO, "lib").verdict());
    body = "v1.0.0\n";
    assertEquals(Verdict.ABSENT, presence().newest(CiArtifact.Type.GO, "lib").verdict());
    status = 502;
    assertEquals(Verdict.INCONCLUSIVE, presence().newest(CiArtifact.Type.GO, "lib").verdict());
  }

  @Test
  public void anExplicitOriginCarriesTheGoproxyToo() {
    HttpArtifactPresence presence = presence();
    presence.artifactsUrl = Optional.of("http://127.0.0.1:" + port + "/");
    presence.artifactsMavenRegistryUrl = "http://elsewhere.invalid:1/artifacts/maven/maven";
    presence.domain = Optional.of(" Example.TEST. ");

    assertEquals(Verdict.PRESENT, presence.probe(CiArtifact.Type.GO, "lib", "2026.906.1").verdict());
    assertEquals(List.of("/artifacts/go/go/qits.example.test/lib/@v/v0.20260906.1.info"), uris);
  }

  @Test
  public void everyReadPresentsTheQitsBearerWhenThereIsOne() {
    // The store is dialled at its edge host now (qits-1414): each of the three reads carries the
    // service's own `qits` bearer, and with none the read is still made.
    HttpArtifactPresence presence = presence();
    presence.bearer = () -> Optional.of("machine-token");
    body = "{\"versions\":{\"" + VERSION + "\":{}},\"version\":\"" + VERSION + "\"}";
    presence.probe(CiArtifact.Type.MAVEN, "a.b:c", VERSION);
    presence.probe(CiArtifact.Type.NPM, "c", VERSION);
    presence.newest(CiArtifact.Type.MAVEN, "a.b:c");
    presence.probe(CiArtifact.Type.GO, "lib", VERSION);
    presence.newest(CiArtifact.Type.GO, "lib");
    presence().probe(CiArtifact.Type.MAVEN, "a.b:c", VERSION);

    assertEquals(
        List.of(
            "Bearer machine-token",
            "Bearer machine-token",
            "Bearer machine-token",
            "Bearer machine-token",
            "Bearer machine-token",
            "null"),
        authorizations);
  }

  private HttpArtifactPresence presence() {
    HttpArtifactPresence presence = new HttpArtifactPresence();
    presence.artifactsUrl = Optional.empty();
    presence.artifactsMavenRegistryUrl = "http://127.0.0.1:" + port + "/artifacts/maven/maven";
    presence.domain = Optional.of("example.test");
    presence.clients = QitsHttpClients.of(OpenTelemetry.noop(), null);
    presence.buildClient();
    return presence;
  }
}
