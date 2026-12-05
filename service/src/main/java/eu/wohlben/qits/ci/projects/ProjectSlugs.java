package eu.wohlben.qits.ci.projects;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The project an event names, by its logical id (epic qits-2909, qits-2950): the project's SLUG.
 *
 * <p>qits-ci's run rows hold the project as the repository catalogue and the arriving events named
 * it, which is the project's UUID for nearly every run (and the slug for a push the git host took
 * over {@code /git/<slug>/…}). The build and release events translate it here, on the way out; the
 * rows, the API and the clone addresses keep what they hold.
 *
 * <ul>
 *   <li>A value that is not UUID-shaped is already a logical id and goes out unchanged.
 *   <li>A UUID becomes its slug through {@link HttpProjectListing}, read once and kept. A UUID the
 *       kept list does not know, or a list older than {@link #MAX_AGE}, causes one re-read, at most
 *       every {@link #REFRESH_FLOOR}, failed reads included.
 *   <li>A UUID no list can name goes out as the UUID. Every consumer of these events reads either
 *       form (qits-3077…qits-3083, qits-3095, qits-3160), so an event that names its project by id
 *       is still an event every reader understands, where one with no project would lose it.
 * </ul>
 *
 * <p><b>It never throws.</b> The announcers call it on the run worker, and an unreachable
 * qits-projects costs at most one bounded read a minute.
 */
@ApplicationScoped
public class ProjectSlugs {

  private static final Logger LOG = Logger.getLogger(ProjectSlugs.class);

  /** The least time between two list reads. */
  static final Duration REFRESH_FLOOR = Duration.ofMinutes(1);

  /** How long a successful read stands before the next lookup re-reads it (a renamed slug). */
  static final Duration MAX_AGE = Duration.ofMinutes(15);

  private static final Pattern UUID_SHAPED =
      Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

  @Inject HttpProjectListing listing;

  Clock clock = Clock.systemUTC();

  /** Project id (lower case) → slug; null until the first successful read. */
  private volatile Map<String, String> slugs;

  private Instant readAt = Instant.EPOCH;

  private Instant triedAt = Instant.EPOCH;

  /**
   * The project's logical id: {@code projectId} itself when it is null, blank or not a UUID, its
   * slug when the project list names one, and the UUID unchanged when none can be had.
   */
  public String logicalId(String projectId) {
    if (projectId == null || projectId.isBlank() || !UUID_SHAPED.matcher(projectId).matches()) {
      return projectId;
    }
    String key = projectId.toLowerCase(Locale.ROOT);
    Map<String, String> known = slugs;
    if (known != null && known.containsKey(key) && !stale()) {
      return known.get(key);
    }
    known = refresh(known);
    String slug = known == null ? null : known.get(key);
    return slug == null ? projectId : slug;
  }

  /** Forgets the list — for a suite whose list changes between tests. */
  public synchronized void reset() {
    slugs = null;
    readAt = Instant.EPOCH;
    triedAt = Instant.EPOCH;
  }

  private boolean stale() {
    return clock.instant().isAfter(readAt.plus(MAX_AGE));
  }

  private synchronized Map<String, String> refresh(Map<String, String> seen) {
    if (slugs != seen) {
      return slugs;
    }
    Instant now = clock.instant();
    if (now.isBefore(triedAt.plus(REFRESH_FLOOR))) {
      return slugs;
    }
    triedAt = now;
    Map<String, String> fresh = listing.slugsById();
    if (fresh == null) {
      if (listing.configured()) {
        LOG.warnf("No project list from qits-projects — events keep naming unknown projects by id");
      }
      return slugs;
    }
    slugs = fresh;
    readAt = now;
    return slugs;
  }
}
