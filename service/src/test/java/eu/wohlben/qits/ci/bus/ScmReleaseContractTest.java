package eu.wohlben.qits.ci.bus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.ci.control.ReleaseJoin;
import eu.wohlben.qits.eventstream.QitsEvent;
import eu.wohlben.qits.eventstream.control.CanonicalJson;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * <b>The four strings the release join is written against, checked against the wire form they have
 * to match.</b>
 *
 * <p>{@code ReleaseJoin} recognises a release by NAME and reads its key out of three payload FIELDS,
 * and all four are literals: {@code ci} depends on no other context's jar, deliberately, and
 * {@code ScmReleaseListener} walks the payload with {@code readTree} rather than binding it. That is
 * the right split and it leaves exactly one thing to go wrong: the publisher renames the event or a
 * field, this service compiles, and the join silently stops closing — every release would then
 * publish without announcing, which reads exactly like a train that quietly did not roll.
 *
 * <h2>The publisher moved and this file did not have to</h2>
 *
 * <p>{@code SCMRelease} is published by <b>qits-projects</b> now, not by qits-workspaces: the release
 * flow's rearchitecture puts the release request — its sources, its backing branch, its tag — in
 * qits-projects, and the announcement belongs to whoever creates the tag. The event's shape did not
 * move with it. Same signature, same components, same payload fields, so the transcription below was
 * unchanged and every consuming line in this service was unchanged with it. What has grown since is
 * additive and is listed below.
 *
 * <h2>The fields that HAVE been added since, and why this file is where you find out</h2>
 *
 * <p><b>{@code commitSha}</b> — what the tag points at. It is the standing instruction below being
 * carried out for the first time: qits-projects grew the component, so this transcription grew it
 * in the same campaign, and this repository's own {@code .config/qits/ci-event-release.yml} spends
 * it on a {@code checkout:} so a release run is anchored at the released tag instead of at {@code
 * main}. Strictly additive — the five original fields keep their names, their types and their order,
 * and the new one is omitted from the payload when it is absent — so nothing that reads the old
 * shape had to change, and the pipeline that reads the new one has a fallback for the old.
 *
 * <p><b>{@code priority}</b> — the release request's effective priority, folded in qits-projects out
 * of the priorities declared on its participating branches. The same instruction carried out a second
 * time, appended last after {@code occurredAt} and nullable for the same reason, and it is the field
 * this service is most nearly indifferent to: {@code ScmReleaseListener} reads it, {@code
 * ReleaseJoin} records it on the fact row and hands it to {@code SoftwareRelease}, and <b>nothing in
 * between compares it to anything</b> — no enum, no queue ordering, no gate. So a rename over there
 * costs this transcription and the value on the outgoing event, and costs the join and the build
 * nothing at all. It is transcribed anyway, because a field carried verbatim is still a field two
 * repositories have to spell the same way.
 *
 * <p><b>{@code releaseRequestId}</b> — the release request this release came out of. The same
 * standing instruction a third time, and the component that makes a release run part of a release
 * rather than merely about a tag: qits-ci decides a run's PHASE from the trigger event's name and
 * reads this field to know there is a request to be a phase of. Nullable and additive like the two
 * before it, and its absence is the live state of the rollout rather than an edge case — see {@link
 * #aReleaseFromBeforeTheReleaseRequestIdCarriesNoSuchKeyAndIsOtherwiseIdentical}.
 *
 * <p><b>{@code deployHold}</b> — whether the release request that cut this release asked
 * qits-deployments to hold the deploy (qits-2268). The fourth field added the same way: nullable
 * and additive, read like {@code priority} and judged like it — {@code ScmReleaseListener} reads
 * it, {@code ReleaseJoin} records it on the fact row and hands it to {@code SoftwareRelease}
 * verbatim, and nothing in between compares it to anything. Unlike the strings before it the
 * column it lands on is {@code not null default false} rather than nullable, because a release
 * before the field existed really did not hold anything — there is no "unknown" to preserve —
 * but the WIRE field is still read as an optional boolean defaulting to false on absence, since
 * that is the shape qits-projects publishes.
 *
 * <p><b>That nothing had to change is the finding, and it is a property of how this consumer is
 * written rather than luck.</b> Nothing here keys on the producer: the durable seam subscribes by
 * SIGNATURE, {@code EventFrame} carries no publisher and no source service, {@code ReleaseJoin}'s key
 * is {@code (repository, version)}, and the causation chain is the frame's own id rather than an
 * expectation about which service minted it. A consumer that had recorded "qits-workspaces said so"
 * anywhere — a producer filter, a source-service check, an expected parent — would have gone silently
 * dead on the cutover, in the direction that publishes without announcing.
 *
 * <p><b>What DID change is one value, and this file pins it too</b> — see {@link
 * #aReleaseCutFromABackingBranchIsTheSameContract}. {@code branch} used to be a source branch that
 * still existed; it is now {@code release/<requestId>}, the request's backing branch, and that branch
 * is <em>deleted</em> at tag creation. No field this service reads is affected, which is the whole
 * assertion.
 *
 * <h2>Why this is not {@link ScmPublishTagContractTest}'s mechanism</h2>
 *
 * <p>That test used to resolve its two strings against the real {@code SCMPublishTag}, from the
 * git host's vocabulary jar; since qits-3177 it holds them to a transcription as well
 * ({@code GitHostWire}). A resolution was not available here either, and the reason is not a
 * preference: <b>neither publisher of this event ships a vocabulary jar.</b>
 * Measured on 2026-08-12 against the platform Maven registry — it serves {@code qits-githost-events}
 * and {@code qits-eventstream} and answers {@code nothing is deployed} for
 * {@code eu/wohlben/qits/qits-workspaces-events}. qits-projects, which publishes it now, is the same
 * answer by its own ruling: its one published event lives in its {@code service/…/bus/} package and a
 * consumer decodes it into a local record, which is this platform's standing pattern. A dependency on
 * either would compile here from a developer's {@code ~/.m2} and fail to resolve in the release
 * pipeline's own step container, which is a red release rather than a guard.
 *
 * <h2>So the TRANSCRIPTION below is the contract, and this file is where it is kept</h2>
 *
 * <p>{@link SCMRelease} is a hand-kept copy of the component list of
 * {@code services/qits-workspaces/workspaces-events/src/main/java/eu/wohlben/qits/workspaces/events/SCMRelease.java},
 * the record {@code services/qits-workspaces/service/…/bus/SCMReleaseAnnouncer.java} publishes. It
 * is <b>not</b> a fixture of expected JSON: the bytes are produced here by {@link CanonicalJson},
 * the same serializer the real publisher runs the real record through, so every rule about the wire
 * form — alphabetical keys, and the {@code QitsEvent} accessors the mix-in hides — stays the
 * library's rather than something this file guessed. What a person has to keep in step is one list
 * of component names, and that is the smallest honest surface for a contract two repositories share
 * and no jar carries.
 *
 * <p><b>Read that as the standing instruction it is:</b> a change to that record in qits-workspaces
 * is a change to this transcription, in the same campaign. A rename that lands there and not here
 * leaves this suite green and the join dead — which is the one failure this file cannot prevent and
 * is why it says so out loud.
 *
 * <p>The canonical bytes this produces are also what {@link DurableBusConsumptionTest} drives
 * through the real listener, so the strings are proved to work end to end rather than merely to be
 * present.
 */
public class ScmReleaseContractTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /**
   * A transcription of the published {@code SCMRelease} — its component list, its order and its
   * types, under the name it rides the bus under. See the class javadoc: this record IS the contract
   * this repository holds, and the file it copies is named below.
   *
   * <p>The source is {@code components/qits-projects/qits-projects-service/service/src/main/java/
   * eu/wohlben/qits/projects/bus/SCMRelease.java} as of the release-flow rearchitecture; it was
   * qits-workspaces' {@code workspaces-events/…/SCMRelease.java} before, and the two are
   * component-for-component identical, which is why the move cost this transcription nothing.
   *
   * <p><b>The NAME is transcribed too</b>, which is what makes the signature assertion below say
   * anything: {@code signature()} is the simple class name, so this record has to be spelled exactly
   * as the publisher spells it. Only the shape matters otherwise, so the convenience constructor the
   * publisher uses is not copied; the canonical form is a function of the components and nothing
   * else.
   */
  record SCMRelease(
      UUID eventId,
      String projectId,
      String repository,
      String repositoryName,
      String branch,
      String version,
      String commitSha,
      String releaseRequestId,
      String releaseRequestQualifiedId,
      Instant occurredAt,
      String priority,
      Boolean deployHold)
      implements QitsEvent {}

  /**
   * One release, as qits-projects publishes it: the branch is the release request's backing branch,
   * which is the only value the publisher move changed and the one this repository has to be
   * indifferent to.
   */
  static SCMRelease release(String repository, String repositoryName, String version) {
    return release(repository, repositoryName, version, BACKING_BRANCH);
  }

  /** The same, with the branch stated — for the two cases that are about the branch. */
  static SCMRelease release(
      String repository, String repositoryName, String version, String branch) {
    return release(repository, repositoryName, version, branch, RELEASED_SHA);
  }

  /** The same, with the commit stated — for the cases that are about the tag's own commit. */
  static SCMRelease release(
      String repository, String repositoryName, String version, String branch, String commitSha) {
    return release(repository, repositoryName, version, branch, commitSha, null);
  }

  /**
   * The same, with the priority stated — for the cases that are about it.
   *
   * <p>Null is the default here rather than a value, and that is deliberate: every case above was
   * written before the field existed and must keep producing the bytes it produced then, which is
   * what makes the addition additive in this file as well as on the wire.
   */
  static SCMRelease release(
      String repository,
      String repositoryName,
      String version,
      String branch,
      String commitSha,
      String priority) {
    return release(repository, repositoryName, version, branch, commitSha, priority, null);
  }

  /**
   * The same, with the release request stated — for the cases that are about the tenth component.
   *
   * <p>Null is the default above rather than a value, the rule {@code priority} set one component
   * earlier and for its reason exactly: every case written before this field existed must keep
   * producing the bytes it produced then, which is what makes the addition additive in this file as
   * well as on the wire.
   */
  static SCMRelease release(
      String repository,
      String repositoryName,
      String version,
      String branch,
      String commitSha,
      String priority,
      String releaseRequestId) {
    return release(
        repository, repositoryName, version, branch, commitSha, priority, releaseRequestId, null);
  }

  static SCMRelease release(
      String repository,
      String repositoryName,
      String version,
      String branch,
      String commitSha,
      String priority,
      String releaseRequestId,
      String releaseRequestQualifiedId) {
    return release(
        repository,
        repositoryName,
        version,
        branch,
        commitSha,
        priority,
        releaseRequestId,
        releaseRequestQualifiedId,
        null);
  }

  /**
   * The same, with {@code deployHold} stated — for qits-2268's cases.
   *
   * <p>Null is the default above rather than a value, the rule {@code priority} set two components
   * earlier and for its reason exactly: every case written before this field existed must keep
   * producing the bytes it produced then, which is what makes the addition additive in this file as
   * well as on the wire.
   */
  static SCMRelease release(
      String repository,
      String repositoryName,
      String version,
      String branch,
      String commitSha,
      String priority,
      String releaseRequestId,
      String releaseRequestQualifiedId,
      Boolean deployHold) {
    return new SCMRelease(
        UUID.randomUUID(),
        "p-1",
        repository,
        repositoryName,
        branch,
        version,
        commitSha,
        releaseRequestId,
        releaseRequestQualifiedId,
        Instant.parse("2026-08-12T15:34:38Z"),
        priority,
        deployHold);
  }

  /** The release request a release came out of, as qits-projects spells one. */
  static final String RELEASE_REQUEST_ID = "9f2c1a7e-4b31-4c8e-9a11-6d0f5c2e8b44";

  /**
   * What the tag points at: the version-bump commit qits-projects made on the backing branch, which
   * is the coordinate the release pipeline's {@code checkout:} anchors on.
   */
  static final String RELEASE_REQUEST_QUALIFIED_ID = "qits-ci-service-rr-7";

  static final String RELEASED_SHA = "71663ccdceb65ce46f4cf44c8cb3a016de5ff6af";

  /**
   * A release request's backing branch: {@code release/<requestId>}. Written by the git host's merge
   * primitive, never pushed by anybody, and <b>deleted at tag creation</b> — so by the time a frame
   * carrying it reaches this service the ref does not exist.
   */
  static final String BACKING_BRANCH = "release/9f2c1a7e-4b31-4c8e-9a11-6d0f5c2e8b44";

  /** The canonical payload of one release — the bytes a frame carries. */
  static String canonicalPayload(String repository, String repositoryName, String version) {
    return CanonicalJson.payload(release(repository, repositoryName, version));
  }

  /**
   * The same, for a release that states a priority — the bytes {@code DurableBusConsumptionTest}
   * drives through the real listener to prove the string below is read rather than merely written.
   */
  static String canonicalPayload(
      String repository, String repositoryName, String version, String priority) {
    return CanonicalJson.payload(
        release(repository, repositoryName, version, BACKING_BRANCH, RELEASED_SHA, priority));
  }

  /**
   * The same, naming the release request when {@code withRequest} — the bytes {@code
   * DurableBusConsumptionTest} drives through the real listener to prove the request and the commit
   * reach the fact row.
   */
  static String canonicalPayload(
      String repository,
      String repositoryName,
      String version,
      String priority,
      boolean withRequest) {
    return canonicalPayload(repository, repositoryName, version, priority, withRequest, null);
  }

  /**
   * The same, naming {@code deployHold} too — the bytes {@code DurableBusConsumptionTest} drives
   * through the real listener to prove the hold reaches the fact row.
   */
  static String canonicalPayload(
      String repository,
      String repositoryName,
      String version,
      String priority,
      boolean withRequest,
      Boolean deployHold) {
    return CanonicalJson.payload(
        release(
            repository,
            repositoryName,
            version,
            BACKING_BRANCH,
            RELEASED_SHA,
            priority,
            withRequest ? RELEASE_REQUEST_ID : null,
            withRequest ? RELEASE_REQUEST_QUALIFIED_ID : null,
            deployHold));
  }

  @Test
  public void theEventNameTheJoinMatchesIsTheOneThisEventRidesUnder() {
    // The signature is the simple class name — what ScmReleaseListener subscribes by, and what the
    // trigger engine compares a release recipe's `event:` against.
    assertEquals(SCMRelease.class.getSimpleName(), ReleaseJoin.RELEASE_EVENT_NAME);
  }

  @Test
  public void theThreeFieldsTheJoinReadsAreInTheCanonicalPayload() throws Exception {
    JsonNode payload =
        MAPPER.readTree(canonicalPayload("qits-ci", "qits-ci", "2026.812.153438"));

    assertTrue(
        payload.has(ScmReleaseListener.REPOSITORY_FIELD),
        "the canonical payload carries no " + ScmReleaseListener.REPOSITORY_FIELD);
    assertEquals("qits-ci", payload.get(ScmReleaseListener.REPOSITORY_FIELD).asText());

    assertTrue(
        payload.has(ScmReleaseListener.VERSION_FIELD),
        "the canonical payload carries no " + ScmReleaseListener.VERSION_FIELD);
    assertEquals("2026.812.153438", payload.get(ScmReleaseListener.VERSION_FIELD).asText());

    // The optional one: the join matches either spelling of the repository, so a rename of this
    // field costs the tolerance rather than the join. Still checked, because losing it silently is
    // how a tolerance becomes a comment about something that no longer exists.
    assertTrue(
        payload.has(ScmReleaseListener.REPOSITORY_NAME_FIELD),
        "the canonical payload carries no " + ScmReleaseListener.REPOSITORY_NAME_FIELD);
  }

  /**
   * The publisher move's one behavioural change, pinned: {@code branch} is now a ref that no longer
   * exists, and every field the join reads is byte-identical either way.
   *
   * <p>qits-projects folds a release request's sources onto {@code release/<id>}, tags it, and
   * <b>deletes the source and backing branches in the same operation</b>. So the branch on this event
   * is dead on arrival, and a consumer that had used it — to clone, to look a ref up, to validate an
   * identifier — would fail on every release of the new flow. This service uses it nowhere: the join
   * key is {@code (repository, version)}, and the release pipeline's run builds the tracked branch
   * and checks the TAG out inside its own step. The assertion is the payload with the two branches
   * differing in exactly one field.
   */
  @Test
  public void aReleaseCutFromABackingBranchIsTheSameContract() throws Exception {
    JsonNode fromBacking =
        MAPPER.readTree(CanonicalJson.payload(release("qits-ci", "qits-ci", "2026.812.153438")));
    JsonNode fromMain =
        MAPPER.readTree(
            CanonicalJson.payload(release("qits-ci", "qits-ci", "2026.812.153438", "main")));

    assertEquals(BACKING_BRANCH, fromBacking.get("branch").asText(), "the branch nobody pushed");
    for (String field :
        List.of(
            ScmReleaseListener.REPOSITORY_FIELD,
            ScmReleaseListener.REPOSITORY_NAME_FIELD,
            ScmReleaseListener.VERSION_FIELD)) {
      assertEquals(
          fromMain.get(field),
          fromBacking.get(field),
          field + " differs with the branch, so this service is not indifferent to it after all");
    }
  }

  /**
   * <b>The sixth field, and the one this repository's release pipeline is now anchored on.</b>
   *
   * <p>{@code commitSha} is what the tag points at — the version-bump commit qits-projects made on
   * the backing branch. Until it existed, an {@code SCMRelease} was the one release statement on the
   * platform that could not be checked out: {@code branch} names a ref the tagging operation
   * deletes, and {@code version} names a tag and not a commit. So {@code ci-event-release.yml} had
   * to declare no {@code checkout:}, be recorded at {@code main}, and go fetch {@code
   * refs/tags/$version} inside its own step — every release run displaying as {@code main@<head>},
   * a run recorded against a commit it did not build.
   *
   * <p>With this field the recipe declares {@code checkout: { branch: version, sha: commitSha }} and
   * the trigger engine resolves both out of the payload. The two names below are therefore <b>dot
   * paths in a committed file</b>, exactly as {@code ReleaseJoin}'s three field names are: a rename
   * over there is a release pipeline that stops anchoring, so it is asserted here beside them.
   */
  @Test
  public void theTagAnchorsTheReleaseRecipeResolvesAreInTheCanonicalPayload() throws Exception {
    JsonNode payload =
        MAPPER.readTree(canonicalPayload("qits-ci", "qits-ci", "2026.812.153438"));

    assertTrue(payload.has("version"), "the recipe's checkout.branch path resolves nothing");
    assertEquals("2026.812.153438", payload.get("version").asText(), "the tag's own name");
    assertTrue(payload.has("commitSha"), "the recipe's checkout.sha path resolves nothing");
    assertEquals(RELEASED_SHA, payload.get("commitSha").asText(), "what the tag points at");
  }

  /**
   * <b>The compatibility arm, at the wire.</b> The field is additive, so a release published before
   * it existed — a replay out of the durable log, an older publisher, a rolled-back one — carries no
   * {@code commitSha} KEY at all rather than a null: {@code CanonicalJson} serializes with {@code
   * NON_NULL} inclusion. That absence is precisely what {@code ci-event-release.yml}'s {@code
   * checkout.optional: true} is written against, and the engine's fallback is pinned in {@code
   * CiEventCheckoutTest}; this is the same claim at the other end, that such a payload is otherwise
   * byte-identical to today's and every field the join reads is untouched.
   */
  @Test
  public void aReleaseFromBeforeTheCommitShaCarriesNoSuchKeyAndIsOtherwiseIdentical()
      throws Exception {
    JsonNode withSha =
        MAPPER.readTree(canonicalPayload("qits-ci", "qits-ci", "2026.812.153438"));
    JsonNode without =
        MAPPER.readTree(
            CanonicalJson.payload(
                release("qits-ci", "qits-ci", "2026.812.153438", BACKING_BRANCH, null)));

    assertFalse(
        without.has("commitSha"),
        "NON_NULL: an absent commit is an absent key, which is what the optional checkout resolves"
            + " to nothing against — a null would resolve and then fail validation");
    for (String field :
        List.of(
            ScmReleaseListener.REPOSITORY_FIELD,
            ScmReleaseListener.REPOSITORY_NAME_FIELD,
            ScmReleaseListener.VERSION_FIELD,
            "branch")) {
      assertEquals(
          withSha.get(field),
          without.get(field),
          field + " moved with commitSha, so the addition was not additive after all");
    }
  }

  /**
   * <b>The ninth component, and the one this service carries without ever reading.</b>
   *
   * <p>{@code priority} is the release request's effective priority — the maximum over the
   * priorities declared on its participating branches, folded in qits-projects. qits-ci transcribes
   * it: {@code ScmReleaseListener} reads this field, {@code ReleaseJoin} records it on the fact row,
   * and it leaves again on {@code SoftwareRelease} for a consumer that displays it. Nothing between
   * those three points compares it, parses it or orders anything by it — the run queue is FIFO and
   * stays FIFO — which is why the assertion here is about the STRING and not about a value: the field
   * name is the whole of what the two repositories have to agree on.
   */
  @Test
  public void thePriorityTheJoinCarriesThroughIsInTheCanonicalPayload() throws Exception {
    JsonNode payload =
        MAPPER.readTree(canonicalPayload("qits-ci", "qits-ci", "2026.812.153438", "BLOCKING"));

    assertTrue(
        payload.has(ScmReleaseListener.PRIORITY_FIELD),
        "the canonical payload carries no " + ScmReleaseListener.PRIORITY_FIELD);
    assertEquals("BLOCKING", payload.get(ScmReleaseListener.PRIORITY_FIELD).asText());
  }

  /**
   * <b>The compatibility arm for it, which is the ordinary case rather than the exception.</b>
   *
   * <p>The field is additive, so a release published before it existed — a replay out of the durable
   * log, an older publisher, a rolled-back one — carries no {@code priority} KEY at all rather than a
   * null, {@code CanonicalJson}'s {@code NON_NULL} inclusion again. That absence has to be an
   * ordinary payload here, not a poor one: the join's key is {@code (repository, version)} and the
   * priority is no part of it, so a release naming none is recorded and announced exactly as it
   * always was. The rest of the assertion is that every field this service DOES read is byte-identical
   * either way — the same claim {@link #aReleaseFromBeforeTheCommitShaCarriesNoSuchKeyAndIsOtherwiseIdentical}
   * makes about the field before it.
   */
  @Test
  public void aReleaseStatingNoPriorityCarriesNoSuchKeyAndIsOtherwiseIdentical() throws Exception {
    JsonNode prioritised =
        MAPPER.readTree(canonicalPayload("qits-ci", "qits-ci", "2026.812.153438", "LOWEST"));
    JsonNode without = MAPPER.readTree(canonicalPayload("qits-ci", "qits-ci", "2026.812.153438"));

    assertFalse(
        without.has(ScmReleaseListener.PRIORITY_FIELD),
        "NON_NULL: a release that stated no priority states it by the key not being there, which is"
            + " what makes 'none' unmistakable rather than a value somebody could act on");
    for (String field :
        List.of(
            ScmReleaseListener.REPOSITORY_FIELD,
            ScmReleaseListener.REPOSITORY_NAME_FIELD,
            ScmReleaseListener.VERSION_FIELD,
            "branch",
            "commitSha")) {
      assertEquals(
          prioritised.get(field),
          without.get(field),
          field + " moved with priority, so the addition was not additive after all");
    }
  }

  /**
   * The two the payload must NOT carry, which is why the listener reads them off the frame instead.
   *
   * <p>{@code eventId} and {@code occurredAt} are {@code QitsEvent}'s own accessors and the
   * canonical mix-in hides every one of them by signature — identity and time travel in the
   * envelope. A payload that started carrying them would not break the join, but it would mean the
   * library's wire contract had changed under this service, and the listener's use of {@code
   * frame.id()} and {@code frame.occurredAt()} would be reading the wrong one of two.
   */
  /**
   * <b>The tenth component, and the one that makes a release run know which half of a release it
   * is.</b>
   *
   * <p>{@code releaseRequestId} is the request this release came out of, and qits-projects grew it
   * for one reader: qits-ci decides a run's PHASE by the trigger event's NAME and reads this field
   * off the payload to decide there is a release to be a phase of at all. A {@code
   * ReleaseRequestChanged} carrying one is P1, the QA half; an {@code SCMRelease} carrying one is
   * P2, the publish half, and the id also lands on {@code ci_run.release_request_id}, which until
   * now only the QA half wrote. So this string is what lets a rerun be addressed by {@code (repoId,
   * releaseRequestId, phase)} — the only identity the release request holds, since it knows no run
   * id and a QA run's sha is a fold that the next re-fold replaces.
   *
   * <p><b>It is the SAME field name the QA event already uses</b> ({@code
   * CiRunService.RELEASE_REQUEST_ID_FIELD}), read by the same seam under the same length and blank
   * rules — one reader for two events rather than a second one that would drift. Which is why the
   * assertion here is about the STRING: the name is the whole of what the two repositories have to
   * agree on, and a rename over there costs qits-ci both the column and the phase.
   */
  @Test
  public void theReleaseRequestThePhaseIsDecidedFromIsInTheCanonicalPayload() throws Exception {
    JsonNode payload =
        MAPPER.readTree(
            CanonicalJson.payload(
                release(
                    "qits-ci",
                    "qits-ci",
                    "2026.812.153438",
                    BACKING_BRANCH,
                    RELEASED_SHA,
                    null,
                    RELEASE_REQUEST_ID)));

    assertTrue(
        payload.has("releaseRequestId"),
        "the canonical payload carries no releaseRequestId, so an SCMRelease-triggered run can name"
            + " no release request and can be no phase of one");
    assertEquals(RELEASE_REQUEST_ID, payload.get("releaseRequestId").asText());
  }

  /**
   * <b>The compatibility arm for it, and this one is the LIVE case rather than the exception.</b>
   *
   * <p>The field is additive, so every {@code SCMRelease} published before qits-projects shipped it
   * — which on the day the phase column lands is every release on the platform, plus every replay
   * out of the durable log — carries no {@code releaseRequestId} KEY at all rather than a null,
   * {@code CanonicalJson}'s {@code NON_NULL} inclusion for the third time in this file. qits-ci
   * reads that absence as <b>no phase</b>: the run is recorded exactly as it was recorded before the
   * column existed, with no error and no warning, because a WARN here would be a line per release of
   * every repository forever about the ordinary case.
   *
   * <p>The rest of the assertion is that every field this service does read is byte-identical either
   * way — the claim {@link #aReleaseStatingNoPriorityCarriesNoSuchKeyAndIsOtherwiseIdentical} makes
   * about the component before it.
   */
  @Test
  public void aReleaseFromBeforeTheReleaseRequestIdCarriesNoSuchKeyAndIsOtherwiseIdentical()
      throws Exception {
    JsonNode withRequest =
        MAPPER.readTree(
            CanonicalJson.payload(
                release(
                    "qits-ci",
                    "qits-ci",
                    "2026.812.153438",
                    BACKING_BRANCH,
                    RELEASED_SHA,
                    "HIGHER",
                    RELEASE_REQUEST_ID)));
    JsonNode without =
        MAPPER.readTree(canonicalPayload("qits-ci", "qits-ci", "2026.812.153438", "HIGHER"));

    assertFalse(
        without.has("releaseRequestId"),
        "NON_NULL: a release that named no request states it by the key not being there, which is"
            + " what qits-ci reads as 'this run is no phase of a release'");
    for (String field :
        List.of(
            ScmReleaseListener.REPOSITORY_FIELD,
            ScmReleaseListener.REPOSITORY_NAME_FIELD,
            ScmReleaseListener.VERSION_FIELD,
            ScmReleaseListener.PRIORITY_FIELD,
            "branch",
            "commitSha")) {
      assertEquals(
          withRequest.get(field),
          without.get(field),
          field + " moved with releaseRequestId, so the addition was not additive after all");
    }
  }

  /**
   * <b>The two the fact row now keeps for the report baseline, by the listener's own constants.</b>
   *
   * <p>{@code ScmReleaseListener} reads {@code releaseRequestId} and {@code commitSha} and the join
   * records both on {@code ci_scm_release}, where {@code CiReportBaselines} finds a version's gating
   * QA run without going through a release run — which a repository with no deployment never has.
   * The assertion resolves the listener's strings, not literals, against the transcription's bytes.
   */
  @Test
  public void theRequestAndCommitTheFactRowKeepsAreInTheCanonicalPayload() throws Exception {
    JsonNode payload =
        MAPPER.readTree(canonicalPayload("qits-ci", "qits-ci", "2026.812.153438", null, true));

    assertTrue(
        payload.has(ScmReleaseListener.RELEASE_REQUEST_ID_FIELD),
        "the canonical payload carries no " + ScmReleaseListener.RELEASE_REQUEST_ID_FIELD);
    assertEquals(
        RELEASE_REQUEST_ID, payload.get(ScmReleaseListener.RELEASE_REQUEST_ID_FIELD).asText());
    assertTrue(
        payload.has(ScmReleaseListener.COMMIT_SHA_FIELD),
        "the canonical payload carries no " + ScmReleaseListener.COMMIT_SHA_FIELD);
    assertEquals(RELEASED_SHA, payload.get(ScmReleaseListener.COMMIT_SHA_FIELD).asText());
  }

  @Test
  public void theRequestsLogicalIdIsInTheCanonicalPayloadUnderTheNameTheListenerReads()
      throws Exception {
    JsonNode payload =
        MAPPER.readTree(canonicalPayload("qits-ci", "qits-ci", "2026.812.153438", null, true));

    assertEquals(
        RELEASE_REQUEST_QUALIFIED_ID,
        payload.path(ScmReleaseListener.RELEASE_REQUEST_QUALIFIED_ID_FIELD).asText(null));
    assertFalse(
        MAPPER.readTree(canonicalPayload("qits-ci", "qits-ci", "2026.812.153438"))
            .has(ScmReleaseListener.RELEASE_REQUEST_QUALIFIED_ID_FIELD),
        "NON_NULL: an older release carries no such key");
  }

  /**
   * <b>The twelfth component (qits-2268), and the one a release request flags to hold the
   * deploy.</b>
   *
   * <p>{@code deployHold} is read by {@code ScmReleaseListener} like every other optional field on
   * this payload: {@code ReleaseJoin} records it on the fact row, and it leaves again on {@code
   * SoftwareRelease} for qits-deployments to act on. Nothing in qits-ci between those two points
   * compares it to anything, which is why the assertion here is about the STRING and not about a
   * decision: the field name is the whole of what the two repositories have to agree on.
   */
  @Test
  public void theDeployHoldTheJoinRecordsIsInTheCanonicalPayload() throws Exception {
    JsonNode payload =
        MAPPER.readTree(
            canonicalPayload("qits-ci", "qits-ci", "2026.812.153438", null, false, Boolean.TRUE));

    assertTrue(
        payload.has(ScmReleaseListener.DEPLOY_HOLD_FIELD),
        "the canonical payload carries no " + ScmReleaseListener.DEPLOY_HOLD_FIELD);
    assertTrue(payload.get(ScmReleaseListener.DEPLOY_HOLD_FIELD).asBoolean());
  }

  /**
   * <b>The compatibility arm for it, which is the ordinary case rather than the exception.</b>
   *
   * <p>The field is additive, so a release that did not ask for the hold — every release published
   * before the field existed, and every ordinary release since — carries no {@code deployHold} KEY
   * at all rather than a {@code false}, {@code CanonicalJson}'s {@code NON_NULL} inclusion once
   * more: qits-projects must never write {@code Boolean.FALSE} for "not held", because that is not
   * null and {@code NON_NULL} would still serialize it. The rest of the assertion is that every
   * field this service DOES read is byte-identical either way.
   */
  @Test
  public void aReleaseStatingNoDeployHoldCarriesNoSuchKeyAndIsOtherwiseIdentical()
      throws Exception {
    JsonNode held =
        MAPPER.readTree(
            canonicalPayload("qits-ci", "qits-ci", "2026.812.153438", "HIGHER", false, Boolean.TRUE));
    JsonNode without =
        MAPPER.readTree(canonicalPayload("qits-ci", "qits-ci", "2026.812.153438", "HIGHER"));

    assertFalse(
        without.has(ScmReleaseListener.DEPLOY_HOLD_FIELD),
        "NON_NULL: a release that did not ask for the hold states it by the key not being there,"
            + " never by a literal false");
    for (String field :
        List.of(
            ScmReleaseListener.REPOSITORY_FIELD,
            ScmReleaseListener.REPOSITORY_NAME_FIELD,
            ScmReleaseListener.VERSION_FIELD,
            ScmReleaseListener.PRIORITY_FIELD,
            "branch",
            "commitSha")) {
      assertEquals(
          held.get(field),
          without.get(field),
          field + " moved with deployHold, so the addition was not additive after all");
    }
  }

  @Test
  public void theEnvelopesOwnFieldsAreNotInThePayload() throws Exception {
    JsonNode payload =
        MAPPER.readTree(canonicalPayload("qits-ci", "qits-ci", "2026.812.153438"));

    assertFalse(payload.has("eventId"), "identity travels in the envelope, never in the payload");
    assertFalse(payload.has("occurredAt"), "and so does the timestamp");
  }
}
