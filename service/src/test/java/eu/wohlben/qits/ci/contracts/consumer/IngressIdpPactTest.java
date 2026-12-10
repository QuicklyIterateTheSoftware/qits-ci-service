package eu.wohlben.qits.ci.contracts.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import au.com.dius.pact.consumer.ConsumerPactRunnerKt;
import au.com.dius.pact.consumer.PactVerificationResult;
import au.com.dius.pact.consumer.model.MockProviderConfig;
import au.com.dius.pact.core.model.PactSpecVersion;
import eu.wohlben.qits.ingress.IdpCalls;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * The gate's idp rows of {@link PeerContracts}, made by qits-ingress-core's own {@link IdpCalls}
 * against the pact mock server, so the pact holds what the library really sends.
 * qits-mirror-service's test of the same name, with the two session rows added.
 */
@QuarkusTest
@TestProfile(IngressIdpPactTest.MockIdp.class)
class IngressIdpPactTest {

  static {
    System.setProperty("pact_do_not_track", "true");
  }

  static final String RELAY = "eu.wohlben.qits.ci.ingress-idp-mock";

  /** The library pointed at the mock server, with the service client the introspect states name. */
  public static class MockIdp implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      String[] pair = decode(params(PeerContracts.GATE_INTROSPECT).get("authorization"));
      return Map.of(
          "qits.ingress.idp.url",
          "http://127.0.0.1:" + port() + "/idp",
          "qits.ingress.idp.issuer",
          "http://127.0.0.1:" + port(),
          "qits.ingress.idp.client-id",
          pair[0],
          "qits.ingress.idp.client-secret",
          pair[1],
          "qits.ingress.idp.retry-window",
          "0s");
    }
  }

  @Inject IdpCalls calls;

  @Test
  void aBasicClientIdAndSecretIsSpentAsItCame() {
    String authorization = params(PeerContracts.GATE_GRANT).get("authorization");
    String minted = answer(PeerContracts.GATE_GRANT).getString("access_token");
    verify(
        PeerContracts.GATE_GRANT,
        () -> {
          IdpCalls.Answer answer = await(calls.grant(authorization));
          assertEquals(200, answer.status());
          assertEquals(minted, new JsonObject(answer.body()).getString("access_token"));
        });
  }

  @Test
  void aCommissionedTokenIsIntrospectedWithTheServicesOwnClient() {
    String token = params(PeerContracts.GATE_INTROSPECT).get("token");
    JsonObject expected = answer(PeerContracts.GATE_INTROSPECT);
    verify(
        PeerContracts.GATE_INTROSPECT,
        () -> {
          IdpCalls.Answer answer = await(calls.introspectToken(token));
          assertEquals(200, answer.status());
          JsonObject body = new JsonObject(answer.body());
          assertEquals(expected.getString("accessToken"), body.getString("accessToken"));
          assertEquals(expected.getValue("expiresIn"), body.getValue("expiresIn"));
        });
  }

  @Test
  void aDeletedTokenIsRefused() {
    String token = params(PeerContracts.GATE_INTROSPECT_REFUSED).get("token");
    verify(
        PeerContracts.GATE_INTROSPECT_REFUSED,
        () -> assertEquals(404, await(calls.introspectToken(token)).status()));
  }

  @Test
  void aSessionCookieIsIntrospectedWithTheServicesOwnClient() {
    String cookie = params(PeerContracts.GATE_SESSION).get("sessionToken");
    JsonObject expected = answer(PeerContracts.GATE_SESSION);
    verify(
        PeerContracts.GATE_SESSION,
        () -> {
          IdpCalls.Answer answer = await(calls.introspectSession(cookie));
          assertEquals(200, answer.status());
          JsonObject body = new JsonObject(answer.body());
          assertEquals(expected.getString("userId"), body.getString("userId"));
          assertEquals(expected.getString("expiresAt"), body.getString("expiresAt"));
        });
  }

  @Test
  void anUnknownSessionIsRefused() {
    String cookie = params(PeerContracts.GATE_SESSION_REFUSED).get("sessionToken");
    verify(
        PeerContracts.GATE_SESSION_REFUSED,
        () -> assertEquals(404, await(calls.introspectSession(cookie)).status()));
  }

  private interface Body {
    void run() throws Exception;
  }

  private static void verify(GoldenInteraction row, Body body) {
    PactVerificationResult result =
        ConsumerPactRunnerKt.runConsumerTest(
            PeerContracts.pact(PeerContracts.IDP).pact(List.of(row)),
            MockProviderConfig.Companion.httpConfig("127.0.0.1", 0, PactSpecVersion.V4),
            (mockServer, context) -> {
              PactMockRelay.target(RELAY, mockServer.getPort());
              body.run();
              return null;
            });
    assertInstanceOf(PactVerificationResult.Ok.class, result, String.valueOf(result));
  }

  private static <T> T await(io.vertx.core.Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
  }

  private static Map<String, String> params(GoldenInteraction row) {
    return PeerContracts.IDP.params(row.state());
  }

  private static JsonObject answer(GoldenInteraction row) {
    return new JsonObject(PeerContracts.IDP.json(row.state(), row.operationId()).toString());
  }

  private static String[] decode(String basic) {
    return new String(
            Base64.getDecoder().decode(basic.substring("Basic ".length())), StandardCharsets.UTF_8)
        .split(":", 2);
  }

  /**
   * The port the application calls the mock idp on: a {@link PactMockRelay} held for the JVM's
   * life, forwarding to whichever port the running test's mock server bound (qits-3703).
   */
  static int port() {
    return PactMockRelay.port(RELAY);
  }
}
