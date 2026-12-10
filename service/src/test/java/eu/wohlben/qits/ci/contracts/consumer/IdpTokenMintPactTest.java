package eu.wohlben.qits.ci.contracts.consumer;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import au.com.dius.pact.consumer.ConsumerPactRunnerKt;
import au.com.dius.pact.consumer.PactVerificationResult;
import au.com.dius.pact.consumer.model.MockProviderConfig;
import au.com.dius.pact.core.model.PactSpecVersion;
import eu.wohlben.qits.ci.githost.IdpGitHostBearer;
import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>The client-credentials token mint, as quarkus-oidc-client makes it</b> (qits-1149): the {@code
 * qits} named client, switched on and pointed at a pact mock server, asked for a token through the
 * one bean that spends it ({@link IdpGitHostBearer}). The row is {@link PeerContracts}' {@code
 * issueToken}; it runs here because the OIDC client only exists inside the application. The client
 * reads its idp from config before the application starts, so it is pointed at a {@link
 * PactMockRelay} held from then on, and the mock server binds a port of its own (qits-3703).
 *
 * <p>What the client sends is Basic auth as {@code test-broad} and {@code
 * grant_type=client_credentials&audience=qits-platform}, which qits-idp records under {@code a
 * service client calling its peers}.
 *
 * <p><b>The relay's port is a system property, not a static field.</b> Quarkus loads the test
 * profile in its own classloader, so a static field initialised there and the one this test instance
 * reads are two fields with two ports: the client dialled one while the mock listened on the other.
 * {@link PactMockRelay} parks its port and target in system properties; both classloaders read them.
 */
@QuarkusTest
@TestProfile(IdpTokenMintPactTest.MockIdp.class)
class IdpTokenMintPactTest {

  static {
    System.setProperty("pact_do_not_track", "true");
  }

  /** The {@link PactMockRelay} the client is pointed at, shared by both classloaders. */
  static final String RELAY = "qits.ci.contract.idp-mock";

  /**
   * The `qits` client on, as `test-broad`, against the mock server — and the scheduler off: with the
   * client on, {@code CommissionReconciler}'s scheduled tick lists the idp's clients and tokens
   * through the same address, and a tick landing inside the mock's window is two requests the mint
   * row does not answer.
   */
  public static class MockIdp implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of(
          "quarkus.scheduler.enabled", "false",
          "quarkus.oidc-client.qits.client-enabled", "true",
          "quarkus.oidc-client.qits.auth-server-url", "http://127.0.0.1:" + port() + "/idp",
          "quarkus.oidc-client.qits.client-id", PeerContracts.IDP_CLIENT_ID,
          "quarkus.oidc-client.qits.credentials.secret", PeerContracts.IDP_CLIENT_SECRET);
    }
  }

  @Inject IdpGitHostBearer bearer;

  @Test
  void theBearerIsMintedFromTheIdp() {
    PeerContracts.Bound mint =
        PeerContracts.ROWS.stream()
            .filter(b -> b.client() == IdpGitHostBearer.class)
            .findFirst()
            .orElseThrow();
    GoldenInteraction row = mint.row();
    ConsumerPact pact = PeerContracts.pactOf(mint);
    PactVerificationResult result =
        ConsumerPactRunnerKt.runConsumerTest(
            pact.pact(List.of(row)),
            MockProviderConfig.httpConfig("127.0.0.1", 0, PactSpecVersion.V4),
            (mockServer, context) -> {
              PactMockRelay.target(RELAY, mockServer.getPort());
              assertTrue(bearer.token().isPresent(), "the idp's access_token is the bearer");
              return null;
            });
    if (!(result instanceof PactVerificationResult.Ok)) {
      fail(row.description() + ": " + result);
    }
  }

  /**
   * The port the application calls the mock idp on: a {@link PactMockRelay} held for the JVM's
   * life, forwarding to whichever port the running test's mock server bound (qits-3703).
   */
  static int port() {
    return PactMockRelay.port(RELAY);
  }
}
