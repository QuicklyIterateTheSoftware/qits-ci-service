package eu.wohlben.qits.ci.events;

import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.id.Ids;
import java.time.Instant;
import java.util.UUID;

/**
 * An artifact is published: this repository's release pipeline went green and this exact package, at
 * this exact version, is in qits-artifacts and can be consumed.
 *
 * <p><b>It means the package exists, and that is the whole point of the class.</b> The event that
 * says "source control has this release" is qits-workspaces' {@code SCMRelease}, published the
 * moment the release push is accepted; between the two sits the repository's own release pipeline,
 * which checks out the tag, builds and publishes. A downstream bump that triggers on this one can
 * {@code npm ci} immediately, which under the previous single-event design was true only by timing.
 *
 * <p><b>One event per declared artifact.</b> A repository that publishes three packages emits three
 * of these, all under the same triggering event as their {@code parentId} — the fan-out is safe
 * because the outbox enqueues one row per event in its own transaction and {@code
 * CausationScope.current()} is a non-consuming read, so N siblings under one parent is an ordinary
 * shape rather than a special case.
 *
 * <p><b>{@code projectId}, {@code repoId} and {@code repoName} name the repository the way the
 * platform does, and they are additive.</b> This class used to argue that no {@code projectId}
 * belonged here because "qits-ci never learns one" — which stopped being true when a run started
 * carrying its repository's public coordinate ({@code ci_run.project_id}/{@code repo_name}, the
 * identity campaign's V5). A consumer that has to deploy what was published needs an address for the
 * repository at all, and making it look one up — against qits-projects, on the event's dispatch
 * thread, for a fact the publisher already holds — is a hop that can fail for a release that cannot.
 * So the coordinate rides along:
 *
 * <ul>
 *   <li>{@code repoId} is the git host's storage id of the repository whose pipeline published. It is
 *       the same string {@code repository} has always carried, under the name the rest of the
 *       platform spells it with — {@code repository} is kept exactly as it is, because every
 *       committed selection and every existing consumer reads it, and a field whose meaning depends
 *       on who is reading it is worth less than two fields that each mean one thing.
 *   <li>{@code projectId} is the owning project by its logical id, the slug (epic qits-2909,
 *       qits-2950; the UUID on events published before it, and on one whose project qits-ci could
 *       not name), and it is the genuinely new fact. <b>Nullable</b>: a run of a repository the candidate listing answered id-addressed
 *       carries none, and {@code CanonicalJson}'s {@code NON_NULL} inclusion then leaves the key out
 *       of the payload entirely rather than writing a null. A consumer that needs it must treat
 *       absence as "ask somebody", never as an id.
 *   <li>{@code repoName} is the repository's public name, and it is the <b>other half of the only
 *       address that works above the projects↔githost seam</b>: content is read
 *       {@code /git/<projectId>/<repoName>/blob/…}, and the id-addressed scheme it falls back to is
 *       guarded — qits-githost's storage-client check refuses it to everyone but qits-projects. So a
 *       deploy consumer reading a released repository's spec with {@code projectId} alone cannot
 *       read it at all. <b>Nullable</b> for exactly {@code projectId}'s reason and spelled the same
 *       way: an id-addressed run has no name, and the key is then absent rather than null.
 * </ul>
 *
 * <p><b>What is deliberately still not here.</b> No {@code branch} — a release is a tag, and the
 * branch it was cut from is the SCM event's business. That is sharper than it used to be rather than
 * softer: the release request's backing branch ({@code release/&lt;id&gt;}) is <em>deleted</em> when
 * the tag is created, so a branch on this event would name a ref that no longer exists by the time
 * anybody read it. No registry host on a docker {@code packageName}: the registry is {@code
 * qits-artifacts:8080} inside a step container and {@code registry.dev.localhost:8080} to qits-ci and
 * qits-cd, so no qualified reference is portable and the name travels unqualified ({@code
 * qits/qits-stt}) for the consumer to qualify.
 *
 * <p><b>{@code packageType} is a plain String and its values are {@code npm}, {@code maven}, {@code
 * docker} and {@code daemon}</b> — the last being a platform daemon binary such as {@code
 * qits-ci-daemon}, which qits-artifacts holds and the platform downloads and runs —
 * spelled where a repository writes them — {@code CiArtifact.Type} in the {@code ci} module — rather
 * than a second time here as an enum. The declared keyword <em>is</em> the wire value, so one
 * vocabulary cannot drift from the other; this module depends on the event bus and on nothing else,
 * which is what keeps it the platform's vocabulary rather than qits-ci's internals.
 *
 * <p><b>{@code occurredAt} is an ordinary record component and stays out of the payload anyway</b> —
 * {@code CanonicalJson} excludes everything {@link QitsEvent} declares, so no {@code @JsonIgnore} is
 * spelled here. It is the run's own terminal timestamp: what happened is the pipeline finishing, not
 * the announcement being made.
 *
 * <p><b>{@code priority} is the release's own priority, carried verbatim and acted on by nobody
 * here.</b> It is declared on a release request's participating branches in qits-projects, folded
 * there into one effective value, and rides {@code SCMRelease} down to qits-ci, which transcribes it
 * onto this event and changes nothing about how it builds or queues — the queue-ordering feature is
 * the next one, and this field is the inert data it will read. So it is a plain String rather than an
 * enum: the vocabulary is qits-projects', a second copy of it here would be a second list to keep in
 * step, and this service compares it to nothing.
 *
 * <p><b>Additive, exactly as {@code projectId} and {@code repoName} were</b> — appended last, with
 * every earlier component keeping its name, its type and its position, and <b>nullable</b>: a release
 * announced by a publisher that predates the field, a replay out of the durable log, and every run
 * whose join closed with no recorded release fact all carry none. {@code CanonicalJson}'s {@code
 * NON_NULL} inclusion then leaves the key out of the payload entirely rather than writing a null, so
 * "the release stated no priority" is spelled by the key not being there and a consumer must never
 * read absence as a value.
 *
 * <p><b>{@code section} and {@code runId} are additive a third time (qits-666)</b>, appended after
 * {@code priority} on the same terms. {@code section} says which part of the repository's {@code
 * release.yml} declared the package: {@value #SECTION_ARTIFACTS} for an {@code artifacts:} entry,
 * {@value #SECTION_CONTRACTS} for a contract package the platform packed from {@code contracts:} — so
 * a consumer can tell the deployable or library a repository ships from the contract tree it
 * publishes beside it without matching on a coordinate's spelling. {@code runId} is the release
 * run's id in qits-ci, so a consumer can ask qits-ci about the run that published the package (its
 * steps, its artifacts' publish decisions) without a search. Both <b>nullable</b>: an announcement
 * owed before the fields existed carries no section, and a hand-built event carries neither — and
 * absent is, as ever, a missing key rather than a null.
 *
 * <p><b>{@code deployHold} and {@code releaseRequestQualifiedId} are additive a fourth time
 * (qits-2268)</b>, appended after {@code runId} on the same terms. A release request in qits-projects
 * may be flagged to hold the deploy; {@code SCMRelease} carries that flag down beside {@code
 * priority}, qits-ci records it on the release fact and transcribes it here verbatim, exactly as it
 * does {@code priority} — nothing in this service compares it to anything or orders a queue by it.
 * qits-deployments is the reader, and it is also where {@code releaseRequestQualifiedId} travels for:
 * a consumer that wants to show a person which release request asked for the hold needs the request's
 * readable id, not only the UUID a run's own {@code releaseRequestId} would have carried had this
 * event grown one.
 *
 * <ul>
 *   <li>{@code deployHold} is a {@link Boolean}, never a primitive, because <b>{@code TRUE} or
 *       absent are the only two shapes on the wire</b> — a release that did not ask for the hold
 *       carries no such key, which is what {@code CanonicalJson}'s {@code NON_NULL} inclusion does
 *       with a {@code null} value. A publisher must never pass {@link Boolean#FALSE}: that is not
 *       null, so {@code NON_NULL} would still write it, and {@code "deployHold":false} would be a
 *       second, confusable spelling of the same fact an absent key already states unambiguously.
 *   <li>{@code releaseRequestQualifiedId} is nullable for the same reasons {@code priority} is: a
 *       release announced by a publisher that predates the field, a replay, and a run whose join
 *       closed with no recorded release fact (the manual door) all carry none.
 * </ul>
 */
public record SoftwareRelease(
    UUID eventId,
    String repository,
    String projectId,
    String repoId,
    String repoName,
    String version,
    String packageType,
    String packageName,
    Instant occurredAt,
    String priority,
    String section,
    String runId,
    Boolean deployHold,
    String releaseRequestQualifiedId)
    implements QitsEvent {

  /** {@code section} for a package an {@code artifacts:} entry of {@code release.yml} declared. */
  public static final String SECTION_ARTIFACTS = "artifacts";

  /** {@code section} for a contract package the platform packed from {@code contracts:}. */
  public static final String SECTION_CONTRACTS = "contracts";

  public SoftwareRelease {
    if (eventId == null) {
      eventId = Ids.newId();
    }
  }

  /** The constructor a publisher uses: the facts, with the identity taken care of. */
  public SoftwareRelease(
      String repository,
      String projectId,
      String repoId,
      String repoName,
      String version,
      String packageType,
      String packageName,
      Instant occurredAt,
      String priority,
      String section,
      String runId,
      Boolean deployHold,
      String releaseRequestQualifiedId) {
    this(
        null,
        repository,
        projectId,
        repoId,
        repoName,
        version,
        packageType,
        packageName,
        occurredAt,
        priority,
        section,
        runId,
        deployHold,
        releaseRequestQualifiedId);
  }

  /**
   * The shape before {@code deployHold} and {@code releaseRequestQualifiedId} — kept, delegating,
   * so that adding two components at the end makes no existing construction site fail to compile.
   */
  public SoftwareRelease(
      String repository,
      String projectId,
      String repoId,
      String repoName,
      String version,
      String packageType,
      String packageName,
      Instant occurredAt,
      String priority,
      String section,
      String runId) {
    this(
        repository,
        projectId,
        repoId,
        repoName,
        version,
        packageType,
        packageName,
        occurredAt,
        priority,
        section,
        runId,
        null,
        null);
  }

  /**
   * The canonical shape before {@code section}, {@code runId}, {@code deployHold} and {@code
   * releaseRequestQualifiedId} — kept, delegating, so that adding components at the end makes no
   * existing construction site fail to compile.
   */
  public SoftwareRelease(
      UUID eventId,
      String repository,
      String projectId,
      String repoId,
      String repoName,
      String version,
      String packageType,
      String packageName,
      Instant occurredAt,
      String priority) {
    this(
        eventId,
        repository,
        projectId,
        repoId,
        repoName,
        version,
        packageType,
        packageName,
        occurredAt,
        priority,
        null,
        null,
        null,
        null);
  }

  /** The publisher's constructor before {@code section} and {@code runId}; both are absent. */
  public SoftwareRelease(
      String repository,
      String projectId,
      String repoId,
      String repoName,
      String version,
      String packageType,
      String packageName,
      Instant occurredAt,
      String priority) {
    this(
        repository,
        projectId,
        repoId,
        repoName,
        version,
        packageType,
        packageName,
        occurredAt,
        priority,
        null,
        null);
  }

  /**
   * The same, for a publisher that states no priority — which is every caller that predates the
   * field, and the honest spelling of a release qits-ci recorded no priority for.
   *
   * <p>Kept beside the one above rather than replaced by it: a component added at the end must not
   * make an existing construction site fail to compile, since that is precisely the property that
   * makes the addition additive at the source as well as on the wire.
   */
  public SoftwareRelease(
      String repository,
      String projectId,
      String repoId,
      String repoName,
      String version,
      String packageType,
      String packageName,
      Instant occurredAt) {
    this(
        repository,
        projectId,
        repoId,
        repoName,
        version,
        packageType,
        packageName,
        occurredAt,
        null);
  }
}
