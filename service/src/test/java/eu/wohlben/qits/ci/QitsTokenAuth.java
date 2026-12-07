package eu.wohlben.qits.ci;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Locale;

/**
 * The {@code Authorization} header a download from qits-artifacts needs inside a CI step.
 *
 * <p>A step reaches the registry through the public edge, which refuses an anonymous read and
 * accepts the run's own token — {@code QITS_TOKEN}, an opaque {@code qits_tok_…} bearer the step
 * container carries — as {@code Authorization: Bearer <token>}. A pin IT's own downloads of a real,
 * pinned binary run inside the step that gates this repository, so they carry the same header a
 * composed step's {@code curl}/{@code wget} would (see {@code targethost.CiDaemonBootstrapTokenTest}
 * for the composed side of the same rule). Where the suite runs outside a step — a workspace — the
 * variable is unset and the store is reached at an address that asks for none.
 *
 * <p>The header goes only to an https host under {@code qits.$QITS_DOMAIN} (qits-3401). On a node
 * with the artifacts mirror on, the step's Maven address is the node mirror's plain-http one, which
 * needs no credential and whose hop nothing encrypts, so a download from there carries none.
 */
public final class QitsTokenAuth {

  private QitsTokenAuth() {}

  /**
   * Adds the header to {@code request} when {@code QITS_TOKEN} is set and {@code target} may carry
   * it, and does nothing otherwise.
   */
  public static void addIfPresent(HttpRequest.Builder request, URI target) {
    String token = System.getenv("QITS_TOKEN");
    if (token != null && !token.isBlank() && mayCarry(target, System.getenv("QITS_DOMAIN"))) {
      request.header("Authorization", "Bearer " + token);
    }
  }

  /** Whether {@code target} is https, with no user part, on a host under {@code qits.<domain>}. */
  static boolean mayCarry(URI target, String domain) {
    if (domain == null || domain.isBlank()) {
      return false;
    }
    if (!"https".equalsIgnoreCase(target.getScheme()) || target.getRawUserInfo() != null) {
      return false;
    }
    String host = target.getHost();
    return host != null
        && host.toLowerCase(Locale.ROOT).endsWith(".qits." + domain.toLowerCase(Locale.ROOT));
  }
}
