package eu.wohlben.qits.ci.contracts.consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;

import au.com.dius.pact.consumer.ConsumerPactRunnerKt;
import au.com.dius.pact.consumer.PactVerificationResult;
import au.com.dius.pact.consumer.model.MockProviderConfig;
import au.com.dius.pact.core.model.PactSpecVersion;
import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * <b>The consumer half of qits-ci's pacts against qits-projects, qits-githost, qits-artifacts,
 * qits-idp and qits-system</b> (qits-1149): every row of {@link PeerContracts}, its real client against a pact
 * mock server answering that row's recorded interaction and nothing else, plus each committed pact
 * file and its references. Plain JUnit: every client is a hand-rolled {@code java.net.http} one, and
 * the quarkus-oidc tenant's two framework rows (discovery and JWKS, qits-708) are read here as
 * quarkus-oidc reads them, the discovery {@code issuer} compared by value.
 *
 * <p>A row whose provider state is not recorded fails, naming the state it needs: skipped tests are
 * not accepted on this platform, so record the state in the provider and pin its golden masters
 * before the row lands. The token mint is the one row run elsewhere ({@code IdpTokenMintPactTest}): its client is
 * quarkus-oidc-client's, which only exists inside the application.
 */
class PeerConsumerPactTest {

  static {
    System.setProperty("pact_do_not_track", "true");
  }

  @TestFactory
  Stream<DynamicTest> everyRowIsWhatItsClientAsksAndUnderstands() {
    assertFalse(PeerContracts.ROWS.isEmpty());
    return PeerContracts.ROWS.stream()
        // The token mint has no call here: IdpTokenMintPactTest runs it, inside the application.
        .filter(bound -> bound.call() != null)
        .map(
            bound ->
                DynamicTest.dynamicTest(
                    bound.provider().repository()
                        + " "
                        + bound.row().description()
                        + " ["
                        + bound.row().state()
                        + "]",
                    () -> {
                      ConsumerPact pact = PeerContracts.pactOf(bound);
                      for (GoldenInteraction row : bound.rows()) {
                        if (!bound.provider().recorded(row.state(), row.operationId())) {
                          fail(pact.needs(row));
                        }
                      }
                      if (bound.with().isEmpty()) {
                        pact.run(bound.row(), (url, recorded) -> bound.call().run(url, recorded));
                      } else {
                        runTogether(pact, bound);
                      }
                    }));
  }

  /**
   * A call that is several requests: one mock server answering every row of the bound, and the
   * call handed the first row's recording. pact-jvm fails the run on a request no row answers and
   * on a row no request reached, as {@link ConsumerPact#run} does for one.
   */
  private static void runTogether(ConsumerPact pact, PeerContracts.Bound bound) {
    GoldenMasters.Operation recorded =
        bound.provider().operation(bound.row().state(), bound.row().operationId());
    PactVerificationResult result =
        ConsumerPactRunnerKt.runConsumerTest(
            pact.pact(bound.rows()),
            MockProviderConfig.createDefault(PactSpecVersion.V4),
            (mockServer, context) -> {
              bound.call().run(mockServer.getUrl(), recorded);
              return null;
            });
    if (result instanceof PactVerificationResult.Error error
        && error.getError() instanceof AssertionError assertion) {
      throw assertion;
    }
    if (!(result instanceof PactVerificationResult.Ok)) {
      fail(bound.row().description() + ": " + result);
    }
  }

  @TestFactory
  Stream<DynamicTest> theCommittedPactsAreWhatTheRowsWrite() {
    return PeerContracts.PACTS.stream()
        .map(pact -> DynamicTest.dynamicTest(pact.file(), pact::compareOrWritePactFile));
  }

  @TestFactory
  Stream<DynamicTest> everyInteractionCarriesBothReferences() {
    return PeerContracts.PACTS.stream()
        .filter(pact -> !pact.recorded().isEmpty())
        .map(
            pact ->
                DynamicTest.dynamicTest(
                    pact.file(), pact::assertEveryInteractionCarriesBothReferences));
  }
}
