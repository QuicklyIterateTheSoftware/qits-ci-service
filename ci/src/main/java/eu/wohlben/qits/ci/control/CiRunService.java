package eu.wohlben.qits.ci.control;

import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.ci.control.CiConfigSource.CommitHeld;
import eu.wohlben.qits.ci.control.CiStepRunner.DaemonPin;
import eu.wohlben.qits.ci.control.CiStepRunner.StepOutcome;
import eu.wohlben.qits.ci.control.CiStepRunner.StepResult;
import eu.wohlben.qits.ci.entity.CiRun;
import eu.wohlben.qits.ci.entity.CiRunPhase;
import eu.wohlben.qits.ci.entity.CiRunPurpose;
import eu.wohlben.qits.ci.entity.CiRunStatus;
import eu.wohlben.qits.ci.entity.CiStep;
import eu.wohlben.qits.ci.entity.CiStepStatus;
import eu.wohlben.qits.ci.entity.CiTriggerType;
import eu.wohlben.qits.ci.entity.ExpectedStepDurations;
import eu.wohlben.qits.ci.entity.StepImages;
import eu.wohlben.qits.ci.error.BadRequestException;
import eu.wohlben.qits.ci.error.ConflictException;
import eu.wohlben.qits.ci.error.NotFoundException;
import eu.wohlben.qits.ci.error.UnavailableException;
import eu.wohlben.qits.ci.persistence.CiRunRepository;
import eu.wohlben.qits.ci.persistence.CiStepRepository;
import eu.wohlben.qits.db.DbRetry;
import eu.wohlben.qits.id.Ids;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.sql.SQLIntegrityConstraintViolationException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.hibernate.exception.ConstraintViolationException;
import org.jboss.logging.Logger;

/**
 * The pipeline orchestrator: a domain event matched a repository's trigger file → run the pipeline
 * that file declared, sequentially → record per-step pass/fail. <b>Every run is executed by a
 * runner</b> (qits-506): the intake writes a {@code QUEUED} row and returns, a connected runner
 * reserves it ({@link #reserveFor}) and its driver thread runs it ({@link #executeReserved}), with
 * each DB transition in its own {@link QuarkusTransaction#requiringNew()} bracket so the slow
 * container work never holds a transaction (driver threads have no request context; the {@code
 * BlobService}/{@code GitHostRoutes} stance). How many runs execute at once is the connected
 * runners' slots, and nothing in this process.
 *
 * <p>The driver parks on sockets rather than on a process — {@link CiStepRunner} sends each
 * step to the run's one lease container over its daemon's connection — but the shape is one
 * blocking call per step, in order.
 *
 * <p><b>There is ONE way in, and that is the whole of the 2026-09-05 change.</b> {@link
 * #onEventTrigger} takes a domain event that matched a {@code .config/qits/ci-event-*.yml}: it names
 * no commit of its own and arrives with its pipeline already parsed at the head of {@code main}
 * ({@code CiEventTriggerService} had to read the file to know there was anything to run).
 *
 * <p>There used to be a second, {@code onPostReceive} — one accepted run per pushed branch ref,
 * reading {@code .config/qits/ci-post-receive.yml} out of the pushed commit on this class's own
 * worker. <b>The platform runs no CI outside release requests</b>, so every repository's
 * {@code ci-post-receive.yml} was deleted; the engine arm outlived them and kept enqueueing a run per
 * push against a file none of them carried — thirteen phantom {@code QUEUED} rows on 2026-09-05,
 * each holding a runner slot to discover that nothing was declared. An ordinary push now triggers
 * nothing at all, and it does so because there is no code left that could: no listener, no accept, no
 * worker half, no parser. {@code SCMPublishCommit} still reaches the generic trigger engine like
 * every other event, so a repository that <em>declares</em> {@code event: SCMPublishCommit} is served
 * by the ordinary grammar — which is a capability rather than a special case, and is why the engine
 * arm stays.
 *
 * <p><b>Steps are persisted at their end.</b> A {@link CiStep} row is inserted once, already
 * terminal; while a step runs it has no row at all and the live output is the runner's in-memory
 * relay, exposed on the run read surface as {@code live}. The never-run remainder is written {@code
 * SKIPPED} when the run closes. So the database never holds a half-written step and there is no
 * insert-then-update anywhere in a run.
 *
 * <h2>Patience: the READ surface holds through a short outage, and so do two request-path writes</h2>
 *
 * <p>The pool opens its connections through {@code PatientPgDriver}, so a request that has executed
 * nothing waits for postgres to come back rather than failing. What that cannot help is a connection
 * severed <b>mid-flight</b>, after the statements ran. The seven caller-facing reads at the bottom of
 * this class ({@link #activeRuns}, {@link #finishedRuns}, {@link #repositorySummaries}, {@link
 * #runsFor}, {@link #requireRun}, {@link #stepsFor}, {@link #repositoryIds}) are wrapped in {@link
 * DbRetry#call}, which sits <b>outside</b> {@code requiringNew}, never inside: inside one it would
 * re-run statements in a transaction the severed connection already doomed.
 *
 * <p><b>A write needs the other method, and it is not the same trade.</b> {@link DbRetry#inNewTx}
 * owns the transaction boundary, so it can retry the attempts that certainly did not commit — a
 * connection-class failure thrown out of the <em>body</em> — and rethrows everything the transaction
 * manager reports, because a lost commit acknowledgement is undecidable. Each wrapped body ends with
 * {@code runs.flush()} on purpose: an ORM flushes at commit by default, which would put the write on
 * the undecidable side of that line.
 *
 * <p><b>Two writes are wrapped, and they are the two on a request-shaped thread</b> — {@link
 * #acceptEventRun} and both transactions of {@link #cancel}. Their bodies are database-only: no
 * container is launched, no event published, no HTTP call made inside one, because the retry re-runs
 * the whole body. {@code acceptEventRun}'s check-then-insert-then-supersede is wrapped <b>whole</b>,
 * which is the only legal shape for it — splitting the bracket would cost the dedupe its race — and
 * that is sound because every statement in it is derived from the current database state and from the
 * arriving request, so a rolled-back attempt leaves the next one deciding the same way.
 *
 * <p><b>What is deliberately NOT wrapped.</b> No driver-thread transition (the claim in {@link
 * #reserveFor},
 * {@link #finishRun}, {@code failIncompleteSteps}, {@link #discardRun}, the step inserts) is wrapped:
 * those have their own recovery in {@code sweepInterrupted} at boot, which is a stronger answer than
 * a fifteen-second wait on the lease's driver. The rule they follow was written for a third case that no
 * longer exists — {@code acceptPostReceive} ran inside the push listener's claiming transaction,
 * where a retry outliving that claim's connection would have committed a {@code QUEUED} row behind an
 * event the funnel then re-offered — and it is worth keeping in front of you the next time an accept
 * is called from inside somebody else's transaction.
 *
 * <p>The validation each listing does — a non-positive {@code limit} — happens <em>before</em> the
 * wrap, so a caller bug is still one immediate 400 rather than something retried for fifteen
 * seconds. {@link NotFoundException} is thrown inside the wrap and is not retried either, because
 * {@code DbRetry} waits on connection failures only; every other throwable propagates at once.
 *
 * <h2>The run row is born at accept, not at start</h2>
 *
 * <p><b>{@link #onEventTrigger} inserts a {@link CiRunStatus#QUEUED} row before it returns</b>, and
 * a runner's reservation flips it to {@code RUNNING}. Before that, a queued run was a closure
 * on this class's executor and nothing else — invisible to every read surface, and gone with the
 * process. That was the lossy intake: a redeploy landing between acceptance and the build lost the
 * build with no row anywhere to say so.
 *
 * <p>So the recording rule is <b>revised, deliberately</b>. It used to read "a run is only ever
 * recorded when it says something true about a commit", which was a statement about when the INSERT
 * happens. It now reads: <b>a run row exists from the moment the work is accepted, and it is removed
 * again if it turns out to describe nothing that happened.</b> What a <em>finished</em> worker
 * leaves behind is unchanged, outcome for outcome — the difference is a transient {@code QUEUED} row
 * in between, visible to {@code GET /ci/api/runs/active} and, briefly, to a repository's listing.
 *
 * <p>Recording semantics, per outcome, with what became of the accept-time row:
 *
 * <ul>
 *   <li>the repository no longer holds the commit ⇒ <b>discarded</b>, discovered in a step
 *       container's own checkout and confirmed with {@link CiConfigSource#commitHeld} — the commit
 *       the run was accepted for no longer exists, so a red run would blame a commit whose build was
 *       never broken;
 *   <li>a pipeline with no steps ⇒ a trivially green run;
 *   <li>cancelled while still {@code QUEUED} ⇒ {@code CANCELLED}, with no steps — cancellation is a
 *       user decision rather than a failed pipeline verdict.
 * </ul>
 *
 * <p>Two outcomes left this list with the push path and are worth knowing were once here, because
 * both are still reachable states on a historical row: {@code CONFIG_ERROR} (the config was read on
 * this worker, so a broken one was a run) and the discard for a repository that declared no pipeline
 * at all. A trigger file is read and parsed by {@code CiEventTriggerService} <em>before</em> a row
 * exists now, so a broken or absent one is a WARN and no run rather than a row to settle.
 *
 * <h2>What a restart costs now</h2>
 *
 * <p>{@link #sweepInterrupted} <b>inherits</b> a {@code RUNNING} event pipeline that holds a lease
 * (qits-1192): the run's one container lives on its execution target, which keeps it through the
 * restart, so the run stays {@code RUNNING} and continues where it was once its daemon dials back —
 * its in-flight step taken back, never started again. Only a run whose daemon does not come back is
 * settled: a publishing one fails, any other is restarted from the snapshot on its row, which is
 * why event pipelines that publish nothing must be idempotent. Anything else left {@code RUNNING}
 * is failed instead — which after the push retirement means a leftover {@code POST_RECEIVE} row from
 * a predecessor deployment. Every {@code QUEUED} row a successor can run is asked a lease for again;
 * one it cannot is settled {@code CANCELLED} rather than left to sit in {@code /ci/api/runs/active}
 * forever.
 *
 * <p>An event-triggered row also stores its event envelope and exact trigger-file content. The
 * driver reparses that immutable snapshot, so a queued event run is recoverable without consulting
 * a branch that may have moved and without relying on an at-most-once event redelivery.
 *
 * <h2>The queue is the table, and every run is one lease</h2>
 *
 * <p><b>There is no in-memory queue, and no claim loop in this process.</b> A run is one CI lease on
 * an execution target (epic qits-1481): an accept, a retry and a boot sweep hand the queued run to
 * the step seam ({@link CiStepRunner#queued}), which asks qits-system for its lease with a priority
 * from {@link CiRunOrdering#leasePriority}; qits-system orders the leases of every owner and grants
 * them as targets free a slot. When the lease is granted, the seam claims the row with {@link
 * #claimLeased} — one conditional UPDATE from {@code QUEUED} to {@code RUNNING} that writes the
 * target's id — and runs it on a driver thread of its own through {@link #executeReserved}.
 *
 * <p>The suggested order this class still derives ({@link CiRunOrdering}) is the queue's
 * <em>explanation</em> on {@code /ci/api/runs/queue}; the claim order is qits-system's.
 *
 * <p>What is deliberately NOT here: no cross-state blocking (a run may start while the run it
 * depends on is {@code RUNNING} — see {@link CiRunOrdering}), and no lock. The ordering is a
 * suggestion; the claim is the decision, and two runners racing for one row is settled by the
 * database.
 *
 * <p><b>One poison row costs one row.</b> A {@code QUEUED} row this engine cannot run — not an
 * event run, or one whose snapshot will not reconstruct — is settled {@code CANCELLED} ({@link
 * #TRIGGER_RETIRED}/{@link #TRIGGER_UNREADABLE}) by the reservation that walks past it, after that
 * reservation's own transaction, so it neither holds up the rows behind it nor survives into the
 * next boot's sweep.
 */
@ApplicationScoped
public class CiRunService {

  private static final Logger LOG = Logger.getLogger(CiRunService.class);

  /**
   * The boot sweep's rung. Observers that must read the run table as the sweep left it — {@code
   * CommissionReconciler} — carry a higher {@code @Priority}; the owed-event sweep in {@code
   * CiEventTriggerService} shares this one.
   */
  public static final int BOOT_SWEEP_PRIORITY = 2100;

  /**
   * Prefixed onto an output tail whose head was dropped. Public because the runner applies the
   * budget incrementally, as output arrives, and must be able to say so with the same words — one
   * marker, one spelling.
   */
  public static final String TRUNCATION_MARKER = "[... output truncated ...]\n";

  /**
   * The branch a repository summary reports separately from its newest run. The platform's one
   * tracked branch — the same convention {@code CiEventTriggerService.TRIGGER_BRANCH} names, and
   * spelled here rather than imported from it because these are two independent facts that happen to
   * agree: one is where an event trigger reads, the other is what "is this repository green" means.
   */
  public static final String MAIN_BRANCH = "main";

  @Inject CiConfigSource configSource;
  @Inject CiEventTriggerParser triggerParser;

  /**
   * The step seam every run goes through — see {@link CiStepRunner} and {@link #stepRunnerFor}. The
   * {@code ci} module ships no implementation; the service's lease seam is what satisfies it, and a
   * suite supplies a fake.
   */
  @Inject Instance<CiStepRunner> stepRunners;

  /**
   * What fixes a step's floating {@code :latest} to the bytes it names — see {@link
   * CiStepImagePins}, and {@link #pinStepImages} for the once-per-run discipline this class owes it.
   */
  @Inject CiStepImagePins imagePins;

  @Inject CiRunRepository runs;
  @Inject CiStepRepository steps;

  /**
   * A run's release reports (qits-983). Deleted wherever the run's steps are, so a restarted run's
   * reports never outlive the steps that submitted them.
   */
  @Inject CiReportStore reports;

  /** The green-run event port (see {@link RunAnnouncer}); zero implementations is fine. */
  @Inject Instance<RunAnnouncer> runAnnouncers;

  /**
   * The gate a published artifact goes through — see {@link ReleaseJoin}. This class decides that a
   * release pipeline finished and what it published; that one decides whether the platform is
   * allowed to hear about it.
   */
  @Inject ReleaseJoin releaseJoin;

  /**
   * The engine, for the one thing a retry asks of it: re-composing a release run's platform prelude
   * and postlude — see {@link #retry}. The dependency is circular (the engine accepts runs through
   * this class) and that is sound rather than tolerated: both beans are normal-scoped, so each holds
   * the other's client proxy and neither is constructed inside the other. The alternative was a
   * second bean re-injecting {@code qits.ci.platform-pipelines-repository}, which the release-slot
   * feature refused once already — a second injection point is a second thing to arm in a test and a
   * second thing to keep in step.
   */
  @Inject CiEventTriggerService triggerService;

  /** The publish run a release request never got, asked for again by its PUBLISH rerun (qits-3217). */
  @Inject CiPublishReplay publishReplay;

  /** The repository catalogue, read on retry/rerun to refuse archived repositories (qits-3743). */
  @Inject CiCandidateRepos candidateRepos;

  /**
   * The field a release pipeline's version comes out of. It is the triggering event's payload, read
   * by name — {@code SCMRelease} carries it, and a trigger file declaring artifacts against an event
   * that does not, and that is not the tag event either, was written for something this cannot feed.
   */
  private static final String VERSION_FIELD = "version";

  /**
   * The git host's tag event, by the name it rides the bus under, and the payload field holding the
   * tag it announces. Together they are what makes {@link #supersedeByVersion} possible: an event
   * name this engine can recognise, and one field in its payload that orders.
   *
   * <p><b>Spelled as strings on purpose.</b> {@code qits-githost-events} is the {@code service}
   * module's dependency — the listener that binds {@code SCMPublishCommit} is what pays for it —
   * and this module deliberately has no compile-time knowledge of another context at all. What
   * keeps the strings honest is {@code bus/ScmPublishTagContractTest}, over in the module where the
   * record IS on the classpath: it resolves both against {@code SCMPublishTag} itself, so a rename
   * there is a red suite here rather than a supersede that quietly stops firing.
   */
  public static final String TAG_EVENT_NAME = "SCMPublishTag";

  public static final String TAG_NAME_FIELD = "tagName";

  /**
   * qits-projects' release-request event, by the name it rides the bus under, and the payload field
   * naming the request it is about.
   *
   * <p>A release request's backing branch is an octopus merge of N sources that qits-projects
   * rewrites on every change, and it publishes this event per successful re-fold. A repository's QA
   * pipeline selects it and checks out the fold — {@code checkout: { branch: backingBranch, sha:
   * mergedSha }} — and the verdict returns on the ordinary build events keyed on {@code (repoId,
   * commitSha)}. What that key cannot carry is <em>which request</em>, so the id is read here and
   * lands on {@link CiRun#releaseRequestId}: the sha is a fold nobody pushed and the next re-fold
   * replaces it, which makes the request id the only stable handle a cancellation or a retry can
   * address the work by.
   *
   * <p><b>Spelled as strings, exactly like {@link #TAG_EVENT_NAME}, and for a sharper version of the
   * same reason.</b> {@code ci} has no compile-time knowledge of another context — and here there is
   * no jar to have one of: <b>qits-projects publishes no vocabulary jar</b>, deliberately, the way
   * qits-workspaces does not (see {@code bus/ScmReleaseContractTest}). What keeps the two strings
   * honest is {@code bus/ReleaseRequestChangedContractTest}, which holds a transcription of the
   * published record and drives it through the real canonical serializer.
   *
   * <p><b>The engine gains no other knowledge of this event.</b> Matching, selection and checkout
   * are the generic grammar; these two constants buy exactly one provenance column.
   */
  public static final String RELEASE_REQUEST_EVENT_NAME = "ReleaseRequestChanged";

  public static final String RELEASE_REQUEST_ID_FIELD = "releaseRequestId";

  /**
   * The payload field naming the release request's logical id, {@code <repository>-rr-<n>}
   * (qits-1158), on the same two events as {@link #RELEASE_REQUEST_ID_FIELD} and read under the same
   * gate. It lands on {@link CiRun#releaseRequestQualifiedId}, for people to read; the UUID stays the
   * key. Absent on every event published before qits-projects shipped it.
   */
  public static final String RELEASE_REQUEST_QUALIFIED_ID_FIELD = "releaseRequestQualifiedId";

  /**
   * The payload field naming what a piece of release work is worth, on <b>both</b> events that carry
   * one: {@code ReleaseRequestChanged} (the request's effective priority, folded in qits-projects
   * from its participating branches) and {@code SCMRelease} (the same value, carried down to the
   * release itself).
   *
   * <p>One spelling for two events because it is one field: qits-projects publishes both and names
   * it the same on each. The read is <b>gated on those two names</b>, exactly as {@link
   * #RELEASE_REQUEST_ID_FIELD}'s is gated on one — a {@code priority} elsewhere on the bus is some
   * other context's word about something else, and a column that reads any field of any payload
   * eventually records something nobody meant.
   *
   * <p>Spelled as a string, and guarded by {@code bus/ReleaseRequestChangedContractTest} and {@code
   * bus/ScmReleaseContractTest} over in the module where those records can be transcribed at all.
   */
  public static final String PRIORITY_FIELD = "priority";

  /**
   * The payload field naming what depends on a release request's repository, on {@code
   * ReleaseRequestChanged} alone.
   *
   * <p>qits-projects asks qits-maintenance for the downstream closure of the repository being folded
   * and carries the answer here, nearest first. qits-ci stores it verbatim on {@link
   * CiRun#downstreamRepos} and {@link CiRunOrdering} sequences the queue by it: a queued run whose
   * repository is named in another queued run's list waits for that one.
   *
   * <p><b>Absent is the ordinary value and never an error.</b> The field is additive, a qits-projects
   * that cannot reach qits-maintenance publishes none, and {@code CanonicalJson}'s NON_NULL
   * inclusion makes "stated none" and "predates the field" the same absent key. An absent list is
   * read as unknown, which constrains nothing — so this whole feature degrades to the ordering this
   * service had before it, which is {@code (createdAt, id)}.
   */
  public static final String RELEASE_REQUEST_DOWNSTREAM_FIELD = "downstreamTechnicalComponents";

  /**
   * The payload field on {@code ReleaseRequestChanged} that says whether the request's pre-run is
   * done (qits-1133): {@code PENDING} or {@code DONE}. {@link #PRE_RUN_PENDING} starts no QA run
   * ({@code CiEventTriggerService.preRunPending}); absent means DONE. Guarded by {@code
   * bus/ReleaseRequestChangedContractTest}.
   */
  public static final String PRE_RUN_FIELD = CiReleaseComposer.RELEASE_REQUEST_PRE_RUN_PATH;

  /** The {@link #PRE_RUN_FIELD} value that holds the QA run back. */
  public static final String PRE_RUN_PENDING = CiReleaseComposer.PRE_RUN_PENDING;

  /** What {@code ci_run.release_request_id} can hold; a longer value is recorded as none. */
  static final int MAX_RELEASE_REQUEST_ID_LENGTH = 255;

  /**
   * What {@code ci_run.priority} can hold; a longer value is recorded as none, with a WARN.
   *
   * <p>Deliberately <b>the same number as {@link ReleaseJoin#MAX_PRIORITY_LENGTH}</b> and derived
   * from it rather than repeated: the two columns hold the same vocabulary's words about the same
   * piece of work, and a value one row could hold while the other could not would make one release
   * read two ways depending on which row was asked.
   */
  static final int MAX_PRIORITY_LENGTH = ReleaseJoin.MAX_PRIORITY_LENGTH;

  /**
   * How many recent successful runs of a step the expected-duration prediction is taken over.
   *
   * <p>Small on purpose. What the prediction is for is a progress bar drawn while a run executes, so
   * what it should reflect is how the pipeline behaves <em>now</em> — twenty-five runs is a few days
   * of a busy repository and a couple of weeks of a quiet one, which is recent enough that a
   * pipeline that got faster stops being predicted by the version that was slow, and long enough
   * that one unlucky run does not move the answer on its own.
   */
  static final int DURATION_SAMPLE_SIZE = 25;

  /**
   * Which percentile of that window a step's expected duration is.
   *
   * <p><b>p95 rather than a median, and the asymmetry is the point.</b> A bar that finishes early is
   * a bar that was right about the work and pessimistic about the machine; a bar that fills up and
   * then sits at 100% while the step keeps running is a bar nobody trusts again. So the prediction
   * is deliberately the slow end of what this step has really been doing.
   */
  static final double DURATION_PERCENTILE = 0.95;

  public static final String USER_CANCELLED = "USER_CANCELLED";
  public static final String DEDUPED = "DEDUPED";

  /**
   * What a run cancelled through {@code POST /ci/api/runs/cancellations} records: the release
   * request it served was withdrawn, closed or re-scoped, so nobody is waiting for the answer any
   * more. Distinct from {@link #USER_CANCELLED} because the two are read differently by whoever
   * looks at the row later — one person stopped one build, versus a whole piece of work went away.
   */
  public static final String RELEASE_REQUEST_CANCELLED = "RELEASE_REQUEST_CANCELLED";

  /**
   * What a release request's gating build records when a newer gating build of the same repository,
   * for a <em>different</em> request, is accepted: one repository builds one release request at a
   * time, and the newest one wins (qits-552). {@code supersededByRunId} names the run that took its
   * place. Distinct from {@link #DEDUPED}, which is the same request's own newer fold, and from
   * {@link #RELEASE_REQUEST_CANCELLED}, because the request this run served did not go away — it was
   * outranked, and a re-fold or a retry asks for its build again.
   */
  public static final String SUPERSEDED_BY_RELEASE_REQUEST = "SUPERSEDED_BY_RELEASE_REQUEST";

  /**
   * What a run cancelled through {@code POST /ci/api/runs/cancellations} records when the caller
   * names it explicitly: a pre-run gate is holding the release request the run would serve, so the
   * run is stopped while that gate decides rather than because anyone judged the commit. Distinct
   * from {@link #RELEASE_REQUEST_CANCELLED} for the same reason that reason is distinct from {@link
   * #USER_CANCELLED} — this is not a verdict, and not the request going away either, only a gate
   * still deciding.
   */
  public static final String HELD_BY_PRE_RUN_GATE = "HELD_BY_PRE_RUN_GATE";

  /**
   * What a row this engine cannot execute records when a boot sweep hands it back: a {@code
   * POST_RECEIVE} run left {@code QUEUED} by a deployment that predates the 2026-09-05 retirement of
   * per-push CI. Its own reason rather than {@link #USER_CANCELLED}, because nobody cancelled it —
   * the engine that would have run it is gone, and a person reading the row a year from now should
   * find that out from the row rather than from a changelog.
   */
  public static final String TRIGGER_RETIRED = "TRIGGER_RETIRED";

  /**
   * What a {@code QUEUED} row whose own snapshot will not reconstruct records: the trigger file
   * stored on the row no longer parses, so there is no pipeline to run and never will be.
   *
   * <p><b>Its own reason beside {@link #TRIGGER_RETIRED}, and for that constant's reason.</b>
   * Nobody cancelled such a run either — what happened to it is that the engine cannot read the
   * work it accepted, which a person reading the row a year from now should find out from the row
   * rather than from a log line that has long since rotated.
   *
   * <p>It is unreachable through the engine, since the snapshot parsed once at accept, and it is
   * settled anyway rather than left queued: <b>the alternative is what wedged a live queue.</b>
   * A row nobody can run and nobody settles is a row every worker walks up to and stops at, on
   * every pass, ahead of everything the ordering put behind it — and the boot sweep hands it
   * straight back, so a restart does not clear it either. Settled, it is out of {@code
   * listQueuedOldestFirst} and out of the sweep's way by construction.
   */
  public static final String TRIGGER_UNREADABLE = "TRIGGER_UNREADABLE";

  public static final int MAX_CANCELLATION_REASON_LENGTH = 255;

  /**
   * What a manually retried run records as its {@code trigger_event_id}, prefixed onto its own run
   * id.
   *
   * <p><b>This is the dedupe bypass, and the prefix is what keeps it honest.</b> A retry is the same
   * work as the run it re-fires — same repository, same trigger file — so every column of {@code
   * unique (trigger_event_id, repo_id, config_path)} would be identical and the insert would be
   * refused as the replay that constraint exists to refuse. Minting a fresh identity out of the new
   * run's own id makes the row unique by construction with the constraint left exactly as it is; the
   * prefix makes it unmistakably local, so nothing ever looks this value up in the event log. The
   * causation edge is not lost with it — {@link CiRun#causationId} is copied from the run being
   * retried, and {@link #causingEventId} is what reads it back for the announcers.
   */
  public static final String RETRY_TRIGGER_PREFIX = "retry:";

  @ConfigProperty(name = "qits.ci.output-max-chars")
  int outputMaxChars;

  /**
   * How many automatic retries in a row one original run may have — see {@link #autoRetry}. A code
   * constant rather than a config key: it is a property of what "an infra failure" means here, not
   * a deployment fact, and nothing on the estate would ever set it.
   */
  public static final int AUTO_RETRY_MAX = 2;

  /**
   * The start of a step's output when a database that stayed gone kept the step from being sent
   * (qits-2163) — the step is then {@code NEVER_STARTED}, and this is how its words say why.
   */
  static final String STEP_NOT_STARTED_DATABASE =
      "[the step was not started: the database did not answer: ";

  /**
   * {@link #AUTO_RETRY_MAX}, except where a suite has turned it off through {@link
   * #autoRetryMax(int)} — a test staging an infra failure to assert something else must not grow a
   * second, QUEUED run it never asked for.
   */
  private volatile int autoRetryMax = AUTO_RETRY_MAX;

  /** The deadline a step gets when its declaration does not name one. */
  @ConfigProperty(name = "qits.ci.step-timeout-seconds")
  int stepTimeoutSeconds;

  /**
   * How long a <b>read</b> holds while the datasource is gone — see "Patience" in this class's
   * javadoc. The shipped 15s covers a postgres cutover; the suite shortens it, because a test
   * proving the give-up must not pay for it.
   */
  @ConfigProperty(name = "qits.ci.db-retry-deadline", defaultValue = "15S")
  Duration dbRetryDeadline;

  /**
   * The waits between digest lookups of one step image that did not answer (qits-1183). One
   * registry blip used to refuse the run on the first try, and a caller with no ledger behind it —
   * qits-maintenance's trigger — then ended its automation FAILED. Each entry is one more try after
   * that wait, so the shipped {@code 2S,5S} is three tries over about seven seconds plus the
   * lookups' own timeouts: short enough to stay well inside a caller's request timeout.
   */
  @ConfigProperty(name = "qits.ci.step-image-pin-retry-delays", defaultValue = "2S,5S")
  List<Duration> pinRetryDelays;

  /**
   * How long a failed run waits for an automatic retry that could not be accepted for a transient
   * reason before it settles {@code FAILED} and announces {@code BuildFailed} (qits-2163). Two hours
   * covers the outage that measured it — an edge dark for 86 minutes — and stays short of what a
   * release request should sit on a verdict nobody can make.
   */
  @ConfigProperty(name = "qits.ci.auto-retry.defer-deadline", defaultValue = "2H")
  Duration autoRetryDeferDeadline;

  /**
   * How long one sweep holds a deferred retry while it re-asks it (qits-2163). Longer than one
   * re-fire can take (the digest retries, the git host's reads, the accept's database patience), so
   * a live pass is never overtaken; a pass that died holding it is taken over once it passes.
   */
  @ConfigProperty(name = "qits.ci.auto-retry.defer-lease", defaultValue = "2M")
  Duration autoRetryDeferLease;

  /**
   * How long a transient database failure may hold the write of a step's row before the step is
   * given up (qits-2163). A postgres recreate is a minute; the step's own result is worth that wait,
   * since recording it red is a verdict about a build that may well have passed.
   */
  @ConfigProperty(name = "qits.ci.step-record-retry-deadline", defaultValue = "5M")
  Duration stepRecordRetryDeadline;

  /**
   * The runs whose step-record patience is spent (qits-2163) — see {@link #recordPatiently}. In
   * memory: it is about writes this process is making for a run it is driving, and a run's close
   * forgets it.
   */
  private final Set<String> recordsGaveUp = ConcurrentHashMap.newKeySet();

  /** The suites' handle on {@code qits.ci.step-record-retry-deadline}. */
  void stepRecordRetryDeadline(Duration deadline) {
    this.stepRecordRetryDeadline = deadline;
  }

  Duration stepRecordRetryDeadline() {
    return stepRecordRetryDeadline;
  }

  /** The suites' hook into a step-record write — see {@link #failStepWrites}. Null ships. */
  private final java.util.concurrent.atomic.AtomicReference<StepWriteFault> stepWriteFault =
      new java.util.concurrent.atomic.AtomicReference<>();

  /**
   * Runs a user asked to stop. In memory and deliberately so: a cancellation is only meaningful
   * while the run it addresses is executing in <em>this</em> process, and a restart fails every
   * in-flight run anyway.
   */
  private final Set<String> cancelled = ConcurrentHashMap.newKeySet();

  /**
   * Raised once this process is on its way out, and read by everything that would otherwise take
   * new work: {@link #announceQueued} and {@link #reserveFor}.
   *
   * <p><b>A dying process must hand out nothing.</b> On 2026-08-23 a start-first successor booted,
   * ran its sweep, and only then did the predecessor claim a {@code QUEUED} row and die holding it
   * {@code RUNNING} — a row past every sweep, owned by nothing anywhere, which had to be flipped by
   * hand. Leaving the row {@code QUEUED} instead costs nothing: the successor's boot sweep announces
   * it again, and a runner reserves it from there.
   *
   * <p>{@link #onStop} observes {@code ShutdownEvent}, which Quarkus fires before it destroys beans,
   * so the flag is up before anything is torn down. A reservation already past the read commits and
   * runs as normal in-flight work; that window is one transaction wide.
   */
  private volatile boolean draining;

  /**
   * Raised by {@link #shutdown}, once and never cleared: bean destruction has begun, so nothing may
   * be reserved against a datasource Quarkus is closing. Distinct from {@link #draining}, which is a
   * policy a test raises and lowers; this one is the end of the process, and the one fact the
   * readiness check reads from here ({@link #stopping()}).
   */
  private volatile boolean stopping;

  /**
   * Stops this process handing out new work, and runs <b>before</b> {@link #shutdown} — see {@link
   * #draining} for why the pair has to be in that order.
   */
  void onStop(@Observes ShutdownEvent event) {
    draining(true);
  }

  /**
   * A method rather than a bare field, and that is load-bearing: this bean is normal-scoped, so a
   * test holds a client proxy and a field write would land on the proxy. It is also how a suite puts
   * the flag back down — a real process never does.
   */
  void draining(boolean draining) {
    this.draining = draining;
  }

  /** Whether this process is on its way out — bean destruction has begun. */
  public boolean stopping() {
    return stopping;
  }

  /**
   * Marks the end. There is no pool left to stop: a run in flight is a runner driver's, and the
   * runner socket's own shutdown is what ends it; a successor's boot sweep restarts it.
   */
  @PreDestroy
  void shutdown() {
    stopping = true;
  }

  /**
   * Reconciles what a previous process left behind, and the two halves pull in opposite directions
   * on purpose.
   *
   * <p>An event run left {@code RUNNING} in a lease is <b>inherited</b> (qits-1192): it stays {@code
   * RUNNING}, and its daemon, whose container the target keeps through the restart, is waited for.
   * When it dials back, the run continues where it was — the in-flight step taken back and its result
   * collected, never started a second time. When it does not, the run is settled by {@link
   * #settleUninherited}: a publishing run fails, anything else is re-queued and starts again from its
   * durable snapshot. An event run with no lease — one a retired CI runner held when the cutover
   * deployed (epic qits-1481) — is settled the same way at once. Anything else left {@code RUNNING}
   * cannot make progress and is failed once here: after the push retirement that is a {@code
   * POST_RECEIVE} row a predecessor deployment left.
   *
   * <p>A run left {@code QUEUED} never started. Its row is the whole of it, so it is <b>handed to the
   * step seam again</b> ({@link CiStepRunner#queued}) rather than failed, which asks for a fresh lease
   * — the lease a previous process asked for is ended first, since nothing here holds its launch any
   * more. One this engine cannot run is settled {@code CANCELLED} on the way ({@link #leaseCandidate}).
   */
  void onStart(@Observes @Priority(BOOT_SWEEP_PRIORITY) StartupEvent event) {
    if (LaunchMode.current() == LaunchMode.TEST) {
      return;
    }
    sweepInterrupted();
  }

  /**
   * What one sweep found: the queued rows to hand to the seam again, the runs it failed and the runs
   * it moved back to {@code QUEUED} (announced after the commit), the runs to inherit, and the runs
   * whose rows do not add up (settled at once).
   */
  private record Sweep(
      List<String> queued,
      List<FailedOrphan> failed,
      List<CiRun> restarted,
      List<CiStepRunner.InheritedRun> inherited,
      Map<String, String> unsound) {}

  /** One orphaned run the sweep marked FAILED, with the instant the row was stamped with. */
  private record FailedOrphan(CiRun run, Instant finishedAt) {}

  /**
   * The sweep itself — package-private because {@link #onStart} skips test mode, so this is what a
   * suite drives to make a claim about a restart. Everything that leaves this process — an
   * announcement, a lease asked for — happens after the transaction commits.
   */
  void sweepInterrupted() {
    Sweep sweep;
    try {
      sweep = QuarkusTransaction.requiringNew().call(this::reconcile);
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not sweep interrupted CI runs at startup");
      return;
    }
    if (!sweep.failed().isEmpty()) {
      LOG.infof(
          "Marked %d CI run(s) left RUNNING by a previous shutdown as FAILED",
          sweep.failed().size());
      for (FailedOrphan orphan : sweep.failed()) {
        announceStatus(
            orphan.run(), CiRunStatus.FAILED, CiRunStatus.RUNNING, orphan.finishedAt());
        announceFailedRun(orphan.run(), orphan.finishedAt(), CiRunStatus.FAILED);
      }
    }
    if (!sweep.restarted().isEmpty()) {
      LOG.infof(
          "Restarting %d event-triggered CI run(s) interrupted by the previous shutdown",
          sweep.restarted().size());
      for (CiRun restarted : sweep.restarted()) {
        announceStatus(restarted, CiRunStatus.QUEUED, CiRunStatus.RUNNING, restarted.createdAt);
      }
    }
    if (!sweep.queued().isEmpty()) {
      LOG.infof("Asking a lease again for %d CI run(s) left QUEUED", sweep.queued().size());
      sweep.queued().forEach(this::announceQueued);
    }
    // Fail closed: what these rows say about their launch does not add up, so nothing is taken back.
    sweep.unsound().forEach(this::settleUninherited);
    for (CiStepRunner.InheritedRun inherited : sweep.inherited()) {
      inherit(inherited);
    }
  }

  /**
   * Hands one inherited run to the step seam to wait for its daemon — see {@link #onStart}. A seam
   * that cannot be resolved, or that throws, takes nothing back, and the run is settled at once.
   */
  private void inherit(CiStepRunner.InheritedRun inherited) {
    String runId = inherited.runId();
    CiStepRunner.InFlightStep step = inherited.inFlight();
    LOG.infof(
        "CI run %s was RUNNING in lease %s when the previous process stopped%s; waiting for its"
            + " ci-daemon %s to come back",
        runId,
        inherited.leaseId(),
        step == null ? "" : " (step " + step.stepIndex() + " in flight)",
        inherited.daemonId());
    try {
      stepRunnerFor(runId)
          .inherit(inherited, () -> executeInherited(runId), () -> settleUninherited(runId));
    } catch (RuntimeException e) {
      LOG.warnf(e, "CI run %s could not be inherited", runId);
      settleUninherited(runId);
    }
  }

  /** What an event run a retired CI runner held at the cutover is told (epic qits-1481). */
  static final String HELD_BY_A_RETIRED_RUNNER =
      "it was held by a CI runner, and CI runs in leases on execution targets now";

  private Sweep reconcile() {
    List<CiRun> orphans = runs.list("status = ?1", CiRunStatus.RUNNING);
    List<FailedOrphan> failed = new ArrayList<>();
    List<CiRun> restarted = new ArrayList<>();
    List<CiStepRunner.InheritedRun> inherited = new ArrayList<>();
    Map<String, String> unsound = new java.util.LinkedHashMap<>();
    for (CiRun orphan : orphans) {
      if (orphan.triggerType == CiTriggerType.EVENT && orphan.triggerConfig != null) {
        if (orphan.leaseId == null) {
          // Nothing of it is running anywhere this process can reach: settled like a run whose
          // daemon did not come back — a publishing run fails, any other starts over as a lease.
          unsound.put(orphan.id, HELD_BY_A_RETIRED_RUNNER);
          continue;
        }
        // The run a lease holds: its container outlives this process on its target, so it is
        // waited for, never restarted here. It stays RUNNING, steps and all.
        Inheritance inheritance = inheritanceOf(orphan);
        if (inheritance.sound()) {
          inherited.add(
              new CiStepRunner.InheritedRun(
                  orphan.id,
                  orphan.leaseId,
                  orphan.inflightDaemonId,
                  orphan.inflightTokenSubject,
                  inheritance.inFlight(),
                  firstStepWaitOf(orphan)));
        } else {
          LOG.warnf(
              "CI run %s cannot be taken back: %s — it is settled instead",
              orphan.id, inheritance.unsound());
          unsound.put(orphan.id, inheritance.unsound());
        }
        continue;
      }
      // What a predecessor left: a POST_RECEIVE row whose in-flight step died with its process,
      // which this engine has no driver for and could not safely replay if it had one.
      failIncompleteSteps(orphan.id);
      orphan.status = CiRunStatus.FAILED;
      orphan.finishedAt = Instant.now();
      failed.add(new FailedOrphan(orphan, orphan.finishedAt));
    }
    List<String> queued = runs.listQueuedOldestFirst().stream().map(run -> run.id).toList();
    return new Sweep(queued, failed, restarted, inherited, unsound);
  }

  /**
   * What an inherited run's next step waits for: nothing once an index was recorded, since a {@code
   * RunStep} then left and the daemon has its worktree; before that, the {@code Initialized} of a
   * lease of its own (qits-1893), or the {@code Continue}'s answer for a run continued in a held slot
   * (qits-2576), whose row is written before its {@code Continue} goes out.
   */
  private static CiStepRunner.InheritedRun.FirstStepWait firstStepWaitOf(CiRun orphan) {
    if (orphan.inflightStepIndex != null) {
      return CiStepRunner.InheritedRun.FirstStepWait.NOTHING;
    }
    return orphan.continuedFromRunId == null
        ? CiStepRunner.InheritedRun.FirstStepWait.INITIALIZED
        : CiStepRunner.InheritedRun.FirstStepWait.CONTINUED;
  }

  /**
   * Whether a run a previous process left can be taken back, and with which in-flight step: {@code
   * unsound} names why not, and is null when it can. {@code inFlight} is null for a sound run with
   * no step in flight.
   */
  record Inheritance(CiStepRunner.InFlightStep inFlight, String unsound) {
    boolean sound() {
      return unsound == null;
    }

    static Inheritance refused(String why) {
      return new Inheritance(null, why);
    }
  }

  /**
   * Reads what a run's row says about its launch and <b>fails closed</b> (qits-1192): anything that
   * does not add up refuses the run, which is then settled — failed when it publishes, re-queued
   * otherwise — and its old credentials revoked. Nothing is ever taken back on partial data.
   *
   * <p>The run's launch is its lease's daemon (one per run, epic qits-1481): its id, a UUID this
   * service mints, and the token subject it dials as, both recorded when the lease was asked for.
   * Sound is then exactly one of:
   *
   * <ul>
   *   <li><b>A step in flight</b>: the launch names the first step without a row.
   *   <li><b>Between two steps</b>: the launch names the last step with a row.
   *   <li><b>Before the first step</b>: the launch names no step, and the only rows are the ones a
   *       retry carried over.
   * </ul>
   *
   * <p>The pipeline must read back, the run must have a step left, and every step row must be green
   * — a run whose rows hold a red one had stopped, and continuing it would announce a verdict its
   * steps never reached.
   */
  Inheritance inheritanceOf(CiRun run) {
    if (run.leaseId == null) {
      return Inheritance.refused("it holds no lease");
    }
    List<CiPipeline.CiStepDecl> declared;
    try {
      declared = reconstructEventRun(run).trigger().pipeline().steps();
    } catch (RuntimeException unreadable) {
      return Inheritance.refused("its pipeline could not be read back: " + unreadable.getMessage());
    }
    List<CiStep> recorded = steps.listByRunIdOrdered(run.id);
    int done = recorded.size();
    for (int i = 0; i < done; i++) {
      if (recorded.get(i).stepIndex != i || recorded.get(i).status != CiStepStatus.SUCCESS) {
        return Inheritance.refused("its step rows are not an unbroken green prefix");
      }
    }
    if (done >= declared.size()) {
      return Inheritance.refused("every step already has a row");
    }
    if (run.inflightDaemonId == null
        || run.inflightTokenSubject == null
        || run.inflightTokenSubject.isBlank()) {
      return Inheritance.refused("its recorded launch is incomplete");
    }
    try {
      UUID.fromString(run.inflightDaemonId);
    } catch (IllegalArgumentException notAnId) {
      return Inheritance.refused("its recorded launch id is not one this service mints");
    }
    if (run.inflightStepIndex == null) {
      // Before the first step the only rows are the ones a retry carried over (qits-1222): copies
      // written at accept, never executions of this run.
      return done == run.carriedStepCount()
          ? new Inheritance(null, null)
          : Inheritance.refused("a step may have been sent and none is recorded");
    }
    int index = run.inflightStepIndex;
    if (index == done - 1) {
      // The step that already has its row: between two steps, nothing in flight.
      return new Inheritance(null, null);
    }
    if (index != done) {
      return Inheritance.refused(
          "its recorded launch names step " + index + " and " + done + " step(s) have rows");
    }
    CiPipeline.CiStepDecl decl = declared.get(index);
    return new Inheritance(
        new CiStepRunner.InFlightStep(
            index,
            run.inflightDaemonId,
            run.inflightTokenSubject,
            run.inflightStartedAt,
            decl.script(),
            decl.timeoutSeconds() == null ? stepTimeoutSeconds : decl.timeoutSeconds()),
        null);
  }

  /**
   * How a recorded run addresses its own repository: the storage id always, and the public
   * {@code (projectId, repoName)} pair when the catalogue could name one for it.
   *
   * <p>A method here rather than on the entity, because {@code ci/entity} is Panache rows and this
   * is the control layer's vocabulary — and because every reader of a run row wants exactly this
   * one question answered.
   */
  static CiRepoRef repoOf(CiRun run) {
    return new CiRepoRef(run.repoId, run.projectId, run.repoName);
  }

  /** {@link #repoOf}, for the lease seam: how the run's lease addresses the repository. */
  public static CiRepoRef repoRefOf(CiRun run) {
    return repoOf(run);
  }

  /**
   * A run's run-scoped environment — the {@code QITS_EVENT_*} of its trigger and {@code
   * QITS_VERSION} — which its lease carries for every step ({@link #eventEnv}).
   */
  public static Map<String, String> runEnv(EventRun request) {
    return eventEnv(request);
  }

  /** What a run left behind for the successor is told, in one wording, from both places. */
  private static void logLeftQueuedWhileDraining(String runId) {
    LOG.infof(
        "CI run %s left QUEUED: this process is shutting down, the successor's boot sweep"
            + " announces it again",
        runId);
  }

  /**
   * Hands a queued run to the step seam, which asks qits-system for its lease ({@link
   * CiStepRunner#queued}). Never a failure of the caller: a lease that could not be asked for now is
   * asked for again by the seam's own reconcile.
   *
   * <p>The draining refusal is the one thing it adds: a dying process must not hand out work. The
   * row stays {@code QUEUED} for the successor's boot sweep — see {@link #draining}.
   */
  private void announceQueued(String runId) {
    if (draining) {
      logLeftQueuedWhileDraining(runId);
      return;
    }
    try {
      stepRunnerFor(runId).queued(runId);
    } catch (RuntimeException e) {
      LOG.warnf(e, "CI run %s: its lease could not be asked for now", runId);
    }
  }

  /**
   * Whether this process can execute a row at all.
   *
   * <p><b>Every runnable row is an event run</b>, since per-push CI retired on 2026-09-05 and the
   * only entry left is {@link #onEventTrigger}. A row that is not one is therefore a row this
   * process cannot execute: a {@code POST_RECEIVE} leftover from a predecessor deployment, or an
   * {@code EVENT} row whose trigger snapshot is missing. Neither is a defect to throw over and
   * neither may be silently dropped either — a {@code QUEUED} row nothing will ever run sits in
   * {@code GET /ci/api/runs/active} forever, which is exactly the phantom the retirement is about.
   * So {@link #retireUnrunnable} settles it {@code CANCELLED}, which is the truthful terminal state
   * for accepted work that will not happen, and says so out loud once.
   */
  private static boolean runnable(CiRun run) {
    return run.triggerType == CiTriggerType.EVENT && run.triggerConfig != null;
  }

  /**
   * Settles a row no engine here can run, with the one line and the one reason that say why.
   *
   * <p><b>Only a row that is still {@code QUEUED}</b>, and the status is re-read inside the writing
   * transaction — the claim's discipline, for the claim's reason. A person can cancel such a row
   * through the API between the reservation reading it and this running, and settling it
   * a second time would overwrite their reason with this one.
   *
   * @return whether this pass settled it — false for a row somebody else settled first, and for one
   *     the write could not reach at all. Either way the caller carries on to the next candidate.
   */
  private boolean retireUnrunnable(CiRun run) {
    boolean settled = settleQueued(run.id, TRIGGER_RETIRED);
    if (settled) {
      LOG.infof(
          "CI run %s (%s, %s@%s) cannot be executed by this engine — an ordinary push triggers"
              + " nothing since 2026-09-05, so it is settled CANCELLED/%s",
          run.id, run.triggerType, run.repoId, run.branch, TRIGGER_RETIRED);
    }
    return settled;
  }

  /**
   * Settles a row whose own trigger snapshot will not parse — see {@link #TRIGGER_UNREADABLE} for
   * why such a row must not be left {@code QUEUED}.
   *
   * @return whether this pass settled it.
   */
  private boolean settleUnreadable(CiRun run) {
    boolean settled = settleQueued(run.id, TRIGGER_UNREADABLE);
    if (settled) {
      LOG.warnf(
          "CI run %s (%s@%s, %s) is settled CANCELLED/%s: its trigger snapshot no longer parses, so"
              + " there is no pipeline for any worker to run",
          run.id, run.repoId, run.branch, run.configPath, TRIGGER_UNREADABLE);
    }
    return settled;
  }

  /**
   * The one write both settlements share: {@code QUEUED} becomes {@code CANCELLED} with the reason
   * given, and only while the row really is still queued.
   *
   * <p><b>A write that throws is answered {@code false} rather than propagated</b>, and that is the
   * whole safety net: this runs on the lease path, over a row nobody can run, and a database blip
   * while settling one poison row must not cost anything else. The row stays {@code QUEUED} and the
   * next lease request tries again.
   *
   * <p><b>The announcement is made here rather than by either caller</b>, for the reason {@link
   * #reserveFor} makes the {@code RUNNING} one: this is the single write, so it is the one place
   * that cannot be forgotten by a third settlement. It is made from the row the transaction settled
   * and after that transaction has committed, and the {@code false} arm — a row that had already
   * moved, or a write that did not land — announces nothing, because nothing happened. Note the run
   * leaves the active listing here without ever announcing a verdict, which is exactly the departure
   * {@link #announceFailedRun} is contractually unable to report.
   */
  private boolean settleQueued(String runId, String reason) {
    CiRun settled;
    try {
      settled =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    CiRun row = runs.findById(runId);
                    if (row == null || row.status != CiRunStatus.QUEUED) {
                      return null;
                    }
                    row.status = CiRunStatus.CANCELLED;
                    row.finishedAt = Instant.now();
                    row.cancellationReason = reason;
                    return row;
                  });
    } catch (RuntimeException e) {
      LOG.warnf(
          e, "CI run %s could not be settled %s — skipping it for this pass", runId, reason);
      return false;
    }
    if (settled == null) {
      return false;
    }
    announceStatus(settled, CiRunStatus.CANCELLED, CiRunStatus.QUEUED, settled.finishedAt);
    // Whatever was asked for it — a lease, a token — is given back.
    closeWith(runId);
    return true;
  }

  /**
   * One matched event trigger, resolved: the repository, the head the trigger was read at, the
   * pipeline that file declared, and the event that caused all of it.
   *
   * <p>The pipeline travels here <b>already parsed</b>, and that is the shape the trigger forces: an
   * event has no commit of its own, so {@code CiEventTriggerService} must resolve the head and read
   * the file to know whether there is anything to run at all — by the time it knows, it has parsed.
   * Re-reading here would be a second fetch against a branch that may have moved, and the run would
   * then record a sha it did not build. (The retired push path was the other shape: it named its own
   * commit and parsed the file on the run worker, which is why a broken config was a {@code
   * CONFIG_ERROR} row there and is a WARN with no row here.)
   *
   * <p><b>{@code archetype} is provenance rather than an input</b>: nothing here reads it to decide
   * anything, it is recorded on the row and that is all. It is non-null only for a document {@code
   * CiEventTriggerService} composed from an archetype recipe — null for every committed trigger file,
   * for every platform pipeline, and for a composed document whose slot file names no {@code
   * archetype:}. It travels on this record rather than being looked up here because the engine has
   * already read it and a second read would be a second answer.
   */
  public record EventRun(
      CiRepoRef repo,
      String branch,
      String sha,
      CiEventTrigger trigger,
      String eventId,
      String eventName,
      Instant occurredAt,
      String payload,
      String triggerConfig,
      CiReleaseArchetypes.ArchetypeRef archetype) {}

  /**
   * The async entry the trigger engine calls. Like the intake's, the row is written before this
   * returns — which moves the <b>dedupe</b> to accept time along with it.
   *
   * <p>That relocation is the whole of what changed for this path, and it changed nothing about the
   * semantics: a redelivered event still hits the unique constraint on {@code (trigger_event_id,
   * repo_id, config_path)} and is still dropped as already-triggered rather than re-run, just on the
   * trigger worker rather than on the run worker, and before a queue slot is spent rather than after.
   * A duplicate frame therefore never reaches the queue at all.
   *
   * <p><b>There is a second collapse on this path, and it is not the same one.</b> The constraint
   * refuses a second run for one event; {@link #supersedeByVersion} refuses a second <em>queued</em>
   * run for one trigger file when both are tag events, keeping the newest tag of a multi-tag push
   * and no other. Distinct events, distinct rows, one build.
   *
   * <p><b>A repeated event id answers with the run it already started</b> (qits-1183). Before, the
   * dedupe answered null, so a caller that sent the same id again — qits-maintenance after a lost
   * answer, a redelivery, a sweep — read "no run recorded" for an event that had one. The look comes
   * first, before the step images are pinned, so a registry blip cannot refuse an event that already
   * has its run.
   *
   * <p><b>A repeated fold answers with its gating run, whatever the event id</b> (qits-1250). A
   * {@code ReleaseRequestChanged} posted without an id gets a fresh one, so the constraint cannot
   * see it is the question already asked; a second gating run at the same fold could only add a
   * lineage-less verdict, and qits-projects rejects a request on any red one at its merged sha. So
   * the NEWEST run of the same repository, request, sha and trigger file in the {@code
   * RELEASE_REQUEST} phase is the answer — running or finished, red or green — unless that newest
   * run is itself cancelled, in which case the fold has no answer at all and the repeat is accepted
   * as a fresh run (qits-1656: a cancelled retry must not leave the red run it replaced standing in
   * for it). Asking again is {@link #retryReleaseRequestPhase}'s, which never comes through here.
   *
   * @return the id of the run this recorded, or of the run this event already had for this
   *     repository and trigger file, or of the gating run this fold already had. The manual trigger
   *     endpoint answers with these ids, which is what lets a 2xx there mean "these rows exist"
   *     rather than "something was handed to a queue".
   */
  public String onEventTrigger(EventRun request) {
    CiIdentifiers.requireRepo(request.repo());
    CiIdentifiers.requireBranch(request.branch());
    CiIdentifiers.requireSha(request.sha());
    String existing = triggeredRunId(request);
    if (existing != null) {
      return existing;
    }
    String gating = gatingRunIdForFold(request);
    if (gating != null) {
      return gating;
    }
    // A release run whose request's QA slot is still held continues in it (epic qits-732): the slot
    // is taken BEFORE the insert, so the row is written RUNNING on the held lease and never queued.
    java.util.Optional<CiStepRunner.HeldSlot> held = heldSlotFor(request);
    CiRun run;
    try {
      run = acceptEventRun(request, held.orElse(null));
    } catch (RuntimeException e) {
      held.ifPresent(slot -> giveBack(slot, "its release run could not be accepted"));
      throw e;
    }
    if (run == null) {
      held.ifPresent(slot -> giveBack(slot, "its release run was already triggered"));
      // Another accept of the same event won the race to the insert: its run is the answer.
      return triggeredRunId(request);
    }
    if (held.isPresent()) {
      if (run.status == CiRunStatus.RUNNING && held.get().leaseId().equals(run.leaseId)) {
        continueAdopted(run, request, held.get());
        return run.id;
      }
      giveBack(held.get(), "its release run was settled at accept");
    }
    announceQueued(run.id);
    return run.id;
  }

  // --- a release run continuing in its request's held slot (epic qits-732) -----------------------

  /**
   * The slot held for this event's release request, taken — only for a release run ({@link
   * CiRunPhase#RELEASE}, an {@code SCMRelease} naming its request) and only while this process is
   * not draining. Empty for everything else, and for a release run whose request holds nothing, which
   * then queues exactly as it always did. Never throws.
   */
  private java.util.Optional<CiStepRunner.HeldSlot> heldSlotFor(EventRun request) {
    String releaseRequestId = releaseRequestOf(request);
    if (draining || phaseOf(request, releaseRequestId) != CiRunPhase.RELEASE) {
      return java.util.Optional.empty();
    }
    try {
      return stepRunnerFor(request.repo().repoId()).takeHeldSlot(
          request.repo().repoId(), releaseRequestId);
    } catch (RuntimeException e) {
      LOG.warnf(e, "No held slot could be taken for release request %s", releaseRequestId);
      return java.util.Optional.empty();
    }
  }

  /** A taken slot no run continues in, given back: its lease is ended. Never throws. */
  private void giveBack(CiStepRunner.HeldSlot slot, String reason) {
    try {
      stepRunnerFor(slot.heldFromRunId()).giveBackHeldSlot(slot, reason);
    } catch (RuntimeException e) {
      LOG.warnf(e, "Held lease %s could not be given back", slot.leaseId());
    }
  }

  /**
   * The adoption's second half: the run is accepted {@code RUNNING} on the held lease, and its seam
   * now hands the slot's daemon to it ({@code Continue}). On {@code Continued} the run is driven on
   * its own thread exactly as a claimed run is ({@link #executeAdopted}); on anything else it goes
   * back to the queue for a fresh lease ({@link #requeueAdopted}) — not a failure, no verdict, no
   * automatic-retry count.
   */
  private void continueAdopted(CiRun run, EventRun request, CiStepRunner.HeldSlot slot) {
    LOG.infof(
        "CI run %s continues on held lease %s of %s (from run %s)",
        run.id, slot.leaseId(), slot.releaseRequestName(), slot.heldFromRunId());
    String runId = run.id;
    CiStepRunner.Continuation continuation =
        new CiStepRunner.Continuation(
            runId, request.repo(), run.branch, run.commitSha, runEnv(request), slot);
    try {
      stepRunnerFor(run)
          .continueOnHeldSlot(
              continuation, () -> executeAdopted(runId), () -> requeueAdopted(runId, slot));
    } catch (RuntimeException e) {
      LOG.warnf(e, "CI run %s could not continue on held lease %s", runId, slot.leaseId());
      requeueAdopted(runId, slot);
    }
  }

  /**
   * A run its held slot's daemon continued as: driven to its end from step 0 on the caller's thread —
   * the run's driver — like any claimed run. A run settled meanwhile is only closed.
   */
  void executeAdopted(String runId) {
    CiRun run = QuarkusTransaction.requiringNew().call(() -> runs.findById(runId));
    if (run == null || run.status != CiRunStatus.RUNNING) {
      closeWith(runId);
      return;
    }
    EventRun request;
    try {
      request = reconstructEventRun(run);
    } catch (RuntimeException unreadable) {
      try {
        settleUnexpectedly(run, unreadable);
      } finally {
        closeWith(run);
      }
      return;
    }
    executeClaimed(run, request);
  }

  /**
   * A run whose held slot could not be continued in, put back: {@code QUEUED} again with no lease,
   * no target, no daemon pin and no {@code continued_from_run_id} — it did not continue, and the row
   * says what really happened — then handed to the seam for a fresh lease. No verdict is announced
   * and no retry is counted: nothing ran. A run cancelled meanwhile is settled instead, by the same
   * driver path a claimed run takes ({@link #executeAdopted}), which records it {@code CANCELLED}.
   */
  void requeueAdopted(String runId, CiStepRunner.HeldSlot slot) {
    if (cancelled.contains(runId)) {
      executeAdopted(runId);
      return;
    }
    CiRun requeued;
    try {
      requeued =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    CiRun row = runs.findById(runId);
                    if (row == null
                        || row.status != CiRunStatus.RUNNING
                        || !slot.leaseId().equals(row.leaseId)
                        || steps.count("runId = ?1", runId) > 0) {
                      return null;
                    }
                    row.status = CiRunStatus.QUEUED;
                    row.leaseId = null;
                    row.targetId = null;
                    row.startedAt = null;
                    row.daemonVersion = null;
                    row.continuedFromRunId = null;
                    clearInFlight(row);
                    return row;
                  });
    } catch (RuntimeException e) {
      LOG.warnf(e, "CI run %s could not be put back in the queue after its held slot", runId);
      return;
    }
    if (requeued == null) {
      return;
    }
    LOG.infof(
        "CI run %s did not continue on held lease %s; it is queued for a lease of its own",
        runId, slot.leaseId());
    announceStatus(requeued, CiRunStatus.QUEUED, CiRunStatus.RUNNING, requeued.createdAt);
    announceQueued(runId);
  }

  /**
   * The gating run this fold already has, or null — only ever non-null for an event {@link
   * #phaseOf} reads as {@link CiRunPhase#RELEASE_REQUEST}. See {@link
   * CiRunRepository#findGatingRunForFold} for what counts; logged because answering an event with a
   * run another event started is a decision, where a repeated id is not.
   */
  private String gatingRunIdForFold(EventRun request) {
    String releaseRequestId = releaseRequestOf(request);
    if (phaseOf(request, releaseRequestId) != CiRunPhase.RELEASE_REQUEST) {
      return null;
    }
    CiRun existing =
        QuarkusTransaction.requiringNew()
            .call(
                () ->
                    runs.findGatingRunForFold(
                            request.repo().repoId(),
                            releaseRequestId,
                            request.sha(),
                            request.trigger().configPath())
                        .orElse(null));
    if (existing == null) {
      return null;
    }
    LOG.infof(
        "Event %s asks release request %s's fold %s in %s again — answering run %s, started by"
            + " event %s, rather than building it twice",
        request.eventId(),
        releaseRequestId,
        request.sha(),
        request.repo().display(),
        existing.id,
        existing.triggerEventId);
    return existing.id;
  }

  /** The run this event already produced for this repository and trigger file, or null. */
  private String triggeredRunId(EventRun request) {
    return QuarkusTransaction.requiringNew()
        .call(
            () ->
                runs.triggeredRunId(
                    request.eventId(), request.repo().repoId(), request.trigger().configPath()));
  }

  /**
   * Rebuilds an accepted event run solely from its durable row.
   *
   * <p>The parse is {@link CiEventTriggerParser#parseSnapshot}'s, not the file-read one's, and the
   * distinction is load-bearing: this row was accepted already, nobody can edit it, and a refusal
   * here is not caught anywhere — it would cost the run. That seam's javadoc argues it in full.
   */
  private EventRun reconstructEventRun(CiRun run) {
    CiEventTrigger trigger =
        triggerParser.parseSnapshot(run.configPath, run.triggerConfig, "Run " + run.id);
    return new EventRun(
        repoOf(run),
        run.branch,
        run.commitSha,
        trigger,
        // The event, not the row's trigger identity: on a retry those differ, and what a step
        // container's $QITS_EVENT_ID must name is the domain event whose payload sits beside it in
        // $QITS_EVENT_PAYLOAD. A synthetic retry token there would be an id nothing can resolve.
        causingEventId(run),
        run.triggerEventName,
        run.triggerEventOccurredAt,
        run.triggerEventPayload,
        run.triggerConfig,
        // Off the row, like everything else here: a reconstruction re-reads nothing, and the
        // recipe this run really used is already recorded.
        new CiReleaseArchetypes.ArchetypeRef(
            run.archetypeName, run.archetypeConfigPath, run.archetypeRev, run.archetypeVersion));
  }

  /**
   * Runs a run its lease has <b>already claimed</b> — reached from {@link #executeReserved} and from
   * nowhere else.
   *
   * <p><b>Everything a claimed run does is inside the try, and the daemon pin is why that had to be
   * said out loud.</b> {@code pinDaemon()} and {@link #pinDaemonVersion} used to sit above it —
   * two statements between a row the claim has already flipped {@code RUNNING} and the handler that
   * settles it. A throw out of either left a row {@code RUNNING} with no steps, no {@code
   * finishedAt} and no owner, settleable by nothing short of the next process's boot sweep — the
   * 2026-08-23 shape of failure, arrived at from the other direction. {@code pinDaemon()} can no
   * longer throw (it reads a constant off the classpath); {@link #pinDaemonVersion} is still a
   * write, which is reason enough on its own.
   *
   * <p><b>An {@code Error} settles the row too, and is then rethrown.</b> The run is over either way
   * and its row must say so, while the caller — the lease's driver — decides what to do about a JVM
   * that has just thrown an {@code Error}.
   */
  private void executeClaimed(CiRun run, EventRun request) {
    executeClaimed(run, request, Resume.reserved(run));
  }

  /**
   * Where a driver starts in a run. A run it reserved starts at step 0 — or, for a retry of a
   * release run, at the first step it did not carry over from the run it retries ({@link
   * CiRun#carriedSteps}, qits-1222). A run {@code inherited} from a previous process (qits-1192)
   * continues at the first step that has no row, taking that step's container back when {@code
   * reattach} says it was in flight. {@code startedAt} is the in-flight step's recorded start, null
   * when it was not started.
   */
  private record Resume(int from, boolean inherited, boolean reattach, Instant startedAt) {
    static Resume reserved(CiRun run) {
      return new Resume(run.carriedStepCount(), false, false, null);
    }
  }

  private void executeClaimed(CiRun run, EventRun request, Resume resume) {
    boolean leftRunning = false;
    // A green release-request QA run whose seam held its slot for the release (epic qits-732): the
    // run is settled and announced as ever, and its close is the hold's to make, later.
    boolean held = false;
    try {
      DaemonPin pin;
      if (run.daemonVersion != null) {
        // The pin its lease was asked with: the lease's container downloaded that build.
        pin = stepRunnerFor(run).pinDaemon(run.daemonVersion);
      } else {
        // Resolved once, here, for a run whose lease recorded none.
        pin = stepRunnerFor(run).pinDaemon();
        pinDaemonVersion(run.id, pin.version());
        run.daemonVersion = pin.version();
      }
      held =
          runSteps(
              run,
              request.trigger().pipeline(),
              pin,
              eventEnv(request),
              declaredRelease(request),
              resume);
    } catch (CiStepRunner.ProcessStopping stopping) {
      // The process is going away under a step that has not ended. The step's container keeps
      // running in its lease and the successor takes it back: nothing is settled, nothing given
      // back, and the lease is not ended.
      leftRunning = true;
      LOG.infof("CI run %s left RUNNING: %s", run.id, stopping.getMessage());
      throw stopping;
    } catch (RuntimeException e) {
      settleUnexpectedly(run, e);
    } catch (Error fatal) {
      settleUnexpectedly(run, fatal);
      throw fatal;
    } finally {
      cancelled.remove(run.id);
      if (!leftRunning && !held) {
        closeWith(run);
      }
    }
  }

  /**
   * The rest of an inherited run's life, on the driver thread its daemon's return started ({@link
   * #inherit}). It continues at the first step without a row, on the same lease and the same daemon:
   * the in-flight step is taken back with {@link CiStepRunner#reattach} when the row recorded it in
   * flight, and every later step is sent as usual. A run settled meanwhile — cancelled while its
   * daemon was away — is only closed.
   */
  void executeInherited(String runId) {
    CiRun run = QuarkusTransaction.requiringNew().call(() -> runs.findById(runId));
    if (run == null || run.status != CiRunStatus.RUNNING) {
      LOG.infof("CI run %s was settled before its ci-daemon came back; nothing to continue", runId);
      revokeInherited(runId);
      closeWith(runId);
      return;
    }
    EventRun request;
    try {
      request = reconstructEventRun(run);
    } catch (RuntimeException unreadable) {
      try {
        settleUnexpectedly(run, unreadable);
      } finally {
        closeWith(run);
      }
      return;
    }
    int from = (int) (long) QuarkusTransaction.requiringNew().call(() -> steps.count("runId = ?1", runId));
    boolean reattach =
        run.inflightDaemonId != null
            && run.inflightStepIndex != null
            && run.inflightStepIndex == from;
    LOG.infof(
        "CI run %s continues at step %d in its lease%s",
        runId, from, reattach ? ", taking the in-flight step back" : "");
    // The run's token stays: its lease's container — still the previous process's — holds it for
    // every step left, and the run's close deletes it.
    executeClaimed(
        run, request, new Resume(from, true, reattach, reattach ? run.inflightStartedAt : null));
  }

  /**
   * An inherited run whose runner did not come back holding it ({@link #inherit}). Nothing is
   * executing it anywhere any more, and what happens next depends on what it does:
   *
   * <ul>
   *   <li><b>A publishing run fails.</b> Phase {@code RELEASE}, or a trigger file that declares
   *       artifacts: its step may have published part of a release before it was lost, and running
   *       it again rebuilds and publishes different bytes under the same version (qits-1192). The
   *       failure is an infrastructure failure, said so in the step's output, and it is not retried
   *       automatically: a person checks what was published and retries.
   *   <li><b>Any other run is re-queued</b> and starts again from its snapshot, as every
   *       interrupted run used to: its scripts are an at-least-once boundary.
   * </ul>
   */
  void settleUninherited(String runId) {
    settleUninherited(runId, null);
  }

  /** {@link #settleUninherited(String)}, saying why the run could not be taken back. */
  void settleUninherited(String runId, String why) {
    // First, whatever the row says: nothing takes the run's old container back, so nothing may
    // present its old credential again.
    revokeInherited(runId);
    CiRun run = QuarkusTransaction.requiringNew().call(() -> runs.findById(runId));
    if (run == null || run.status != CiRunStatus.RUNNING) {
      return;
    }
    if (publishes(run)) {
      failUninherited(
          run,
          why != null ? why : "its lease's ci-daemon did not come back");
      return;
    }
    boolean requeued =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  CiRun row = runs.findById(runId);
                  if (row == null || row.status != CiRunStatus.RUNNING) {
                    return false;
                  }
                  deleteExecutedSteps(row);
                  reports.deleteForRun(runId);
                  row.status = CiRunStatus.QUEUED;
                  row.finishedAt = null;
                  row.daemonVersion = null;
                  clearInFlight(row);
                  return true;
                });
    if (!requeued) {
      return;
    }
    LOG.infof(
        "CI run %s could not be taken back (%s); it is queued again and starts over",
        runId, why != null ? why : "its lease's ci-daemon did not come back");
    announceStatus(run, CiRunStatus.QUEUED, CiRunStatus.RUNNING, run.createdAt);
    announceQueued(runId);
  }

  /** What a publishing run that cannot be taken back records — see {@link #settleUninherited}. */
  static final String NOT_RERUN_PUBLISHING =
      " The run publishes, so it is not run again: a second build would publish different"
          + " bytes under the same version. Check what was published, then retry the run.]";

  private void failUninherited(CiRun run, String why) {
    Instant finishedAt = Instant.now();
    boolean failed =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  CiRun row = runs.findById(run.id);
                  if (row == null || row.status != CiRunStatus.RUNNING) {
                    return false;
                  }
                  failIncompleteSteps(row.id);
                  int index = (int) steps.count("runId = ?1", row.id);
                  List<CiPipeline.CiStepDecl> declared = declaredStepsQuietly(row);
                  for (int i = index; i < declared.size(); i++) {
                    CiStep step = new CiStep();
                    step.id = Ids.newId().toString();
                    step.runId = row.id;
                    step.stepIndex = i;
                    step.image = stepImage(declared.get(i));
                    step.name = declared.get(i).name();
                    if (i == index) {
                      boolean inFlight =
                          row.inflightStepIndex != null && row.inflightStepIndex == i;
                      step.status = CiStepStatus.FAILED;
                      step.exitCode = -1;
                      step.output =
                          "[qits-ci restarted while this run was in flight, and it could not be"
                              + " taken back: "
                              + why
                              + "."
                              + NOT_RERUN_PUBLISHING
                              + (inFlight
                                  ? ""
                                  : "\n[no step of it was in flight when qits-ci stopped]");
                      step.startedAt = inFlight && row.inflightStartedAt != null
                          ? row.inflightStartedAt
                          : finishedAt;
                      step.finishedAt = finishedAt;
                    } else {
                      step.status = CiStepStatus.SKIPPED;
                    }
                    steps.persist(step);
                  }
                  row.status = CiRunStatus.FAILED;
                  row.finishedAt = finishedAt;
                  clearInFlight(row);
                  return true;
                });
    if (!failed) {
      return;
    }
    LOG.warnf(
        "CI run %s publishes and could not be taken back after qits-ci restarted (%s) — FAILED,"
            + " not run again",
        run.id, why);
    // Its lease, if it still has one, and its token are given back.
    closeWith(run.id);
    announceStatus(run, CiRunStatus.FAILED, CiRunStatus.RUNNING, finishedAt);
    announceFailedRun(run, finishedAt, CiRunStatus.FAILED);
  }

  /**
   * Whether a run publishes: phase {@code RELEASE}, or a trigger file that declares artifacts. Such a
   * run is never started a second time behind a person's back (qits-1192). An unreadable snapshot
   * counts as publishing — the safe answer when nobody can tell.
   */
  boolean publishes(CiRun run) {
    if (run.phase == CiRunPhase.RELEASE) {
      return true;
    }
    try {
      return declaredRelease(reconstructEventRun(run)) != null;
    } catch (RuntimeException unreadable) {
      return true;
    }
  }

  private List<CiPipeline.CiStepDecl> declaredStepsQuietly(CiRun run) {
    try {
      return reconstructEventRun(run).trigger().pipeline().steps();
    } catch (RuntimeException unreadable) {
      return List.of();
    }
  }

  /** The seam's {@link CiStepRunner#revokeInherited}, which must never cost the caller anything. */
  private void revokeInherited(String runId) {
    try {
      stepRunnerFor(runId).revokeInherited(runId);
    } catch (RuntimeException e) {
      LOG.warnf(e, "CI run %s: the previous process's credentials could not be revoked", runId);
    }
  }

  private static void clearInFlight(CiRun row) {
    row.inflightStepIndex = null;
    row.inflightDaemonId = null;
    row.inflightTokenSubject = null;
    row.inflightStartedAt = null;
  }

  /**
   * Records the launch of a run's step on its row, before the runner is asked for the container —
   * what a successor needs to take the container back. <b>Fails closed</b>: a launch that could not
   * be recorded throws, and the seam does not make it — a container nobody could take back after a
   * restart is one a restart would start a second time.
   *
   * <p>A transient database failure is asked again first ({@link #recordPatiently}, qits-2163): the
   * write sets fixed values, so a commit that landed and lost its answer is harmless to repeat. One
   * that never lands is a step that was never sent, which the seam reports as {@code
   * LAUNCH_FAILED} — an infra failure, retried automatically even for a publishing run, since
   * nothing ran.
   */
  private void recordLaunch(String runId, int stepIndex, String daemonId, String tokenSubject) {
    try {
      recordPatiently(
          runId,
          "Recording the launch of step " + stepIndex + " of CI run " + runId,
          () ->
              QuarkusTransaction.requiringNew()
                  .run(
                      () -> {
                        CiRun row = runs.findById(runId);
                        if (row != null) {
                          row.inflightStepIndex = stepIndex;
                          row.inflightDaemonId = daemonId;
                          row.inflightTokenSubject = tokenSubject;
                          row.inflightStartedAt = null;
                        }
                        runs.flush();
                        StepWriteFault fault = stepWriteFault.get();
                        if (fault != null) {
                          fault.strike(stepIndex);
                        }
                      }));
    } catch (RuntimeException e) {
      throw new IllegalStateException(
          "the launch of step " + stepIndex + " could not be recorded on the run row: " + e.getMessage(),
          e);
    }
  }

  /** Records that the host sent the in-flight step its {@code RunStep}. Best effort, as above. */
  private void recordStarted(String runId, String daemonId, Instant startedAt) {
    try {
      QuarkusTransaction.requiringNew()
          .run(
              () -> {
                CiRun row = runs.findById(runId);
                if (row != null && daemonId.equals(row.inflightDaemonId)) {
                  row.inflightStartedAt = startedAt;
                }
              });
    } catch (RuntimeException e) {
      LOG.warnf("CI run %s: could not record its step's start: %s", runId, e.getMessage());
    }
  }

  /**
   * Gives back what the run's step seam holds for it. Guarded, unlike the rest of this {@code
   * finally}: a runner's run whose seam cannot be resolved has already been settled by the catch
   * above, and a throw here would replace that settled outcome with an exception on a thread that
   * has nothing left to do with it.
   */
  private void closeWith(CiRun run) {
    closeWith(run.id);
  }

  private void closeWith(String runId) {
    recordsGaveUp.remove(runId);
    try {
      stepRunnerFor(runId).runClosed(runId);
    } catch (RuntimeException e) {
      LOG.warnf(e, "CI run %s: its step seam could not be told the run closed", runId);
    }
  }

  /**
   * <b>The transport that runs this run's steps</b>: the lease seam, {@link CiStepRunner}, for every
   * run — the one method every caller asks (the queue, the step loop, the run's close, and a
   * cancellation), so they can never disagree about which seam owns a run.
   *
   * @throws IllegalStateException in an application with no step seam — only the {@code ci}
   *     module's own without a suite fake, since the service always has one
   */
  CiStepRunner stepRunnerFor(CiRun run) {
    return stepRunnerFor(run.id);
  }

  private CiStepRunner stepRunnerFor(String runId) {
    if (stepRunners == null || !stepRunners.isResolvable()) {
      throw new IllegalStateException(
          "CI run " + runId + " cannot be executed: this application has no step seam");
    }
    return stepRunners.get();
  }

  /**
   * Writes the terminal row for a claimed run that blew up, and announces it if that was a failure
   * rather than a cancellation. {@link #executeClaimed}'s recovery, split out because it now serves
   * two catches.
   */
  private void settleUnexpectedly(CiRun run, Throwable cause) {
    LOG.errorf(cause, "CI run %s failed unexpectedly", run.id);
    QuarkusTransaction.requiringNew().run(() -> failIncompleteSteps(run.id));
    CiRunStatus outcome = cancelled.contains(run.id) ? CiRunStatus.CANCELLED : CiRunStatus.FAILED;
    Instant finishedAt = finishRun(run.id, outcome);
    // Unconditional, unlike the verdict below: a run that blew up has left the active listing on
    // both arms, and the cancelled one is exactly the arm a mirror would otherwise never hear about.
    announceStatus(run, outcome, CiRunStatus.RUNNING, finishedAt);
    if (outcome == CiRunStatus.FAILED) {
      announceFailedRun(run, finishedAt, outcome);
    }
  }

  /**
   * What an event-triggered run's step containers see, and the whole of it.
   *
   * <p>The payload goes in <b>verbatim</b>, as the canonical JSON qits-events stored — no per-field
   * flattening. Env names derived from payload paths invite collisions and quoting bugs, and {@code
   * jq} is already the platform's answer inside a step; a step that wants one field asks for it.
   *
   * <p><b>{@code QITS_VERSION} is the one exception, and it is a measured one.</b> Thirty files in
   * the estate re-parse the released version out of {@code $QITS_EVENT_PAYLOAD}, in three mutually
   * inconsistent grammars, to do the one thing every release pipeline has to do. That parse is
   * {@link #releaseVersionOf} — the method the release join already depends on to be the single
   * place the two spellings ({@code SCMRelease}'s {@code version}, {@code SCMPublishTag}'s {@code
   * tagName}) are chosen between — so seeding it here makes the platform's own answer the one every
   * step reads, and does it for legacy recipes and composed ones alike.
   *
   * <p><b>Empty, never absent</b>, the convention every other injected value here follows: an event
   * that carries no version (which is most of them) leaves the variable set and blank, so a recipe
   * reads one shape and a {@code set -u} guard fires where the recipe put it rather than at an
   * unrelated line.
   */
  private static Map<String, String> eventEnv(EventRun request) {
    Map<String, String> env = new TreeMap<>();
    env.put("QITS_EVENT_ID", request.eventId());
    env.put("QITS_EVENT_NAME", request.eventName());
    env.put(
        "QITS_EVENT_OCCURRED_AT",
        request.occurredAt() == null ? "" : request.occurredAt().toString());
    env.put("QITS_EVENT_PAYLOAD", request.payload() == null ? "" : request.payload());
    String version = releaseVersionOf(request.eventName(), request.payload());
    env.put("QITS_VERSION", version == null ? "" : version);
    return Map.copyOf(env);
  }

  /**
   * What a green run of this trigger file will announce beyond {@code BuildSuccessful}: the
   * artifacts it declared, and the payload the version is read out of. Null when the file declared
   * none, which is every ordinary event pipeline.
   *
   * <p>The payload is reconstructed from the run row and travels through to {@link #runSteps}.
   * Reading it here rather than at accept time remains deliberate: a red run must announce nothing
   * and warn about nothing.
   */
  private static DeclaredRelease declaredRelease(EventRun request) {
    List<CiArtifact> artifacts = request.trigger().artifacts();
    return artifacts.isEmpty() ? null : new DeclaredRelease(artifacts, request.payload());
  }

  /** The artifacts a run's trigger file declared, and the event payload they take their version from. */
  private record DeclaredRelease(List<CiArtifact> artifacts, String eventPayload) {}

  /**
   * The image a declared step's row records and its pin is keyed by: {@link CiSlot#IMAGE_TAG}, <b>as
   * spelled</b> — {@code qits/build-images/ci-slot:latest}, with no registry host (qits-757).
   *
   * <p>A declared image is ignored (epic qits-1481): every step runs in the run's one ci-slot
   * container, so every step row names that image — which also keeps the duration prediction
   * sampling one image per step index, as before.
   *
   * <p><b>No host is added here, and none is configured anywhere.</b> Until qits-757 this prefixed
   * the tag with a configured artifacts registry host (now retired), whose shipped default named a host-loopback
   * machine name — and that string was what every step tile showed. The registry a lease really
   * pulls from is the platform's derived public name, added where the lease is asked for
   * ({@code CiSlotAddresses}); the pin is resolved against the in-network origin
   * ({@code HttpImagePins}). Neither is a fact about the step.
   *
   * <p><b>What gets STARTED is not this</b>, and the split is deliberate: it is this reference pinned
   * to a digest — {@link #pinnedImage}, out of the run's own {@code step_images} — because a tag
   * asked twice in one build can answer twice. Keeping the tag on the step row is what keeps the
   * duration prediction working: {@link #predictedStepDurations} samples history by {@code (repo,
   * config path, step index, image)}, and a digest there would make every publish of a build image
   * erase every pipeline's history.
   */
  static String stepImage(CiPipeline.CiStepDecl decl) {
    return CiSlot.IMAGE_TAG;
  }

  /** Whether a pipeline declares any step image — the one fact {@link CiSlot#STEP_IMAGES_IGNORED} is about. */
  static boolean declaresStepImages(CiPipeline pipeline) {
    return pipeline.steps().stream().anyMatch(step -> step.image() != null);
  }

  /**
   * <b>What a step is really launched with: the pin this run recorded for its reference, or the
   * reference itself.</b>
   *
   * <p>The map is the run's own {@code step_images} column, decoded once per run rather than per
   * step — which is the point rather than an optimisation. Resolving per step is exactly the defect
   * this feature closes: {@code :latest} asked twice in one build can answer twice, and a build
   * that verified against one toolchain and published from another is a build whose green says
   * nothing.
   *
   * <p><b>A reference with no entry launches as the recipe named it</b>, and that is three
   * legitimate states rather than a gap — a foreign image, a deployment that resolves none, and
   * every row written before the column existed. It is never the fourth state, "ours and
   * unresolvable": such a run was refused at accept and has no row to be read back here.
   */
  private static String pinnedImage(Map<String, String> pins, String reference) {
    String pinned = pins.get(reference);
    return pinned == null ? reference : pinned;
  }

  /**
   * <b>Every distinct image this pipeline names, pinned to an immutable digest — once, here, for
   * the whole run.</b>
   *
   * <p>Computed at ACCEPT and spent at every launch, which is the whole of the guarantee: two steps
   * naming one tag share one entry by construction, so a build can never straddle two versions of
   * one tool however long it runs or however many images are published while it does. A resolution
   * per step would make that a coincidence.
   *
   * <p><b>Where it sits is {@link #predictedStepDurations}' placement and its reason.</b> It is
   * network I/O, and I/O inside the insert's transaction bracket would poison the session and roll
   * an accepted run back. Both are computed before the bracket and handed in as plain values.
   *
   * <p><b>Refusing is the answer for a platform image that could not be resolved.</b> The other
   * three answers record something true — a digest, a digest somebody else already chose, or
   * nothing at all for an image this platform does not publish — and this one records nothing
   * because nothing was learned. Starting the run anyway would be building against whatever {@code
   * latest} is at the moment each container happens to start, which is the state the pin exists to
   * end; so the accept throws, the trigger engine leaves the event OWED, and a sweep asks a
   * registry that has probably come back. A blip therefore delays a run rather than floating it,
   * which is the same trade an unreadable {@code release.yml} already makes one seam over.
   *
   * @throws StepImageUnpinned when a platform image's digest could not be had
   */
  private Map<String, String> pinStepImages(CiPipeline pipeline) {
    Map<String, String> pins = new java.util.LinkedHashMap<>();
    for (CiPipeline.CiStepDecl decl : pipeline.steps()) {
      String reference = stepImage(decl);
      if (reference == null || reference.isBlank() || pins.containsKey(reference)) {
        // The memo IS the contract — see the method javadoc. A second step naming the tag the first
        // one pinned asks nothing of any registry and gets the first one's answer.
        continue;
      }
      CiStepImagePins.Pin pin = pinWithRetries(reference);
      switch (pin.status()) {
        case PINNED, ALREADY_PINNED -> pins.put(reference, pin.reference());
        case FOREIGN -> LOG.debugf(
            "%s is not published by this platform's registry — the run launches it as named", reference);
        case UNRESOLVED -> throw new StepImageUnpinned(reference, pin.detail());
      }
    }
    return pins;
  }

  /**
   * One reference's pin, asked again after each of {@link #pinRetryDelays} while the registry does
   * not answer (qits-1183). Only {@code UNRESOLVED} is asked again: the other three answers are
   * final. The last answer is returned as it is, so a registry that stays down still refuses the
   * run.
   */
  private CiStepImagePins.Pin pinWithRetries(String reference) {
    CiStepImagePins.Pin pin = imagePins.pin(reference);
    for (Duration delay : pinRetryDelays) {
      if (pin.status() != CiStepImagePins.Status.UNRESOLVED) {
        return pin;
      }
      LOG.infof(
          "The digest of %s could not be resolved (%s); asking again in %s",
          reference, pin.detail(), delay);
      try {
        Thread.sleep(delay.toMillis());
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return pin;
      }
      pin = imagePins.pin(reference);
    }
    return pin;
  }

  /**
   * A platform step image whose immutable digest could not be had, so the run was not accepted.
   *
   * <p>A plain {@link RuntimeException} rather than anything web-shaped, for the reason every other
   * type in this module is. The trigger engine catches it and leaves the event owed; {@link #refire} — a person's retry and, through it, {@link #autoRetry} —
   * does the same, before any row of the retry exists. Any other caller that does not know about it
   * gets a failed accept rather than a run against an unknown tool — which is the correct default
   * for a case that must never be swallowed.
   */
  public static class StepImageUnpinned extends RuntimeException {

    private final transient String reference;

    StepImageUnpinned(String reference, String detail) {
      super(
          "the digest of step image "
              + reference
              + " could not be resolved, so this run would build against whatever that tag points"
              + " at when each container starts: "
              + (detail == null ? "no detail" : detail));
      this.reference = reference;
    }

    /** The reference that could not be pinned — what a caller names in its own line. */
    public String reference() {
      return reference;
    }
  }

  /**
   * The sequential loop. Each iteration blocks on one container's whole lifetime and then writes
   * exactly one terminal row; whatever the loop did not reach is written {@code SKIPPED} at the end.
   *
   * <p><b>{@code SKIPPED} means one thing again.</b> A step could also be skipped because the run's
   * branch did not bind its {@code branches:} filter — written before any container existed, with a
   * bracketed note in the output to keep the two kinds of skip apart. That key was a pipeline
   * feature of {@code ci-post-receive.yml}, always a parse error in a trigger file, and it went with
   * per-push CI on 2026-09-05; the only skip left is the one this loop's remainder writes, so a
   * {@code SKIPPED} row is "an earlier step failed" and its null output says so.
   *
   * <h2>What the verdict is worth is not a question any more</h2>
   *
   * <p>Every step of a pipeline gates. A failing step fails the run, everything after it is {@code
   * SKIPPED}, and the run's verdict is its outcome — green announces {@code BuildSuccessful}, red
   * announces {@code BuildFailed}, and nothing classifies either.
   *
   * <p>There used to be a classification here: a file and a step could each declare {@code gating:
   * false}, and the announced verdict was the two ANDed. It went with the concept (ticket 9441bc6e;
   * {@code CiConfigSchema.REFUSED_GATING_KEY} carries the argument). The loop itself is unchanged —
   * the same failure stops the run, leaves it {@code FAILED} and skips the remainder — because none
   * of that was ever the flag's; only the announcement's classification was.
   */
  private boolean runSteps(
      CiRun run,
      CiPipeline pipeline,
      DaemonPin pin,
      Map<String, String> env,
      DeclaredRelease release,
      Resume resume) {
    List<CiPipeline.CiStepDecl> declared = pipeline.steps();
    // THE RUN'S OWN TOOLCHAIN, decoded once for every step of it. Recorded at accept, so it cannot
    // move while this loop runs — which is the whole of what the column buys, since the alternative
    // is each container resolving `:latest` for itself at whatever minute it starts.
    Map<String, String> pins = StepImages.decode(run.stepImages);
    int index = resume.from();
    // Said once per run, in the run's own log: the first step it executes carries the line.
    String imagesIgnored =
        declaresStepImages(pipeline) && !resume.inherited() ? CiSlot.STEP_IMAGES_IGNORED : null;
    if (imagesIgnored != null) {
      LOG.infof("CI run %s: %s", run.id, imagesIgnored);
    }
    boolean failed = false;
    boolean timedOut = false;
    // The step that failed through the INFRASTRUCTURE rather than the build, if one did —
    // InfraFailures.isInfra, and what autoRetry acts on.
    StepResult infraResult = null;
    int infraStep = -1;
    // The step the loop is on, for the catch below: whether it may have run decides what a database
    // failure on its way is (qits-2163).
    Stamps current = null;

    try {
      while (index < declared.size() && !failed && !cancelled.contains(run.id)) {
        CiPipeline.CiStepDecl decl = declared.get(index);
        // The in-flight step of an inherited run is taken back, never launched again (qits-1192).
        boolean reattach = resume.reattach() && index == resume.from();
        Stamps stamps = new Stamps(run.id, index, reattach ? resume.startedAt() : null);
        current = stamps;
        CiStepRunner.StepSpec spec =
            new CiStepRunner.StepSpec(
                run.id,
                index,
                repoOf(run),
                run.branch,
                run.commitSha,
                // The PIN, never the tag: this is the one value that decides which bytes run.
                pinnedImage(pins, stepImage(decl)),
                decl.script(),
                pin.binaryUrl(),
                decl.timeoutSeconds() == null ? stepTimeoutSeconds : decl.timeoutSeconds(),
                decl.docker(),
                decl.build(),
                decl.user(),
                env);
        StepResult result;
        if (reattach) {
          result = stepRunnerFor(run).reattach(spec, stamps);
        } else {
          result = stepRunnerFor(run).run(spec, stamps);
        }

        // A cancellation completes the await NORMALLY — the daemon answers a Cancel with a terminal
        // frame — so cancelledness is read from the flag rather than inferred from how run() came
        // back.
        boolean wasCancelled = cancelled.contains(run.id);

        // The daemon's checkout could not find the run's sha. Two very different causes, so ask the
        // git host which it was rather than guessing: the commit may have been force-pushed away
        // since the run was accepted (this run describes work on a commit that no longer exists ⇒
        // discard it), or the repository may still hold it and something else went wrong with the
        // clone (a real, user-visible failure that must stay on the record). The daemon's structured
        // outcome is the probe; commitHeld is the confirmation.
        //
        // UNKNOWN is deliberately NOT read as gone: a git host that could not be asked has said
        // nothing about the commit, and discarding over that would erase a verdict on evidence
        // nobody has.
        if (result.outcome() == StepOutcome.SHA_GONE && !wasCancelled) {
          boolean commitGone =
              configSource.commitHeld(repoOf(run), run.commitSha) == CommitHeld.GONE;
          if (commitGone) {
            LOG.infof(
                "CI run %s: %s is no longer reachable — discarding the run", run.id, run.commitSha);
            discardRun(run.id);
            return false;
          }
          LOG.infof(
              "CI run %s: step %d could not check out %s though the commit is still reachable: %s",
              run.id, index, run.commitSha, firstLine(result.output()));
        }

        // A deadline is not a verdict, so it is recorded apart from FAILED — on the step and, below,
        // on the run. It still stops the loop exactly as a failure does: the remaining steps are
        // SKIPPED. Cancellation wins over it, because a cancelled step's deadline is beside the
        // point.
        boolean stepTimedOut = !wasCancelled && result.timedOut();
        boolean ok =
            !wasCancelled
                && !result.timedOut()
                && result.outcome() == StepOutcome.OK
                && result.exitCode() == 0;
        insertStep(
            run.id,
            index,
            stepImage(decl),
            decl.name(),
            ok
                ? CiStepStatus.SUCCESS
                : stepTimedOut ? CiStepStatus.TIMED_OUT : CiStepStatus.FAILED,
            result.exitCode(),
            imagesIgnored == null
                ? annotate(result, wasCancelled)
                : imagesIgnored + "\n" + annotate(result, wasCancelled),
            stamps.startedAt(),
            stamps.finishedAt());
        imagesIgnored = null;
        failed = !ok;
        timedOut = stepTimedOut;
        if (!ok && !wasCancelled && !stepTimedOut && InfraFailures.isInfra(result)) {
          infraResult = result;
          infraStep = index;
        }
        index++;
      }
    } catch (CiStepRunner.ProcessStopping stopping) {
      // Not a verdict of any kind: the step is still running and the successor takes it back.
      throw stopping;
    } catch (RuntimeException e) {
      // The step blew up instead of answering — an infrastructure error, not a pipeline verdict.
      // Record it against the step it happened on so no declared step vanishes from the run.
      LOG.errorf(e, "CI run %s: step %d failed unexpectedly", run.id, index);
      // A database that stayed gone past the record's own patience, on a step nothing of which ran,
      // is the infrastructure's failure and not the build's (qits-2163): it is classed NEVER_STARTED
      // so autoRetry re-fires it — even for a publishing run, since nothing was published. A step
      // that may have run, and any other throw, is recorded as it always was.
      StepResult unrecorded =
          index < declared.size()
                  && transientDatabaseFailure(e)
                  && (current == null || !current.launched())
              ? new StepResult(
                  -1, false, StepOutcome.NEVER_STARTED, STEP_NOT_STARTED_DATABASE + e + "]")
              : null;
      if (index < declared.size()) {
        Instant now = Instant.now();
        insertStep(
            run.id,
            index,
            stepImage(declared.get(index)),
            declared.get(index).name(),
            CiStepStatus.FAILED,
            null,
            unrecorded != null
                ? unrecorded.output()
                : "[the step could not be executed: " + e + "]",
            now,
            now);
        if (unrecorded != null) {
          infraResult = unrecorded;
          infraStep = index;
        }
        index++;
      }
      failed = true;
      timedOut = false;
    }

    for (int skipped = index; skipped < declared.size(); skipped++) {
      insertStep(
          run.id,
          skipped,
          stepImage(declared.get(skipped)),
          declared.get(skipped).name(),
          CiStepStatus.SKIPPED,
          null,
          null,
          null,
          null);
    }
    boolean wasCancelled = cancelled.contains(run.id);
    boolean red = failed || wasCancelled;
    CiRunStatus outcome =
        wasCancelled
            ? CiRunStatus.CANCELLED
            : timedOut
                ? CiRunStatus.TIMED_OUT
                : red ? CiRunStatus.FAILED : CiRunStatus.SUCCESS;
    Instant finishedAt = finishRun(run.id, outcome);
    // First, and unconditionally: the run has left the active listing whichever way it ended, and
    // that is true of the CANCELLED outcome the two verdict announcements below deliberately skip.
    announceStatus(run, outcome, CiRunStatus.RUNNING, finishedAt);
    // BEFORE the verdict: an infra failure re-fired here is not announced as BuildFailed at all, so
    // a release request's gate never hears a red it would reject on — it waits for the retry, whose
    // verdict carries retryOfRunId and lands on the same commit. One whose retry is deferred
    // (qits-2163) is not announced either, until the deferral gives up. See autoRetry.
    boolean autoRetried =
        outcome == CiRunStatus.FAILED
            && infraResult != null
            && retriesSafely(run, release, infraResult)
            && autoRetry(run, infraStep, infraResult) != AutoRetried.REFUSED;
    // BEFORE the verdict too (epic qits-732): a slot held for the release is recorded before
    // BuildSuccessful leaves, so a gate event answering that verdict always finds the hold to end.
    boolean held = outcome == CiRunStatus.SUCCESS && holdSlot(run);
    if (outcome == CiRunStatus.SUCCESS) {
      announceRun(run, finishedAt);
      announceRelease(run, finishedAt, release);
    } else if (outcome != CiRunStatus.CANCELLED && !autoRetried) {
      announceFailedRun(run, finishedAt, outcome);
    }
    return held;
  }

  /**
   * Offers a green run's slot to its seam to hold for the release that follows (epic qits-732), when
   * the run is one {@link #slotHoldOf} says may be held. Whether the seam holds it is the seam's —
   * the switch, the daemon's capability, the lease still running. Never throws: a hold that could
   * not be made is a run that closes as it always did.
   *
   * @return true when the slot is held, and the run's close is then not made
   */
  private boolean holdSlot(CiRun run) {
    java.util.Optional<CiStepRunner.SlotHold> candidate = slotHoldOf(run, CiRunStatus.SUCCESS);
    if (candidate.isEmpty()) {
      return false;
    }
    try {
      return stepRunnerFor(run).holdSlot(candidate.get());
    } catch (RuntimeException e) {
      LOG.warnf(e, "CI run %s: its slot could not be held for the release; it closes", run.id);
      return false;
    }
  }

  /**
   * The run's half of whether its slot may be held for its release (epic qits-732): a release
   * request's QA run (phase {@link CiRunPhase#RELEASE_REQUEST}, a request id on the row) that settled
   * {@code SUCCESS}, from a pipeline composed out of {@code release.yml} — the one source whose
   * composition always has a release half to continue in (qits-893). A QA run from a hand-written
   * {@code ci-event-*.yml} has no composed release of its own and is never held. Empty for every
   * other run.
   */
  static java.util.Optional<CiStepRunner.SlotHold> slotHoldOf(CiRun run, CiRunStatus outcome) {
    if (outcome != CiRunStatus.SUCCESS
        || run.phase != CiRunPhase.RELEASE_REQUEST
        || run.releaseRequestId == null
        || run.releaseRequestId.isBlank()
        || !CiReleaseSlotParser.CONFIG_PATH.equals(run.configPath)) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(
        new CiStepRunner.SlotHold(
            run.id,
            run.repoId,
            run.releaseRequestId,
            run.releaseRequestQualifiedId,
            run.commitSha,
            run.targetId,
            run.daemonVersion));
  }

  /**
   * Announces a green run through the {@link RunAnnouncer} port — after the terminal row is
   * committed, so a consumer that reads the run back sees {@code SUCCESS}, and carrying the {@code
   * finishedAt} that was just written rather than a fresh {@code Instant.now()}: the two are minutes
   * apart in a slow transition and the event log wants the one on the row.
   *
   * <p><b>This is the only announcement a green run makes about itself</b>, and it used to be one of
   * two. The other was a direct POST to qits-platform-deployments' intake, sent from here on every
   * green run; the deployer subscribes off the bus durably instead, so a deploy follows from an
   * event rather than from a second call of this service's. It follows {@code SoftwareRelease} and
   * no longer this announcement — a green build is not a reason to put anything live — and what
   * reads this one is qits-projects' release-request gate. The deployer's intake is still there,
   * at {@code /events/software-released}, and is still the manual door a replay knocks on; what
   * went is qits-ci knocking on any of it.
   *
   * <p>{@code finishedAt} comes back from {@link #finishRun} instead of being read off {@code run}
   * because it is not there — {@link #finishRun} mutates a freshly loaded entity in its own
   * transaction, so this detached instance never sees the value. Reading it back would be a second
   * query for something this method already knows.
   *
   * <p>Failures are the port's, not the run's: a green run stays green whatever an announcement
   * does.
   *
   * <p><b>{@code triggerEventId} rides along, and it is how causation crosses a thread.</b> On an
   * event-triggered run it is the event that caused the run; the announcer hands it to the bus as the
   * published event's parent, so the run's own {@code BuildSuccessful} names what caused it and a
   * release train is a chain in the event log. It comes off the row rather than out of an ambient
   * context because there is none to read here: the engine consumed the frame on the bus's dispatch
   * thread and this is a lease's driver thread, minutes later. Null only on a historical push row,
   * which publishes a root — correctly, since a push was not caused by an event.
   *
   * <p><b>{@link CiRun#retryOfRunId} rides along too, and it is the only lineage the causation edge
   * cannot carry.</b> A retry inherits its original's cause, so the parent above says nothing about
   * which <em>run</em> was re-asked — and a consumer holding one verdict per run needs exactly that
   * to supersede the earlier verdict rather than stack a second one beside it. Null for every run
   * that is not a retry, straight off the row.
   */
  private void announceRun(CiRun run, Instant finishedAt) {
    for (RunAnnouncer announcer : runAnnouncers) {
      try {
        announcer.onRunSucceeded(
            run.id,
            run.retryOfRunId,
            run.repoId,
            run.projectId,
            run.repoName,
            run.branch,
            run.commitSha,
            phaseWord(run),
            run.releaseRequestId,
            run.releaseRequestQualifiedId,
            finishedAt,
            causingEventId(run));
      } catch (RuntimeException e) {
        LOG.warnf(e, "Announcing run %s failed", run.id);
      }
    }
  }

  /**
   * The event that caused a run, as the announcers' parent — {@link CiRun#triggerEventId} for
   * everything a trigger produced, and the retried run's inherited cause for a manual re-fire.
   *
   * <p>The two columns normally agree, and on a retry they deliberately do not: the trigger identity
   * is a synthetic local token (see {@link #RETRY_TRIGGER_PREFIX}) so the dedupe constraint can stay
   * exactly as it is, while {@code causationId} still carries the domain event the original run was
   * fired by. Reading the synthetic value here would cost every retry its causation edge and log a
   * warning about a value this class minted on purpose — so the re-fired run's {@code
   * BuildSuccessful} hangs off the same event as the original's, which is what makes a retried
   * release request one chain in the log rather than an unexplained root.
   */
  private static String causingEventId(CiRun run) {
    if (run.retryOfRunId == null) {
      return run.triggerEventId;
    }
    return run.causationId == null ? null : run.causationId.toString();
  }

  /**
   * The run's phase as the plain word the wire carries, or null for a run that is no part of a
   * release — which is the ordinary case, and the one whose canonical payload stays byte-identical
   * to what it was before the field existed.
   *
   * <p><b>It travels beside {@link CiRun#releaseRequestId}, which needs no helper of its own</b> —
   * it is already the plain {@code String} the wire wants — and the three announce methods pass the
   * two on adjacent lines deliberately. They are <b>null together or set together</b> on every row
   * this class writes: {@link #phaseOf} is handed the id {@link #releaseRequestOf} has already read
   * and returns null whenever that is null, so the pair cannot drift apart at the accept, and
   * passing them together here is what keeps it from drifting at the announce. A consumer is told it
   * may rely on that (see the three events' javadoc), which is what lets a pipeline read model key
   * on the pair without a second lookup.
   */
  private static String phaseWord(CiRun run) {
    return run.phase == null ? null : run.phase.name();
  }

  /**
   * {@link #announceRun}'s failure twin, called at every terminal write that says something true
   * about a commit: red and timed-out runs, config errors, a crash the worker caught, and the runs
   * a boot sweep found interrupted. What it is <b>not</b> called for is the contract's other half —
   * a cancelled run (a person withdrew the question) and a deduped-superseded row (bookkeeping
   * about the queue, not a fact about the commit) announce nothing, which is what lets a subscriber
   * keeping per-commit build status read every {@code BuildFailed} as a verdict.
   *
   * <p>Everything else — announce after the terminal row commits, the row's own {@code finishedAt},
   * the causation id off the row, failures being the port's and never the run's — is {@link
   * #announceRun}'s reasoning, unchanged.
   */
  private void announceFailedRun(CiRun run, Instant finishedAt, CiRunStatus outcome) {
    for (RunAnnouncer announcer : runAnnouncers) {
      try {
        announcer.onRunFailed(
            run.id,
            run.retryOfRunId,
            run.repoId,
            run.projectId,
            run.repoName,
            run.branch,
            run.commitSha,
            phaseWord(run),
            run.releaseRequestId,
            run.releaseRequestQualifiedId,
            outcome.name(),
            finishedAt,
            causingEventId(run));
      } catch (RuntimeException e) {
        LOG.warnf(e, "Announcing run %s failed", run.id);
      }
    }
  }

  /**
   * Announces that a run's row moved from one status to the next, through {@link
   * RunAnnouncer#onRunStatusChanged} — the third announcement this class makes, and the only one
   * that fires more than once per run.
   *
   * <p><b>It is called at every transition, and "every" is the contract rather than an ambition.</b>
   * {@link #announceRun} and {@link #announceFailedRun} are selective on purpose — they say
   * something about a commit, so a cancelled or superseded run says nothing at all — and a mirror of
   * {@code GET /ci/api/runs/active} needs precisely what that leaves out. A listing is two edges: a
   * run enters it (accepted {@code QUEUED}, or handed back by a boot sweep) and a run leaves it (any
   * terminal status, cancellations and supersedes included). Announce only the flattering half and a
   * mirror holds a cancelled run forever, which is the failure this method exists to make
   * impossible. So every writer of {@code ci_run.status} in this class calls it, and a new one that
   * does not is a bug in the new writer.
   *
   * <p><b>{@code status} is passed rather than read off {@code run}</b>, and that is not
   * belt-and-braces. The writes go through {@link #finishRun} and friends, which mutate a
   * <em>freshly loaded</em> entity inside their own transaction; the instance the caller is holding
   * is detached and still says whatever it said before. Reading the status off it would announce the
   * old state at half these call sites, silently.
   *
   * <p>{@code occurredAt} is the column the new status is stamped by — {@code createdAt} for {@code
   * QUEUED}, {@code startedAt} for {@code RUNNING}, {@code finishedAt} for a terminal one — and comes
   * from the transaction that wrote it, so the row and the event cannot disagree about when the run
   * moved. {@code previous} is null for a run's first announcement, which is what says it entered the
   * listing rather than moved within it.
   *
   * <p>Everything else is {@link #announceRun}'s, unchanged: called after the write commits so a
   * consumer reading the run back sees the status it was just told about, the causation id off the
   * row, and failures being the port's rather than the run's — an announcement that throws must not
   * cost a run its next transition.
   */
  private void announceStatus(
      CiRun run, CiRunStatus status, CiRunStatus previous, Instant occurredAt) {
    for (RunAnnouncer announcer : runAnnouncers) {
      try {
        announcer.onRunStatusChanged(
            run.id,
            run.repoId,
            run.projectId,
            run.repoName,
            run.branch,
            run.commitSha,
            phaseWord(run),
            run.releaseRequestId,
            run.releaseRequestQualifiedId,
            status.name(),
            previous == null ? null : previous.name(),
            occurredAt,
            causingEventId(run));
      } catch (RuntimeException e) {
        LOG.warnf(e, "Announcing run %s as %s failed", run.id, status);
      }
    }
  }

  /**
   * Hands what a green <b>release pipeline</b> published to {@link ReleaseJoin} — after {@link
   * #announceRun}, because "this build passed" is the more general statement of the two.
   *
   * <p><b>It is additional and never a replacement.</b> Every green run still announces itself
   * exactly as before; a declaration adds N events, it removes none. A run with no declaration —
   * every ordinary event pipeline — reaches this method with a null and does nothing.
   *
   * <p><b>Whether the platform hears about it is not decided here.</b> A green run says what it
   * published; {@link ReleaseJoin} says whether that was a release or a bootstrap replay restoring a
   * tag. This method's job ends at the key, and the key is where the two halves have to agree — see
   * {@link #releaseVersionOf}.
   *
   * <p><b>A declaration whose trigger carries no version publishes nothing, loudly.</b> The version
   * is not qits-ci's to invent: it belongs to the release the pipeline built, and the only place it
   * exists is the payload of the event that triggered the run. So a file declaring artifacts against
   * an event that carries neither a {@code version} nor a tag name is a file written for a trigger
   * that cannot feed it, and the honest answer is a WARN naming the run and the event rather than an
   * announcement with a guessed or blank version — which downstream would install.
   */
  private void announceRelease(CiRun run, Instant finishedAt, DeclaredRelease release) {
    if (release == null) {
      return;
    }
    String version = releaseVersionOf(run.triggerEventName, release.eventPayload());
    if (version == null) {
      LOG.warnf(
          "Run %s: %s declares %d artifact(s), but the %s event that triggered it carries neither"
              + " '%s' nor '%s' — nothing published",
          run.id,
          run.configPath,
          release.artifacts().size(),
          run.triggerEventName,
          VERSION_FIELD,
          TAG_NAME_FIELD);
      return;
    }
    releaseJoin.onGreenReleaseRun(
        new ReleaseJoin.Published(
            run.id,
            run.repoId,
            run.repoName,
            run.projectId,
            version,
            run.triggerEventName,
            causingEventId(run),
            finishedAt,
            release.artifacts()));
  }

  /**
   * The version a green release pipeline published under, taken from the event that triggered it, or
   * null when there is none to read.
   *
   * <p><b>Two events feed it and they spell it differently, which is why this is one method rather
   * than one field name.</b> An {@code SCMRelease} carries {@code version}. An {@code
   * SCMPublishTag} carries {@code tagName}, and that IS the version string: a release stamp is the
   * name of the tag the release push created, so a tag-triggered release pipeline and the {@code
   * SCMRelease} for the same release land on the same key. Both spellings had to be readable here
   * for {@link ReleaseJoin} to have anything to join — bootstrap-replay-plan.md's WP1 is what moves
   * the release recipes onto the tag event.
   *
   * <p>The payload is walked rather than bound, which is the trigger engine's rule and the same one
   * that keeps this path free of native-image reflection metadata. A non-string value is read as its
   * JSON literal exactly as a selection would read it, so a version that arrives as a number is
   * announced as the digits it was written with rather than refused.
   */
  private static String releaseVersionOf(String eventName, String payload) {
    return TAG_EVENT_NAME.equals(eventName) ? tagOf(payload) : versionOf(payload);
  }

  /** The triggering event's {@code version}, or null when there is none to read. */
  private static String versionOf(String payload) {
    JsonNode version =
        CiEventSelectionEvaluator.resolve(
            CiEventSelectionEvaluator.parsePayload(payload), VERSION_FIELD);
    if (version == null) {
      return null;
    }
    String text = CiEventSelectionEvaluator.asString(version);
    return text.isBlank() ? null : text;
  }

  /**
   * The step's own tail plus one bracketed line naming anything that is not "the script ran and
   * exited". The runner's output is already bounded to {@code outputMaxChars} as it arrived; {@link
   * #tail} stays over it as the guard that keeps that a property of this class rather than a promise
   * made elsewhere.
   */
  private String annotate(StepResult result, boolean wasCancelled) {
    String output = tail(result.output(), outputMaxChars);
    String note = note(result, wasCancelled);
    if (note == null) {
      return output;
    }
    return (output == null || output.isEmpty() ? "" : output + "\n") + note;
  }

  private static String note(StepResult result, boolean wasCancelled) {
    if (wasCancelled) {
      return "[step cancelled]";
    }
    if (result.timedOut()) {
      return "[step timed out]";
    }
    return switch (result.outcome()) {
      case OK -> null;
      case SHA_GONE -> "[the run's ci-daemon could not check out this commit]";
      case INIT_FAILED -> "[the run's ci-daemon could not prepare its worktree]";
      case NEVER_INITIALIZED -> "[the run's ci-daemon never reported its worktree done]";
      case LAUNCH_FAILED -> "[the run's lease could not start it]";
      case NEVER_STARTED -> "[the run's lease container never started its ci daemon]";
      case CONNECTION_LOST -> "[the connection to the run's lease container was lost]";
    };
  }

  /** How many runs are {@code QUEUED} right now. */
  public int queuedCount() {
    long queued = QuarkusTransaction.requiringNew().call(runs::countQueued);
    return (int) Math.min(Integer.MAX_VALUE, queued);
  }

  /**
   * One claimed run: the row, and the pipeline rebuilt from it — everything a driver needs to run it
   * through {@link #executeReserved}.
   */
  public record Reservation(CiRun run, EventRun request) {}

  /**
   * <b>A queued run, as its lease is asked for</b>: the row as it is now, and its pipeline rebuilt
   * from it — or empty when there is no lease to ask for, because the run is no longer {@code
   * QUEUED}, or because nothing can run it and it was settled on the way:
   *
   * <ul>
   *   <li>A row that is not an event run, or whose snapshot will not reconstruct, is settled {@code
   *       CANCELLED} ({@link #TRIGGER_RETIRED}/{@link #TRIGGER_UNREADABLE}) — one poison row costs
   *       one row. This was the runner reservation's job, when there was one.
   *   <li>A pipeline with a {@code docker: true} step is a {@code CONFIG_ERROR} (epic qits-1481): a
   *       slot has no docker socket and its image no docker CLI. The run is settled with {@link
   *       CiSlot#DOCKER_UNSUPPORTED} on the first such step and announced as a failure, so a release
   *       request's gate hears a verdict rather than waiting for one.
   * </ul>
   *
   * <p>Refused outright while this process is draining: a dying process asks for no lease.
   */
  public java.util.Optional<Reservation> leaseCandidate(String runId) {
    if (draining || stopping) {
      return java.util.Optional.empty();
    }
    CiRun run = QuarkusTransaction.requiringNew().call(() -> runs.findById(runId));
    if (run == null || run.status != CiRunStatus.QUEUED) {
      return java.util.Optional.empty();
    }
    if (!runnable(run)) {
      retireUnrunnable(run);
      return java.util.Optional.empty();
    }
    EventRun request;
    try {
      request = reconstructEventRun(run);
    } catch (RuntimeException unparseable) {
      LOG.errorf(
          unparseable,
          "CI run %s cannot be reconstructed from its own row (%s) — settling it CANCELLED/%s",
          run.id,
          run.configPath,
          TRIGGER_UNREADABLE);
      settleUnreadable(run);
      return java.util.Optional.empty();
    }
    if (needsDocker(request.trigger().pipeline())) {
      settleConfigError(run, request.trigger().pipeline(), CiSlot.DOCKER_UNSUPPORTED);
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(new Reservation(run, request));
  }

  /**
   * Settles a queued run whose pipeline cannot run at all as {@code CONFIG_ERROR}: the first step
   * that asks for what no slot has is {@code FAILED} with {@code why} as its output, every other step
   * not yet carried is {@code SKIPPED}, and the run's verdict is announced like any red run's.
   * Re-reads the status inside its write, so a run somebody cancelled meanwhile stays cancelled.
   */
  private void settleConfigError(CiRun run, CiPipeline pipeline, String why) {
    List<CiPipeline.CiStepDecl> declared = pipeline.steps();
    int offending = 0;
    for (int i = 0; i < declared.size(); i++) {
      if (declared.get(i).docker()) {
        offending = i;
        break;
      }
    }
    int failing = Math.max(offending, run.carriedStepCount());
    Instant finishedAt = Instant.now();
    CiRun settled;
    try {
      settled =
          QuarkusTransaction.requiringNew()
              .call(
                  () -> {
                    CiRun row = runs.findById(run.id);
                    if (row == null || row.status != CiRunStatus.QUEUED) {
                      return null;
                    }
                    for (int i = row.carriedStepCount(); i < declared.size(); i++) {
                      CiStep step = new CiStep();
                      step.id = Ids.newId().toString();
                      step.runId = row.id;
                      step.stepIndex = i;
                      step.image = stepImage(declared.get(i));
                      step.name = declared.get(i).name();
                      if (i == failing) {
                        step.status = CiStepStatus.FAILED;
                        step.exitCode = -1;
                        step.output = why;
                        step.startedAt = finishedAt;
                        step.finishedAt = finishedAt;
                      } else {
                        step.status = CiStepStatus.SKIPPED;
                      }
                      steps.persist(step);
                    }
                    row.status = CiRunStatus.CONFIG_ERROR;
                    row.startedAt = finishedAt;
                    row.finishedAt = finishedAt;
                    return row;
                  });
    } catch (RuntimeException e) {
      LOG.warnf(e, "CI run %s could not be settled CONFIG_ERROR — the next lease request tries again", run.id);
      return;
    }
    if (settled == null) {
      return;
    }
    LOG.warnf("CI run %s (%s@%s, %s) is a CONFIG_ERROR: %s", run.id, run.repoId, run.branch, run.configPath, why);
    closeWith(run.id);
    announceStatus(settled, CiRunStatus.CONFIG_ERROR, CiRunStatus.QUEUED, finishedAt);
    announceFailedRun(settled, finishedAt, CiRunStatus.CONFIG_ERROR);
  }

  /**
   * Records the run's lease on its row, with the launch its daemon will name — the launch id and the
   * subject of the token it dials as — and the daemon build its container downloads, so a successor
   * can take the run back (qits-1192). <b>Fails
   * closed</b>: answers false when the row is no longer {@code QUEUED}, and throws when the write
   * could not be made; either way the caller ends the lease it just asked for.
   */
  public boolean recordLease(
      String runId, UUID leaseId, String daemonId, String tokenSubject, String daemonVersion) {
    try {
      return QuarkusTransaction.requiringNew()
              .call(() -> runs.recordLease(runId, leaseId, daemonId, tokenSubject, daemonVersion))
          > 0;
    } catch (RuntimeException e) {
      throw new IllegalStateException(
          "the lease of run " + runId + " could not be recorded on its row: " + e.getMessage(), e);
    }
  }

  /**
   * Forgets a queued run's lease — one a previous process asked for, or one that ended before it was
   * granted — so a fresh one can be asked for. Only while the row is {@code QUEUED} and still names
   * {@code leaseId}; answers whether it did.
   */
  public boolean forgetLease(String runId, UUID leaseId) {
    return QuarkusTransaction.requiringNew().call(() -> runs.forgetLease(runId, leaseId)) > 0;
  }

  /**
   * <b>The run's lease reported {@code kills} out-of-memory kills</b> (qits-1818): recorded on the
   * row when it raises the count the row holds for that lease — only while the row still names
   * {@code leaseId}, and never lowered ({@link CiRunRepository#raiseOomKills}). Answers by how much
   * this reading raised the count, 0 when it raised nothing — which is what the caller notes on the
   * step in flight.
   */
  public long recordOomKills(String runId, UUID leaseId, long kills, String scope) {
    if (runId == null || leaseId == null || kills <= 0) {
      return 0;
    }
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              CiRun row = runs.findById(runId);
              if (row == null || !leaseId.equals(row.leaseId)) {
                return 0L;
              }
              Long seen = row.oomKills;
              if (seen != null && seen >= kills) {
                return 0L;
              }
              if (runs.raiseOomKills(runId, leaseId, seen, kills, scope) == 0) {
                return 0L;
              }
              return kills - (seen == null ? 0L : seen);
            });
  }

  /**
   * <b>A granted lease's run, claimed</b>: one conditional UPDATE from {@code QUEUED} to {@code
   * RUNNING} that writes the target it runs on, only while the row still names {@code leaseId} — so
   * an event and a reconcile racing for one grant are settled by the database, and a run cancelled
   * while it waited is never started. Answers the claimed row and its pipeline, or empty when there
   * was nothing to claim.
   */
  public java.util.Optional<Reservation> claimLeased(String runId, UUID leaseId, UUID targetId) {
    if (draining || stopping) {
      return java.util.Optional.empty();
    }
    Reservation claimed =
        QuarkusTransaction.requiringNew()
            .call(
                () -> {
                  if (runs.claimLeased(runId, leaseId, targetId, Instant.now()) == 0) {
                    return null;
                  }
                  CiRun row = runs.findById(runId);
                  runs.getEntityManager().refresh(row);
                  return new Reservation(row, reconstructEventRun(row));
                });
    if (claimed == null) {
      return java.util.Optional.empty();
    }
    CiRun run = claimed.run();
    LOG.infof("CI run %s claimed by its lease %s on target %s", run.id, leaseId, targetId);
    announceStatus(run, CiRunStatus.RUNNING, CiRunStatus.QUEUED, run.startedAt);
    return java.util.Optional.of(claimed);
  }

  /**
   * <b>The run's lease was granted again, on a target that is not the row's own</b> (qits-1829):
   * qits-system moves a {@code GRANTED} lease it holds back to {@code QUEUED} when the target
   * disconnects past a grace or its runner stops acting, and grants the same lease id again —
   * possibly elsewhere. Nothing about the run's driver moves: it keeps driving the run on the same
   * thread it always did, and the lease-start clock keeps counting from the original claim. All that is
   * stale is the row's own record of where it runs, so this is the one conditional UPDATE ({@link
   * CiRunRepository#regrantTarget}) that catches it up, while the row is still {@code RUNNING} on
   * this lease. A no-op — the target the row already names, or a stale report of a lease this run no
   * longer holds — writes and logs nothing.
   */
  public boolean regrantTarget(String runId, UUID leaseId, UUID targetId) {
    if (runId == null || leaseId == null || targetId == null) {
      return false;
    }
    boolean regranted =
        QuarkusTransaction.requiringNew().call(() -> runs.regrantTarget(runId, leaseId, targetId) > 0);
    if (regranted) {
      LOG.infof("CI run %s: its lease %s was granted again, now on target %s", runId, leaseId, targetId);
    }
    return regranted;
  }

  /**
   * Records the launch a run adopted with its held slot (epic qits-732) — the slot's daemon and the
   * subject of the run's own new token — so a successor can take the run back after a restart, as
   * {@link #recordLease} does for a lease the run asked for. Only while the row is {@code RUNNING} on
   * that lease. Best effort: answers whether it wrote.
   */
  public boolean recordContinuedLaunch(
      String runId, UUID leaseId, String daemonId, String tokenSubject) {
    try {
      return QuarkusTransaction.requiringNew()
          .call(
              () -> {
                CiRun row = runs.findById(runId);
                if (row == null
                    || row.status != CiRunStatus.RUNNING
                    || !leaseId.equals(row.leaseId)) {
                  return false;
                }
                row.inflightDaemonId = daemonId;
                row.inflightTokenSubject = tokenSubject;
                return true;
              });
    } catch (RuntimeException e) {
      LOG.warnf("CI run %s: its continued launch could not be recorded: %s", runId, e.getMessage());
      return false;
    }
  }

  /** Every run that holds a lease and is not finished — what the lease reconcile walks. */
  public List<CiRun> leasedRuns() {
    return QuarkusTransaction.requiringNew().call(runs::listLeased);
  }

  /** Every queued run that holds no lease yet — what the lease reconcile asks one for. */
  public List<String> queuedWithoutLease() {
    return QuarkusTransaction.requiringNew()
        .call(() -> runs.listQueuedOldestFirst().stream().filter(run -> run.leaseId == null).map(run -> run.id).toList());
  }

  /**
   * Every queued run, oldest first, lease or none — what the lease seam's queued sweep walks
   * (qits-3032), so a run whose lease request was lost is asked again without a restart.
   */
  public List<CiRun> queuedRuns() {
    return QuarkusTransaction.requiringNew().call(runs::listQueuedOldestFirst);
  }

  /** A run's row as it is now, or null — what the lease seam reads a run's lease off. */
  public CiRun runRow(String runId) {
    return QuarkusTransaction.requiringNew().call(() -> runs.findById(runId));
  }

  /**
   * Run a claimed run to its end, on the caller's thread — the lease's driver thread. Everything
   * after the claim is {@link #executeClaimed}'s.
   */
  public void executeReserved(Reservation reservation) {
    executeClaimed(reservation.run(), reservation.request());
  }

  /**
   * Whether any step declares {@code docker: true} — a {@code CONFIG_ERROR} since CI runs in slots
   * (see {@link #leaseCandidate}). {@code build: true} is not: every CI lease has the target's
   * builder.
   */
  static boolean needsDocker(CiPipeline pipeline) {
    for (CiPipeline.CiStepDecl step : pipeline.steps()) {
      if (step.docker()) {
        return true;
      }
    }
    return false;
  }

  /** Writes the daemon build this run pinned, once, when the first container is about to launch. */
  private void pinDaemonVersion(String runId, String daemonVersion) {
    QuarkusTransaction.requiringNew()
        .run(() -> runs.findById(runId).daemonVersion = daemonVersion);
  }

  /**
   * Records an accepted event trigger as a {@code QUEUED} run, or <b>null when this (event,
   * repository, trigger file) already has one</b>.
   *
   * <p>Both halves of that are here on purpose. The {@link CiRunRepository#alreadyTriggered} query is
   * the cheap one and catches the ordinary case — a redelivery, which the bus is allowed to do and
   * which a future catch-up feature will do deliberately. The caught constraint violation is the one
   * that matters: it is the guarantee, it holds across a race and a restart in a way no read-then-write
   * can, and reaching it is not an error to report but the answer to a question. Anything that is
   * <em>not</em> a unique violation is rethrown, because a run that failed to insert for some other
   * reason is a defect and must not look like a duplicate.
   *
   * <p>Both run in <b>one</b> {@code requiringNew} bracket, which they have to for two reasons: the
   * caller is the trigger worker and a worker thread has no request context, so an unwrapped read
   * has no session at all; and a check in its own transaction would be answering about a moment that
   * has already passed by the time the insert happens.
   */
  /** The event id as a cause, or null for one that is not a UUID — never a reason to drop a run. */
  private static UUID parseCause(String eventId) {
    if (eventId == null) {
      return null;
    }
    try {
      return UUID.fromString(eventId);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  /**
   * What one accept transaction did: the run it inserted, and the queued runs that transaction
   * superseded on the way.
   *
   * <p><b>The losers travel out of the transaction because the announcement cannot happen inside
   * it.</b> {@link #dedupe} settles them {@code CANCELLED} beside the insert, so they leave the
   * active listing at the accept — and a mirror is owed that departure exactly as it is owed the
   * arrival. Collecting them here is what lets {@link #announceAccepted} say so after the commit,
   * with no second query for rows this transaction already had in hand.
   *
   * <p>Built fresh inside {@link #insertEventRun} on every attempt, which it has to be: {@link
   * DbRetry#inNewTx} re-runs the whole body, and a list surviving a rolled-back attempt would
   * announce a cancellation the database never took.
   *
   * <p><b>{@code stillRunning} is the half the transaction could not settle</b>: other release
   * requests' gating builds of the same repository that were already {@code RUNNING} — see {@link
   * #supersedeOtherRequests}. A running build has a runner to reach, which is not a database
   * statement, so their ids travel out and {@link #cancelSupersededRunning} stops them after the
   * commit.
   */
  private record Accepted(CiRun run, List<CiRun> superseded, List<String> stillRunning) {}

  private CiRun acceptEventRun(EventRun request, CiStepRunner.HeldSlot held) {
    String configPath = request.trigger().configPath();
    // Computed BEFORE the insert bracket rather than inside it, and that placement is the whole of
    // how "the prediction never costs a run" is made true. It is a read against ci_step, so a broken
    // one throws a database exception — inside the insert's transaction that would poison the
    // session and roll the accepted run back, however carefully it was caught.
    String expected =
        predictedStepDurations(
            request.repo().repoId(), configPath, request.triggerConfig());
    // Resolved before the bracket for the same reason, and unlike the prediction it may REFUSE the
    // accept: a platform image whose digest could not be had is a run that would build against an
    // unknown tool — see pinStepImages. Throwing here, before a row exists, is what leaves the
    // event owed rather than recording a run nobody can say what it ran inside.
    String pins = StepImages.encode(pinStepImages(request.trigger().pipeline()));
    Accepted accepted;
    try {
      accepted =
          DbRetry.inNewTx(
              "event run accept",
              () -> insertEventRun(request, configPath, expected, pins, held),
              retryDeadline());
    } catch (RuntimeException e) {
      if (!isUniqueViolation(e)) {
        throw e;
      }
      LOG.infof(
          "Event %s reached %s in %s twice — the first run stands",
          request.eventId(), configPath, request.repo().display());
      return null;
    }
    if (accepted == null) {
      LOG.debugf(
          "Event %s already triggered %s in %s — no second run",
          request.eventId(), configPath, request.repo().display());
      return null;
    }
    announceAccepted(accepted);
    return accepted.run();
  }

  /**
   * Announces what the accept transaction did, after it has committed — the accepted run's own
   * status first, then every queued run it displaced.
   *
   * <p><b>The accepted run is announced with the status its row REALLY holds, not with {@code
   * QUEUED}.</b> That distinction is the whole of this method, and it is what keeps a superseded
   * arrival from being announced twice or wrongly. {@link #supersedeByVersion} can settle the run
   * being accepted — an out-of-order tag burst, where the row is inserted and beaten inside one
   * transaction — so it commits {@code CANCELLED} having never been {@code QUEUED} in any state any
   * reader could observe. Announcing {@code QUEUED} here on the strength of "we just accepted it"
   * would put a run into a mirror's listing that was over before the transaction ended, and nothing
   * afterwards would ever take it out again: no worker claims it, no terminal write happens, its row
   * is already final. The status is carried out of the transaction on the entity rather than re-read,
   * because the transaction that decided it is the one that has the answer.
   *
   * <p>{@code previousStatus} is null for both halves' own first announcement and {@code QUEUED} for
   * a displaced run, which really did sit in the listing before this accept took it out. {@code
   * occurredAt} is the row's own column either way: {@code createdAt} for a run that is queued,
   * {@code finishedAt} — the winner's acceptance instant, which is what {@link #dedupe} stamps — for
   * one that is settled.
   *
   * <p>Last, the superseded builds that were already {@code RUNNING} are stopped — after the
   * announcements, because {@link #cancel} announces their own terminal rows when it writes them.
   * The retry path ends here too, so a re-fire supersedes exactly as an event arrival does.
   */
  private void announceAccepted(Accepted accepted) {
    CiRun run = accepted.run();
    announceStatus(
        run,
        run.status,
        null,
        run.status == CiRunStatus.QUEUED
            ? run.createdAt
            : run.status == CiRunStatus.RUNNING ? run.startedAt : run.finishedAt);
    for (CiRun loser : accepted.superseded()) {
      announceStatus(loser, loser.status, CiRunStatus.QUEUED, loser.finishedAt);
    }
    cancelSupersededRunning(run, accepted.stillRunning());
  }

  /**
   * The whole bracket as one database-only unit: the check, the insert and the supersede, returning
   * the accepted run or null for one this event already triggered.
   *
   * <p><b>The row is built HERE rather than by the caller</b>, and that is what makes a second
   * attempt correct. A rolled-back attempt leaves its entity carrying whatever {@link
   * #supersedeByVersion} wrote on it — a run that lost to a queued tag is marked {@code FAILED} in
   * memory — so re-persisting that same instance against a database that has since changed would
   * commit a decision the second attempt never made. A fresh instance per attempt has no memory of
   * one.
   *
   * <p>Nothing in here is anything but a database statement, because {@link DbRetry#inNewTx} re-runs
   * the whole body. The trailing {@code flush} is the second half of that contract: it moves the
   * supersede's updates into the statement phase, where a lost connection is a certain no-commit.
   *
   * <p><b>The losers list is created here, per attempt</b>, and handed down to both supersedes to
   * fill. Same reasoning as the fresh entity above pointed at the announcement instead of at the
   * insert: a list carried in from outside would survive a rolled-back attempt and have this method
   * report a cancellation the database never took. See {@link Accepted}.
   */
  private Accepted insertEventRun(
      EventRun request,
      String configPath,
      String expectedStepDurations,
      String stepImages,
      CiStepRunner.HeldSlot held) {
    if (runs.alreadyTriggered(request.eventId(), request.repo().repoId(), configPath)) {
      return null;
    }
    List<CiRun> superseded = new ArrayList<>();
    List<String> stillRunning = new ArrayList<>();
    CiRun run = newRun(request.repo(), request.branch(), request.sha());
    run.triggerType = CiTriggerType.EVENT;
    run.configPath = configPath;
    run.triggerEventId = request.eventId();
    // The generic causation column gets the same value EXPLICITLY, because the ambient scope died
    // at the queue hop behind this call — CausationScope does not follow work, so the CausationStamp
    // listener would read null here and record a decision nobody made. An author-set value is what
    // the stamp yields to. Defensive parse: an id that is not a UUID costs the row its causation
    // edge and nothing else, the same trade CausingEvent.parentOf makes on the announce side.
    run.causationId = parseCause(request.eventId());
    run.triggerEventName = request.eventName();
    run.triggerEventOccurredAt = request.occurredAt();
    run.triggerEventPayload = request.payload();
    run.triggerConfig = request.triggerConfig();
    // Which archetype recipe that document was composed from — the repository's own at a revision,
    // or the one this qits-ci packages — all four null for a committed file, which is what most runs
    // are. Recorded and read by nothing
    // in this service: it is what a person or a client compares between two runs to see whether the
    // environment moved under them.
    archetypeOnto(run, request.archetype());
    run.releaseRequestId = releaseRequestOf(request);
    // The readable id beside it, under the same gate, and only when the UUID is there: a qualified id
    // with no key would be a name for nothing this service can address.
    run.releaseRequestQualifiedId =
        run.releaseRequestId == null
            ? null
            : releaseRequestField(request, RELEASE_REQUEST_QUALIFIED_ID_FIELD);
    // Which half of that release this is, read off the same gate that just read the id — see
    // phaseOf. Null whenever the id is null, which is every run that is no part of a release.
    run.phase = phaseOf(request, run.releaseRequestId);
    // The two ordering inputs, read here and nowhere else: what this run is worth, and what waits on
    // it. Accept time is the only moment they can be read — the payload is on the row afterwards,
    // but a queue that had to parse every candidate's payload on every scan would be paying the
    // ordering's cost per pass instead of per run.
    run.priority = priorityOf(request);
    run.downstreamRepos = downstreamReposOf(request);
    // Handed in already computed, and null far more often than not — see predictedStepDurations.
    run.expectedStepDurations = expectedStepDurations;
    // The toolchain this run is fixed to, resolved once outside this bracket and spent by every
    // step below — see pinStepImages and CiRun.stepImages.
    run.stepImages = stepImages;
    // A release run adopted into its request's held slot (epic qits-732) is RUNNING from its first
    // instant, on that lease and its target, pinned to the daemon its container already runs — never
    // QUEUED, so neither the ordering nor a lease request ever sees it.
    if (held != null && run.phase == CiRunPhase.RELEASE) {
      run.status = CiRunStatus.RUNNING;
      run.startedAt = Instant.now();
      run.leaseId = held.leaseId();
      run.targetId = held.targetId();
      run.daemonVersion = held.daemonVersion();
      run.continuedFromRunId = held.heldFromRunId();
    }
    runs.persist(run);
    runs.flush();
    supersedeByVersion(run, request, superseded);
    supersedeByCheckoutBranch(run, request, superseded);
    supersedeOtherRequests(run, superseded, stillRunning);
    runs.flush();
    return new Accepted(run, superseded, stillRunning);
  }

  /**
   * <b>One repository builds one release request at a time, and the newest accepted gating build
   * wins</b> (qits-552). Every other request's unfinished {@link CiRunPhase#RELEASE_REQUEST} run of
   * the same repository is superseded by {@code accepted}: a {@code QUEUED} one settled here, in the
   * accepting transaction, the way {@link #dedupe} settles one; a {@code RUNNING} one handed back in
   * {@code stillRunning} for {@link #cancelSupersededRunning} to stop after the commit.
   *
   * <p><b>Unlike the two collapses beside it, this one reaches running builds</b>, and the trade they
   * refuse is the right one here. Those collapse a burst of the <em>same</em> question, where the
   * running answer is still worth having; two requests' gating builds of one repository are two
   * different folds competing for one runner and one verdict slot, and the older one's answer is
   * about a fold qits-projects is no longer going to release ahead of the newer.
   *
   * <p><b>Keyed on the phase, never on a branch name.</b> {@link #phaseOf} is the one rule for what a
   * gating build is, so a {@code release/} prefix is not read anywhere. And four things are left
   * alone on purpose: {@link CiRunPhase#RELEASE} runs (a publish already won its request's gate and
   * must finish), runs with no phase, other repositories, and the <em>same</em> request's other runs
   * — those belong to the per-branch collapse and to {@link #cancelReleaseRequestRuns}.
   *
   * <p>Called for both ways a gating build enters the queue: {@link #insertEventRun} and {@link
   * #insertRetry}, so a retry of an older request's build is as new as a fresh fold and wins the
   * same way.
   */
  private void supersedeOtherRequests(
      CiRun accepted, List<CiRun> superseded, List<String> stillRunning) {
    if (accepted.phase != CiRunPhase.RELEASE_REQUEST
        || accepted.releaseRequestId == null
        || accepted.status != CiRunStatus.QUEUED) {
      return;
    }
    for (CiRun other :
        runs.listUnfinishedReleaseBuildsOfOtherRequests(
            accepted.repoId, accepted.releaseRequestId)) {
      LOG.infof(
          "Run %s for release request %s in %s supersedes %s %s of release request %s — one"
              + " release build per repository",
          accepted.id,
          requestName(accepted, accepted.releaseRequestId),
          accepted.repoId,
          other.status,
          other.id,
          requestName(other, other.releaseRequestId));
      if (other.status == CiRunStatus.QUEUED) {
        supersede(other, accepted, SUPERSEDED_BY_RELEASE_REQUEST);
        superseded.add(other);
      } else {
        stillRunning.add(other.id);
      }
    }
  }

  /**
   * Stops the {@code RUNNING} builds {@link #supersedeOtherRequests} could not settle in the
   * accepting transaction, through {@link #cancel} — so a build a runner holds is reached through it,
   * and every terminal row is announced by the arm that writes it.
   *
   * <p><b>Best effort, and never a reason to undo the accept.</b> The winner has committed; a loser
   * that finished in between is a 409 the outcome asked for already holds, so it is skipped
   * silently, and anything else is a WARN rather than a throw, which would hand the event back for a
   * redelivery the dedupe then refuses.
   */
  private void cancelSupersededRunning(CiRun winner, List<String> stillRunning) {
    for (String loserId : stillRunning) {
      try {
        cancel(loserId, SUPERSEDED_BY_RELEASE_REQUEST, winner.id);
      } catch (ConflictException | NotFoundException raced) {
        LOG.debugf(
            "CI run %s was already over when run %s superseded it", loserId, winner.id);
      } catch (RuntimeException e) {
        LOG.warnf(
            e, "CI run %s is superseded by run %s and could not be stopped", loserId, winner.id);
      }
    }
  }

  /**
   * <b>A burst of events naming one branch is one build, of the newest tip.</b> The checkout
   * feature's collapse: a trigger following the event's own branch gets one run per event, so N
   * re-folds of a release request in a burst would queue N builds behind one another where
   * only the newest matters.
   *
   * <p>It is modelled on the per-branch supersede the push intake used to do at accept, which
   * retired with that intake — the rules below are that one's, kept because the shape of the problem
   * did not go anywhere: what pushed a burst then is a re-fold now.
   *
   * <p><b>The {@code checkout != null} gate is correctness, not tidiness.</b> Without {@code
   * checkout:} every event run's branch is {@code main} by convention, so a branch-keyed collapse
   * would dedupe runs of <em>distinct events</em> that merely share the convention — which the
   * {@code (trigger_event_id, …)} contract forbids.
   *
   * <p>Accepted always wins, {@code QUEUED} rows only, convergence not minimality, and the
   * out-of-order-redelivery exposure that comes with all three. Called inside {@link
   * #acceptEventRun}'s transaction, after the flush, beside
   * {@link #supersedeByVersion} (the two cannot both fire: one is gated on {@code SCMPublishTag},
   * whose payload names no branch and therefore parses into no checkout).
   */
  private void supersedeByCheckoutBranch(
      CiRun accepted, EventRun request, List<CiRun> superseded) {
    if (request.trigger().checkout() == null) {
      return;
    }
    for (CiRun queued :
        runs.listQueuedEventRunsOnBranch(
            accepted.repoId,
            accepted.configPath,
            request.eventName(),
            accepted.branch,
            accepted.id)) {
      LOG.infof(
          "Run %s at %s@%s supersedes queued %s — a burst builds the newest tip only",
          accepted.id, accepted.repoId, accepted.branch, queued.id);
      dedupe(queued, accepted);
      superseded.add(queued);
    }
  }

  /**
   * <b>One push carrying many tags is one build, of the newest tag.</b> Every accepted tag-triggered
   * run collapses against the other queued runs of the same trigger file: the lower tag by {@link
   * VersionSort} is marked {@code DEDUPED}, which may be the run just accepted.
   *
   * <p>It is {@link #supersedeByCheckoutBranch}'s sibling, down to the columns it writes, and it
   * exists for a version of the same reason. A release push writes N tag refs and
   * the git host announces <b>every one of them</b> — deliberately, because {@code SCMPublishTag} is
   * a fact about the repository and qits-projects' backup consumer needs them all. So the collapse
   * cannot live in the publisher, and it lives here, in the consumer that turns a fact into work.
   *
   * <p><b>Best-effort by design, exactly like the checkout-branch supersede.</b> Only {@code QUEUED} rows are
   * touched: a lower tag whose run has already started keeps running, because cancelling a running
   * build to save the time it has already spent is a worse trade than letting it finish. What is
   * guaranteed is convergence, not minimality — N tags in one push leave one run to do.
   *
   * <p>Three things are deliberately left alone. A payload neither side can be read a tag out of
   * supersedes nothing, since "no tag" is not a lower version — it is a failure to compare, and a
   * failure to compare must not cancel a build. A tag equal to a queued one <em>does</em> supersede
   * it, because that is a tag that moved and the newer announcement is the current one, which is the
   * same rule the checkout-branch supersede applies to a re-fold. And a non-tag event never enters here
   * at all: no other event on this bus carries a field this can order by.
   *
   * <p><b>A row names what beat it at the time, so out-of-order tags leave a chain rather than a
   * star.</b> Only queued rows are candidates, so a run superseded three tags ago is no longer one —
   * its {@code supersededByRunId} keeps pointing at the run that beat it then, which is a true
   * statement about that moment and reaches the surviving run by following it. Rewriting the older
   * rows to name the latest winner would be tidier and would say something no thread ever decided.
   *
   * <p>Called inside {@link #acceptEventRun}'s transaction, after the flush, so a row it supersedes
   * and the row that superseded it commit together or not at all.
   */
  private void supersedeByVersion(CiRun accepted, EventRun request, List<CiRun> superseded) {
    if (!TAG_EVENT_NAME.equals(request.eventName())) {
      return;
    }
    String tag = tagOf(request.payload());
    if (tag == null) {
      return;
    }
    CiRun newer = null;
    String newerTag = null;
    for (CiRun queued :
        runs.listQueuedEventRuns(
            accepted.repoId, accepted.configPath, TAG_EVENT_NAME, accepted.id)) {
      String queuedTag = tagOf(queued.triggerEventPayload);
      if (queuedTag == null) {
        continue;
      }
      if (VersionSort.compare(tag, queuedTag) >= 0) {
        dedupe(queued, accepted);
        superseded.add(queued);
      } else if (newerTag == null || VersionSort.compare(queuedTag, newerTag) > 0) {
        newer = queued;
        newerTag = queuedTag;
      }
    }
    if (newer != null) {
      // The push's tags arrived out of order and this one is not the newest. Its row stays as the
      // record that the tag was announced; a runner's reservation reads the status back and passes over it,
      // which is the same path a cancellation of a queued run takes.
      LOG.infof(
          "Tag %s in %s is older than queued %s — run %s stands for %s",
          tag, accepted.repoId, newerTag, newer.id, accepted.configPath);
      dedupe(accepted, newer);
    }
  }

  /**
   * Marks one queued run superseded by another. The idiom every supersede writes, spelled once.
   *
   * <p><b>{@code CANCELLED}, not {@code FAILED}.</b> The row used to settle red, and the word was
   * wrong in the only place a word matters — a reader's. A superseded run answered no question and
   * published no verdict: it is bookkeeping about the queue, exactly the statement {@link
   * CiRunStatus#CANCELLED} already exists to make, and {@code cancellationReason = }{@link #DEDUPED}
   * is what separates it from the two cancellations a person asks for. Settling it red made every
   * re-fold of a release request look like a build that broke, in {@code GET /ci/api/runs/finished}
   * and in the SPA, and false alarms are what got this changed.
   *
   * <p><b>Nothing downstream reads it as a new failure class</b>, because nothing downstream reads
   * it at all: a deduped row is written here, at accept time, inside the accepting transaction, and
   * never reaches {@link #announceRun} or {@link #announceFailedRun}. It published no {@code
   * BuildFailed} before this change and publishes none after, so qits-projects' build gate — which
   * matches verdicts on {@code (repoId, commitSha)} — sees exactly what it saw. The status is a read
   * surface, and this is a correction to what that surface says.
   *
   * <p><b>It does reach {@link #announceStatus}, and that is the same sentence rather than an
   * exception to it.</b> A deduped row is not a verdict, so it says nothing about its commit; it IS
   * a row that was in the active listing and is not any more, so it says exactly that much about
   * itself. The announcement is made by {@link #announceAccepted} after the accepting transaction
   * commits — never from in here, which runs inside it — so a mirror is told about a cancellation
   * the database has really taken.
   *
   * <p>The other columns are unchanged and load-bearing: {@code finishedAt} is the winner's
   * acceptance rather than {@code now}, so the row is finished at the moment it was beaten; {@code
   * supersededByRunId} is the link a reader follows to the run that stands. And {@code CANCELLED} is
   * terminal, so the row leaves the active list and appears in the finished one exactly as before —
   * {@code CiRunRepository.listFinished} names the two ACTIVE statuses rather than the terminal ones,
   * for that reason.
   */
  private static void dedupe(CiRun loser, CiRun winner) {
    supersede(loser, winner, DEDUPED);
  }

  /**
   * {@link #dedupe}'s columns with the reason as a parameter — {@link
   * #SUPERSEDED_BY_RELEASE_REQUEST} for {@link #supersedeOtherRequests}, which settles a queued run
   * exactly as the collapses do and differs only in why.
   */
  private static void supersede(CiRun loser, CiRun winner, String reason) {
    loser.status = CiRunStatus.CANCELLED;
    loser.finishedAt = winner.createdAt;
    loser.cancellationReason = reason;
    loser.supersededByRunId = winner.id;
  }

  /**
   * The release request this event run serves, or null when it serves none.
   *
   * <p><b>Gated on the event NAME</b>, the way {@link #supersedeByVersion} is gated on the tag
   * event's. A {@code releaseRequestId} elsewhere on the bus would be some other context's word,
   * and a provenance column that reads any field of any payload is one that eventually records
   * something nobody meant.
   *
   * <p><b>Two names now, and the second one is the whole of the phase feature's intake.</b> {@link
   * #RELEASE_REQUEST_EVENT_NAME} was the QA half and is still it; {@link
   * ReleaseJoin#RELEASE_EVENT_NAME} is the publish half, which qits-projects grew the same {@code
   * releaseRequestId} field on so that a release can say which request it came out of. Same field,
   * same length rule, same blank rule, same "too long is recorded as none" — one seam reading one
   * name, rather than a second reader that would drift from this one. It is this method's gate and
   * NOT any condition on {@link CiRun#configPath} that decides both the column and {@link
   * #phaseOf}, and that is deliberate: a phase is a fact about which event caused the run, so a run
   * from a repository's own {@code ci-event-*.yml} gets it exactly as a run composed from {@code
   * release.yml} does. That decoupling is what let the file migration finish on its own schedule —
   * it did, on 2026-09-17, and this rule is why nothing here had to move with it.
   *
   * <p>Walked rather than bound, the trigger engine's rule and the one that keeps this path free of
   * native-image reflection metadata. A value too long for the column is recorded as <b>none</b>
   * rather than truncated or thrown: the run is the point and a payload that cannot name a request
   * within 255 characters is not naming one this platform issued.
   */
  private static String releaseRequestOf(EventRun request) {
    return releaseRequestField(request, RELEASE_REQUEST_ID_FIELD);
  }

  /**
   * One string field of a release-request event's payload, under {@link #releaseRequestOf}'s gate
   * and rules: blank or too long is none.
   */
  private static String releaseRequestField(EventRun request, String field) {
    if (!namesAReleaseRequest(request)) {
      return null;
    }
    JsonNode id =
        CiEventSelectionEvaluator.resolve(
            CiEventSelectionEvaluator.parsePayload(request.payload()), field);
    if (id == null) {
      return null;
    }
    String text = CiEventSelectionEvaluator.asString(id);
    if (text.isBlank()) {
      return null;
    }
    if (text.length() > MAX_RELEASE_REQUEST_ID_LENGTH) {
      LOG.warnf(
          "Event %s (%s) names a '%s' of %d characters — too long to record, the run keeps none",
          request.eventId(), request.eventName(), field, text.length());
      return null;
    }
    return text;
  }

  /** The two event names that name a release request: the QA half's and the publish half's. */
  private static boolean namesAReleaseRequest(EventRun request) {
    return RELEASE_REQUEST_EVENT_NAME.equals(request.eventName())
        || ReleaseJoin.RELEASE_EVENT_NAME.equals(request.eventName());
  }

  /**
   * Which phase of a release pipeline this run is, or null when it is no part of one.
   *
   * <p><b>The trigger event's NAME decides it, and nothing else does.</b> {@code
   * ReleaseRequestChanged} is P1, the QA half; {@code SCMRelease} is P2, the publish half. No
   * condition on {@link CiRun#configPath} appears here or anywhere else, which is the point of the
   * feature rather than an implementation detail of it: the release request in qits-projects is the
   * pipeline, a phase is which event of that request caused this run, and a repository's choice of
   * trigger file has nothing to say about it.
   *
   * <p><b>No id means no phase, silently.</b> {@code releaseRequestId} is handed in already read by
   * {@link #releaseRequestOf}, so the two cannot disagree about what the payload said, and an event
   * that names no request produces a row written exactly as it was written before this column
   * existed — no phase, no WARN, no error. That arm is the <em>live traffic</em>: every {@code
   * SCMRelease} published before qits-projects shipped the field takes it, and a warning here would
   * be a line per release of every repository on the platform, forever, about the ordinary case.
   * Null is permanent for a second reason too — a dependency-bump run is not part of a release and
   * never will be.
   */
  private static CiRunPhase phaseOf(EventRun request, String releaseRequestId) {
    if (releaseRequestId == null) {
      return null;
    }
    if (RELEASE_REQUEST_EVENT_NAME.equals(request.eventName())) {
      return CiRunPhase.RELEASE_REQUEST;
    }
    if (ReleaseJoin.RELEASE_EVENT_NAME.equals(request.eventName())) {
      return CiRunPhase.RELEASE;
    }
    return null;
  }

  /**
   * What the triggering event said this run's work is worth, or null when it said nothing.
   *
   * <p><b>Gated on the two event names that carry the field</b>, {@link
   * #RELEASE_REQUEST_EVENT_NAME} and {@link ReleaseJoin#RELEASE_EVENT_NAME} — {@link
   * #releaseRequestOf}'s rule with one more name in it, for its reason exactly: a {@code priority}
   * elsewhere on the bus is some other context's word about some other thing, and a column that
   * reads any field of any payload eventually records something nobody meant.
   *
   * <p><b>Nothing here judges the VALUE</b>, which is {@code ReleaseJoin.priorityToRecord}'s stance
   * carried onto this row: there is no enum, no accepted-word list, and an unknown priority is
   * recorded verbatim — {@link CiRunOrdering} is where a word becomes a rank, and an unrecognised
   * one is ranked in the middle rather than refused. The one rule is the column's own width, and it
   * is {@link #MAX_RELEASE_REQUEST_ID_LENGTH}'s rule verbatim: <b>recorded as none, with a WARN,
   * rather than truncated or thrown</b>. The run is the point, and a payload that cannot name a
   * priority within {@link #MAX_PRIORITY_LENGTH} characters is not naming one this platform issued.
   *
   * <p>Walked rather than bound, like every other payload read on this path, and for the
   * native-image reason {@code EventWireReflection}'s javadoc states.
   */
  private static String priorityOf(EventRun request) {
    if (!RELEASE_REQUEST_EVENT_NAME.equals(request.eventName())
        && !ReleaseJoin.RELEASE_EVENT_NAME.equals(request.eventName())) {
      return null;
    }
    JsonNode priority =
        CiEventSelectionEvaluator.resolve(
            CiEventSelectionEvaluator.parsePayload(request.payload()), PRIORITY_FIELD);
    if (priority == null) {
      return null;
    }
    String text = CiEventSelectionEvaluator.asString(priority);
    if (text.isBlank()) {
      return null;
    }
    if (text.length() > MAX_PRIORITY_LENGTH) {
      LOG.warnf(
          "Event %s (%s) names a '%s' of %d characters — too long to record, the run keeps none",
          request.eventId(), request.eventName(), PRIORITY_FIELD, text.length());
      return null;
    }
    return text;
  }

  /**
   * The repositories qits-projects named as downstream of this run's repository, as the canonical
   * JSON array text it arrived as, or null when the event named none.
   *
   * <p><b>Gated on {@link #RELEASE_REQUEST_EVENT_NAME} alone</b>, unlike {@link #priorityOf}: it is
   * the only event that carries a closure. {@code SCMRelease} deliberately does not — a release run
   * already ranks ahead of every release-request run categorically, so sequencing releases among
   * themselves would buy an ordering nothing has asked for, and the field can be added there later
   * at no migration cost.
   *
   * <p><b>An absent field, a null and a non-array are all null, silently.</b> No WARN: absent is the
   * ordinary value for as long as qits-projects has not shipped the enrichment (and for every
   * deployment of it that cannot reach qits-maintenance), so warning here would be a line per
   * release request forever — the same argument the trigger listing's DEBUG makes one section over.
   *
   * <p>The array is stored <b>verbatim</b> rather than validated element by element. The names are
   * another context's words, matched against {@link CiRun#repoName} as strings and against nothing
   * else, and they reach no filesystem path, no URL and no argv — so there is nothing here for
   * {@code CiIdentifiers} to protect. What a nonsense element costs is one edge that matches no
   * queued run, which is what "unknown means unconstrained" already covers.
   */
  private static String downstreamReposOf(EventRun request) {
    if (!RELEASE_REQUEST_EVENT_NAME.equals(request.eventName())) {
      return null;
    }
    JsonNode downstream =
        CiEventSelectionEvaluator.resolve(
            CiEventSelectionEvaluator.parsePayload(request.payload()),
            RELEASE_REQUEST_DOWNSTREAM_FIELD);
    if (downstream == null || !downstream.isArray()) {
      return null;
    }
    return downstream.toString();
  }

  /**
   * How long this run's steps are expected to take, as the column text {@link
   * ExpectedStepDurations} writes, or null when there is nothing to say.
   *
   * <p><b>It is a convenience and it is treated like one, which is the only rule here that matters.</b>
   * Everything below is wrapped: an unparseable trigger config, a database that answers the sample
   * query with an exception, an arithmetic surprise — all of it is one WARN and no prediction, and
   * the run is accepted exactly as it would have been before this method existed. A prediction that
   * cost a build would be worse than no prediction in every direction, and the only way to make that
   * true rather than intended is to catch here and hand the caller a value it does not have to think
   * about.
   *
   * <p><b>The whole run's prediction is all-or-nothing.</b> A pipeline where step 2 has history and
   * step 3 does not is a pipeline that CHANGED — it grew a step, or a step changed image — and a
   * partial answer would draw a progress bar whose remaining segment is a guess pretending to be a
   * measurement. So one step with no sample is no prediction for the run, and the next successful
   * run of the new shape is what starts predicting it again. Same for a pipeline declaring no steps
   * at all: nothing to draw.
   *
   * <p><b>The parse is of the SNAPSHOT and the image is the RESOLVED one.</b> The trigger file on
   * the row is what this run will execute, and {@link #stepImage} is the reference its containers
   * will really be started from and the one {@code ci_step.image} records — so asking history about
   * the resolved reference is asking about the same rows the run is about to write.
   *
   * <p>The read runs in its own transaction because the callers stand on threads that have none: the
   * trigger worker has no request context at all, and a retry arrives on a request thread on the way
   * to the queue. Its own bracket also means it commits and releases before the insert opens.
   */
  private String predictedStepDurations(String repoId, String configPath, String triggerConfig) {
    if (triggerConfig == null) {
      return null;
    }
    try {
      return QuarkusTransaction.requiringNew()
          .call(() -> predictFromHistory(repoId, configPath, triggerConfig));
    } catch (Exception e) {
      LOG.warnf(
          e,
          "Could not predict step durations for %s in %s — the run is accepted without one",
          configPath,
          repoId);
      return null;
    }
  }

  /**
   * {@link #predictedStepDurations}' body, inside a transaction and free to throw.
   *
   * <p>A snapshot parse ({@link CiEventTriggerParser#parseSnapshot}) rather than a file-read one:
   * the text is a stored document on its way onto a row, and a prediction is a convenience that must
   * never cost a run — the standing rule this whole path is written to.
   */
  private String predictFromHistory(String repoId, String configPath, String triggerConfig) {
    List<CiPipeline.CiStepDecl> declared =
        triggerParser
            .parseSnapshot(configPath, triggerConfig, "The run being accepted for " + repoId)
            .pipeline()
            .steps();
    List<Long> millis = new ArrayList<>(declared.size());
    for (int index = 0; index < declared.size(); index++) {
      String image = stepImage(declared.get(index));
      if (image == null || image.isBlank()) {
        return null;
      }
      OptionalDouble seconds =
          steps.percentileSuccessfulDurationSeconds(
              repoId, configPath, index, image, DURATION_PERCENTILE, DURATION_SAMPLE_SIZE);
      if (seconds.isEmpty()) {
        return null;
      }
      // Rounded UP, and never below one millisecond: a step really does take some time, and a zero
      // would be a segment of no width that a client cannot draw and would read as "already done".
      millis.add(Math.max(1L, (long) Math.ceil(seconds.getAsDouble() * 1000.0)));
    }
    return ExpectedStepDurations.encode(millis);
  }

  /**
   * The tag an {@code SCMPublishTag} payload announces, or null when there is none to read — an
   * unparseable payload, a missing field, or a blank one. Walked rather than bound, the same rule
   * {@link #versionOf} follows and for the same native-image reason.
   */
  private static String tagOf(String payload) {
    JsonNode tag =
        CiEventSelectionEvaluator.resolve(
            CiEventSelectionEvaluator.parsePayload(payload), TAG_NAME_FIELD);
    if (tag == null) {
      return null;
    }
    String text = CiEventSelectionEvaluator.asString(tag);
    return text.isBlank() ? null : text;
  }

  /**
   * Whether a failed insert was the unique constraint rather than something else. Walked rather than
   * matched on a message: the exception a Panache persist wraps a constraint violation in depends on
   * the transaction boundary that flushed it, so the cause chain is the only stable place to look.
   */
  private static boolean isUniqueViolation(Throwable e) {
    for (Throwable cause = e; cause != null; cause = cause.getCause()) {
      if (cause instanceof ConstraintViolationException
          || cause instanceof SQLIntegrityConstraintViolationException) {
        return true;
      }
      if (cause.getCause() == cause) {
        break;
      }
    }
    return false;
  }

  /**
   * A newly accepted run. Always {@code QUEUED}, never finished, and pinning no daemon: this class
   * writes exactly one kind of row now, and every state after it is a transition the worker makes.
   */
  private static CiRun newRun(CiRepoRef repo, String branch, String sha) {
    CiRun run = new CiRun();
    run.id = Ids.newId().toString();
    run.repoId = repo.repoId();
    // Null when the candidate carries no public coordinate — the row then reads exactly as every
    // row recorded before this campaign, and every URL built from it is the id-addressed one.
    run.projectId = repo.projectId();
    run.repoName = repo.name();
    run.branch = branch;
    run.commitSha = sha;
    run.status = CiRunStatus.QUEUED;
    run.createdAt = Instant.now();
    return run;
  }

  /**
   * Writes one step row. Every row this class writes is already in a terminal state.
   *
   * <p><b>A transient database failure is waited out, not recorded</b> (qits-2163). On 2026-11-12 a
   * postgres recreate failed one commit, and a publish step that had run was recorded {@code
   * [the step could not be executed: … ARJUNA016053: Could not commit transaction.]} — a red about a
   * build nobody judged. So the write is asked again with backoff ({@link #recordPatiently}) for up
   * to {@code qits.ci.step-record-retry-deadline}.
   *
   * <p><b>Asking again is safe because the write is made idempotent here.</b> A commit failure is
   * the one round trip {@link DbRetry#inNewTx} will not repeat — the row may be in the database with
   * the answer lost — so every attempt first looks for the row it would write: one step index has
   * one row ({@code runSteps} writes each index once, the remainder loop only past it), and a row
   * already there is the earlier attempt's, carrying these same values. The flush moves every
   * statement failure into the body, so what is left for the commit is the commit.
   */
  private void insertStep(
      String runId,
      int stepIndex,
      String image,
      String name,
      CiStepStatus status,
      Integer exitCode,
      String output,
      Instant startedAt,
      Instant finishedAt) {
    recordPatiently(
        runId,
        "Recording step " + stepIndex + " of CI run " + runId,
        () ->
            QuarkusTransaction.requiringNew()
                .run(
                    () -> {
                      if (steps.count("runId = ?1 and stepIndex = ?2", runId, stepIndex) > 0) {
                        return;
                      }
                      CiStep step = new CiStep();
                      step.id = Ids.newId().toString();
                      step.runId = runId;
                      step.stepIndex = stepIndex;
                      step.image = image;
                      step.name = name;
                      step.status = status;
                      step.exitCode = exitCode;
                      step.output = output;
                      step.startedAt = startedAt;
                      step.finishedAt = finishedAt;
                      steps.persist(step);
                      steps.flush();
                      StepWriteFault fault = stepWriteFault.get();
                      if (fault != null) {
                        fault.strike(stepIndex);
                      }
                    }));
  }

  /**
   * Runs {@code write}, asking again while it fails for a {@link #transientDatabaseFailure} and
   * {@code qits.ci.step-record-retry-deadline} has not passed (qits-2163). Waits 0.5 s, doubling to
   * 15 s. The last failure is rethrown as it arrived, so a caller that classifies it sees what a
   * single attempt would have thrown. {@code write} must be idempotent: a commit that failed may
   * have committed.
   *
   * <p><b>The patience is spent once per run.</b> A write of {@code runId} that waited the whole
   * deadline out marks the run ({@link #recordsGaveUp}), and its later writes — the fallback row,
   * the remaining {@code SKIPPED} rows — are tried once each instead of each waiting it out again,
   * until one of them lands and the mark is lifted.
   */
  private void recordPatiently(String runId, String what, Runnable write) {
    boolean gaveUp = recordsGaveUp.contains(runId);
    long expiry = System.nanoTime() + (gaveUp ? 0 : stepRecordRetryDeadline.toNanos());
    long pauseMillis = 500;
    for (int attempt = 1; ; attempt++) {
      try {
        write.run();
        if (attempt > 1 || gaveUp) {
          LOG.infof("%s succeeded on attempt %d — the database came back", what, attempt);
        }
        recordsGaveUp.remove(runId);
        return;
      } catch (RuntimeException e) {
        long left = expiry - System.nanoTime();
        if (!transientDatabaseFailure(e)) {
          throw e;
        }
        if (left <= 0 || Thread.currentThread().isInterrupted()) {
          if (recordsGaveUp.add(runId)) {
            LOG.warnf(
                "%s: the database did not answer within %s — CI run %s's later writes are tried"
                    + " once each until one lands",
                what, stepRecordRetryDeadline, runId);
          }
          throw e;
        }
        LOG.warnf(
            "%s failed on the database (attempt %d): %s — asking again within %s",
            what, attempt, e.getMessage(), stepRecordRetryDeadline);
        try {
          Thread.sleep(Math.min(pauseMillis, Math.max(1, left / 1_000_000)));
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw e;
        }
        pauseMillis = Math.min(pauseMillis * 2, 15_000);
      }
    }
  }

  /**
   * Whether a failure is the database being briefly gone rather than the statement being wrong
   * (qits-2163): {@link DbRetry#isConnectionFailure} (SQLState {@code 08xxx}, a terminated backend,
   * the pool's acquisition timeout), or the transaction manager refusing a commit ({@code
   * RollbackException}, {@code ARJUNA016053}) with no constraint violation or other statement
   * failure under it. The commit arm is the one {@link DbRetry} deliberately does not retry,
   * because the write may have landed; a caller of this must therefore write idempotently.
   */
  static boolean transientDatabaseFailure(Throwable thrown) {
    if (thrown == null) {
      return false;
    }
    if (DbRetry.isConnectionFailure(thrown)) {
      return true;
    }
    boolean commitRefused = false;
    int depth = 0;
    for (Throwable cause = thrown; cause != null && depth < 30; cause = cause.getCause(), depth++) {
      if (cause instanceof ConstraintViolationException
          || cause instanceof SQLIntegrityConstraintViolationException
          || cause instanceof java.sql.SQLException) {
        return false;
      }
      if (cause instanceof jakarta.transaction.RollbackException
          || cause instanceof jakarta.transaction.HeuristicMixedException
          || cause instanceof jakarta.transaction.HeuristicRollbackException
          || (cause.getMessage() != null && cause.getMessage().contains("ARJUNA016053"))) {
        commitRefused = true;
      }
      if (cause.getCause() == cause) {
        break;
      }
    }
    return commitRefused;
  }

  /**
   * A suite's stand-in for a database that fails a step-record write — see {@link
   * #failStepWrites}. Thrown from inside the write's transaction, after its flush, so the attempt
   * rolls back exactly as a refused commit leaves it.
   */
  static final class StepWriteFault {
    private final int stepIndex;
    private final java.util.concurrent.atomic.AtomicInteger left;
    private final java.util.function.Supplier<RuntimeException> failure;

    StepWriteFault(int stepIndex, int times, java.util.function.Supplier<RuntimeException> failure) {
      this.stepIndex = stepIndex;
      this.left = new java.util.concurrent.atomic.AtomicInteger(times);
      this.failure = failure;
    }

    void strike(int index) {
      if ((stepIndex < 0 || index == stepIndex) && left.getAndUpdate(n -> n > 0 ? n - 1 : n) > 0) {
        throw failure.get();
      }
    }
  }

  /**
   * The suites' handle on a failing step-record write: the next {@code times} writes of {@code
   * stepIndex}'s row — or of any step's, for a negative index; a launch's record counts as its
   * step's — throw {@code failure}. {@code times} of {@link Integer#MAX_VALUE} is a database
   * that does not come back. Null-safe to clear with {@link #clearStepWriteFaults}.
   */
  void failStepWrites(
      int stepIndex, int times, java.util.function.Supplier<RuntimeException> failure) {
    stepWriteFault.set(new StepWriteFault(stepIndex, times, failure));
  }

  void clearStepWriteFaults() {
    stepWriteFault.set(null);
  }

  /**
   * Deletes the step rows a run that starts over had written, and keeps the ones it carried over
   * from the run it retries (qits-1222): those were never this run's executions, and a run that
   * starts over starts at the first step after them, exactly as its first attempt did.
   */
  private void deleteExecutedSteps(CiRun run) {
    steps.delete("runId = ?1 and stepIndex >= ?2", run.id, run.carriedStepCount());
  }

  /**
   * Moves a run's non-terminal steps to terminal states (RUNNING ⇒ FAILED, PENDING ⇒ SKIPPED).
   *
   * <p>Nothing this class writes is ever non-terminal any more, so this only ever finds <b>legacy</b>
   * rows — steps persisted upfront by a version of this service that predates persist-at-finish. It
   * stays for exactly that, and for the startup sweep that is its only remaining caller of substance.
   */
  private void failIncompleteSteps(String runId) {
    for (CiStep step : steps.listByRunIdOrdered(runId)) {
      if (step.status == CiStepStatus.RUNNING) {
        step.status = CiStepStatus.FAILED;
      } else if (step.status == CiStepStatus.PENDING) {
        step.status = CiStepStatus.SKIPPED;
      }
    }
  }

  /**
   * Writes the run's terminal row and hands back the instant it stamped, which is the one thing
   * about a finished run that is not already in the caller's hand — {@link RunAnnouncer} needs it,
   * and taking it from the transaction that wrote it is what keeps the row and the event agreeing
   * on when the run ended.
   */
  private Instant finishRun(String runId, CiRunStatus status) {
    Instant finishedAt = Instant.now();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              CiRun run = runs.findById(runId);
              run.status = status;
              run.finishedAt = finishedAt;
              clearInFlight(run);
            });
    return finishedAt;
  }

  /** Removes a run that turned out to describe a commit that no longer exists. */
  private void discardRun(String runId) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              steps.delete("runId = ?1", runId);
              reports.deleteForRun(runId);
              runs.deleteById(runId);
            });
  }

  /**
   * Stop a run that has not finished. A {@code RUNNING} one is flagged and its in-flight step's
   * container is asked to die; this returns as soon as both are done, which is well before the run
   * is actually finished — the caller answers 202.
   *
   * <p>A {@code QUEUED} one is <b>finished here</b>, {@code CANCELLED}, without a runner ever picking
   * it up. There is no container to ask and no step to stop, so the row is the whole of the
   * cancellation; a runner's reservation then finds a row that is no longer queued and passes over
   * it. That is the queue-visible form of what this class did before, when a cancellation
   * arriving before the first step tore the launch down instead.
   *
   * <p>The flag is raised in <b>both</b> cases and on purpose. Cancel runs on the request thread and
   * the claim on a runner's socket; if the runner won the race and turned the row {@code RUNNING}
   * between the read and the write, the flag is what stops the run before its first container — so
   * neither thread has to win for the answer to be right.
   *
   * <p><b>A {@code RUNNING} row no worker of this process owns is settled here, in one write.</b>
   * That row is what a dead predecessor leaves: its worker went with its container, so
   * {@link CiStepRunner#cancel} would ask nothing of nobody and nothing would ever write the
   * terminal row. So the incomplete steps are failed and the run is finished {@code CANCELLED} with
   * the caller's reason, and the runner is not called at all. Measured 2026-08-23, when a
   * start-first successor swept and the dying predecessor then claimed a queued row: the survivor
   * had to be flipped by hand in SQL, because cancel only ever recorded a reason on it.
   *
   * <p>Cancelling anything already terminal is a 409 rather than a quiet success: a finished run has
   * nothing to stop, and telling the caller it does would be a lie it cannot check.
   *
   * <p><b>Two of the three arms write a terminal row and both announce it</b> through {@link
   * #announceStatus}, after their own write commits — the {@code QUEUED} one and the ownerless
   * {@code RUNNING} one. The third writes only a reason: the run is still going and the worker that
   * owns it settles it through {@link #settleUnexpectedly} or the step loop, which is where its
   * terminal announcement is made. So the run announces exactly once for exactly the write that
   * finished it, and never for the request that asked. That the announcement happens at all is the
   * difference between this port and the verdict ones: a cancellation is not a statement about the
   * commit, and it is very much a statement about the listing the run has just left.
   */
  public void cancel(String runId) {
    cancel(runId, null);
  }

  public void cancel(String runId, String requestedReason) {
    cancel(runId, requestedReason, null);
  }

  /**
   * {@link #cancel(String, String)}, recording which run took this one's place — null for every
   * cancellation somebody asked for, the winner's id for {@link #cancelSupersededRunning}'s. Written
   * by all three arms, so a superseded run links to its successor whichever arm settled it.
   */
  private void cancel(String runId, String requestedReason, String supersededBy) {
    String reason = cancellationReason(requestedReason);
    CiRun run = requireRun(runId);
    if (run.status != CiRunStatus.RUNNING && run.status != CiRunStatus.QUEUED) {
      throw new ConflictException(
          "CI run " + runId + " is not running (" + run.status + ") — nothing to cancel");
    }
    cancelled.add(runId);
    // Both writes are held through a short outage: this runs on the request thread, outside any
    // transaction of its own, and each body is nothing but statements — the flag above and the
    // runner below are outside the retry precisely because they are not.
    // The settled row rather than a boolean, so the announcement below can carry the timestamp and
    // the coordinates the transaction itself wrote. Null is "it was no longer QUEUED", which is the
    // ordinary race and not a settlement.
    CiRun neverStarted =
        DbRetry.inNewTx(
            "cancel a queued run",
            () -> {
              CiRun current = runs.findById(runId);
              if (current == null || current.status != CiRunStatus.QUEUED) {
                return null;
              }
              current.status = CiRunStatus.CANCELLED;
              current.finishedAt = Instant.now();
              current.cancellationReason = reason;
              current.supersededByRunId = supersededBy;
              runs.flush();
              return current;
            },
            retryDeadline());
    if (neverStarted != null) {
      LOG.infof("CI run %s cancelled on request before it started (%s)", runId, reason);
      announceStatus(
          neverStarted, CiRunStatus.CANCELLED, CiRunStatus.QUEUED, neverStarted.finishedAt);
      // The lease it may have been asked, and its token, are given back.
      closeWith(runId);
      return;
    }
    // The seam that owns this run, decided by whether a driver of this process holds it: a lease's
    // run is its driver's from the claim to the close, so a cancellation between two of its steps
    // still reaches it.
    CiStepRunner owner = stepRunnerFor(requireRun(runId));
    if (!owner.owns(runId)) {
      // Nobody here is running it, so there is nothing to ask to stop and nothing that will ever
      // write the terminal row. Settle it in one write instead of recording a reason on a row that
      // would stay RUNNING forever.
      CiRun settled =
          DbRetry.inNewTx(
              "settle a running run no worker owns",
              () -> {
                CiRun current = runs.findById(runId);
                if (current == null) {
                  return null;
                }
                failIncompleteSteps(runId);
                current.status = CiRunStatus.CANCELLED;
                current.finishedAt = Instant.now();
                current.cancellationReason = reason;
                current.supersededByRunId = supersededBy;
                runs.flush();
                return current;
              },
              retryDeadline());
      LOG.infof(
          "CI run %s was RUNNING with no worker in this process — settled as CANCELLED on request",
          runId);
      if (settled != null) {
        announceStatus(settled, CiRunStatus.CANCELLED, CiRunStatus.RUNNING, settled.finishedAt);
      }
      closeWith(runId);
      return;
    }
    DbRetry.runInNewTx(
        "record a running run's cancellation reason",
        () -> {
          CiRun current = runs.findById(runId);
          if (current != null) {
            current.cancellationReason = reason;
            current.supersededByRunId = supersededBy;
            runs.flush();
          }
        },
        retryDeadline());
    owner.cancel(runId);
    LOG.infof("CI run %s cancelled on request (%s)", runId, reason);
  }

  /**
   * Stop every unfinished run one repository has for one release request, and answer which ones were
   * stopped.
   *
   * <p><b>The caller is qits-projects and the reason it calls is that the question went away.</b> A
   * request is withdrawn, closed or re-scoped; the fold it was being built at is no longer worth
   * building, and the runs still queued or running for it are work nobody will read. Addressing them
   * by {@code (repoId, releaseRequestId)} rather than by run id is the whole point of {@link
   * CiRun#releaseRequestId} existing: the merged sha those runs carry is a fold nobody pushed and the
   * next re-fold replaces it, so the caller has no run id to hold and no sha that stays true.
   *
   * <p><b>Both halves of the key are required, and a sibling request survives.</b> One request folds
   * N repositories and one repository can have N open requests against it, so either half alone
   * would reach work that belongs to something else — cancelling another request's build is exactly
   * the failure this endpoint must not have.
   *
   * <p><b>Nothing it cancels publishes a verdict.</b> That is not arranged here: a {@code
   * CANCELLED} run announces nothing at all, which is {@link #announceFailedRun}'s contract and the
   * property qits-projects' release gate depends on — a cancelled run must never be read as a
   * failure, because a person withdrawing a question is not an answer to it.
   *
   * <p>A run that finishes between the listing and the cancel is a race the caller is right not to
   * care about: it is skipped rather than reported, since the outcome asked for — that run is not
   * still going — is the outcome that happened. So this is <b>idempotent</b>: calling it twice
   * cancels nothing the second time and still answers 202.
   *
   * <p><b>{@code phase}, when given, stops only that phase's runs.</b> RELEASED is the caller's one
   * reason to name it: the request's QA runs ({@link CiRunPhase#RELEASE_REQUEST}) have nothing left
   * to answer, but its publish run ({@link CiRunPhase#RELEASE}) carries the same request id and IS
   * the release — and the tag push may well have queued it before the status change got here, which
   * is the order that used to cancel it (qits-1264). {@code null} is every phase, which is what a
   * withdrawal and a supersession mean and what a sender that predates the field still gets.
   *
   * <p>Overload kept for callers that name no reason — exactly {@link #RELEASE_REQUEST_CANCELLED},
   * today's behaviour.
   */
  public List<String> cancelReleaseRequestRuns(
      String repoId, String releaseRequestId, CiRunPhase phase) {
    return cancelReleaseRequestRuns(repoId, releaseRequestId, phase, null);
  }

  /**
   * {@link #cancelReleaseRequestRuns(String, String, CiRunPhase)}, with the cancellation reason the
   * caller names. {@code reason} is validated against the allowlist — {@link
   * #RELEASE_REQUEST_CANCELLED} (the default when {@code null} or blank, which is what an old caller
   * naming none still gets) or {@link #HELD_BY_PRE_RUN_GATE} — <b>before</b> anything is read or
   * cancelled, so an unknown word cancels nothing rather than cancelling some runs under a reason
   * nobody asked for.
   */
  public List<String> cancelReleaseRequestRuns(
      String repoId, String releaseRequestId, CiRunPhase phase, String reason) {
    String resolvedReason = releaseRequestCancellationReason(reason);
    List<CiRun> unfinished =
        DbRetry.call(
            "release request run listing",
            () ->
                QuarkusTransaction.requiringNew()
                    .call(
                        () -> runs.listUnfinishedForReleaseRequest(repoId, releaseRequestId, phase)),
            retryDeadline());
    // A failed run of the request still waiting for its automatic retry (qits-2163) is a question
    // nobody will read either: the retry it stands for would have been cancelled here had it been
    // made, so the wait is dropped, announcing nothing — a cancelled run's contract.
    int dropped =
        DbRetry.call(
            "release request deferred-retry drop",
            () ->
                QuarkusTransaction.requiringNew()
                    .call(() -> runs.dropDeferredAutoRetries(repoId, releaseRequestId, phase)),
            retryDeadline());
    if (dropped > 0) {
      LOG.infof(
          "Release request %s in %s: dropped %d deferred automatic retr%s (%s)",
          releaseRequestId, repoId, dropped, dropped == 1 ? "y" : "ies", resolvedReason);
    }
    List<String> stopped = new ArrayList<>();
    for (CiRun run : unfinished) {
      try {
        cancel(run.id, resolvedReason);
        stopped.add(run.id);
      } catch (ConflictException | NotFoundException raced) {
        LOG.debugf(
            "CI run %s of release request %s was already over when the cancellation reached it",
            run.id, releaseRequestId);
      }
    }
    LOG.infof(
        "Release request %s in %s: cancelled %d of %d unfinished run(s) (%s)",
        unfinished.isEmpty() ? releaseRequestId : requestName(unfinished.get(0), releaseRequestId),
        repoId,
        stopped.size(),
        unfinished.size(),
        resolvedReason);
    return stopped;
  }

  /**
   * The allowlist for {@code POST /ci/api/runs/cancellations}' {@code reason}: {@link
   * #RELEASE_REQUEST_CANCELLED} (the default) or {@link #HELD_BY_PRE_RUN_GATE}. Anything else is a
   * {@link BadRequestException} naming the value, never a silent fallback to the default — a typo in
   * the one field this door lets a caller choose must not quietly become a different, wrong
   * statement on the row.
   */
  private static String releaseRequestCancellationReason(String requestedReason) {
    if (requestedReason == null || requestedReason.isBlank()) {
      return RELEASE_REQUEST_CANCELLED;
    }
    String reason = requestedReason.trim();
    if (reason.equals(RELEASE_REQUEST_CANCELLED) || reason.equals(HELD_BY_PRE_RUN_GATE)) {
      return reason;
    }
    throw new BadRequestException(
        "Unknown cancellation reason '"
            + requestedReason
            + "': expected "
            + RELEASE_REQUEST_CANCELLED
            + " or "
            + HELD_BY_PRE_RUN_GATE);
  }

  /**
   * Re-fire a finished run's pipeline, unchanged: a new run for the same repository, the same
   * trigger file, the same checkout and the same release request.
   *
   * <p><b>What it is for.</b> A QA pipeline can go red for a reason that is not the code — a flaked
   * container, a registry that was down, a step that timed out on a slow host — and the release
   * request it gates has not changed, so there is nothing to re-fold and no new event to wait for.
   * Re-asking the same question is the operation, and it is deliberately <em>not</em> "run it at the
   * current head": the retry builds the exact {@link CiRun#commitSha} the original built, so its
   * verdict lands on the same commit and the gate reads it exactly as it would have read the first
   * one.
   *
   * <p><b>Only a finished run is retryable.</b> A queued or running one is a 409: the question is
   * still being answered, and a second run of the same work would race the first for the same
   * verdict. Everything terminal is fair game, cancelled runs included — re-fire is precisely what a
   * cancellation invites.
   *
   * <p><b>A run is retried once at a time</b> (qits-2164): a source that already has a retry {@code
   * QUEUED}, {@code RUNNING} or {@code SUCCESS} is a 409 naming that retry. Its question is being
   * asked, or was answered green, and a second re-fire of the same work races it — for a publishing
   * run, a second build of one version the store then refuses (run c83fea5b, retried twice 13 s
   * apart on 2026-11-12). A retry that went red, was cancelled or timed out leaves the question
   * open, so the source may be re-fired again, and so may the retry itself — the chain is the same
   * work either way. The check runs twice: once before anything is resolved, so a refusal is cheap
   * and never masked by a registry's 503, and once more inside the accept transaction with the
   * source row locked ({@code FOR UPDATE}, see {@link #insertRetry}), which is what makes two
   * concurrent presses create one run rather than two.
   *
   * <p><b>The dedupe is bypassed rather than weakened</b>, by minting a synthetic trigger identity
   * for the new row — see {@link #RETRY_TRIGGER_PREFIX} and {@link #insertRetry}. Nothing about
   * {@code unique (trigger_event_id, repo_id, config_path)} changes, and no replay of a real event
   * becomes possible.
   *
   * <p><b>"Unchanged" is the repository's half, and a COMPOSED run's platform half is re-derived.</b>
   * A run recorded against {@link CiReleaseSlotParser#CONFIG_PATH} stored a document qits-ci wrote:
   * the repository's declared script wrapped in this service's own prelude and postlude. The wrapper
   * is environment rather than content, so a retry re-composes it with the platform code running
   * now — see {@link CiEventTriggerService#recomposedReleaseDocument}, which also states why every
   * failure of that re-composition falls back to the stored snapshot rather than refusing the retry.
   * A run from a hand-written {@code ci-event-*.yml} has no platform half and is replayed byte for
   * byte, exactly as it always was.
   *
   * <p><b>A RELEASE run's retry resumes; every other run's re-runs everything</b> (qits-1222). The
   * steps a release run's source finished green — an unbroken prefix — are carried onto the retry as
   * {@code SUCCESS} rows saying where they came from, and its runner starts at the first step that
   * did not succeed. Those steps published under a version that cannot move, and building them again
   * re-pushed a released image tag with different bytes and left a retry that the store's
   * different-bytes refusal made impossible to finish. The carried steps count toward the verdict,
   * so a retry whose remaining steps go green is a green release run and announces as one. A
   * pipeline that does not line up with the source's carries nothing — see {@link #carryOver} — and
   * a QA or release-request run is always re-asked whole, because its retry asks for a verdict.
   * This holds for {@link #autoRetry} too, which re-fires through the same path.
   *
   * <p><b>The re-composition happens OUTSIDE the accept transaction</b>, like every other read on
   * this class's write paths: it reads the git host twice and {@link DbRetry#inNewTx} re-runs its
   * whole body, so a read in there would be re-issued per attempt and could poison the session it
   * was meant to serve.
   *
   * <p><b>A release-request automation's run is refused</b> (qits-1816), with a 409 naming the
   * command that does what the caller meant. A {@code ReleaseRequestAutomation} run belongs to
   * qits-maintenance, which follows exactly the run ids it was handed back for its own event and
   * the automatic retries qits-ci fires for them — nothing else — and finishes its automation row
   * {@code FAILED} once a red verdict has stood for its 60 s grace. A person's retry therefore
   * always arrived after the request had stopped listening: it built, pushed a stray commit onto
   * the automation branch nobody would read, and left the request {@code REJECTED} while looking
   * like the fix. {@code qits release-request regenerate --kind <kind>} is that fix — it re-asks
   * the kind on the request's CURRENT fold, through qits-maintenance, so the answer is one it
   * counts. The refusal lives here, on the person's door, and not in {@link #refire}: {@link
   * #autoRetry} re-fires through that same path, and an automation run the infrastructure failed
   * must keep being re-asked automatically — those retries are the ones qits-maintenance follows.
   * The status check comes first, so a run still in flight keeps its "has not finished" answer;
   * either refusal is raised before any row exists.
   *
   * @return the new run, already {@code QUEUED} and announced to the runners
   * @throws ConflictException when the run has not finished, is a retired runner's health check, is
   *     a release-request automation's run (qits-1816), or already has a retry that is queued,
   *     running or green (qits-2164) — nothing is written
   * @throws UnavailableException when the retry's re-pin of a platform step image could not be had
   *     — no row is written, and the caller's next attempt asks a registry that has probably come
   *     back
   */
  public CiRun retry(String runId) {
    return retry(runId, null);
  }

  /** {@link #retry}, carrying the phase a {@link #retryReleaseRequestPhase} press named, or null. */
  private CiRun retry(String runId, PhaseRerun phaseRerun) {
    CiRun source = requireRun(runId);
    refuseArchivedRepository(source.repoId);
    if (CiAutomationComposer.EVENT.equals(source.triggerEventName)
        && source.status != CiRunStatus.QUEUED
        && source.status != CiRunStatus.RUNNING) {
      String kind = automationKindOf(source);
      throw new ConflictException(
          "CI run "
              + runId
              + " is the "
              + kind
              + " automation's run for a release request — a retry would not count for the"
              + " request; run it again with: qits release-request regenerate --kind "
              + kind);
    }
    return refire(runId, null, phaseRerun);
  }

  /**
   * The automation kind an automation run ran: its kind file's name ({@code
   * platform-pipelines/automations/<kind>.yml}), else the {@code kind} its trigger payload named,
   * else the literal {@code <kind>} — a refusal's message must never fail to be written.
   */
  static String automationKindOf(CiRun run) {
    String path = run.configPath;
    if (path != null && path.endsWith(".yml")) {
      String kind = path.substring(path.lastIndexOf('/') + 1, path.length() - ".yml".length());
      if (CiAutomationComposer.KIND.matcher(kind).matches()) {
        return kind;
      }
    }
    JsonNode named =
        CiEventSelectionEvaluator.resolve(
            CiEventSelectionEvaluator.parsePayload(run.triggerEventPayload),
            CiAutomationComposer.KIND_FIELD);
    if (named != null && named.isTextual()
        && CiAutomationComposer.KIND.matcher(named.textValue()).matches()) {
      return named.textValue();
    }
    return "<kind>";
  }

  /**
   * {@link #retry}, with the reason an automatic one records on its row — null for a person's. Both
   * resume a RELEASE run at the first step its source did not finish green ({@link #carryOver}).
   * {@link #autoRetry} catches whatever this throws and settles the source run {@code FAILED} as
   * before, exactly as it does for any other {@link RuntimeException} the accept can throw — a
   * person's own call is the one path that lets {@link UnavailableException} reach a caller.
   */
  private CiRun refire(String runId, String autoRetryReason, PhaseRerun phaseRerun) {
    CiRun source = requireRun(runId);
    refuseArchivedRepository(source.repoId);
    if (source.status == CiRunStatus.QUEUED || source.status == CiRunStatus.RUNNING) {
      throw new ConflictException(
          "CI run " + runId + " has not finished (" + source.status + ") — nothing to retry yet");
    }
    if (source.healthCheck()) {
      // A runner's health-check pseudo-build, from before CI ran in leases: there is no runner left
      // for it to be about.
      throw new ConflictException(
          "CI run " + runId + " is a retired CI runner's health check — there is nothing to retry");
    }
    // The cheap half of qits-2164's rule, before the git host and the registry are asked anything:
    // a second press is answered with the retry it duplicates, not with whatever a re-pin says. The
    // binding half runs again under the source's row lock in insertRetry.
    DbRetry.call(
            "run standing retry lookup " + runId,
            () -> QuarkusTransaction.requiringNew().call(() -> runs.findStandingRetryOf(runId)),
            retryDeadline())
        .ifPresent(standing -> refuseStandingRetry(runId, standing));
    RetriedPipeline pipeline = retriedPipeline(source);
    // Predicted rather than copied, unlike priority and the downstream closure beside it: those are
    // what the run is WORTH and a re-fire must be worth what it re-fires, while this is how long the
    // work TAKES and the honest answer is the one the history gives now. The source's own value may
    // be months old, and every run it has had since is evidence the source row cannot carry.
    // Predicted against the pipeline this retry will really run, since a re-composed document is
    // what its steps come out of.
    String expected =
        predictedStepDurations(source.repoId, source.configPath, pipeline.document());
    // RE-PINNED rather than copied, the prediction's arm and for a version of its reason: the pin
    // says which bytes this EXECUTION will run inside, and an execution that is about to happen is
    // entitled to the toolchain the registry names now. That is also the loop a retry exists to
    // close — "fix the environment, qits ci retry, the request finalizes" — since a broken build
    // image would otherwise be re-run by every retry of every run that ever met it. A differing pin
    // beside an identical commit_sha is then the record of the toolchain having moved, exactly as
    // archetype_version is of the recipe. Against the RE-COMPOSED document, since that is what will run.
    CiPipeline retried =
        triggerParser
            .parseSnapshot(source.configPath, pipeline.document(), "The run being retried for " + runId)
            .pipeline();
    String pins;
    try {
      pins = StepImages.encode(pinStepImages(retried));
    } catch (StepImageUnpinned unpinned) {
      // Thrown before any row for this retry exists — see pinStepImages — so there is nothing here
      // to roll back: a registry that will not answer is "come back", not a failed request.
      throw new UnavailableException(unpinned.getMessage());
    }
    // Decided here, outside the accept's bracket, for the re-composition's reason: it reads the
    // source's step rows, and the source is terminal, so they cannot move between here and the
    // insert. A RELEASE run resumes where its source stopped (qits-1222) — see carryOver.
    Carry carry = carryOver(source, retried.steps());
    Accepted accepted =
        DbRetry.inNewTx(
            "run retry accept",
            () ->
                insertRetry(source.id, expected, pipeline, pins, autoRetryReason, carry, phaseRerun),
            retryDeadline());
    if (accepted == null) {
      throw new NotFoundException("No such CI run: " + runId);
    }
    CiRun retry = accepted.run();
    LOG.infof(
        "CI run %s retried as %s — same %s at %s%s%s", runId, retry.id, retry.configPath,
        retry.commitSha,
        carry.count() == 0 ? "" : ", resuming at step " + carry.count(),
        autoRetryReason == null ? "" : " (automatically: " + autoRetryReason + ")");
    // After the insert's transaction and before the wake, the accept path's arrangement exactly: a
    // retry is a new row entering the active listing, and the only thing that separates it from an
    // event-triggered arrival is which method wrote it. `previousStatus` is null for that reason —
    // this run has no earlier state, whatever the run it re-fires ended as. announceAccepted is
    // that announcement, and it also settles what the retry superseded — see supersedeOtherRequests.
    announceAccepted(accepted);
    announceQueued(retry.id);
    return retry;
  }

  /**
   * The 409 for a repository marked archived in the platform's repository catalogue (qits-3743):
   * no retry or rerun may start CI work for an archived repository.
   */
  private void refuseArchivedRepository(String repoId) {
    candidateRepos
        .archived(repoId)
        .ifPresent(
            archived -> {
              throw new ConflictException(
                  "Repository "
                      + archived.display()
                      + " is archived — CI retries and reruns are not allowed");
            });
  }

  /**
   * The 409 for a source that already has a standing retry (qits-2164), naming that retry in full so
   * the caller can follow it rather than press again.
   */
  private static void refuseStandingRetry(String sourceRunId, CiRun standing) {
    throw new ConflictException(
        "CI run "
            + sourceRunId
            + " already has a retry, CI run "
            + standing.id
            + " ("
            + standing.status
            + ") — "
            + (standing.status == CiRunStatus.SUCCESS
                ? "it went green, so there is nothing left to ask again"
                : "that question is still being answered; follow that run instead"));
  }

  /**
   * Which phase of which release request a re-fire was asked for through {@link
   * #retryReleaseRequestPhase}, so the accept transaction can confirm, under its lock, that the run
   * it re-fires is still that phase's newest (qits-2164). Null for every other re-fire.
   */
  private record PhaseRerun(String repoId, String releaseRequestId, CiRunPhase phase) {}

  /**
   * <b>A run the infrastructure failed is asked again at once</b> (qits-440): called by {@code
   * runSteps} for a run that just went {@code FAILED} on a step {@link InfraFailures#isInfra}
   * classifies as the host's fault — the runner quarantine's own classifier, so "infra failure" means
   * one thing on this service — and answers whether the red is held back: true for a retry made or
   * deferred, false when the failure must settle as an ordinary red verdict.
   *
   * <p><b>The set, and what is deliberately outside it.</b> {@code LAUNCH_FAILED} (the container
   * could not be started), {@code NEVER_STARTED} (its daemon never dialled back — the "never
   * registered" case) and {@code CONNECTION_LOST} (the runner's or the daemon's socket closed
   * mid-step). Everything else means the daemon registered and the step is the build's: a real exit
   * code, 137 included (the OOM killer is a property of the build's memory, handled apart); a
   * deadline ({@code TIMED_OUT}); {@code INIT_FAILED} and {@code SHA_GONE}, which are the checkout —
   * a deleted branch fails them identically on every attempt; and {@code NEVER_INITIALIZED}. A step
   * runner that threw is not classified at all. The one exit code that IS infrastructure is a step
   * whose output ends with one of {@link InfraFailures#INFRA_SIGNATURES} — the builder could not map
   * an id a layer owns (qits-556), which fails on that target every time and nowhere else.
   *
   * <p><b>Why this is the gate hook.</b> The caller skips {@code BuildFailed} when this answers a
   * run, and that is the whole of the change on the gate's side: qits-projects' release gate hears
   * verdicts only through {@code BuildSuccessful}/{@code BuildFailed}, so a run that announces
   * neither leaves the request PENDING, and the retry's verdict — carrying {@code retryOfRunId},
   * which that ledger already walks to supersede its ancestry — is the one it reads. The failed row
   * itself is untouched and stays {@code FAILED}; {@code BuildStatusChanged} still reports it, since
   * that event mirrors rows, not verdicts.
   *
   * <p><b>Bounded</b> at {@link #AUTO_RETRY_MAX} (2) consecutive automatic retries along
   * {@code retry_of_run_id}: a run whose chain already holds that many settles normally. A retry a
   * person pressed carries no {@code retry_reason}, so the count restarts behind it — a person
   * re-asking is a new question.
   *
   * <p><b>Never a failure of the run.</b> A retry refused for a reason that is the run's own — a
   * pipeline that no longer parses, a run that cannot be retried — is logged and answers false, so
   * the red is announced as it always was. The retry is pinned to no target: it is a lease like any
   * other.
   *
   * <p><b>A refusal that is the environment's is deferred, not dropped</b> (qits-2163). On
   * 2026-11-12 an edge outage lost every running step, and every retry those losses earned was
   * refused by the same outage: re-pinning the step images asks the registry through the dark edge.
   * So a {@link #transientRefusal} — the registry, the database or a service briefly gone — leaves
   * the run awaiting its retry ({@link #deferAutoRetry}): no {@code BuildFailed}, exactly as for a
   * retry that was made, and {@link #sweepDeferredRetries} asks again each tick until {@code
   * qits.ci.auto-retry.defer-deadline} — through this same method, with a null {@code failure}: the
   * words and the reason are then the ones the deferral stored, and a transient refusal hands the
   * sweep's lease back ({@link #releaseDeferralLease}) rather than writing a new deferral.
   *
   * @param failure the step's infra failure, or null for the sweep re-asking a deferred retry
   * @return whether the retry was made, deferred, or refused — only the last lets the red settle
   */
  private AutoRetried autoRetry(CiRun run, int failedStep, StepResult failure) {
    boolean reasking = failure == null;
    if (autoRetryMax <= 0) {
      return AutoRetried.REFUSED;
    }
    String what;
    int behind;
    try {
      behind = automaticRetriesBehind(run.id);
      what = reasking ? deferredWhat(run.autoRetryDeferredReason) : infraFailureWords(run, failure);
    } catch (RuntimeException e) {
      LOG.warnf(
          e, "CI run %s failed by the infrastructure and could not be weighed for a retry", run.id);
      return AutoRetried.REFUSED;
    }
    if (behind >= autoRetryMax) {
      LOG.infof(
          "CI run %s failed by the infrastructure (%s) after %d automatic retr%s — it settles FAILED",
          run.id, what, behind, behind == 1 ? "y" : "ies");
      return AutoRetried.REFUSED;
    }
    String reason =
        reasking
            ? run.autoRetryDeferredReason
            : bounded(
                "infra failure (" + what + ") on run " + run.id + " — automatic retry "
                    + (behind + 1) + " of " + autoRetryMax,
                255);
    CiRun retry;
    try {
      // The source just went FAILED and nothing has re-fired it, so qits-2164's guard has nothing
      // to find. Were a person's press to land in between, the guard refuses this one, the catch
      // below settles the run FAILED, and the person's retry is the one re-asking — one run, not two.
      retry = refire(run.id, reason, null);
    } catch (RuntimeException e) {
      if (transientRefusal(e)
          && (reasking
              ? releaseDeferralLease(run, e)
              : deferAutoRetry(run, failedStep, what, reason, e))) {
        return AutoRetried.DEFERRED;
      }
      LOG.warnf(
          e, "CI run %s failed by the infrastructure (%s) and its automatic retry could not be"
              + " accepted — it settles FAILED", run.id, what);
      return AutoRetried.REFUSED;
    }
    noteRetriedAs(run.id, failedStep, what, retry.id);
    return AutoRetried.RETRIED;
  }

  /** What {@link #autoRetry} did about an infra failure (qits-2163). */
  enum AutoRetried {
    /** A retry was accepted, and the red is not announced. */
    RETRIED,
    /** The retry waits for an environment that refused it, and the red is held back meanwhile. */
    DEFERRED,
    /** No retry, and none coming: the red settles. */
    REFUSED
  }

  /**
   * Gives the sweep's lease on a deferral back after the environment refused the retry again, so
   * the next tick asks again (qits-2163). True: the red stays held back. A deferral a person's retry
   * ended meanwhile is left ended — the lease release matches nothing then.
   */
  private boolean releaseDeferralLease(CiRun run, RuntimeException refusal) {
    try {
      QuarkusTransaction.requiringNew().call(() -> runs.releaseDeferredAutoRetryLease(run.id));
    } catch (RuntimeException e) {
      // The lease then simply runs out, and the sweep after it asks again.
      LOG.warnf(e, "CI run %s: the lease on its deferred retry could not be given back", run.id);
    }
    LOG.infof(
        "CI run %s: its automatic retry could still not be accepted (%s) — asked again until %s",
        run.id, refusal.getMessage(), run.autoRetryDeferredUntil);
    return true;
  }

  /**
   * The failed run's own record says where its question went. Best effort: the retry exists whether
   * or not this line lands, and its row names the run it re-fires either way. qits-maintenance reads
   * the line ({@code retried automatically as run <id>}) to follow the chain, so its words stay.
   */
  private void noteRetriedAs(String runId, int failedStep, String what, String retryId) {
    try {
      appendToStepOutput(
          runId,
          failedStep,
          "[infra failure (" + what + ") — retried automatically as run " + retryId + "]");
    } catch (RuntimeException e) {
      LOG.warnf(e, "CI run %s: could not note its automatic retry %s", runId, retryId);
    }
  }

  /**
   * Whether a refused retry was refused by the environment rather than by the run (qits-2163): the
   * registry did not pin a step image ({@link StepImageUnpinned}, which {@link #refire} hands on as
   * {@link UnavailableException}), something this service depends on said it is unavailable, the
   * database was briefly gone ({@link #transientDatabaseFailure}), or a connection to a peer was
   * refused or timed out. Everything else — a conflict, a run that is gone, a document that no
   * longer parses — would be refused the same way in an hour, so it settles at once.
   */
  static boolean transientRefusal(Throwable thrown) {
    if (thrown instanceof UnavailableException
        || thrown instanceof StepImageUnpinned
        || transientDatabaseFailure(thrown)) {
      return true;
    }
    int depth = 0;
    for (Throwable cause = thrown; cause != null && depth < 30; cause = cause.getCause(), depth++) {
      if (cause instanceof java.net.ConnectException
          || cause instanceof java.net.http.HttpTimeoutException
          || cause instanceof java.net.SocketTimeoutException
          || cause instanceof java.net.UnknownHostException) {
        return true;
      }
      if (cause.getCause() == cause) {
        break;
      }
    }
    return false;
  }

  /**
   * Leaves a failed run awaiting the automatic retry {@code reason} describes, until {@code
   * qits.ci.auto-retry.defer-deadline} from now (qits-2163), and says so on its failed step — the
   * line a person reading the run, and a follower of its chain, finds instead of a retry id.
   *
   * @return false when the deferral could not be written, and the red is then announced as before
   */
  private boolean deferAutoRetry(
      CiRun run, int failedStep, String what, String reason, RuntimeException refusal) {
    Instant until = Instant.now().plus(autoRetryDeferDeadline);
    int marked;
    try {
      marked =
          DbRetry.call(
              "Deferring the automatic retry of CI run " + run.id,
              () ->
                  QuarkusTransaction.requiringNew()
                      .call(() -> runs.deferAutoRetry(run.id, until, reason)),
              retryDeadline());
    } catch (RuntimeException e) {
      LOG.warnf(e, "CI run %s: its automatic retry could not be deferred", run.id);
      return false;
    }
    if (marked == 0) {
      return false;
    }
    LOG.warnf(
        "CI run %s failed by the infrastructure (%s) and its automatic retry could not be accepted"
            + " yet (%s) — asked again until %s; no BuildFailed meanwhile",
        run.id, what, refusal.getMessage(), until);
    try {
      appendToStepOutput(
          run.id,
          failedStep,
          "[infra failure (" + what + ") — its automatic retry is deferred until " + until
              + ": " + firstLine(String.valueOf(refusal.getMessage())) + "]");
    } catch (RuntimeException e) {
      LOG.warnf(e, "CI run %s: could not note its deferred automatic retry", run.id);
    }
    return true;
  }

  /**
   * <b>Asks again for every deferred automatic retry</b> (qits-2163), on the scheduler every other
   * recovery of this service ticks on. A schedule over the rows rather than a timer in memory: the
   * deferral is {@code ci_run.auto_retry_deferred_until}, so a restart loses nothing and the
   * successor's first tick carries on.
   *
   * <p>{@code SKIP}: a slow registry must not stack sweeps. A draining process sweeps nothing, for
   * {@link #draining}'s reason.
   */
  @Scheduled(
      every = "{qits.ci.auto-retry.defer-interval}",
      delayed = "{qits.ci.auto-retry.defer-interval}",
      concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
  void sweepDeferredRetriesTick() {
    if (draining) {
      return;
    }
    sweepDeferredRetries(Instant.now());
  }

  /**
   * One pass over the runs awaiting their automatic retry, as of {@code now} — package-private so
   * a suite drives it. Per row, decided by whoever {@link CiRunRepository#leaseDeferredAutoRetry
   * leases} the deferral for {@code qits.ci.auto-retry.defer-lease}, so two passes never act on one
   * wait at once, and a pass that dies mid-attempt leaves a row the first pass after its lease takes
   * again. The wait ends only once its retry row exists (the insert ends it) or it is settled or
   * dropped, so it never fires twice:
   *
   * <ul>
   *   <li>a run whose question went away — a newer run of the same release question was accepted
   *       ({@link CiRunRepository#supersededSinceAccept}) — is dropped, announcing nothing, as the
   *       queued retry it stands for would have been superseded;
   *   <li>past the deadline, it settles: the step says so and {@code BuildFailed} is announced, as
   *       {@link #autoRetry} did at once before this change;
   *   <li>a run that already has a retry — a person's, or one whose insert committed before its
   *       process died — is ended, announcing nothing;
   *   <li>otherwise {@link #refire} is asked again. A transient refusal gives the lease back for the
   *       next tick; any other settles it.
   * </ul>
   *
   * @return how many runs were retried
   */
  int sweepDeferredRetries(Instant now) {
    List<CiRun> waiting;
    try {
      waiting = QuarkusTransaction.requiringNew().call(() -> runs.listDeferredAutoRetries(now));
    } catch (RuntimeException e) {
      LOG.warnf(e, "Could not read the runs awaiting their automatic retry");
      return 0;
    }
    int retried = 0;
    for (CiRun run : waiting) {
      try {
        if (retryDeferred(run, now)) {
          retried++;
        }
      } catch (RuntimeException e) {
        LOG.warnf(e, "CI run %s: its deferred automatic retry could not be swept", run.id);
      }
    }
    return retried;
  }

  /**
   * One row of {@link #sweepDeferredRetries}; true when the retry was made.
   *
   * <p><b>The deferral is leased first and the re-fire made second</b>, so two passes never both
   * act on one wait, and a crash anywhere in between costs one lease's delay rather than the run.
   * The re-fire is {@link #autoRetry}'s own, so it is the same accept a retry made at once would
   * have been. A refusal that is not transient settles the red — unless a retry of the run exists by
   * then: a run a person already re-asked has no red of its own left to announce.
   */
  private boolean retryDeferred(CiRun run, Instant now) {
    if (!leaseDeferral(run.id, now)) {
      return false;
    }
    int failedStep = failedStepOf(run.id);
    if (QuarkusTransaction.requiringNew().call(() -> runs.hasRetry(run.id))) {
      endDeferral(run.id);
      LOG.infof("CI run %s: its deferred automatic retry is not needed — a retry of it stands", run.id);
      return false;
    }
    boolean superseded =
        QuarkusTransaction.requiringNew().call(() -> runs.supersededSinceAccept(run));
    if (superseded) {
      endDeferral(run.id);
      LOG.infof(
          "CI run %s: a newer run of its release question was accepted while its automatic retry"
              + " waited — the retry is dropped",
          run.id);
      return false;
    }
    if (!now.isBefore(run.autoRetryDeferredUntil)) {
      settleDeferral(
          run,
          failedStep,
          "its automatic retry could not be accepted before " + run.autoRetryDeferredUntil);
      return false;
    }
    AutoRetried outcome = autoRetry(run, failedStep, null);
    if (outcome != AutoRetried.REFUSED) {
      return outcome == AutoRetried.RETRIED;
    }
    if (QuarkusTransaction.requiringNew().call(() -> runs.hasRetry(run.id))) {
      endDeferral(run.id);
      LOG.infof("CI run %s: its deferred automatic retry is not needed — a retry of it stands", run.id);
      return false;
    }
    settleDeferral(run, failedStep, "its automatic retry was refused");
    return false;
  }

  /**
   * Ends a deferral with the red it held back: the step says why and {@code BuildFailed} is
   * announced with the run's own {@code finishedAt}, by the pass holding the lease. Announced BEFORE
   * the wait is ended, on purpose: a process dying in between announces the same red again after
   * the lease — the same verdict about the same run — where the other order would leave a run whose
   * red is never announced, which is the stranding the lease exists to prevent.
   */
  private void settleDeferral(CiRun run, int failedStep, String why) {
    LOG.warnf("CI run %s: %s — it settles FAILED", run.id, why);
    try {
      appendToStepOutput(run.id, failedStep, "[" + why + " — the run settles FAILED]");
    } catch (RuntimeException e) {
      LOG.warnf(e, "CI run %s: could not note that its deferred retry settled", run.id);
    }
    announceFailedRun(
        run, run.finishedAt == null ? Instant.now() : run.finishedAt, CiRunStatus.FAILED);
    endDeferral(run.id);
  }

  /** {@link CiRunRepository#leaseDeferredAutoRetry} in its own transaction; true for the holder. */
  private boolean leaseDeferral(String runId, Instant now) {
    Instant leaseUntil = now.plus(autoRetryDeferLease);
    return DbRetry.call(
            "Leasing the deferred retry of CI run " + runId,
            () ->
                QuarkusTransaction.requiringNew()
                    .call(() -> runs.leaseDeferredAutoRetry(runId, now, leaseUntil)),
            retryDeadline())
        == 1;
  }

  /** {@link CiRunRepository#endDeferredAutoRetry} in its own transaction. */
  private void endDeferral(String runId) {
    DbRetry.call(
        "Ending the deferred retry of CI run " + runId,
        () -> QuarkusTransaction.requiringNew().call(() -> runs.endDeferredAutoRetry(runId)),
        retryDeadline());
  }

  /** The failed step a deferral's lines are appended to: the run's last {@code FAILED} row. */
  private int failedStepOf(String runId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              int failed = -1;
              for (CiStep step : steps.listByRunIdOrdered(runId)) {
                if (step.status == CiStepStatus.FAILED) {
                  failed = step.stepIndex;
                }
              }
              return failed;
            });
  }

  /** The infra failure's words back out of a stored reason, {@code "infra failure (<what>) on…"}. */
  private static String deferredWhat(String reason) {
    String prefix = "infra failure (";
    int end = reason == null ? -1 : reason.lastIndexOf(") on run ");
    return reason != null && reason.startsWith(prefix) && end > prefix.length()
        ? reason.substring(prefix.length(), end)
        : "an infra failure";
  }

  /**
   * Whether an infra failure may be re-fired without a person (qits-1192). Not for a publishing run
   * ({@link #publishes}) whose step lost its connection: that step may have been running its script,
   * and may have published part of a release, so a second build publishes different bytes under the
   * same version. Every other infra failure — a container that never started, a daemon that never
   * checked out — ran nothing, and is retried as before.
   */
  private static boolean retriesSafely(CiRun run, DeclaredRelease release, StepResult failure) {
    boolean publishing = run.phase == CiRunPhase.RELEASE || release != null;
    if (publishing && failure.outcome() == StepOutcome.CONNECTION_LOST) {
      LOG.warnf(
          "CI run %s publishes and its step lost its connection; it is not retried automatically",
          run.id);
      return false;
    }
    return true;
  }

  /** How many automatic retries stand behind {@code runId}, it included, along retry_of_run_id. */
  private int automaticRetriesBehind(String runId) {
    return QuarkusTransaction.requiringNew()
        .call(
            () -> {
              int count = 0;
              Set<String> seen = new HashSet<>();
              CiRun at = runs.findById(runId);
              while (at != null && at.retryReason != null && seen.add(at.id)) {
                count++;
                at = at.retryOfRunId == null ? null : runs.findById(at.retryOfRunId);
              }
              return count;
            });
  }

  /** The infra failure as a person reads it — naming the target when the run was granted one. */
  private String infraFailureWords(CiRun run, StepResult failure) {
    String target = run.targetId == null ? null : "target " + run.targetId;
    String signature = InfraFailures.infraSignature(failure);
    if (signature != null) {
      // The id-mapping failure (qits-556): the cause an operator fixes is the host's id range.
      return "the builder could not map a file owner (\"" + signature + "\")"
          + (target == null ? "" : " on " + target + " — its uid/gid range is too narrow");
    }
    return switch (failure.outcome()) {
      case CONNECTION_LOST ->
          "the connection to the run's lease container was lost"
              + (target == null ? "" : " on " + target);
      case LAUNCH_FAILED ->
          "the run's lease could not start it" + (target == null ? "" : " on " + target);
      case NEVER_STARTED ->
          failure.output() != null && failure.output().startsWith(STEP_NOT_STARTED_DATABASE)
              ? "the step could not be recorded before it started — the database did not answer"
              : "the run's lease container never started its ci daemon"
                  + (target == null ? "" : " on " + target);
      default -> failure.outcome().name() + (target == null ? "" : " on " + target);
    };
  }

  /** Appends one line to a recorded step's output. */
  private void appendToStepOutput(String runId, int stepIndex, String line) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              for (CiStep step : steps.listByRunIdOrdered(runId)) {
                if (step.stepIndex == stepIndex) {
                  step.output =
                      step.output == null || step.output.isEmpty() ? line : step.output + "\n" + line;
                }
              }
            });
  }

  private static String bounded(String text, int max) {
    return text.length() <= max ? text : text.substring(0, max);
  }

  /** The suites' handle on the cap: 0 turns automatic retries off; {@link #AUTO_RETRY_MAX} ships. */
  void autoRetryMax(int max) {
    this.autoRetryMax = max;
  }

  int autoRetryMax() {
    return autoRetryMax;
  }

  /**
   * Re-fire one phase of one release request: the newest run that phase has for {@code (repoId,
   * releaseRequestId)}, through {@link #retry} and therefore through nothing new.
   *
   * <p><b>Addressed by the triple because that is the only identity the asker holds.</b> The release
   * request lives in qits-projects and IS the pipeline; what it knows is a repository, its own id
   * and which phase of the release it is talking about. It holds no run id — qits-ci mints those —
   * and the sha cannot stand in for one, since a QA run's commit is a fold nobody pushed that the
   * next re-fold replaces. It is the same pair {@link #cancelReleaseRequestRuns} takes with the
   * phase added, for that method's reason exactly: the id alone reaches another repository's run and
   * the repository alone reaches another request's.
   *
   * <p><b>No new execution path, and that is the point rather than a convenience.</b> This picks a
   * row and calls {@link #retry}, so the rerun checks out precisely what that phase always checked
   * out — P1 the fold at the sha the event named, P2 the released tag at its own commit — from the
   * run's own recorded coordinates. Nothing here reads a branch, resolves a ref or composes a
   * checkout.
   *
   * <p><b>The 409 for a phase that SUCCEEDED is the whole reason this door exists.</b> Before it,
   * the same press reached {@code POST /ci/api/runs/{runId}/retry} with a QA run id, was accepted,
   * and died in its step container cloning {@code release/<id>} — a branch the tag creation deleted
   * — so an operator got a red run about a ref instead of an answer about their request. A phase
   * whose verdict was <em>spent</em> has nothing to be asked again: P1's green is what the tag was
   * cut on, and P2's green is what was published. So it is refused here, in words, before any work
   * is accepted.
   *
   * @return the new run, already {@code QUEUED} and announced to the runners
   * @throws NotFoundException this instance has never recorded a run for the repository
   * <p><b>A publish phase that never ran is asked for, not refused</b> (qits-3217). When the request
   * has no {@link CiRunPhase#RELEASE} run but qits-ci recorded its release, the release's own {@code
   * SCMRelease} is evaluated again under its original id ({@link CiPublishReplay}), and the run that
   * starts is the answer.
   *
   * @throws ConflictException the phase has no run (and, for the publish phase, no recorded release
   *     or a release that declares no publish pipeline), its newest run is still going, or that run
   *     succeeded
   * @throws UnavailableException a publish phase that never ran could not be started because the
   *     release's declaration could not be read
   */
  public CiRun retryReleaseRequestPhase(
      String repoId, String releaseRequestId, CiRunPhase phase) {
    return retryReleaseRequestPhase(repoId, releaseRequestId, phase, false);
  }

  /**
   * {@link #retryReleaseRequestPhase(String, String, CiRunPhase)}, or with {@code onlyIfMissing}
   * only its missing-publish arm (qits-3655).
   *
   * <p><b>{@code onlyIfMissing} is for an automatic caller.</b> qits-projects' sweep asks for the
   * publish run a released request never got; re-firing a red one is a person's decision, so with
   * the flag set a RELEASE phase that has <em>any</em> run, whatever its status, is a 409 and nothing
   * is retried or started. Only the replay of the release's recorded {@code SCMRelease} remains —
   * idempotent on its original event id, so a sweep that asks twice starts one run.
   *
   * @throws BadRequestException {@code onlyIfMissing} with a phase other than RELEASE
   * @throws ConflictException with {@code onlyIfMissing}, the phase already has a run
   */
  public CiRun retryReleaseRequestPhase(
      String repoId, String releaseRequestId, CiRunPhase phase, boolean onlyIfMissing) {
    if (onlyIfMissing && phase != CiRunPhase.RELEASE) {
      throw new BadRequestException(
          "onlyIfMissing applies to the RELEASE phase only — a missing publish run is the one thing"
              + " it starts");
    }
    refuseArchivedRepository(repoId);
    if (!DbRetry.call(
        "release request phase repository check",
        () -> QuarkusTransaction.requiringNew().call(() -> runs.hasAnyRun(repoId)),
        retryDeadline())) {
      throw new NotFoundException("No such repository: " + repoId);
    }
    Optional<CiRun> found =
        DbRetry.call(
            "release request phase lookup",
            () ->
                QuarkusTransaction.requiringNew()
                    .call(
                        () -> runs.findNewestForReleaseRequestPhase(repoId, releaseRequestId, phase)),
            retryDeadline());
    if (onlyIfMissing && found.isPresent()) {
      CiRun existing = found.get();
      throw new ConflictException(
          "Release request "
              + requestName(existing, releaseRequestId)
              + " already has a publish run "
              + existing.id
              + " ("
              + existing.status
              + "); onlyIfMissing starts only a missing one");
    }
    if (found.isEmpty() && phase == CiRunPhase.RELEASE) {
      // A release whose SCMRelease the engine settled with no run (qits-3217): ask about that
      // release again, under its own event id. The run it starts IS this rerun's answer.
      Optional<CiRun> replayed = publishReplay.replay(repoId, releaseRequestId);
      if (replayed.isPresent()) {
        return replayed.get();
      }
    }
    CiRun newest =
        found.orElseThrow(
            () ->
                new ConflictException(
                    "Release request "
                        + releaseRequestId
                        + " has no "
                        + phase
                        + " run in "
                        + repoId
                        + " — there is nothing to ask again until that phase has run once"));
    refuseUnaskablePhase(newest, releaseRequestId, phase);
    // Through retry's checks, and on to an accept that re-reads this phase's newest run with that
    // run's row locked (qits-2164): two presses that read the same newest run serialise on its row,
    // and the second finds the first's retry; a press that read it stale finds a newer run there.
    return retry(newest.id, new PhaseRerun(repoId, releaseRequestId, phase));
  }

  /**
   * Refuses a phase whose newest run is still going or already green — {@link
   * #retryReleaseRequestPhase}'s two 409s, asked once before the accept and once inside it.
   */
  private void refuseUnaskablePhase(CiRun newest, String releaseRequestId, CiRunPhase phase) {
    if (newest.status == CiRunStatus.QUEUED || newest.status == CiRunStatus.RUNNING) {
      throw new ConflictException(
          "The "
              + phase
              + " phase of release request "
              + requestName(newest, releaseRequestId)
              + " is already running as CI run "
              + newest.id
              + " ("
              + newest.status
              + ") — that question is still being answered");
    }
    if (newest.status == CiRunStatus.SUCCESS) {
      Optional<String> released =
          phase == CiRunPhase.RELEASE_REQUEST
              ? publishReplay.releasedVersion(newest.repoId, releaseRequestId)
              : Optional.empty();
      throw new ConflictException(spentPhaseMessage(newest, releaseRequestId, phase, released));
    }
  }

  /**
   * The name a person reads for a run's release request: its logical id ({@code <repository>-rr-<n>},
   * qits-1158) when the triggering event carried one, else {@code fallback} — the UUID the caller
   * addressed it by.
   */
  static String requestName(CiRun run, String fallback) {
    return run != null && run.releaseRequestQualifiedId != null
        ? run.releaseRequestQualifiedId
        : fallback;
  }

  /**
   * Why a phase that went green cannot be re-asked, said in words rather than as a status code.
   *
   * <p>The QA arm names the mechanism when it happened: a verdict the request <b>released</b> on
   * was spent on cutting the tag, and the branch it built — {@code release/<id>} — was deleted in
   * the same operation that created it. An operator who pressed rerun expecting a fresh QA answer
   * is told that, here, instead of being told it by a step container failing to clone a ref twenty
   * seconds later.
   *
   * <p><b>Only when it happened</b> (qits-3633). This used to say the tag was cut for every green QA
   * run, and on 2026-12-09 it said so about qits-ci-daemon-rr-41, which had cut nothing — its
   * verdict had been lost on the way to qits-projects. A request qits-ci heard no release for is
   * told only that its run succeeded and the verdict stands.
   *
   * @param released the version the request released, {@code ""} for a release of unknown version,
   *     or empty when qits-ci knows of none
   */
  private static String spentPhaseMessage(
      CiRun succeeded, String releaseRequestId, CiRunPhase phase, Optional<String> released) {
    String request = requestName(succeeded, releaseRequestId);
    if (phase == CiRunPhase.RELEASE_REQUEST && released.isPresent()) {
      return "The QA phase of release request "
          + request
          + " succeeded (CI run "
          + succeeded.id
          + ") and the request released"
          + (released.get().isBlank() ? "" : " " + released.get())
          + ", so there is nothing to ask again: that verdict was spent on cutting the tag, and the"
          + " fold it built (branch "
          + succeeded.branch
          + ") no longer exists.";
    }
    if (phase == CiRunPhase.RELEASE_REQUEST) {
      return "The QA phase of release request "
          + request
          + " succeeded (CI run "
          + succeeded.id
          + "), so there is nothing to ask again: its green verdict stands.";
    }
    return "The publish phase of release request "
        + request
        + " succeeded (CI run "
        + succeeded.id
        + "), so there is nothing to ask again: that phase published what the release names.";
  }

  /**
   * The trigger document a retry of {@code source} will run: the composed one re-derived with
   * today's platform prelude and postlude, or — for everything else, and for every way that
   * re-derivation can fail — the document stored on the run being re-fired.
   *
   * <p><b>{@code configPath} is the whole test for "composed".</b> A run recorded against {@link
   * CiReleaseSlotParser#CONFIG_PATH} is one this service compiled; anything else is a file somebody
   * committed, and its bytes are the repository's word about its own pipeline rather than a document
   * with a platform share in it.
   *
   * <p><b>The rev is the run's own commit, never its branch.</b> The retry builds exactly the commit
   * the source built, so the declaration it is composed from has to be the one that commit carries —
   * and for a publish run that is a released tag, whose bytes cannot move under it. Reading at the
   * branch would compose a retry from a declaration the run never built.
   */
  private RetriedPipeline retriedPipeline(CiRun source) {
    if (!CiReleaseSlotParser.CONFIG_PATH.equals(source.configPath)
        || source.commitSha == null
        || source.commitSha.isBlank()) {
      return storedPipelineOf(source);
    }
    CiEventTriggerService.ComposedPipeline recomposed =
        triggerService.recomposedReleaseDocument(
            repoOf(source), source.commitSha, source.triggerEventName);
    if (recomposed == null) {
      return storedPipelineOf(source);
    }
    if (!recomposed.document().equals(source.triggerConfig)) {
      // Worth one line at INFO: the retry is deliberately not the same bytes as the run it re-fires,
      // and that is the difference somebody comparing the two rows will otherwise have to guess at.
      // A difference is NEVER a reason to refuse: a run composed before step names existed
      // (qits-757) re-composes with `name:` lines it never had, and retries like any other — the
      // carry-over compares step count and image, never the document.
      LOG.infof(
          "Retry of run %s re-composes %s at %s — the composed document (platform prelude, recipe"
              + " or step names) has moved since that run",
          source.id, source.configPath, source.commitSha);
    }
    return new RetriedPipeline(recomposed.document(), recomposed.archetype());
  }

  /**
   * The document a retry will run and the recipe it came from — the two halves of what gets written
   * onto the retry row, kept together so a caller cannot record one without the other.
   */
  private record RetriedPipeline(
      String document, CiReleaseArchetypes.ArchetypeRef archetype) {}

  /**
   * The steps a retry takes over from the run it retries as already done, and never runs (qits-1222)
   * — empty for every retry that runs its whole pipeline again.
   */
  record Carry(List<CarriedStep> steps) {
    static final Carry NONE = new Carry(List.of());

    /** How many leading steps are carried, which is also the index the retry starts at. */
    int count() {
      return steps.size();
    }
  }

  /** One carried step: what its row on the retry says, copied from the source's row. */
  record CarriedStep(int index, String image, String name, Integer exitCode, String output) {}

  /**
   * <b>A retry of a RELEASE run resumes at the first step that did not succeed in the run it
   * retries</b> (qits-1222): every step before it is carried over and never executed again.
   *
   * <p><b>Why a release run, and only a release run.</b> Its steps publish under a version that
   * cannot move: the first one of a docker release builds the image, pushes the released tag and
   * submits its SBOM. Measured on qits-artifacts-service's release run of 2026-10-11: step 0 did
   * all three, step 1 failed, and the retry ran step 0 again — a rebuild that is not byte-identical,
   * so it re-pushed the released tag with a different manifest, and qits-publish then refused the
   * SBOM as "already published with DIFFERENT bytes". That retry could never succeed, and it
   * overwrote a released tag on the way. Nothing else about publishing changes: a step that did not
   * succeed is run again, so a retry after a failed publish still publishes, and different bytes
   * for a published version are still refused by the store. Every other phase re-runs everything —
   * a QA run's retry re-asks a verdict, and a verdict is the whole pipeline's.
   *
   * <p><b>A step can be carried because every step starts from nothing.</b> Each is its own
   * container, possibly on another runner, with its own clone and checkout of the run's commit; no
   * workspace, environment or file passes from one step to the next. What a step leaves behind is
   * what it published — and that is precisely what must not be done twice. Its reports stay on the
   * source run, which the carried row's output names.
   *
   * <p><b>Only an unbroken green prefix, and only onto a pipeline of the same shape.</b> A retry may
   * be re-composed ({@link #retriedPipeline}), so its steps are not necessarily the source's. Step
   * {@code i} is carried only when steps {@code 0..i} all succeeded and the retried pipeline has as
   * many steps as the source's, each carried one naming the image the source's row recorded. The
   * scripts are deliberately NOT compared: re-composition exists to change the platform's prelude and
   * postlude inside every step, so a script comparison would refuse exactly the retry a platform fix
   * is meant to heal — and a step that already published has done its work whatever its script now
   * says. Anything else that does not line up carries nothing, with a WARN saying why, and the retry
   * runs everything as it did before this rule.
   */
  private Carry carryOver(CiRun source, List<CiPipeline.CiStepDecl> retried) {
    if (source.phase != CiRunPhase.RELEASE) {
      return Carry.NONE;
    }
    List<CiStep> recorded =
        QuarkusTransaction.requiringNew().call(() -> steps.listByRunIdOrdered(source.id));
    int succeeded = 0;
    while (succeeded < recorded.size()
        && recorded.get(succeeded).stepIndex == succeeded
        && recorded.get(succeeded).status == CiStepStatus.SUCCESS) {
      succeeded++;
    }
    if (succeeded == 0) {
      return Carry.NONE;
    }
    List<CiPipeline.CiStepDecl> declared = declaredStepsQuietly(source);
    if (declared.size() != retried.size()) {
      LOG.warnf(
          "Retry of release run %s carries nothing over: its pipeline had %d step(s) and the retry's"
              + " has %d, so its succeeded steps cannot be matched — every step runs again",
          source.id, declared.size(), retried.size());
      return Carry.NONE;
    }
    List<CarriedStep> carried = new ArrayList<>(succeeded);
    for (int i = 0; i < succeeded; i++) {
      CiStep step = recorded.get(i);
      String image = stepImage(retried.get(i));
      if (!Objects.equals(step.image, image)) {
        LOG.warnf(
            "Retry of release run %s carries nothing over: its step %d ran %s and the retry's names"
                + " %s — every step runs again",
            source.id, i, step.image, image);
        return Carry.NONE;
      }
      carried.add(
          new CarriedStep(
              i,
              step.image,
              // The retry's own declaration names the step (qits-757): a source run from before
              // names existed carries none, and its re-composed retry does.
              retried.get(i).name(),
              step.exitCode,
              carriedOutput(source.id, step.output)));
    }
    LOG.infof(
        "Retry of release run %s carries step(s) 0..%d over as succeeded and resumes at step %d%s",
        source.id,
        succeeded - 1,
        succeeded,
        succeeded == retried.size() ? " — every step succeeded there, so none runs" : "");
    return new Carry(List.copyOf(carried));
  }

  /**
   * A carried step's output: one bracketed line saying it was not run here and where it was, then
   * the tail of what it said there, so {@code qits ci run --logs} on the retry reads both.
   */
  private String carriedOutput(String sourceRunId, String sourceOutput) {
    String note =
        "[carried over from CI run "
            + sourceRunId
            + ", where this step succeeded; it is not run again (qits-1222): a release run"
            + " publishes, and a second build would publish different bytes under the same"
            + " version. Its output there follows.]";
    if (sourceOutput == null || sourceOutput.isEmpty()) {
      return note;
    }
    return note + "\n" + tail(sourceOutput, Math.max(0, outputMaxChars - note.length() - 1));
  }

  /**
   * The fallback: the pipeline stored on the run being re-fired, <b>with that run's own archetype
   * values</b>.
   *
   * <p>This is the one arm where a retry copies rather than re-derives, and it is not an exception
   * to the rule so much as the rule applied honestly: what the retry will actually execute is the
   * source's stored bytes, so the recipe that produced those bytes is what the row must name. Naming
   * this qits-ci's packaged recipe here would claim a composition that never happened, and leaving
   * all four null would lose the provenance the source row had.
   */
  private static RetriedPipeline storedPipelineOf(CiRun source) {
    return new RetriedPipeline(
        source.triggerConfig,
        new CiReleaseArchetypes.ArchetypeRef(
            source.archetypeName,
            source.archetypeConfigPath,
            source.archetypeRev,
            source.archetypeVersion));
  }

  /**
   * The retry row, built inside its own transaction from a freshly read source row.
   *
   * <p>The source is re-read here rather than taken from the caller's detached copy for {@link
   * #insertEventRun}'s reason: {@link DbRetry#inNewTx} re-runs the whole body, so everything it
   * touches has to come from the database on each attempt and the row it persists has to be a fresh
   * instance with no memory of a rolled-back one.
   *
   * <p><b>There is nothing here to re-derive from the trigger file any more.</b> A retry used to
   * re-read the document's {@code gating:} flag rather than copy the source run's column, because
   * that column held what the finished run's <em>verdict</em> had been worth. Both went with the
   * concept (ticket 9441bc6e): every step gates, so a re-fire is worth exactly what the work is
   * worth, which is what every other column copied here already says.
   *
   * @param pipeline the trigger document and its archetype provenance, handed in by {@link
   *     #retriedPipeline} and computed outside this transaction because it reads the git host
   * @param phaseRerun the release-request phase a rerun named, re-checked here under the source's
   *     row lock (qits-2164); null for every other re-fire
   * @throws ConflictException the source already has a standing retry, or (a phase rerun) is no
   *     longer that phase's newest run, or that run is going or green — nothing is written
   */
  private Accepted insertRetry(
      String sourceRunId,
      String expectedStepDurations,
      RetriedPipeline pipeline,
      String stepImages,
      String autoRetryReason,
      Carry carry,
      PhaseRerun phaseRerun) {
    // Locked, and that is qits-2164's guarantee rather than its pre-check: the row lock is held until
    // this transaction commits, so a second re-fire of the same source waits here for the first's
    // row to exist and then refuses on it. The lock adds no cycle: the only other rows this
    // transaction writes are the unfinished runs supersedeOtherRequests cancels, and a source is
    // always finished, so no re-fire ever holds a row another one waits to lock first.
    CiRun source = runs.findByIdLocked(sourceRunId);
    if (source == null) {
      return null;
    }
    Optional<CiRun> standing = runs.findStandingRetryOf(source.id);
    if (standing.isPresent()) {
      refuseStandingRetry(source.id, standing.get());
    }
    if (phaseRerun != null) {
      // The phase's newest run, read again now that its row is held: a rerun re-asks the latest
      // question, and between the door's read and this lock a retry of it, or a newer fold, may
      // have landed. Anything newer than the source is that phase's answer now.
      CiRun newest =
          runs.findNewestForReleaseRequestPhase(
                  phaseRerun.repoId(), phaseRerun.releaseRequestId(), phaseRerun.phase())
              .orElse(source);
      refuseUnaskablePhase(newest, phaseRerun.releaseRequestId(), phaseRerun.phase());
      if (!newest.id.equals(source.id)) {
        throw new ConflictException(
            "The "
                + phaseRerun.phase()
                + " phase of release request "
                + requestName(newest, phaseRerun.releaseRequestId())
                + " has a newer run than "
                + source.id
                + " since it was asked for, CI run "
                + newest.id
                + " ("
                + newest.status
                + ") — ask again to re-run that one");
      }
    }
    CiRun retry = new CiRun();
    retry.id = Ids.newId().toString();
    retry.repoId = source.repoId;
    retry.projectId = source.projectId;
    retry.repoName = source.repoName;
    retry.branch = source.branch;
    retry.commitSha = source.commitSha;
    retry.status = CiRunStatus.QUEUED;
    retry.createdAt = Instant.now();
    retry.releaseRequestId = source.releaseRequestId;
    retry.releaseRequestQualifiedId = source.releaseRequestQualifiedId;
    // Copied beside it, and for the same reason the id is: a retry asks for the SAME work, so it is
    // the same half of the same release. Re-deriving it from the stored payload would answer
    // identically and be a second place the rule lives.
    retry.phase = source.phase;
    // Copied rather than re-read: a retry asks for the SAME work, so it is worth what the original
    // was worth and waits on what the original waited on. The payload is on the row and would answer
    // identically, but a re-fire whose queue position differed from the run it re-fires would be a
    // second decision nobody asked for.
    retry.priority = source.priority;
    retry.downstreamRepos = source.downstreamRepos;
    // Handed in from a fresh read of the history rather than copied off the source — see retry().
    retry.expectedStepDurations = expectedStepDurations;
    // Handed in from a fresh resolution rather than copied, for the reason beside it in retry():
    // this is which bytes the re-fire will run inside, and a retry that inherited a months-old
    // digest could never be healed by fixing the build image.
    retry.stepImages = stepImages;
    retry.retryOfRunId = source.id;
    // Null for a person's retry, the words for an automatic one — see autoRetry. Never copied from
    // the source: it is about THIS row's firing, and a person re-firing an automatic retry is not one.
    retry.retryReason = autoRetryReason;
    // Any retry of a source still awaiting its automatic one ends that wait, in this transaction
    // (qits-2163): a person's retry takes it over, and the sweep then finds nothing to re-fire. The
    // sweep's own re-fire ends the wait it leased here too, in the transaction that makes its retry.
    runs.endDeferredAutoRetry(source.id);
    // runner_id and target_runner_id are deliberately NOT copied: a retry re-enters the ordinary
    // queue, and pinning an infra failure's retry to the runner that just failed it would be perverse.
    // Nor is it kept OFF that runner (qits-443): any worker may take it.
    retry.triggerType = source.triggerType;
    retry.configPath = source.configPath;
    // The bypass. Unique by construction, unmistakably local, and the constraint is untouched.
    retry.triggerEventId = RETRY_TRIGGER_PREFIX + retry.id;
    // The cause is inherited, so the events this run publishes name the same domain event the
    // original's did. Set explicitly for insertEventRun's reason: this runs on a request thread on
    // the way to the worker, and the ambient scope has nothing to say about a run being re-fired.
    retry.causationId = source.causationId;
    retry.triggerEventName = source.triggerEventName;
    retry.triggerEventOccurredAt = source.triggerEventOccurredAt;
    retry.triggerEventPayload = source.triggerEventPayload;
    retry.triggerConfig = pipeline.document();
    // NOT copied from the source row, unlike almost everything above it, and that is what makes the
    // two rows worth comparing: a retry re-composes, and a packaged recipe is THIS qits-ci's, so a
    // differing archetype_version beside an identical commit_sha is the record of the recipe having
    // moved. The one arm that does copy is the fallback to the stored document — see
    // storedPipelineOf, where the source's values are what will really run.
    archetypeOnto(retry, pipeline.archetype());
    // Null rather than zero when nothing is carried, so the column says something only on the rows
    // it is about (qits-1222).
    retry.carriedSteps = carry.count() == 0 ? null : carry.count();
    runs.persist(retry);
    // In the same transaction as the row: a retry that exists resumes where it says it does, and a
    // rolled-back attempt leaves no orphaned copies behind.
    for (CarriedStep carried : carry.steps()) {
      CiStep step = new CiStep();
      step.id = Ids.newId().toString();
      step.runId = retry.id;
      step.stepIndex = carried.index();
      step.image = carried.image();
      step.name = carried.name();
      step.status = CiStepStatus.SUCCESS;
      step.exitCode = carried.exitCode();
      step.output = carried.output();
      // No timestamps, on purpose: the step did not run in this run, and the duration prediction
      // samples only rows that carry both (CiStepRepository), so a copy never counts as a second
      // measurement of the source's execution.
      steps.persist(step);
    }
    runs.flush();
    // A retry of a gating build is as new as a fresh fold, so it supersedes the other requests'
    // builds of this repository exactly as an event arrival would. Fresh lists per attempt, for
    // insertEventRun's reason.
    List<CiRun> superseded = new ArrayList<>();
    List<String> stillRunning = new ArrayList<>();
    supersedeOtherRequests(retry, superseded, stillRunning);
    runs.flush();
    return new Accepted(retry, superseded, stillRunning);
  }

  /**
   * Writes one composition's provenance onto a run row — all four columns or none of them.
   *
   * <p>One place rather than four assignments at each of the two insert sites, because the four
   * columns are only meaningful together: a name with no rev says which recipe but not which version
   * of it. A null reference writes four nulls, which is the ordinary case (every committed trigger
   * file) and is a statement rather than a gap — see {@link CiRun#archetypeName}.
   */
  private static void archetypeOnto(CiRun run, CiReleaseArchetypes.ArchetypeRef archetype) {
    run.archetypeName = archetype == null ? null : archetype.name();
    run.archetypeConfigPath = archetype == null ? null : archetype.configPath();
    run.archetypeRev = archetype == null ? null : archetype.rev();
    run.archetypeVersion = archetype == null ? null : archetype.version();
  }

  private static String cancellationReason(String requestedReason) {
    if (requestedReason == null || requestedReason.isBlank()) {
      return USER_CANCELLED;
    }
    String reason = requestedReason.trim();
    if (reason.length() > MAX_CANCELLATION_REASON_LENGTH) {
      throw new eu.wohlben.qits.ci.error.BadRequestException(
          "Cancellation reason must be at most " + MAX_CANCELLATION_REASON_LENGTH + " characters");
    }
    return reason;
  }

  /**
   * Every accepted-but-unfinished run on this instance — {@code QUEUED} or {@code RUNNING} — newest
   * first, across all repositories. The read behind {@code GET /ci/api/runs/active}.
   *
   * <p>Unscoped, unlike everything else on this surface, because the question is "what is CI doing
   * right now" and that has no repository to scope to. It only became answerable when {@code QUEUED}
   * became a row: before, half of it lived in an executor's queue.
   */
  public List<CiRun> activeRuns() {
    // Builds only, and so is everything read off this: /active, /queue and the forecast. A runner's
    // health check is readable by its id (requireRun) and nowhere else — it is about a runner, not
    // about any repository's CI, and it holds no slot the queue's real work could have had.
    return DbRetry.call(
        "active run listing",
        () -> QuarkusTransaction.requiringNew().call(() -> builds(runs.listActiveNewestFirst())),
        retryDeadline());
  }

  /**
   * <b>The queue as this service sees it, at one instant, with its order and its forecast.</b> What
   * is running, what is queued <em>in claim order</em>, and when the queue is expected to get to
   * each of them — everything {@code GET /ci/api/runs/queue} answers with, and the same answers the
   * two run reads stamp onto their rows.
   *
   * <p><b>Queue-wait prediction is qits-ci's to compute, and this method is where that is made
   * true.</b> A client reconstructing the order from a listing would be a second {@link
   * CiRunOrdering} — four criteria, a topological pass and a private rank table, re-implemented
   * against rows that do not carry half of what the decision reads — and the failure mode is not a
   * crash but a plausible answer that disagrees with the one the runners' reservations act on. So
   * the order is computed here, by the same pure function {@link #reserveFor} walks, and travels to
   * the wire.
   *
   * <p><b>One instant per snapshot, and it is stamped once.</b> Every millisecond in the forecast is
   * relative to {@link Snapshot#generatedAt()}, so two runs in one response are relative to one
   * moment rather than two — a response whose rows disagreed about "now" is a response whose
   * durations cannot be compared to each other. It is taken <b>after</b> the read rather than
   * before, so the instant never precedes the rows it describes.
   *
   * <p><b>One read, partitioned, rather than two.</b> {@code listActiveNewestFirst} already answers
   * exactly {@code QUEUED ∪ RUNNING}, so splitting its answer gives both halves of the queue from
   * one transaction. Reading the two lists separately would let a run move from one to the other in
   * between and appear twice, or in neither — a forecast whose input is not a single moment is a
   * forecast about a queue that never existed.
   *
   * <p>It reads no clock other than the one stamp and computes nothing itself: {@link
   * CiRunOrdering#explain(List)} and {@link CiQueueForecast#forecast} are both pure, so this method
   * is a read plus two function calls, and a restart re-derives the same answer from the same rows.
   */
  public Snapshot queueSnapshot() {
    List<CiRun> active = activeRuns();
    Instant generatedAt = Instant.now();
    List<CiRun> running = new ArrayList<>();
    List<CiRun> queued = new ArrayList<>();
    for (CiRun run : active) {
      (run.status == CiRunStatus.QUEUED ? queued : running).add(run);
    }
    // The listing is newest-first and `explain` is permutation-stable, so what comes back is the
    // claim order regardless of which order the rows arrived in — the ordering's own guarantee, and
    // the reason nothing has to sort the input here.
    List<CiRunOrdering.OrderedRun> ordered = CiRunOrdering.explain(queued);
    return new Snapshot(
        generatedAt,
        active,
        List.copyOf(running),
        ordered,
        CiQueueForecast.forecast(
            running, ordered, CiQueueForecast.leaseSlots(running.size()), generatedAt));
  }

  /**
   * One read of the queue: the rows, their claim order and their forecast, all about {@link
   * #generatedAt()}.
   *
   * <p>The three lists are <b>lookups</b> as far as a boundary is concerned, which is why the two
   * {@code …ForOf} accessors exist rather than leaving a caller to index by position: a boundary
   * stamps rows it got from a listing in whatever order <em>that</em> listing documents, and
   * matching by index across two differently-ordered lists is the bug this shape removes. The lists
   * are short — bounded by accepted work and the runners' slots — so a linear scan is the whole of
   * what a map would buy.
   *
   * @param generatedAt the instant every millisecond in {@link #forecast()} is relative to
   * @param activeNewestFirst both halves together in {@link CiRunService#activeRuns()}' own order,
   *     which is the order {@code GET /ci/api/runs/active} documents and must keep. It is carried
   *     beside the partition rather than reassembled from it, because re-interleaving two lists by
   *     {@code createdAt} would be a second implementation of an ordering this service already has
   *     — and because the claim order belongs on the ROWS as {@code queuePosition}, never as a
   *     re-sort of a listing whose order is a contract
   * @param running the {@code RUNNING} rows, newest first — {@code activeRuns}' own order, kept so
   *     that a caller re-ordering nothing is consistent with every other listing on this surface
   * @param queuedInClaimOrder the {@code QUEUED} rows in suggested claim order, each with the
   *     ordering's reasons attached
   * @param forecast when the queue is expected to reach each of them — modelled over as many slots
   *     as leases are running ({@link CiQueueForecast#leaseSlots})
   */
  public record Snapshot(
      Instant generatedAt,
      List<CiRun> activeNewestFirst,
      List<CiRun> running,
      List<CiRunOrdering.OrderedRun> queuedInClaimOrder,
      CiQueueForecast.Forecast forecast) {

    /** This run's place in the claim order and why, or null when it is not queued here. */
    public CiRunOrdering.OrderedRun orderingOf(String runId) {
      return queuedInClaimOrder.stream()
          .filter(ordered -> ordered.run().id.equals(runId))
          .findFirst()
          .orElse(null);
    }

    /** This queued run's forecast, or null when it is not queued here. */
    public CiQueueForecast.QueuedForecast queuedForecastOf(String runId) {
      return forecast.queued().stream()
          .filter(queued -> queued.runId().equals(runId))
          .findFirst()
          .orElse(null);
    }

    /** This running run's forecast, or null when it is not running here. */
    public CiQueueForecast.RunningForecast runningForecastOf(String runId) {
      return forecast.running().stream()
          .filter(live -> live.runId().equals(runId))
          .findFirst()
          .orElse(null);
    }
  }

  /**
   * The steps of several runs at once, keyed by run id — what a <b>listing</b> needs in order to
   * carry real step boundaries.
   *
   * <p><b>One {@code run_id in (...)} read, and without {@code output}</b> (qits-3468). It used to be
   * a full-entity read per run, which for a repository's whole history meant one query per run and
   * every step's log loaded only to be dropped by the mapper. The rows are detached and carry no
   * output — listings never serve it; a single run's endpoint reads its steps whole.
   *
   * <p><b>A run that never started is skipped without a query, and that is exact rather than an
   * optimisation.</b> A step row is written at its step's end, and no step can have ended before
   * the claim flipped the row {@code RUNNING} and stamped {@link CiRun#startedAt} — so a
   * null stamp means "no step rows" by construction, not "probably none". It is what keeps a
   * hundred-row backlog from costing a hundred reads on every poll of a listing whose queued half
   * has nothing to show.
   */
  public Map<String, List<CiStep>> stepsForAll(List<CiRun> forRuns) {
    List<String> withSteps =
        forRuns.stream().filter(run -> run.startedAt != null).map(run -> run.id).toList();
    if (withSteps.isEmpty()) {
      return Map.of();
    }
    return DbRetry.call(
        "step listing for " + withSteps.size() + " run(s)",
        () ->
            QuarkusTransaction.requiringNew()
                .call(
                    () -> steps.listWithoutOutputByRunIds(withSteps)),
        retryDeadline());
  }

  /**
   * The configured deadline, or the library's default for an instance nobody injected — which is how
   * a hand-built test subclass arrives, constructed with {@code new} and calling {@code super} for
   * the part it does not fake.
   */
  private Duration retryDeadline() {
    return dbRetryDeadline == null ? DbRetry.DEFAULT_DEADLINE : dbRetryDeadline;
  }

  /**
   * How many finished runs {@code GET /ci/api/runs/finished} answers with when the caller asks for no
   * particular number. Five, because the endpoint exists for a client that draws a short stack of
   * "what just happened" beside the runs in flight, and a default that has to be overridden to be
   * useful is not a default.
   */
  public static final int DEFAULT_FINISHED_LIMIT = 5;

  /**
   * The most finished runs one call will answer with, whatever it asks for.
   *
   * <p>This listing is the only one on the surface that is <b>both</b> unscoped by repository and
   * unbounded by anything else — the active list is bounded by what a single worker has accepted, and
   * a repository's own listing is bounded by that repository. Without a cap, {@code ?limit=} is an
   * unscoped listing of every run on the instance, which is precisely what {@code
   * CiRunController#listRuns} refuses to offer.
   *
   * <p>A larger ask is <b>clamped, not rejected</b>. The parameter has always been a bound rather
   * than a promise of n rows — {@code limit=50} over three runs answers with three and is not an
   * error — so answering an over-large ask with the most this endpoint will give is the same
   * contract, and a client that wants more history has a repository to scope to.
   */
  public static final int MAX_FINISHED_LIMIT = 100;

  /**
   * The newest finished runs across every repository, newest first — the read behind {@code GET
   * /ci/api/runs/finished}.
   *
   * @param limit how many to answer with, or null for {@link #DEFAULT_FINISHED_LIMIT}. Clamped to
   *     {@link #MAX_FINISHED_LIMIT}.
   * @throws BadRequestException if a limit is given and is not positive — the same rule {@link
   *     #runsFor(String, Integer)} applies, and for the same reason: zero rows is a question nobody
   *     asks and a negative bound is a caller bug rather than an empty answer
   */
  public List<CiRun> finishedRuns(Integer limit) {
    int asked = limit == null ? DEFAULT_FINISHED_LIMIT : limit;
    if (asked <= 0) {
      throw new BadRequestException("Invalid limit");
    }
    int bounded = Math.min(asked, MAX_FINISHED_LIMIT);
    return DbRetry.call(
        "finished run listing",
        () -> QuarkusTransaction.requiringNew().call(() -> runs.listFinishedNewestFirst(bounded)),
        retryDeadline());
  }

  /**
   * One row per repository this instance has recorded a run for, ascending by id: its newest run on
   * any branch, and its newest run on {@code main}.
   *
   * @param repositoryId the repository, exactly as {@link #repositoryIds} spells it — the storage
   *     id, which is what the runs are grouped by and what stays stable across a rename
   * @param projectId the owning project, or null when no run of this repository carries the public
   *     coordinate. Read off the newest run rather than stored anywhere: qits-ci owns no repository
   *     row, so what it knows about a name is whatever the last run's candidate reference carried.
   * @param repoName the repository's public name under the same rule, or null
   * @param lastRun the newest run on any branch — never null, since a repository is only listed
   *     because it has one
   * @param lastMainRun the newest run on {@code main}, or null when every run it has is on another
   *     branch. It is frequently the same row as {@code lastRun}, and that is not a duplicate to
   *     collapse: a client asking "is main green" and a client asking "what happened last" are
   *     asking two questions that usually have one answer.
   */
  public record RepositorySummary(
      String repositoryId,
      String projectId,
      String repoName,
      CiRun lastRun,
      CiRun lastMainRun,
      String archetypeName) {}

  /**
   * The summary behind {@code GET /ci/api/repositories/summary} — {@link #repositoryIds} with the
   * two runs a client would otherwise fetch a listing per repository to find.
   *
   * <p>Three queries per repository rather than one grouped query over everything (the third, the
   * newest archetype, qits-3653). Both are index-hit
   * top-1 reads, the repository count is the number of repositories on the platform, and the
   * alternative — a window function or a fetch of every run — is either an ordering the entity
   * mapping would have to be taught or exactly the unbounded read this endpoint exists to spare the
   * client.
   *
   * <p><b>The whole fan-out is one transaction and one retry.</b> The listing and the 2N reads used
   * to be 2N+1 unbracketed queries; holding them together is what lets a connection lost halfway
   * through be answered by re-reading the lot rather than by half a summary, and it costs nothing —
   * every one of them is an index-hit read.
   */
  public List<RepositorySummary> repositorySummaries() {
    return DbRetry.call(
        "repository summary listing",
        () -> QuarkusTransaction.requiringNew().call(this::readSummaries),
        retryDeadline());
  }

  private List<RepositorySummary> readSummaries() {
    return sortedRepoIds().stream()
        .map(
            repoId -> {
              CiRun last = runs.newestFor(repoId).orElse(null);
              return new RepositorySummary(
                  repoId,
                  last == null ? null : last.projectId,
                  last == null ? null : last.repoName,
                  last,
                  runs.newestForBranch(repoId, MAIN_BRANCH).orElse(null),
                  last == null ? null : runs.newestArchetypeFor(repoId).orElse(null));
            })
        // A repository is listed because it has runs, but the listing and these reads are separate
        // queries: a deletion in between must drop the entry rather than answer with a null lastRun.
        .filter(summary -> summary.lastRun() != null)
        .toList();
  }

  /** All runs recorded for a repository, newest-first. */
  public List<CiRun> runsFor(String repoId) {
    return DbRetry.call(
        "run listing for repository " + repoId,
        () -> QuarkusTransaction.requiringNew().call(() -> runs.listByRepoIdNewestFirst(repoId)),
        retryDeadline());
  }

  /**
   * The most runs one repository listing answers with, and what an absent {@code ?limit=} means
   * (qits-3468).
   *
   * <p>An absent limit used to mean "the repository's whole history", and that is what ran qits-ci
   * out of heap for a repository with a long one. The listing is a page now, never a history dump:
   * a larger ask is <b>clamped, not rejected</b> — {@link #MAX_FINISHED_LIMIT}'s reasoning, the
   * parameter is a bound rather than a promise of n rows — and no ask at all gets the same bound.
   * Five hundred is several weeks of the busiest repository's runs, which keeps both clients that
   * omit the limit (the CLI's run-id prefix lookup and its filtered listing, the runs page's
   * re-ask) answering what they meant in practice.
   */
  public static final int MAX_REPOSITORY_RUNS_LIMIT = 500;

  /**
   * A repository's newest runs as LISTING rows, newest first — the read behind {@code GET
   * /ci/api/runs?repositoryId=}. The rows carry only the columns a listing serves (see {@link
   * CiRunRepository#listListingRowsByRepoIdNewestFirst}): they are detached and partial, for
   * mapping only.
   *
   * @param limit how many to answer with, or null for {@link #MAX_REPOSITORY_RUNS_LIMIT}. Clamped to
   *     {@link #MAX_REPOSITORY_RUNS_LIMIT}.
   * @throws BadRequestException if a limit is given and is not positive — zero rows is a question
   *     nobody asks, and a negative bound is a caller bug rather than an empty answer
   */
  public List<CiRun> runsFor(String repoId, Integer limit) {
    int asked = limit == null ? MAX_REPOSITORY_RUNS_LIMIT : limit;
    if (asked <= 0) {
      throw new BadRequestException("Invalid limit");
    }
    int bounded = Math.min(asked, MAX_REPOSITORY_RUNS_LIMIT);
    return DbRetry.call(
        "run listing for repository " + repoId,
        () ->
            QuarkusTransaction.requiringNew()
                .call(() -> runs.listListingRowsByRepoIdNewestFirst(repoId, bounded)),
        retryDeadline());
  }

  /**
   * Every repository this instance has recorded a run for, ascending — the read surface behind
   * {@code GET /ci/api/repositories}.
   *
   * <p>Sorted here rather than left to the caller so the response is stable across calls and across
   * instances: a client diffing "which repositories have CI activity" against the projects registry
   * must not see the set reorder because the query planner did.
   *
   * <p>These are ids qits-ci <b>observed</b> on its own runs, not repositories it owns. It is
   * deliberately narrower than {@link CiCandidateRepos#candidates()}, which also counts the bare
   * caches on disk: a repository ci once fetched for but never recorded a run against has no CI
   * history to explore, and listing it here would promise one.
   */
  public List<String> repositoryIds() {
    return DbRetry.call(
        "repository id listing",
        () -> QuarkusTransaction.requiringNew().call(this::sortedRepoIds),
        retryDeadline());
  }

  /**
   * {@link #repositoryIds} without the patience, so {@link #repositorySummaries} can read the ids
   * inside its own transaction and its own retry rather than nesting one retry in another.
   */
  private List<String> sortedRepoIds() {
    return runs.distinctRepoIds().stream().sorted().toList();
  }

  /**
   * The run, or 404.
   *
   * <p>The {@link NotFoundException} is raised inside the retry and is not retried: {@code DbRetry}
   * waits on connection failures only, so an absent run is still one immediate 404.
   */
  public CiRun requireRun(String runId) {
    return DbRetry.call(
        "run lookup " + runId,
        () ->
            QuarkusTransaction.requiringNew()
                .call(
                    () ->
                        runs.findByIdOptional(runId)
                            .orElseThrow(() -> new NotFoundException("No such CI run: " + runId))),
        retryDeadline());
  }

  /** A run's steps in declaration order. */
  public List<CiStep> stepsFor(String runId) {
    return DbRetry.call(
        "step listing for run " + runId,
        () -> QuarkusTransaction.requiringNew().call(() -> steps.listByRunIdOrdered(runId)),
        retryDeadline());
  }

  /** Keeps the LAST {@code maxChars} chars (a step's tail is where the failure is), marked. */
  public static String tail(String output, int maxChars) {
    if (output == null || output.length() <= maxChars) {
      return output;
    }
    return TRUNCATION_MARKER + output.substring(output.length() - maxChars);
  }

  private static String firstLine(String output) {
    if (output == null || output.isBlank()) {
      return "(no output)";
    }
    String trimmed = output.strip();
    int newline = trimmed.indexOf('\n');
    return newline < 0 ? trimmed : trimmed.substring(0, newline);
  }

  /**
   * The listener a step is run with: it exists to take the two host-side timestamps at the moments
   * the plan pins them to — {@code RunStep} sent, terminal frame received — rather than around the
   * blocking call, which would fold an image pull and a clone into "the step started".
   *
   * <p>Chunks are ignored here on purpose. The live surface is the runner's own relay, which lives
   * beside the socket the chunks arrive on; this module has no business holding a second copy of an
   * unbounded stream. Both fall back to a sane instant so a step that failed before it ever started
   * still gets an honest row.
   */
  private final class Stamps implements CiStepRunner.StepListener {

    private final String runId;
    private final int stepIndex;
    private final Instant began = Instant.now();
    private volatile Instant started;
    private volatile Instant finished;
    private volatile String daemonId;

    /** {@code started} is an inherited step's recorded start, null for every other step. */
    Stamps(String runId, int stepIndex, Instant started) {
      this.runId = runId;
      this.stepIndex = stepIndex;
      this.started = started;
    }

    @Override
    public void onLaunched(String daemonId, String tokenSubject) {
      recordLaunch(runId, stepIndex, daemonId, tokenSubject);
      // After the record, not before: a launch that could not be recorded is a step never sent, and
      // launched() must say so to runSteps (qits-2163).
      this.daemonId = daemonId;
    }

    /**
     * Whether the step may have reached its daemon: its launch was recorded, or the host sent it
     * (an inherited step's recorded start counts). False is "nothing of this step ran" (qits-2163).
     */
    boolean launched() {
      return daemonId != null || started != null;
    }

    @Override
    public void onStarted() {
      started = Instant.now();
      String launched = daemonId;
      if (launched != null) {
        recordStarted(runId, launched, started);
      }
    }

    @Override
    public void onChunk(String text) {
      // The relay is the live surface; the row carries the tail the runner accumulated.
    }

    @Override
    public void onFinished() {
      finished = Instant.now();
    }

    Instant startedAt() {
      return started != null ? started : began;
    }

    Instant finishedAt() {
      return finished != null ? finished : Instant.now();
    }
  }

  /**
   * The builds among {@code candidates}, in their order — every run but a runner's health check,
   * which a runner's ordinary reservation and the queue's forecast both leave out.
   */
  static List<CiRun> builds(List<CiRun> candidates) {
    return candidates.stream().filter(run -> !run.healthCheck()).toList();
  }
}
