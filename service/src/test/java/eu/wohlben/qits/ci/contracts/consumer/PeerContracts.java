package eu.wohlben.qits.ci.contracts.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.ci.control.CiArtifact;
import eu.wohlben.qits.ci.control.CiArtifactPresence.Verdict;
import eu.wohlben.qits.ci.control.CiConfigSource.CommitHeld;
import eu.wohlben.qits.ci.control.CiConfigSource.EventTriggerLookup;
import eu.wohlben.qits.ci.control.CiConfigSource.FileLookup;
import eu.wohlben.qits.ci.control.CiReleaseRequestListing;
import eu.wohlben.qits.ci.control.CiRepoRef;
import eu.wohlben.qits.ci.control.CiScreenshotRecords;
import eu.wohlben.qits.ci.control.CiStepImagePins;
import eu.wohlben.qits.ci.control.CiTriggerScope;
import eu.wohlben.qits.ci.githost.GitHostClients;
import eu.wohlben.qits.ci.githost.HttpGitConfigSource;
import eu.wohlben.qits.ci.githost.HttpGitHostChanges;
import eu.wohlben.qits.ci.githost.HttpGitHostRepoListing;
import eu.wohlben.qits.ci.githost.IdpGitHostBearer;
import eu.wohlben.qits.ci.idp.IdpClients;
import eu.wohlben.qits.ci.idp.IdpCommissioner;
import eu.wohlben.qits.ci.targethost.SystemLeases;
import eu.wohlben.qits.ci.targethost.SystemLeasesClients;
import eu.wohlben.qits.ci.projects.HttpProjectListing;
import eu.wohlben.qits.ci.projects.HttpProjectsReleaseRequestListing;
import eu.wohlben.qits.ci.projects.HttpProjectsRepoListing;
import eu.wohlben.qits.ci.projects.ProjectsClients;
import eu.wohlben.qits.ci.registry.HttpArtifactPresence;
import eu.wohlben.qits.ci.registry.HttpDaemonDigests;
import eu.wohlben.qits.ci.registry.HttpImagePins;
import eu.wohlben.qits.ci.registry.RegistryClients;
import eu.wohlben.qits.pact.consumer.ConsumerPact;
import eu.wohlben.qits.pact.consumer.GoldenInteraction;
import eu.wohlben.qits.pact.consumer.GoldenMasters;
import eu.wohlben.qits.pact.consumer.GoldenMasters.Operation;
import eu.wohlben.qits.pact.consumer.Trigger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jose4j.jwk.JsonWebKey;
import org.jose4j.jwk.JsonWebKeySet;
import org.jose4j.jwk.RsaJsonWebKey;

/**
 * <b>What qits-ci asks the qits services other than qits-events, and why</b> (qits-1149): one table
 * of rows, each bound to its provider's golden masters through qits-pact-consumer, and each naming
 * the client method that makes the call ({@link Bound#client}, {@link Bound#method}) so {@code
 * ClientCallGuardTest} can hold the table to the code.
 *
 * <p>The providers and their calls:
 *
 * <ul>
 *   <li><b>qits-projects</b>: a repository's release requests, {@code GET
 *       /projects/api/repositories/{repoId}/release-requests} ({@code
 *       projects/HttpProjectsReleaseRequestListing}), which the pact parity check reads for its
 *       counterpart's open folds (qits-2604); and the project list, {@code GET
 *       /projects/api/projects} ({@code projects/HttpProjectListing}), whose slugs the build and
 *       release events name a project by (qits-2950).
 *   <li><b>qits-githost</b>: the repository catalogue, {@code GET /githost/api/repository-records}
 *       ({@code projects/HttpProjectsRepoListing}, qits-3387); the storage listing {@code GET /git}
 *       ({@code githost/HttpGitHostRepoListing}, read only while {@code qits.ci.projects-url} is not
 *       set), and the
 *       content reads of {@code githost/HttpGitConfigSource}: a commit's root tree (is the commit
 *       still held?), the {@code .config/qits} tree (which triggers does a repository declare?) and a
 *       file's blob ({@code release.yml}, a trigger file); and a commit's changes against another
 *       ({@code githost/HttpGitHostChanges}), which a screenshot record's read checks.
 *   <li><b>qits-artifacts</b>: a step image's digest, {@code HEAD /v2/<name>/manifests/<tag>}
 *       ({@code registry/HttpImagePins}); a release artifact's presence and newest version ({@code
 *       registry/HttpArtifactPresence}); and a daemon binary's digest, {@code HEAD
 *       /artifacts/daemons/<name>/<version>} ({@code registry/HttpDaemonDigests}, qits-3425).
 *   <li><b>qits-idp</b>: commissioned clients and tokens ({@code idp/IdpCommissioner}, Basic auth as
 *       qits-ci's own client), the client-credentials token mint quarkus-oidc-client makes for
 *       the {@code qits} client ({@code githost/IdpGitHostBearer}), and the two reads the
 *       quarkus-oidc TENANT makes at startup once the machine gate turns it on (qits-708): the
 *       discovery document, whose {@code issuer} is what every bearer's {@code iss} is checked
 *       against and is therefore bound by value, and the JWKS its {@code jwks_uri} names. Those two
 *       rows are {@linkplain Bound#framework framework rows}: no class of this source tree makes
 *       the call, so {@code ClientCallGuardTest} holds them to the shipped tenant configuration
 *       instead of to a client method.
 *   <li><b>qits-system</b> (epic qits-1481): a run's CI lease — {@code createLease}, {@code
 *       getLease}, {@code listLeases} and {@code endLease} ({@code targethost/SystemLeases}), the last
 *       also with {@code ?reason=never-dialled-back} for a run whose daemon never dialled back
 *       (qits-1809), in the states {@code no target}, {@code a queued lease} and {@code a running
 *       CI lease}.
 * </ul>
 *
 * <p><b>A row whose state its provider has not recorded fails</b> in {@code PeerConsumerPactTest} with
 * {@code needs provider state '<state>' for <operationId> in <provider>}: skipped tests are not
 * accepted on this platform. Record the state in the provider first, pin its golden masters here,
 * then add the row and rewrite the pact file with {@code -Dgolden.update=true}.
 *
 * <p>Requests other than the recorded one are the consumer's own extra headers (the {@code qits}
 * oidc client's bearer, {@code Accept}), which a pact does not bind.
 */
final class PeerContracts {

  /** This repository, as every interaction's {@code qits-trigger} names it. */
  static final String CONSUMER = "qits-ci-service";

  static final GoldenMasters PROJECTS = GoldenMasters.of("qits-projects-service", "qits-projects");
  static final GoldenMasters GITHOST = GoldenMasters.of("qits-githost-goservice", "qits-githost");
  static final GoldenMasters ARTIFACTS = GoldenMasters.of("qits-artifacts-goservice", "qits-artifacts");
  static final GoldenMasters IDP = GoldenMasters.of("qits-idp-service", "qits-idp");

  /** The {@link Bound#method} of the gate's rows. */
  static final String GATE = "qits-ingress-core gate";

  // --- qits-ingress-core's gate (qits-3260), made only with tls: wildcard -----------------------

  /** A caller's Basic client id and secret, relayed verbatim to {@code POST /idp/token}. */
  static final GoldenInteraction GATE_GRANT =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's gate (a Basic client id and secret)"),
              "a service client with the system role",
              "issueToken")
          .header("Authorization", "{authorization}")
          .consumes("access_token");

  /** A {@code qits_tok_} value, asked about with this service's own client. */
  static final GoldenInteraction GATE_INTROSPECT =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's gate (a qits_tok_ value)"),
              "a commissioned token",
              "introspectToken")
          .header("Authorization", "{authorization}")
          .consumes("accessToken", "expiresIn");

  /** idp's refusal of a deleted token: only the status is read. */
  static final GoldenInteraction GATE_INTROSPECT_REFUSED =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's gate (a deleted qits_tok_ value)"),
              "a commissioned token that was deleted",
              "introspectToken")
          .header("Authorization", "{authorization}");

  /** A browser's {@code qits-session} cookie on a session path (swagger-ui, the API document). */
  static final GoldenInteraction GATE_SESSION =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's session gate (a session cookie)"),
              "a signed-in person",
              "introspectSession")
          .header("Authorization", "{authorization}")
          .consumes("userId", "expiresAt");

  /** idp's answer for a session it does not know: only the status is read. */
  static final GoldenInteraction GATE_SESSION_REFUSED =
      GoldenInteraction.of(
              Trigger.of("call", "call", "qits-ingress-core's session gate (an unknown cookie)"),
              "no session with the given token",
              "introspectSession")
          .header("Authorization", "{authorization}");
  static final GoldenMasters SYSTEM = GoldenMasters.of("qits-system-service", "qits-system");

  /** The client qits-ci commissions as in the idp's recordings: {@code test-broad}. */
  static final String IDP_CLIENT_ID = "test-broad";

  static final String IDP_CLIENT_SECRET = "test-broad-secret";

  /** The qits-idp state that records the discovery document and the JWKS. */
  static final String IDP_SIGNING_KEY_STATE = "a published signing key";

  /** The quarkus-oidc tenant's startup reads, as qits-idp's consumers trigger them. */
  private static final Trigger STARTUP = Trigger.event("StartupEvent");

  /**
   * The discovery document: the issuer the tenant checks every bearer's {@code iss} against, and
   * where the keys are. The issuer is bound BY VALUE ({@code exact}): an idp answering another
   * issuer refuses every token this service accepts, so its type alone is not the contract.
   */
  static final GoldenInteraction IDP_DISCOVERY =
      GoldenInteraction.of(STARTUP, IDP_SIGNING_KEY_STATE, "getOpenIdConfiguration")
          .consumes("issuer", "jwks_uri", "token_endpoint")
          .exact("issuer");

  /** The JWKS: each key with what quarkus-oidc needs to build it and to pick it by {@code kid}. */
  static final GoldenInteraction IDP_JWKS =
      GoldenInteraction.of(STARTUP, IDP_SIGNING_KEY_STATE, "getJwks")
          .consumes("keys[].kid", "keys[].kty", "keys[].n", "keys[].e", "keys[].alg", "keys[].use");

  private static final ObjectMapper JSON = new ObjectMapper();

  /** The platform's public domain; a step image's registry is {@code registry.qits.<it>}. */
  static final String PLATFORM_DOMAIN = "contract.invalid";

  /** The registry's public name a step image names; the digest is asked of the artifacts origin. */
  static final String PUBLIC_REGISTRY = "registry.qits." + PLATFORM_DOMAIN;

  /** The real client, pointed at the mock server's url, making the call and asserting the answer. */
  @FunctionalInterface
  interface Call {
    void run(String url, Operation recorded) throws Exception;
  }

  /**
   * One row, the client method that makes its call, and that call.
   *
   * @param with the rows the same call makes after {@code row}, answered by the same mock server —
   *     a method whose one call is two requests (a listing, then the files it names); each is in the
   *     pact file like any row, and the call fails while any of them is unrecorded
   * @param client the class whose method makes the request
   * @param method that method's name
   */
  record Bound(
      GoldenMasters provider,
      GoldenInteraction row,
      List<GoldenInteraction> with,
      Class<?> client,
      String method,
      Call call) {

    Bound(GoldenMasters provider, GoldenInteraction row, Class<?> client, String method, Call call) {
      this(provider, row, List.of(), client, method, call);
    }

    /**
     * A call the FRAMEWORK makes rather than a class of this source tree — the quarkus-oidc
     * tenant's discovery and JWKS reads. {@link #client} and {@link #method} are null, and {@code
     * call} reads the answer as quarkus-oidc does.
     */
    static Bound framework(GoldenMasters provider, GoldenInteraction row, Call call) {
      return new Bound(provider, row, List.of(), null, null, call);
    }

    /**
     * A call qits-ingress-core's gate makes (qits-3260), framework too but not the tenant's:
     * {@link #method} is {@link #GATE}. {@code IngressIdpPactTest} runs it with the library's own
     * IdpCalls.
     */
    static Bound gate(GoldenInteraction row) {
      return new Bound(IDP, row, List.of(), null, GATE, null);
    }

    /** Whether this is a {@link #framework} row. */
    boolean isFramework() {
      return client == null;
    }

    /** Whether this is a {@link #gate} row. */
    boolean isGate() {
      return client == null && GATE.equals(method);
    }

    /** {@code row} and then {@link #with}, in the order the call makes them. */
    List<GoldenInteraction> rows() {
      List<GoldenInteraction> all = new ArrayList<>();
      all.add(row);
      all.addAll(with);
      return List.copyOf(all);
    }
  }

  private static final Trigger CANDIDATES =
      Trigger.event("* (CiEventTriggerListener: the candidate repositories for an event)");

  static final List<Bound> ROWS = rows();

  /** Every provider's pact, of its rows. */
  static final List<ConsumerPact> PACTS =
      List.of(pact(PROJECTS), pact(GITHOST), pact(ARTIFACTS), pact(IDP), pact(SYSTEM));

  private PeerContracts() {}

  static ConsumerPact pact(GoldenMasters provider) {
    return ConsumerPact.of(
        CONSUMER,
        provider,
        ROWS.stream()
            .filter(b -> b.provider() == provider)
            .flatMap(b -> b.rows().stream())
            .toList());
  }

  static ConsumerPact pactOf(Bound bound) {
    return PACTS.stream().filter(p -> p.masters() == bound.provider()).findFirst().orElseThrow();
  }

  private static List<Bound> rows() {
    List<Bound> rows = new ArrayList<>();

    // --- qits-projects ------------------------------------------------------------------------
    // The pact parity check's counterpart: its open release requests, each read at its fold
    // (qits-2604). Only the four fields the parity inputs read are consumed.
    rows.add(
        new Bound(
            PROJECTS,
            GoldenInteraction.of(
                    Trigger.event(
                        "ReleaseRequestChanged (CiPactParityInputs: the mirror's open release"
                            + " requests)"),
                    "a release request awaiting approval",
                    "listRepositoryReleaseRequests")
                .consumes(
                    "requests[].id",
                    "requests[].qualifiedId",
                    "requests[].state",
                    "requests[].mergedSha"),
            HttpProjectsReleaseRequestListing.class,
            "releaseRequests",
            (url, recorded) -> {
              CiReleaseRequestListing.Listing listing =
                  ProjectsClients.releaseRequestListing(url)
                      .releaseRequests(recorded.params().get("repositoryId"));
              assertEquals(null, listing.unreachable(), "the requests were read");
              assertFalse(listing.requests().isEmpty(), "the awaiting request is listed");
              CiReleaseRequestListing.Request request = listing.requests().get(0);
              assertNotNull(request.id());
              assertNotNull(request.label());
              assertTrue(
                  CiReleaseRequestListing.OPEN_STATES.contains(request.state()), request.state());
              assertEquals(recorded.params().get("mergedSha"), request.mergedSha());
            }));

    // The project list, read for each project's slug: the build and release events name a project
    // by it (epic qits-2909, qits-2950). Only the id and the slug are consumed.
    rows.add(
        new Bound(
            PROJECTS,
            GoldenInteraction.of(
                    Trigger.schedule(
                        "ProjectSlugs.logicalId (the slug a build or release event names its"
                            + " project by)"),
                    "two projects exist",
                    "listProjects")
                .consumes("entries[].project.id", "entries[].project.slug"),
            HttpProjectListing.class,
            "slugsById",
            (url, recorded) -> {
              Map<String, String> slugs = ProjectsClients.projectListing(url).slugsById();
              assertNotNull(slugs, "the project list was read");
              assertFalse(slugs.isEmpty(), "the list names a project");
              slugs.forEach(
                  (id, slug) -> {
                    assertTrue(id.matches("[0-9a-f-]{36}"), id + " is a project id");
                    assertFalse(slug.isBlank(), id + " has a slug");
                  });
            }));

    // --- qits-githost -------------------------------------------------------------------------
    // The repository catalogue, the githost's rows since it owns repositories (qits-3387).
    rows.add(
        new Bound(
            GITHOST,
            GoldenInteraction.of(CANDIDATES, "a project with repository rows", "listRepositoryRecords")
                .consumes(
                    "repositories[].id",
                    "repositories[].projectId",
                    "repositories[].name",
                    "repositories[].archived"),
            HttpProjectsRepoListing.class,
            "repositories",
            (url, recorded) -> {
              List<CiRepoRef> refs = ProjectsClients.repoListing(url).repositories();
              assertFalse(refs.isEmpty(), "the catalogue's repositories are candidates");
              refs.forEach(
                  ref -> {
                    assertTrue(ref.named(), ref + " carries its public name");
                    assertFalse(ref.archived(), ref + " is active in the recorded state");
                  });
            }));
    rows.add(
        new Bound(
            GITHOST,
            GoldenInteraction.of(CANDIDATES, "two repositories", "listGitRepositories")
                .consumes("repositories[]"),
            HttpGitHostRepoListing.class,
            "repositories",
            (url, recorded) -> {
              // The pact answers the recorded list's first entry as the template of every entry.
              Set<String> ids = GitHostClients.repoListing(url).repositories();
              assertFalse(ids.isEmpty(), "the listing's ids are candidates");
              assertTrue(ids.contains(recorded.params().get("firstRepositoryId")), ids.toString());
            }));
    Trigger stillHeld = Trigger.schedule("CiRunService.runSteps (is the run's commit still on the host?)");
    rows.add(
        new Bound(
            GITHOST,
            GoldenInteraction.of(stillHeld, "a repository with files on main", "getRootTree"),
            HttpGitConfigSource.class,
            "commitHeld",
            (url, recorded) ->
                assertEquals(
                    CommitHeld.HELD,
                    gitConfig(url).commitHeld(repo(recorded), recorded.params().get("sha")))));
    rows.add(
        new Bound(
            GITHOST,
            GoldenInteraction.of(stillHeld, "a repository missing the requested commit", "getRootTree"),
            HttpGitConfigSource.class,
            "commitHeld",
            (url, recorded) ->
                assertEquals(
                    CommitHeld.GONE,
                    gitConfig(url).commitHeld(repo(recorded), recorded.params().get("sha")))));
    rows.add(
        new Bound(
            GITHOST,
            GoldenInteraction.of(
                    Trigger.event("* (CiTriggerListingCache: which triggers does the repository declare?)"),
                    "a repository with files on main",
                    "getTree")
                .consumes("entries[].name")
                .readsHeader("Git-Commit-Sha"),
            HttpGitConfigSource.class,
            "readEventTriggers",
            (url, recorded) -> {
              // The recorded directory holds no ci-event-*.yml, so the lookup ends at the listing.
              EventTriggerLookup lookup =
                  gitConfig(url)
                      .readEventTriggers(
                          repo(recorded), recorded.params().get("rev"), CiTriggerScope.REPOSITORY);
              assertEquals(EventTriggerLookup.Status.FOUND, lookup.status());
              assertEquals(recorded.responseHeader("Git-Commit-Sha"), lookup.headSha());
              assertTrue(lookup.files().isEmpty(), "no file of the listing is a trigger file");
            }));
    Trigger releaseSlot = Trigger.event("* (CiEventTriggerService: the release slot, .config/qits/release.yml)");
    rows.add(
        new Bound(
            GITHOST,
            // Status only: the recording holds no body for a blob (its answer is raw bytes).
            GoldenInteraction.of(releaseSlot, "a repository with files on main", "getBlob"),
            HttpGitConfigSource.class,
            "readFile",
            (url, recorded) ->
                assertEquals(
                    FileLookup.Status.FOUND,
                    gitConfig(url)
                        .readFile(
                            repo(recorded),
                            recorded.params().get("rev"),
                            recorded.params().get("path"))
                        .status())));
    rows.add(
        new Bound(
            GITHOST,
            GoldenInteraction.of(releaseSlot, "a repository missing the requested path", "getBlob"),
            HttpGitConfigSource.class,
            "readFile",
            (url, recorded) ->
                assertEquals(
                    FileLookup.Status.ABSENT,
                    gitConfig(url)
                        .readFile(
                            repo(recorded),
                            recorded.params().get("rev"),
                            recorded.params().get("path"))
                        .status())));
    Trigger eventTriggers =
        Trigger.event("* (CiTriggerListingCache: which triggers does the repository declare?)");
    // Both states recorded by qits-githost: the listing of .config/qits naming a ci-event-*.yml,
    // then that file's read at the listing's head sha; and a repository with no .config/qits, whose
    // listing 404s and whose root tree then answers the head.
    rows.add(
        new Bound(
            GITHOST,
            GoldenInteraction.of(eventTriggers, "a repository declaring an event trigger", "getTree")
                .consumes("entries[].name")
                .readsHeader("Git-Commit-Sha"),
            List.of(
                GoldenInteraction.of(
                    Trigger.event("* (CiTriggerListingCache: a declared ci-event trigger file)"),
                    "a repository declaring an event trigger",
                    "getBlob")),
            HttpGitConfigSource.class,
            "readEventTriggers",
            (url, recorded) -> {
              EventTriggerLookup lookup =
                  gitConfig(url)
                      .readEventTriggers(
                          repo(recorded), recorded.params().get("rev"), CiTriggerScope.REPOSITORY);
              assertEquals(EventTriggerLookup.Status.FOUND, lookup.status());
              assertEquals(recorded.responseHeader("Git-Commit-Sha"), lookup.headSha());
              // The pact answers the recorded listing's first entry (the ci-event-*.yml) as the
              // template of every entry, so each one the client reads is that file.
              assertEquals(
                  Set.of(recorded.params().get("path")),
                  Set.copyOf(lookup.files().stream().map(f -> f.path()).toList()));
            }));
    rows.add(
        new Bound(
            GITHOST,
            GoldenInteraction.of(
                eventTriggers, "a repository without a config directory", "getTree"),
            List.of(
                GoldenInteraction.of(
                        eventTriggers, "a repository without a config directory", "getRootTree")
                    .readsHeader("Git-Commit-Sha")),
            HttpGitConfigSource.class,
            "readEventTriggers",
            (url, recorded) -> {
              EventTriggerLookup lookup =
                  gitConfig(url)
                      .readEventTriggers(
                          repo(recorded), recorded.params().get("rev"), CiTriggerScope.REPOSITORY);
              assertEquals(EventTriggerLookup.Status.FOUND, lookup.status());
              assertFalse(lookup.headSha() == null || lookup.headSha().isBlank(), "the head");
              assertTrue(lookup.files().isEmpty(), "a repository with no .config/qits declares none");
            }));
    // The id-addressed arm: a candidate qits-ci knows by its storage id alone (the git host's own
    // listing, an id-addressed push) is read at /git/<repoId>/…, the same two reads.
    rows.add(
        new Bound(
            GITHOST,
            GoldenInteraction.of(stillHeld, "a repository with files on main", "getRootTreeById"),
            HttpGitConfigSource.class,
            "commitHeld",
            (url, recorded) ->
                assertEquals(
                    CommitHeld.HELD,
                    gitConfig(url).commitHeld(repoById(recorded), recorded.params().get("sha")))));
    rows.add(
        new Bound(
            GITHOST,
            GoldenInteraction.of(
                stillHeld, "a repository missing the requested commit", "getRootTreeById"),
            HttpGitConfigSource.class,
            "commitHeld",
            (url, recorded) ->
                assertEquals(
                    CommitHeld.GONE,
                    gitConfig(url).commitHeld(repoById(recorded), recorded.params().get("sha")))));
    rows.add(
        new Bound(
            GITHOST,
            GoldenInteraction.of(releaseSlot, "a repository with files on main", "getBlobById"),
            HttpGitConfigSource.class,
            "readFile",
            (url, recorded) ->
                assertEquals(
                    FileLookup.Status.FOUND,
                    gitConfig(url)
                        .readFile(
                            repoById(recorded),
                            recorded.params().get("rev"),
                            recorded.params().get("path"))
                        .status())));
    rows.add(
        new Bound(
            GITHOST,
            GoldenInteraction.of(
                releaseSlot, "a repository missing the requested path", "getBlobById"),
            HttpGitConfigSource.class,
            "readFile",
            (url, recorded) ->
                assertEquals(
                    FileLookup.Status.ABSENT,
                    gitConfig(url)
                        .readFile(
                            repoById(recorded),
                            recorded.params().get("rev"),
                            recorded.params().get("path"))
                        .status())));

    // A screenshot record's writer commit against the reader's: did only outputs change? The
    // recording moves a gitlink, which is never an output.
    rows.add(
        new Bound(
            GITHOST,
            GoldenInteraction.of(
                    Trigger.operation("getRunScreenshotRecord"),
                    "a wrapper repository moving a submodule",
                    "listCommitChanges")
                .consumes("files[].path", "files[].oldMode", "files[].newMode", "truncated"),
            HttpGitHostChanges.class,
            "between",
            (url, recorded) -> {
              var changes =
                  GitHostClients.changes(url, "machine-token")
                      .between(
                          recorded.params().get("repositoryId"),
                          recorded.params().get("commit"),
                          recorded.params().get("parent"))
                      .orElseThrow();
              assertFalse(changes.truncated());
              assertEquals(1, changes.files().size());
              assertEquals("160000", changes.files().get(0).newMode());
              assertFalse(CiScreenshotRecords.isOutput(changes.files().get(0)), "a gitlink");
            }));

    // --- qits-artifacts -----------------------------------------------------------------------
    Trigger releaseJoin = Trigger.schedule("ReleaseJoin (is a release's artifact in the store?)");
    rows.add(
        new Bound(
            ARTIFACTS,
            GoldenInteraction.of(
                    releaseJoin, "a content hash recorded for the coordinate", "getNewestContentHash")
                .consumes("version"),
            HttpArtifactPresence.class,
            "newest",
            (url, recorded) -> {
              var probe =
                  RegistryClients.presence(url)
                      .newest(
                          CiArtifact.Type.valueOf(recorded.params().get("type").toUpperCase()),
                          recorded.params().get("name"));
              assertEquals(Verdict.PRESENT, probe.verdict(), probe.detail());
              assertEquals(recorded.params().get("version"), probe.version());
            }));
    // The go newest's 404 is pacted; its 200 is not yet: qits-artifacts records @v/list as text/plain,
    // and qits-pact-consumer can consume only a JSON body (qits-3197). HttpArtifactPresenceTest
    // holds the list's reading against a fake GOPROXY.
    rows.add(
        new Bound(
            ARTIFACTS,
            GoldenInteraction.of(
                releaseJoin, "no go module with the given path", "listGoModuleVersions"),
            HttpArtifactPresence.class,
            "newest",
            (url, recorded) ->
                assertEquals(
                    Verdict.ABSENT,
                    RegistryClients.presence(url)
                        .newest(
                            CiArtifact.Type.GO,
                            recorded
                                .params()
                                .get("module")
                                .replaceFirst("^qits\\.localhost/", ""))
                        .verdict())));
    rows.add(
        new Bound(
            ARTIFACTS,
            GoldenInteraction.of(releaseJoin, "a maven artifact published at a version", "getMavenFile"),
            HttpArtifactPresence.class,
            "probe",
            (url, recorded) ->
                assertEquals(
                    Verdict.PRESENT,
                    RegistryClients.presence(url)
                        .probe(
                            CiArtifact.Type.MAVEN,
                            recorded.params().get("name"),
                            recorded.params().get("version"))
                        .verdict())));
    rows.add(
        new Bound(
            ARTIFACTS,
            GoldenInteraction.of(releaseJoin, "an npm package published at a version", "getNpmPackument")
                .consumes("versions"),
            HttpArtifactPresence.class,
            "probe",
            (url, recorded) ->
                assertEquals(
                    Verdict.PRESENT,
                    RegistryClients.presence(url)
                        .probe(
                            CiArtifact.Type.NPM,
                            recorded.params().get("package"),
                            recorded.params().get("version"))
                        .verdict())));
    rows.add(
        new Bound(
            ARTIFACTS,
            GoldenInteraction.of(releaseJoin, "no maven artifact published at the version", "getMavenFile"),
            HttpArtifactPresence.class,
            "probe",
            (url, recorded) ->
                assertEquals(
                    Verdict.ABSENT,
                    RegistryClients.presence(url)
                        .probe(
                            CiArtifact.Type.MAVEN,
                            recorded.params().get("name"),
                            recorded.params().get("version"))
                        .verdict())));
    rows.add(
        new Bound(
            ARTIFACTS,
            GoldenInteraction.of(releaseJoin, "no npm package with the given name", "getNpmPackument"),
            HttpArtifactPresence.class,
            "probe",
            (url, recorded) ->
                assertEquals(
                    Verdict.ABSENT,
                    RegistryClients.presence(url)
                        .probe(
                            CiArtifact.Type.NPM,
                            recorded.params().get("package"),
                            recorded.params().get("version"))
                        .verdict())));
    rows.add(
        new Bound(
            ARTIFACTS,
            GoldenInteraction.of(
                    Trigger.schedule("CiRunService.pinStepImages (a step image's digest)"),
                    "an image pushed under a tag",
                    "headImageManifest")
                .readsHeader("Docker-Content-Digest"),
            HttpImagePins.class,
            "pin",
            (url, recorded) -> {
              CiStepImagePins.Pin pin =
                  RegistryClients.imagePins(PLATFORM_DOMAIN, url)
                      .pin(
                          PUBLIC_REGISTRY
                              + "/"
                              + recorded.params().get("name")
                              + ":"
                              + recorded.params().get("tag"));
              assertEquals(CiStepImagePins.Status.PINNED, pin.status(), pin.detail());
            }));

    // A lease's two cached binaries are checked against the digest the platform names (qits-3425):
    // the daemons store's HEAD, its Docker-Content-Digest read strictly, a 404 unresolved.
    Trigger leaseDigests = Trigger.schedule("CiLeases.ask (the digests of a lease's cached binaries)");
    rows.add(
        new Bound(
            ARTIFACTS,
            GoldenInteraction.of(leaseDigests, "the qits CLI published as a daemon", "headDaemon")
                .readsHeader("Docker-Content-Digest"),
            HttpDaemonDigests.class,
            "sha256",
            (url, recorded) ->
                assertEquals(
                    Optional.of(
                        recorded.responseHeader("Docker-Content-Digest").substring("sha256:".length())),
                    RegistryClients.daemonDigests(url)
                        .sha256(recorded.params().get("daemon"), recorded.params().get("version")))));
    rows.add(
        new Bound(
            ARTIFACTS,
            GoldenInteraction.of(leaseDigests, "a daemon nothing has published", "headDaemon"),
            HttpDaemonDigests.class,
            "sha256",
            (url, recorded) ->
                assertEquals(
                    Optional.empty(),
                    RegistryClients.daemonDigests(url)
                        .sha256(recorded.params().get("daemon"), recorded.params().get("version")))));

    // --- qits-idp -----------------------------------------------------------------------------
    // Each commission sends the body qits-ci's own callers send, so each binds the state qits-idp
    // recorded for exactly that body (published with rr-73's golden masters).
    Trigger runToken = Trigger.schedule("RunCommissions.forRun (a run's lease token)");
    rows.add(
        new Bound(
            IDP,
            GoldenInteraction.of(runToken, "a ci run's token being commissioned", "commissionToken")
                .header("Authorization", "{authorization}")
                .consumes("tokenId", "token", "subject"),
            IdpCommissioner.class,
            "commissionToken",
            (url, recorded) ->
                // A run whose trigger states a Git scope (RunGitRefs): the one ref it may push.
                assertToken(
                    commissioner(url)
                        .commissionToken(
                            IdpCommissioner.CONTEXT_KIND,
                            recorded.params().get("runId"),
                            List.of(recorded.params().get("gitRef"))))));
    rows.add(
        new Bound(
            IDP,
            GoldenInteraction.of(
                    runToken, "a ci run's token being commissioned without a Git scope", "commissionToken")
                .header("Authorization", "{authorization}")
                .consumes("tokenId", "token", "subject"),
            IdpCommissioner.class,
            "commissionToken",
            (url, recorded) ->
                // A run whose trigger states nothing: no gitRefs member at all.
                assertToken(
                    commissioner(url)
                        .commissionToken(
                            IdpCommissioner.CONTEXT_KIND, recorded.params().get("runId"), null))));
    Trigger reconcile = Trigger.schedule("CommissionReconciler.tick");
    Trigger retired = Trigger.schedule("LegacyRunnerClients.giveBack (the retired CI runner's)");
    rows.add(
        new Bound(
            IDP,
            GoldenInteraction.of(retired, "a commissioned client", "listClients")
                .header("Authorization", "{authorization}")
                .consumes("[].clientId", "[].contextKind", "[].contextId"),
            IdpCommissioner.class,
            "live",
            (url, recorded) -> {
              List<IdpCommissioner.LiveClient> live = commissioner(url).live().orElseThrow();
              assertEquals(recorded.params().get("clientId"), live.getFirst().clientId());
            }));
    rows.add(
        new Bound(
            IDP,
            GoldenInteraction.of(retired, "a commissioned client", "decommissionClient")
                .header("Authorization", "{authorization}"),
            IdpCommissioner.class,
            "decommission",
            (url, recorded) -> commissioner(url).decommission(recorded.params().get("clientId"))));
    rows.add(
        new Bound(
            IDP,
            GoldenInteraction.of(reconcile, "a commissioned token", "listTokens")
                .header("Authorization", "{authorization}")
                .consumes(
                    "[].tokenId", "[].subject", "[].contextKind", "[].contextId", "[].createdAt"),
            IdpCommissioner.class,
            "liveTokens",
            (url, recorded) -> {
              List<IdpCommissioner.LiveToken> live = commissioner(url).liveTokens().orElseThrow();
              assertEquals(recorded.params().get("tokenId"), live.getFirst().tokenId());
              assertTrue(live.getFirst().createdAt() != null, "createdAt reads as an instant");
            }));
    rows.add(
        new Bound(
            IDP,
            GoldenInteraction.of(
                    Trigger.schedule("RunCommissions.release (a finished run's token)"),
                    "a commissioned token",
                    "deleteToken")
                .header("Authorization", "{authorization}"),
            IdpCommissioner.class,
            "deleteToken",
            (url, recorded) ->
                assertTrue(commissioner(url).deleteToken(recorded.params().get("tokenId")))));
    // The client-credentials mint of the `qits` client, as quarkus-oidc-client sends it — Basic auth
    // and `grant_type=client_credentials&audience=qits-platform`. Run by IdpTokenMintPactTest, which
    // needs the Quarkus runtime the OIDC client lives in.
    rows.add(
        new Bound(
            IDP,
            GoldenInteraction.of(
                    Trigger.schedule("IdpGitHostBearer.token (every git host read)"),
                    "a service client calling its peers",
                    "issueToken")
                .header("Authorization", "{authorization}")
                .consumes("access_token"),
            IdpGitHostBearer.class,
            "token",
            null));
    // The quarkus-oidc tenant's two reads at startup (qits-708, the qits-1149 pattern), made only
    // when the machine gate turns the tenant on: the discovery document read from auth-server-url,
    // then the JWKS at the jwks_uri it names. Both bind qits-idp's `a published signing key` state.
    rows.add(Bound.framework(IDP, IDP_DISCOVERY, (url, recorded) -> {
      JsonNode document = JSON.readTree(get(url + recorded.path()));
      assertEquals(
          IDP.json(IDP_SIGNING_KEY_STATE, "getOpenIdConfiguration").path("issuer").asText(),
          document.path("issuer").asText(),
          "the issuer every bearer's iss is checked against");
      URI.create(document.path("jwks_uri").asText());
      URI.create(document.path("token_endpoint").asText());
    }));
    rows.add(Bound.framework(IDP, IDP_JWKS, (url, recorded) -> {
      JsonWebKeySet keys = new JsonWebKeySet(get(url + recorded.path()));
      JsonWebKey key =
          keys.findJsonWebKey(recorded.params().get("kid"), RsaJsonWebKey.KEY_TYPE, "sig", "RS256");
      assertNotNull(key, () -> "an RSA RS256 signing key named by the state's kid in " + keys.getJsonWebKeys());
      assertNotNull(((RsaJsonWebKey) key).getRsaPublicKey().getModulus());
    }));
    // qits-ingress-core's gate (qits-3260), on a request that carries the credential.
    for (GoldenInteraction gate :
        List.of(
            GATE_GRANT,
            GATE_INTROSPECT,
            GATE_INTROSPECT_REFUSED,
            GATE_SESSION,
            GATE_SESSION_REFUSED)) {
      rows.add(Bound.gate(gate));
    }
    // --- qits-system (epic qits-1481) ---------------------------------------------------------
    Trigger lease = Trigger.schedule("CiLeases.request (a queued run's lease)");
    Trigger follow = Trigger.schedule("CiLeases.reconcile");
    rows.add(
        new Bound(
            SYSTEM,
            GoldenInteraction.of(lease, "no target", "createLease")
                .header("Authorization", "{authorization}")
                .consumes("id", "ownerRef", "state", "targetId", "requestedAt"),
            SystemLeases.class,
            "create",
            (url, recorded) -> {
              SystemLeases.LeaseView created =
                  system(url, recorded)
                      .create(
                          new SystemLeases.CreateLease(
                              SystemLeases.SLOT_TYPE,
                              "run-1",
                              0,
                              new SystemLeases.LeaseSpec(
                                  "registry.qits.wohlben.eu/qits/build-images/ci-slot:2026.1",
                                  Map.of("QITS_TOKEN", "qits_tok_run"),
                                  "1001",
                                  new SystemLeases.Limits("4g", null, 4096L, null, null))));
              assertFalse(created.id() == null);
            }));
    rows.add(
        new Bound(
            SYSTEM,
            GoldenInteraction.of(
                    Trigger.event("CiDaemonRegistry.DaemonDialled (a lease's daemon dialled in)"),
                    "a queued lease",
                    "getLease")
                .header("Authorization", "{authorization}")
                .consumes("id", "ownerRef", "state", "targetId", "exitCode", "detail"),
            SystemLeases.class,
            "get",
            (url, recorded) ->
                assertTrue(
                    system(url, recorded)
                        .get(java.util.UUID.fromString(recorded.params().get("leaseId")))
                        .isPresent())));
    rows.add(
        new Bound(
            SYSTEM,
            GoldenInteraction.of(follow, "a queued lease", "listLeases")
                .header("Authorization", "{authorization}")
                .consumes(
                    "[].id", "[].ownerRef", "[].state", "[].targetId", "[].exitCode", "[].detail",
                    "[].requestedAt"),
            SystemLeases.class,
            "list",
            (url, recorded) -> assertFalse(system(url, recorded).list().isEmpty())));
    rows.add(
        new Bound(
            SYSTEM,
            GoldenInteraction.of(lease, "a queued lease", "listLeases")
                .header("Authorization", "{authorization}")
                .consumes("[].id", "[].ownerRef", "[].state"),
            SystemLeases.class,
            "liveLeaseOf",
            (url, recorded) -> system(url, recorded).liveLeaseOf("run-1")));
    rows.add(
        new Bound(
            SYSTEM,
            GoldenInteraction.of(
                    Trigger.schedule("LeaseStepRunner.runClosed (a closed run's lease)"),
                    "a queued lease",
                    "endLease")
                .header("Authorization", "{authorization}")
                .consumes("id", "state"),
            SystemLeases.class,
            "end",
            (url, recorded) ->
                system(url, recorded)
                    .end(java.util.UUID.fromString(recorded.params().get("leaseId")))));
    // qits-1809: a run whose daemon never dialled back ends its RUNNING lease with
    // ?reason=never-dialled-back, which qits-system counts against the target.
    rows.add(
        new Bound(
            SYSTEM,
            GoldenInteraction.of(
                    Trigger.schedule(
                        "LeaseStepRunner.runClosed (a run whose daemon never dialled back)"),
                    "a running CI lease",
                    "endLease")
                .header("Authorization", "{authorization}")
                .consumes("id", "state"),
            SystemLeases.class,
            "end",
            (url, recorded) ->
                system(url, recorded)
                    .end(
                        java.util.UUID.fromString(recorded.params().get("leaseId")),
                        SystemLeases.NEVER_DIALLED_BACK)));
    return List.copyOf(rows);
  }

  /** A plain GET of the mock server, as quarkus-oidc's own reads are: 200 and the body. */
  private static String get(String url) throws Exception {
    HttpResponse<String> answer =
        HttpClient.newHttpClient()
            .send(
                HttpRequest.newBuilder(URI.create(url)).header("Accept", "application/json").build(),
                HttpResponse.BodyHandlers.ofString());
    assertEquals(200, answer.statusCode(), answer.body());
    return answer.body();
  }

  private static void assertToken(IdpCommissioner.CommissionedToken token) {
    assertFalse(token.tokenId().isBlank());
    assertFalse(token.token().isBlank());
    assertFalse(token.subject().isBlank());
  }

  /** {@link SystemLeases} against the mock server, its bearer the state's {@code authorization}. */
  private static SystemLeases system(String url, Operation recorded) {
    String authorization = recorded.params().get("authorization");
    return SystemLeasesClients.against(
        url,
        authorization == null
            ? java.util.Optional.empty()
            : java.util.Optional.of(authorization.replaceFirst("^Bearer ", "")));
  }

  private static HttpGitConfigSource gitConfig(String url) {
    return GitHostClients.configSource(url, "machine-token");
  }

  private static IdpCommissioner commissioner(String url) {
    return IdpClients.commissioner(url + "/idp", IDP_CLIENT_ID, IDP_CLIENT_SECRET);
  }

  /** The recorded repository by its storage id alone, as an id-addressed candidate is read. */
  private static CiRepoRef repoById(Operation recorded) {
    return CiRepoRef.of(recorded.params().get("repositoryId"));
  }

  /** The recorded repository, addressed by its public coordinate as the content routes are. */
  private static CiRepoRef repo(Operation recorded) {
    Map<String, String> params = recorded.params();
    return CiRepoRef.of(
        params.get("repositoryId"), params.get("projectId"), params.get("repoName"));
  }
}
