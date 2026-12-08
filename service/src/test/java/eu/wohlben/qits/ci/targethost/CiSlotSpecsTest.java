package eu.wohlben.qits.ci.targethost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.control.CiRepoRef;
import eu.wohlben.qits.platformaccess.cli.PlatformAccessCliBinary;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>What one CI lease is</b> (epic qits-1481, qits-1544): the {@code LeaseSpec{image, env, user,
 * limits}} a run asks qits-system for, asserted whole — the env as an ordered list of lines, so a
 * missing, an extra and a reordered key each fail.
 */
class CiSlotSpecsTest {

  private static final String AUTH =
      Base64.getEncoder()
          .encodeToString(("token:" + SlotFixtures.TOKEN).getBytes(StandardCharsets.UTF_8));

  @Test
  void theSpecIsTheRunsEnvironmentTheSlotImageTheBuildUserAndTheSlotLimits() {
    SystemLeases.LeaseSpec spec = SlotFixtures.compose();

    assertEquals(
        "registry.qits.example.org/qits/build-images/ci-slot@sha256:" + "a".repeat(64),
        spec.image(),
        "the run's pinned digest, under the registry's public name qits-system allows");
    assertEquals("1001", spec.user(), "the ci-slot image's build user");
    assertEquals(new SystemLeases.Limits("6g", "6g", 4096L, "2", 1000), spec.limits());
    assertEquals(
        List.of(
            "QITS_CI_DAEMON_ID=" + SlotFixtures.DAEMON_ID,
            "QITS_CI_DAEMON_URL=wss://ci.qits.example.org/ci/daemon",
            "QITS_CI_DAEMON_BINARY_URL=https://registry.qits.example.org/artifacts/daemons/qits-ci-daemon/2026.927.1",
            "QITS_CI_DAEMON_VERSION=2026.927.1",
            "QITS_CI_DAEMON_SHA256=",
            "QITS_CI_REPOSITORY_URL=https://githost.qits.example.org/git/qits/qits-ci-service",
            "QITS_CI_BRANCH=main",
            "QITS_CI_SHA=cafebabecafebabecafebabecafebabecafebabe",
            "QITS_CI_RUN_ID=" + SlotFixtures.RUN,
            "QITS_CI_REPO_ID=5ca0e7e9-repo",
            "QITS_CI_PROJECT_ID=qits",
            "QITS_CI_REPO_NAME=qits-ci-service",
            "CI=true",
            "QITS_CI=true",
            "QITS_DOMAIN=example.org",
            "QITS_MAVEN_REPOSITORY_URL=https://registry.qits.example.org/artifacts/maven/maven",
            "QITS_MAVEN_CENTRAL_URL=https://mirror.qits.example.org/mirror/maven/central",
            "QITS_NPM_REGISTRY_URL=https://registry.qits.example.org/artifacts/npm/npm/",
            "QITS_NPM_PROXY_URL=https://mirror.qits.example.org/npm/npmjs/",
            "GONOSUMDB=qits.example.org",
            "GOPROXY=https://registry.qits.example.org/artifacts/go/go,"
                + "https://mirror.qits.example.org/mirror/go/golang,off",
            "QITS_IMAGE_REPOSITORY=qits",
            "QITS_ARTIFACTS_CLI_PACKAGE=qits-platform-access-cli",
            "QITS_ARTIFACTS_CLI_VERSION=" + PlatformAccessCliBinary.VERSION,
            "QITS_ARTIFACTS_CLI_SHA256=",
            "QITS_WORKSPACES_URL=https://workspaces.qits.example.org",
            "QITS_TOKEN=" + SlotFixtures.TOKEN,
            "QITS_TOKEN_SUBJECT=" + SlotFixtures.SUBJECT,
            "QITS_MAVEN_AUTH_USR=" + SlotFixtures.SUBJECT,
            "QITS_MAVEN_AUTH_PSW=" + SlotFixtures.TOKEN,
            "GIT_CONFIG_GLOBAL=/tmp/qits-gitconfig",
            "QITS_PUBLISH_TOKEN_COMMAND=/tmp/qits-publish-token",
            "DOCKER_CONFIG=/tmp/qits-ci-registry-auth",
            "QITS_CI_REGISTRY_AUTH_CONFIG={\"auths\":{\"registry.qits.example.org\":{\"auth\":\""
                + AUTH
                + "\"},\"mirror.qits.example.org\":{\"auth\":\""
                + AUTH
                + "\"}}}",
            "QITS_EVENT_ID=0b5f3c1e-0000-4000-8000-000000000001",
            "QITS_EVENT_NAME=MaintenanceBump",
            "QITS_EVENT_OCCURRED_AT=2026-09-12T10:00:00Z",
            "QITS_EVENT_PAYLOAD={\"branch\":\"maintenance/dependencies\"}",
            "QITS_VERSION=",
            "QITS_CI_BOOTSTRAP=" + CiSlotSettings.BOOTSTRAP),
        SlotFixtures.entries(spec.env()));
  }

  /**
   * qits-1809: the version the bootstrap keys the target's daemon cache by is the one the binary
   * url ends with, read off the same path, so a cached binary is always the one the run pinned.
   */
  @Test
  void theDaemonVersionIsTheOneTheBinaryUrlEndsWith() {
    Map<String, String> env = SlotFixtures.compose().env();
    assertEquals("2026.927.1", env.get("QITS_CI_DAEMON_VERSION"));
    assertTrue(
        env.get("QITS_CI_DAEMON_BINARY_URL").endsWith("/" + env.get("QITS_CI_DAEMON_VERSION")));
    assertEquals(
        "2026.1.2",
        CiSlotSpecs.daemonVersionOf(SlotFixtures.shippedSettings().resolveBinaryUrl("2026.1.2")));
    assertEquals("", CiSlotSpecs.daemonVersionOf(null));
  }

  // --- the cached binaries' digests (qits-3425) ---------------------------------------------------

  private static final String DAEMON_HEX = "d".repeat(64);

  private static final String CLI_HEX = "c".repeat(64);

  /**
   * Each digest rides directly after the version it is the digest of, so the bootstrap reads a
   * pair; unresolved, the key is still sent, empty (the whole-spec case above).
   */
  @Test
  void eachDigestRidesDirectlyAfterItsVersion() {
    List<String> lines =
        SlotFixtures.entries(
            CiSlotSpecs.compose(
                    SlotFixtures.shippedSettings().settings(),
                    SlotFixtures.plane(),
                    SlotFixtures.sampleRun(),
                    SlotFixtures.token(),
                    java.util.Optional.empty(),
                    new CiSlotSpecs.Digests(DAEMON_HEX, CLI_HEX))
                .env());
    int daemon = lines.indexOf("QITS_CI_DAEMON_VERSION=2026.927.1");
    assertEquals("QITS_CI_DAEMON_SHA256=" + DAEMON_HEX, lines.get(daemon + 1));
    int cli = lines.indexOf("QITS_ARTIFACTS_CLI_VERSION=" + PlatformAccessCliBinary.VERSION);
    assertEquals("QITS_ARTIFACTS_CLI_SHA256=" + CLI_HEX, lines.get(cli + 1));

    Map<String, String> unresolved = SlotFixtures.compose().env();
    assertEquals("", unresolved.get("QITS_CI_DAEMON_SHA256"));
    assertEquals("", unresolved.get("QITS_ARTIFACTS_CLI_SHA256"));
  }

  /**
   * The digest sent is the one of the version sent, overrides included: the daemon is looked up at
   * the version its binary path ends with, the CLI under its package at the override.
   */
  @Test
  void theDigestsAreLookedUpAtTheVersionsTheLeaseIsSentOverridesIncluded() {
    CiSlotSettings settings = SlotFixtures.shippedSettings();
    settings.pins = new eu.wohlben.qits.ci.control.CiDaemonPins();
    settings.pins.versionOverride = java.util.Optional.of("2026.1111.1");
    settings.artifactsCliVersionOverride = java.util.Optional.of("2026.1112.2");
    CiSlotSpecs.LeaseRun sample = SlotFixtures.sampleRun();
    CiSlotSpecs.LeaseRun run =
        new CiSlotSpecs.LeaseRun(
            sample.runId(),
            sample.repo(),
            sample.branch(),
            sample.sha(),
            sample.daemonId(),
            settings.resolveBinaryUrl(settings.daemonVersion()),
            sample.image(),
            sample.env());
    List<String> asked = new java.util.ArrayList<>();
    eu.wohlben.qits.ci.control.CiDaemonDigests port =
        (name, version) -> {
          asked.add(name + "/" + version);
          return java.util.Optional.of(
              name.equals("qits-ci-daemon") && version.equals("2026.1111.1")
                  ? DAEMON_HEX
                  : name.equals("qits-platform-access-cli") && version.equals("2026.1112.2")
                      ? CLI_HEX
                      : "0".repeat(64));
        };

    CiSlotSpecs.Digests digests = CiLeases.digestsFor(port, settings.settings(), run);
    Map<String, String> env =
        CiSlotSpecs.compose(
                settings.settings(),
                SlotFixtures.plane(),
                run,
                SlotFixtures.token(),
                java.util.Optional.empty(),
                digests)
            .env();

    assertEquals(List.of("qits-ci-daemon/2026.1111.1", "qits-platform-access-cli/2026.1112.2"), asked);
    assertEquals("2026.1111.1", env.get("QITS_CI_DAEMON_VERSION"));
    assertEquals(DAEMON_HEX, env.get("QITS_CI_DAEMON_SHA256"));
    assertEquals("2026.1112.2", env.get("QITS_ARTIFACTS_CLI_VERSION"));
    assertEquals(CLI_HEX, env.get("QITS_ARTIFACTS_CLI_SHA256"));
  }

  /** The CLI's off state asks nothing for it, and a lookup that fails costs only its digest. */
  @Test
  void anOffCliAsksNothingAndAFailedLookupIsAnEmptyDigest() {
    CiSlotSettings settings = SlotFixtures.shippedSettings();
    settings.artifactsCliPackage = "  ";
    List<String> asked = new java.util.ArrayList<>();
    CiSlotSpecs.Digests digests =
        CiLeases.digestsFor(
            (name, version) -> {
              asked.add(name);
              throw new IllegalStateException("a port that broke its contract");
            },
            settings.settings(),
            SlotFixtures.sampleRun());
    assertEquals(List.of("qits-ci-daemon"), asked);
    assertEquals(CiSlotSpecs.Digests.NONE, digests);

    assertEquals(
        new CiSlotSpecs.Digests("", ""),
        CiLeases.digestsFor(
            (name, version) -> java.util.Optional.empty(),
            SlotFixtures.shippedSettings().settings(),
            SlotFixtures.sampleRun()));
  }

  @Test
  void theDigestsAreNotRunScoped() {
    CiSlotSpecs.LeaseRun run = SlotFixtures.sampleRun();
    Map<String, String> runEnv =
        CiSlotSpecs.runEnv(
            SlotFixtures.plane(), run.runId(), run.branch(), run.sha(), SlotFixtures.token());
    assertFalse(runEnv.containsKey("QITS_CI_DAEMON_SHA256"));
    assertFalse(runEnv.containsKey("QITS_ARTIFACTS_CLI_SHA256"));
  }

  @Test
  void theSlotsCommandRidesTheSpecAsQitsCiBootstrapAndThePolicyKeysDoNot() {
    Map<String, String> env = SlotFixtures.compose().env();
    // The ci-slot image's entrypoint runs `/bin/sh -c "$QITS_CI_BOOTSTRAP"`: the lease spec has
    // no entrypoint field, so the command is a variable, and it is exactly the shipped text.
    assertEquals("QITS_CI_BOOTSTRAP", CiSlotSettings.BOOTSTRAP_ENV);
    assertEquals(CiSlotSettings.BOOTSTRAP, env.get("QITS_CI_BOOTSTRAP"));
    for (String policy : List.of("HOME", "CLAUDE_CONFIG_DIR", "BUILDKIT_HOST")) {
      assertFalse(env.containsKey(policy), "the spec carries " + policy);
    }
  }

  @Test
  void theSpecCarriesNothingPerStepAndNothingTheSlotsPolicyOwns() {
    Map<String, String> env = SlotFixtures.compose().env();
    // The step index travels in each RunStep (stepEnv): one lease runs every step.
    assertFalse(env.containsKey("QITS_CI_STEP_INDEX"));
    // qits-system refuses these and the runner owns them: the build plane, and the home.
    for (String policy : List.of("BUILDKIT_HOST", "HOME", "CLAUDE_CONFIG_DIR")) {
      assertFalse(env.containsKey(policy), "the spec carries " + policy);
    }
    // No docker socket vocabulary: a slot has none.
    assertFalse(env.containsKey("DOCKER_BUILDKIT"));
    assertFalse(env.containsKey("BUILDX_NO_DEFAULT_ATTESTATIONS"));
    // And nothing of the deleted internal plane (qits-515). The bootstrap is code, not an address.
    env.forEach(
        (key, value) -> {
          if (key.equals(CiSlotSettings.BOOTSTRAP_ENV)) {
            return;
          }
          assertFalse(key.startsWith("QITS_GIT_AUTH_"), key);
          assertFalse(key.startsWith("QITS_COMMISSIONED_CLIENT"), key);
          assertFalse(value.contains("-qits-"), key + " names a qits-net alias: " + value);
          assertFalse(value.contains("http://"), key + " is not TLS through the edge: " + value);
        });
  }

  @Test
  void aRunScopedExtraNeverShadowsAPolicyKey() {
    CiSlotSpecs.LeaseRun sample = SlotFixtures.sampleRun();
    CiSlotSpecs.LeaseRun hostile =
        new CiSlotSpecs.LeaseRun(
            sample.runId(),
            sample.repo(),
            sample.branch(),
            sample.sha(),
            sample.daemonId(),
            sample.daemonBinaryPath(),
            sample.image(),
            Map.of(
                "BUILDKIT_HOST", "tcp://elsewhere:1234",
                "HOME", "/root",
                "QITS_CI_BOOTSTRAP", "echo owned",
                "QITS_EVENT_NAME", "E"));
    Map<String, String> env =
        CiSlotSpecs.compose(
                SlotFixtures.shippedSettings().settings(),
                SlotFixtures.plane(),
                hostile,
                SlotFixtures.token())
            .env();
    assertFalse(env.containsKey("BUILDKIT_HOST"));
    assertFalse(env.containsKey("HOME"));
    assertEquals(CiSlotSettings.BOOTSTRAP, env.get("QITS_CI_BOOTSTRAP"), "the command is ours");
    assertEquals("E", env.get("QITS_EVENT_NAME"));
  }

  // --- the platform's trust bundle (epic qits-2524, "anchor delivery") --------------------------

  /**
   * {@code QITS_TRUST_ANCHORS} rides the env only when the caller's {@code
   * TrustAnchors.envEntry()} answered one — never on the strength of the library being wired up —
   * and the plain four-argument {@link CiSlotSpecs#compose} every other fixture here uses is
   * exactly that absent case.
   */
  @Test
  void theEnvCarriesTrustAnchorsOnlyWhenTheCallersBundleIsPresent() {
    Map<String, String> noBundle =
        CiSlotSpecs.compose(
                SlotFixtures.shippedSettings().settings(),
                SlotFixtures.plane(),
                SlotFixtures.sampleRun(),
                SlotFixtures.token(),
                java.util.Optional.empty())
            .env();
    assertFalse(noBundle.containsKey("QITS_TRUST_ANCHORS"), noBundle.toString());
    assertFalse(
        SlotFixtures.compose().env().containsKey("QITS_TRUST_ANCHORS"),
        "the four-argument overload is the no-bundle case");

    Map<String, String> withBundle =
        CiSlotSpecs.compose(
                SlotFixtures.shippedSettings().settings(),
                SlotFixtures.plane(),
                SlotFixtures.sampleRun(),
                SlotFixtures.token(),
                java.util.Optional.of(Map.entry("QITS_TRUST_ANCHORS", "the-pem-bundle")))
            .env();
    assertEquals("the-pem-bundle", withBundle.get("QITS_TRUST_ANCHORS"));
  }

  /**
   * The no-roll rule, at the pure-function level: {@link CiSlotSpecs#runEnv}/{@link
   * CiSlotSpecs#continueEnv} are what a {@code Continue} carries to a held slot's daemon for its
   * NEXT run, over the socket of a container already running — and they carry no entry for the
   * anchors, so nothing a later run sends can ever add, change or remove what the container's own
   * env started with. A changed bundle only ever reaches the next lease {@link CiSlotSpecs#compose}
   * composes, which is the one spec a brand-new {@code POST /system/api/leases} ever sends.
   */
  @Test
  void theRunScopedEnvironmentNeverCarriesTheTrustAnchors() {
    CiSlotSpecs.LeaseRun run = SlotFixtures.sampleRun();
    assertFalse(
        CiSlotSpecs.runEnv(SlotFixtures.plane(), run.runId(), run.branch(), run.sha(), SlotFixtures.token())
            .containsKey("QITS_TRUST_ANCHORS"));
    assertFalse(
        CiSlotSpecs.continueEnv(
                SlotFixtures.plane(),
                run.runId(),
                run.branch(),
                run.sha(),
                SlotFixtures.token(),
                run.env())
            .containsKey("QITS_TRUST_ANCHORS"));
  }

  @Test
  void theTokenReachesTheLeaseInExactlyTheFormsItIsSpentIn() {
    SystemLeases.LeaseSpec spec = SlotFixtures.compose();
    List<String> carrying =
        spec.env().entrySet().stream()
            .filter(entry -> entry.getValue().contains(SlotFixtures.TOKEN))
            .map(Map.Entry::getKey)
            .toList();
    assertEquals(List.of("QITS_TOKEN", "QITS_MAVEN_AUTH_PSW"), carrying);
    assertTrue(spec.env().get("QITS_CI_REGISTRY_AUTH_CONFIG").contains(AUTH));
    assertFalse(spec.toString().contains(SlotFixtures.TOKEN), "a logged spec carries no token");
    assertFalse(spec.image().contains(SlotFixtures.TOKEN));
    assertFalse(CiSlotSettings.BOOTSTRAP.contains(SlotFixtures.TOKEN));
  }

  @Test
  void aLeaseIsNeverComposedWithoutItsRunsToken() {
    assertThrows(
        NullPointerException.class,
        () ->
            CiSlotSpecs.compose(
                SlotFixtures.shippedSettings().settings(),
                SlotFixtures.plane(),
                SlotFixtures.sampleRun(),
                null));
  }

  @Test
  void theRunScopedEnvironmentIsExactlyTheRunScopedSubsetOfTheSpec() {
    // A Continue (epic qits-732) carries runEnv to a held slot's daemon; compose reads the same map.
    Map<String, String> spec = SlotFixtures.compose().env();
    CiSlotSpecs.LeaseRun run = SlotFixtures.sampleRun();
    Map<String, String> runEnv =
        CiSlotSpecs.runEnv(
            SlotFixtures.plane(), run.runId(), run.branch(), run.sha(), SlotFixtures.token());

    assertEquals(CiSlotSpecs.RUN_SCOPED_KEYS, java.util.List.copyOf(runEnv.keySet()));
    for (Map.Entry<String, String> entry : runEnv.entrySet()) {
      assertEquals(spec.get(entry.getKey()), entry.getValue(), entry.getKey());
    }
  }

  @Test
  void aStepsOwnEnvironmentIsItsIndexAndTheBuilderWaitMax() {
    assertEquals(
        Map.of("QITS_CI_STEP_INDEX", "2", "QITS_CI_BUILDER_WAIT_MAX_SECONDS", "3600"),
        CiSlotSpecs.stepEnv(2, 3600));
  }

  @Test
  void anIdAddressedRunFetchesById() {
    assertEquals(
        "https://githost.qits.example.org/git/5ca0e7e9-repo",
        CiSlotSpecs.cloneUrl("https://githost.qits.example.org/", CiRepoRef.of("5ca0e7e9-repo")));
  }

  // qits-1836: a release-request automation run is RECORDED at main's head but its worktree — and
  // the submodules the daemon materialises from that commit's .gitmodules — is prepared at the fold.

  private static final String MAIN_HEAD = "cafebabecafebabecafebabecafebabecafebabe";

  private static final String FOLD = "0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f";

  private static CiSlotSpecs.LeaseRun runOf(String eventName, String payload) {
    CiSlotSpecs.LeaseRun sample = SlotFixtures.sampleRun();
    return new CiSlotSpecs.LeaseRun(
        sample.runId(),
        sample.repo(),
        "main",
        MAIN_HEAD,
        sample.daemonId(),
        sample.daemonBinaryPath(),
        sample.image(),
        Map.of(
            "QITS_EVENT_ID", "0b5f3c1e-0000-4000-8000-000000000002",
            "QITS_EVENT_NAME", eventName,
            "QITS_EVENT_OCCURRED_AT", "2026-11-03T10:00:00Z",
            "QITS_EVENT_PAYLOAD", payload,
            "QITS_VERSION", ""));
  }

  private static String automationPayload(String foldSha) {
    return "{\"kind\":\"estate-pins\",\"branch\":\"maintenance/automations/estate-pins/x\","
        + "\"baseRef\":\"release/42\","
        + (foldSha == null ? "" : "\"foldSha\":\"" + foldSha + "\",")
        + "\"commitPaths\":[\"components\"]}";
  }

  private static Map<String, String> leaseEnv(CiSlotSpecs.LeaseRun run) {
    return CiSlotSpecs.compose(
            SlotFixtures.shippedSettings().settings(),
            SlotFixtures.plane(),
            run,
            SlotFixtures.token())
        .env();
  }

  private static Map<String, String> continueEnv(CiSlotSpecs.LeaseRun run) {
    return CiSlotSpecs.continueEnv(
        SlotFixtures.plane(),
        run.runId(),
        run.branch(),
        run.sha(),
        SlotFixtures.token(),
        run.env());
  }

  @Test
  void anAutomationRunsWorktreeIsTheFoldWhileTheRunStaysRecordedAtMainsHead() {
    CiSlotSpecs.LeaseRun run = runOf("ReleaseRequestAutomation", automationPayload(FOLD));

    assertEquals(FOLD, leaseEnv(run).get("QITS_CI_SHA"), "the lease prepares the fold");
    assertEquals(FOLD, continueEnv(run).get("QITS_CI_SHA"), "and so does a Continue");
    assertEquals("main", leaseEnv(run).get("QITS_CI_BRANCH"));
    assertEquals(MAIN_HEAD, run.sha(), "the recorded sha is untouched");

    String sha256Fold = "ab".repeat(32);
    CiSlotSpecs.LeaseRun sha256Run =
        runOf("ReleaseRequestAutomation", automationPayload(sha256Fold));
    assertEquals(sha256Fold, leaseEnv(sha256Run).get("QITS_CI_SHA"), "a sha-256 fold is one too");
  }

  @Test
  void aRunOfAnyOtherEventPreparesItsOwnSha() {
    CiSlotSpecs.LeaseRun run = runOf("ReleaseRequestChanged", automationPayload(FOLD));

    assertEquals(MAIN_HEAD, leaseEnv(run).get("QITS_CI_SHA"), "a foldSha elsewhere is not ours");
    assertEquals(MAIN_HEAD, continueEnv(run).get("QITS_CI_SHA"));
    assertEquals(
        "cafebabecafebabecafebabecafebabecafebabe",
        SlotFixtures.compose().env().get("QITS_CI_SHA"));
    assertEquals(MAIN_HEAD, CiSlotSpecs.worktreeSha(MAIN_HEAD, Map.of()));
    assertEquals(MAIN_HEAD, CiSlotSpecs.worktreeSha(MAIN_HEAD, null));
  }

  @Test
  void anAutomationPayloadWithNoPlausibleFoldShaKeepsTheRunsOwnSha() {
    for (String payload :
        List.of(
            automationPayload(null),
            automationPayload(""),
            automationPayload("0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F0F"),
            automationPayload("0f0f0f0"),
            automationPayload("0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0"),
            automationPayload("--upload-pack=x0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f0f"),
            "{\"foldSha\":42}",
            "{\"foldSha\":[\"" + FOLD + "\"]}",
            "not json",
            "",
            "null")) {
      CiSlotSpecs.LeaseRun run = runOf("ReleaseRequestAutomation", payload);
      assertEquals(MAIN_HEAD, leaseEnv(run).get("QITS_CI_SHA"), payload);
      assertEquals(MAIN_HEAD, continueEnv(run).get("QITS_CI_SHA"), payload);
    }
  }
}
