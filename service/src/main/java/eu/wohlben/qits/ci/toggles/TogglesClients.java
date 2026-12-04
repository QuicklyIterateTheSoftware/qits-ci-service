package eu.wohlben.qits.ci.toggles;

import java.util.Optional;

/**
 * The toggles client wired by hand against one base url, for tests outside this package: the
 * consumer pacts point it at a pact mock server.
 *
 * <p>Temporary: remove with the toggles after the cutover (qits-3168).
 */
public final class TogglesClients {

  private TogglesClients() {}

  /** {@link HttpGithostToggles} against {@code togglesUrl}, presenting {@code bearer}. */
  public static HttpGithostToggles toggles(String togglesUrl, String bearer) {
    HttpGithostToggles toggles = new HttpGithostToggles();
    toggles.togglesUrl = Optional.ofNullable(togglesUrl);
    toggles.bearer = () -> Optional.ofNullable(bearer);
    toggles.buildClient();
    return toggles;
  }
}
