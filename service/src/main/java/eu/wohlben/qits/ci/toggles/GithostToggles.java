package eu.wohlben.qits.ci.toggles;

/**
 * The githost switch-over toggles qits-ci follows (qits-3142, epic qits-3133). Each answers whether
 * one kind of githost traffic goes to the Go githost instead of today's githost. Off, or not known,
 * means today's githost.
 *
 * <p>Temporary: remove with the toggles after the cutover (qits-3168).
 */
public interface GithostToggles {

  /** CI slot clones and fetches. */
  String CI_READS = "githost-go-ci-reads";

  /** qits-ci's own REST reads of githost: pipeline config and the repository listing. */
  String API_READS = "githost-go-api-reads";

  /** Git pushes from CI steps. */
  String WRITES = "githost-go-writes";

  /** Every toggle off: the default when nothing is injected. */
  GithostToggles OFF = slug -> false;

  /** Whether the toggle {@code slug} is on now. Never throws; a failure answers false. */
  boolean on(String slug);
}
