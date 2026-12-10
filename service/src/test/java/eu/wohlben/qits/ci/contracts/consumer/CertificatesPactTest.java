package eu.wohlben.qits.ci.contracts.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.certificates.client.CertificatesApi;
import eu.wohlben.qits.certificates.client.CertificatesApi.Reply;
import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.Trigger;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * <b>What this service asks qits-certificates-service</b> (qits-3258): API A1, {@code
 * getPublicCertificate}, the public certificate with its key, fetched by qits-certificates-client's
 * holder with this service's own {@code qits:system} bearer, only with {@code tls: wildcard}. It
 * reads the serial, the chain, the key and the two flags of a 200, and only the status of a 304 and
 * a 503. The rows run the library's own {@link CertificatesApi#get}.
 *
 * <p>The pact is {@code pacts/qits-ci-service_qits-certificates-service.json}; {@code
 * -Dgolden.update=true} rewrites it.
 */
class CertificatesPactTest {

  static final String CONSUMER = "qits-ci-service";

  static final GoldenMasters CERTIFICATES =
      GoldenMasters.of("qits-certificates-service", "qits-certificates");

  static final Trigger LOOP = Trigger.schedule("qits-certificates-client (PublicCertificateHolder)");

  static final String[] READ = {"kind", "serial", "certificate", "chain", "key", "temporary", "staging"};

  static final GoldenInteraction HELD =
      GoldenInteraction.of(LOOP, "a public certificate is held", "getPublicCertificate")
          .header("Authorization", "{authorization}")
          .consumes(READ);

  static final GoldenInteraction TEMPORARY =
      GoldenInteraction.of(LOOP, "a temporary public certificate is held", "getPublicCertificate")
          .header("Authorization", "{authorization}")
          .consumes(READ);

  static final GoldenInteraction CURRENT =
      GoldenInteraction.of(LOOP, "a holder of the current public certificate", "getPublicCertificate")
          .header("Authorization", "{authorization}")
          .header("If-None-Match", "\"{serial}\"");

  static final GoldenInteraction NONE =
      GoldenInteraction.of(LOOP, "no public certificate yet", "getPublicCertificate")
          .header("Authorization", "{authorization}");

  static final ConsumerPact PACT =
      ConsumerPact.of(CONSUMER, CERTIFICATES, HELD, TEMPORARY, CURRENT, NONE);

  private static Reply get(String base, GoldenInteraction row, String ifNoneMatch) throws Exception {
    String authorization = CERTIFICATES.params(row.state()).get("authorization");
    String bearer = authorization.substring("Bearer ".length());
    try (HttpClient client = HttpClient.newHttpClient()) {
      return CertificatesApi.get(
          client, URI.create(base + CertificatesApi.PATH), bearer, ifNoneMatch, Duration.ofSeconds(5));
    }
  }

  @Test
  void aHeldCertificateIsReadWithItsKey() {
    PACT.run(
        HELD,
        (url, recorded) -> {
          JsonNode body = CERTIFICATES.json(HELD.state(), HELD.operationId());
          Reply reply = get(url, HELD, null);
          assertEquals(200, reply.status());
          assertEquals(body.path("serial").asText(), reply.answer().serial());
          assertEquals(body.path("key").asText(), reply.answer().key());
          assertEquals(false, reply.answer().temporary());
        });
  }

  @Test
  void aTemporaryCertificateSaysSo() {
    PACT.run(
        TEMPORARY,
        (url, recorded) -> {
          Reply reply = get(url, TEMPORARY, null);
          assertEquals(200, reply.status());
          assertEquals(true, reply.answer().temporary());
        });
  }

  @Test
  void theHeldSerialIsAskedWithIfNoneMatch() {
    PACT.run(
        CURRENT,
        (url, recorded) -> {
          String serial = CERTIFICATES.params(CURRENT.state()).get("serial");
          Reply reply = get(url, CURRENT, "\"" + serial + "\"");
          assertEquals(304, reply.status());
          assertNull(reply.answer());
        });
  }

  @Test
  void noCertificateYetIs503() {
    PACT.run(
        NONE,
        (url, recorded) -> {
          Reply reply = get(url, NONE, null);
          assertEquals(503, reply.status());
          assertNull(reply.answer());
        });
  }

  @Test
  void theCommittedPactIsWhatTheRowsWrite() {
    PACT.compareOrWritePactFile();
    assertNotNull(PACT.file());
  }

  @Test
  void everyInteractionCarriesBothReferences() {
    PACT.assertEveryInteractionCarriesBothReferences();
    assertEquals(4, PACT.recorded().size(), "every row is recorded: " + PACT.unrecorded());
  }
}
