package eu.wohlben.qits.ci.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.UpgradeRejectedException;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * qits-ci's callers through the gate (qits-3260), on 8080 (where the edge and the wire alias land)
 * and on 443 (where they land after the cutover), each in the credential form its code sends:
 *
 * <ul>
 *   <li>Every build step's qits-ci-daemon ({@code /ci/daemon}): a WebSocket with the run's {@code
 *       qits_tok_} in {@code Authorization}. Behind the edge it arrives as a JWT; directly the gate
 *       introspects it. A step's reports ({@code PUT /runs/{runId}/steps/{i}/reports/{kind}}) use
 *       the same token, and so does a step's screenshot record ({@code PUT|GET
 *       /runs/{runId}/screenshot-records/{key}}, up to 16 MiB).
 *   <li>qits-bootstrap ({@code POST /events/trigger}, wire alias): a {@code qits:system} JWT; its
 *       junk-bearer readiness probe still gets the 401 it waits for.
 *   <li>qits-projects, qits-maintenance, qits-workspaces, qits-orchestrator: their
 *       client-credentials JWT ({@code qits:system}) on the runs.
 *   <li>The landing app: a person's JWT with CORS. The {@code qits} CLI and its MCP service: a
 *       person's JWT, or a {@code qits_tok_}.
 *   <li>A signed-in browser on swagger-ui ({@code api-docs}), with the {@code qits-session} cookie.
 *   <li>The deployer's probe: health, with no credential.
 * </ul>
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class IngressCallersTest extends IngressCallers {

  private static final String API = "/ci/api";

  /** A handshake's status: 101, or the refusal's. */
  private int upgrade(boolean ssl, String path, Map<String, String> headers) throws Exception {
    WebSocketClient client =
        vertx.createWebSocketClient(
            new WebSocketClientOptions().setSsl(ssl).setTrustAll(true).setVerifyHost(false));
    try {
      URL base = ssl ? tls : plain;
      WebSocketConnectOptions options =
          new WebSocketConnectOptions()
              .setHost(base.getHost())
              .setPort(base.getPort())
              .setSsl(ssl)
              .setURI(path)
              // A machine sends no Origin; a page sets its own below.
              .setAllowOriginHeader(false);
      // The name the caller dials, as the Host header; the socket goes to the test server.
      options.addHeader("Host", HOST);
      headers.forEach(options::addHeader);
      try {
        WebSocket socket =
            client
                .connect(options)
                .toCompletionStage()
                .toCompletableFuture()
                .get(20, TimeUnit.SECONDS);
        socket.close();
        return 101;
      } catch (ExecutionException e) {
        if (e.getCause() instanceof UpgradeRejectedException rejected) {
          return rejected.getStatus();
        }
        throw e;
      }
    } finally {
      client.close();
    }
  }

  private static void routeAnswered(Answer answer, boolean ssl) {
    assertNotEquals(401, answer.status(), port(ssl) + ": " + answer.text());
    assertNotEquals(403, answer.status(), port(ssl) + ": " + answer.text());
  }

  @Test
  void aStepsDaemonOpensItsSocketWithTheRunsToken() throws Exception {
    stubIntrospection("qits:ci-run");
    for (boolean ssl : PORTS) {
      // Directly: the run's qits_tok_, introspected by the gate.
      assertEquals(101, upgrade(ssl, "/ci/daemon", bearer("qits_tok_run-0001")), port(ssl));
      // Behind the edge: the JWT the edge made of it.
      assertEquals(101, upgrade(ssl, "/ci/daemon", bearer(jwt("qits:ci-run"))), port(ssl));
      assertEquals(401, upgrade(ssl, "/ci/daemon", Map.of()), port(ssl));
    }
  }

  @Test
  void aStepsReportReachesTheRoute() throws Exception {
    stubIntrospection("qits:ci-run");
    byte[] report = "{}".getBytes(StandardCharsets.UTF_8);
    for (boolean ssl : PORTS) {
      Answer answer =
          send(
              ssl,
              HttpMethod.PUT,
              API + "/runs/no-such-run/steps/0/reports/junit",
              with(bearer("qits_tok_run-0001"), "Content-Type", "application/json"),
              report);
      routeAnswered(answer, ssl);
    }
  }

  @Test
  void aStepsScreenshotRecordOf11MiBReachesTheRoute() throws Exception {
    // qits ci screenshot-record (qits-3449): the run's qits_tok_, a body above Quarkus' 10 MiB
    // default that quarkus.http.limits.max-body-size=17M admits; neither the gate nor the limit
    // may refuse it before the route.
    stubIntrospection("qits:ci-run");
    byte[] record = new byte[11 * 1024 * 1024];
    String path = API + "/runs/no-such-run/screenshot-records/a-key";
    for (boolean ssl : PORTS) {
      Answer put =
          send(
              ssl,
              HttpMethod.PUT,
              path,
              with(bearer("qits_tok_run-0001"), "Content-Type", "application/octet-stream"),
              record);
      routeAnswered(put, ssl);
      assertNotEquals(413, put.status(), port(ssl) + ": " + put.text());
      routeAnswered(send(ssl, HttpMethod.GET, path, bearer("qits_tok_run-0001")), ssl);
      assertEquals(401, send(ssl, HttpMethod.GET, path, Map.of()).status(), port(ssl));
    }
  }

  @Test
  void theBootstrapsTriggerReachesTheRoute() throws Exception {
    byte[] empty = "{}".getBytes(StandardCharsets.UTF_8);
    for (boolean ssl : PORTS) {
      Answer answer =
          send(
              ssl,
              HttpMethod.POST,
              API + "/events/trigger",
              with(bearer(jwt("qits:system")), "Content-Type", "application/json"),
              empty);
      routeAnswered(answer, ssl);
      assertEquals(
          401, send(ssl, HttpMethod.GET, API + "/runs", bearer("not-a-token")).status(), port(ssl));
    }
  }

  @Test
  void thePeerServicesReadTheRuns() throws Exception {
    for (boolean ssl : PORTS) {
      Answer answer = send(ssl, HttpMethod.GET, API + "/runs/active", bearer(jwt("qits:system")));
      assertEquals(200, answer.status(), port(ssl) + ": " + answer.text());
    }
  }

  @Test
  void theLandingPageReadsWithAPersonsJwt() throws Exception {
    for (boolean ssl : PORTS) {
      Answer preflight =
          send(
              ssl,
              HttpMethod.OPTIONS,
              API + "/runs/active",
              headers(
                  "Origin", LANDING,
                  "Access-Control-Request-Method", "GET",
                  "Access-Control-Request-Headers", "authorization"));
      assertEquals(204, preflight.status(), port(ssl));
      Answer read =
          send(
              ssl,
              HttpMethod.GET,
              API + "/runs/active",
              with(bearer(jwt("qits:admin")), "Origin", LANDING));
      assertEquals(200, read.status(), port(ssl) + ": " + read.text());
      assertEquals(LANDING, read.headers().get("Access-Control-Allow-Origin"), port(ssl));
    }
  }

  @Test
  void theCliReadsWithACommissionedToken() throws Exception {
    stubIntrospection("qits:agent");
    for (boolean ssl : PORTS) {
      Answer read = send(ssl, HttpMethod.GET, API + "/runs/active", bearer("qits_tok_agent-0001"));
      assertEquals(200, read.status(), port(ssl) + ": " + read.text());
    }
  }

  @Test
  void aSignedInBrowserReadsSwaggerWithItsCookie() throws Exception {
    stubSession();
    for (boolean ssl : PORTS) {
      Map<String, String> cookie = headers("Cookie", SESSION);
      assertEquals(200, send(ssl, HttpMethod.GET, "/ci/q/openapi", cookie).status());
      assertEquals(200, send(ssl, HttpMethod.GET, "/ci/q/swagger-ui/", cookie).status());
      assertEquals(401, send(ssl, HttpMethod.GET, API + "/runs", cookie).status(), port(ssl));
    }
  }

  @Test
  void onlyHealthIsAnonymous() throws Exception {
    for (boolean ssl : PORTS) {
      assertEquals(
          200, send(ssl, HttpMethod.GET, "/ci/q/health/ready", Map.of()).status(), port(ssl));
      assertEquals(401, send(ssl, HttpMethod.GET, API + "/runs", Map.of()).status(), port(ssl));
    }
  }

  @Test
  void aTlsRequestForAnotherNameIs421() throws Exception {
    assertEquals(
        421,
        send(true, HttpMethod.GET, "/ci/q/health/ready", Map.of(), null, "mirror.qits.example.test")
            .status());
  }
}
