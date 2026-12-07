package eu.wohlben.qits.ci;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import org.junit.jupiter.api.Test;

/** qits-3401: the pin ITs send the run's token only to an https host on the platform. */
class QitsTokenAuthTest {

  @Test
  void onlyAnHttpsHostUnderThePlatformDomainMayCarryTheToken() {
    assertTrue(
        QitsTokenAuth.mayCarry(
            URI.create("https://registry.qits.example.org/artifacts/daemons/x/1"), "example.org"));
    for (String elsewhere :
        new String[] {
          "http://172.18.0.1:47380/artifacts/registry/artifacts/daemons/x/1",
          "http://registry.qits.example.org/artifacts/daemons/x/1",
          "https://registry.qits.example.org.evil.example.com/artifacts/daemons/x/1",
          "https://user@registry.qits.example.org/artifacts/daemons/x/1",
          "https://evil.example.com/registry.qits.example.org/x",
        }) {
      assertFalse(QitsTokenAuth.mayCarry(URI.create(elsewhere), "example.org"), elsewhere);
    }
    assertFalse(
        QitsTokenAuth.mayCarry(URI.create("https://registry.qits.example.org/x"), null),
        "no domain, no token");
  }
}
