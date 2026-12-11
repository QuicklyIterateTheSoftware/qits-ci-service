package eu.wohlben.qits.ci.control;

import eu.wohlben.qits.ci.control.CiPipeline.CiStepDecl;
import eu.wohlben.qits.ci.control.CiReleaseSlots.SlotArtifact;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Compiles a repository's {@link CiReleaseSlots} plus an archetype recipe into the <b>two ordinary
 * trigger documents</b> the release cycle is: the QA pipeline that gates a release request, and the
 * release pipeline that publishes.
 *
 * <p><b>Two documents, two PHASES of one pipeline.</b> A release is one pipeline: phase one is the
 * QA a release request is gated on, phase two is the publish at the released tag, and phase three is
 * the deploy, which is qits-deployments' own release request and is declared nowhere near here.
 * Between two phases sits a gate — CI, approval, publish, deployment — and <b>a gate delays, it does
 * not fail</b>. So the pair this class emits is the first two phases of one thing, never two
 * independent pipelines that share a file.
 *
 * <p><b>Nothing in the composed text names a phase, and that is the DSL's boundary.</b> {@link
 * CiReleaseSlots} declares slots and these documents declare events; which phase a run is, is the
 * <b>engine's</b> word, recorded when the run is accepted and derived from the triggering event
 * alone. So a run composed from {@code release:} and a run from a repository's own hand-written
 * {@code ci-event-*.yml} on the same event are the same phase — which is why a phase must never be
 * inferred here from which slot produced a document.
 *
 * <p><b>A pure function.</b> No clock, no config, no lookup, no logging — inputs in, two strings
 * out, the same two strings every time. That is what makes the golden-file tests a regression net
 * rather than a snapshot: a diff in a composed document is a reviewable fact about a change to this
 * class, and nothing else can move it.
 *
 * <p><b>The platform's half of a composed pipeline is THIS CLASS, and that is what lets a recipe be
 * read from the revision under test.</b> The prelude and the postlude are emitted here, in Java,
 * and no file in any repository contributes to them. An archetype recipe contributes only what a
 * slot file can: slot steps, {@code artifacts:} and {@code userflows:} — every one of which a
 * repository may already replace wholesale in its own {@code release.yml}. So a repository carrying
 * its own copy of a recipe ({@link CiReleaseArchetypes}) gains nothing over one that overrides a
 * slot, and the recipe this class is handed may be the repository's own or the one packaged into
 * qits-ci without the composition caring which.
 *
 * <h2>What is composed, and why the platform may own it</h2>
 *
 * <p>{@code event:}, {@code when:} and {@code checkout:} are identical in all 78 release files of
 * the fleet after normalising the repository's own name. That measurement is the whole licence: they
 * are platform process wearing a per-repository costume, so the composer writes them and no
 * repository restates them.
 *
 * <ul>
 *   <li>QA — {@code event: ReleaseRequestChanged}, {@code when: [{repoName: {exact: …}}]} once with
 *       {@code preRun} absent and once with it {@code DONE} ({@link #RELEASE_REQUEST_PRE_RUN_PATH}:
 *       a fold whose automations are still to come builds nothing), {@code checkout: {branch:
 *       backingBranch, sha: mergedSha}}. No {@code optional:}: a request naming no fold has nothing
 *       to gate.
 *   <li>release — {@code event: SCMRelease}, {@code when: [{repository: {exact: …}}]}, {@code
 *       checkout: {branch: version, sha: commitSha}}. No {@code optional:} either, and the removal
 *       is the paragraph below.
 * </ul>
 *
 * <p><b>{@code optional: true} used to be on the release half and is GONE.</b> The comment is kept
 * rather than deleted with the line, because what it said was true when it was written: {@code
 * commitSha} is an additive component of {@code SCMRelease}, so a release published before it
 * existed carries none, and the flag made such an event fall back to {@code main}'s head rather
 * than cost a release pipeline its run. Two things ended it.
 *
 * <p>The compatibility it advertised is <b>unreachable for a composed document</b>. A composed
 * pipeline is read at the revision the event names — {@code CiEventTriggerService.releaseRevision},
 * since the release-slots fix — so an event with no usable {@code commitSha} reads no {@code
 * release.yml}, composes no document, and there is no {@code checkout:} for a flag to soften. The
 * flag could only ever fire on the half-missing payload (a usable {@code commitSha} and no usable
 * {@code version}), which is not the case it was written for.
 *
 * <p>And what it did in that case was the defect one layer down: dispatch a RELEASE run at {@code
 * main}'s head with its checkout stripped. <b>A release pipeline must be composed from, and run
 * against, the revision actually being built</b> (owner ruling), and {@code main} is a different
 * revision wearing the event's name. So the composed release half declares the pair plainly and an
 * event that does not carry it gets the same answer every other unresolvable checkout gets: one
 * WARN and no run.
 *
 * <p><b>The flag itself is not retired</b> — {@code CiEventTriggerParser} still accepts it, and a
 * hand-written {@code ci-event-*.yml} in repository B reacting to repository A's {@code
 * SoftwareRelease} still uses it. That is not a release run of B: B builds its own {@code main},
 * which is the only revision the event names for it. Nothing composed declares it.
 *
 * <p>The two spell the repository differently — {@code repoName} and {@code repository} — because
 * the two events do, and both carry the repository's public NAME. That asymmetry is copied from the
 * fleet rather than invented here.
 *
 * <h2>The step, and the heredoc that makes a repository's script data</h2>
 *
 * <p>Every composed step is <b>platform prelude + the declared script as DATA + platform
 * postlude</b>. The script is written to {@value #SLOT_SCRIPT} through a quoted heredoc and executed
 * as a child shell under {@code -eu}, which buys three things at once: the wrapper's own {@code set
 * -eu} is not something a repository can turn off, nothing in the script is expanded on its way into
 * the file, and a script that calls {@code exit 0} ends itself rather than the step — so the
 * postlude still runs, which is what makes "SBOM before green" true by construction rather than by
 * ordering discipline in 47 repositories.
 *
 * <h2>An image without bash</h2>
 *
 * <p><b>The composer cannot see inside an image, so every dependency the wrapper has on the image's
 * contents is decided at RUN time, in the emitted text itself.</b> Nearly every step image on the
 * platform is a {@code qits/build-images/*} the platform builds and can guarantee. One repository
 * legitimately is not: qits-build-images-oci builds those images, so it cannot run on one without
 * bootstrapping itself, and runs on upstream {@code docker:28-dind} — which carries {@code /bin/sh}
 * and {@code /bin/ash} but no {@code /bin/bash}, and {@code wget} but no {@code curl}.
 *
 * <p>So the runner is {@code bash} where bash exists and {@code sh} where it does not, and the CLI
 * fetch is {@code curl} then {@code wget} then a named refusal. Both checks are {@code command -v},
 * which is POSIX and present in every shell either arm can be running under. The consequence is
 * stated rather than hidden: <b>a declared script that uses a bashism will fail on an image with no
 * bash</b>, and that is the repository's own business — the wrapper runs a script, it does not
 * translate one. A per-repository flag would have been the wrong shape twice over: it asks an author
 * to restate a fact about an image they usually did not build, and it is wrong the moment the image
 * changes underneath the declaration.
 *
 * <p><b>This is the second half of a pair, not a new idea.</b> qits-ci-daemon already probes for
 * bash and runs the step's outer script under {@code sh} when it is absent — same fallback, same
 * argument, named after the same image ({@code Workspace.probeTooling}). What was left was the text
 * INSIDE that script, which said {@code bash} and {@code curl} unconditionally and so died on the
 * one image the daemon had been taught to accept.
 *
 * <p>Nothing here needs {@code jq} any more, and that is deliberate rather than lucky: the CLI's
 * version used to be read out of qits-artifacts' daemons listing with it, and became a pom pin
 * injected as {@code $QITS_ARTIFACTS_CLI_VERSION}. There is no JSON left in the emitted text to
 * parse, so there is no {@code jq} fallback to write.
 *
 * <p><b>A script containing the delimiter is a {@link CiConfigException}, never a corrupted
 * wrapper.</b> That is the one way a quoted heredoc can be escaped from, so it is refused at
 * composition, loudly, naming the file the script came from.
 *
 * <h2>What reaches a script, and what does not</h2>
 *
 * <p><b>Environment, in every case but the declarations.</b> A step reads {@code $QITS_VERSION}
 * (seeded by {@code CiRunService} from the triggering event — the three inconsistent {@code jq}
 * grammars in the fleet die with it), {@code $QITS_CI_REPO_NAME}, {@code $QITS_DOMAIN} (the one
 * address input: every platform host is code under it, qits-731), {@code
 * $QITS_ARTIFACTS_CLI_PACKAGE} and the run's credential files. The exceptions
 * are what {@code release.yml} declares about its artifacts and contracts — an artifact's {@code
 * type}/{@code name}, its {@code sbom:}, {@code path:}, {@code link:} and {@code include:}, and a
 * contract tree's application, provider, {@code from:}, {@code entities:}, {@code database:} and
 * {@code routes.from:} — which are interpolated into the postlude: held to {@link
 * CiReleaseSlotParser#SCRIPT_SAFE} (or {@link
 * CiReleaseSlotParser#INCLUDE_SAFE} for a glob) at parse time and single-quoted here, so the value
 * cannot be anything but a word.
 *
 * <h2>The publishing postlude (qits-620)</h2>
 *
 * <p><b>The platform uploads every maven and npm artifact, packs every contract and publishes every
 * {@code @apidocs} document; a recipe only builds.</b> On the LAST step of the release slot, after the
 * declared script, the postlude calls the qits CLI: one {@code qits artifacts publish maven|npm} per
 * maven or npm entry in {@code link:} dependency order (an {@code if-changed} link group asked with
 * {@code --dry-run} first, so it publishes together or not at all), then one {@code contract} per contract
 * package, then {@code contract-docs} when golden masters are declared, then one {@code docs submit
 * --dir --if-changed} for the {@code @routes/<application>} site when {@code contracts.routes:} is
 * declared (qits-1948; no announcement row, see {@link CiContracts}) — preceded, in a repository
 * whose root holds {@code .baselines/}, by {@code qits artifacts baselines pull --include
 * '<from>/**'}, which turns the freezes that repository keeps in the blob store back into files
 * (qits-3013) — then one {@code docs submit
 * --dir .qits-sourcemaps} for a {@code @sourcemaps/<application>} entry (qits-2765, every version,
 * never {@code --if-changed}), then one {@code docs submit --openapi} per {@code @apidocs} entry
 * naming its file. Each call fails the step on a non-zero
 * exit.
 *
 * <h2>The changelog (qits-893)</h2>
 *
 * <p><b>Every release publishes a changelog, and it closes the publish block.</b> After every
 * artifact, contract and docs publish comes {@code qits artifacts publish changelog --version
 * "$QITS_VERSION"} with the same provenance {@code --meta} the docs bundle carries, behind a {@code
 * command -v qits} guard that names the cause when the step holds no CLI; only the SBOM submits and
 * presence checks follow it, as they follow every publish. It is required: a red
 * publish is a red release run and a failed PUBLISH gate. So the publish block is no longer
 * conditional on what a repository declares — every release phase's last step carries it — and a
 * composition with <b>no {@code release:} slot</b> at all gets a synthesised one-step release half
 * ({@link #CHANGELOG_ONLY_IMAGE}, script {@code :}) whose only publish is that changelog. It used to
 * get no release document, and an SPA frontend or a CLI released without one ever being recorded.
 *
 * <p><b>Only composed documents carry it.</b> A repository's own hand-written {@code
 * ci-event-*.yml} on {@code SCMRelease} is a trigger file this class never sees, so it would run
 * beside the composed half without publishing one; none exists today.
 *
 * <h2>The SBOM postlude (qits-621)</h2>
 *
 * <p><b>Every release step submits every declared SBOM it holds, and the last step checks that each
 * one arrived.</b> The composer cannot see which step writes a document: an image or daemon SBOM
 * ({@code .sbom/sbom.json}, {@code out/sbom.json}) comes out of a {@code build: true} step, a jar's
 * ({@code <module>/target/sbom.json}) out of the last step, which runs maven — so no single step
 * reaches both. Each step's postlude therefore carries one {@code qits artifacts publish sbom
 * submit}, guarded by {@code [ -f <path> ]}, per entry declaring {@code sbom:}; a re-submit is
 * idempotent (first write wins). The LAST step then asks {@code qits artifacts publish exists sbom}
 * for every such entry and fails, naming the entry and its declared path, when no step produced it —
 * which is what keeps the file guard from turning a missing SBOM into a silent green.
 *
 * <p>The postlude runs only after the declared script exited 0 (the wrapper is {@code set -eu}), as
 * it always has; it is the release phase's alone, and a QA step's report hook (below) is not one. On the last step the publishes come first, so a submitted SBOM always describes
 * something that was uploaded. An {@code if-changed} entry is the exception to "every step": its
 * submit and its presence check sit on the publishing step alone and run only when its publish
 * answered {@code published <v>} — {@code unchanged since <v>} published nothing at this version,
 * so there is nothing to submit and nothing to find.
 *
 * <h2>The QA report hook (qits-754)</h2>
 *
 * <p><b>Every QA step submits its reports whatever its exit code, and the exit code stays the
 * declared script's.</b> A {@code release-request:} step runs the declared script between {@code set
 * +e} and {@code set -e}, keeps its code in {@code qits_step_exit}, writes {@value #REPORT_HOOK}
 * through a quoted heredoc and runs it as {@code sh <hook> "$qits_step_exit" || echo …}, then ends
 * with {@code exit "$qits_step_exit"}. A red build is exactly the one whose test results somebody
 * wants to read, so the hook cannot wait for green; and nothing the hook does — a CLI that cannot be
 * fetched, an image with neither curl nor wget, a refused upload — can move the verdict, because the
 * {@code ||} absorbs its failure and the last line re-states the captured code.
 *
 * <p>The hook fetches the pinned CLI the way the release prelude does — the same store, the same
 * {@code $QITS_ARTIFACTS_CLI_PACKAGE}/{@code $QITS_ARTIFACTS_CLI_VERSION}, the run's {@code
 * $QITS_TOKEN} as bearer, curl then wget — but <b>soft</b>: every failure is a printed line and a
 * non-zero exit of the hook, never of the step. It goes into {@value #REPORT_CLI_DIR}, not onto
 * {@code PATH}, and then calls {@code qits ci report submit --exit-code "$1"}; the CLI finds the run
 * and the step in {@code $QITS_CI_RUN_ID}/{@code $QITS_CI_STEP_INDEX} and its bearer through {@code
 * $QITS_PUBLISH_TOKEN_COMMAND}, all inherited from the step's environment. With no CLI package
 * configured it says reports were skipped and succeeds. Release-phase documents carry no hook and
 * are unchanged: their postlude still runs only after the declared script exited 0.
 *
 * <h2>The qits CLI on a slot step, and the QA output check (qits-1179)</h2>
 *
 * <p><b>{@code qits-cli: true} on a slot step</b> fetches the pinned CLI onto {@code PATH} before
 * the declared script, with {@link CliFetch#AUTOMATION}'s text: a step that asked for the CLI cannot
 * run without it. A release step already gets the CLI from its prelude; there the key makes that
 * fetch hard on the package too.
 *
 * <p><b>{@code check-outputs: [<kind>…]} on a QA step</b> checks release outputs the platform can
 * regenerate ({@link #OUTPUT_CHECK_PATHS}). After the declared script exits 0, each kind's
 * <b>generator</b> runs — the {@code script:} of its automation kind file, {@code
 * platform-pipelines/automations/<kind>.yml}, verbatim, so the check and the regeneration cannot
 * disagree — and then {@code git status --porcelain --untracked-files=all} over the kind's paths.
 * Any change there means the committed output is stale: the step prints one line naming the stale
 * kinds, the {@code qits release-request regenerate} call for each, and — so the actual content
 * change is visible rather than just the status line that named it — the {@code git diff} of the
 * same paths, capped at 200 lines (qits-2056), and exits 1. A generator that
 * fails (a real test failure, for screenshots) fails the step with its own code and is never called
 * stale. Nothing is regenerated or committed here. The check runs before the report hook, so the
 * hook still runs and reports the step's final code. A kind whose kind file declares {@code
 * qits-cli: true} gets the CLI as if the step had declared it. Each stale kind is also written as
 * one {@code <kind><TAB><regenerate command>} line to {@link #STALE_OUTPUTS_FILE}, exported as
 * {@code QITS_CI_STALE_OUTPUTS}, which the hook's CLI submits as a {@code stale-outputs} report
 * (qits-1920).
 *
 * <h2>The golden-master coverage check (qits-1940)</h2>
 *
 * <p><b>Every HTTP operation a {@code java-service} provider serves has at least one golden
 * master.</b> The operations are the ones in {@code docs/openapi.yml}, which the service's own suite
 * rewrites during the QA step's verify; the golden masters are the ones {@code
 * golden-masters/index.json} lists. So the rule can only be checked AFTER the suite, on the step
 * that ran it, and it is composed there: on the QA slot's last step, after the declared script and
 * after the output check, before the report hook, {@code qits contracts coverage --out} {@link
 * #UNCOVERED_OPERATIONS_FILE} — plus {@code --no-golden-masters} when {@code contracts:} declares no
 * golden masters, and {@code --index <from>index.json} when they are declared {@code from:}
 * anywhere but {@code golden-masters/}. It runs only when the declared script exited 0 (a red suite
 * exported no document worth reading), whatever the output check made of the step. The file is
 * exported as {@code QITS_CI_UNCOVERED_OPERATIONS}, removed first, and the hook's CLI submits it
 * as a {@code golden-master-coverage} report: absent is not reported, empty is a clean pass.
 *
 * <p><b>Not applicable without golden masters AND without an OpenAPI (qits-2602).</b> A {@code
 * java-service} whose {@code contracts:} declares no golden masters and whose suite exported no
 * {@code docs/openapi.yml} serves nothing to cover — qits-agents-daemon serves no HTTP and declares
 * only pacts — and the CLI, which always reads the document, would exit 1 on its absence and gate
 * every release of it. So for that case only the composed text tests {@code [ -f docs/openapi.yml
 * ]} first and, when it is absent, prints one line saying the check is not applicable, never calls
 * the CLI, leaves the uncovered file absent (not reported) and the step's code untouched, in either
 * mode. An HTTP service that exports its OpenAPI but records no golden masters is still checked,
 * with {@code --no-golden-masters}: every operation uncovered, which is the honest answer. A
 * repository that declares golden masters gets no such test — a missing document there is a broken
 * export, and the check says so as before.
 *
 * <p><b>Per archetype, not per repository.</b> It is composed for a repository whose {@code
 * release.yml} names one of {@link #COVERAGE_ARCHETYPES} — {@code java-service} and, since epic
 * qits-3101, {@code go-service} — and for no other, and there is no key to turn it
 * off. A repository that replaces the QA slot keeps it: the check goes on the slot's LAST step
 * whichever document the slot came from, because the verify is last in every one of them (a failing
 * step skips everything after it), and it implies the CLI on that step the way a kind file's {@code
 * qits-cli: true} does, so a slot that never declared the key still has {@code qits} on {@code
 * PATH}.
 *
 * <p><b>The mode is the platform's: {@value #COVERAGE_GATE_PROPERTY}</b>, default {@code true}
 * since qits-1942, handed in by the caller like the consistency refusal below so this class reads
 * no config. It is written into the composed text, so the run's stored snapshot says which mode it
 * ran in, and a retry runs it the same way.
 *
 * <ul>
 *   <li><b>report</b> ({@code false}): the CLI's output is printed, and whatever its exit code —
 *       {@code 0}, {@code 3} (uncovered), {@code 1} (input missing or malformed), {@code 2} (a CLI
 *       too old to know the verb) or even {@code command not found} — the step's result is
 *       unchanged; a non-zero code adds one line saying the check is report-only.
 *   <li><b>gate</b> ({@code true}): {@code 3}, {@code 1}, {@code 2} (named as the pinned CLI
 *       lacking {@code qits contracts coverage}) and any other non-zero code print one line naming
 *       the outcome and make the step exit 1 — through {@code qits_step_exit}, as the output check
 *       does, so the report hook still runs and reports it. A step already red keeps its own code.
 * </ul>
 *
 * <h2>The QA consistency refusal (qits-1400)</h2>
 *
 * <p><b>A fold {@link CiReleaseConsistency} refuses composes a QA half that fails first.</b> The
 * caller reads the fold's {@code deployments.yml} and hands the sentence in; the first QA step then
 * prints it and exits 1 right after {@code set -eu}, before the prelude, the declared script or the
 * report hook. The rest of the document is composed as usual, so the refusal is one readable block
 * in the stored text rather than a different pipeline, and the release half is untouched. The pact
 * parity check ({@link CiPactParity}, qits-2465) refuses the same way, joined below the consistency
 * sentence when both refuse; a refusal of several lines is printed one line per {@code echo}.
 *
 * <p><b>A fold whose own {@code release.yml} is refused gets the same red QA run (qits-3658)</b>
 * — a file that does not parse, names an archetype that is nowhere, or does not compose. There is
 * no declaration to compose around, so {@link #refusal} composes the QA half alone: the same
 * selection and checkout, one step that declares nothing, and the same refusal block first. It used
 * to be no run at all, which left the request's CI pending with nothing to retry.
 */
public final class CiReleaseComposer {

  /** The QA half's event: qits-projects announces one per successful re-fold of a request. */
  public static final String RELEASE_REQUEST_EVENT = CiRunService.RELEASE_REQUEST_EVENT_NAME;

  /**
   * The release half's event.
   *
   * <p>Spelled as a string for the reason {@code CiRunService.TAG_EVENT_NAME} is: {@code ci} holds
   * no compile-time knowledge of another context, and qits-projects publishes no vocabulary jar. The
   * guard is {@code bus/ScmReleaseContractTest} over in the module where the record is on the
   * classpath.
   */
  public static final String RELEASE_EVENT = "SCMRelease";

  /**
   * The four payload paths the composed {@code checkout:} blocks name — the QA half's pair and the
   * release half's.
   *
   * <p><b>Constants rather than literals because a second reader arrived.</b> The engine has to know
   * which revision an arriving release event is <em>about</em> before it can compose anything at
   * all: the repository's {@code release.yml} is read at the rev the composed run will check out,
   * which is the rev these paths resolve to in the payload. Spelling them twice — once in the text
   * emitted here, once in that resolution — is two things that must always agree and nothing to make
   * them agree. See {@code CiEventTriggerService.releaseRevision}.
   */
  public static final String RELEASE_REQUEST_BRANCH_PATH = "backingBranch";

  /** @see #RELEASE_REQUEST_BRANCH_PATH */
  public static final String RELEASE_REQUEST_SHA_PATH = "mergedSha";

  /**
   * The release half's ref path: a <b>tag name</b>, which is a ref name like any other — the engine
   * and the daemon hold no concept of a tag.
   *
   * @see #RELEASE_REQUEST_BRANCH_PATH
   */
  public static final String RELEASE_BRANCH_PATH = "version";

  /** @see #RELEASE_REQUEST_BRANCH_PATH */
  public static final String RELEASE_SHA_PATH = "commitSha";

  /**
   * The QA half's <b>pre-run</b> field: whether the release request's automations have finished on
   * this fold (qits-1133). qits-maintenance runs a request's automations — the dependency bump, the
   * regenerations — BEFORE its QA, so a fold announced while they are still to come is announced
   * with {@value #PRE_RUN_PENDING} and must build nothing: the automations' own commits re-fold the
   * request, and that fold (or the one announced once they are done) is the one QA is about.
   *
   * <p><b>The composed {@code when:} is two groups of the EXISTING vocabulary, and both halves of
   * that are deliberate.</b> It reads "the field is absent, or it is {@value #PRE_RUN_DONE}":
   *
   * <pre>{@code
   * when:
   *   - repoName: { exact: <repo> }
   *     preRun: { exists: false }
   *   - repoName: { exact: <repo> }
   *     preRun: { exact: DONE }
   * }</pre>
   *
   * <ul>
   *   <li><b>Absent builds</b>, exactly as every fold did before the field existed — the rollout
   *       arm: a qits-projects that has not shipped the field is a qits-projects with no pre-run, and
   *       its QA must not stop.
   *   <li><b>A value is an allow-list of one, not "anything but PENDING".</b> An unknown word is a
   *       pre-run state this qits-ci does not know to be finished, and building on it is the QA of a
   *       fold that is about to be replaced; a missed build of a request whose next announcement
   *       says {@value #PRE_RUN_DONE} costs a moment, a premature verdict costs a gate read against
   *       the wrong fold.
   *   <li><b>No new matcher.</b> A negation would have been a parser, an evaluator arm and a word in
   *       the DSL; worse, the composed text is the run's stored snapshot, reparsed at a restart and
   *       on a fallback retry — so a word an older qits-ci cannot parse would turn a rollback into
   *       {@code TRIGGER_UNREADABLE} cancellations. {@code exists} and {@code exact} parse
   *       everywhere this text could be read back.
   * </ul>
   *
   * <p>The repository condition is restated in each group because groups OR and conditions within a
   * group AND; there is no way to factor it out, and there should not be one.
   */
  public static final String RELEASE_REQUEST_PRE_RUN_PATH = "preRun";

  /** @see #RELEASE_REQUEST_PRE_RUN_PATH */
  public static final String PRE_RUN_DONE = "DONE";

  /** @see #RELEASE_REQUEST_PRE_RUN_PATH */
  public static final String PRE_RUN_PENDING = "PENDING";

  /** Where a composed step writes the repository's own script before running it. */
  static final String SLOT_SCRIPT = "/tmp/qits-slot.sh";

  /** Where the target mounts a CI lease's cache volumes ({@code m2}, {@code pnpm}) (qits-1655). */
  static final String CACHE_ROOT = "/caches/";

  /** The quoted heredoc delimiter. A script containing it is refused — see the class javadoc. */
  static final String HEREDOC_DELIMITER = "QITS_SLOT_EOF";

  /**
   * Where the platform prelude installs the qits CLI on a release-phase step — the binary as {@code
   * qits}, plus a {@code qits-publish} symlink for compatibility with a script written against the
   * old name. A QA step that needs the CLI gets it here too.
   *
   * <p>Public for one reader: {@code QitsCliPinIT} moves exactly this text into its scratch
   * directory, so the stand-in CLI it installs never lands where a real step keeps its CLI.
   */
  public static final String CLI_DIR = "/tmp/qits-bin";

  /**
   * Where a QA step's report hook is written before it runs (qits-754) — a file, like {@link
   * #SLOT_SCRIPT}, so its {@code exit} and its positional parameters are its own.
   */
  static final String REPORT_HOOK = "/tmp/qits-report-hook.sh";

  /** The quoted heredoc delimiter the report hook is written through. Platform text only. */
  static final String REPORT_HOOK_DELIMITER = "QITS_REPORT_HOOK";

  /**
   * Where a QA step's report hook fetches the qits CLI: {@link #CLI_DIR}'s layout (the binary as
   * {@code qits}) in a directory of its own, so it neither lands on nor shadows anything a declared
   * script put on its own {@code PATH}.
   */
  static final String REPORT_CLI_DIR = "/tmp/qits-cli";

  /**
   * Where every mode of {@link #cliFetch} caches the qits CLI per version (qits-2101): the target's
   * {@code ci-daemon} cache volume, which the bootstrap already caches the ci daemon in ({@code
   * CiSlotSettings.BOOTSTRAP}, qits-1809) — the same mount, so no runner change, and file names of
   * its own ({@code qits-cli-<version>}) that the daemon's prune never matches, nor this one the
   * daemon's. Every lease on the target can write it, so nothing read from it runs before its copy
   * matches the platform's digest, {@code $QITS_ARTIFACTS_CLI_SHA256} (qits-3425; see {@link
   * #cliDownload}).
   *
   * <p>Public for the tests that execute a composed fetch ({@code QitsCliPinIT} among them): each
   * moves exactly this text to a scratch path, because a QA step running them may have the real
   * volume mounted, and a stand-in CLI cached there under a real version would be every later
   * step's CLI on that target.
   */
  public static final String CLI_CACHE_DIR = CACHE_ROOT + "ci-daemon";

  /** How many times {@link #cliDownload} tries the store before the step's failure line. */
  static final int CLI_FETCH_ATTEMPTS = 5;

  /** The pause between two of {@link #cliDownload}'s attempts, in seconds. */
  static final int CLI_FETCH_RETRY_SECONDS = 3;

  /**
   * Where a release-phase prelude downloads the qits CLI from: the daemons store of qits-artifacts'
   * public name, {@code registry.qits.$QITS_DOMAIN} (qits-731). The host is code under the domain,
   * never a variable a step is handed, so nothing in a step's environment can move the download.
   * Public for one reader: {@code QitsCliPinIT} substitutes its stub store for exactly this text in
   * the composed script it runs, which is a seam no step can reach.
   */
  public static final String CLI_DOWNLOAD_BASE =
      "https://registry.qits.$QITS_DOMAIN/artifacts/daemons/";

  /**
   * Where every composed step's prelude writes the lockfile origin check before running it — see
   * {@link #lockfileOriginCheck()}. A file rather than inline text so a recipe that materialises a
   * submodule after the prelude has run (java-service's webui) can run the same check again over the
   * tree it now has.
   */
  public static final String LOCKFILE_CHECK = "/tmp/qits-lockfile-origins.sh";

  /** The quoted heredoc delimiter the check is written through. Platform text, never a script's. */
  static final String LOCKFILE_CHECK_DELIMITER = "QITS_LOCKFILE_EOF";

  /**
   * Where every composed step's prelude writes the migration version check before running it — see
   * {@link #migrationVersionCheck()}. A file for the same reason as {@link #LOCKFILE_CHECK}: a recipe
   * can run it again over a tree it has changed.
   */
  public static final String MIGRATION_CHECK = "/tmp/qits-migration-versions.sh";

  /** The quoted heredoc delimiter the migration check is written through. */
  static final String MIGRATION_CHECK_DELIMITER = "QITS_MIGRATION_EOF";

  /**
   * Where every composed step's prelude writes the Go module origin check before running it — see
   * {@link #goModuleOriginCheck()}. A file for the same reason as {@link #LOCKFILE_CHECK}: the Go
   * recipes run it again after they set their own environment.
   */
  public static final String GO_MODULE_CHECK = "/tmp/qits-go-origins.sh";

  /** The quoted heredoc delimiter the Go module origin check is written through. */
  static final String GO_MODULE_CHECK_DELIMITER = "QITS_GO_ORIGINS_EOF";

  /**
   * The kinds a QA step's {@code check-outputs:} may name, each with the paths its output lives
   * under: the {@code git status} pathspecs the check reads. They are the paths qits-maintenance
   * commits for the same kind, so "changed here" means "the regeneration would commit something".
   */
  public static final Map<String, List<String>> OUTPUT_CHECK_PATHS = outputCheckPaths();

  private static Map<String, List<String>> outputCheckPaths() {
    Map<String, List<String>> paths = new LinkedHashMap<>();
    paths.put("entity-diagram", List.of("docs/database"));
    paths.put(
        "screenshot-baselines",
        List.of(
            ":(glob)**/__screenshots__/**",
            ":(glob)**/testing/browser/renderer.txt",
            ":(glob)**/testing/browser/routes.json",
            ":(glob)**/testing/browser/freezes/**"));
    paths.put("cli-tapes", List.of(":(glob)tapes/golden/**", ":(glob)tapes/recordings/**"));
    // A Go consumer's recorded pacts (qits-3737): go-service's QA leaves TestOwnPacts out of its own
    // run and checks them here, so a stale pact is reported as the pacts-go kind.
    paths.put("pacts-go", List.of(":(glob)pacts/*.json"));
    return java.util.Collections.unmodifiableMap(paths);
  }

  /** Where a QA step writes one kind's generator before running it: {@code <prefix><kind>.sh}. */
  static final String OUTPUT_CHECK_PREFIX = "/tmp/qits-check-";

  /** The quoted heredoc delimiter a generator is written through. */
  static final String OUTPUT_CHECK_DELIMITER = "QITS_CHECK_EOF";

  /**
   * Where a QA step with output checks records its stale kinds (qits-1920): one line per kind,
   * {@code <kind><TAB><regenerate command>}, exported as {@code QITS_CI_STALE_OUTPUTS} so the
   * report hook's {@code qits ci report submit} can submit them as a {@code stale-outputs} report.
   * A step without checks never exports it, and an older CLI ignores it.
   */
  static final String STALE_OUTPUTS_FILE = "/tmp/qits-stale-outputs.tsv";

  /**
   * The release archetypes whose QA carries the golden-master coverage check (qits-1940): the
   * recipe a {@code release.yml} names in {@code archetype:}, never the repository's {@code kind} —
   * the two vocabularies are not mapped onto each other (qits-1834). The services: {@code
   * java-service}, and {@code go-service} since epic qits-3101.
   */
  static final Set<String> COVERAGE_ARCHETYPES = Set.of("java-service", "go-service");

  /**
   * The qits-ci property the coverage check's mode is read from, by the caller that composes:
   * {@code true} (the default since qits-1942) gates, {@code false} reports. Owned by the platform,
   * never by a repository.
   */
  public static final String COVERAGE_GATE_PROPERTY = "qits.ci.golden-master-coverage.gate";

  /**
   * Where the coverage check's CLI writes the operations it found uncovered (qits-1940), one
   * {@code <name><TAB><METHOD><TAB><path>} line each, exported as {@code
   * QITS_CI_UNCOVERED_OPERATIONS} so the report hook's {@code qits ci report submit} submits a
   * {@code golden-master-coverage} report. Absent means not reported; empty means a clean pass.
   */
  static final String UNCOVERED_OPERATIONS_FILE = "/tmp/qits-uncovered-operations.tsv";

  /** The golden-master tree {@code qits contracts coverage} reads its index from by default. */
  static final String DEFAULT_GOLDEN_MASTERS = "golden-masters";

  /**
   * One kind's generator: its automation kind file's {@code script:} and whether that file declares
   * {@code qits-cli: true}.
   */
  public record OutputCheck(String kind, String script, boolean qitsCli) {}

  /** The packaged generators, read once from the automation kind files. */
  private static volatile Map<String, OutputCheck> packagedChecks;

  /**
   * The generators of every kind in {@link #OUTPUT_CHECK_PATHS}, read from the automation kind files
   * this build packages ({@code platform-pipelines/automations/<kind>.yml}). A missing or unreadable
   * file is a broken build, so it throws.
   */
  public static Map<String, OutputCheck> packagedOutputChecks() {
    Map<String, OutputCheck> checks = packagedChecks;
    if (checks == null) {
      Map<String, OutputCheck> read = new LinkedHashMap<>();
      for (String kind : OUTPUT_CHECK_PATHS.keySet()) {
        String resource =
            CiPlatformPipelines.PACKAGED_DIR + CiPlatformPipelines.AUTOMATIONS_DIR + kind + ".yml";
        Map<?, ?> root = CiConfigSchema.load(resource(resource), true);
        Object script = root == null ? null : root.get(CiAutomationComposer.SCRIPT_KEY);
        if (!(script instanceof String text) || text.isBlank()) {
          throw new IllegalStateException(resource + " declares no script");
        }
        read.put(
            kind,
            new OutputCheck(
                kind,
                text,
                Boolean.TRUE.equals(root.get(CiAutomationComposer.QITS_CLI_KEY))));
      }
      checks = java.util.Collections.unmodifiableMap(read);
      packagedChecks = checks;
    }
    return checks;
  }

  private static String resource(String name) {
    try (InputStream in = CiReleaseComposer.class.getClassLoader().getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException(name + " is not on the classpath");
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException("could not read " + name, e);
    }
  }

  private CiReleaseComposer() {}

  /**
   * The two composed documents. The QA one may be null: a repository and archetype that declare no
   * {@code release-request:} steps get <b>no trigger document and therefore no run</b>, which is the
   * honest reading of "nothing is declared".
   *
   * <p><b>The release one is never null any more (qits-893).</b> Every release publishes a
   * changelog, so a composition with no {@code release:} slot — an SPA frontend or a CLI on its
   * packaged archetype, a repository whose own file declares only {@code release-request:} — gets
   * the one-step {@link #changelogOnlySlot} and with it a release run that does nothing but publish
   * that changelog. It used to be null, and "no release run of it is ever recorded" was the rule.
   */
  public record Composed(String releaseRequestDocument, String releaseDocument) {}

  /**
   * The image of the release half synthesised for a composition that declares no {@code release:}
   * slot ({@link #changelogOnlySlot}): none. It used to be {@code ci-base}; every step runs in the
   * run's {@code qits/build-images/ci-slot} container now (epic qits-1481), which carries the
   * shell, {@code git} and {@code curl} the release prelude needs.
   */
  static final String CHANGELOG_ONLY_IMAGE = null;

  /**
   * The synthesised release half's timeout: a tag fetch, a CLI download and one publish call, with
   * room for a slow registry and none for a hang to hold a runner for the deployment default.
   */
  static final int CHANGELOG_ONLY_TIMEOUT_SECONDS = 300;

  /** The synthesised release half's step name (qits-757): all it publishes is the changelog. */
  static final String CHANGELOG_ONLY_NAME = "changelog";

  /**
   * Compiles one repository's release cycle.
   *
   * @param repo the candidate the documents are for — its public name is what {@code when:} matches
   * @param slots the repository's own {@code .config/qits/release.yml}
   * @param archetype the recipe {@code slots} names, already parsed, or null when it names none
   * @throws CiConfigException when the composition cannot be made — a script colliding with the
   *     heredoc delimiter, {@code artifacts:} declared with no release steps to build them
   */
  public static Composed compose(CiRepoRef repo, CiReleaseSlots slots, CiReleaseSlots archetype) {
    return compose(repo, slots, archetype, packagedOutputChecks(), null, false);
  }

  /**
   * {@link #compose(CiRepoRef, CiReleaseSlots, CiReleaseSlots)} for a fold that {@link
   * CiReleaseConsistency} refuses (qits-1400): the QA half's first step prints {@code qaRefusal} and
   * exits 1 before anything else runs, so the request's QA run is red with the sentence as its log
   * and no tag is ever cut from the fold. The release half is unchanged — it never runs for a
   * request whose QA is red.
   *
   * @param qaRefusal the sentence to refuse the fold's QA with, or null to compose it normally
   */
  public static Composed compose(
      CiRepoRef repo, CiReleaseSlots slots, CiReleaseSlots archetype, String qaRefusal) {
    return compose(repo, slots, archetype, packagedOutputChecks(), qaRefusal, false);
  }

  /**
   * {@link #compose(CiRepoRef, CiReleaseSlots, CiReleaseSlots, String)} with the golden-master
   * coverage check's mode (qits-1940): whether an uncovered operation, or a check that cannot run,
   * fails the QA step or is only reported. The caller reads it from {@value
   * #COVERAGE_GATE_PROPERTY}; it is an INPUT here, like the refusal, so this class stays a pure
   * function and the mode is written into the composed text the run stores.
   *
   * @param coverageGate true to gate on the coverage check, false to report it only
   */
  public static Composed compose(
      CiRepoRef repo,
      CiReleaseSlots slots,
      CiReleaseSlots archetype,
      String qaRefusal,
      boolean coverageGate) {
    return compose(repo, slots, archetype, packagedOutputChecks(), qaRefusal, coverageGate);
  }

  /** The refusal-only QA half's one step name: it declares nothing, it only refuses. */
  static final String REFUSAL_NAME = "refused";

  /**
   * The QA half for a fold whose own {@code release.yml} qits-ci refuses as committed content
   * (qits-3658): the selection and {@code checkout:} every QA half has, and one step whose first
   * lines are {@link #compose(CiRepoRef, CiReleaseSlots, CiReleaseSlots, String)}'s refusal — so the
   * request's QA run is red with {@code sentence} as its log, exactly as a qits-1400 refusal is. No
   * archetype, no artifacts and no release half: there is no declaration to take them from.
   *
   * @param sentence why the file is refused — the sentence the composition attempt already wrote
   */
  public static String refusal(CiRepoRef repo, String sentence) {
    if (sentence == null || sentence.isBlank()) {
      throw new IllegalArgumentException("a refusal names its reason");
    }
    CiReleaseSlots declaresNothing =
        new CiReleaseSlots(
            CiReleaseSlotParser.CONFIG_PATH, "", null, null, List.of(), null, null);
    Slot refused =
        new Slot(
            new CiPipeline(
                List.of(
                    new CiStepDecl(
                        null,
                        ":",
                        CHANGELOG_ONLY_TIMEOUT_SECONDS,
                        false,
                        false,
                        "",
                        false,
                        List.of(),
                        REFUSAL_NAME))),
            CiReleaseSlotParser.CONFIG_PATH);
    return qaDocument(declaresNothing, null, selector(repo), refused, Map.of(), sentence, null);
  }

  /** The seam a test runs a stub generator through, composing no refusal. */
  static Composed compose(
      CiRepoRef repo,
      CiReleaseSlots slots,
      CiReleaseSlots archetype,
      Map<String, OutputCheck> outputChecks) {
    return compose(repo, slots, archetype, outputChecks, null, false);
  }

  /**
   * {@link #compose(CiRepoRef, CiReleaseSlots, CiReleaseSlots)} with the generators a {@code
   * check-outputs:} step runs given rather than read from the packaged kind files — the seam a test
   * runs a stub generator through — and the coverage check's mode.
   */
  static Composed compose(
      CiRepoRef repo,
      CiReleaseSlots slots,
      CiReleaseSlots archetype,
      Map<String, OutputCheck> outputChecks,
      String qaRefusal,
      boolean coverageGate) {
    String selector = selector(repo);
    // WHOLE-SLOT OVERRIDE. A repository that declares a slot replaces the archetype's entirely, and
    // the file the steps came from travels with them so an error names the document a person edits.
    Slot qa = choose(slots, archetype, true);
    Slot declaredRelease = choose(slots, archetype, false);
    boolean ownArtifacts = !slots.artifacts().isEmpty() || archetype == null;
    List<SlotArtifact> artifacts = ownArtifacts ? slots.artifacts() : archetype.artifacts();
    String artifactsPath = ownArtifacts ? slots.configPath() : archetype.configPath();
    // Contracts are a repository's own facts: an archetype recipe cannot declare them.
    CiContracts contracts = slots.contracts();
    if (declaredRelease == null && !artifacts.isEmpty()) {
      throw new CiConfigException(
          slots.configPath()
              + ": declares "
              + artifacts.size()
              + " artifact(s) but neither it nor its archetype declares any 'release' step — a"
              + " declaration with no pipeline behind it announces a release nothing published");
    }
    // EVERY RELEASE PUBLISHES A CHANGELOG (qits-893), so a composition with no release slot gets
    // one that does nothing else — and its CONTRACTS (qits-1149): golden masters and pacts are
    // committed files, packed from the checkout at the tag by the postlude, so the synthesised step
    // publishes them too. A repository declares `contracts:` and nothing else; it used to need a
    // `release:` slot that built nothing, a pipeline living in the repository that the platform's
    // own composition can answer. The refusal above stays: an artifact is something a declared
    // build makes, and the synthesised step builds nothing.
    Slot release = declaredRelease != null ? declaredRelease : changelogOnlySlot(slots);
    Postlude postlude = new Postlude(artifacts, artifactsPath, contracts, selector);
    // THE GOLDEN-MASTER COVERAGE CHECK (qits-1940): the java-service archetype's rule, so it is
    // decided by the archetype the repository names and never by a key of its own.
    Coverage coverage = coverage(slots, contracts, coverageGate);
    return new Composed(
        qa == null
            ? null
            : qaDocument(slots, archetype, selector, qa, outputChecks, qaRefusal, coverage),
        releaseDocument(slots, archetype, selector, release, postlude));
  }

  /**
   * The release half of a composition that declares none: one step
   * whose declared script is {@code :}, so the step is the platform's prelude (the tag checkout and
   * the CLI fetch) and its publish block — whose only publish is the changelog — and nothing else.
   *
   * <p>Its publish block also carries the repository's {@code contracts:} when it declares any
   * (qits-1149): they are committed files the postlude packs from the checkout, so they need no build
   * step and no {@code release:} slot of the repository's own.
   *
   * <p>Synthesised here rather than added to the {@code spa-frontend} and {@code cli} recipes,
   * because the rule is "every release", not "every release on those two archetypes": a repository
   * whose own {@code release.yml} declares only {@code release-request:} gets it too, and so does
   * every archetype a repository invents. It is attributed to the slot file, the document a person
   * would add a real {@code release:} slot to.
   */
  private static Slot changelogOnlySlot(CiReleaseSlots slots) {
    return new Slot(
        new CiPipeline(
            List.of(
                new CiStepDecl(
                    CHANGELOG_ONLY_IMAGE,
                    ":",
                    CHANGELOG_ONLY_TIMEOUT_SECONDS,
                    false,
                    false,
                    "",
                    false,
                    List.of(),
                    CHANGELOG_ONLY_NAME))),
        slots.configPath());
  }

  /**
   * What the release phase's postlude spends: the declared artifacts, the file they came from (for
   * error messages), the contracts, and the repository's name, which names its pact packages.
   */
  private record Postlude(
      List<SlotArtifact> artifacts, String artifactsPath, CiContracts contracts, String repository) {

    /** The contract packages, pact packages named by this repository. */
    List<CiContracts.Package> contractPackages() {
      return contracts == null ? List.of() : contracts.packages(repository);
    }


    /**
     * Every entry the composed {@code artifacts:} block carries, and so every row the join owes:
     * the declared artifacts, then each contract package as an ordinary {@code if-changed} entry.
     */
    List<CiArtifact> announced() {
      List<CiArtifact> announced = new ArrayList<>();
      artifacts.forEach(artifact -> announced.add(artifact.artifact()));
      if (contracts != null) {
        Set<String> declared = new HashSet<>();
        artifacts.forEach(a -> declared.add(a.artifact().type() + " " + a.artifact().name()));
        for (CiContracts.Package contract : contractPackages()) {
          if (declared.contains(contract.ecosystem().type() + " " + contract.name())) {
            throw new CiConfigException(
                artifactsPath
                    + ": declares the "
                    + contract.ecosystem().declared()
                    + " artifact '"
                    + contract.name()
                    + "', which is the coordinate its contracts: section already publishes —"
                    + " drop the artifacts: entry, the platform packs and publishes it");
          }
          announced.add(contract.artifact());
        }
      }
      return announced;
    }
  }

  /**
   * The golden-master coverage check of one composition (qits-1940): its mode, and the arguments
   * {@code qits contracts coverage} is called with beyond {@code --out}.
   *
   * <p><b>It goes on the QA slot's LAST step</b>, which is the step that runs the suite: the
   * packaged recipe's {@code build and test} is last because a failing step skips everything after
   * it, and every repository on the archetype that replaces the slot ends it with its verify for
   * the same reason. That holds whichever document the slot came from, so overriding the QA slot
   * is not a way out of the rule — there is no key to opt out with, and an override is not one.
   *
   * <p>{@code goldenMastersDeclared} is whether {@code contracts:} declares golden masters: when it
   * does not, the composed check first asks whether {@code docs/openapi.yml} exists and, when it
   * does not, says the check is not applicable instead of calling the CLI (qits-2602) — there is
   * then nothing served and nothing recorded, so nothing to cover.
   */
  private record Coverage(boolean gate, boolean goldenMastersDeclared, String arguments) {}

  /**
   * The coverage check {@code slots} owes, or null when it owes none: only a repository naming the
   * {@link #COVERAGE_ARCHETYPES} recipe, whether the QA slot is the recipe's or its own.
   *
   * <p>{@code --no-golden-masters} when the repository's {@code contracts:} declares no golden
   * masters (or there is no section at all): every operation is then uncovered, which is the honest
   * answer, and the CLI does not go looking for an index that nothing declares — unless the suite
   * exported no {@code docs/openapi.yml} either, which the composed text tests for and answers as
   * not applicable (qits-2602): a repository on the archetype that serves no HTTP, such as
   * qits-agents-daemon, has no operations to cover. {@code --index}
   * only when the declared {@code from:} is not the CLI's own default, so the common case reads as
   * the bare command.
   */
  private static Coverage coverage(CiReleaseSlots slots, CiContracts contracts, boolean gate) {
    if (slots.archetype() == null || !COVERAGE_ARCHETYPES.contains(slots.archetype())) {
      return null;
    }
    CiContracts.Source goldenMasters = contracts == null ? null : contracts.goldenMasters();
    if (goldenMasters == null) {
      return new Coverage(gate, false, " --no-golden-masters");
    }
    String from = goldenMasters.from();
    while (from.endsWith("/")) {
      from = from.substring(0, from.length() - 1);
    }
    return new Coverage(
        gate,
        true,
        from.equals(DEFAULT_GOLDEN_MASTERS)
            ? ""
            : " --index " + shellQuote(from + "/index.json"));
  }

  /** One chosen slot: the steps, and the document they were declared in. */
  private record Slot(CiPipeline pipeline, String sourcePath) {}

  private static Slot choose(CiReleaseSlots slots, CiReleaseSlots archetype, boolean qa) {
    CiPipeline own = qa ? slots.releaseRequest() : slots.release();
    if (own != null) {
      return new Slot(own, slots.configPath());
    }
    CiPipeline inherited = archetype == null ? null : qa ? archetype.releaseRequest() : archetype.release();
    return inherited == null ? null : new Slot(inherited, archetype.configPath());
  }

  /**
   * The repository as {@code when:} names it: the public name, and the storage id for a candidate
   * the catalogue could give no name for.
   *
   * <p>The id arm is the same compatibility arm every address in this engine carries — pre-cutover
   * the two agree, and post-cutover a nameless candidate is one nothing can address anyway.
   */
  private static String selector(CiRepoRef repo) {
    return repo.named() ? repo.name() : repo.repoId();
  }

  private static String qaDocument(
      CiReleaseSlots slots,
      CiReleaseSlots archetype,
      String selector,
      Slot qa,
      Map<String, OutputCheck> outputChecks,
      String refusal,
      Coverage coverage) {
    StringBuilder out = new StringBuilder();
    header(out, slots, archetype);
    out.append("event: ").append(RELEASE_REQUEST_EVENT).append('\n');
    out.append("when:\n");
    // Absent (a qits-projects with no pre-run) or DONE: see RELEASE_REQUEST_PRE_RUN_PATH.
    out.append("  - repoName: { exact: ").append(scalar(selector)).append(" }\n");
    out.append("    ").append(RELEASE_REQUEST_PRE_RUN_PATH).append(": { exists: false }\n");
    out.append("  - repoName: { exact: ").append(scalar(selector)).append(" }\n");
    out.append("    ")
        .append(RELEASE_REQUEST_PRE_RUN_PATH)
        .append(": { exact: ")
        .append(scalar(PRE_RUN_DONE))
        .append(" }\n");
    out.append("checkout:\n");
    out.append("  branch: ").append(RELEASE_REQUEST_BRANCH_PATH).append('\n');
    out.append("  sha: ").append(RELEASE_REQUEST_SHA_PATH).append('\n');
    steps(out, qa, false, null, outputChecks, refusal, coverage);
    return out.toString();
  }

  private static String releaseDocument(
      CiReleaseSlots slots,
      CiReleaseSlots archetype,
      String selector,
      Slot release,
      Postlude postlude) {
    StringBuilder out = new StringBuilder();
    header(out, slots, archetype);
    out.append("event: ").append(RELEASE_EVENT).append('\n');
    out.append("when:\n");
    out.append("  - repository: { exact: ").append(scalar(selector)).append(" }\n");
    out.append("checkout:\n");
    out.append("  branch: ").append(RELEASE_BRANCH_PATH).append('\n');
    // NO `optional: true`. See the class javadoc: the compatibility it advertised cannot be reached
    // by a composed document any more, and what it really did was dispatch a release run at main's
    // head with its checkout stripped.
    out.append("  sha: ").append(RELEASE_SHA_PATH).append('\n');
    List<CiArtifact> announced = postlude.announced();
    if (!announced.isEmpty()) {
      out.append("artifacts:\n");
      for (CiArtifact artifact : announced) {
        out.append("  - { type: ")
            .append(scalar(artifact.type().declared()))
            .append(", name: ")
            .append(scalar(artifact.name()));
        // The policy is emitted only when it is not the default, so every document composed
        // before the key existed composes byte-for-byte as it did (the goldens hold that). It has
        // to reach the composed block at all because the join reads the run's trigger document,
        // not release.yml. path:, link:, include: and sbom: do not: they reach only the postlude.
        if (artifact.publishIfChanged()) {
          out.append(", ")
              .append(CiArtifact.PUBLISH_KEY)
              .append(": ")
              .append(scalar(artifact.publish().declared()));
        }
        // A contract package is marked so the join can say which section declared it (qits-666);
        // an artifacts: entry carries nothing, which keeps every other document byte-identical.
        if (artifact.section() == CiArtifact.Section.CONTRACTS) {
          out.append(", ")
              .append(CiArtifact.SECTION_KEY)
              .append(": ")
              .append(scalar(artifact.section().declared()));
        }
        out.append(" }\n");
      }
    }
    steps(out, release, true, postlude, Map.of(), null, null);
    return out.toString();
  }

  private static void header(StringBuilder out, CiReleaseSlots slots, CiReleaseSlots archetype) {
    out.append("# Composed by qits-ci from ").append(slots.configPath());
    if (archetype != null) {
      out.append(" and ").append(archetype.configPath());
    }
    out.append(".\n");
    out.append(
        "# Generated: this text is never committed. Edit the slot file or the archetype recipe.\n");
  }

  /**
   * The step list.
   *
   * <p><b>The declared flags are carried through unchanged</b> — {@code timeout-seconds}, {@code
   * docker}, {@code build}, {@code user} — because they are the residue the whole migration exists
   * to keep per-repository, and rewriting one here would be the composer having an opinion about a
   * thing the author already stated. What the composer adds is the prelude and the postlude; what it
   * never does is reorder, drop or re-flag.
   *
   * <p>{@code gating: false} used to be on that list and is not a flag any more — the key is a parse
   * error at both scopes now (ticket 9441bc6e), so emitting it would compose a document this
   * service's own parser refuses.
   */
  private static void steps(
      StringBuilder out,
      Slot slot,
      boolean releasePhase,
      Postlude postlude,
      Map<String, OutputCheck> outputChecks,
      String refusal,
      Coverage coverage) {
    List<CiStepDecl> declared = slot.pipeline().steps();
    // Every release phase's last step publishes — at the very least its changelog (qits-893) — so
    // the publish block's place is no longer conditional on what the repository declares.
    int last = releasePhase ? publishStep(declared) : -1;
    out.append("steps:\n");
    for (int i = 0; i < declared.size(); i++) {
      CiStepDecl step = declared.get(i);
      // No `image:` (epic qits-1481): every step runs in the run's one ci-slot container, so a
      // declared image is ignored and the composed document does not repeat it. The step's first
      // key opens its list item instead.
      String lead = "  - ";
      // The step's name first (qits-757): it is what the run's step tile shows, and the first thing
      // a person reading the composed document looks for.
      if (step.name() != null) {
        out.append(lead).append("name: ").append(scalar(step.name())).append('\n');
        lead = "    ";
      }
      if (step.timeoutSeconds() != null) {
        out.append(lead).append("timeout-seconds: ").append(step.timeoutSeconds()).append('\n');
        lead = "    ";
      }
      if (step.docker()) {
        out.append(lead).append("docker: true\n");
        lead = "    ";
      }
      if (step.build()) {
        out.append(lead).append("build: true\n");
        lead = "    ";
      }
      if (!step.user().isEmpty()) {
        out.append(lead).append("user: ").append(scalar(step.user())).append('\n');
        lead = "    ";
      }
      out.append(lead).append("script: |\n");
      block(
          out,
          script(
              step,
              releasePhase,
              i == last ? postlude : null,
              releasePhase ? postlude : null,
              i == last,
              slot.sourcePath(),
              outputChecks,
              i == 0 ? refusal : null,
              // The QA slot's LAST step is the one that runs the suite: see Coverage.
              !releasePhase && i == declared.size() - 1 ? coverage : null),
          "      ");
    }
  }

  /**
   * Which release step carries the publish block and the SBOM presence checks: the <b>last</b> one.
   *
   * <p>Last, and not the last building step, because every release slot that builds a maven module
   * builds it in its last step — a {@code maven-base} step after any image build, java-service's own
   * recipe included since qits-890 — and the CLI needs that step's {@code target/} to upload from. The presence checks go there for a different
   * reason: it is the one point at which every step that could have produced a declared SBOM has
   * already run.
   */
  static int publishStep(List<CiStepDecl> steps) {
    return steps.size() - 1;
  }

  /**
   * One composed step script: prelude, the declared script as data, postlude.
   *
   * @param publish what this step publishes, or null when it is not the publishing step
   * @param release the release phase's declarations, or null outside the release phase
   * @param last whether this is the release slot's last step, which carries the presence checks
   */
  private static String script(
      CiStepDecl step,
      boolean releasePhase,
      Postlude publish,
      Postlude release,
      boolean last,
      String sourcePath,
      Map<String, OutputCheck> outputChecks,
      String refusal,
      Coverage coverage) {
    List<OutputCheck> checks = new ArrayList<>();
    for (String kind : step.checkOutputs()) {
      OutputCheck check = outputChecks.get(kind);
      if (check == null) {
        throw new CiConfigException(
            sourcePath + ": check-outputs names '" + kind + "', and this qits-ci has no generator"
                + " for it");
      }
      checks.add(check);
    }
    boolean checkNeedsCli = checks.stream().anyMatch(OutputCheck::qitsCli);
    StringBuilder out = new StringBuilder();
    // The daemon runs a step with `<shell> -c` and no -e — bash where the image has it, sh where it
    // does not — so this line is what makes an early failure a failure. -u is load-bearing too: an
    // unset injected variable must stop the step rather than resolve to nothing halfway through a
    // publish.
    out.append("set -eu\n");
    if (refusal != null) {
      // THE FOLD IS REFUSED (qits-1400): its release.yml and deployments.yml disagree about which
      // application this is, or its pacts are not in parity with its mirror's (qits-2465). First,
      // so nothing is built for a fold that cannot ship; a red QA step is what turns the release
      // request REJECTED, with this sentence as the reason. A refusal of
      // several lines (the pact parity check's, qits-2465) is echoed a line at a time, so the log
      // keeps its shape and no line can carry a control character into the script.
      out.append(
          "# --- platform consistency checks: this fold is refused --------------------------\n");
      String prefix = "qits-ci: this fold is refused: ";
      for (String line : refusal.split("\n", -1)) {
        out.append("echo ").append(shellQuote(prefix + oneLine(line))).append(" >&2\n");
        prefix = "";
      }
      out.append("exit 1\n");
    }
    out.append("# --- platform prelude ---------------------------------------------------------\n");
    // THE ONE ADDRESS INPUT (qits-731). Every platform address a step reaches is code under the
    // bare public domain — `registry.qits.<d>`, `mirror.qits.<d>` — so the domain is demanded of
    // every step, before anything here or in the declared script spends it. The qits-ci composing
    // this text is the one that launches the step and always sends it; unset means a step launched
    // by something else, and it must stop here naming the cause rather than dial `registry.qits.`.
    out.append(
        ": \"${QITS_DOMAIN:?this step was told no QITS_DOMAIN, so it has no platform address}\"\n");
    cacheSizes(out);
    if (releasePhase) {
      // THE TAG IS THE TREE. Every composed release run is now anchored at the tag's own commit —
      // the document declares `checkout: { branch: version, sha: commitSha }` with no `optional:`,
      // and an event that does not carry the pair records no run at all — so this pair is a belt
      // over a checkout that has already happened rather than a second mechanism. It used to be the
      // whole mechanism on the optional-checkout fallback, which is the path that is gone: there is
      // no composed release run at main's head left for it to fetch the released tree into.
      out.append(
          ": \"${QITS_VERSION:?the triggering release event carried no version}\"\n");
      out.append(
          "git fetch \"$QITS_CI_REPOSITORY_URL\" \"refs/tags/$QITS_VERSION:refs/tags/$QITS_VERSION\"\n");
      out.append("git checkout --detach \"$QITS_VERSION\"\n");
    }
    // THE LOCKFILES, checked before the declared script can install from one (qits-731). npm
    // fetches every tarball by the `resolved` URL its lockfile pins and never asks the configured
    // registry, so a lockfile is an address list. The platform used to REWRITE those addresses in
    // every recipe, a sed per pipeline, because they were generated on a host that named internal
    // services; it rewrites nothing now. A lockfile is committed resolving against the two public
    // registries, and this is what holds that: one naming anything else fails the step here, naming
    // the file and the entries, rather than `npm ci` dying on a connection refused three minutes in.
    // After the release checkout, so it reads the tree the step really builds.
    out.append("cat > ")
        .append(LOCKFILE_CHECK)
        .append(" <<'")
        .append(LOCKFILE_CHECK_DELIMITER)
        .append("'\n");
    out.append(lockfileOriginCheck());
    out.append(LOCKFILE_CHECK_DELIMITER).append('\n');
    out.append("sh ").append(LOCKFILE_CHECK).append('\n');
    // THE MIGRATIONS, checked before the declared script can build or ship one (qits-1669). Flyway
    // refuses a version twice in one lineage, and production refuses one that sorts behind what it
    // has already applied — so both used to surface as a red deploy, after the release was cut. Here
    // they fail the step that would carry them, naming the file and the version that is free. Like
    // the lockfile check, after the release checkout: the order half compares the tag's tree with
    // main's, and only a release step has a tag to compare.
    out.append("cat > ")
        .append(MIGRATION_CHECK)
        .append(" <<'")
        .append(MIGRATION_CHECK_DELIMITER)
        .append("'\n");
    out.append(migrationVersionCheck());
    out.append(MIGRATION_CHECK_DELIMITER).append('\n');
    out.append("sh ").append(MIGRATION_CHECK).append('\n');
    // THE GO MODULES, checked before the declared script can build one (epic qits-3101): no go.mod
    // or go.work builds from a directory outside the checkout, and nothing in the environment turns
    // off the checksum database or TLS. Silent in a tree with no Go module.
    out.append("cat > ")
        .append(GO_MODULE_CHECK)
        .append(" <<'")
        .append(GO_MODULE_CHECK_DELIMITER)
        .append("'\n");
    out.append(goModuleOriginCheck());
    out.append(GO_MODULE_CHECK_DELIMITER).append('\n');
    out.append("sh ").append(GO_MODULE_CHECK).append('\n');
    if (releasePhase) {
      // The qits CLI (qits, which also answers to qits-publish), fetched AT THE VERSION qits-ci
      // PINS and put on PATH for the whole release phase.
      //
      // THE DOWNLOAD WAS ALREADY VERSION-ADDRESSED; what changed is where the version comes from.
      // This block used to read qits-artifacts' own daemons listing and take that package's
      // `latestVersion` — so every composed release on the platform ran whatever the last CLI
      // release had been, with nothing in any consumer's tree naming it and no line anybody could
      // revert. It is a pom pin now (eu.wohlben.qits:qits-platform-access-cli-binary), injected by
      // CiSlotSettings as $QITS_ARTIFACTS_CLI_VERSION, and this text simply spends it.
      //
      // Which is why the listing read, its best-effort bearer and the jq that parsed it are all
      // gone: a release step's image no longer needs jq for the CLI's sake at all.
      //
      // Soft on the package: a deployment that has switched it off still runs every recipe that does
      // not call it, and one that does gets `command not found` rather than a silent skip. The
      // postlude below demands the package outright.
      if (step.qitsCli()) {
        // The prelude's fetch below is soft on the package; a step that asked for the CLI is not.
        out.append(
            ": \"${QITS_ARTIFACTS_CLI_PACKAGE:?this step declares qits-cli: true, and the qits CLI"
                + " is not configured on this deployment}\"\n");
      }
      cliFetch(out, step.image(), CliFetch.RELEASE);
    } else if (step.qitsCli() || checkNeedsCli || coverage != null) {
      // The coverage check implies the CLI the way a kind file's `qits-cli: true` does, so it holds
      // on a repository's own QA slot that never declared the key.
      out.append(
          step.qitsCli()
              ? "# --- the qits CLI, pinned, on PATH: this step declares qits-cli: true ---\n"
              : checkNeedsCli
                  ? "# --- the qits CLI, pinned, on PATH: this step's output check needs it ---\n"
                  : "# --- the qits CLI, pinned, on PATH: this step's coverage check needs it ---\n");
      cliFetch(out, step.image(), CliFetch.AUTOMATION);
    }
    buildEnvironment(out, step.build(), step.docker());
    out.append("# --- the declared step, run as data -------------------------------------------\n");
    out.append("cat > ").append(SLOT_SCRIPT).append(" <<'").append(HEREDOC_DELIMITER).append("'\n");
    out.append(slotScript(step.script(), sourcePath));
    out.append(HEREDOC_DELIMITER).append('\n');
    // Under bash where the image has bash, under sh where it does not — decided HERE, at run time,
    // because the composer cannot see inside an image. A declared script that uses a bashism will
    // fail on an image with no bash; that is the repository's own business, and its alternative was
    // a flag asking an author to restate a fact about an image they did not build.
    if (!releasePhase) {
      // THE QA REPORT HOOK (qits-754). The declared script's exit code is CAPTURED rather than
      // allowed to end the step, so the hook runs whatever it was — a red build is exactly the one
      // whose test results somebody wants to read — and the step then exits with that code, byte
      // for byte: the verdict stays the declared script's. A QA step has no postlude to skip (the
      // release-phase postlude is the only one, and `release` is null here), so nothing that used
      // to run "only on exit 0" moves.
      out.append("set +e\n");
    }
    out.append("if command -v bash > /dev/null 2>&1; then\n");
    out.append("  bash -eu ").append(SLOT_SCRIPT).append('\n');
    out.append("else\n");
    out.append("  sh -eu ").append(SLOT_SCRIPT).append('\n');
    out.append("fi\n");
    if (!releasePhase) {
      out.append("qits_step_exit=$?\n");
      out.append("set -e\n");
      if (coverage != null) {
        // The declared script's own code, kept before the output check can move qits_step_exit:
        // the coverage check asks whether the SUITE passed, which a stale diagram does not change.
        out.append("qits_script_exit=$qits_step_exit\n");
      }
      if (!checks.isEmpty()) {
        outputCheck(out, checks, sourcePath);
      }
      if (coverage != null) {
        coverageCheck(out, coverage);
      }
      out.append(
          "# --- platform report hook: always runs, never changes the step's verdict ---\n");
      // A FILE run by a child `sh`, through a quoted heredoc like the declared script: nothing in
      // it is expanded on the way in, `exit` inside it ends the hook rather than the step, and its
      // positional parameters are its own — `$1` is the exit code, which is why the fetch in it
      // builds the bearer in a named variable rather than with `set --`. The environment (the run's
      // token, QITS_PUBLISH_TOKEN_COMMAND, QITS_CI_RUN_ID and QITS_CI_STEP_INDEX) is inherited.
      out.append("cat > ")
          .append(REPORT_HOOK)
          .append(" <<'")
          .append(REPORT_HOOK_DELIMITER)
          .append("'\n");
      out.append(reportHook(step));
      out.append(REPORT_HOOK_DELIMITER).append('\n');
      // `||` and not a bare call: under the wrapper's `set -e` a failing hook would otherwise end
      // the step with the HOOK's code, which is the one outcome this block exists to rule out.
      out.append("sh ")
          .append(REPORT_HOOK)
          .append(" \"$qits_step_exit\" || echo \"qits-ci: reports were not submitted; the step's"
              + " verdict is unchanged\" >&2\n");
      out.append("exit \"$qits_step_exit\"\n");
      return out.toString();
    }
    List<SlotArtifact> artifacts = release == null ? List.of() : release.artifacts();
    // An if-changed entry's SBOM is the publishing step's alone (see sbomSubmit), so an earlier
    // step carrying nothing else gets no postlude at all.
    boolean sboms =
        artifacts.stream()
            .anyMatch(a -> a.hasSbom() && (last || !a.artifact().publishIfChanged()));
    if (publish != null || sboms) {
      out.append("# --- platform postlude --------------------------------------------------------\n");
      // The SBOM-only wording is kept where nothing is published, so every document composed
      // before the publishing postlude existed stays byte-identical (the goldens hold that).
      out.append(
          publish != null
              ? ": \"${QITS_ARTIFACTS_CLI_PACKAGE:?this release publishes or submits an SBOM, and the"
                  + " qits CLI is not configured on this deployment}\"\n"
              : ": \"${QITS_ARTIFACTS_CLI_PACKAGE:?this release submits an SBOM, and the qits CLI is"
                  + " not configured on this deployment}\"\n");
      if (publish != null) {
        publishBlock(out, publish);
      }
      for (int i = 0; i < artifacts.size(); i++) {
        sbomSubmit(out, artifacts.get(i), i, publish != null);
      }
      if (last) {
        for (int i = 0; i < artifacts.size(); i++) {
          sbomPresence(out, artifacts.get(i), i, publish != null, release.artifactsPath());
        }
      }
    }
    return out.toString();
  }

  /**
   * The QA output check (qits-1179): after a green declared script, each kind's generator, then
   * {@code git status} over the kind's paths. See the class javadoc. It only ever moves {@code
   * qits_step_exit}, so the report hook after it still runs and reports the final code.
   */
  private static void outputCheck(StringBuilder out, List<OutputCheck> checks, String sourcePath) {
    out.append("# --- platform output check: the generators run, then git status on their paths ---\n");
    out.append("qits_stale=\n");
    out.append("qits_regenerate=\n");
    out.append("export QITS_CI_STALE_OUTPUTS=").append(STALE_OUTPUTS_FILE).append('\n');
    out.append(": > \"$QITS_CI_STALE_OUTPUTS\"\n");
    for (OutputCheck check : checks) {
      for (String line : check.script().split("\n", -1)) {
        if (line.strip().equals(OUTPUT_CHECK_DELIMITER)) {
          throw new CiConfigException(
              sourcePath + ": the " + check.kind() + " generator contains the line "
                  + OUTPUT_CHECK_DELIMITER + ", which would end the heredoc it is written through");
        }
      }
      String file = OUTPUT_CHECK_PREFIX + check.kind() + ".sh";
      String diffFile = OUTPUT_CHECK_PREFIX + check.kind() + ".diff";
      StringBuilder paths = new StringBuilder();
      for (String path : OUTPUT_CHECK_PATHS.get(check.kind())) {
        paths.append(' ').append(shellQuote(path));
      }
      String status = "git status --porcelain --untracked-files=all --" + paths;
      // Written at the top level: a heredoc's body and delimiter cannot be indented.
      out.append("cat > ").append(file).append(" <<'").append(OUTPUT_CHECK_DELIMITER).append("'\n");
      out.append(check.script().endsWith("\n") ? check.script() : check.script() + "\n");
      out.append(OUTPUT_CHECK_DELIMITER).append('\n');
      out.append("if [ \"$qits_step_exit\" -eq 0 ]; then\n");
      out.append("  echo \"qits-ci: checking ").append(check.kind()).append("\" >&2\n");
      out.append("  set +e\n");
      out.append("  if command -v bash > /dev/null 2>&1; then\n");
      out.append("    bash -eu ").append(file).append('\n');
      out.append("  else\n");
      out.append("    sh -eu ").append(file).append('\n');
      out.append("  fi\n");
      out.append("  qits_check_exit=$?\n");
      out.append("  set -e\n");
      out.append("  if [ \"$qits_check_exit\" -ne 0 ]; then\n");
      // A failed generator is a failed step, never a stale output: for screenshots it is a real
      // test failure, and either way nothing was produced to compare.
      out.append("    echo \"qits-ci: the ")
          .append(check.kind())
          .append(" generator failed (exit $qits_check_exit), so its outputs were not checked\" >&2\n");
      out.append("    qits_step_exit=$qits_check_exit\n");
      out.append("  elif ! qits_changed=$(").append(status).append("); then\n");
      out.append("    echo \"qits-ci: git status failed, so the ")
          .append(check.kind())
          .append(" outputs were not checked\" >&2\n");
      out.append("    qits_step_exit=1\n");
      out.append("  elif [ -n \"$qits_changed\" ]; then\n");
      out.append("    printf '%s\\n' \"$qits_changed\" >&2\n");
      // The status line above says WHAT changed; this says HOW (qits-2056). Never allowed to move
      // qits_step_exit or trip under `set -e`: the diff is captured to a file (so a binary file's
      // "Binary files ... differ" line is the whole of what it prints) and every command here is
      // guarded with `|| true`.
      out.append("    git --no-pager diff --no-color --")
          .append(paths)
          .append(" > ")
          .append(diffFile)
          .append(" || true\n");
      out.append("    head -n 200 ").append(diffFile).append(" >&2 || true\n");
      out.append("    qits_diff_lines=$(wc -l < ").append(diffFile).append(") || qits_diff_lines=0\n");
      out.append("    if [ \"${qits_diff_lines:-0}\" -gt 200 ]; then\n");
      out.append("      echo \"qits-ci: diff truncated at 200 lines\" >&2\n");
      out.append("    fi\n");
      out.append("    qits_stale=\"${qits_stale:+$qits_stale, }").append(check.kind()).append("\"\n");
      String regenerate =
          "qits release-request regenerate --project ${QITS_CI_PROJECT_ID:-<project>} --repository"
              + " ${QITS_CI_REPO_NAME:-<repository>} --kind "
              + check.kind();
      out.append("    qits_regenerate=\"${qits_regenerate:+$qits_regenerate; }")
          .append(regenerate)
          .append("\"\n");
      // The same command, as a line the report hook's CLI reads back (qits-1920).
      out.append("    printf '%s\\t%s\\n' ")
          .append(check.kind())
          .append(" \"")
          .append(regenerate)
          .append("\" >> \"$QITS_CI_STALE_OUTPUTS\"\n");
      out.append("  fi\n");
      out.append("fi\n");
    }
    out.append("if [ -n \"$qits_stale\" ]; then\n");
    out.append("  echo \"qits-ci: stale outputs: $qits_stale — regenerate with: $qits_regenerate\" >&2\n");
    out.append("  qits_step_exit=1\n");
    out.append("fi\n");
  }

  /**
   * The golden-master coverage check (qits-1940): after the declared script exited 0 and after the
   * output check, before the report hook, {@code qits contracts coverage --out} {@value
   * #UNCOVERED_OPERATIONS_FILE}. See the class javadoc. Like the output check it only ever moves
   * {@code qits_step_exit} — and only in gate mode, and only from 0 — so the hook still runs and
   * reports the final code.
   *
   * <p>Without declared golden masters the call is nested in {@code if [ ! -f docs/openapi.yml ]}
   * (qits-2602): absent, one not-applicable line and nothing else — no CLI, no uncovered file, no
   * change to {@code qits_step_exit}, in either mode. The body is composed once and indented one
   * level deeper there, so the text for a repository that declares golden masters is exactly what
   * it was before.
   */
  private static void coverageCheck(StringBuilder out, Coverage coverage) {
    out.append(
        coverage.gate()
            ? "# --- platform golden-master coverage check: every operation has a golden master ---\n"
            : "# --- platform golden-master coverage check, report-only: never changes the verdict ---\n");
    // Removed first, so a file left by an earlier attempt is never reported for this one; absent is
    // "not reported", which is also what a check that did not run should say.
    out.append("export QITS_CI_UNCOVERED_OPERATIONS=").append(UNCOVERED_OPERATIONS_FILE).append('\n');
    out.append("rm -f \"$QITS_CI_UNCOVERED_OPERATIONS\"\n");
    out.append("if [ \"$qits_script_exit\" -eq 0 ]; then\n");
    StringBuilder check = new StringBuilder();
    check.append("  echo \"qits-ci: checking golden-master coverage\" >&2\n");
    // `|| rc=$?`: the wrapper is `set -eu`, and a bare non-zero call would end the step here.
    check.append("  qits_coverage_exit=0\n");
    check.append("  qits contracts coverage --out \"$QITS_CI_UNCOVERED_OPERATIONS\"")
        .append(coverage.arguments())
        .append(" || qits_coverage_exit=$?\n");
    if (!coverage.gate()) {
      check.append("  if [ \"$qits_coverage_exit\" -ne 0 ]; then\n");
      check.append(
          "    echo \"qits-ci: golden-master coverage is report-only (exit $qits_coverage_exit);"
              + " the step's verdict is unchanged\" >&2\n");
      check.append("  fi\n");
      closeCoverageCheck(out, coverage, check);
      return;
    }
    check.append("  qits_coverage_failed=\n");
    check.append("  case \"$qits_coverage_exit\" in\n");
    check.append("    0) ;;\n");
    check.append(
        "    3) qits_coverage_failed=\"some operations have no golden master (the uncovered: lines"
            + " above)\" ;;\n");
    check.append(
        "    1) qits_coverage_failed=\"the exported OpenAPI or the golden-master index is missing or"
            + " malformed\" ;;\n");
    check.append(
        "    2) qits_coverage_failed=\"the pinned qits CLI lacks 'qits contracts coverage'\" ;;\n");
    check.append("    *) qits_coverage_failed=\"the check could not run (exit $qits_coverage_exit)\" ;;\n");
    check.append("  esac\n");
    check.append("  if [ -n \"$qits_coverage_failed\" ]; then\n");
    check.append("    echo \"qits-ci: golden-master coverage failed: $qits_coverage_failed\" >&2\n");
    // From 0 only: a red output check keeps its own code, which is the more specific verdict.
    check.append("    if [ \"$qits_step_exit\" -eq 0 ]; then\n");
    check.append("      qits_step_exit=1\n");
    check.append("    fi\n");
    check.append("  fi\n");
    closeCoverageCheck(out, coverage, check);
  }

  /**
   * Appends {@code check} — the coverage check's body, composed at one level inside {@code if [
   * "$qits_script_exit" -eq 0 ]} — and closes that {@code if}. With declared golden masters the
   * body goes in as it is; without, it goes one level deeper, under a test for the exported OpenAPI
   * whose absence means there is nothing to cover (qits-2602), with {@code set -eu} untouched: the
   * test is an {@code if} condition, which never ends the step.
   */
  private static void closeCoverageCheck(
      StringBuilder out, Coverage coverage, StringBuilder check) {
    if (coverage.goldenMastersDeclared()) {
      out.append(check);
    } else {
      out.append("  if [ ! -f docs/openapi.yml ]; then\n");
      out.append(
          "    echo \"qits-ci: golden-master coverage not applicable: no golden masters declared"
              + " and no exported OpenAPI at docs/openapi.yml\" >&2\n");
      out.append("  else\n");
      out.append(check.toString().replaceAll("(?m)^(?=.)", "  "));
      out.append("  fi\n");
    }
    out.append("fi\n");
  }

  /**
   * The report hook's text (qits-754): a soft fetch of the pinned qits CLI into {@value
   * #REPORT_CLI_DIR}, then {@code qits ci report submit --exit-code "$1"}. Run as {@code sh <file>
   * <exit code>}; every way it can fail prints a line and exits non-zero, and the caller's {@code ||}
   * turns that into one more line. With no CLI package configured it prints that reports were
   * skipped and succeeds — a deployment with the CLI switched off has nothing to fail at.
   */
  private static String reportHook(CiStepDecl step) {
    StringBuilder out = new StringBuilder();
    out.append("# qits-ci report hook (qits-754). $1 is the declared script's exit code.\n");
    out.append("set -u\n");
    out.append("if [ -z \"${QITS_ARTIFACTS_CLI_PACKAGE:-}\" ]; then\n");
    out.append("  echo \"qits-ci: reports skipped: no qits CLI configured\" >&2\n");
    out.append("  exit 0\n");
    out.append("fi\n");
    cliFetch(out, step.image(), CliFetch.REPORT_HOOK);
    out.append(REPORT_CLI_DIR)
        .append("/qits ci report submit --exit-code \"$1\"\n");
    return out.toString();
  }

  /**
   * Which of the qits CLI download's three callers {@link #cliFetch} is writing for. All three share
   * the retry loop and the per-version cache (qits-2101); they differ only in where the binary goes
   * and what a failure ends.
   */
  enum CliFetch {
    /** The release prelude: hard on the version, soft on the package, onto {@code PATH}. */
    RELEASE,
    /** The QA report hook (qits-754): every failure exits the hook, never the step. */
    REPORT_HOOK,
    /**
     * A release-request automation kind file that declares {@code qits-cli: true} ({@link
     * CiAutomationComposer}): the kind cannot run without the CLI, so everything is hard — no package,
     * no version, no fetcher or a failed download exits the step 1, saying {@code the qits CLI could
     * not be fetched} — and the binary goes on {@code PATH} for the kind's script.
     */
    AUTOMATION
  }

  /**
   * The qits CLI download, one text for all three of its callers ({@link CliFetch}).
   *
   * <p>In every mode the download itself is {@link #cliDownload}'s (qits-2101): a per-version cache
   * in {@value #CLI_CACHE_DIR} that a hit is copied from once the copy matches the platform's digest
   * (qits-3425), and otherwise up to {@value
   * #CLI_FETCH_ATTEMPTS} attempts {@value #CLI_FETCH_RETRY_SECONDS} seconds apart over curl, then
   * wget, then the refusal naming the image. Only after the last attempt does a mode print its
   * failure line and exit, as described below.
   *
   * <p><b>{@link CliFetch#RELEASE}</b> is the release prelude: inside {@code if
   * $QITS_ARTIFACTS_CLI_PACKAGE is set}, into {@value #CLI_DIR}, a missing fetcher or a download
   * that failed every attempt ({@code qits-ci: could not fetch <package> <version>}) {@code exit 1}s
   * the step, and the binary goes on {@code PATH}. Its bytes are what the release goldens hold.
   *
   * <p><b>{@link CliFetch#REPORT_HOOK}</b> is the QA report hook's: top level of the hook file (the
   * package check is the hook's own), into {@value #REPORT_CLI_DIR}, and every failure — no version,
   * no directory, no fetcher, a download failed on every attempt, no chmod — echoes what happened
   * and exits the HOOK non-zero. The bearer is a named variable spent through {@code ${v:+…}} rather than {@code set
   * --}, because the hook's {@code $1} is the exit code it reports.
   *
   * <p><b>{@link CliFetch#AUTOMATION}</b> is the report hook's text with every failure made the
   * step's: it demands the package as well, every message reads {@code qits-ci: the qits CLI could
   * not be fetched: <why>}, and it ends by putting {@value #CLI_DIR} on {@code PATH}. Same named
   * bearer, so the automation postlude's own {@code set --} list is untouched.
   *
   * <p>Package-private for {@link CiAutomationComposer}: a kind file's {@code qits-cli: true} spends
   * this text rather than a copy of it.
   *
   * @param image the step's declared image, which is ignored: the refusal names the ci-slot image
   *     every step runs in
   */
  static void cliFetch(StringBuilder out, String image, CliFetch mode) {
    boolean soft = mode != CliFetch.RELEASE;
    boolean automation = mode == CliFetch.AUTOMATION;
    String dir = mode == CliFetch.REPORT_HOOK ? REPORT_CLI_DIR : CLI_DIR;
    String noFetcher =
        shellQuote(
            automation
                ? "qits-ci: the qits CLI could not be fetched: the image for this step ("
                    + CiSlot.IMAGE_REPOSITORY
                    + ") has neither curl nor wget — add one to the image"
                : "qits-ci: the image for this step ("
                    + CiSlot.IMAGE_REPOSITORY
                    + ") has neither curl nor wget, so the qits CLI cannot be fetched into it —"
                    + (soft
                        ? " add one to the image to get its reports submitted"
                        : " add one to the image, or take the qits calls out of this step"));
    if (soft) {
      // Every failure line starts with this; the automation's says what the step died of.
      String failure = automation ? "qits-ci: the qits CLI could not be fetched: " : "qits-ci: ";
      if (automation) {
        // The report hook checks the package itself and skips; a kind that asked for the CLI
        // cannot run without it, so here an unconfigured package is a failure like any other.
        out.append("if [ -z \"${QITS_ARTIFACTS_CLI_PACKAGE:-}\" ]; then\n");
        out.append("  echo \"")
            .append(failure)
            .append("no qits CLI package is configured for this deployment\" >&2\n");
        out.append("  exit 1\n");
        out.append("fi\n");
      }
      out.append("if [ -z \"${QITS_ARTIFACTS_CLI_VERSION:-}\" ]; then\n");
      out.append("  echo \"")
          .append(failure)
          .append(
              "the qits CLI package is configured but no version was injected; the"
                  + " qits-ci that launched this step predates the CLI pin\" >&2\n");
      out.append("  exit 1\n");
      out.append("fi\n");
      out.append("mkdir -p ")
          .append(dir)
          .append(" || { echo \"")
          .append(failure)
          .append("could not create ")
          .append(dir)
          .append("\" >&2; exit 1; }\n");
      // The edge answers an anonymous read with a 401, so the bearer is this run's token, as in
      // the release prelude — held in a NAMED variable: `${v:+--header} ${v:+"$v"}` is two words
      // with a token and none without, on dash, bash and busybox ash alike.
      out.append("qits_cli_bearer=\n");
      out.append("if [ -n \"${QITS_TOKEN:-}\" ]; then\n");
      out.append("  qits_cli_bearer=\"Authorization: Bearer $QITS_TOKEN\"\n");
      out.append("fi\n");
      String header = " ${qits_cli_bearer:+--header} ${qits_cli_bearer:+\"$qits_cli_bearer\"}";
      cliDownload(
          out,
          "",
          dir,
          header,
          noFetcher,
          failure
              + (automation ? "the download of " : "could not fetch ")
              + "$QITS_ARTIFACTS_CLI_PACKAGE $QITS_ARTIFACTS_CLI_VERSION"
              + (automation ? " failed" : ""));
      out.append("chmod +x ")
          .append(dir)
          .append("/qits || { echo \"")
          .append(failure)
          .append("could not make ")
          .append(dir)
          .append("/qits executable\" >&2; exit 1; }\n");
      out.append(
          "echo \"qits-ci: fetched $QITS_ARTIFACTS_CLI_PACKAGE $QITS_ARTIFACTS_CLI_VERSION\""
              + " >&2\n");
      if (automation) {
        // Exported, so the kind's script - a child shell - inherits it.
        out.append("PATH=\"").append(dir).append(":$PATH\"\n");
        out.append("export PATH\n");
      }
      return;
    }
    out.append("if [ -n \"${QITS_ARTIFACTS_CLI_PACKAGE:-}\" ]; then\n");
    // Hard on the version, and the message names the real cause. The launcher's constant cannot be
    // blank (PlatformAccessCliBinary refuses that at class-init) and the variable is always sent,
    // so the only way to be inside this branch without one is a qits-ci older than the pin having
    // launched this step — which a re-run against a current qits-ci fixes.
    out.append(
        "  : \"${QITS_ARTIFACTS_CLI_VERSION:?the qits CLI package is configured but no version was"
            + " injected; the qits-ci that launched this step predates the CLI pin}\"\n");
    out.append("  mkdir -p ").append(dir).append('\n');
    // curl, then wget, then a refusal that names the image. An image with neither is a real
    // shape in the fleet's neighbourhood — docker:28-dind has wget and no curl — and the one
    // thing it must not produce is `curl: not found` from a line nobody can see the reason for.
    // Only the FETCH degrades: the CLI itself is a static binary, so everything downstream of
    // this block, the postlude's `qits artifacts publish` included, is unaffected by which arm
    // ran.
    // The download goes through the public edge, which answers an anonymous read with a 401.
    // `$QITS_TOKEN` is this run's ci-run token, exactly as `CiSlotSettings.BOOTSTRAP` reads
    // it for the daemon binary's own download, and the idiom is the same: a local `set --` builds
    // the bearer header as a positional list, spent as `"$@"` on both arms and never interpolated
    // into the url. `set --` is safe here because nothing else the release prelude, the declared
    // script's invocation or the postlude emits reads `$@`/`$1`/`$2` — check that before adding a
    // second such block. (The QA report hook's `$1` is its own file's, which is why the soft arm
    // above uses a named variable instead.) With no token `"$@"` expands to nothing.
    out.append("  set --\n");
    out.append("  if [ -n \"${QITS_TOKEN:-}\" ]; then\n");
    out.append("    set -- --header \"Authorization: Bearer $QITS_TOKEN\"\n");
    out.append("  fi\n");
    // The release prelude had no failure line of its own: `set -eu` ended the step on curl's own
    // stderr. The loop's last attempt says what failed, in the report hook's words, and exits 1.
    cliDownload(
        out,
        "  ",
        dir,
        " \"$@\"",
        noFetcher,
        "qits-ci: could not fetch $QITS_ARTIFACTS_CLI_PACKAGE $QITS_ARTIFACTS_CLI_VERSION");
    out.append("  chmod +x ").append(dir).append("/qits\n");
    out.append("  ln -sf ").append(dir).append("/qits ").append(dir).append("/qits-publish\n");
    out.append(
        "  echo \"qits-ci: fetched $QITS_ARTIFACTS_CLI_PACKAGE $QITS_ARTIFACTS_CLI_VERSION\""
            + " >&2\n");
    out.append("  PATH=\"").append(dir).append(":$PATH\"\n");
    out.append("  export PATH\n");
    out.append("fi\n");
  }

  /**
   * The download half of {@link #cliFetch}, shared by all three modes (qits-2101): the per-version
   * cache in {@value #CLI_CACHE_DIR}, then a bounded retry loop over curl, wget and the refusal, in
   * that order. It leaves the binary at {@code <dir>/qits} or ends the shell with {@code exit 1}; the
   * caller writes everything around it — the directory, the bearer, chmod, the log line, {@code
   * PATH}.
   *
   * <p><b>Every failure is retried, by the shell rather than by curl.</b> curl's own {@code --retry}
   * does not retry exit 18 ({@code CURLE_PARTIAL_FILE}, the connection closed mid-body), and on
   * 2026-11-11 live runs died on exactly that — {@code curl: (18) transfer closed with 37487784 bytes
   * remaining to read} — with {@code --retry 2} on the line. The loop is {@code CiSlotSettings
   * .BOOTSTRAP}'s idiom (qits-1809): any non-zero exit of either fetcher is one failed attempt, a
   * failed non-final attempt says {@code qits-ci: could not fetch the qits CLI (attempt n),
   * retrying}, and only the last prints {@code failureLine} and exits 1 — so each mode keeps the
   * failure line and the exit it always had. curl gets the bootstrap's stall bounds ({@code
   * --connect-timeout 10 --speed-limit 10240 --speed-time 30}: a slow transfer that still moves is
   * never cut off) and wget its idle timeout {@code -T 20}, which busybox and GNU wget both take.
   * Safe under the release prelude's {@code set -eu}: each fetcher runs as an {@code if} condition,
   * and every cache command that may fail is guarded.
   *
   * <p><b>The binary is cached per version</b> in {@value #CLI_CACHE_DIR}, the target's {@code
   * ci-daemon} volume, as {@code qits-cli-<version>} — only when that is a writable directory, the
   * version passes the bootstrap's character check, and, because every lease on the target can write
   * that volume, the step carries the platform's digest of the version, {@code
   * $QITS_ARTIFACTS_CLI_SHA256} (64 lowercase hex), and has {@code sha256sum} (qits-3425). Nothing
   * from the volume runs unchecked: a cached file is copied to {@code <dir>/qits} first and that
   * private copy is hashed; a match is {@code touch}ed and logged {@code qits-ci: using cached qits
   * CLI <package> <version>}, a mismatch is logged, removed from both places and fetched again. A
   * download always goes straight to {@code <dir>/qits} and is checked against the digest whenever
   * there is one, cache or not; a mismatch is removed and is the mode's failed download. Only a
   * checked copy fills the cache, through a {@code mktemp} part file renamed into place, best
   * effort. Files unused for 14 days are pruned — {@code qits-cli-*} only, never the daemon's.
   */
  private static void cliDownload(
      StringBuilder out,
      String indent,
      String dir,
      String header,
      String noFetcher,
      String failureLine) {
    String target = dir + "/qits";
    // The store is qits-artifacts' public name, code under the domain (qits-731): no URL
    // variable is read, so nothing in a step's environment decides where its CLI comes from.
    String cliUrl =
        " \"" + CLI_DOWNLOAD_BASE + "$QITS_ARTIFACTS_CLI_PACKAGE/$QITS_ARTIFACTS_CLI_VERSION\"";
    String pkg = "$QITS_ARTIFACTS_CLI_PACKAGE $QITS_ARTIFACTS_CLI_VERSION";
    List<String> lines =
        List.of(
            // The cache is used only with the platform's digest of this version and a sha256sum
            // to check it with (qits-3425): every lease on the target can write the volume.
            "qits_cli_sha=",
            "case \"${QITS_ARTIFACTS_CLI_SHA256:-}\" in",
            "  *[!0123456789abcdef]*) ;;",
            "  " + "?".repeat(64) + ")",
            "    if command -v sha256sum > /dev/null 2>&1; then",
            "      qits_cli_sha=$QITS_ARTIFACTS_CLI_SHA256",
            "    fi",
            "    ;;",
            "esac",
            "qits_cli_cache=",
            "qits_cli_fetch=1",
            "if [ -d " + CLI_CACHE_DIR + " ] && [ -w " + CLI_CACHE_DIR + " ]; then",
            "  if [ -n \"$qits_cli_sha\" ]; then",
            "    case \"$QITS_ARTIFACTS_CLI_VERSION\" in",
            "      .*|*[!A-Za-z0-9._-]*) ;;",
            "      *) qits_cli_cache=\"" + CLI_CACHE_DIR + "/qits-cli-$QITS_ARTIFACTS_CLI_VERSION\" ;;",
            "    esac",
            "  fi",
            "  find "
                + CLI_CACHE_DIR
                + " -maxdepth 1 -name 'qits-cli-*' -mtime +14 -delete 2>/dev/null || true",
            "fi",
            // Copied out first, then the private copy is hashed: the file on the volume may be
            // swapped at any moment, the copy may not.
            "if [ -n \"$qits_cli_cache\" ] && [ -s \"$qits_cli_cache\" ]; then",
            "  if cp \"$qits_cli_cache\" " + target + " 2>/dev/null; then",
            "    qits_cli_got=$(sha256sum < " + target + " 2>/dev/null) || qits_cli_got=",
            "    if [ \"${qits_cli_got%% *}\" = \"$qits_cli_sha\" ]; then",
            "      touch \"$qits_cli_cache\" 2>/dev/null || true",
            "      echo \"qits-ci: using cached qits CLI " + pkg + "\" >&2",
            "      qits_cli_fetch=",
            "    else",
            "      echo \"qits-ci: cached qits CLI "
                + pkg
                + " does not match its digest, fetching again\" >&2",
            "      rm -f \"$qits_cli_cache\" 2>/dev/null || true",
            "      rm -f " + target + " 2>/dev/null || true",
            "    fi",
            "  fi",
            "fi",
            "qits_cli_attempt=1",
            "while [ -n \"$qits_cli_fetch\" ]; do",
            "  if command -v curl > /dev/null 2>&1; then",
            "    if curl -fsSL --connect-timeout 10 --speed-limit 10240 --speed-time 30"
                + header
                + " -o "
                + target
                + cliUrl
                + "; then",
            "      break",
            "    fi",
            "  elif command -v wget > /dev/null 2>&1; then",
            "    if wget -q -T 20" + header + " -O " + target + cliUrl + "; then",
            "      break",
            "    fi",
            "  else",
            "    echo " + noFetcher + " >&2",
            "    exit 1",
            "  fi",
            "  if [ \"$qits_cli_attempt\" -ge " + CLI_FETCH_ATTEMPTS + " ]; then",
            "    echo \"" + failureLine + "\" >&2",
            "    exit 1",
            "  fi",
            "  echo \"qits-ci: could not fetch the qits CLI (attempt $qits_cli_attempt), retrying\""
                + " >&2",
            "  qits_cli_attempt=$((qits_cli_attempt + 1))",
            "  sleep " + CLI_FETCH_RETRY_SECONDS,
            "done",
            // The download is checked whenever there is a digest, and a mismatch is the mode's
            // failed download. Only a checked copy fills the cache, through a part file renamed
            // into place, best effort.
            "if [ -n \"$qits_cli_fetch\" ] && [ -n \"$qits_cli_sha\" ]; then",
            "  qits_cli_got=$(sha256sum < " + target + " 2>/dev/null) || qits_cli_got=",
            "  qits_cli_got=${qits_cli_got%% *}",
            "  if [ \"$qits_cli_got\" != \"$qits_cli_sha\" ]; then",
            "    rm -f " + target + " 2>/dev/null || true",
            "    echo \"qits-ci: the fetched qits CLI "
                + pkg
                + " has SHA-256 $qits_cli_got, not $qits_cli_sha\" >&2",
            "    echo \"" + failureLine + "\" >&2",
            "    exit 1",
            "  fi",
            "  if [ -n \"$qits_cli_cache\" ]; then",
            "    qits_cli_part=$(mktemp \"$qits_cli_cache.part.XXXXXX\" 2>/dev/null) || qits_cli_part=",
            "    if [ -n \"$qits_cli_part\" ]; then",
            "      if ! cp "
                + target
                + " \"$qits_cli_part\" 2>/dev/null"
                + " || ! mv -f \"$qits_cli_part\" \"$qits_cli_cache\" 2>/dev/null; then",
            "        rm -f \"$qits_cli_part\" 2>/dev/null || true",
            "      fi",
            "    fi",
            "  fi",
            "fi");
    for (String line : lines) {
      out.append(indent).append(line).append('\n');
    }
  }

  /**
   * The prelude text of a step that declares {@code build: true} (or {@code docker: true}): the
   * platform builder demanded through {@code $BUILDKIT_HOST} before anything is built, then the
   * run's credential written as {@code /tmp/qits-client-id} and {@code /tmp/qits-client-secret} for
   * a buildctl {@code --secret}. Nothing at all for a step declaring neither.
   *
   * <p>Package-private for {@link CiAutomationComposer}: a kind file's {@code build: true} means
   * exactly what it means on a slot step, so it is this text, not a copy of it.
   */
  static void buildEnvironment(StringBuilder out, boolean build, boolean docker) {
    if (build) {
      // The platform builder, demanded loudly before anything is built. Unset means a
      // qits-ci/runner pair too old to inject it; EMPTY is the kill switch. Either way a
      // build-mode step must fail here, naming the cause, rather than reach for a socket it is not
      // handed.
      out.append(
          ": \"${BUILDKIT_HOST:?the platform builder is off or not injected; this step builds only"
              + " through it}\"\n");
      // Where it pushes needs no line of its own: the registry is `registry.qits.$QITS_DOMAIN`
      // (qits-731), and the domain is demanded at the top of every step's prelude.
    }
    if (build || docker) {
      // The run's credential as two FILES, for a buildctl `--secret id=…,src=…` that writes no
      // layer: a Dockerfile's `--secret id=qits-client-id`/`qits-client-secret` is consumed as
      // `QITS_MAVEN_AUTH_USR`/`PSW` for the maven mirror. In a subshell, so `umask 077` bounds these
      // two files and does not silently follow the whole script.
      //
      // The file NAMES are history: they carried a commissioned client's id and secret while a step
      // ran on qits-net. A step holds `$QITS_TOKEN` and nothing else now (qits-515), so the id is
      // `$QITS_TOKEN_SUBJECT` — this run's own subject, sent alongside the token by
      // `CiSlotSpecs` — and the secret is the token, which is what the edge's Basic realm
      // introspects. With no token the files are empty.
      out.append("(\n");
      out.append("  umask 077\n");
      out.append("  if [ -n \"${QITS_TOKEN:-}\" ]; then\n");
      out.append(
          "    printf '%s' \"${QITS_TOKEN_SUBJECT:-qits-ci-run}\" > /tmp/qits-client-id\n");
      out.append("    printf '%s' \"$QITS_TOKEN\" > /tmp/qits-client-secret\n");
      out.append("  else\n");
      out.append("    printf '' > /tmp/qits-client-id\n");
      out.append("    printf '' > /tmp/qits-client-secret\n");
      out.append("  fi\n");
      out.append(")\n");
    }
  }

  /**
   * One stderr line, {@code qits-ci: caches m2=<size> pnpm=<size>}, saying how much the target's
   * two cache volumes hold (qits-1655): {@code CiSlotSettings.BOOTSTRAP} points maven at {@value
   * #CACHE_ROOT}m2 and npm/pnpm at {@value #CACHE_ROOT}pnpm when they are mounted, and this line in
   * a step's own log is how anyone sees that they are, and that they grow and are reused. A size is
   * {@code du -sh}'s first field, {@code absent} for a directory that is not there, and {@code
   * unknown} when {@code du} fails. It never fails the step: each failure is absorbed where it
   * happens, so it reads the same under the prelude's {@code set -eu} or without it.
   *
   * <p>Package-private for {@link CiAutomationComposer}, whose prelude carries it too.
   */
  static void cacheSizes(StringBuilder out) {
    out.append("qits_caches=\n");
    out.append("for qits_cache in m2 pnpm; do\n");
    out.append("  if [ -d \"").append(CACHE_ROOT).append("$qits_cache\" ]; then\n");
    out.append("    qits_cache_size=$(du -sh \"")
        .append(CACHE_ROOT)
        .append("$qits_cache\" 2>/dev/null | cut -f1) || qits_cache_size=\n");
    out.append("    qits_cache_size=${qits_cache_size:-unknown}\n");
    out.append("  else\n");
    out.append("    qits_cache_size=absent\n");
    out.append("  fi\n");
    out.append("  qits_caches=\"$qits_caches $qits_cache=$qits_cache_size\"\n");
    out.append("done\n");
    out.append("echo \"qits-ci: caches$qits_caches\" >&2 || true\n");
  }

  /**
   * One entry's SBOM submit on one step: <b>every release step carries it</b>, guarded on the
   * declared file being there, because the composer cannot see which step writes it — an image or
   * daemon SBOM comes out of a {@code build: true} step, a jar's out of the last step that runs maven
   * — and no single step reaches both. A re-submit is idempotent (qits-artifacts answers {@code
   * alreadyPublished}, first write wins), so a file two steps both hold costs a second PUT and
   * nothing else.
   *
   * <p>An {@code if-changed} entry is the exception: it is submitted only on the publishing step,
   * and only after its publish answered {@code published <v>}. An {@code unchanged since <v>}
   * published nothing at {@code $QITS_VERSION}, so an SBOM PUT there would describe a version that
   * does not exist — and an earlier step cannot know the answer yet. The publish itself already read
   * the file ({@code --sbom}, the hash covers it), so that step holding it is not a guess.
   */
  private static void sbomSubmit(
      StringBuilder out, SlotArtifact artifact, int index, boolean publishing) {
    if (!artifact.hasSbom()) {
      return;
    }
    String type = quote(artifact.artifact().type().declared());
    String name = quote(artifact.artifact().name());
    String file = quote(artifact.sbomPath());
    if (artifact.artifact().publishIfChanged()) {
      if (publishing) {
        out.append("case \"$")
            .append(publishedVariable(index))
            .append("\" in published\\ *) qits artifacts publish sbom submit --type ")
            .append(type)
            .append(" --name ")
            .append(name)
            .append(" --version \"$QITS_VERSION\" --file ")
            .append(file)
            .append(" ;; esac\n");
      }
      return;
    }
    out.append("if [ -f ").append(file).append(" ]; then\n");
    out.append("  qits artifacts publish sbom submit --type ")
        .append(type)
        .append(" --name ")
        .append(name)
        .append(" \\\n");
    out.append("    --version \"$QITS_VERSION\" --file ").append(file).append('\n');
    out.append("fi\n");
  }

  /**
   * One entry's presence check, on the <b>last</b> release step only: after every step that could
   * have produced the declared SBOM has run and submitted it, the store must hold it at {@code
   * $QITS_VERSION}, or the step fails naming the entry and the path. This is what turns the per-step
   * {@code [ -f … ]} guard from "silently nothing" into "nothing, loudly, before the release goes
   * green".
   *
   * <p>{@code qits artifacts publish exists sbom <packageType>/<packageName> <version>} is the CLI's
   * one existence question for an SBOM; exit 1 is absent and exit 2 is "could not ask", and both
   * fail the step — a release whose SBOM nobody can confirm is not one to call green.
   *
   * <p>An {@code if-changed} entry is checked only when its publish answered {@code published <v>}:
   * {@code unchanged since <v>} published nothing at this version, so there is nothing to find.
   */
  private static void sbomPresence(
      StringBuilder out,
      SlotArtifact artifact,
      int index,
      boolean publishing,
      String artifactsPath) {
    if (!artifact.hasSbom()) {
      return;
    }
    String type = artifact.artifact().type().declared();
    String name = artifact.artifact().name();
    String check =
        "qits artifacts publish exists sbom "
            + quote(type + "/" + name)
            + " \"$QITS_VERSION\" \\\n"
            + "  || { echo "
            + shellQuote(
                artifactsPath
                    + " declares sbom: "
                    + artifact.sbomPath()
                    + " for "
                    + type
                    + " "
                    + name
                    + ", and no release step produced it")
            + " >&2; exit 1; }\n";
    if (artifact.artifact().publishIfChanged()) {
      if (!publishing) {
        return;
      }
      out.append("case \"$")
          .append(publishedVariable(index))
          .append("\" in published\\ *)\n");
      block(out, check, "  ");
      out.append("  ;;\n");
      out.append("esac\n");
      return;
    }
    out.append(check);
  }

  /** The shell variable an {@code if-changed} entry's publish answer is kept in. */
  private static String publishedVariable(int index) {
    return "qits_published_" + index;
  }

  /** The shell variable a link-group member's dry-run answer is kept in. */
  private static String dryRunVariable(int index) {
    return "qits_dry_run_" + index;
  }

  /** The shell variable saying whether a link group publishes: {@code changed} or {@code unchanged}. */
  private static String groupVariable(int group) {
    return "qits_link_group_" + group;
  }

  /**
   * Each entry's {@code if-changed} link group, or {@code -1}. A group is the entries {@code link:}
   * joins, directly or through each other, when there are two or more of them; the parser holds them
   * to one {@code publish:}, so a group is if-changed as a whole or not at all. An {@code always}
   * group needs nothing: every member publishes at every release anyway.
   */
  static int[] ifChangedLinkGroups(List<SlotArtifact> artifacts) {
    int[] parent = new int[artifacts.size()];
    Map<String, Integer> byArtifactId = new HashMap<>();
    for (int i = 0; i < artifacts.size(); i++) {
      parent[i] = i;
      if (artifacts.get(i).artifact().type() == CiArtifact.Type.MAVEN) {
        byArtifactId.put(CiReleaseSlotParser.artifactId(artifacts.get(i).artifact().name()), i);
      }
    }
    for (int i = 0; i < artifacts.size(); i++) {
      for (String link : artifacts.get(i).link()) {
        Integer target = byArtifactId.get(link);
        if (target != null) {
          parent[root(parent, i)] = root(parent, target);
        }
      }
    }
    Map<Integer, Integer> size = new HashMap<>();
    for (int i = 0; i < artifacts.size(); i++) {
      size.merge(root(parent, i), 1, Integer::sum);
    }
    int[] group = new int[artifacts.size()];
    for (int i = 0; i < artifacts.size(); i++) {
      int r = root(parent, i);
      group[i] = size.get(r) > 1 && artifacts.get(i).artifact().publishIfChanged() ? r : -1;
    }
    return group;
  }

  private static int root(int[] parent, int at) {
    while (parent[at] != at) {
      at = parent[at];
    }
    return at;
  }

  /**
   * The publish calls, in the order the class javadoc states. An {@code if-changed} entry's answer
   * is captured — {@code var=$(…)} on its own line still fails the step under {@code set -e} on a
   * non-zero exit — echoed, and read by its SBOM submit; every other call simply runs.
   *
   * <p><b>An {@code if-changed} link group publishes together or not at all.</b> Linked jars are the
   * ones consumers take together, often through one version property, so one member published at
   * the release version and another left at an older one would point that property at a version
   * that does not exist. Every member is first asked with {@code --dry-run}; when any answers other
   * than {@code unchanged since <v>}, every member publishes unconditionally (a linked sibling then
   * sits at the release version), and otherwise each keeps its dry-run answer and nothing is
   * uploaded.
   */
  private static void publishBlock(StringBuilder out, Postlude postlude) {
    List<SlotArtifact> artifacts = postlude.artifacts();
    Map<String, String> mavenByArtifactId = new HashMap<>();
    for (SlotArtifact artifact : artifacts) {
      if (artifact.artifact().type() == CiArtifact.Type.MAVEN) {
        mavenByArtifactId.put(
            CiReleaseSlotParser.artifactId(artifact.artifact().name()), artifact.artifact().name());
      }
    }
    List<Integer> order = publishOrder(artifacts);
    int[] group = ifChangedLinkGroups(artifacts);
    // THE LINK GROUP'S DRY RUN: every member is asked first, uploading nothing. One `changed` (or
    // a re-run's `published <v>`) makes the whole group publish below; all `unchanged since` makes
    // it publish nothing. So linked jars that consumers pin through one property never part ways.
    Set<Integer> grouped = new HashSet<>();
    for (int i : order) {
      if (group[i] < 0) {
        continue;
      }
      if (grouped.add(group[i])) {
        out.append(groupVariable(group[i])).append("=unchanged\n");
      }
      out.append(dryRunVariable(i))
          .append("=$(")
          .append(publishCall(artifacts.get(i), mavenByArtifactId, true, true))
          .append(")\n");
      out.append("echo \"dry run: $").append(dryRunVariable(i)).append("\"\n");
      out.append("case \"$")
          .append(dryRunVariable(i))
          .append("\" in unchanged\\ since\\ *) ;; *) ")
          .append(groupVariable(group[i]))
          .append("=changed ;; esac\n");
    }
    for (int i : order) {
      SlotArtifact artifact = artifacts.get(i);
      if (group[i] >= 0) {
        out.append("if [ \"$").append(groupVariable(group[i])).append("\" = changed ]; then\n");
        out.append("  ")
            .append(publishedVariable(i))
            .append("=$(")
            .append(publishCall(artifact, mavenByArtifactId, false, false))
            .append(")\n");
        out.append("else\n");
        out.append("  ")
            .append(publishedVariable(i))
            .append("=$")
            .append(dryRunVariable(i))
            .append("\n");
        out.append("fi\n");
        out.append("echo \"$").append(publishedVariable(i)).append("\"\n");
        continue;
      }
      String call = publishCall(artifact, mavenByArtifactId, artifact.artifact().publishIfChanged(), false);
      if (artifact.artifact().publishIfChanged()) {
        out.append(publishedVariable(i)).append("=$(").append(call).append(")\n");
        out.append("echo \"$").append(publishedVariable(i)).append("\"\n");
      } else {
        out.append(call).append('\n');
      }
    }
    publishContractsAndDocs(out, postlude);
  }

  /** One {@code qits artifacts publish maven|npm} call for an entry. */
  private static String publishCall(
      SlotArtifact artifact, Map<String, String> mavenByArtifactId, boolean ifChanged, boolean dryRun) {
    StringBuilder call = new StringBuilder("qits artifacts publish ");
    call.append(artifact.artifact().type().declared())
        .append(" --name ")
        .append(quote(artifact.artifact().name()))
        .append(" --path ")
        .append(quote(artifact.path()));
    if (artifact.hasSbom()) {
      call.append(" --sbom ").append(quote(artifact.sbomPath()));
    }
    for (String glob : artifact.include()) {
      call.append(" --include ").append(quote(glob));
    }
    for (String link : artifact.link()) {
      call.append(" --link ").append(quote(mavenByArtifactId.get(link)));
    }
    if (ifChanged) {
      call.append(" --if-changed");
    }
    if (dryRun) {
      call.append(" --dry-run");
    }
    call.append(" --version \"$QITS_VERSION\"");
    return call.toString();
  }

  /**
   * The contract packages, the golden-master docs, the {@code @sourcemaps} site and the {@code
   * @apidocs} documents.
   */
  private static void publishContractsAndDocs(StringBuilder out, Postlude postlude) {
    List<SlotArtifact> artifacts = postlude.artifacts();
    CiContracts contracts = postlude.contracts();
    if (contracts != null) {
      for (CiContracts.Package contract : postlude.contractPackages()) {
        out.append("qits artifacts publish contract --kind ")
            .append(quote(contract.kind().declared()))
            .append(" --ecosystem ")
            .append(quote(contract.ecosystem().declared()))
            .append(" --name ")
            .append(quote(contract.name()))
            .append(" --application ")
            .append(quote(contracts.application()));
        if (!contract.provider().isEmpty()) {
          out.append(" --provider ").append(quote(contract.provider()));
        }
        out.append(" --from ")
            .append(quote(contract.from()))
            .append(" --version \"$QITS_VERSION\"\n");
      }
      if (contracts.goldenMasters() != null) {
        out.append("qits artifacts publish contract-docs --application ")
            .append(quote(contracts.application()))
            .append(" --from ")
            .append(quote(contracts.goldenMasters().from()));
        for (CiContracts.Package contract : contracts.goldenMasterPackages()) {
          out.append(" --package ")
              .append(quote(contract.ecosystem().declared() + "=" + contract.name()));
        }
        if (contracts.entities() != null) {
          out.append(" --entities ").append(quote(contracts.entities()));
        }
        if (contracts.database() != null) {
          out.append(" --database ").append(quote(contracts.database()));
        }
        out.append(" --version \"$QITS_VERSION\"").append(META).append('\n');
      }
      // THE ROUTES SITE (qits-1948): the recorded route freezes as a docs site of their own. No
      // announcement row, like @contracts — an unchanged tree publishes nothing, which the CLI's
      // --if-changed decides from its content hash, and a row cannot say "nothing this time".
      if (contracts.routesFrom() != null) {
        // THE FREEZES ARE FILES AGAIN FIRST (qits-3013). A repository with `.baselines/` at its root
        // keeps its freezes out of git — gitignored, one `.baselines/<path>.ref` reference each, the
        // bytes in qits-artifacts' blob store (the screenshot-baselines kind file pushes them) — so
        // the release checkout holds no freeze at all, and the site would be published empty. The
        // pull downloads exactly the references under routes.from, verified against their hashes,
        // and a missing or mismatched blob fails the step under the wrapper's `set -e` like every
        // other line here (inside `then`, never the condition, so `-e` still applies). The `.ref`
        // files never enter the site: they live under `.baselines/`, never under routes.from, and
        // `--dir` packs only routes.from. The pulled bytes are the ones the references name, so the
        // tree hashes exactly as the committed files did and `--if-changed` answers as before.
        // Without `.baselines/` the guard is false and nothing else changes; a repository that does
        // not declare routes gets no line at all.
        out.append("if [ -d .baselines ]; then\n");
        out.append("  qits artifacts baselines pull --include ")
            .append(quote(baselinesInclude(contracts.routesFrom())))
            .append('\n');
        out.append("fi\n");
        out.append("qits artifacts publish docs submit --site ")
            .append(quote("@routes/" + contracts.application()))
            .append(" --dir ")
            .append(quote(contracts.routesFrom()))
            .append(" --if-changed --version \"$QITS_VERSION\"")
            .append(META)
            .append('\n');
      }
    }
    for (SlotArtifact artifact : artifacts) {
      // THE SOURCE-MAP SITE (qits-2765): the directory the app recipe's image step exported from the
      // Dockerfile's `sourcemaps` stage, published at EVERY version — no --if-changed — because
      // qits-observability looks a browser error's map up by the release it reports, and a skipped
      // version would be a lookup that can never resolve. Unchanged chunks are identical blobs, so
      // the store keeps them once. A declaration with nothing exported is a red release, named.
      if (artifact.publishesSourcemaps()) {
        String site = quote(artifact.artifact().name());
        String dir = quote(SlotArtifact.SOURCEMAPS_DIR);
        out.append("[ -d ")
            .append(dir)
            .append(" ] || { echo \"qits-ci: release.yml declares ")
            .append(artifact.artifact().name())
            .append(" but this step exported no ")
            .append(SlotArtifact.SOURCEMAPS_DIR)
            .append("/ (the app recipe exports the sourcemaps stage of the Dockerfile)\" >&2; exit 1; }\n");
        out.append("qits artifacts publish docs submit --site ")
            .append(site)
            .append(" --dir ")
            .append(dir)
            .append(" --version \"$QITS_VERSION\"")
            .append(META)
            .append('\n');
      }
      if (artifact.publishesApidocs()) {
        out.append("qits artifacts publish docs submit --site ")
            .append(quote(artifact.artifact().name()))
            .append(" --openapi ")
            .append(quote(artifact.path()))
            .append(" --version \"$QITS_VERSION\"")
            .append(META)
            .append('\n');
      }
    }
    // THE CHANGELOG, last of every release (qits-893), and required: a release that cannot say what
    // it changed is a red publish. The prelude's fetch is soft on the package (see cliFetch), so a
    // step that reached here without a `qits` is told why in so many words rather than dying on
    // `qits: not found`.
    out.append(
        "command -v qits > /dev/null 2>&1 || { echo \"qits-ci: the changelog cannot be published:"
            + " this release step has no qits CLI (QITS_ARTIFACTS_CLI_PACKAGE unset or the fetch was"
            + " skipped)\" >&2; exit 1; }\n");
    out.append("qits artifacts publish changelog --version \"$QITS_VERSION\"")
        .append(META)
        .append('\n');
  }

  /**
   * The {@code qits artifacts baselines pull --include} glob for everything under a {@code
   * routes.from} directory (qits-3013). The CLI matches a java {@code PathMatcher} glob against
   * normalised root-relative paths, so the spellings {@link CiReleaseSlotParser#requireDownward}
   * lets through that no such path carries — a leading {@code ./}, a trailing {@code /} — are
   * dropped first, and a directory that is the root itself pulls everything. The result is still
   * {@link CiReleaseSlotParser#INCLUDE_SAFE}, so it is single-quoted like every declared value.
   */
  static String baselinesInclude(String routesFrom) {
    String dir = routesFrom;
    while (dir.startsWith("./")) {
      dir = dir.substring(2);
    }
    while (dir.endsWith("/")) {
      dir = dir.substring(0, dir.length() - 1);
    }
    return dir.isEmpty() || dir.equals(".") ? "**" : dir + "/**";
  }

  /**
   * The provenance a docs bundle and the changelog are published with, read from the step's own
   * environment.
   */
  private static final String META =
      " --meta git.commit.hash=\"$QITS_CI_SHA\" --meta git.repository.name=\"$QITS_CI_REPO_NAME\"";

  /**
   * The indices of the maven and npm entries in publish order: <b>a linked sibling before every
   * entry linking it</b>, and declared order wherever {@code link:} says nothing. Each round takes
   * the earliest-declared entry whose links are all decided, so the order is stable. The parser has
   * already refused a cycle and a link to anything but another maven entry of the same file.
   */
  static List<Integer> publishOrder(List<SlotArtifact> artifacts) {
    List<Integer> pending = new ArrayList<>();
    for (int i = 0; i < artifacts.size(); i++) {
      if (artifacts.get(i).uploaded()) {
        pending.add(i);
      }
    }
    Set<String> decided = new HashSet<>();
    List<Integer> order = new ArrayList<>();
    while (!pending.isEmpty()) {
      Integer next = null;
      for (Integer candidate : pending) {
        if (decided.containsAll(artifacts.get(candidate).link())) {
          next = candidate;
          break;
        }
      }
      if (next == null) {
        throw new IllegalStateException(
            "link: forms a cycle the parser should have refused: " + pending);
      }
      pending.remove(next);
      order.add(next);
      SlotArtifact chosen = artifacts.get(next);
      if (chosen.artifact().type() == CiArtifact.Type.MAVEN) {
        decided.add(CiReleaseSlotParser.artifactId(chosen.artifact().name()));
      }
    }
    return order;
  }

  /**
   * The declared script, ready to sit inside a quoted heredoc: verbatim, newline-terminated, and
   * refused outright when it carries the delimiter.
   */
  /**
   * <b>The lockfile origin check</b> (qits-731): a POSIX {@code sh} script that fails, naming the
   * file and up to five entries, when any {@code package-lock.json} under the working directory pins
   * a {@code resolved} URL outside {@code https://registry.qits.$QITS_DOMAIN/} and {@code
   * https://mirror.qits.$QITS_DOMAIN/}.
   *
   * <p><b>Always the platform's origins, never {@code $QITS_NPM_REGISTRY_URL}/{@code
   * $QITS_NPM_PROXY_URL}</b> (qits-3004): those two are where a step READS, and the node's runner
   * may point them at its node's mirror; a lockfile is committed content, and what it may name is
   * the platform's public names whatever node the step runs on.
   *
   * <p><b>{@code find}, not {@code git ls-files}</b>, because a submodule's files are not tracked by
   * the repository that holds the gitlink: a lockfile under {@code service/src/main/webui} is in the
   * tree once the submodule is materialised and in no index the parent can list. {@code
   * node_modules}, {@code target} and {@code .git} are pruned. An installed package's own lockfile
   * is that package's business. {@code target} — Maven's build output — is pruned because a run
   * continuing on a held lease (qits-732) keeps the previous run's uncleaned {@code target}, where a
   * test may have written its own lockfile naming an in-test registry; no committed lockfile lives
   * under a {@code target} directory in the first place (qits-1802).
   *
   * <p><b>Only a value carrying {@code ://} is an address.</b> npm also writes {@code resolved} for a
   * workspace or {@code file:} link, as a relative path; that names no host and is left alone. A
   * {@code git+https://} or {@code git+ssh://} entry is an address outside both registries and is
   * refused like any other.
   *
   * <p><b>grep, sed and awk, nothing else</b> — the tools every step image has, docker:28-dind's
   * busybox included, which is the floor the class javadoc sets for the prelude. No {@code node}:
   * an image that installs nothing has none, and must still be able to run this and pass. {@code
   * grep -o} rather than a line-anchored read, so a lockfile written on one line is read the same.
   * The prefixes are compared with awk's {@code index}, never a regex, so the dots in a domain
   * match only dots.
   *
   * <p>Package-private for {@code CiReleaseComposerTest}, which runs it under {@code sh} against a
   * good lockfile and a bad one.
   */
  static String lockfileOriginCheck() {
    return """
        # qits-ci: every npm lockfile here resolves from the platform's two registries (qits-731).
        set -eu
        : "${QITS_DOMAIN:?this step was told no QITS_DOMAIN, so no lockfile origin can be checked}"
        # The COMMITTED origins, never $QITS_NPM_*: those are where this step reads (qits-3004).
        registry="https://registry.qits.$QITS_DOMAIN/"
        mirror="https://mirror.qits.$QITS_DOMAIN/"
        find . \\( -name target -o -name node_modules -o -name .git \\) -prune -o -name package-lock.json -print | {
          refused=0
          while IFS= read -r lock; do
            foreign=$(grep -o '"resolved": *"[^"]*"' "$lock" \\
              | sed -e 's/^"resolved": *"//' -e 's/"$//' \\
              | awk -v r="$registry" -v m="$mirror" \\
                'index($0, "://") && index($0, r) != 1 && index($0, m) != 1')
            if [ -n "$foreign" ]; then
              count=$(printf '%s\\n' "$foreign" | wc -l | tr -d ' ')
              echo "qits-ci: $lock resolves $count package(s) outside $registry and $mirror:" >&2
              printf '%s\\n' "$foreign" | head -n 5 | sed 's/^/  /' >&2
              refused=1
            fi
          done
          if [ "$refused" -ne 0 ]; then
            echo "qits-ci: no lockfile is rewritten on this platform. Regenerate it against the" \\
              "public registries (npm_config_registry=${mirror}npm/npmjs/," \\
              "npm_config_@qits:registry=${registry}artifacts/npm/npm/) and commit it." >&2
            exit 1
          fi
        }
        """;
  }

  /**
   * <b>The migration version check</b> (qits-1669): a POSIX {@code sh} script over every Flyway
   * migration in the tree — a regular file {@code V<digits>__*.sql} under a {@code
   * src/main/resources/} with a {@code db/} directory somewhere below it, or (a Go repository, epic
   * qits-3101: the golib migrator reads Flyway's naming) directly in a directory named {@code
   * migrations}, {@code target}, {@code node_modules} and {@code .git} pruned. Each directory is a lineage of its own, so two services'
   * {@code V5} are no collision. Versions compare as numbers: {@code V057} is {@code V57}.
   *
   * <p><b>Duplicates, always.</b> Two files with one version in one directory fail, naming both and
   * the version after the directory's highest.
   *
   * <p><b>Order, on a release step only</b> — {@code $QITS_VERSION} non-empty and a git checkout
   * here. It fetches main into {@code refs/qits/migration-check-main} and fails on a migration the
   * tree has and main does not at that path, when its version is not above the highest main already
   * holds in that directory: an environment migrated from main would refuse it as out of order. A
   * directory main does not have constrains nothing.
   *
   * <p>Every problem is reported before the exit. Clean, it prints one line: how many lineages it
   * read, or that there are none. The tool floor is {@link #lockfileOriginCheck()}'s minus awk — the
   * rows are cut by {@code sed -E} and sorted by {@code sort -n}, and the rest is the shell's own.
   *
   * <p>Package-private for {@code CiReleaseComposerTest}, which runs it under {@code sh}.
   */
  static String migrationVersionCheck() {
    return """
        # qits-ci: every migration lineage here holds each version once, none behind main's (qits-1669).
        set -eu
        pattern='(^|/)(src/main/resources/(.*/)?db/(.*/)?|migrations/)V[0-9]+__[^/]*\\.sql$'
        # One row per migration, `<dir>|<version>|<file>`, the version without its leading zeros so V057
        # and V57 are the same number, sorted by directory and then numerically by version.
        rows() {
          grep -E "$pattern" | sed -E 's#^(.*)/V0*([0-9]+)__[^/]*$#\\1|\\2|&#' | sort -t '|' -k1,1 -k2,2n
        }
        # The highest version $2's rows hold in directory $1, into $top; empty when they hold none.
        highest() {
          top=
          while IFS='|' read -r hd hv hf; do
            if [ "$hd" = "$1" ]; then top=$hv; fi
          done <<EOF
        $2
        EOF
        }
        here=$(find . \\( -name target -o -name node_modules -o -name .git \\) -prune \\
          -o -type f -name 'V*__*.sql' -print | sed 's#^\\./##' | rows)
        if [ -z "$here" ]; then
          echo "qits-ci: no migrations here" >&2
          exit 0
        fi
        refused=0
        lineages=0
        pd=
        pv=
        pf=
        while IFS='|' read -r d v f; do
          if [ "$d" != "$pd" ]; then
            lineages=$((lineages + 1))
          elif [ "$v" = "$pv" ]; then
            highest "$d" "$here"
            echo "qits-ci: $d has more than one migration with version $v: $pf $f" >&2
            echo "qits-ci: rename one of them to V$((top + 1))__..." >&2
            refused=1
          fi
          pd=$d
          pv=$v
          pf=$f
        done <<EOF
        $here
        EOF
        if [ -n "${QITS_VERSION:-}" ] && git rev-parse --git-dir >/dev/null 2>&1; then
          git fetch -q "${QITS_CI_REPOSITORY_URL:?this step was told no QITS_CI_REPOSITORY_URL}" \\
            '+refs/heads/main:refs/qits/migration-check-main'
          main=$(git ls-tree -r --name-only refs/qits/migration-check-main | rows)
          nl='
        '
          while IFS='|' read -r d v f; do
            case "$nl$main$nl" in
              *"|$f$nl"*) continue ;;
            esac
            highest "$d" "$main"
            if [ -n "$top" ] && [ "$v" -le "$top" ]; then
              echo "qits-ci: $f is version $v, but main already has V$top in $d;" \\
                "production would refuse it as out of order" >&2
              highest "$d" "$here"
              echo "qits-ci: rename it to V$((top + 1))__..." >&2
              refused=1
            fi
          done <<EOF
        $here
        EOF
        fi
        if [ "$refused" -ne 0 ]; then
          exit 1
        fi
        echo "qits-ci: migration versions checked ($lineages lineages)" >&2
        """;
  }

  /**
   * <b>The Go module origin check</b> (epic qits-3101): a POSIX {@code sh} script that fails when a
   * Go build here could take code the platform does not serve or cannot verify.
   *
   * <p><b>Why it does not read go.sum for hosts.</b> npm's lockfile is an address list, so {@link
   * #lockfileOriginCheck()} reads it for hosts. A {@code go.sum} is not: it holds module paths and
   * hashes, and the go command fetches every module through {@code GOPROXY} whatever host its path
   * names. So the origin is {@code GOPROXY}'s, which the lease sets in one place (qits-3107 sets
   * the mirror there), and the hashes keep a proxy honest. What can still take code from
   * elsewhere, or skip the hashes, is refused.
   *
   * <p><b>Go reads, not this script</b> (security review): every file is parsed by {@code go mod
   * edit -json} or {@code go work edit -json}, and the environment is read by {@code go env}, so a
   * quoted path, a comment inside one, the user's go env file and {@code GOROOT/go.env} are all
   * seen as go sees them. Refused:
   *
   * <ul>
   *   <li>a {@code replace} with no version (a directory) or a {@code go.work} {@code use}: an
   *       absolute path always, and a relative one that leaves the checkout or names no directory
   *       in it, symlinks resolved ({@code cd} and {@code pwd -P}); a path the JSON reader cannot
   *       decode;
   *   <li>in {@code GOFLAGS}, split into fields as go splits it, {@code --x} read as {@code -x} and a
   *       value after {@code =} or in the next field: {@code -insecure} and {@code -modfile} in any
   *       spelling, and {@code -mod=mod} (the build rewrites go.mod and go.sum — no lockfile is
   *       rewritten on this platform);
   *   <li>{@code GOINSECURE}, {@code GONOSUMCHECK} or {@code GONOVERIFY} set;
   *   <li>by allowlist: a {@code GOPROXY} entry that is not {@code https://…}, {@code direct} or
   *       {@code off} (any case), unless it is exactly one of the plain {@code http} entries of
   *       {@code QITS_NODE_GOPROXY} — the node mirror the node's runner routed this lease to
   *       (qits-3308), each {@code http://<IPv4>:<port>/artifacts/registry|mirror/<path>}; a {@code
   *       QITS_NODE_GOPROXY} entry of any other shape is refused itself; a {@code GOSUMDB} other than empty or {@code sum.golang.org} (by
   *       name or with its official key), optionally followed by an {@code https} address on a
   *       host under {@code qits.$QITS_DOMAIN} (the mirror's pass-through, qits-3107); a {@code
   *       GOWORK} other than empty, {@code off} or a {@code go.work} in this checkout, which the
   *       file loop reads like any other;
   *   <li>{@code GONOSUMDB}, {@code GOPRIVATE} or {@code GONOPROXY} naming anything but the
   *       platform's own module prefix, {@code qits.$QITS_DOMAIN}: those modules are published to
   *       qits-artifacts and are in no public checksum database; every other module is.
   * </ul>
   *
   * <p>A go.mod or go.work on a path with a byte outside {@code [A-Za-z0-9._/@+-]} — a space, a
   * newline, a glob character, a non-ASCII byte — is refused before anything iterates (security
   * review): such a name could split or expand in the shell and hide the real file. The script
   * runs with {@code LC_ALL=C}; find hands each path to a shell as one argument ({@code -exec sh -c
   * … {} +}, which is NUL-safe where {@code read -d ''} is not POSIX), and that shell checks it with
   * a {@code case} on the safe bytes. The loop reads that one-path-per-line listing and checks each
   * path again; no list is word-split.
   *
   * <p>A tree with a Go module and no {@code go} command is refused, since nothing can read it. A
   * missing go.sum entry needs no check here: the go command refuses it under its default {@code
   * -mod=readonly}. {@code vendor}, {@code target}, {@code node_modules} and {@code .git} are
   * pruned. Clean, it prints one line when it read a Go module and nothing when there is none, so a
   * step of another language sees no line about Go and needs no {@code go}.
   *
   * <p>Package-private for {@code CiReleaseComposerTest}, which runs it under {@code sh}.
   */
  static String goModuleOriginCheck() {
    return """
        # qits-ci: every Go module here builds from what GOPROXY serves, hashes checked (epic qits-3101).
        set -eu
        : "${QITS_DOMAIN:?this step was told no QITS_DOMAIN, so no Go module origin can be checked}"
        internal="qits.$QITS_DOMAIN"
        # Bytes, not characters: every match below is by byte, whatever locale the step runs in.
        LC_ALL=C
        export LC_ALL
        # Every go.mod and go.work. find hands each path to a shell as one argument, so no byte in a name
        # can split or expand it; that shell checks the path against a safe set of bytes and prints
        # `file <path>` when it passes, and `unsafe <path, each other byte shown as ?>` when it does not.
        # So every line of the listing is one path, and a path with a space, a newline, a glob character
        # or a non-ASCII byte is refused before anything iterates over it.
        listing=$(find . \\( -name .git -o -name node_modules -o -name target -o -name vendor \\) -prune \\
          -o -type f \\( -name go.mod -o -name go.work \\) -exec sh -c '
            for f do
              case "$f" in
                *[!A-Za-z0-9._/@+-]*)
                  printf "unsafe %s\\n" "$(printf "%s" "$f" | tr -c "A-Za-z0-9._/@+-" "?")" ;;
                *) printf "file %s\\n" "$f" ;;
              esac
            done' sh {} + | sort)
        if [ -z "$listing" ]; then
          exit 0
        fi
        unsafe=$(printf '%s\\n' "$listing" | sed -n 's/^unsafe /  /p')
        if [ -n "$unsafe" ]; then
          echo "qits-ci: these Go files sit on paths with bytes outside A-Z a-z 0-9 . _ / @ + -," \\
            "which this check does not read; rename the directories:" >&2
          printf '%s\\n' "$unsafe" >&2
          exit 1
        fi
        if ! command -v go >/dev/null 2>&1; then
          echo "qits-ci: this tree has Go modules and this step has no go command to read them" >&2
          exit 1
        fi
        refused=0
        refuse() {
          message=$1
          shift
          for part in "$@"; do
            message="$message $part"
          done
          echo "qits-ci: $message" >&2
          refused=1
        }
        # THE ENVIRONMENT AS GO READS IT: the process env, the user's go env file and GOROOT/go.env.
        if ! values=$(go env GOFLAGS GOINSECURE GONOSUMDB GOPRIVATE GONOPROXY GOPROXY GOSUMDB GOWORK); then
          refuse "go env could not be read, so the Go environment cannot be checked"
          values=
        fi
        value() {
          printf '%s\\n' "$values" | sed -n "$1p"
        }
        goflags=$(value 1)
        # GOFLAGS as go splits it: fields. A flag spelled --x is -x; a value is after = or is the next field.
        goflag() {
          shown=$1${2:+=$2}
          case "$1" in
            -insecure)
              refuse "GOFLAGS carries $shown, which fetches modules without TLS" ;;
            -modfile)
              refuse "GOFLAGS carries $shown, which builds from a go.mod other than the committed one" ;;
            -mod)
              if [ "$2" = mod ]; then
                refuse "GOFLAGS carries -mod=mod, which rewrites go.mod and go.sum during the build;" \\
                  "no lockfile is rewritten on this platform"
              fi ;;
          esac
        }
        pending=
        set -f
        for field in $goflags; do
          if [ -n "$pending" ]; then
            case "$field" in
              -*) goflag "$pending" '' ;;
              *)
                goflag "$pending" "$field"
                pending=
                continue ;;
            esac
            pending=
          fi
          case "$field" in
            --*) field=-${field#--} ;;
            -*) ;;
            *)
              refuse "GOFLAGS carries '$field', which is no flag"
              continue ;;
          esac
          case "$field" in
            *=*) goflag "${field%%=*}" "${field#*=}" ;;
            *) pending=$field ;;
          esac
        done
        set +f
        if [ -n "$pending" ]; then
          goflag "$pending" ''
        fi
        goinsecure=$(value 2)
        if [ -n "$goinsecure" ]; then
          refuse "GOINSECURE is set ($goinsecure); every module is fetched over TLS and checked"
        fi
        for name in GONOSUMCHECK GONOVERIFY; do
          eval "setting=\\${$name:-}"
          if [ -n "$setting" ]; then
            refuse "$name is set ($setting); every module is fetched over TLS and checked"
          fi
        done
        lower() {
          printf '%s' "$1" | tr '[:upper:]' '[:lower:]'
        }
        lower_internal=$(lower "$internal")
        # GOSUMDB, an allowlist: Go's own database, by name or with its official key, optionally reached
        # through an https address under the platform (the mirror's pass-through, qits-3107).
        gosumdb=$(value 7)
        sumdb_name=${gosumdb%% *}
        sumdb_url=$(printf '%s' "${gosumdb#"$sumdb_name"}" | sed 's/^[[:space:]]*//')
        case "$sumdb_name" in
          '' | sum.golang.org | sum.golang.org+033de0ae+Ac4zctda0e5eza+HJyk9SxEdh+s3Ux18htTTAD8OuAn8) ;;
          *) refuse "GOSUMDB names '$gosumdb'; only sum.golang.org checks the modules here" ;;
        esac
        if [ -n "$sumdb_url" ]; then
          sumdb_host=
          case "$(lower "$sumdb_url")" in
            https://*)
              sumdb_host=$(lower "$sumdb_url")
              sumdb_host=${sumdb_host#https://}
              sumdb_host=${sumdb_host%%/*} ;;
          esac
          case "$sumdb_host" in
            *@* | '') sumdb_host= ;;
          esac
          case "${sumdb_host%%:*}" in
            "$lower_internal" | *".$lower_internal") ;;
            *) refuse "GOSUMDB reaches sum.golang.org through '$sumdb_url'; only an https address under" \\
              "$internal may stand in for it" ;;
          esac
        fi
        # GOPROXY, an allowlist: every entry https://, direct or off, whatever its case. One exception
        # (qits-3308): where the node's runner routes this lease through its node mirror, it also sets
        # QITS_NODE_GOPROXY, and an entry may then be exactly one of that variable's plain http
        # entries, each http://<IPv4>:<port>/artifacts/registry|mirror/<path>. Go sends no credential
        # over http, and go.sum and the checksum database still check every module.
        old_ifs=$IFS
        set -f
        IFS=',|'
        node_nl=$(printf '\\nx')
        node_nl=${node_nl%x}
        node_proxies=
        case "${QITS_NODE_GOPROXY:-}" in
          *"$node_nl"*) refuse "QITS_NODE_GOPROXY spans several lines, so it names no node mirror" ;;
          *)
            for entry in ${QITS_NODE_GOPROXY:-}; do
              case "$entry" in
                '' | off) ;;
                *)
                  if printf '%s\\n' "$entry" | grep -Eqx \\
                    'http://[0-9]{1,3}(\\.[0-9]{1,3}){3}:[0-9]{1,5}/artifacts/(registry|mirror)/[A-Za-z0-9._/-]+'; then
                    node_proxies="$node_proxies,$entry"
                  else
                    refuse "QITS_NODE_GOPROXY names $entry, which is no node mirror address"
                  fi ;;
              esac
            done ;;
        esac
        for proxy in $(value 6); do
          case "$(lower "$proxy")" in
            '' | direct | off | https://?*) continue ;;
          esac
          case "$node_proxies," in
            *",$proxy,"*) ;;
            *)
              if [ -n "$node_proxies" ]; then
                refuse "GOPROXY names $proxy; an entry is an https:// address, direct, off" \\
                  "or this lease's node mirror"
              else
                refuse "GOPROXY names $proxy; an entry is an https:// address, direct or off"
              fi ;;
          esac
        done
        set +f
        for line in 3:GONOSUMDB 4:GOPRIVATE 5:GONOPROXY; do
          IFS=$old_ifs
          patterns=$(value "${line%%:*}")
          IFS=,
          for pattern in $patterns; do
            case "$pattern" in
              '' | "$internal" | "$internal/"*) ;;
              *)
                refuse "${line#*:} names $pattern; only the platform's own modules ($internal)" \\
                  "skip the checksum database" ;;
            esac
          done
        done
        IFS=$old_ifs
        # THE DIRECTORIES A REPLACE OR USE NAMES, as go itself parses the file: a replacement with no
        # version is a directory. One row each, `<directive><TAB><path>`, the JSON string decoded; a path
        # still holding a backslash is one this reader cannot decode, and is refused.
        root=$(pwd -P)
        tab=$(printf '\\t')
        nl='
        '
        # GOWORK, as go resolves it from here (it looks upward too): none, off, or a go.work in this
        # checkout, which the loop below reads like any other.
        gowork=$(value 8)
        case "$gowork" in
          '' | off) ;;
          *)
            gowork_dir=$(cd "${gowork%/*}" 2>/dev/null && pwd -P) || gowork_dir=
            case "$gowork_dir" in
              "$root" | "$root"/*)
                gowork_file=.${gowork_dir#"$root"}/${gowork##*/}
                case "$nl$listing$nl" in
                  *"${nl}file $gowork_file$nl"*)
                    case "$gowork_file" in
                      */go.work) ;;
                      *) refuse "GOWORK names $gowork, which is no go.work file" ;;
                    esac ;;
                  *) refuse "GOWORK names $gowork, which is no go.work file this check reads" ;;
                esac ;;
              *) refuse "GOWORK names $gowork, outside this checkout" ;;
            esac ;;
        esac
        modules=0
        while IFS= read -r entry; do
          file=${entry#file }
          # The listing's own check, again where the path is used: nothing outside the safe bytes.
          case "$file" in
            '' | *[!A-Za-z0-9._/@+-]*)
              refuse "a Go file path this check cannot read safely"
              continue ;;
          esac
          modules=$((modules + 1))
          dir=${file%/*}
          case "$file" in
            */go.work) verb=work ;;
            *) verb=mod ;;
          esac
          # GOFLAGS pinned to a harmless value: the environment's own was checked above, and a flag this
          # go does not know would stop it reading the file.
          if ! json=$(cd "$dir" && GOFLAGS=-mod=readonly go "$verb" edit -json "${file##*/}" 2>&1 </dev/null); then
            refuse "$file: go cannot read it: $json"
            continue
          fi
          rows=$(printf '%s\\n' "$json" | awk '
            function decoded(line) {
              sub(/^[^:]*: "/, "", line)
              sub(/",?[[:space:]]*$/, "", line)
              gsub(/\\\\u003c/, "<", line)
              gsub(/\\\\u003e/, ">", line)
              gsub(/\\\\u0026/, "\\\\&", line)
              gsub(/\\\\"/, "\\"", line)
              return line
            }
            /"New": \\{/ { inside = 1; path = ""; version = ""; next }
            inside && /"Path": / { path = decoded($0) }
            inside && /"Version": / { version = decoded($0) }
            inside && /^[[:space:]]*\\}/ {
              inside = 0
              if (version == "") print "replace\\t" path
              next
            }
            /"DiskPath": / { print "use\\t" decoded($0) }')
          [ -n "$rows" ] || continue
          while IFS="$tab" read -r kind target; do
            case "$target" in
              *\\\\*)
                refuse "$file: $kind $target is a path this check cannot read"
                continue ;;
              /*)
                refuse "$file: $kind $target is an absolute path, which builds whatever sits there" \\
                  "on the machine"
                continue ;;
            esac
            resolved=$(cd "$dir" && cd "$target" 2>/dev/null && pwd -P) || resolved=
            case "$resolved" in
              "$root" | "$root"/*) ;;
              '') refuse "$file: $kind $target names no directory in this checkout" ;;
              *) refuse "$file: $kind $target leaves the checkout ($resolved)" ;;
            esac
          done <<QITS_GO_ROWS
        $rows
        QITS_GO_ROWS
        done <<QITS_GO_FILES
        $listing
        QITS_GO_FILES
        if [ "$refused" -ne 0 ]; then
          echo "qits-ci: a Go build here builds only from this checkout and from GOPROXY, every" \\
            "module checked against go.sum and the checksum database" >&2
          exit 1
        fi
        echo "qits-ci: Go module origins checked ($modules files)" >&2
        """;
  }

  /** A sentence for one shell line: every control character, a newline included, becomes a space. */
  private static String oneLine(String value) {
    return value.replaceAll("\\p{Cntrl}", " ");
  }

  private static String slotScript(String script, String sourcePath) {
    if (script.contains(HEREDOC_DELIMITER)) {
      throw new CiConfigException(
          sourcePath
              + ": a step's script contains '"
              + HEREDOC_DELIMITER
              + "', which is the delimiter the composer wraps it in — rename the token in the"
              + " script. A composed step must never be able to end its own wrapper.");
    }
    return script.endsWith("\n") ? script : script + "\n";
  }

  // --- emitting YAML -----------------------------------------------------------------------------

  /**
   * A YAML single-quoted scalar. Only {@code '} needs escaping inside one, and single-quoted means
   * no escape processing at all — so every value this composer emits reads back as the string it
   * was, which is what the round-trip through {@code CiEventTriggerParser} asserts.
   */
  private static String scalar(String value) {
    return "'" + value.replace("'", "''") + "'";
  }

  /** A shell single-quoted word. The charset guard has already refused every {@code '}. */
  private static String quote(String value) {
    return "'" + value + "'";
  }

  /**
   * A shell single-quoted string for a value that has NOT been through {@link
   * CiReleaseSlotParser#SCRIPT_SAFE} — a step's {@code image:}, which is free text.
   *
   * <p>It appears in one place, the diagnostic that names the image when neither fetcher exists, and
   * a message is still a place a {@code "} or a {@code $} would change what the shell does. The
   * close-reopen dance is the only way out of single quotes, so a quote in an image name ends up
   * literal rather than structural.
   */
  private static String shellQuote(String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }

  /**
   * A literal block scalar's body. Every non-empty line is indented; an empty line stays empty,
   * because an indented blank line would add trailing whitespace the round-trip would then have to
   * be lenient about.
   *
   * <p>No indentation indicator is written, and none is needed: the first line of every composed
   * script is {@code set -eu}, so a block can never open on a more-indented line.
   */
  private static void block(StringBuilder out, String text, String indent) {
    String body = text.endsWith("\n") ? text.substring(0, text.length() - 1) : text;
    for (String line : body.split("\n", -1)) {
      if (line.isEmpty()) {
        out.append('\n');
      } else {
        out.append(indent).append(line).append('\n');
      }
    }
  }
}
