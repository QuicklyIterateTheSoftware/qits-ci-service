package eu.wohlben.qits.ci.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link CiAutomationComposer}: what a kind file may declare, and what the composed step really does
 * with a payload. The second half runs the composed prelude and postlude under {@code bash} and
 * {@code sh} against a scratch origin, with a kind script standing in for a regeneration.
 *
 * <p>Plain JUnit: the composer is pure, and the behavioural cases need only git and jq.
 */
public class CiAutomationComposerTest {

  private static final String PATH =
      "ci/src/main/resources/platform-pipelines/automations/test-kind.yml";

  private static final String MINIMAL =
      """
      image: qits/build-images/node-browser-base:latest
      timeout-seconds: 600
      script: |
        echo regenerate
      """;

  // --- the kind file ---------------------------------------------------------------------------

  @Test
  public void anUnknownKeyIsAnErrorNamingTheFile() {
    CiConfigException error =
        assertThrows(
            CiConfigException.class,
            () -> CiAutomationComposer.compose("test-kind", PATH, MINIMAL + "event: Other\n"));
    assertTrue(error.getMessage().startsWith(PATH + ": "), error.getMessage());
    assertTrue(error.getMessage().contains("[event]"), error.getMessage());
  }

  @Test
  public void aKindDeclaredInsideTheFileIsAnUnknownKey() {
    CiConfigException error =
        assertThrows(
            CiConfigException.class,
            () -> CiAutomationComposer.compose("test-kind", PATH, MINIMAL + "kind: test-kind\n"));
    assertTrue(error.getMessage().contains("[kind]"), error.getMessage());
  }

  @Test
  public void aKindThatIsNotTheFilesNameIsAnErrorNamingTheFile() {
    CiConfigException error =
        assertThrows(
            CiConfigException.class,
            () -> CiAutomationComposer.compose("entity-diagram", PATH, MINIMAL));
    assertTrue(error.getMessage().startsWith(PATH + ": "), error.getMessage());
    assertTrue(error.getMessage().contains("'entity-diagram'"), error.getMessage());
  }

  @Test
  public void anImplausibleKindIsAnErrorNamingTheFile() {
    String path = "ci/src/main/resources/platform-pipelines/automations/Test_Kind.yml";
    CiConfigException error =
        assertThrows(
            CiConfigException.class, () -> CiAutomationComposer.compose("Test_Kind", path, MINIMAL));
    assertTrue(error.getMessage().startsWith(path + ": "), error.getMessage());
  }

  @Test
  public void eachDeclaredValueIsRequiredAndTyped() {
    for (String broken :
        List.of(
            "image: x\nscript: echo\n",
            "image: x\ntimeout-seconds: 600\n",
            "image: x\ntimeout-seconds: 0\nscript: echo\n",
            "image: x\ntimeout-seconds: soon\nscript: echo\n",
            "",
            "- a list\n")) {
      CiConfigException error =
          assertThrows(
              CiConfigException.class,
              () -> CiAutomationComposer.compose("test-kind", PATH, broken),
              broken);
      assertTrue(error.getMessage().startsWith(PATH + ": "), error.getMessage());
    }
  }

  @Test
  public void aScriptCarryingTheHeredocDelimiterIsRefused() {
    String content =
        "image: x\ntimeout-seconds: 600\nscript: |\n  echo a\n  "
            + CiAutomationComposer.HEREDOC_DELIMITER
            + "\n  echo b\n";
    assertThrows(
        CiConfigException.class, () -> CiAutomationComposer.compose("test-kind", PATH, content));
  }

  @Test
  public void theComposedDocumentIsAPlatformTriggerOnTheKind() {
    String composed = CiAutomationComposer.compose("test-kind", PATH, MINIMAL);
    CiEventTrigger trigger = new CiEventTriggerParser().parse(PATH, composed);
    assertEquals(CiAutomationComposer.EVENT, trigger.eventName());
    assertEquals(null, trigger.checkout());
    assertTrue(composed.contains("when:\n  - kind: { exact: 'test-kind' }\n"), composed);
    assertEquals(1, trigger.pipeline().steps().size());
    assertEquals(600, trigger.pipeline().steps().get(0).timeoutSeconds());
    assertEquals(null, trigger.pipeline().steps().get(0).image(), "a kind's image is ignored");
    // qits-757: the one step is named after its kind — the label the run's step tile shows.
    assertTrue(composed.contains("steps:\n  - name: 'test-kind'\n    timeout-seconds: 600\n"), composed);
    assertEquals("test-kind", trigger.pipeline().steps().get(0).name());
  }

  // --- qits-cli ----------------------------------------------------------------------------------

  private static final String IMAGE = "qits/build-images/node-browser-base:latest";

  /** The block a {@code qits-cli: true} kind gets: the shared emitter, in its automation form. */
  private static String automationFetch() {
    StringBuilder fetch = new StringBuilder();
    CiReleaseComposer.cliFetch(fetch, IMAGE, CiReleaseComposer.CliFetch.AUTOMATION);
    return fetch.toString();
  }

  @Test
  public void qitsCliTrueAddsTheSharedFetchBeforeTheScript() {
    String without = CiAutomationComposer.compose("test-kind", PATH, MINIMAL);
    String with = CiAutomationComposer.compose("test-kind", PATH, MINIMAL + "qits-cli: true\n");
    assertFalse(without.contains(CiReleaseComposer.CLI_DOWNLOAD_BASE), without);
    assertTrue(with.contains(CiReleaseComposer.CLI_DOWNLOAD_BASE), with);

    String fetch = automationFetch();
    String step = CiAutomationComposer.step("test-kind", IMAGE, "echo regenerate\n", true);
    assertTrue(step.contains(fetch), "the shared emitter's block, verbatim");
    assertTrue(
        step.indexOf(fetch) > step.indexOf("git checkout -q --detach FETCH_HEAD"),
        "fetched into the fold's step, after the prelude");
    assertTrue(
        step.indexOf(fetch) < step.indexOf("cat > " + CiAutomationComposer.KIND_SCRIPT),
        "on PATH before the kind's script runs");
    // The fetch is the ONLY difference the key makes.
    assertEquals(
        CiAutomationComposer.step("test-kind", IMAGE, "echo regenerate\n", false),
        step.replace(
            "# --- the qits CLI, pinned, on PATH: this kind declares qits-cli: true ---\n" + fetch,
            ""));
  }

  @Test
  public void theAutomationFetchIsTheReleaseDownloadMadeHard() {
    String fetch = automationFetch();
    StringBuilder release = new StringBuilder();
    CiReleaseComposer.cliFetch(release, IMAGE, CiReleaseComposer.CliFetch.RELEASE);
    // One store, one pinned address, one bearer source, one destination — the release prelude's.
    String url =
        "\""
            + CiReleaseComposer.CLI_DOWNLOAD_BASE
            + "$QITS_ARTIFACTS_CLI_PACKAGE/$QITS_ARTIFACTS_CLI_VERSION\"";
    for (String shared :
        List.of(
            url,
            " -o " + CiReleaseComposer.CLI_DIR + "/qits \"",
            "sha256sum < " + CiReleaseComposer.CLI_DIR + "/qits",
            "Authorization: Bearer $QITS_TOKEN")) {
      assertTrue(release.toString().contains(shared), "release: " + shared);
      assertTrue(fetch.contains(shared), "automation: " + shared);
    }
    // Hard: the package is demanded, and every failure ends the step naming what it died of.
    assertTrue(fetch.startsWith("if [ -z \"${QITS_ARTIFACTS_CLI_PACKAGE:-}\" ]; then\n"), fetch);
    assertTrue(fetch.contains("the qits CLI could not be fetched"), fetch);
    assertTrue(fetch.endsWith("PATH=\"" + CiReleaseComposer.CLI_DIR + ":$PATH\"\nexport PATH\n"));
    assertFalse(fetch.contains("set --"), "the postlude's positional list is its own");
  }

  @Test
  public void anyQitsCliValueButTrueIsABootErrorNamingTheFile() {
    for (String value : List.of("false", "yes please", "'true'", "1", "", "[true]")) {
      CiConfigException error =
          assertThrows(
              CiConfigException.class,
              () -> CiAutomationComposer.compose("test-kind", PATH, MINIMAL + "qits-cli: " + value + "\n"),
              value);
      assertTrue(error.getMessage().startsWith(PATH + ": "), error.getMessage());
      assertTrue(error.getMessage().contains("'qits-cli'"), error.getMessage());
    }
  }

  @Test
  public void theScreenshotBaselinesKindIsComposedByteIdenticallyToBefore() throws Exception {
    // composed/automation-screenshot-baselines.yml is the composition from before qits-cli: the
    // key is additive, so a kind that does not set it must not move by a byte. It moved four
    // times since, on purpose: qits-1253 put git_net into every kind's platform prelude and
    // postlude, qits-1687 named the fold on every ending and added the outside-paths report,
    // qits-1563 moved every file the step writes into a mktemp directory of the run's own, and
    // qits-2512 told a push the git host refused by HTTP status apart from a genuine ref
    // rejection, so the postlude no longer blames the fold for the host's own refusal. The kind
    // file's own install moved with qits-3004 (the lease's npm read urls) and qits-3294 (npm's
    // replace-registry-host while those urls name the node mirror). And once
    // more with qits-3013, when the kind itself took `qits-cli: true` (the CLI fetch in the
    // prelude) and the guarded `qits artifacts baselines` pull and push for a repository with
    // `.baselines/`: the golden is now the composition WITH the key, held byte for byte. qits-3418
    // dropped the pull and gave the push `--keep-missing`. qits-3425 made the CLI fetch check the
    // shared cache against the step's digest and download straight into place.
    String path = "ci/src/main/resources/platform-pipelines/automations/screenshot-baselines.yml";
    String kindFile = Files.readString(Path.of("..").resolve(path));
    String composed = CiAutomationComposer.compose("screenshot-baselines", path, kindFile);
    try (var in =
        getClass().getClassLoader().getResourceAsStream("composed/automation-screenshot-baselines.yml")) {
      if (in == null) {
        // CiReleaseComposerTest's procedure: a missing golden is written for review, never adopted.
        Path written = Files.createDirectories(Path.of("target", "composed"))
            .resolve("automation-screenshot-baselines.yml");
        Files.writeString(written, composed, StandardCharsets.UTF_8);
        fail("No golden for automation-screenshot-baselines.yml. The composed document was written"
            + " to " + written.toAbsolutePath() + " — read it, and copy it to"
            + " ci/src/test/resources/composed/automation-screenshot-baselines.yml");
      }
      assertEquals(new String(in.readAllBytes(), StandardCharsets.UTF_8), composed);
    }
  }

  // --- user (qits-1516) ---------------------------------------------------------------------------

  @Test
  public void aUserBecomesTheComposedStepsUserAndNothingElseMoves() {
    String without = CiAutomationComposer.compose("test-kind", PATH, MINIMAL);
    String with = CiAutomationComposer.compose("test-kind", PATH, MINIMAL + "user: build\n");
    assertEquals(
        without.replace(
            "    timeout-seconds: 600\n", "    user: build\n    timeout-seconds: 600\n"),
        with);
    CiEventTrigger trigger = new CiEventTriggerParser().parse(PATH, with);
    assertEquals("build", trigger.pipeline().steps().get(0).user());
    assertEquals(
        "",
        new CiEventTriggerParser().parse(PATH, without).pipeline().steps().get(0).user(),
        "a kind without the key runs as the image's user");
  }

  @Test
  public void anImplausibleUserIsABootErrorNamingTheFile() {
    for (String value : List.of("Build", "-u", "build:root", "''", "1001", "[build]")) {
      CiConfigException error =
          assertThrows(
              CiConfigException.class,
              () -> CiAutomationComposer.compose("test-kind", PATH, MINIMAL + "user: " + value + "\n"),
              value);
      assertTrue(error.getMessage().startsWith(PATH + ": "), error.getMessage());
      assertTrue(error.getMessage().contains("'user'"), error.getMessage());
    }
  }

  // --- build (qits-1377) --------------------------------------------------------------------------

  /** The block a slot step's {@code build: true} gets: the shared emitter's text. */
  private static String buildEnvironment() {
    StringBuilder text = new StringBuilder();
    CiReleaseComposer.buildEnvironment(text, true, false);
    return text.toString();
  }

  @Test
  public void buildTrueIsTheSlotStepsBuildModeAndNothingElseMoves() {
    String without = CiAutomationComposer.compose("test-kind", PATH, MINIMAL);
    String with = CiAutomationComposer.compose("test-kind", PATH, MINIMAL + "build: true\n");

    // The runner is told, as it is for a slot step.
    assertTrue(new CiEventTriggerParser().parse(PATH, with).pipeline().steps().get(0).build());
    assertFalse(new CiEventTriggerParser().parse(PATH, without).pipeline().steps().get(0).build());

    // The prelude carries the slot step's own text, verbatim: the builder demanded and the run's
    // credential written for a buildctl --secret, after the fold is checked out and before the
    // kind's script runs.
    String env = buildEnvironment();
    assertTrue(env.contains("${BUILDKIT_HOST:?"), env);
    assertTrue(env.contains("/tmp/qits-client-id"), env);
    assertTrue(env.contains("/tmp/qits-client-secret"), env);
    String step = CiAutomationComposer.step("test-kind", IMAGE, "echo regenerate\n", false, null, true);
    assertTrue(step.contains(env), step);
    assertTrue(
        step.indexOf(env) > step.indexOf("git checkout -q --detach FETCH_HEAD"), "after the fold");
    assertTrue(
        step.indexOf(env) < step.indexOf("cat > " + CiAutomationComposer.KIND_SCRIPT),
        "before the kind's script");

    // That block and the step's key are the ONLY difference the key makes.
    String marker = "# --- the platform builder: this kind declares build: true ---\n";
    assertEquals(
        CiAutomationComposer.step("test-kind", IMAGE, "echo regenerate\n", false, null),
        step.replace(marker + env, ""));
    String indented = ("\n" + marker + env).replace("\n", "\n      ").substring(1);
    indented = indented.substring(0, indented.length() - "      ".length());
    assertEquals(without, with.replace("    build: true\n", "").replace(indented, ""));
  }

  @Test
  public void buildTrueWithAUserKeepsBoth() {
    String composed =
        CiAutomationComposer.compose("test-kind", PATH, MINIMAL + "user: build\nbuild: true\n");
    CiPipeline.CiStepDecl step = new CiEventTriggerParser().parse(PATH, composed).pipeline().steps().get(0);
    assertEquals("build", step.user());
    assertTrue(step.build());
  }

  @Test
  public void anyBuildValueButTrueIsABootErrorNamingTheFile() {
    for (String value : List.of("false", "yes please", "'true'", "1", "", "[true]")) {
      CiConfigException error =
          assertThrows(
              CiConfigException.class,
              () -> CiAutomationComposer.compose("test-kind", PATH, MINIMAL + "build: " + value + "\n"),
              value);
      assertTrue(error.getMessage().startsWith(PATH + ": "), error.getMessage());
      assertTrue(error.getMessage().contains("'build'"), error.getMessage());
      assertTrue(error.getMessage().contains("platform builder"), error.getMessage());
    }
  }

  @Test
  public void aBuildKindWithoutABuilderNeverRunsItsScript(@TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir);
    String step =
        CiAutomationComposer.step(
            "test-kind", "test-image", "echo kind-script-ran\n", false, null, true);
    Result run =
        scratch.runStep(
            "bash",
            step.replace("test-kind", scratch.kind),
            scratch.payload(BRANCH, scratch.fold, "\":(glob)out/**\""),
            // Empty is the kill switch, and overrides a builder the host running this suite has.
            Map.of("BUILDKIT_HOST", ""));
    assertNotEquals(0, run.exit, run.output);
    assertTrue(run.output.contains("the platform builder is off or not injected"), run.output);
    assertFalse(run.output.contains("kind-script-ran"), run.output);
  }

  @Test
  public void theCliTapesKindIsABuildKind() throws Exception {
    String path = "ci/src/main/resources/platform-pipelines/automations/cli-tapes.yml";
    String composed =
        CiAutomationComposer.compose("cli-tapes", path, Files.readString(Path.of("..").resolve(path)));
    CiPipeline.CiStepDecl step = new CiEventTriggerParser().parse(path, composed).pipeline().steps().get(0);
    assertTrue(step.build(), composed);
    assertEquals(3600, step.timeoutSeconds());
    assertTrue(composed.contains("  - kind: { exact: 'cli-tapes' }\n"), composed);
    assertTrue(composed.contains("${BUILDKIT_HOST:?"), composed);
  }

  @Test
  public void theEntityExposureKindRunsAsTheBuildUser() throws Exception {
    // qits-1958: one test of the suite java-service's QA runs as maven-base's build user.
    String path = "ci/src/main/resources/platform-pipelines/automations/entity-exposure.yml";
    String composed =
        CiAutomationComposer.compose(
            "entity-exposure", path, Files.readString(Path.of("..").resolve(path)));
    CiPipeline.CiStepDecl step =
        new CiEventTriggerParser().parse(path, composed).pipeline().steps().get(0);
    assertEquals("build", step.user());
    assertEquals(1800, step.timeoutSeconds());
    assertFalse(step.build(), composed);
    assertTrue(composed.contains("  - kind: { exact: 'entity-exposure' }\n"), composed);
    assertFalse(composed.contains("check-outputs"), composed);
  }

  @Test
  public void theGoldenRecordingsMavenKindIsComposedAsItsFixture() throws Exception {
    // composed/automation-golden-recordings-maven.yml: a packaged kind declaring `user:`, so the
    // line's place in the composed step is held byte for byte.
    String path =
        "ci/src/main/resources/platform-pipelines/automations/golden-recordings-maven.yml";
    String kindFile = Files.readString(Path.of("..").resolve(path));
    try (var in =
        getClass()
            .getClassLoader()
            .getResourceAsStream("composed/automation-golden-recordings-maven.yml")) {
      assertEquals(
          new String(in.readAllBytes(), StandardCharsets.UTF_8),
          CiAutomationComposer.compose("golden-recordings-maven", path, kindFile));
    }
  }

  // --- the composed step, run --------------------------------------------------------------------

  private static final String BRANCH = "maintenance/automations/test-kind/abc";

  private static final String WRITES =
      "mkdir -p out\necho \"generated at $(git rev-parse --short HEAD)\" > out/file.txt\n"
          + "echo stray > stray.txt\n";

  @Test
  public void aRunCommitsOnlyThePayloadsPathsAndPushesPlainly(@TempDir Path dir) throws Exception {
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell));
      Result run = scratch.run(shell, WRITES, scratch.payload(BRANCH, scratch.fold, "\":(glob)out/**\""));

      assertEquals(0, run.exit, shell + ":\n" + run.output);
      String pushed = scratch.originRev("refs/heads/" + BRANCH);
      assertTrue(run.output.contains("pushed " + pushed + " to " + BRANCH), run.output);
      assertEquals(
          "chore(qits-978): update test kind",
          scratch.git(scratch.origin, "log", "-1", "--format=%s", pushed));
      assertEquals(
          "out/file.txt",
          scratch.git(scratch.origin, "diff-tree", "--no-commit-id", "--name-only", "-r", pushed),
          "only the payload's paths are committed");
      assertEquals(scratch.fold, scratch.git(scratch.origin, "rev-parse", pushed + "^"));
    }
  }

  @Test
  public void thePayloadsWorkItemNamesTheCommit(@TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir);
    String payload =
        scratch
            .payload(BRANCH, scratch.fold, "\"out/file.txt\"")
            .replace("}", ",\"workItem\":\"qits-1030\"}");
    Result run = scratch.run("bash", WRITES, payload);

    assertEquals(0, run.exit, run.output);
    assertEquals(
        "chore(qits-1030): update test kind",
        scratch.git(scratch.origin, "log", "-1", "--format=%s", "refs/heads/" + BRANCH));
  }

  @Test
  public void aMultiIdScopeNamesTheCommitAfterItsFirstId(@TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir);
    Files.writeString(scratch.seed.resolve("feature.txt"), "two tickets\n");
    scratch.git(scratch.seed, "add", "feature.txt");
    scratch.commit(scratch.seed, "chore(qits-1, qits-2): fold two tickets at once");
    scratch.git(scratch.seed, "push", "-q", scratch.origin.toString(), "release/abc");
    scratch.fold = scratch.git(scratch.seed, "rev-parse", "HEAD");

    Result run = scratch.run("bash", WRITES, scratch.payload(BRANCH, scratch.fold, "\"out/file.txt\""));

    assertEquals(0, run.exit, run.output);
    // Not qits-978 from the older single-id subject below it: the newest subject names the commit.
    assertEquals(
        "chore(qits-1): update test kind",
        scratch.git(scratch.origin, "log", "-1", "--format=%s", "refs/heads/" + BRANCH));
  }

  @Test
  public void noItemAnywhereFallsBackToThePlatformScopeForAnUntypedKind(@TempDir Path dir)
      throws Exception {
    // qits-706: qits-githost refuses every non-merge subject outside its fixed variants, and a
    // bare `chore: update test kind` fits none of them. Neither the caller's payload nor the
    // fold's own newest 200 subjects name a work item here, so the postlude must fall back to
    // `chore(platform): ...` — the PLATFORM variant — rather than the refused bare form.
    Scratch scratch = new Scratch(dir, "test-kind", null, "fold a source branch, untyped");
    Result run = scratch.run("bash", WRITES, scratch.payload(BRANCH, scratch.fold, "\"out/file.txt\""));

    assertEquals(0, run.exit, run.output);
    assertEquals(
        "chore(platform): update test kind",
        scratch.git(scratch.origin, "log", "-1", "--format=%s", "refs/heads/" + BRANCH));
  }

  @Test
  public void nothingChangedUnderThePathsIsUnchangedAndGreen(@TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir);
    Result run =
        scratch.run("bash", "echo stray > stray.txt\n", scratch.payload(BRANCH, scratch.fold, "\"out/**\""));

    assertEquals(0, run.exit, run.output);
    assertTrue(run.output.contains("unchanged"), run.output);
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BRANCH), "nothing was pushed");
  }

  // --- what a run changed outside its commit paths (qits-1687) ----------------------------------

  @Test
  public void anUnchangedRunReportsAGoldenMasterWrittenOutsideItsCommitPaths(@TempDir Path dir)
      throws Exception {
    // The incident: golden-recordings-maven rewrote a golden master outside its own
    // `:(glob)pacts/*.json` commit path, and the step's whole tail said only "unchanged" - nothing
    // said a file had been touched at all, and nothing named which fold it was built against.
    Scratch scratch = new Scratch(dir);
    Result run =
        scratch.run(
            "bash",
            "mkdir -p golden-masters/qits-projects\necho '{}' > golden-masters/qits-projects/listProjectWork.json\n",
            scratch.payload(BRANCH, scratch.fold, "\":(glob)pacts/*.json\""));

    assertEquals(0, run.exit, run.output);
    String fold12 = scratch.fold.substring(0, 12);
    assertTrue(run.output.contains("unchanged at fold " + fold12 + " (release/abc)"), run.output);
    assertTrue(
        run.output.contains("changed outside the commit paths, not committed by this kind:"),
        run.output);
    assertTrue(
        run.output.contains("  golden-masters/qits-projects/listProjectWork.json"), run.output);
    assertTrue(
        run.output.contains(
            "a stale file there is fixed by a commit on a source branch, not by a re-run of"
                + " test-kind"),
        run.output);
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BRANCH), "nothing was pushed");
  }

  @Test
  public void aPushedRunReportsAndStillPushesWhatItWroteOutsideItsCommitPaths(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir);
    // WRITES changes a commit path (out/file.txt) and a path outside it (stray.txt).
    Result run =
        scratch.run("bash", WRITES, scratch.payload(BRANCH, scratch.fold, "\":(glob)out/**\""));

    assertEquals(0, run.exit, run.output);
    String pushed = scratch.originRev("refs/heads/" + BRANCH);
    String fold12 = scratch.fold.substring(0, 12);
    assertTrue(
        run.output.contains("changed outside the commit paths, not committed by this kind:"),
        run.output);
    assertTrue(run.output.contains("  stray.txt"), run.output);
    assertTrue(
        run.output.contains(
            "pushed " + pushed + " to " + BRANCH + " (fold " + fold12 + " of release/abc)"),
        run.output);
    assertEquals(
        "out/file.txt",
        scratch.git(scratch.origin, "diff-tree", "--no-commit-id", "--name-only", "-r", pushed),
        "stray.txt stayed outside the commit");
  }

  @Test
  public void moreThanTwentyOutsidePathsAreCappedWithACount(@TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir);
    StringBuilder script = new StringBuilder();
    for (int i = 1; i <= 25; i++) {
      script.append("echo x > stray").append(i).append(".txt\n");
    }
    Result run =
        scratch.run("bash", script.toString(), scratch.payload(BRANCH, scratch.fold, "\"out/**\""));

    assertEquals(0, run.exit, run.output);
    assertTrue(run.output.contains("unchanged"), run.output);
    long listed =
        java.util.Arrays.stream(run.output.split("\n")).filter(line -> line.startsWith("  stray")).count();
    assertEquals(20, listed, run.output);
    assertTrue(run.output.contains("  ... and 5 more"), run.output);
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BRANCH), "nothing was pushed");
  }

  @Test
  public void aPlainUnchangedRunWithNothingOutsideHasNoHeader(@TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir);
    Result run = scratch.run("bash", "true\n", scratch.payload(BRANCH, scratch.fold, "\"out/**\""));

    assertEquals(0, run.exit, run.output);
    assertTrue(run.output.contains("unchanged"), run.output);
    assertFalse(run.output.contains("changed outside the commit paths"), run.output);
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BRANCH), "nothing was pushed");
  }

  // --- each run's files are its own (qits-1563) --------------------------------------------------

  /** The rest of the one output line starting {@code prefix}, failing when there is none. */
  private static String lineAfter(String output, String prefix) {
    return java.util.Arrays.stream(output.split("\n"))
        .filter(line -> line.startsWith(prefix))
        .map(line -> line.substring(prefix.length()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no line starting '" + prefix + "':\n" + output));
  }

  @Test
  public void aStepRunInsideTheKindsScriptLeavesTheRunningScriptAlone(@TempDir Path dir)
      throws Exception {
    // The live failure: golden-recordings-maven's ./mvnw test composes and runs steps (this class)
    // while its own composed step is executing the kind's script. With one fixed script path the
    // inner step rewrote the file under the outer bash, which resumed at its old offset in the new
    // text: "/tmp/qits-automation.sh: line 48: syntax error near unexpected token '{'". Here the
    // kind's script runs a whole second composed step and then carries on. The second step goes
    // through the same fence as the first, so a fixed path would be shared by both runs again -
    // what separates them must be the composition, not this test's relocation.
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell));
      // Longer than the outer kind's script, so an outer bash resuming in this text would land in
      // the comments and never reach its own last line.
      StringBuilder nestedScript = new StringBuilder("echo \"nested script: $0\"\n");
      for (int i = 0; i < 40; i++) {
        nestedScript.append("# the nested kind's script, longer than the one that runs it\n");
      }
      Path nested = scratch.root.resolve("nested-step.sh");
      Files.writeString(
          nested,
          scratch.hermetic(
              CiAutomationComposer.step(
                  scratch.kind, "test-image", nestedScript.toString(), false, scratch.commitType)),
          StandardCharsets.UTF_8);
      String outerScript =
          "echo \"outer script: $0\"\n"
              + "\"$NESTED_SHELL\" \"$NESTED_STEP\"\n"
              + "echo after-nested\n";

      Result run =
          scratch.run(
              shell,
              outerScript,
              scratch.payload(BRANCH, scratch.fold, "\"out/**\""),
              false,
              null,
              Map.of("NESTED_SHELL", shell, "NESTED_STEP", nested.toString()));

      assertEquals(0, run.exit, shell + ":\n" + run.output);
      assertTrue(run.output.contains("\nafter-nested\n"), shell + ":\n" + run.output);
      String outer = lineAfter(run.output, "outer script: ");
      String inner = lineAfter(run.output, "nested script: ");
      assertNotEquals(outer, inner, shell + ": two runs shared one script file:\n" + run.output);
      String tmpdir = scratch.root.toAbsolutePath() + "/";
      assertTrue(outer.startsWith(tmpdir), shell + ": under $TMPDIR: " + outer);
      assertTrue(inner.startsWith(tmpdir), shell + ": under $TMPDIR: " + inner);
      assertTrue(run.output.contains("unchanged at fold"), shell + ":\n" + run.output);
    }
  }

  @Test
  public void aFoldThatMovedIsSupersededBeforeStart(@TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir);
    String stale = scratch.fold;
    scratch.advanceFold();
    Result run = scratch.run("bash", WRITES, scratch.payload(BRANCH, stale, "\"out/**\""));

    assertEquals(1, run.exit, run.output);
    assertTrue(run.output.contains("superseded before start"), run.output);
    assertFalse(run.output.contains("generated"), "the kind's script never ran");
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BRANCH));
  }

  @Test
  public void aMissingBackingBranchFailsNamingTheBranchAndTheFold(@TempDir Path dir)
      throws Exception {
    // qits-1167: a fold that equals main's head leaves its backing branch "fully merged", and a
    // merged-branch sweep deleted it. Git's own words name no cause; the prelude's must.
    Scratch scratch = new Scratch(dir);
    scratch.git(scratch.origin, "update-ref", "-d", "refs/heads/release/abc");
    Result run = scratch.run("bash", WRITES, scratch.payload(BRANCH, scratch.fold, "\"out/**\""));

    assertEquals(1, run.exit, run.output);
    assertTrue(
        run.output.contains(
            "the fold's branch is missing: release/abc is not on the git host, so the fold "
                + scratch.fold
                + " cannot be fetched"),
        run.output);
    assertFalse(run.output.contains("generated"), "the kind's script never ran");
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BRANCH));
  }

  @Test
  public void aBranchTheFoldNoLongerContainsIsARejectedPush(@TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir);
    // The branch exists already and is not an ancestor of the fold: a plain push cannot move it.
    String stranger =
        scratch.git(
            scratch.seed,
            "-c", "user.name=t", "-c", "user.email=t@t",
            "commit-tree", "HEAD^{tree}", "-m", "a branch the fold dropped");
    scratch.git(
        scratch.seed, "push", "-q", scratch.origin.toString(), stranger + ":refs/heads/" + BRANCH);
    String before = scratch.originRev("refs/heads/" + BRANCH);
    Result run = scratch.run("bash", WRITES, scratch.payload(BRANCH, scratch.fold, "\"out/**\""));

    assertEquals(1, run.exit, run.output);
    assertTrue(run.output.contains("the fold no longer contains it"), run.output);
    assertEquals(before, scratch.originRev("refs/heads/" + BRANCH), "never forced");
  }

  @Test
  public void aStepExecutedAgainAfterItsPushIsAlreadyPushedAndGreen(@TempDir Path dir)
      throws Exception {
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell));
      String payload = scratch.payload(BRANCH, scratch.fold, "\":(glob)out/**\"");
      Result first = scratch.run(shell, WRITES, payload);
      assertEquals(0, first.exit, shell + ":\n" + first.output);
      String pushed = scratch.originRev("refs/heads/" + BRANCH);

      // The re-dispatched execution commits the same content at another instant: another sha, so
      // its plain push is rejected as non-fast-forward.
      Result again =
          scratch.run(
              shell,
              WRITES,
              payload,
              false,
              null,
              Map.of(
                  "GIT_AUTHOR_DATE", "2001-01-01T00:00:00Z",
                  "GIT_COMMITTER_DATE", "2001-01-01T00:00:00Z"));

      assertEquals(0, again.exit, shell + ":\n" + again.output);
      assertTrue(
          again.output.contains(
              "already pushed: " + BRANCH + " at " + pushed + " carries the same content"),
          again.output);
      assertTrue(again.output.contains("pushed " + pushed + " to " + BRANCH), again.output);
      assertFalse(again.output.contains("the fold no longer contains it"), again.output);
      assertEquals(pushed, scratch.originRev("refs/heads/" + BRANCH), "no second commit");
      assertEquals(scratch.fold, scratch.git(scratch.origin, "rev-parse", pushed + "^"));
    }
  }

  @Test
  public void aBranchOnTheFoldHoldingOtherContentIsStillARejectedPush(@TempDir Path dir)
      throws Exception {
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell));
      String payload = scratch.payload(BRANCH, scratch.fold, "\":(glob)out/**\"");
      // Somebody else's commit on the very same fold, writing the same path differently.
      Result other = scratch.run(shell, "mkdir -p out\necho other > out/file.txt\n", payload);
      assertEquals(0, other.exit, shell + ":\n" + other.output);
      String before = scratch.originRev("refs/heads/" + BRANCH);

      Result run = scratch.run(shell, WRITES, payload);

      assertEquals(1, run.exit, shell + ":\n" + run.output);
      assertTrue(run.output.contains("the fold no longer contains it"), run.output);
      assertFalse(run.output.contains("already pushed"), run.output);
      assertEquals(before, scratch.originRev("refs/heads/" + BRANCH), "never forced");
    }
  }

  // --- a git host having a bad moment (qits-1253) -----------------------------------------------

  @Test
  public void aPushTheGitHostFailedOnceIsRetriedAndPushed(@TempDir Path dir) throws Exception {
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell));
      FlakyGit host = new FlakyGit(scratch.root).fail("push", "1");
      Result run =
          scratch.run(
              shell, WRITES, scratch.payload(BRANCH, scratch.fold, "\"out/**\""), false, null,
              host.env());

      assertEquals(0, run.exit, shell + ":\n" + run.output);
      String pushed = scratch.originRev("refs/heads/" + BRANCH);
      assertTrue(run.output.contains("pushed " + pushed + " to " + BRANCH), run.output);
      assertTrue(run.output.contains(FlakyGit.FAILURE), "git's own words are shown:\n" + run.output);
      assertTrue(run.output.contains("git push: the git host failed (attempt 1 of 3)"), run.output);
      assertEquals(2, host.calls("push"), run.output);
      assertEquals(List.of("2"), host.sleeps());
    }
  }

  @Test
  public void aGitHostThatNeverAnswersThePushIsNamedAndNotARejection(@TempDir Path dir)
      throws Exception {
    // Run 135af4fc: the push met a 503, the already-pushed fetch met it too, and the step blamed the
    // fold. The prelude's fetch is the first; every one after it, and every push, fails.
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell));
      FlakyGit host = new FlakyGit(scratch.root).fail("push", "all").fail("fetch", "2 3 4");
      Result run =
          scratch.run(
              shell, WRITES, scratch.payload(BRANCH, scratch.fold, "\"out/**\""), false, null,
              host.env());

      assertEquals(1, run.exit, shell + ":\n" + run.output);
      assertTrue(
          run.output.contains(
              "the git host did not answer the push to "
                  + BRANCH
                  + " ("
                  + FlakyGit.FAILURE
                  + "); re-run this automation"),
          run.output);
      assertFalse(run.output.contains("the fold no longer contains it"), run.output);
      assertEquals(3, host.calls("push"), run.output);
      assertEquals(4, host.calls("fetch"), "the fold, then the already-pushed check three times");
      assertEquals(List.of("2", "5", "2", "5"), host.sleeps(), "2s then 5s, for each of the two");
      assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BRANCH));
    }
  }

  @Test
  public void aRejectedPushIsAnAnswerAndIsNeverRetried(@TempDir Path dir) throws Exception {
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell));
      String stranger =
          scratch.git(
              scratch.seed,
              "-c", "user.name=t", "-c", "user.email=t@t",
              "commit-tree", "HEAD^{tree}", "-m", "a branch the fold dropped");
      scratch.git(
          scratch.seed, "push", "-q", scratch.origin.toString(), stranger + ":refs/heads/" + BRANCH);
      FlakyGit host = new FlakyGit(scratch.root);
      Result run =
          scratch.run(
              shell, WRITES, scratch.payload(BRANCH, scratch.fold, "\"out/**\""), false, null,
              host.env());

      assertEquals(1, run.exit, shell + ":\n" + run.output);
      assertTrue(run.output.contains("the fold no longer contains it"), run.output);
      assertFalse(run.output.contains("the git host"), run.output);
      assertEquals(1, host.calls("push"), run.output);
      assertEquals(List.of(), host.sleeps());
      assertEquals(stranger, scratch.originRev("refs/heads/" + BRANCH), "never forced");
    }
  }

  @Test
  public void aPushTheGitHostRefusedByHttpStatusIsNamedAndNeverBlamedOnTheFold(@TempDir Path dir)
      throws Exception {
    // qits-2512, run 9f14a7ab: the push met a 413 (the git host's own request-body-size limit),
    // the already-pushed fetch found nothing because nothing was pushed, and the step blamed the
    // fold anyway. A 413 is a 4xx, so git_net_transient already answers "not transient" for it
    // (the comment above it: "a push refused with a 4xx says 'RPC failed' too") and it is never
    // retried — what this fixes is the message once the push is answered.
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell));
      FlakyGit host = new FlakyGit(scratch.root).fail("push", "1", FlakyGit.FAILURE_HTTP_413);
      Result run =
          scratch.run(
              shell, WRITES, scratch.payload(BRANCH, scratch.fold, "\"out/**\""), false, null,
              host.env());

      assertEquals(1, run.exit, shell + ":\n" + run.output);
      assertTrue(
          run.output.contains(
              "the git host refused the push to " + BRANCH + " with HTTP 413; nothing was"
                  + " pushed"),
          run.output);
      assertFalse(run.output.contains("the fold no longer contains it"), run.output);
      assertFalse(run.output.contains("did not answer the push"), run.output);
      assertEquals(1, host.calls("push"), "a 413 is an answer and is never retried");
      assertEquals(List.of(), host.sleeps());
      assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BRANCH), "nothing was pushed");
    }
  }

  @Test
  public void aFoldFetchTheGitHostFailedOnceIsRetriedAndTheRunProceeds(@TempDir Path dir)
      throws Exception {
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell));
      FlakyGit host = new FlakyGit(scratch.root).fail("fetch", "1");
      Result run =
          scratch.run(
              shell, WRITES, scratch.payload(BRANCH, scratch.fold, "\"out/**\""), false, null,
              host.env());

      assertEquals(0, run.exit, shell + ":\n" + run.output);
      assertTrue(run.output.contains("git fetch: the git host failed (attempt 1 of 3)"), run.output);
      String pushed = scratch.originRev("refs/heads/" + BRANCH);
      assertEquals(scratch.fold, scratch.git(scratch.origin, "rev-parse", pushed + "^"));
      assertEquals(2, host.calls("fetch"), run.output);
    }
  }

  @Test
  public void aFoldFetchTheGitHostNeverAnswersIsNotAMissingBranch(@TempDir Path dir)
      throws Exception {
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell));
      FlakyGit host = new FlakyGit(scratch.root).fail("fetch", "all");
      Result run =
          scratch.run(
              shell, WRITES, scratch.payload(BRANCH, scratch.fold, "\"out/**\""), false, null,
              host.env());

      assertEquals(1, run.exit, shell + ":\n" + run.output);
      assertTrue(
          run.output.contains(
              "the git host is unavailable: release/abc could not be fetched for the fold "
                  + scratch.fold
                  + " ("
                  + FlakyGit.FAILURE
                  + "); re-run this automation"),
          run.output);
      assertFalse(run.output.contains("the fold's branch is missing"), run.output);
      assertFalse(run.output.contains("generated"), "the kind's script never ran");
      assertEquals(3, host.calls("fetch"), run.output);
      assertEquals(List.of("2", "5"), host.sleeps());
    }
  }

  @Test
  public void anImplausiblePayloadIsRefusedBeforeAnythingIsFetched(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir);
    String good = scratch.payload(BRANCH, scratch.fold, "\"out/**\"");
    Map<String, String> refusals =
        Map.ofEntries(
            Map.entry("another kind", good.replace("\"kind\":\"test-kind\"", "\"kind\":\"other\"")),
            Map.entry("a kind's case", good.replace("\"kind\":\"test-kind\"", "\"kind\":\"Test\"")),
            Map.entry(
                "another kind's branch",
                good.replace(BRANCH, "maintenance/automations/other/abc")),
            Map.entry("the baselines branch", good.replace(BRANCH, "maintenance/baselines/abc")),
            Map.entry("main", good.replace(BRANCH, "main")),
            Map.entry("a dotted ref", good.replace(BRANCH, BRANCH + "/../../main")),
            Map.entry("a bare prefix", good.replace(BRANCH, "maintenance/automations/test-kind/")),
            Map.entry("a base outside release/", good.replace("release/abc", "main")),
            Map.entry("a short sha", good.replace(scratch.fold, scratch.fold.substring(0, 12))),
            Map.entry("an upper-case sha", good.replace(scratch.fold, scratch.fold.toUpperCase())),
            Map.entry("a bad work item", good.replace("}", ",\"workItem\":\"a b\"}")),
            Map.entry("a numeric work item", good.replace("}", ",\"workItem\":42}")),
            Map.entry("no paths", good.replace("[\"out/**\"]", "[]")),
            Map.entry("paths not a list", good.replace("[\"out/**\"]", "\"out/**\"")),
            Map.entry("an absolute path", good.replace("out/**", "/etc/passwd")),
            Map.entry("a climbing path", good.replace("out/**", ":(glob)../x")),
            Map.entry("other pathspec magic", good.replace("out/**", ":(top)out")),
            Map.entry("a flag as a path", good.replace("out/**", "-A")),
            Map.entry("a path with a space", good.replace("out/**", "out dir")));
    for (Map.Entry<String, String> refusal : refusals.entrySet()) {
      Result run = scratch.run("bash", WRITES, refusal.getValue());
      assertEquals(1, run.exit, refusal.getKey() + ":\n" + run.output);
      assertTrue(
          run.output.contains("refusing"), refusal.getKey() + " was not refused:\n" + run.output);
      assertFalse(run.output.contains("generated"), refusal.getKey() + ": the script ran");
    }
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BRANCH));
  }

  // --- the qits CLI fetch, run ------------------------------------------------------------------

  private static final String DIAGRAM =
      "mkdir -p out\nqits database diagram --root . --out out > out/file.txt\n";

  @Test
  public void aQitsCliKindRunsTheScriptWithThePinnedCliOnPath(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("store");
    Files.createDirectories(store.resolve("qits"));
    Files.writeString(store.resolve("qits/9.9.9"), "#!/bin/sh\necho \"stub qits $*\"\n");
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell));
      Result run =
          scratch.run(
              shell,
              DIAGRAM,
              scratch.payload(BRANCH, scratch.fold, "\":(glob)out/**\""),
              true,
              "file://" + store + "/",
              Map.of("QITS_ARTIFACTS_CLI_PACKAGE", "qits", "QITS_ARTIFACTS_CLI_VERSION", "9.9.9"));

      assertEquals(0, run.exit, shell + ":\n" + run.output);
      assertTrue(run.output.contains("qits-ci: fetched qits 9.9.9"), run.output);
      String pushed = scratch.originRev("refs/heads/" + BRANCH);
      assertEquals(
          "stub qits database diagram --root . --out out",
          scratch.git(scratch.origin, "show", pushed + ":out/file.txt"),
          "the kind's script called the fetched CLI");
    }
  }

  @Test
  public void aQitsCliKindWhoseFetchFailsNeverRunsItsScript(@TempDir Path dir) throws Exception {
    Path empty = dir.resolve("empty-store");
    Files.createDirectories(empty);
    Map<String, Map<String, String>> failures =
        Map.of(
            "no package", Map.of(),
            "no version", Map.of("QITS_ARTIFACTS_CLI_PACKAGE", "qits"),
            "a failed download",
                Map.of("QITS_ARTIFACTS_CLI_PACKAGE", "qits", "QITS_ARTIFACTS_CLI_VERSION", "9.9.9"));
    Scratch scratch = new Scratch(dir.resolve("scratch"));
    for (Map.Entry<String, Map<String, String>> failure : failures.entrySet()) {
      Result run =
          scratch.run(
              "bash",
              DIAGRAM,
              scratch.payload(BRANCH, scratch.fold, "\"out/**\""),
              true,
              "file://" + empty + "/",
              failure.getValue());
      assertEquals(1, run.exit, failure.getKey() + ":\n" + run.output);
      assertTrue(
          run.output.contains("the qits CLI could not be fetched"),
          failure.getKey() + ":\n" + run.output);
      assertFalse(run.output.contains("stub qits"), failure.getKey() + ": the script ran");
    }
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BRANCH), "nothing was pushed");
  }

  // --- commit-type (qits-1133) ------------------------------------------------------------------

  @Test
  public void anyCommitTypeButALowercaseWordIsABootErrorNamingTheFile() {
    for (String value : List.of("Bump", "bump!", "''", "true", "[bump]", "bump it", "chore(x)")) {
      CiConfigException error =
          assertThrows(
              CiConfigException.class,
              () ->
                  CiAutomationComposer.compose(
                      "test-kind", PATH, MINIMAL + "commit-type: " + value + "\n"),
              value);
      assertTrue(error.getMessage().startsWith(PATH + ": "), error.getMessage());
      assertTrue(error.getMessage().contains("'commit-type'"), error.getMessage());
    }
  }

  @Test
  public void aCommitTypeChangesTheCommitAndNothingBeforeIt() {
    String without = CiAutomationComposer.step("test-kind", IMAGE, "echo regenerate\n", false);
    String with = CiAutomationComposer.step("test-kind", IMAGE, "echo regenerate\n", false, "bump");
    assertEquals(without, CiAutomationComposer.step("test-kind", IMAGE, "echo regenerate\n", false, null));
    assertFalse(without.contains(CiAutomationComposer.MESSAGE_FILE), "a kind without the key pays nothing");
    // The prelude is the same text up to the kind's script; the key adds the files, exported -
    // both in the run's own fresh directory, so neither needs clearing first (qits-1563).
    String announce =
        "export "
            + CiAutomationComposer.MESSAGE_ENV
            + "="
            + CiAutomationComposer.MESSAGE_FILE
            + "\nexport "
            + CiAutomationComposer.TICKETS_ENV
            + "="
            + CiAutomationComposer.TICKETS_FILE
            + "\n";
    int script = without.indexOf("# --- the kind's script, run as data ---");
    assertEquals(without.substring(0, script) + announce, with.substring(0, script + announce.length()));
    assertFalse(with.contains("update test kind"), "the template subject is gone");
    assertTrue(with.contains("  subject=\"bump($item): $description\"\n"), with);
    assertTrue(
        with.contains("commit -q --cleanup=verbatim -F " + CiAutomationComposer.COMMIT_MESSAGE),
        with);
    assertFalse(without.contains(CiAutomationComposer.TICKETS_FILE), "nor for the tickets");
    assertFalse(without.contains("--cleanup=verbatim"), "nor a verbatim commit");
    // Composed through the file, the key reaches the step.
    String composed =
        CiAutomationComposer.compose("test-kind", PATH, MINIMAL + "commit-type: bump\n");
    assertTrue(composed.contains("subject=\"bump($item): $description\""), composed);
  }

  private static final String WRITES_A_MESSAGE =
      WRITES + "printf '2 dependencies\\n- one\\n- two\\n' > \"$QITS_AUTOMATION_MESSAGE\"\n";

  @Test
  public void aCommitTypeKindCommitsItsOwnDescriptionAndBodyUnderTheTypeAndTheItem(
      @TempDir Path dir) throws Exception {
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell), "test-kind", "bump");
      Result run =
          scratch.run(shell, WRITES_A_MESSAGE, scratch.payload(BRANCH, scratch.fold, "\"out/**\""));

      assertEquals(0, run.exit, shell + ":\n" + run.output);
      String pushed = scratch.originRev("refs/heads/" + BRANCH);
      assertEquals(
          "bump(qits-978): 2 dependencies",
          scratch.git(scratch.origin, "log", "-1", "--format=%s", pushed),
          "the type is the kind file's, the scope the prelude's, the description the script's");
      assertEquals("- one\n- two", scratch.git(scratch.origin, "log", "-1", "--format=%b", pushed));
      assertEquals(
          "out/file.txt",
          scratch.git(scratch.origin, "diff-tree", "--no-commit-id", "--name-only", "-r", pushed),
          "the message file is no commit path");
    }
  }

  @Test
  public void noItemAnywhereFallsBackToThePlatformScopeForACommitTypeKind(@TempDir Path dir)
      throws Exception {
    // qits-706: a typed kind's bare `bump: 2 dependencies` is refused by qits-githost exactly as
    // the untyped `chore: ...` is - `bump(platform): 2 dependencies` is the fixed BUMP variant
    // (`bump\([0-9A-Za-z._-]+\): [0-9]+ dependencies`), and `platform` fits its scope charset.
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch =
          new Scratch(dir.resolve(shell), "test-kind", "bump", "fold a source branch, untyped");
      Result run =
          scratch.run(shell, WRITES_A_MESSAGE, scratch.payload(BRANCH, scratch.fold, "\"out/**\""));

      assertEquals(0, run.exit, shell + ":\n" + run.output);
      String pushed = scratch.originRev("refs/heads/" + BRANCH);
      assertEquals(
          "bump(platform): 2 dependencies",
          scratch.git(scratch.origin, "log", "-1", "--format=%s", pushed));
    }
  }

  /** A message whose body carries a changelog heading, and the tickets it names. */
  private static String writesTickets(String tickets) {
    return WRITES
        + "printf '2 dependencies\\n- one\\n\\n## qits-sibling\\n# 2026.1010.1\\n- shipped\\n'"
        + " > \"$QITS_AUTOMATION_MESSAGE\"\n"
        // Through %b, so an escaped newline in them is a real one.
        + "printf '%b\\n' '"
        + tickets
        + "' > \"$QITS_AUTOMATION_TICKETS\"\n";
  }

  @Test
  public void aCommitTypeKindsTicketsHeadTheSubjectAndTheBodyIsKeptVerbatim(@TempDir Path dir)
      throws Exception {
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell), "test-kind", "bump");
      Result run =
          scratch.run(
              shell, writesTickets("qits-1 qits-2"), scratch.payload(BRANCH, scratch.fold, "\"out/**\""));

      assertEquals(0, run.exit, shell + ":\n" + run.output);
      String pushed = scratch.originRev("refs/heads/" + BRANCH);
      assertEquals(
          "chore(qits-1, qits-2): bump(qits-978): 2 dependencies",
          scratch.git(scratch.origin, "log", "-1", "--format=%s", pushed),
          "the tickets head the subject; the type and the item behind them stay the platform's");
      assertEquals(
          "- one\n\n## qits-sibling\n# 2026.1010.1\n- shipped",
          scratch.git(scratch.origin, "log", "-1", "--format=%b", pushed),
          "verbatim: git's default cleanup would strip the `# <version>` heading");
    }
  }

  @Test
  public void anEmptyTicketsFileIsThePlainSubject(@TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir, "test-kind", "bump");
    Result run =
        scratch.run(
            "bash",
            WRITES_A_MESSAGE + ": > \"$QITS_AUTOMATION_TICKETS\"\n",
            scratch.payload(BRANCH, scratch.fold, "\"out/**\""));

    assertEquals(0, run.exit, run.output);
    assertEquals(
        "bump(qits-978): 2 dependencies",
        scratch.git(
            scratch.origin, "log", "-1", "--format=%s", scratch.originRev("refs/heads/" + BRANCH)));
  }

  @Test
  public void aTicketsFileThatIsNotWorkItemsSeparatedBySingleSpacesFailsTheStep(@TempDir Path dir)
      throws Exception {
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell), "test-kind", "bump");
      for (String tickets :
          List.of(
              "qits-1,qits-2",
              "qits-1, qits-2",
              "qits-1  qits-2",
              " qits-1",
              "qits-1 ",
              "qits-1\\nqits-2",
              "qits",
              "qits-1); rm -rf (x",
              "-1",
              "qits-1234567890123456789")) {
        Result run =
            scratch.run(
                shell, writesTickets(tickets), scratch.payload(BRANCH, scratch.fold, "\"out/**\""));

        assertEquals(1, run.exit, shell + " " + tickets + ":\n" + run.output);
        assertTrue(
            run.output.contains(
                "wrote tickets to $"
                    + CiAutomationComposer.TICKETS_ENV
                    + " that are not work items separated by single spaces"),
            shell + " " + tickets + ":\n" + run.output);
      }
      assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BRANCH), "nothing was pushed");
    }
  }

  @Test
  public void aCommitTypeKindThatChangedTheTreeButWroteNoDescriptionFails(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir, "test-kind", "bump");
    Result run = scratch.run("bash", WRITES, scratch.payload(BRANCH, scratch.fold, "\"out/**\""));

    assertEquals(1, run.exit, run.output);
    assertTrue(
        run.output.contains(
            "wrote no commit description to $" + CiAutomationComposer.MESSAGE_ENV),
        run.output);
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BRANCH), "nothing was pushed");
  }

  @Test
  public void aCommitTypeKindWithNothingToCommitOwesNoDescription(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir, "test-kind", "bump");
    Result run =
        scratch.run("bash", "echo stray > stray.txt\n", scratch.payload(BRANCH, scratch.fold, "\"out/**\""));

    assertEquals(0, run.exit, run.output);
    assertTrue(run.output.contains("unchanged"), run.output);
  }

  // --- the dependency-bump kind, run (qits-1133) -------------------------------------------------

  private static final String BUMP_PATH =
      "ci/src/main/resources/platform-pipelines/automations/dependency-bump.yml";

  private static final String BUMP_BRANCH = "maintenance/automations/dependency-bump/abc";

  private static final String POM =
      """
      <project>
        <properties>
          <quarkus.version>3.1.0</quarkus.version>
        </properties>
        <dependencies>
          <dependency>
            <groupId>eu.wohlben.qits</groupId>
            <artifactId>qits-eventstream</artifactId>
            <version>2026.1.1</version>
          </dependency>
        </dependencies>
      </project>
      """;

  private static final String DOCKERFILE =
      """
      ARG BASE=registry.example:5000/qits/workspace:2026.1.1
      FROM ${BASE}
      FROM qits/build-images/node-base:1.0 AS build
      """;

  /**
   * The packaged kind file's own step, composed exactly as the platform composes it — with its CLI
   * download pointed at {@code store}, the seam {@link #aQitsCliKindRunsTheScriptWithThePinnedCliOnPath}
   * uses.
   */
  private static String dependencyBumpStep(Path store) throws Exception {
    String kindFile = Files.readString(Path.of("..").resolve(BUMP_PATH));
    String composed = CiAutomationComposer.compose("dependency-bump", BUMP_PATH, kindFile);
    return new CiEventTriggerParser()
        .parse(BUMP_PATH, composed)
        .pipeline()
        .steps()
        .get(0)
        .script()
        .replace(CiReleaseComposer.CLI_DOWNLOAD_BASE, "file://" + store + "/");
  }

  /** What the step needs to fetch the fake CLI {@link #fakeChangelogCli} put in a store. */
  private static final Map<String, String> FAKE_CLI_ENV =
      Map.of("QITS_ARTIFACTS_CLI_PACKAGE", "qits", "QITS_ARTIFACTS_CLI_VERSION", "9.9.9");

  /**
   * A store holding a fake {@code qits} that answers {@code changelog bump-message} the way the
   * released CLI does: {@code <subject>}, a blank line, the body file verbatim, then a changelog
   * section with a {@code # <version>} heading. {@code scope} is the subject's leading {@code
   * chore(<ids>): }, or empty for none; {@code exit} non-zero makes it fail instead. It copies the
   * applied file it was handed to {@code $FAKE_QITS_APPLIED}.
   */
  private static Path fakeChangelogCli(Path store, String scope, int exit) throws Exception {
    Files.createDirectories(store.resolve("qits"));
    Files.writeString(
        store.resolve("qits/9.9.9"),
        "#!/bin/sh\n"
            + "[ \"$1 $2\" = 'changelog bump-message' ] || { echo \"fake qits: $*\" >&2; exit 9; }\n"
            + "shift 2\n"
            + "while [ $# -gt 0 ]; do\n"
            + "  case \"$1\" in\n"
            + "    --group) group=$2 ;;\n"
            + "    --applied) applied=$2 ;;\n"
            + "    --body) body=$2 ;;\n"
            + "  esac\n"
            + "  shift 2\n"
            + "done\n"
            + "if [ "
            + exit
            + " -ne 0 ]; then echo 'fake qits: no changelog for qits-sibling 2026.2.2' >&2; exit "
            + exit
            + "; fi\n"
            + "[ -z \"${FAKE_QITS_APPLIED:-}\" ] || cp \"$applied\" \"$FAKE_QITS_APPLIED\"\n"
            + "printf '%sbump(%s): %d dependencies\\n\\n' '"
            + scope
            + "' \"$group\" \"$(grep -c '' \"$applied\")\"\n"
            + "cat \"$body\"\n"
            + "printf '\\n## qits-sibling\\n# 2026.1010.1\\nshipped qits-1 and qits-2\\n'\n");
    return store;
  }

  private static Map<String, String> fakeCliEnv(Path applied) {
    Map<String, String> env = new java.util.HashMap<>(FAKE_CLI_ENV);
    env.put("FAKE_QITS_APPLIED", applied.toString());
    return env;
  }

  private static String bumpPayload(Scratch scratch, String changes, String paths) {
    return scratch
        .payload(BUMP_BRANCH, scratch.fold, paths)
        .replace("}", ",\"changes\":" + changes + "}");
  }

  @Test
  public void everyEcosystemIsAppliedInOneCommitOnTheAutomationBranch(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    // The sibling a gitlink names, beside the origin: its url is derived from the run's own.
    Path sibling = dir.resolve("scratch").resolve("qits-sibling");
    scratch.git(dir, "init", "-q", "-b", "main", sibling.toString());
    scratch.git(sibling, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "one");
    String old = scratch.git(sibling, "rev-parse", "HEAD");
    scratch.git(sibling, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "two");
    String released = scratch.git(sibling, "rev-parse", "HEAD");
    // Annotated, so the entry has to be peeled to the commit.
    scratch.git(sibling, "-c", "user.name=t", "-c", "user.email=t@t", "tag", "-a", "-m", "r", "2026.2.2");
    scratch.foldWith(Map.of("pom.xml", POM, "Dockerfile", DOCKERFILE), Map.of("libs/old", old));

    String changes =
        "["
            + "{\"ecosystem\":\"maven\",\"manifestPath\":\"pom.xml\",\"name\":\"io.quarkus:quarkus-bom\","
            + "\"from\":\"3.1.0\",\"to\":\"3.2.0\",\"location\":\"property:quarkus.version\"},"
            + "{\"ecosystem\":\"maven\",\"manifestPath\":\"pom.xml\","
            + "\"name\":\"eu.wohlben.qits:qits-eventstream\",\"from\":\"2026.1.1\",\"to\":\"2026.2.2\","
            + "\"location\":\"dependency:eu.wohlben.qits:qits-eventstream\"},"
            + "{\"ecosystem\":\"docker\",\"manifestPath\":\"Dockerfile\",\"name\":\"qits/workspace\","
            + "\"from\":\"2026.1.1\",\"to\":\"2026.2.2\",\"location\":\"arg:BASE\"},"
            + "{\"ecosystem\":\"docker\",\"manifestPath\":\"Dockerfile\","
            + "\"name\":\"qits/build-images/node-base\",\"from\":\"1.0\",\"to\":\"1.1\","
            + "\"location\":\"line:3\"},"
            + "{\"ecosystem\":\"gitlink\",\"manifestPath\":\"libs/old\",\"name\":\"qits-sibling\","
            + "\"from\":\""
            + old
            + "\",\"to\":\"2026.2.2\",\"location\":\"gitlink:libs/old\"},"
            // No `from` and no `location`: two empty fields, one mid-record, which a tab-separated
            // read would collapse and shift.
            + "{\"ecosystem\":\"gitlink\",\"manifestPath\":\"libs/new\",\"name\":\"qits-sibling\","
            + "\"to\":\"2026.2.2\"}"
            + "]";
    String paths = "\"pom.xml\",\"Dockerfile\",\"libs/old\",\"libs/new\"";
    Path store = fakeChangelogCli(dir.resolve("store"), "chore(qits-1, qits-2): ", 0);
    Path applied = dir.resolve("applied.tsv");
    Result run =
        scratch.runStep(
            "bash", dependencyBumpStep(store), bumpPayload(scratch, changes, paths), fakeCliEnv(applied));

    assertEquals(0, run.exit, run.output);
    String pushed = scratch.originRev("refs/heads/" + BUMP_BRANCH);
    assertEquals(scratch.fold, scratch.git(scratch.origin, "rev-parse", pushed + "^"), "one commit");
    // The changelogs' tickets head the subject; bump(<item>) behind them is the platform's, never
    // the CLI's bump(<group>).
    assertEquals(
        "chore(qits-1, qits-2): bump(qits-978): 6 dependencies",
        scratch.git(scratch.origin, "log", "-1", "--format=%s", pushed));
    // The CLI's output from its third line on, byte for byte - the `# <version>` heading included.
    assertEquals(
        "- maven io.quarkus:quarkus-bom 3.1.0 -> 3.2.0 (pom.xml)\n"
            + "- maven eu.wohlben.qits:qits-eventstream 2026.1.1 -> 2026.2.2 (pom.xml)\n"
            + "- docker qits/workspace 2026.1.1 -> 2026.2.2 (Dockerfile)\n"
            + "- docker qits/build-images/node-base 1.0 -> 1.1 (Dockerfile)\n"
            + "- gitlink qits-sibling "
            + old
            + " -> 2026.2.2 (libs/old)\n"
            + "- gitlink qits-sibling  -> 2026.2.2 (libs/new)\n"
            + "\n"
            + "## qits-sibling\n"
            + "# 2026.1010.1\n"
            + "shipped qits-1 and qits-2",
        scratch.git(scratch.origin, "log", "-1", "--format=%b", pushed));
    // What the CLI was handed: `<ecosystem>\t<name>`, one line per applied change.
    assertEquals(
        "maven\tio.quarkus:quarkus-bom\n"
            + "maven\teu.wohlben.qits:qits-eventstream\n"
            + "docker\tqits/workspace\n"
            + "docker\tqits/build-images/node-base\n"
            + "gitlink\tqits-sibling\n"
            + "gitlink\tqits-sibling\n",
        Files.readString(applied));
    assertEquals(
        "Dockerfile\nlibs/new\nlibs/old\npom.xml",
        scratch.git(scratch.origin, "diff-tree", "--no-commit-id", "--name-only", "-r", pushed),
        "exactly the manifests, nothing the run wrote under /tmp or elsewhere");

    String pom = scratch.git(scratch.origin, "show", pushed + ":pom.xml");
    assertTrue(pom.contains("<quarkus.version>3.2.0</quarkus.version>"), pom);
    assertTrue(pom.contains("<version>2026.2.2</version>"), pom);
    String dockerfile = scratch.git(scratch.origin, "show", pushed + ":Dockerfile");
    assertTrue(
        dockerfile.contains("ARG BASE=registry.example:5000/qits/workspace:2026.2.2\n"), dockerfile);
    assertTrue(dockerfile.contains("FROM qits/build-images/node-base:1.1 AS build"), dockerfile);
    assertTrue(dockerfile.contains("FROM ${BASE}\n"), dockerfile);
    // Both gitlinks at the tag's COMMIT: the moved one, and the new one that only kept its entry
    // through the postlude's `git add -A` because the script gave it a directory.
    assertEquals(
        "160000 commit " + released + "\tlibs/new\n160000 commit " + released + "\tlibs/old",
        scratch.git(scratch.origin, "ls-tree", pushed, "libs/"));
    // qits-2305: the tag was resolved, never fetched - the sibling's commit and its tag object are
    // in neither the step's clone nor the origin it pushed to.
    String tag = scratch.git(sibling, "rev-parse", "refs/tags/2026.2.2");
    for (Path repo : List.of(scratch.work, scratch.origin)) {
      assertFalse(scratch.hasObject(repo, released), repo + " holds the sibling's commit");
      assertFalse(scratch.hasObject(repo, tag), repo + " holds the sibling's tag");
    }
  }

  @Test
  public void aGitlinkToATagTheSiblingLacksFailsTheBumpAndPushesNothing(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    String old = sibling(scratch, dir);
    scratch.foldWith(Map.of("pom.xml", POM), Map.of("libs/old", old));
    release(scratch, dir);
    String changes =
        "[{\"ecosystem\":\"gitlink\",\"manifestPath\":\"libs/old\",\"name\":\"qits-sibling\","
            + "\"to\":\"2026.9.9\"}]";
    Result run =
        scratch.runStep(
            "bash",
            dependencyBumpStep(fakeChangelogCli(dir.resolve("store"), "", 0)),
            bumpPayload(scratch, changes, "\"libs/old\""),
            FAKE_CLI_ENV);

    assertEquals(1, run.exit, run.output);
    assertTrue(
        run.output.contains("no tag 2026.9.9 in " + scratch.root.resolve("qits-sibling")), run.output);
    assertFalse(run.output.contains("bumped qits-sibling"), run.output);
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BUMP_BRANCH), "nothing was pushed");
  }

  @Test
  public void aChangeThatCannotBeAppliedFailsTheStepAndPushesNothing(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir, "dependency-bump", "bump");
    scratch.foldWith(
        Map.of(
            "pom.xml", POM,
            "web/package.json", "{\"dependencies\":{\"left-pad\":\"latest\"}}\n",
            "web/package-lock.json", "{}\n"),
        Map.of());
    String step = dependencyBumpStep(fakeChangelogCli(dir.resolve("store"), "", 0));
    Map<String, String> refusals =
        Map.of(
            "a property the pom does not hold",
            "[{\"ecosystem\":\"maven\",\"manifestPath\":\"pom.xml\",\"name\":\"x:y\",\"to\":\"1\","
                + "\"location\":\"property:nope.version\"}]",
            "an npm specifier a bump cannot move",
            "[{\"ecosystem\":\"npm\",\"manifestPath\":\"web/package.json\",\"name\":\"left-pad\","
                + "\"to\":\"1.3.0\"}]",
            "an unknown ecosystem",
            "[{\"ecosystem\":\"cargo\",\"manifestPath\":\"pom.xml\",\"name\":\"x\",\"to\":\"1\"}]",
            "an implausible version",
            "[{\"ecosystem\":\"maven\",\"manifestPath\":\"pom.xml\",\"name\":\"x:y\",\"to\":\"1;rm\","
                + "\"location\":\"property:quarkus.version\"}]",
            "a climbing manifest",
            "[{\"ecosystem\":\"docker\",\"manifestPath\":\"../Dockerfile\",\"name\":\"x\",\"to\":\"1\"}]",
            "no changes",
            "[]",
            "a change missing its version",
            "[{\"ecosystem\":\"maven\",\"manifestPath\":\"pom.xml\",\"name\":\"x:y\"}]");
    for (Map.Entry<String, String> refusal : refusals.entrySet()) {
      Result run =
          scratch.runStep(
              "bash",
              step,
              bumpPayload(scratch, refusal.getValue(), "\"pom.xml\",\"web/package.json\""),
              FAKE_CLI_ENV);
      // Non-zero rather than 1: a refusal jq raises exits with jq's own status.
      assertTrue(run.exit != 0, refusal.getKey() + ":\n" + run.output);
      assertFalse(run.output.contains("pushed "), refusal.getKey() + ":\n" + run.output);
    }
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BUMP_BRANCH), "nothing was pushed");
  }

  private static final String ONE_PROPERTY =
      "[{\"ecosystem\":\"maven\",\"manifestPath\":\"pom.xml\",\"name\":\"io.quarkus:quarkus-bom\","
          + "\"from\":\"3.1.0\",\"to\":\"3.2.0\",\"location\":\"property:quarkus.version\"}]";

  @Test
  public void aChangelogNamingNoTicketsLeavesTheBumpSubjectAlone(@TempDir Path dir)
      throws Exception {
    for (String shell : List.of("bash", "sh")) {
      Scratch scratch = new Scratch(dir.resolve(shell), "dependency-bump", "bump");
      scratch.foldWith(Map.of("pom.xml", POM), Map.of());
      Path store = fakeChangelogCli(dir.resolve(shell + "-store"), "", 0);
      Result run =
          scratch.runStep(
              shell,
              dependencyBumpStep(store),
              bumpPayload(scratch, ONE_PROPERTY, "\"pom.xml\""),
              FAKE_CLI_ENV);

      assertEquals(0, run.exit, shell + ":\n" + run.output);
      String pushed = scratch.originRev("refs/heads/" + BUMP_BRANCH);
      assertEquals(
          "bump(qits-978): 1 dependencies",
          scratch.git(scratch.origin, "log", "-1", "--format=%s", pushed));
      assertEquals(
          "- maven io.quarkus:quarkus-bom 3.1.0 -> 3.2.0 (pom.xml)\n\n"
              + "## qits-sibling\n# 2026.1010.1\nshipped qits-1 and qits-2",
          scratch.git(scratch.origin, "log", "-1", "--format=%b", pushed));
    }
  }

  @Test
  public void aChangelogCliThatFailsOrNamesImplausibleTicketsFailsTheBump(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    scratch.foldWith(Map.of("pom.xml", POM), Map.of());
    Map<String, Path> failures =
        Map.of(
            "fake qits: no changelog for qits-sibling",
            fakeChangelogCli(dir.resolve("failing"), "", 1),
            "that are not work items separated by single spaces",
            fakeChangelogCli(dir.resolve("implausible"), "chore(qits-1,qits-2): ", 0),
            "printed an unexpected subject",
            fakeChangelogCli(dir.resolve("unexpected"), "feat: ", 0));
    for (Map.Entry<String, Path> failure : failures.entrySet()) {
      Result run =
          scratch.runStep(
              "bash",
              dependencyBumpStep(failure.getValue()),
              bumpPayload(scratch, ONE_PROPERTY, "\"pom.xml\""),
              FAKE_CLI_ENV);

      assertEquals(1, run.exit, failure.getKey() + ":\n" + run.output);
      assertTrue(run.output.contains(failure.getKey()), run.output);
      assertFalse(run.output.contains("pushed "), run.output);
    }
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BUMP_BRANCH), "nothing was pushed");
  }

  @Test
  public void aBumpThatChangesNothingNeverCallsTheChangelogCli(@TempDir Path dir) throws Exception {
    // The fold already carries the pin - an earlier run's commit joined it - so the run is a no-op,
    // and a CLI that would fail (a changelog missing) is never asked.
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    scratch.foldWith(Map.of("pom.xml", POM.replace("3.1.0", "3.2.0")), Map.of());
    Result run =
        scratch.runStep(
            "bash",
            dependencyBumpStep(fakeChangelogCli(dir.resolve("failing"), "", 1)),
            bumpPayload(scratch, ONE_PROPERTY, "\"pom.xml\""),
            FAKE_CLI_ENV);

    assertEquals(0, run.exit, run.output);
    assertTrue(run.output.contains("unchanged"), run.output);
    assertFalse(run.output.contains("fake qits"), run.output);
  }

  // --- the dependency-bump kind's go arm, run (qits-3116) -----------------------------------------

  /** The internal module the Go tests bump: under `qits.<QITS_DOMAIN>/`, as runStep sets it. */
  private static final String GO_LIB = "qits.example.invalid/lib";

  private static final String GO_OLD = "v0.20260101.1";

  private static final String GO_NEW = "v0.20261204.81632";

  private static final String GO_MAIN =
      "package main\n\nimport \"" + GO_LIB + "\"\n\nfunc main() { println(lib.V) }\n";

  private static String goMod(String version) {
    return "module qits.example.invalid/svc\n\ngo 1.22\n\nrequire " + GO_LIB + " " + version + "\n";
  }

  private static boolean goAvailable() {
    try {
      Process process = new ProcessBuilder("go", "version").redirectErrorStream(true).start();
      process.getInputStream().readAllBytes();
      return process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0;
    } catch (Exception e) {
      return false;
    }
  }

  /**
   * A GOPROXY on disk serving {@link #GO_LIB} at both versions, and the environment that points go
   * at it, as the lease points go at the registry and the mirror. The module cache is writable so
   * the temporary directory can be removed.
   */
  private static Map<String, String> goProxy(Path dir) throws Exception {
    Path versions = dir.resolve("proxy").resolve(GO_LIB).resolve("@v");
    Files.createDirectories(versions);
    Files.writeString(versions.resolve("list"), GO_OLD + "\n" + GO_NEW + "\n");
    for (String version : List.of(GO_OLD, GO_NEW)) {
      String mod = "module " + GO_LIB + "\n\ngo 1.22\n";
      Files.writeString(
          versions.resolve(version + ".info"),
          "{\"Version\":\"" + version + "\",\"Time\":\"2026-01-01T00:00:00Z\"}");
      Files.writeString(versions.resolve(version + ".mod"), mod);
      try (java.util.zip.ZipOutputStream zip =
          new java.util.zip.ZipOutputStream(Files.newOutputStream(versions.resolve(version + ".zip")))) {
        String prefix = GO_LIB + "@" + version + "/";
        zip.putNextEntry(new java.util.zip.ZipEntry(prefix + "go.mod"));
        zip.write(mod.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
        zip.putNextEntry(new java.util.zip.ZipEntry(prefix + "lib.go"));
        zip.write(("package lib\n\nconst V = \"" + version + "\"\n").getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
    }
    return Map.of(
        "GOPROXY", "file://" + dir.resolve("proxy").toAbsolutePath(),
        "GONOSUMDB", "qits.example.invalid",
        "GOFLAGS", "-modcacherw",
        "GOPATH", dir.resolve("gopath").toAbsolutePath().toString(),
        "GOCACHE", dir.resolve("gocache").toAbsolutePath().toString(),
        "GOTOOLCHAIN", "local");
  }

  /** The go.sum a repository requiring {@link #GO_OLD} commits, written by go itself. */
  private static String goSum(Path dir, Map<String, String> goEnv) throws Exception {
    Path module = dir.resolve("gen");
    Files.createDirectories(module);
    Files.writeString(module.resolve("go.mod"), goMod(GO_OLD));
    Files.writeString(module.resolve("main.go"), GO_MAIN);
    ProcessBuilder builder =
        new ProcessBuilder("go", "mod", "tidy").directory(module.toFile()).redirectErrorStream(true);
    builder.environment().putAll(goEnv);
    Process process = builder.start();
    String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(process.waitFor(60, TimeUnit.SECONDS));
    assertEquals(0, process.exitValue(), out);
    return Files.readString(module.resolve("go.sum"));
  }

  private static Map<String, String> goStepEnv(Map<String, String> goEnv) {
    Map<String, String> env = new java.util.HashMap<>(FAKE_CLI_ENV);
    env.putAll(goEnv);
    return env;
  }

  private static String goChange(String name, String to, String manifest) {
    return "[{\"ecosystem\":\"go\",\"manifestPath\":\""
        + manifest
        + "\",\"name\":\""
        + name
        + "\",\"from\":\""
        + GO_OLD
        + "\",\"to\":\""
        + to
        + "\"}]";
  }

  @Test
  public void aGoBumpMovesAnInternalModuleAndRewritesGoSum(@TempDir Path dir) throws Exception {
    assumeTrue(goAvailable(), "go is not installed on this host");
    Map<String, String> goEnv = goProxy(dir);
    String sum = goSum(dir, goEnv);
    // A release calver and the GOPROXY spelling reach the same version, under either shell.
    Map<String, String> versions = Map.of("bash", "2026.1204.81632", "sh", GO_NEW);
    for (Map.Entry<String, String> shell : versions.entrySet()) {
      Scratch scratch = new Scratch(dir.resolve(shell.getKey()), "dependency-bump", "bump");
      scratch.foldWith(
          Map.of("svc/go.mod", goMod(GO_OLD), "svc/go.sum", sum, "svc/main.go", GO_MAIN), Map.of());
      Result run =
          scratch.runStep(
              shell.getKey(),
              dependencyBumpStep(fakeChangelogCli(dir.resolve(shell.getKey() + "-store"), "", 0)),
              bumpPayload(
                  scratch,
                  goChange(GO_LIB, shell.getValue(), "svc/go.mod"),
                  "\"svc/go.mod\",\"svc/go.sum\""),
              goStepEnv(goEnv));

      assertEquals(0, run.exit, shell.getKey() + ":\n" + run.output);
      assertTrue(run.output.contains("bumped " + GO_LIB + " to " + GO_NEW + " in svc/go.mod"), run.output);
      String pushed = scratch.originRev("refs/heads/" + BUMP_BRANCH);
      assertEquals(
          "svc/go.mod\nsvc/go.sum",
          scratch.git(scratch.origin, "diff-tree", "--no-commit-id", "--name-only", "-r", pushed),
          "go.mod and the go.sum go wrote, nothing else");
      assertEquals(
          goMod(GO_NEW).trim(), scratch.git(scratch.origin, "show", pushed + ":svc/go.mod"));
      String written = scratch.git(scratch.origin, "show", pushed + ":svc/go.sum");
      assertTrue(written.contains(GO_LIB + " " + GO_NEW + " h1:"), written);
      assertTrue(written.contains(GO_LIB + " " + GO_NEW + "/go.mod h1:"), written);
      assertFalse(written.contains(GO_OLD), written);
      assertTrue(
          scratch
              .git(scratch.origin, "log", "-1", "--format=%b", pushed)
              .startsWith("- go " + GO_LIB + " " + GO_OLD + " -> " + GO_NEW + " (svc/go.mod)"),
          scratch.git(scratch.origin, "log", "-1", "--format=%b", pushed));
    }
  }

  @Test
  public void aGoBumpThatIsNotAnInternalReleaseIsRefusedAndPushesNothing(@TempDir Path dir)
      throws Exception {
    assumeTrue(goAvailable(), "go is not installed on this host");
    Map<String, String> goEnv = goProxy(dir);
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    scratch.foldWith(
        Map.of("svc/go.mod", goMod(GO_OLD), "svc/go.sum", goSum(dir, goEnv), "svc/main.go", GO_MAIN),
        Map.of());
    String step = dependencyBumpStep(fakeChangelogCli(dir.resolve("store"), "", 0));
    String both = "\"svc/go.mod\",\"svc/go.sum\"";
    // The change, the commit paths, and what the refusal says.
    List<List<String>> refusals =
        List.of(
            List.of(goChange("golang.org/x/sys", "v0.1.0", "svc/go.mod"), both,
                "only the platform's own Go modules (qits.example.invalid/...) are bumped"),
            List.of(goChange("qits.example.invalid.evil.org/lib", GO_NEW, "svc/go.mod"), both,
                "only the platform's own Go modules"),
            List.of(goChange("qits.example.invalid/../x", GO_NEW, "svc/go.mod"), both,
                "refusing an implausible Go module path"),
            List.of(goChange(GO_LIB, "v1.2.3", "svc/go.mod"), both,
                "neither v0.<YYYYMMDD>.<time> nor a release calver: v1.2.3"),
            List.of(goChange(GO_LIB, "v0.20261204.081632", "svc/go.mod"), both,
                "refusing an implausible Go version"),
            List.of(goChange(GO_LIB, "2026.1340.1", "svc/go.mod"), both,
                "refusing an implausible Go version"),
            List.of(goChange(GO_LIB, "latest", "svc/go.mod"), both,
                "neither v0.<YYYYMMDD>.<time> nor a release calver"),
            List.of(goChange(GO_LIB, GO_NEW, "svc/main.go"), both,
                "whose manifest is not a go.mod"),
            List.of(goChange("qits.example.invalid/other", GO_NEW, "svc/go.mod"), both,
                "requires no module qits.example.invalid/other"),
            List.of(goChange(GO_LIB, GO_NEW, "svc/go.mod"), "\"svc/go.mod\"",
                "svc/go.sum changes with svc/go.mod but is not among the payload's commitPaths"));
    for (List<String> refusal : refusals) {
      Result run =
          scratch.runStep(
              "bash", step, bumpPayload(scratch, refusal.get(0), refusal.get(1)), goStepEnv(goEnv));
      assertEquals(1, run.exit, refusal.get(2) + ":\n" + run.output);
      assertTrue(run.output.contains(refusal.get(2)), refusal.get(2) + ":\n" + run.output);
    }
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BUMP_BRANCH), "nothing was pushed");
  }

  // --- the dependency-bump kind's pact adopt, run (qits-1952) ------------------------------------

  /** qits-artifacts-service's layout: root properties, dependencyManagement, versionless module dep. */
  private static final String ADOPT_ROOT_MANAGED =
      """
      <project>
        <properties>
          <!-- THE CONSUMER PACTS: one pin per consumer. -->
          <qits.docs-service-pacts-qits-target.version>2026.1.1</qits.docs-service-pacts-qits-target.version>
          <qits.ci-service-pacts-qits-target.version>2026.1.2</qits.ci-service-pacts-qits-target.version>
          <quarkus.version>3.1.0</quarkus.version>
        </properties>
        <dependencyManagement>
          <dependencies>
            <dependency>
              <!-- Test scope at every declaration site: a consumer's pact. -->
              <groupId>${project.groupId}</groupId>
              <artifactId>qits-docs-service-pacts-qits-target</artifactId>
              <version>${qits.docs-service-pacts-qits-target.version}</version>
            </dependency>
            <!-- The CI service's pact. -->
            <dependency>
              <groupId>${project.groupId}</groupId>
              <artifactId>qits-ci-service-pacts-qits-target</artifactId>
              <version>${qits.ci-service-pacts-qits-target.version}</version>
            </dependency>
            <dependency>
              <groupId>${project.groupId}</groupId>
              <artifactId>qits-target-golden-masters</artifactId>
              <version>${project.version}</version>
            </dependency>
          </dependencies>
        </dependencyManagement>
      </project>
      """;

  private static final String ADOPT_MODULE_VERSIONLESS =
      """
      <project>
        <dependencies>
          <dependency>
            <groupId>${project.groupId}</groupId>
            <artifactId>qits-docs-service-pacts-qits-target</artifactId>
            <scope>test</scope>
          </dependency>
          <dependency>
            <groupId>${project.groupId}</groupId>
            <artifactId>qits-ci-service-pacts-qits-target</artifactId>
            <scope>test</scope>
          </dependency>
        </dependencies>
      </project>
      """;

  /** A module naming no pact at all: the adopt must leave it byte for byte. */
  private static final String ADOPT_MODULE_UNRELATED =
      """
      <project>
        <artifactId>qits-target-gc</artifactId>
      </project>
      """;

  private static String adoptChange(String artifactId) {
    return "[{\"ecosystem\":\"maven\",\"manifestPath\":\"pom.xml\",\"name\":\"eu.wohlben.qits:"
        + artifactId
        + "\",\"from\":null,\"to\":\"2026.1107.1\",\"location\":\"pact-adopt:eu.wohlben.qits:"
        + artifactId
        + "\"}]";
  }

  /** Runs one adopt of {@code artifactId} over {@code poms} on the fold, with {@code paths}. */
  private static Result runAdopt(
      Scratch scratch, Path dir, Map<String, String> poms, String artifactId, String paths, Path applied)
      throws Exception {
    scratch.foldWith(poms, Map.of());
    Path store = fakeChangelogCli(dir.resolve("store"), "", 0);
    return scratch.runStep(
        "bash",
        dependencyBumpStep(store),
        bumpPayload(scratch, adoptChange(artifactId), paths),
        fakeCliEnv(applied));
  }

  @Test
  public void aPactAdoptCopiesTheLastSiblingsPropertyManagedDependencyAndModuleDependency(
      @TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    Path applied = dir.resolve("applied.tsv");
    Result run =
        runAdopt(
            scratch,
            dir,
            Map.of(
                "pom.xml", ADOPT_ROOT_MANAGED,
                "service/pom.xml", ADOPT_MODULE_VERSIONLESS,
                "gc/pom.xml", ADOPT_MODULE_UNRELATED),
            "qits-system-service-pacts-qits-target",
            "\":(glob)**/pom.xml\"",
            applied);

    assertEquals(0, run.exit, run.output);
    String pushed = scratch.originRev("refs/heads/" + BUMP_BRANCH);
    assertEquals(
        "bump(qits-978): 1 dependencies",
        scratch.git(scratch.origin, "log", "-1", "--format=%s", pushed));
    // The body says the adopt in its own words: no `from`, the template it copied and where.
    assertEquals(
        "- maven eu.wohlben.qits:qits-system-service-pacts-qits-target adopt qits-system-service's"
            + " pact 2026.1107.1, copying qits-ci-service's (pom.xml, service/pom.xml)\n\n"
            + "## qits-sibling\n# 2026.1010.1\nshipped qits-1 and qits-2",
        scratch.git(scratch.origin, "log", "-1", "--format=%b", pushed));
    assertEquals(
        "maven\teu.wohlben.qits:qits-system-service-pacts-qits-target\n", Files.readString(applied));
    assertEquals(
        "pom.xml\nservice/pom.xml",
        scratch.git(scratch.origin, "diff-tree", "--no-commit-id", "--name-only", "-r", pushed));
    // The copy sits right below the template's, a comment above the template is not copied and
    // one inside its block would be; the other consumer and the golden master are untouched.
    assertEquals(
        ADOPT_ROOT_MANAGED
            .replace(
                "    <qits.ci-service-pacts-qits-target.version>2026.1.2</qits.ci-service-pacts-qits-target.version>\n",
                "    <qits.ci-service-pacts-qits-target.version>2026.1.2</qits.ci-service-pacts-qits-target.version>\n"
                    + "    <qits.system-service-pacts-qits-target.version>2026.1107.1</qits.system-service-pacts-qits-target.version>\n")
            .replace(
                "        <version>${qits.ci-service-pacts-qits-target.version}</version>\n"
                    + "      </dependency>\n",
                "        <version>${qits.ci-service-pacts-qits-target.version}</version>\n"
                    + "      </dependency>\n"
                    + "      <dependency>\n"
                    + "        <groupId>${project.groupId}</groupId>\n"
                    + "        <artifactId>qits-system-service-pacts-qits-target</artifactId>\n"
                    + "        <version>${qits.system-service-pacts-qits-target.version}</version>\n"
                    + "      </dependency>\n")
            .strip(),
        scratch.git(scratch.origin, "show", pushed + ":pom.xml"));
    // Versionless, as the template is: dependencyManagement governs it.
    assertEquals(
        ADOPT_MODULE_VERSIONLESS
            .replace(
                "    </dependency>\n  </dependencies>",
                "    </dependency>\n"
                    + "    <dependency>\n"
                    + "      <groupId>${project.groupId}</groupId>\n"
                    + "      <artifactId>qits-system-service-pacts-qits-target</artifactId>\n"
                    + "      <scope>test</scope>\n"
                    + "    </dependency>\n"
                    + "  </dependencies>")
            .strip(),
        scratch.git(scratch.origin, "show", pushed + ":service/pom.xml"));
  }

  /** qits-ci-service's layout: root properties only, the module pins `${prop}` inline. */
  private static final String ADOPT_ROOT_PROPERTIES =
      """
      <project>
        <!-- Prose naming a <dependency> must not open a block. -->
        <properties>
          <qits.landing-app-pacts-qits-target.version>2026.1.1</qits.landing-app-pacts-qits-target.version>
          <qits.system-frontend-pacts-qits-target.version>2026.1.2</qits.system-frontend-pacts-qits-target.version>
          <qits.maven.repository.url>https://example.invalid</qits.maven.repository.url>
        </properties>
      </project>
      """;

  private static final String ADOPT_MODULE_INLINE =
      """
      <project>
        <dependencies>
          <dependency>
            <groupId>eu.wohlben.qits</groupId>
            <artifactId>qits-landing-app-pacts-qits-target</artifactId>
            <version>${qits.landing-app-pacts-qits-target.version}</version>
            <scope>test</scope>
          </dependency>
          <dependency>
            <!-- The frontends' pacts. -->
            <groupId>eu.wohlben.qits</groupId>
            <artifactId>qits-system-frontend-pacts-qits-target</artifactId>
            <version>${qits.system-frontend-pacts-qits-target.version}</version>
            <scope>test</scope>
          </dependency>
        </dependencies>
      </project>
      """;

  @Test
  public void aPactAdoptCopiesARootPropertyAndAnInlinePropertyVersionInTheModule(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    Result run =
        runAdopt(
            scratch,
            dir,
            Map.of("pom.xml", ADOPT_ROOT_PROPERTIES, "service/pom.xml", ADOPT_MODULE_INLINE),
            "qits-system-service-pacts-qits-target",
            "\"pom.xml\",\"service/pom.xml\"",
            dir.resolve("applied.tsv"));

    assertEquals(0, run.exit, run.output);
    String pushed = scratch.originRev("refs/heads/" + BUMP_BRANCH);
    // No artifactId in the root, so the template is the module's last: the system frontend's.
    assertTrue(run.output.contains("copying qits-system-frontend's pin"), run.output);
    assertEquals(
        ADOPT_ROOT_PROPERTIES
            .replace(
                "</qits.system-frontend-pacts-qits-target.version>\n",
                "</qits.system-frontend-pacts-qits-target.version>\n"
                    + "    <qits.system-service-pacts-qits-target.version>2026.1107.1</qits.system-service-pacts-qits-target.version>\n")
            .strip(),
        scratch.git(scratch.origin, "show", pushed + ":pom.xml"));
    assertEquals(
        ADOPT_MODULE_INLINE
            .replace(
                "    </dependency>\n  </dependencies>",
                "    </dependency>\n"
                    + "    <dependency>\n"
                    + "      <!-- The frontends' pacts. -->\n"
                    + "      <groupId>eu.wohlben.qits</groupId>\n"
                    + "      <artifactId>qits-system-service-pacts-qits-target</artifactId>\n"
                    + "      <version>${qits.system-service-pacts-qits-target.version}</version>\n"
                    + "      <scope>test</scope>\n"
                    + "    </dependency>\n"
                    + "  </dependencies>")
            .strip(),
        scratch.git(scratch.origin, "show", pushed + ":service/pom.xml"));
  }

  /** qits-projects-daemon's layout: the property is the full consumer name, no `qits.` prefix. */
  private static final String ADOPT_ROOT_FULL_NAME =
      """
      <project>
        <properties>
          <qits-projects-service-pacts-qits-target.version>2026.1.1</qits-projects-service-pacts-qits-target.version>
        </properties>
      </project>
      """;

  private static final String ADOPT_MODULE_FULL_NAME =
      """
      <project>
        <dependencies>
          <dependency>
            <groupId>eu.wohlben.qits</groupId>
            <artifactId>qits-projects-service-pacts-qits-target</artifactId>
            <version>${qits-projects-service-pacts-qits-target.version}</version>
            <scope>test</scope>
          </dependency>
        </dependencies>
      </project>
      """;

  @Test
  public void aPactAdoptRenamesAFullConsumerNamePropertyByTheFullName(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    Result run =
        runAdopt(
            scratch,
            dir,
            Map.of("pom.xml", ADOPT_ROOT_FULL_NAME, "daemon/pom.xml", ADOPT_MODULE_FULL_NAME),
            "qits-system-service-pacts-qits-target",
            "\"pom.xml\",\"daemon\"",
            dir.resolve("applied.tsv"));

    assertEquals(0, run.exit, run.output);
    String pushed = scratch.originRev("refs/heads/" + BUMP_BRANCH);
    String root = scratch.git(scratch.origin, "show", pushed + ":pom.xml");
    assertTrue(
        root.contains(
            "<qits-projects-service-pacts-qits-target.version>2026.1.1</qits-projects-service-pacts-qits-target.version>\n"
                + "    <qits-system-service-pacts-qits-target.version>2026.1107.1</qits-system-service-pacts-qits-target.version>\n"),
        root);
    String module = scratch.git(scratch.origin, "show", pushed + ":daemon/pom.xml");
    assertTrue(
        module.contains(
            "<artifactId>qits-system-service-pacts-qits-target</artifactId>\n"
                + "      <version>${qits-system-service-pacts-qits-target.version}</version>\n"),
        module);
  }

  @Test
  public void aPactAdoptOfAnArtifactAlreadyPinnedChangesNothing(@TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    scratch.foldWith(
        Map.of("pom.xml", ADOPT_ROOT_MANAGED, "service/pom.xml", ADOPT_MODULE_VERSIONLESS), Map.of());
    // A CLI that would fail: an unchanged run never asks it.
    Result run =
        scratch.runStep(
            "bash",
            dependencyBumpStep(fakeChangelogCli(dir.resolve("failing"), "", 1)),
            bumpPayload(
                scratch,
                adoptChange("qits-ci-service-pacts-qits-target"),
                "\"pom.xml\",\"service/pom.xml\""),
            FAKE_CLI_ENV);

    assertEquals(0, run.exit, run.output);
    assertTrue(run.output.contains("already pins qits-ci-service-pacts-qits-target"), run.output);
    assertTrue(run.output.contains("unchanged"), run.output);
    assertFalse(run.output.contains("fake qits"), run.output);
  }

  @Test
  public void aPactAdoptWithNoSiblingToCopyFailsAndPushesNothing(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    Result run =
        runAdopt(
            scratch,
            dir,
            // Siblings of ANOTHER provider are no template for this one.
            Map.of("pom.xml", ADOPT_ROOT_MANAGED.replace("-pacts-qits-target", "-pacts-qits-other")),
            "qits-system-service-pacts-qits-target",
            "\"pom.xml\"",
            dir.resolve("applied.tsv"));

    assertEquals(1, run.exit, run.output);
    assertTrue(
        run.output.contains(
            "refusing to adopt qits-system-service-pacts-qits-target: qits-target pins no consumer"
                + " pact to copy; the first consumer pact of a provider is set up by hand"),
        run.output);
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BUMP_BRANCH), "nothing was pushed");
  }

  @Test
  public void aPactAdoptThatWouldEditAPomOutsideTheCommitPathsFailsAndPushesNothing(
      @TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    Result run =
        runAdopt(
            scratch,
            dir,
            Map.of("pom.xml", ADOPT_ROOT_MANAGED, "service/pom.xml", ADOPT_MODULE_VERSIONLESS),
            "qits-system-service-pacts-qits-target",
            "\"pom.xml\"",
            dir.resolve("applied.tsv"));

    assertEquals(1, run.exit, run.output);
    assertTrue(
        run.output.contains(
            "refusing to adopt qits-system-service-pacts-qits-target: service/pom.xml carries"
                + " qits-ci-service's pin but is not among the payload's commitPaths"),
        run.output);
    assertFalse(run.output.contains("adopted "), run.output);
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BUMP_BRANCH), "nothing was pushed");
  }

  // --- the dependency-bump kind's pnpm arm, run (qits-1914) --------------------------------------

  /** A pnpm repository's manifest, four-space indented: the edit keeps the file's own indent. */
  private static final String PNPM_MANIFEST =
      "{\n"
          + "    \"name\": \"web\",\n"
          + "    \"packageManager\": \"pnpm@10.33.0\",\n"
          + "    \"dependencies\": {\n"
          + "        \"left-pad\": \"^1.1.0\"\n"
          + "    },\n"
          + "    \"devDependencies\": {\n"
          + "        \"is-number\": \"7.0.0\"\n"
          + "    }\n"
          + "}\n";

  private static final String PNPM_CHANGES =
      "[{\"ecosystem\":\"npm\",\"manifestPath\":\"web/package.json\",\"name\":\"left-pad\","
          + "\"from\":\"1.1.0\",\"to\":\"1.3.0\"},"
          + "{\"ecosystem\":\"npm\",\"manifestPath\":\"web/package.json\",\"name\":\"is-number\","
          + "\"from\":\"7.0.0\",\"to\":\"7.0.1\"}]";

  /** The lock a fake pnpm writes, with one recorded tarball at {@code tarball}. */
  private static String pnpmLock(String tarball) {
    return "lockfileVersion: '9.0'\n\n"
        + "importers:\n\n"
        + "  .:\n"
        + "    dependencies:\n"
        + "      left-pad:\n"
        + "        specifier: ^1.3.0\n"
        + "        version: 1.3.0\n\n"
        + "packages:\n\n"
        + "  left-pad@1.3.0:\n"
        + "    resolution: {integrity: sha512-x, tarball: "
        + tarball
        + "}\n";
  }

  /**
   * A {@code pnpm} and an {@code npm} ahead of the real ones on PATH: each appends its working
   * directory, its arguments and the two registries it was handed to {@code <calls>/<tool>}, and
   * the pnpm one writes {@code $FAKE_PNPM_LOCK} as the lock - no network, and a lock whose origins
   * the test chooses.
   */
  private static Map<String, String> fakeLockTools(Path dir, Path calls, String lock)
      throws Exception {
    Path shim = dir.resolve("lock-shim");
    Files.createDirectories(shim);
    Files.createDirectories(calls);
    for (String tool : List.of("pnpm", "npm")) {
      Path fake = shim.resolve(tool);
      Files.writeString(
          fake,
          // bash, not sh: dash drops `npm_config_@qits:registry` from the environment it hands on,
          // a name no POSIX shell variable can have - the real npm and pnpm are node.
          "#!/usr/bin/env bash\n"
              + "{ printf '%s\\n' \"$(pwd -P)\" \"$*\" \"$npm_config_registry\"; "
              + "printenv 'npm_config_@qits:registry'; } >> \""
              + calls.resolve(tool)
              + "\"\n"
              + ("pnpm".equals(tool) ? "cp \"$FAKE_PNPM_LOCK\" pnpm-lock.yaml\n" : ""));
      assertTrue(fake.toFile().setExecutable(true));
    }
    Path lockFile = dir.resolve("fake-pnpm-lock.yaml");
    Files.writeString(lockFile, lock);
    Map<String, String> env = new java.util.HashMap<>(FAKE_CLI_ENV);
    env.put("PATH", shim + ":" + System.getenv("PATH"));
    env.put("FAKE_PNPM_LOCK", lockFile.toString());
    // pnpm freezes the lock wherever CI is set; the step passes --no-frozen-lockfile for that.
    env.put("CI", "true");
    return env;
  }

  @Test
  public void aPnpmRepositoryIsBumpedInItsManifestAndRelockedByPnpmAlone(@TempDir Path dir)
      throws Exception {
    assumeTrue(Scratch.available("node"), "node is not installed on this host");
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    scratch.foldWith(
        Map.of("web/package.json", PNPM_MANIFEST, "web/pnpm-lock.yaml", "lockfileVersion: '9.0'\n"),
        Map.of());
    Path calls = dir.resolve("calls");
    // A tarball on the platform's own mirror is no foreign origin.
    String lock =
        pnpmLock("https://mirror.qits.example.invalid/npm/npmjs/left-pad/-/left-pad-1.3.0.tgz");
    Result run =
        scratch.runStep(
            "bash",
            dependencyBumpStep(fakeChangelogCli(dir.resolve("store"), "", 0)),
            bumpPayload(scratch, PNPM_CHANGES, "\"web/package.json\",\"web/pnpm-lock.yaml\""),
            fakeLockTools(dir, calls, lock));

    assertEquals(0, run.exit, run.output);
    String pushed = scratch.originRev("refs/heads/" + BUMP_BRANCH);
    assertEquals(
        "bump(qits-978): 2 dependencies",
        scratch.git(scratch.origin, "log", "-1", "--format=%s", pushed));
    assertEquals(
        "web/package.json\nweb/pnpm-lock.yaml",
        scratch.git(scratch.origin, "diff-tree", "--no-commit-id", "--name-only", "-r", pushed));
    // Each specifier keeps its shape AND its section, and the file its indent and its newline.
    assertEquals(
        PNPM_MANIFEST.replace("\"^1.1.0\"", "\"^1.3.0\"").replace("\"7.0.0\"", "\"7.0.1\""),
        scratch.git(scratch.origin, "show", pushed + ":web/package.json") + "\n");
    assertEquals(lock.strip(), scratch.git(scratch.origin, "show", pushed + ":web/pnpm-lock.yaml"));
    // pnpm, once per change, in the manifest's directory, lockfile-only, under both registries.
    String once =
        scratch.work.toRealPath().resolve("web")
            + "\ninstall --lockfile-only --ignore-scripts --no-frozen-lockfile\n"
            + "https://mirror.qits.example.invalid/npm/npmjs/\n"
            + "https://registry.qits.example.invalid/artifacts/npm/npm/\n";
    assertEquals(once + once, Files.readString(calls.resolve("pnpm")));
    assertFalse(Files.exists(calls.resolve("npm")), "npm never runs beside a pnpm-lock.yaml");
  }

  @Test
  public void aPnpmLockRecordingAForeignTarballFailsTheBumpAndPushesNothing(@TempDir Path dir)
      throws Exception {
    assumeTrue(Scratch.available("node"), "node is not installed on this host");
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    scratch.foldWith(
        Map.of("web/package.json", PNPM_MANIFEST, "web/pnpm-lock.yaml", "lockfileVersion: '9.0'\n"),
        Map.of());
    String foreign = "https://registry.npmjs.org/left-pad/-/left-pad-1.3.0.tgz";
    Result run =
        scratch.runStep(
            "bash",
            dependencyBumpStep(fakeChangelogCli(dir.resolve("store"), "", 0)),
            bumpPayload(scratch, PNPM_CHANGES, "\"web/package.json\",\"web/pnpm-lock.yaml\""),
            fakeLockTools(dir, dir.resolve("calls"), pnpmLock(foreign)));

    assertEquals(1, run.exit, run.output);
    assertTrue(
        run.output.contains(
            "web/pnpm-lock.yaml resolves packages outside https://registry.qits.example.invalid"),
        run.output);
    assertTrue(run.output.contains("  " + foreign + "\n"), run.output);
    assertFalse(run.output.contains("bumped left-pad"), run.output);
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BUMP_BRANCH), "nothing was pushed");
  }

  @Test
  public void aPackageLockBesideAPnpmLockKeepsTheBumpOnNpm(@TempDir Path dir) throws Exception {
    assumeTrue(Scratch.available("node"), "node is not installed on this host");
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    scratch.foldWith(
        Map.of(
            "web/package.json", PNPM_MANIFEST,
            "web/package-lock.json", "{}\n",
            "web/pnpm-lock.yaml", "lockfileVersion: '9.0'\n"),
        Map.of());
    Path calls = dir.resolve("calls");
    String oneChange = "[" + PNPM_CHANGES.substring(1, PNPM_CHANGES.indexOf("},") + 1) + "]";
    Result run =
        scratch.runStep(
            "bash",
            dependencyBumpStep(fakeChangelogCli(dir.resolve("failing"), "", 1)),
            bumpPayload(scratch, oneChange, "\"web/package.json\",\"web/package-lock.json\""),
            fakeLockTools(dir, calls, pnpmLock("unused")));

    // The fake npm edits nothing, so the run is a no-op - what matters is who was asked.
    assertEquals(0, run.exit, run.output);
    assertTrue(
        Files.readString(calls.resolve("npm"))
            .contains("install --package-lock-only --no-audit --no-fund --save-exact=false "
                + "--save-prefix=^ left-pad@1.3.0\n"),
        Files.readString(calls.resolve("npm")));
    assertFalse(Files.exists(calls.resolve("pnpm")), "pnpm never runs beside a package-lock.json");
  }

  @Test
  public void anNpmManifestWithNeitherLockBesideItFailsTheBump(@TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    scratch.foldWith(Map.of("web/package.json", PNPM_MANIFEST), Map.of());
    Result run =
        scratch.runStep(
            "bash",
            dependencyBumpStep(fakeChangelogCli(dir.resolve("store"), "", 0)),
            bumpPayload(scratch, PNPM_CHANGES, "\"web/package.json\""),
            fakeLockTools(dir, dir.resolve("calls"), pnpmLock("unused")));

    assertEquals(1, run.exit, run.output);
    assertTrue(
        run.output.contains("neither package-lock.json nor pnpm-lock.yaml beside web/package.json"),
        run.output);
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BUMP_BRANCH), "nothing was pushed");
  }

  // --- the estate-pins kind, run (qits-1258) -------------------------------------------------------

  private static final String ESTATE_PINS_PATH =
      "ci/src/main/resources/platform-pipelines/automations/estate-pins.yml";

  private static final String ESTATE_PINS_BRANCH = "maintenance/automations/estate-pins/abc";

  /**
   * The packaged kind file's own step, composed exactly as the platform composes it — with its CLI
   * download pointed at {@code store}, the seam {@link #aQitsCliKindRunsTheScriptWithThePinnedCliOnPath}
   * uses.
   */
  private static String estatePinsStep(Path store) throws Exception {
    String kindFile = Files.readString(Path.of("..").resolve(ESTATE_PINS_PATH));
    String composed = CiAutomationComposer.compose("estate-pins", ESTATE_PINS_PATH, kindFile);
    return new CiEventTriggerParser()
        .parse(ESTATE_PINS_PATH, composed)
        .pipeline()
        .steps()
        .get(0)
        .script()
        .replace(CiReleaseComposer.CLI_DOWNLOAD_BASE, "file://" + store + "/");
  }

  private static String estatePinsPayload(Scratch scratch, String changes, String paths) {
    return scratch
        .payload(ESTATE_PINS_BRANCH, scratch.fold, paths)
        .replace("}", ",\"changes\":" + changes + "}");
  }

  @Test
  public void aGitlinkChangeIsAppliedAndCommittedAsABump(@TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "estate-pins", "bump");
    // The sibling a gitlink names, beside the origin: its url is derived from the run's own.
    Path sibling = dir.resolve("scratch").resolve("qits-sibling");
    scratch.git(dir, "init", "-q", "-b", "main", sibling.toString());
    scratch.git(
        sibling, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "one");
    // Annotated, so the entry has to be peeled to the commit.
    scratch.git(sibling, "-c", "user.name=t", "-c", "user.email=t@t", "tag", "-a", "-m", "r", "2026.2.2");
    String released = scratch.git(sibling, "rev-parse", "2026.2.2^{commit}");

    String changes =
        "[{\"ecosystem\":\"gitlink\",\"manifestPath\":\"components/qits-sibling\","
            + "\"name\":\"qits-sibling\",\"to\":\"2026.2.2\",\"location\":\"gitlink:components/qits-sibling\"}]";
    Path store = fakeChangelogCli(dir.resolve("store"), "chore(qits-1): ", 0);
    Path applied = dir.resolve("applied.tsv");
    Result run =
        scratch.runStep(
            "bash",
            estatePinsStep(store),
            estatePinsPayload(scratch, changes, "\"components/qits-sibling\""),
            fakeCliEnv(applied));

    assertEquals(0, run.exit, run.output);
    String pushed = scratch.originRev("refs/heads/" + ESTATE_PINS_BRANCH);
    assertEquals(scratch.fold, scratch.git(scratch.origin, "rev-parse", pushed + "^"), "one commit");
    // The tickets head the subject; bump(<item>) behind them is the platform's, never the CLI's
    // bump(<group>).
    assertEquals(
        "chore(qits-1): bump(qits-978): 1 dependencies",
        scratch.git(scratch.origin, "log", "-1", "--format=%s", pushed));
    // The gitlink entry, at the tag's COMMIT, created with no prior entry at that path.
    assertEquals(
        "160000 commit " + released + "\tcomponents/qits-sibling",
        scratch.git(scratch.origin, "ls-tree", pushed, "components/qits-sibling"));
    assertEquals("gitlink\tqits-sibling\n", Files.readString(applied));
    // qits-2305, THE REGRESSION GUARD: the tag was resolved with ls-remote, never fetched into the
    // wrapper - which shares no history with a sibling and so used to pull all of it. Neither the
    // commit nor the annotated tag object is in the step's clone or the origin it pushed to.
    String tag = scratch.git(sibling, "rev-parse", "refs/tags/2026.2.2");
    for (Path repo : List.of(scratch.work, scratch.origin)) {
      assertFalse(scratch.hasObject(repo, released), repo + " holds the sibling's commit");
      assertFalse(scratch.hasObject(repo, tag), repo + " holds the sibling's tag");
    }
  }

  @Test
  public void anEstatePinToALightweightTagPinsItsCommit(@TempDir Path dir) throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "estate-pins", "bump");
    String old = sibling(scratch, dir);
    Path sibling = dir.resolve("scratch").resolve("qits-sibling");
    scratch.git(
        sibling, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "two");
    String released = scratch.git(sibling, "rev-parse", "HEAD");
    // Lightweight: the ref names the commit itself, and there is no peeled `^{}` line to prefer.
    scratch.git(sibling, "tag", "2026.2.2");
    // A tag whose name ENDS like the one asked for, on another commit: ls-remote matches patterns
    // as ref-name tails, so only an exact match may be read.
    scratch.git(sibling, "tag", "x/refs/tags/2026.2.2", old);
    scratch.foldWith(Map.of(), Map.of("libs/old", old));

    String changes =
        "[{\"ecosystem\":\"gitlink\",\"manifestPath\":\"libs/old\",\"name\":\"qits-sibling\","
            + "\"to\":\"2026.2.2\"}]";
    Result run =
        scratch.runStep(
            "bash",
            estatePinsStep(fakeChangelogCli(dir.resolve("store"), "", 0)),
            estatePinsPayload(scratch, changes, "\"libs/old\""),
            FAKE_CLI_ENV);

    assertEquals(0, run.exit, run.output);
    String pushed = scratch.originRev("refs/heads/" + ESTATE_PINS_BRANCH);
    assertEquals(
        "160000 commit " + released + "\tlibs/old",
        scratch.git(scratch.origin, "ls-tree", pushed, "libs/old"));
    assertFalse(scratch.hasObject(scratch.work, released), "the wrapper holds the sibling's commit");
  }

  @Test
  public void anEstatePinToATagTheSiblingLacksFailsAndPushesNothing(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "estate-pins", "bump");
    String old = sibling(scratch, dir);
    release(scratch, dir);
    scratch.foldWith(Map.of(), Map.of("libs/old", old));

    String changes =
        "[{\"ecosystem\":\"gitlink\",\"manifestPath\":\"libs/old\",\"name\":\"qits-sibling\","
            + "\"to\":\"2026.9.9\"}]";
    Result run =
        scratch.runStep(
            "bash",
            estatePinsStep(fakeChangelogCli(dir.resolve("store"), "", 0)),
            estatePinsPayload(scratch, changes, "\"libs/old\""),
            FAKE_CLI_ENV);

    assertEquals(1, run.exit, run.output);
    assertTrue(
        run.output.contains("no tag 2026.9.9 in " + scratch.root.resolve("qits-sibling")), run.output);
    assertFalse(run.output.contains("bumped qits-sibling"), run.output);
    assertEquals(
        "", scratch.originRevOrEmpty("refs/heads/" + ESTATE_PINS_BRANCH), "nothing was pushed");
  }

  @Test
  public void anEstatePinToASiblingThatCannotBeReadFailsAndPushesNothing(@TempDir Path dir)
      throws Exception {
    // No sibling repository at all: ls-remote itself fails, which is not "no such tag".
    Scratch scratch = new Scratch(dir.resolve("scratch"), "estate-pins", "bump");
    scratch.foldWith(Map.of("pom.xml", POM), Map.of());
    String changes =
        "[{\"ecosystem\":\"gitlink\",\"manifestPath\":\"libs/old\",\"name\":\"qits-sibling\","
            + "\"to\":\"2026.2.2\"}]";
    Result run =
        scratch.runStep(
            "bash",
            estatePinsStep(fakeChangelogCli(dir.resolve("store"), "", 0)),
            estatePinsPayload(scratch, changes, "\"libs/old\""),
            FAKE_CLI_ENV);

    assertEquals(1, run.exit, run.output);
    assertTrue(
        run.output.contains(
            "could not read " + scratch.root.resolve("qits-sibling") + " to resolve tag 2026.2.2"),
        run.output);
    assertEquals(
        "", scratch.originRevOrEmpty("refs/heads/" + ESTATE_PINS_BRANCH), "nothing was pushed");
  }

  @Test
  public void aMavenOrNpmOrDockerChangeIsRefusedAndNothingIsPushed(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir, "estate-pins", "bump");
    scratch.foldWith(Map.of("pom.xml", POM), Map.of());
    String step = estatePinsStep(fakeChangelogCli(dir.resolve("store"), "", 0));
    Map<String, String> refusals =
        Map.of(
            "a maven change",
            "[{\"ecosystem\":\"maven\",\"manifestPath\":\"pom.xml\",\"name\":\"x:y\",\"to\":\"1\","
                + "\"location\":\"property:quarkus.version\"}]",
            "an npm change",
            "[{\"ecosystem\":\"npm\",\"manifestPath\":\"package.json\",\"name\":\"left-pad\","
                + "\"to\":\"1.3.0\"}]",
            "a docker change",
            "[{\"ecosystem\":\"docker\",\"manifestPath\":\"Dockerfile\",\"name\":\"x\",\"to\":\"1\"}]");
    for (Map.Entry<String, String> refusal : refusals.entrySet()) {
      Result run =
          scratch.runStep(
              "bash", step, estatePinsPayload(scratch, refusal.getValue(), "\"pom.xml\""), FAKE_CLI_ENV);
      assertEquals(1, run.exit, refusal.getKey() + ":\n" + run.output);
      assertTrue(
          run.output.contains("estate-pins writes gitlink pins only"),
          refusal.getKey() + ":\n" + run.output);
      assertFalse(run.output.contains("pushed "), refusal.getKey() + ":\n" + run.output);
    }
    assertEquals(
        "", scratch.originRevOrEmpty("refs/heads/" + ESTATE_PINS_BRANCH), "nothing was pushed");
  }

  // --- a populated submodule, run (qits-1696) ------------------------------------------------------

  /**
   * The sibling a gitlink names, beside the origin, with one commit; returns its sha. {@link
   * #release} adds the tagged one after it.
   */
  private static String sibling(Scratch scratch, Path dir) throws Exception {
    Path sibling = dir.resolve("scratch").resolve("qits-sibling");
    scratch.git(dir, "init", "-q", "-b", "main", sibling.toString());
    scratch.git(
        sibling, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "one");
    return scratch.git(sibling, "rev-parse", "HEAD");
  }

  /** A second sibling commit, tagged {@code 2026.2.2} - annotated, so the entry has to be peeled. */
  private static String release(Scratch scratch, Path dir) throws Exception {
    Path sibling = dir.resolve("scratch").resolve("qits-sibling");
    scratch.git(
        sibling, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "two");
    scratch.git(sibling, "-c", "user.name=t", "-c", "user.email=t@t", "tag", "-a", "-m", "r", "2026.2.2");
    return scratch.git(sibling, "rev-parse", "2026.2.2^{commit}");
  }

  /**
   * What qits-ci-daemon's worktree does before every step since qits-1541: the submodule at {@code
   * path} checked out, at {@code sha}. Made before {@link #release}, so the checkout lacks the
   * tag's commit, as a shallow one would.
   */
  private static void populate(Scratch scratch, Path dir, String path, String sha) throws Exception {
    Path checkout = scratch.work.resolve(path);
    scratch.git(
        dir, "clone", "-q", dir.resolve("scratch").resolve("qits-sibling").toString(), checkout.toString());
    scratch.git(checkout, "checkout", "-q", "--detach", sha);
  }

  private static final String GITMODULES =
      "[submodule \"qits-sibling\"]\n"
          + "\tpath = service/src/main/webui\n"
          + "\turl = ../qits-sibling.git\n"
          + "\tignore = all\n";

  private static final String WEBUI_CHANGE =
      "{\"ecosystem\":\"gitlink\",\"manifestPath\":\"service/src/main/webui\",\"name\":\"qits-sibling\","
          + "\"to\":\"2026.2.2\",\"location\":\"gitlink:service/src/main/webui\"}";

  @Test
  public void aPopulatedSubmoduleIsMovedToTheTagAndItsGitlinkCommitted(@TempDir Path dir)
      throws Exception {
    // Run ca51e52f's shape: a pom and the frontend gitlink, the submodule checked out at main's
    // pin. The commit used to hold the pom alone, after a `bumped` line for the gitlink.
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    String old = sibling(scratch, dir);
    scratch.foldWith(
        Map.of("pom.xml", POM, ".gitmodules", GITMODULES), Map.of("service/src/main/webui", old));
    populate(scratch, dir, "service/src/main/webui", old);
    String released = release(scratch, dir);

    String changes = "[" + ONE_PROPERTY.substring(1, ONE_PROPERTY.length() - 1) + "," + WEBUI_CHANGE + "]";
    Result run =
        scratch.runStep(
            "bash",
            dependencyBumpStep(fakeChangelogCli(dir.resolve("store"), "", 0)),
            bumpPayload(scratch, changes, "\"pom.xml\",\"service/src/main/webui\""),
            FAKE_CLI_ENV);

    assertEquals(0, run.exit, run.output);
    assertTrue(run.output.contains("bumped qits-sibling to 2026.2.2 in service/src/main/webui"), run.output);
    String pushed = scratch.originRev("refs/heads/" + BUMP_BRANCH);
    assertEquals(
        "pom.xml\nservice/src/main/webui",
        scratch.git(scratch.origin, "diff-tree", "--no-commit-id", "--name-only", "-r", pushed));
    assertEquals(
        "160000 commit " + released + "\tservice/src/main/webui",
        scratch.git(scratch.origin, "ls-tree", pushed, "service/src/main/webui"));
  }

  @Test
  public void aGitlinkThatDidNotStageAtTheTagFailsTheBumpBeforeItSaysBumped(@TempDir Path dir)
      throws Exception {
    // A git whose `add` puts the old commit back over the entry - the incident, whatever its next
    // cause. The step stops on the gitlink, before `bumped`, and commits nothing.
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    String old = sibling(scratch, dir);
    scratch.foldWith(Map.of("pom.xml", POM), Map.of("libs/old", old));
    release(scratch, dir);
    Path shim = dir.resolve("shim");
    Files.createDirectories(shim);
    Path git = shim.resolve("git");
    Files.writeString(
        git,
        "#!/bin/sh\n"
            + "\"$REAL_GIT\" \"$@\" || exit $?\n"
            + "if [ \"$1\" = add ]; then\n"
            + "  exec \"$REAL_GIT\" update-index --cacheinfo \"160000," + old + ",libs/old\"\n"
            + "fi\n");
    assertTrue(git.toFile().setExecutable(true));
    Map<String, String> env = new java.util.HashMap<>(FAKE_CLI_ENV);
    env.put("REAL_GIT", realGit());
    env.put("PATH", shim + ":" + System.getenv("PATH"));

    String changes =
        "[" + ONE_PROPERTY.substring(1, ONE_PROPERTY.length() - 1) + ","
            + "{\"ecosystem\":\"gitlink\",\"manifestPath\":\"libs/old\",\"name\":\"qits-sibling\","
            + "\"to\":\"2026.2.2\"}]";
    Result run =
        scratch.runStep(
            "bash",
            dependencyBumpStep(fakeChangelogCli(dir.resolve("store"), "", 0)),
            bumpPayload(scratch, changes, "\"pom.xml\",\"libs/old\""),
            env);

    assertEquals(1, run.exit, run.output);
    assertTrue(run.output.contains("the gitlink at libs/old did not stage at "), run.output);
    assertFalse(run.output.contains("bumped qits-sibling"), run.output);
    assertEquals("", scratch.originRevOrEmpty("refs/heads/" + BUMP_BRANCH), "nothing was pushed");
  }

  /** The git on this host's PATH, which the shim above hands every call on to. */
  private static String realGit() {
    for (String entry : System.getenv("PATH").split(":")) {
      Path candidate = Path.of(entry).resolve("git");
      if (Files.isExecutable(candidate)) {
        return candidate.toString();
      }
    }
    throw new AssertionError("no git on PATH");
  }

  @Test
  public void aPopulatedSubmoduleNobodyBumpedIsNotAChangeOfTheRun(@TempDir Path dir)
      throws Exception {
    // The fold already holds the pom's pin and moved the gitlink off main's, which the populated
    // checkout still sits at: no change of this run, so the CLI - failing here - is never asked.
    Scratch scratch = new Scratch(dir.resolve("scratch"), "dependency-bump", "bump");
    String old = sibling(scratch, dir);
    populate(scratch, dir, "service/src/main/webui", old);
    String released = release(scratch, dir);
    scratch.foldWith(
        Map.of("pom.xml", POM.replace("3.1.0", "3.2.0"), ".gitmodules", GITMODULES),
        Map.of("service/src/main/webui", released));
    Result run =
        scratch.runStep(
            "bash",
            dependencyBumpStep(fakeChangelogCli(dir.resolve("failing"), "", 1)),
            bumpPayload(scratch, ONE_PROPERTY, "\"pom.xml\""),
            FAKE_CLI_ENV);

    assertEquals(0, run.exit, run.output);
    assertTrue(run.output.contains("unchanged"), run.output);
    assertFalse(run.output.contains("fake qits"), run.output);
  }

  @Test
  public void anEstatePinOverAPopulatedSubmoduleIsMovedToTheTagAndCommitted(@TempDir Path dir)
      throws Exception {
    Scratch scratch = new Scratch(dir.resolve("scratch"), "estate-pins", "bump");
    String old = sibling(scratch, dir);
    scratch.foldWith(Map.of(".gitmodules", GITMODULES), Map.of("service/src/main/webui", old));
    populate(scratch, dir, "service/src/main/webui", old);
    String released = release(scratch, dir);

    Result run =
        scratch.runStep(
            "bash",
            estatePinsStep(fakeChangelogCli(dir.resolve("store"), "", 0)),
            estatePinsPayload(scratch, "[" + WEBUI_CHANGE + "]", "\"service/src/main/webui\""),
            FAKE_CLI_ENV);

    assertEquals(0, run.exit, run.output);
    String pushed = scratch.originRev("refs/heads/" + ESTATE_PINS_BRANCH);
    assertEquals(
        "160000 commit " + released + "\tservice/src/main/webui",
        scratch.git(scratch.origin, "ls-tree", pushed, "service/src/main/webui"));
    // qits-2305: the tag's commit was fetched into the SUBMODULE's own repository, which the
    // checkout needs, and moved there - and never into the wrapper's.
    Path checkout = scratch.work.resolve("service/src/main/webui");
    assertTrue(scratch.hasObject(checkout, released), "the submodule lacks the tag's commit");
    assertEquals(released, scratch.git(checkout, "rev-parse", "HEAD"));
    assertFalse(scratch.hasObject(scratch.work, released), "the wrapper holds the sibling's commit");
  }

  // --- the scratch origin ------------------------------------------------------------------------

  private record Result(int exit, String output) {}

  /** An origin holding {@code main} and a fold on {@code release/abc}, and a clone of main. */
  private static final class Scratch {
    final Path root;
    final Path origin;
    final Path seed;
    final Path work;
    final Path home;
    final String kind;
    final String commitType;
    String fold;

    Scratch(Path root) throws Exception {
      this(root, "test-kind", null);
    }

    /** The same origin, for a step composed as {@code kind} with this {@code commit-type}. */
    Scratch(Path root, String kind, String commitType) throws Exception {
      this(root, kind, commitType, "feat(qits-978): fold a source branch");
    }

    /**
     * The same origin, with the fold's own commit carrying {@code foldSubject} rather than the
     * typed, ticket-named one every other test builds on — the no-item fallback's own fixture:
     * nothing in the fold's newest 200 subjects names a work item, and the payload below names none
     * either, so {@code $item} is empty when the postlude composes the subject.
     */
    Scratch(Path root, String kind, String commitType, String foldSubject) throws Exception {
      assumeTrue(available("jq"), "jq is not installed on this host");
      this.root = root;
      this.kind = kind;
      this.commitType = commitType;
      Files.createDirectories(root);
      origin = root.resolve("origin.git");
      seed = root.resolve("seed");
      work = root.resolve("work");
      home = root.resolve("home");
      Files.createDirectories(home);
      git(root, "init", "-q", "--bare", "--initial-branch=main", origin.toString());
      git(root, "init", "-q", "-b", "main", seed.toString());
      Files.writeString(seed.resolve("README.md"), "main\n");
      git(seed, "add", "README.md");
      commit(seed, "chore: start");
      git(seed, "push", "-q", origin.toString(), "main");
      git(seed, "checkout", "-q", "-b", "release/abc");
      Files.writeString(seed.resolve("feature.txt"), "folded\n");
      git(seed, "add", "feature.txt");
      commit(seed, foldSubject);
      git(seed, "push", "-q", origin.toString(), "release/abc");
      fold = git(seed, "rev-parse", "HEAD");
      // The step's own clone is of main: the run is recorded at main's head.
      git(root, "clone", "-q", "-b", "main", origin.toString(), work.toString());
    }

    void advanceFold() throws Exception {
      Files.writeString(seed.resolve("feature.txt"), "refolded\n");
      git(seed, "add", "feature.txt");
      commit(seed, "feat(qits-978): fold again");
      git(seed, "push", "-q", origin.toString(), "release/abc");
      fold = git(seed, "rev-parse", "HEAD");
    }

    /**
     * One more commit on the fold, writing {@code files} and pointing {@code gitlinks} (path to
     * commit sha) — a gitlink is an index entry, so the seed needs none of the sibling's objects.
     */
    void foldWith(Map<String, String> files, Map<String, String> gitlinks) throws Exception {
      for (Map.Entry<String, String> file : files.entrySet()) {
        Path target = seed.resolve(file.getKey());
        Files.createDirectories(target.getParent());
        Files.writeString(target, file.getValue());
        git(seed, "add", file.getKey());
      }
      for (Map.Entry<String, String> link : gitlinks.entrySet()) {
        git(seed, "update-index", "--add", "--cacheinfo", "160000," + link.getValue() + "," + link.getKey());
      }
      commit(seed, "feat(qits-978): fold the manifests");
      git(seed, "push", "-q", origin.toString(), "release/abc");
      fold = git(seed, "rev-parse", "HEAD");
    }

    String payload(String branch, String foldSha, String paths) {
      return "{\"kind\":\"" + kind + "\",\"repository\":\"qits-target\",\"requestId\":\"abc\","
          + "\"foldSha\":\""
          + foldSha
          + "\",\"baseRef\":\"release/abc\",\"branch\":\""
          + branch
          + "\",\"commitPaths\":["
          + paths
          + "]}";
    }

    /**
     * The prefix every fixed file of a composed step shared, kind script included, before each run
     * got a directory of its own (qits-1563). Nothing composed carries it now; see {@link #runStep}.
     */
    static final String AUTOMATION_FILES = "/tmp/qits-automation";

    Result run(String shell, String kindScript, String payload) throws Exception {
      return run(shell, kindScript, payload, false, null, Map.of());
    }

    /**
     * Runs the composed step. With {@code qitsCli}, the download base is replaced by {@code store}
     * — the seam {@code QitsCliPinIT} uses, since no step can reach it — and {@code env} is added.
     */
    Result run(
        String shell,
        String kindScript,
        String payload,
        boolean qitsCli,
        String store,
        Map<String, String> extraEnv)
        throws Exception {
      String step =
          CiAutomationComposer.step(kind, "test-image", kindScript, qitsCli, commitType);
      if (store != null) {
        step = step.replace(CiReleaseComposer.CLI_DOWNLOAD_BASE, store);
      }
      return runStep(shell, step, payload, extraEnv);
    }

    /** Where {@link #hermetic} moves anything that would land on a fixed {@code /tmp} path. */
    String automationFiles() {
      // Not "qits-automation": a run's own mktemp directory under $TMPDIR (this root) starts with
      // that, and the output rewrite in runStep would then rename it.
      return root.resolve("fenced-qits-automation").toAbsolutePath().toString();
    }

    /**
     * A step's text with every fixed host path moved into the scratch directory. The CLI goes
     * there, never the host's /tmp/qits-bin (qits-1178): a QA step running these tests keeps the
     * real CLI there for its output check. Any /tmp/qits-automation* path goes there too
     * (qits-1563): a QA or automation step running these tests is itself executing a composed
     * step, and bash reads a script as it runs, so rewriting its file mid-step breaks the step that
     * runs the suite. A composed step names no such path any more — its files are in a mktemp
     * directory under $TMPDIR, which {@link #runStep} points here — so this is a no-op today and a
     * fence should one ever come back: the isolation test then sees two runs sharing the fenced
     * path, rather than the host's /tmp being written.
     */
    String hermetic(String step) {
      // The CLI cache (qits-2101) goes to a directory that does not exist, which turns it off: a
      // QA step running these tests may have the real ci-daemon volume mounted.
      return step.replace(
              CiReleaseComposer.CLI_DIR, root.resolve("qits-bin").toAbsolutePath().toString())
          .replace(
              CiReleaseComposer.CLI_CACHE_DIR,
              root.resolve("no-cli-cache").toAbsolutePath().toString())
          .replace(AUTOMATION_FILES, automationFiles());
    }

    /** Runs a step's whole text, composed elsewhere — a packaged kind file's, say. */
    Result runStep(String shell, String step, String payload, Map<String, String> extraEnv)
        throws Exception {
      Path script = Files.createTempFile(root, "step", ".sh");
      // The step's output names fenced paths by the shipped ones again, so assertions read those.
      String automationFiles = automationFiles();
      Files.writeString(script, hermetic(step), StandardCharsets.UTF_8);
      ProcessBuilder builder =
          new ProcessBuilder(shell, script.toString()).directory(work.toFile()).redirectErrorStream(true);
      Map<String, String> env = builder.environment();
      env.keySet().removeIf(name -> name.startsWith("QITS_") || name.startsWith("GIT_"));
      env.put("HOME", home.toString());
      // The run's private directory is made under $TMPDIR (qits-1563): the scratch root, so a run
      // leaves nothing in the host's /tmp.
      env.put("TMPDIR", root.toAbsolutePath().toString());
      env.put("GIT_CONFIG_NOSYSTEM", "1");
      env.put("GIT_CONFIG_GLOBAL", "/dev/null");
      env.put("QITS_DOMAIN", "example.invalid");
      env.put("QITS_CI_REPOSITORY_URL", origin.toString());
      env.put("QITS_EVENT_NAME", CiAutomationComposer.EVENT);
      env.put("QITS_EVENT_PAYLOAD", payload);
      env.putAll(extraEnv);
      Process process = builder.start();
      String output =
          new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
              .replace(automationFiles, AUTOMATION_FILES);
      assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the step did not return");
      // Every run starts again from the clone's main, as a fresh step container would.
      // Forced: a step that failed mid-apply leaves its edits behind, as a dead container would.
      git(work, "checkout", "-q", "-f", "--detach", "origin/main");
      git(work, "reset", "-q", "--hard");
      git(work, "clean", "-qfdx");
      return new Result(process.exitValue(), output);
    }

    String originRev(String ref) throws Exception {
      return git(origin, "rev-parse", "--verify", ref);
    }

    String originRevOrEmpty(String ref) throws Exception {
      Process process = start(origin, "rev-parse", "--verify", "-q", ref);
      String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
      assertTrue(process.waitFor(30, TimeUnit.SECONDS));
      return process.exitValue() == 0 ? out : "";
    }

    /**
     * Whether {@code repo}'s object store holds {@code sha} (qits-2305): a gitlink's sibling commit
     * must never land in the wrapper, only in a populated submodule's own gitdir.
     */
    boolean hasObject(Path repo, String sha) throws Exception {
      Process process = start(repo, "cat-file", "-e", sha + "^{object}");
      process.getInputStream().readAllBytes();
      assertTrue(process.waitFor(30, TimeUnit.SECONDS));
      return process.exitValue() == 0;
    }

    String git(Path dir, String... args) throws Exception {
      Process process = start(dir, args);
      String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
      assertTrue(process.waitFor(30, TimeUnit.SECONDS));
      assertEquals(0, process.exitValue(), "git " + String.join(" ", args) + ":\n" + out);
      return out;
    }

    private void commit(Path repo, String message) throws Exception {
      git(repo, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", message);
    }

    private static Process start(Path dir, String... args) throws Exception {
      List<String> command = new ArrayList<>();
      command.add("git");
      command.addAll(List.of(args));
      ProcessBuilder builder = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true);
      builder.environment().put("GIT_CONFIG_NOSYSTEM", "1");
      builder.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
      return builder.start();
    }

    private static boolean available(String program) {
      try {
        Process process = new ProcessBuilder(program, "--version").redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        return process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0;
      } catch (Exception e) {
        return false;
      }
    }
  }
}
