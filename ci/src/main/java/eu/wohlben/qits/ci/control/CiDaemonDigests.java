package eu.wohlben.qits.ci.control;

import java.util.Optional;

/**
 * The SHA-256 of one binary in qits-artifacts' daemons store, at one version (qits-3425): what a CI
 * lease is told its {@code qits-ci-daemon} and its qits CLI must hash to. Both are cached on the
 * target's {@code /caches/ci-daemon} volume, which every lease can write, so a cached file is
 * trusted by the digest the platform names and never by its file name.
 *
 * <p>The port is here and the client is not, {@link CiArtifactPresence}'s rule: {@code ci/} stays
 * free of {@code java.net.http}. The production implementation is {@code
 * service/…/registry/HttpDaemonDigests}.
 *
 * <p><b>It never throws, and an unresolved digest fails nothing.</b> Empty is "the platform could
 * not say", and the lease is still asked for: the store is immutable per version, so a version once
 * answered is answered for good, and a store that did not answer this time is asked again by the
 * next lease.
 */
public interface CiDaemonDigests {

  /**
   * The digest of {@code /artifacts/daemons/<name>/<version>}, as 64 lowercase hex characters, or
   * empty when it could not be resolved — an unknown version, an unconfigured or unreachable store,
   * or an answer that is not exactly {@code sha256:<64 hex>}.
   */
  Optional<String> sha256(String name, String version);
}
