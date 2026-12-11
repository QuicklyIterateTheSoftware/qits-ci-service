package eu.wohlben.qits.ci.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.control.CiConfigSource.EventTriggerFile;
import eu.wohlben.qits.ci.control.CiPipeline.CiStepDecl;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The packaged platform pipelines, as a set: every file under {@code
 * ci/src/main/resources/platform-pipelines/} is in this jar, byte for byte, parses as an event
 * trigger, and its step scripts pass {@code bash -n}.
 *
 * <p>It also carries the commit-guard check that lived in the wrapper's {@code release.yml} while
 * the bump pipeline was a wrapper file: every {@code git diff --cached --quiet} guard in a platform
 * pipeline must spell {@code --ignore-submodules=none}, because a repository whose {@code
 * .gitmodules} says {@code ignore = all} otherwise hides a staged gitlink and the step commits
 * nothing, green. The behavioural half proves that reason still holds on this host's git.
 *
 * <p>Plain JUnit: parser and classpath, no application.
 */
public class PackagedPlatformPipelinesTest {

  /** This module's own copy, relative to the {@code ci} module surefire runs in. */
  private static final Path SOURCE = Path.of("src", "main", "resources", "platform-pipelines");

  /** The release archetypes, this module's own resources too since qits-1155. */
  private static final Path RELEASE_ARCHETYPES =
      Path.of("src", "main", "resources", "release-archetypes");

  private final CiEventTriggerParser triggerParser = new CiEventTriggerParser();

  private static Set<String> namesOnDisk() throws Exception {
    try (Stream<Path> files = Files.list(SOURCE)) {
      Set<String> names = new TreeSet<>();
      files
          .map(path -> path.getFileName().toString())
          .filter(name -> name.endsWith(".yml"))
          .forEach(name -> names.add(name.substring(0, name.length() - ".yml".length())));
      return names;
    }
  }

  @Test
  public void thePackagedSetIsExactlyTheFilesOnDisk() throws Exception {
    assertEquals(namesOnDisk(), new TreeSet<>(CiPlatformPipelines.PACKAGED));
  }

  @Test
  public void everyPipelineIsOnTheClasspathByteForByte() throws Exception {
    for (String name : CiPlatformPipelines.PACKAGED) {
      String resource = CiPlatformPipelines.PACKAGED_DIR + name + ".yml";
      try (InputStream in = getClass().getClassLoader().getResourceAsStream(resource)) {
        assertNotNull(in, resource + " is not packaged");
        assertEquals(
            Files.readString(SOURCE.resolve(name + ".yml")),
            new String(in.readAllBytes(), StandardCharsets.UTF_8),
            resource + " differs from its file: Maven must not filter a pipeline");
      }
    }
  }

  @Test
  public void theAutomationSetIsExactlyTheKindFilesOnDisk() throws Exception {
    Set<String> kinds = new TreeSet<>();
    try (Stream<Path> files = Files.list(SOURCE.resolve("automations"))) {
      files
          .map(path -> path.getFileName().toString())
          .filter(name -> name.endsWith(".yml"))
          .forEach(name -> kinds.add(name.substring(0, name.length() - ".yml".length())));
    }
    assertEquals(kinds, new TreeSet<>(CiPlatformPipelines.AUTOMATIONS));
  }

  @Test
  public void everyKindFileIsOnTheClasspathByteForByte() throws Exception {
    for (String kind : CiPlatformPipelines.AUTOMATIONS) {
      String resource =
          CiPlatformPipelines.PACKAGED_DIR + CiPlatformPipelines.AUTOMATIONS_DIR + kind + ".yml";
      try (InputStream in = getClass().getClassLoader().getResourceAsStream(resource)) {
        assertNotNull(in, resource + " is not packaged: ci/pom.xml must include automations/");
        assertEquals(
            Files.readString(SOURCE.resolve("automations").resolve(kind + ".yml")),
            new String(in.readAllBytes(), StandardCharsets.UTF_8),
            resource + " differs from its file: Maven must not filter a kind file");
      }
    }
  }

  @Test
  public void everyPipelineParsesAndItsScriptsPassBashN(@TempDir Path dir) throws Exception {
    for (EventTriggerFile file : packaged()) {
      CiEventTrigger trigger = triggerParser.parse(file.path(), file.content());
      assertFalse(trigger.pipeline().steps().isEmpty(), file.path() + " declares no step");
      assertEquals(null, trigger.checkout(), file.path() + ": platform pipelines take no checkout:");
      for (CiStepDecl step : trigger.pipeline().steps()) {
        syntax(dir, step.script(), file.path());
      }
    }
  }

  @Test
  public void eachPipelineAnswersItsOwnEvent() {
    assertEquals(
        List.of(
            "MaintenanceBump",
            "ReleaseRequestAutomation",
            "ReleaseRequestAutomation",
            "ReleaseRequestAutomation",
            "ReleaseRequestAutomation",
            "ReleaseRequestAutomation",
            "ReleaseRequestAutomation",
            "ReleaseRequestAutomation",
            "ReleaseRequestAutomation",
            "ReleaseRequestAutomation"),
        packaged().stream()
            .map(file -> triggerParser.parse(file.path(), file.content()).eventName())
            .toList());
  }

  // --- qits-cli: true on a packaged pipeline (qits-893) -----------------------------------------

  @Test
  public void theMaintenanceBumpStepStartsWithTheHardCliFetch() throws Exception {
    EventTriggerFile bump =
        packaged().stream()
            .filter(file -> file.path().endsWith("maintenance-bump.yml"))
            .findFirst()
            .orElseThrow();
    assertTrue(
        Files.readString(SOURCE.resolve("maintenance-bump.yml")).contains("\nqits-cli: true\n"),
        "the file declares the CLI");
    assertFalse(bump.content().contains("\nqits-cli:"), "the key never reaches the trigger parser");
    List<CiStepDecl> steps = triggerParser.parse(bump.path(), bump.content()).pipeline().steps();
    assertEquals(1, steps.size(), "one step, so one commit");
    for (CiStepDecl step : steps) {
      StringBuilder fetch = new StringBuilder();
      CiReleaseComposer.cliFetch(fetch, step.image(), CiReleaseComposer.CliFetch.AUTOMATION);
      assertTrue(step.script().startsWith(CiPlatformPipelines.QITS_CLI_HEADER + fetch), step.script());
      assertTrue(
          step.script()
              .contains(
                  "qits changelog bump-message --group \"$group\" --applied /tmp/bump-applied.tsv"),
          step.script());
      assertTrue(step.script().contains("commit -q --cleanup=verbatim -F /tmp/bump-message.txt"));
      assertFalse(step.script().contains("printf 'bump(%s)"), "the message is the CLI's alone");
    }
  }

  @Test
  public void aPipelineWithoutQitsCliIsUnchangedAndAnyOtherValueOrShapeIsRefused() {
    String plain = "event: E\nsteps:\n  - image: alpine:3\n    script: |\n      echo hi\n";
    assertEquals(plain, CiPlatformPipelines.withQitsCli("p.yml", plain));
    String composed =
        CiPlatformPipelines.withQitsCli(
            "p.yml", "event: E\nqits-cli: true\nsteps:\n  - image: alpine:3\n    script: |\n      echo hi\n");
    assertTrue(
        composed.endsWith("\n      echo hi\n")
            && composed.contains("      " + CiPlatformPipelines.QITS_CLI_HEADER),
        composed);
    assertThrows(
        IllegalStateException.class,
        () ->
            CiPlatformPipelines.withQitsCli(
                "p.yml", "event: E\nqits-cli: yes-please\nsteps:\n  - image: a\n    script: |\n      x\n"));
    // An inline scalar has no block to prepend into: a broken build, never a step without its CLI.
    assertThrows(
        IllegalStateException.class,
        () ->
            CiPlatformPipelines.withQitsCli(
                "p.yml", "event: E\nqits-cli: true\nsteps:\n  - image: a\n    script: echo hi\n"));
  }

  // --- the composed screenshot-baselines automation ---------------------------------------------

  private static final String SCREENSHOT_KIND_PATH =
      "ci/src/main/resources/platform-pipelines/automations/screenshot-baselines.yml";

  private static String composedScreenshotBaselines() {
    return packaged().stream()
        .filter(file -> file.path().equals(SCREENSHOT_KIND_PATH))
        .findFirst()
        .orElseThrow(() -> new AssertionError(SCREENSHOT_KIND_PATH + " is not in the set"))
        .content();
  }

  @Test
  public void theScreenshotBaselinesKindIsComposedIntoOneAutomationStep(@TempDir Path dir)
      throws Exception {
    String composed = composedScreenshotBaselines();
    CiEventTrigger trigger = triggerParser.parse(SCREENSHOT_KIND_PATH, composed);
    assertEquals("ReleaseRequestAutomation", trigger.eventName());
    assertEquals(null, trigger.checkout(), "recorded at main's head, never at the fold");
    assertTrue(composed.contains("  - kind: { exact: 'screenshot-baselines' }\n"), composed);
    assertEquals(1, trigger.pipeline().steps().size());
    CiStepDecl step = trigger.pipeline().steps().get(0);
    assertEquals(null, step.image(), "image: is ignored, and no kind file declares one");
    assertEquals(1800, step.timeoutSeconds());
    // The kind's own script, between the prelude and the postlude, and valid shell on its own.
    String script = step.script();
    int body = script.indexOf("cat > " + CiAutomationComposer.KIND_SCRIPT);
    int npmCi = script.indexOf("npm ci --no-audit --no-fund");
    int prune = script.indexOf("npm run --if-present screenshots:prune");
    int add = script.indexOf("git add -A --");
    assertTrue(script.indexOf("superseded before start") < body, "the prelude comes first");
    assertTrue(body < script.indexOf("no test:browser script"));
    assertTrue(script.indexOf("no test:browser script") < npmCi);
    assertTrue(npmCi < script.indexOf("UPDATE_SNAPSHOT=all npm run test:browser"));
    assertTrue(script.indexOf("UPDATE_SNAPSHOT=all npm run test:browser") < prune);
    // qits-3013: an opted-in repository uploads its baselines and refreshes their references after
    // the prune and before the postlude stages them, with the CLI the kind's `qits-cli: true` put
    // on PATH in the prelude, guarded. qits-3418: nothing is downloaded first, so no pull at all,
    // and the push keeps the reference of a screenshot the run did not render.
    int fetch = script.indexOf("this kind declares qits-cli: true");
    String guard = "if [ -d .baselines ]; then\n";
    int pushGuard = script.indexOf(guard);
    int push = script.indexOf("qits artifacts baselines push");
    assertTrue(fetch > 0 && fetch < body, "the CLI is fetched in the prelude");
    assertFalse(script.contains("qits artifacts baselines pull"), "CI never downloads (qits-3418)");
    assertTrue(prune < pushGuard && pushGuard < push, "the push is guarded and follows the prune");
    assertTrue(
        script.indexOf("--keep-missing '**/__screenshots__/**'", push) > push,
        "a screenshot the run did not render keeps its reference");
    assertTrue(push < add, "the upload happens before the postlude stages and pushes");
    assertTrue(prune < add, "the postlude stages after the kind's script");
    String kindScript =
        script.substring(
            script.indexOf('\n', body) + 1,
            script.indexOf("\n" + CiAutomationComposer.HEREDOC_DELIMITER + "\n"));
    syntax(dir, kindScript, SCREENSHOT_KIND_PATH + " (the kind's script)");
  }

  @Test
  public void noKindFileCarriesRefHandlingOrCommitCode() throws Exception {
    for (String kind : CiPlatformPipelines.AUTOMATIONS) {
      String kindFile = Files.readString(SOURCE.resolve("automations/" + kind + ".yml"));
      List<String> forbidden =
          new java.util.ArrayList<>(
              List.of("git checkout", "git add", "git commit", "git push", "git reset"));
      // dependency-bump and estate-pins are the two kinds whose payload says what to change, and
      // whose gitlinks are read from a sibling (and fetched into a populated submodule only,
      // qits-2305): both are allowed it, confined, and asserted below.
      if (!kind.equals(DEPENDENCY_BUMP) && !kind.equals(ESTATE_PINS)) {
        forbidden.addAll(List.of("git fetch", "QITS_EVENT"));
      } else {
        // And one stage, of the gitlink alone, so the arm's guard reads what the postlude's own
        // add will commit (qits-1696). Nothing else of theirs stages.
        String gitlinkStage = "git add -A -- \"$manifest\"\n";
        assertEquals(
            2, kindFile.split(Pattern.quote(gitlinkStage), -1).length, kind + ": one gitlink stage");
        kindFile = kindFile.replace(gitlinkStage, "");
      }
      for (String word : forbidden) {
        assertFalse(
            kindFile.contains(word),
            kind + ": the composer owns refs and commits; the kind file says " + word);
      }
    }
  }

  @Test
  public void theComposedCommitGuardSeesAStagedGitlink() {
    Matcher matcher = GUARD.matcher(composedScreenshotBaselines());
    assertTrue(matcher.find(), "the composed automation has no commit guard");
    assertTrue(matcher.group().contains("--ignore-submodules=none"), matcher.group());
  }

  @Test
  public void theComposedAutomationNeverForcesAPush() {
    String composed = composedScreenshotBaselines();
    assertFalse(composed.contains("--force"), "a forced push in the composed automation");
    assertFalse(composed.contains("push -f"), "a forced push in the composed automation");
    assertFalse(composed.contains("+HEAD:"), "a forced refspec in the composed automation");
    // Through git_net since qits-1253: retried on a git host's bad moment, still plain.
    assertTrue(
        composed.contains("git_net push \"$QITS_CI_REPOSITORY_URL\" \"HEAD:refs/heads/$branch\""));
    // A rejection is checked for a re-executed step's own push before it is called a failure.
    int already = composed.indexOf("already pushed: $branch at $remote carries the same content");
    assertTrue(already > 0, "the composed automation is not idempotent under re-execution");
    assertTrue(already < composed.indexOf("the fold no longer contains it"), composed);
    // A push the host never answered may still have landed, so it is checked the same way first.
    assertTrue(already < composed.indexOf("the git host did not answer the push"), composed);
  }

  @Test
  public void theComposedAutomationStagesOnlyThePayloadsPaths() {
    String composed = composedScreenshotBaselines();
    // Exactly one `git add`, and what it names is the positional list built from the validated
    // payload paths — never a literal path, never the whole tree.
    Matcher adds = Pattern.compile("git add[^\n]*").matcher(composed);
    List<String> found = new java.util.ArrayList<>();
    while (adds.find()) {
      found.add(adds.group().strip());
    }
    assertEquals(List.of("git add -A -- \"$@\""), found);
    assertTrue(composed.contains("jq -r '\n"), composed);
    assertTrue(composed.contains("  .commitPaths\n"), composed);
    assertTrue(composed.contains("done < " + CiAutomationComposer.COMMIT_PATHS));
    // The one place the kind names the screenshot paths itself is what it UPLOADS (qits-3013):
    // the include globs of `qits artifacts baselines push`, which say which files go to the blob
    // store, and the references it keeps (qits-3418), never what is committed. Outside that line no path the payload did not name appears.
    String includes =
        "--include '**/__screenshots__/**' --include '**/testing/browser/freezes/**'";
    String kept = "--keep-missing '**/__screenshots__/**'";
    // And the outputs the screenshot record reads and writes (qits-3449), once for restore, once
    // for save: what the key leaves out, never what is committed.
    String outputs =
        "--output-glob '.baselines/**/__screenshots__/**/*.ref'"
            + " --output-glob '.baselines/**/testing/browser/freezes/**/*.ref'";
    assertEquals(1, composed.split(Pattern.quote(includes), -1).length - 1, composed);
    assertEquals(1, composed.split(Pattern.quote(kept), -1).length - 1, composed);
    assertEquals(2, composed.split(Pattern.quote(outputs), -1).length - 1, composed);
    assertFalse(
        composed.replace(includes, "").replace(kept, "").replace(outputs, "")
            .contains("__screenshots__"),
        "a path the payload did not name");
  }

  // --- the composed entity-diagram automation (qits-760) ----------------------------------------

  private static final String ENTITY_KIND_PATH =
      "ci/src/main/resources/platform-pipelines/automations/entity-diagram.yml";

  private static String composedEntityDiagram() {
    return packaged().stream()
        .filter(file -> file.path().equals(ENTITY_KIND_PATH))
        .findFirst()
        .orElseThrow(() -> new AssertionError(ENTITY_KIND_PATH + " is not in the set"))
        .content();
  }

  @Test
  public void theEntityDiagramKindFetchesTheCliBeforeItsScript(@TempDir Path dir)
      throws Exception {
    String composed = composedEntityDiagram();
    CiEventTrigger trigger = triggerParser.parse(ENTITY_KIND_PATH, composed);
    assertEquals("ReleaseRequestAutomation", trigger.eventName());
    assertEquals(null, trigger.checkout(), "recorded at main's head, never at the fold");
    assertTrue(composed.contains("  - kind: { exact: 'entity-diagram' }\n"), composed);
    assertEquals(1, trigger.pipeline().steps().size());
    CiStepDecl step = trigger.pipeline().steps().get(0);
    assertEquals(null, step.image(), "image: is ignored, and no kind file declares one");
    assertEquals(1800, step.timeoutSeconds());

    String script = step.script();
    StringBuilder fetch = new StringBuilder();
    CiReleaseComposer.cliFetch(fetch, step.image(), CiReleaseComposer.CliFetch.AUTOMATION);
    int fetched = script.indexOf(fetch.toString());
    int body = script.indexOf("cat > " + CiAutomationComposer.KIND_SCRIPT);
    int noPom = script.indexOf("no pom.xml: only JPA/Hibernate entity diagrams are generated today");
    int maven = script.indexOf("test-compile dependency:build-classpath");
    int diagram = script.indexOf("qits database diagram --root . --out docs/database");
    int add = script.indexOf("git add -A --");
    assertTrue(fetched > 0, "the shared hard CLI fetch is composed in:\n" + script);
    assertTrue(script.indexOf("superseded before start") < fetched, "the prelude comes first");
    assertTrue(fetched < body, "the CLI is on PATH before the kind's script");
    assertTrue(body < noPom && noPom < maven && maven < diagram, script);
    assertTrue(diagram < add, "the postlude stages after the kind's script");
    for (String line :
        List.of(
            "qits_domain=${QITS_DOMAIN:?this step was told no QITS_DOMAIN}",
            "export QITS_MAVEN_REPOSITORY_URL=\"${QITS_MAVEN_REPOSITORY_URL:-https://registry.qits.$qits_domain/artifacts/maven/maven}\"",
            "export QITS_MAVEN_CENTRAL_URL=\"${QITS_MAVEN_CENTRAL_URL:-https://mirror.qits.$qits_domain/mirror/maven/central}\"",
            "-Dmdep.outputFile=target/qits-classpath.txt",
            "-DincludeScope=runtime",
            "-Dmaven.test.skip=true -Dquarkus.quinoa=false")) {
      assertTrue(script.contains(line), line);
    }
    String kindScript =
        script.substring(
            script.indexOf('\n', body) + 1,
            script.indexOf("\n" + CiAutomationComposer.HEREDOC_DELIMITER + "\n"));
    syntax(dir, kindScript, ENTITY_KIND_PATH + " (the kind's script)");
  }

  @Test
  public void theEntityDiagramKindReadsTheMavenAddressesAsJavaServicesQaStepDoes()
      throws Exception {
    String javaService =
        Files.readString(RELEASE_ARCHETYPES.resolve("java-service.yml"));
    String kindFile = Files.readString(SOURCE.resolve("automations/entity-diagram.yml"));
    for (String line :
        List.of(
            "qits_domain=${QITS_DOMAIN:?this step was told no QITS_DOMAIN}",
            "export QITS_MAVEN_REPOSITORY_URL=\"${QITS_MAVEN_REPOSITORY_URL:-https://registry.qits.$qits_domain/artifacts/maven/maven}\"",
            "export QITS_MAVEN_CENTRAL_URL=\"${QITS_MAVEN_CENTRAL_URL:-https://mirror.qits.$qits_domain/mirror/maven/central}\"")) {
      assertTrue(javaService.contains(line), "java-service no longer says: " + line);
      assertTrue(kindFile.contains(line), "entity-diagram does not say: " + line);
    }
  }

  @Test
  public void theEntityDiagramAutomationStagesOnlyThePayloadsPaths() {
    String composed = composedEntityDiagram();
    Matcher adds = Pattern.compile("git add[^\n]*").matcher(composed);
    List<String> found = new java.util.ArrayList<>();
    while (adds.find()) {
      found.add(adds.group().strip());
    }
    assertEquals(List.of("git add -A -- \"$@\""), found);
    assertTrue(composed.contains("done < " + CiAutomationComposer.COMMIT_PATHS));
    // docs/database is the payload's to name (qits-maintenance sends it), never the composition's.
    assertFalse(composed.contains("docs/database/**"), "a path the payload did not name");
  }

  @Test
  public void theEntityDiagramAutomationNeverForcesAndGuardsGitlinks() {
    String composed = composedEntityDiagram();
    assertFalse(composed.contains("--force"), "a forced push in the composed automation");
    assertFalse(composed.contains("push -f"), "a forced push in the composed automation");
    assertFalse(composed.contains("+HEAD:"), "a forced refspec in the composed automation");
    Matcher matcher = GUARD.matcher(composed);
    assertTrue(matcher.find(), "the composed automation has no commit guard");
    assertTrue(matcher.group().contains("--ignore-submodules=none"), matcher.group());
  }

  @Test
  public void theEntityDiagramKindNeverReadsWhatItCommits() throws Exception {
    // The carry-over invariant: docs/database/** is committed and never this kind's input, so the
    // re-fold its own commit causes is carried with no second run. The one mention allowed in the
    // script is the generator's --out.
    String kindFile = Files.readString(SOURCE.resolve("automations/entity-diagram.yml"));
    String script = kindFile.substring(kindFile.indexOf("\nscript: |\n"));
    int mentions = script.split("docs/database", -1).length - 1;
    assertEquals(1, mentions, script);
    assertTrue(script.contains("--out docs/database"), script);
  }

  // --- the Go branch of the entity kinds (qits-3182) --------------------------------------------

  @Test
  public void theEntityKindsRunAGoServicesOwnTestInUpdateModeBeforeTheMavenBuild(@TempDir Path dir)
      throws Exception {
    for (String[] kind :
        List.of(
            new String[] {"entity-diagram", "TestEntityDiagram", "no pom.xml: only JPA"},
            new String[] {"entity-exposure", "TestEntityExposure", "no pom.xml: entity-exposure"})) {
      String path = "ci/src/main/resources/platform-pipelines/automations/" + kind[0] + ".yml";
      String script =
          kindScript(triggerParser.parse(path, composedKind(kind[0])).pipeline().steps().get(0).script());
      int go = script.indexOf("if [ ! -f pom.xml ] && [ -f go.mod ]; then");
      int find = script.indexOf("grep -rlE --include='*_test.go' '^func " + kind[1] + "\\(' .");
      int none = script.indexOf("a Go repository with no " + kind[1]);
      int run =
          script.indexOf(
              "QITS_GOLDEN_UPDATE=true go test -count=1 -run '^" + kind[1] + "$' $packages");
      int noPom = script.indexOf(kind[2]);
      assertTrue(go >= 0 && go < find && find < none && none < run && run < noPom, script);
      assertTrue(script.indexOf("export CGO_ENABLED=1") < run, script);
      assertTrue(script.indexOf("exit 0", run) < noPom, "the Go branch ends before the maven one");
      runGoBranch(dir.resolve(kind[0]), script, kind[1]);
    }
  }

  /**
   * Runs the kind's script in a Go tree with a fake {@code go} on PATH: the test's package is the
   * only one tested, in update mode; without the test the script fails.
   */
  private static void runGoBranch(Path dir, String script, String test) throws Exception {
    Path bin = Files.createDirectories(dir.resolve("bin"));
    Path tree = Files.createDirectories(dir.resolve("tree"));
    Path log = dir.resolve("go.log");
    Path go = bin.resolve("go");
    Files.writeString(
        go, "#!/bin/sh\necho \"QITS_GOLDEN_UPDATE=$QITS_GOLDEN_UPDATE CGO_ENABLED=$CGO_ENABLED $*\" >> " + log + "\n");
    go.toFile().setExecutable(true);
    Files.writeString(tree.resolve("go.mod"), "module example.test/x\n");
    Path kindFile = dir.resolve("kind.sh");
    Files.writeString(kindFile, script);

    ProcessBuilder without = new ProcessBuilder("sh", "-eu", kindFile.toString()).directory(tree.toFile());
    without.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    without.redirectErrorStream(true);
    Process first = without.start();
    String firstOut = new String(first.getInputStream().readAllBytes());
    assertEquals(1, first.waitFor(), firstOut);
    assertTrue(firstOut.contains("a Go repository with no " + test), firstOut);

    Path pkg = Files.createDirectories(tree.resolve("internal/contracts"));
    Files.writeString(pkg.resolve("docs_test.go"), "package contracts\n\nfunc " + test + "(t *testing.T) {}\n");
    Files.createDirectories(tree.resolve("other"));
    Files.writeString(tree.resolve("other/other_test.go"), "package other\n\nfunc TestOther(t *testing.T) {}\n");
    ProcessBuilder with = new ProcessBuilder("sh", "-eu", kindFile.toString()).directory(tree.toFile());
    with.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    with.redirectErrorStream(true);
    Process second = with.start();
    String secondOut = new String(second.getInputStream().readAllBytes());
    assertEquals(0, second.waitFor(), secondOut);
    assertEquals(
        "QITS_GOLDEN_UPDATE=true CGO_ENABLED=1 test -count=1 -run ^" + test + "$ ./internal/contracts\n",
        Files.readString(log));
  }

  // --- the composed golden-recordings automations (qits-1516) -----------------------------------

  private static String composedKind(String kind) {
    String path = "ci/src/main/resources/platform-pipelines/automations/" + kind + ".yml";
    return packaged().stream()
        .filter(file -> file.path().equals(path))
        .findFirst()
        .orElseThrow(() -> new AssertionError(path + " is not in the set"))
        .content();
  }

  private static String kindScript(String script) {
    int body = script.indexOf("cat > " + CiAutomationComposer.KIND_SCRIPT);
    return script.substring(
        script.indexOf('\n', body) + 1,
        script.indexOf("\n" + CiAutomationComposer.HEREDOC_DELIMITER + "\n"));
  }

  @Test
  public void theGoldenRecordingsMavenKindRunsTheSuiteInUpdateModeAsTheBuildUser(
      @TempDir Path dir) throws Exception {
    String path = "ci/src/main/resources/platform-pipelines/automations/golden-recordings-maven.yml";
    String composed = composedKind("golden-recordings-maven");
    CiEventTrigger trigger = triggerParser.parse(path, composed);
    assertEquals("ReleaseRequestAutomation", trigger.eventName());
    assertEquals(null, trigger.checkout(), "recorded at main's head, never at the fold");
    assertTrue(composed.contains("  - kind: { exact: 'golden-recordings-maven' }\n"), composed);
    assertEquals(1, trigger.pipeline().steps().size());
    CiStepDecl step = trigger.pipeline().steps().get(0);
    assertEquals(null, step.image(), "image: is ignored, and no kind file declares one");
    // initdb refuses uid 0: the suite's embedded postgres needs the image's passwd-backed user.
    assertEquals("build", step.user());
    assertEquals(2400, step.timeoutSeconds());
    // No CLI: the suite writes the recordings itself.
    assertFalse(composed.contains("qits CLI, pinned, on PATH"), composed);

    String script = step.script();
    int body = script.indexOf("cat > " + CiAutomationComposer.KIND_SCRIPT);
    int noPom = script.indexOf("no pom.xml: golden-recordings-maven");
    int maven = script.indexOf("./mvnw -B -ntp ${settings} test");
    int add = script.indexOf("git add -A --");
    assertTrue(script.indexOf("superseded before start") < body, "the prelude comes first");
    assertTrue(body < noPom && noPom < maven && maven < add, script);
    for (String line :
        List.of(
            "qits_domain=${QITS_DOMAIN:?this step was told no QITS_DOMAIN}",
            "export QITS_MAVEN_REPOSITORY_URL=\"${QITS_MAVEN_REPOSITORY_URL:-https://registry.qits.$qits_domain/artifacts/maven/maven}\"",
            "export QITS_MAVEN_CENTRAL_URL=\"${QITS_MAVEN_CENTRAL_URL:-https://mirror.qits.$qits_domain/mirror/maven/central}\"",
            "QITS_GOLDEN_UPDATE=true ./mvnw",
            "-Dgolden.update=true",
            // The reactor's poms decide, never every pom.xml in the tree (qits-1887).
            "qits_reactor_poms() {",
            "reactor_poms=$(qits_reactor_poms)",
            "if grep -qs 'quarkus-quinoa' $reactor_poms; then",
            "quinoa_property=\"-Dquarkus.quinoa=false\"",
            "${quinoa_property:+\"$quinoa_property\"}",
            "if grep -qs 'qits.maven.repository.url' $reactor_poms; then",
            "maven_repository_property=\"-Dqits.maven.repository.url=$QITS_MAVEN_REPOSITORY_URL\"",
            "${maven_repository_property:+\"$maven_repository_property\"}")) {
      assertTrue(script.contains(line), line);
    }
    assertFalse(script.contains("--include=pom.xml"), "no pom outside the reactor decides a flag");
    assertFalse(
        script.contains("-Dquarkus.http.test-port"),
        "the suite runs on its own test port, as QA runs it");
    // The test phase only: no ITs, nothing packaged, nothing skipped.
    String kind = kindScript(script);
    String mvnw = kind.substring(kind.indexOf("./mvnw"));
    for (String word : List.of("verify", "install", "package", "skipTests", "maven.test.skip")) {
      assertFalse(mvnw.contains(word), word + " in: " + mvnw);
    }
    syntax(dir, kind, path + " (the kind's script)");
  }

  @Test
  public void theGoldenRecordingsNpmKindInstallsAsScreenshotBaselinesAndTestsInUpdateMode(
      @TempDir Path dir) throws Exception {
    String path = "ci/src/main/resources/platform-pipelines/automations/golden-recordings-npm.yml";
    String composed = composedKind("golden-recordings-npm");
    CiEventTrigger trigger = triggerParser.parse(path, composed);
    assertEquals("ReleaseRequestAutomation", trigger.eventName());
    assertEquals(null, trigger.checkout(), "recorded at main's head, never at the fold");
    assertTrue(composed.contains("  - kind: { exact: 'golden-recordings-npm' }\n"), composed);
    CiStepDecl step = trigger.pipeline().steps().get(0);
    assertEquals(null, step.image(), "image: is ignored, and no kind file declares one");
    assertEquals("", step.user(), "the image's own user");
    assertEquals(1800, step.timeoutSeconds());

    String script = step.script();
    int body = script.indexOf("cat > " + CiAutomationComposer.KIND_SCRIPT);
    int noPackage = script.indexOf("no package.json: golden-recordings-npm");
    int npmCi = script.indexOf("npm ci --no-audit --no-fund");
    int test = script.indexOf("CI=true QITS_GOLDEN_UPDATE=true npm run --if-present test");
    int add = script.indexOf("git add -A --");
    assertTrue(script.indexOf("superseded before start") < body, "the prelude comes first");
    assertTrue(body < noPackage && noPackage < npmCi && npmCi < test && test < add, script);

    // A pnpm repository (qits-1914) branches off before `npm ci`: a root pnpm-lock.yaml and no
    // package-lock.json installs the lock as committed and tests in update mode with pnpm, and
    // the npm path is never reached.
    int pnpmBranch =
        script.indexOf("if [ -f pnpm-lock.yaml ] && [ ! -f package-lock.json ]; then\n");
    int pnpmInstall = script.indexOf("pnpm install --frozen-lockfile > /tmp/pnpm-install.log");
    int pnpmTest =
        script.indexOf("  CI=true QITS_GOLDEN_UPDATE=true pnpm run --if-present test\n  exit 0\n");
    assertTrue(
        noPackage < pnpmBranch
            && pnpmBranch < pnpmInstall
            && pnpmInstall < pnpmTest
            && pnpmTest < npmCi,
        script);
    assertTrue(script.contains("grep -q ERR_PNPM_EAGAIN /tmp/pnpm-install.log"), script);

    // The addresses and the npm install are screenshot-baselines' own, line for line; the pnpm
    // branch sits between the two and installs under the same registries.
    String baselines = Files.readString(SOURCE.resolve("automations/screenshot-baselines.yml"));
    String npm = Files.readString(SOURCE.resolve("automations/golden-recordings-npm.yml"));
    int addresses = baselines.indexOf("  qits_domain=${QITS_DOMAIN");
    int registries = baselines.indexOf("  env npm_config_registry=", addresses);
    String origins = baselines.substring(addresses, registries);
    String install =
        baselines.substring(registries, baselines.indexOf("npm ci --no-audit --no-fund\n"));
    assertTrue(npm.contains(origins), origins);
    assertTrue(npm.contains(install + "npm ci --no-audit --no-fund\n"), install);
    assertTrue(
        npm.contains(
            "      "
                + install.replace("\n", "\n      ")
                + "pnpm install --frozen-lockfile"),
        install);
    syntax(dir, kindScript(script), path + " (the kind's script)");
  }

  @Test
  public void theGoldenRecordingsKindsNeverNameWhatTheyCommit() throws Exception {
    // pacts/*.json is the payload's to name (qits-maintenance sends it), never the composition's.
    for (String kind : List.of("golden-recordings-maven", "golden-recordings-npm")) {
      String composed = composedKind(kind);
      Matcher adds = Pattern.compile("git add[^\n]*").matcher(composed);
      List<String> found = new java.util.ArrayList<>();
      while (adds.find()) {
        found.add(adds.group().strip());
      }
      assertEquals(List.of("git add -A -- \"$@\""), found, kind);
      assertFalse(composed.contains("pacts/*.json"), kind + ": a path the payload did not name");
      Matcher matcher = GUARD.matcher(composed);
      assertTrue(matcher.find(), kind + ": the composed automation has no commit guard");
      assertTrue(matcher.group().contains("--ignore-submodules=none"), matcher.group());
      assertFalse(composed.contains("--force"), kind + ": a forced push");
    }
  }

  // --- the composed pacts-go automation (qits-3737) ---------------------------------------------

  @Test
  public void thePactsGoKindReRecordsEveryOwnPactsPackageInUpdateMode(@TempDir Path dir)
      throws Exception {
    String path = "ci/src/main/resources/platform-pipelines/automations/pacts-go.yml";
    String composed = composedKind("pacts-go");
    CiEventTrigger trigger = triggerParser.parse(path, composed);
    assertEquals("ReleaseRequestAutomation", trigger.eventName());
    assertEquals(null, trigger.checkout(), "recorded at main's head, never at the fold");
    assertTrue(composed.contains("  - kind: { exact: 'pacts-go' }\n"), composed);
    CiStepDecl step = trigger.pipeline().steps().get(0);
    assertEquals(null, step.image(), "image: is ignored, and no kind file declares one");
    assertEquals("", step.user(), "the image's own user, as go-service's QA step");
    assertEquals(1800, step.timeoutSeconds());

    // The commit is the payload's paths alone; the composition names none of its own.
    Matcher adds = Pattern.compile("git add[^\n]*").matcher(composed);
    List<String> found = new java.util.ArrayList<>();
    while (adds.find()) {
      found.add(adds.group().strip());
    }
    assertEquals(List.of("git add -A -- \"$@\""), found);
    Matcher guard = GUARD.matcher(composed);
    assertTrue(guard.find(), "the composed automation has no commit guard");
    assertTrue(guard.group().contains("--ignore-submodules=none"), guard.group());
    assertFalse(composed.contains("--force"), "a forced push");

    String script = kindScript(step.script());
    syntax(dir, script, path + " (the kind's script)");
    // Only TestOwnPacts: never TestGoldenMasters or the entity docs, which read the same switch.
    assertFalse(script.contains("go test ./..."), script);
    assertTrue(script.indexOf("export CGO_ENABLED=1") < script.indexOf("go test"), script);

    Path bin = Files.createDirectories(dir.resolve("bin"));
    Path log = dir.resolve("go.log");
    Path go = bin.resolve("go");
    Files.writeString(
        go,
        "#!/bin/sh\necho \"$(pwd -P) QITS_GOLDEN_UPDATE=$QITS_GOLDEN_UPDATE"
            + " CGO_ENABLED=$CGO_ENABLED $*\" >> "
            + log
            + "\n");
    go.toFile().setExecutable(true);
    Path kindFile = dir.resolve("kind.sh");
    Files.writeString(kindFile, script);
    Path tree = Files.createDirectories(dir.resolve("tree")).toRealPath();

    // A maven repository is not this kind's.
    Files.writeString(tree.resolve("pom.xml"), "<project/>\n");
    Run maven = runKind(kindFile, tree, bin);
    assertEquals(1, maven.code(), maven.out());
    assertTrue(maven.out().contains("pacts-go re-records a Go repository's pacts"), maven.out());
    Files.delete(tree.resolve("pom.xml"));

    // No test and no pacts: nothing is recorded, and that passes (the go-service QA check).
    Files.writeString(tree.resolve("go.mod"), "module example.test/x\n");
    Run nothing = runKind(kindFile, tree, bin);
    assertEquals(0, nothing.code(), nothing.out());
    assertTrue(nothing.out().contains("records no pacts"), nothing.out());
    assertFalse(Files.exists(log), "go ran with no TestOwnPacts");

    // Pacts and no test that writes them: a failure, not an empty run.
    Files.createDirectories(tree.resolve("pacts"));
    Files.writeString(tree.resolve("pacts/x_y.json"), "{}\n");
    Run orphaned = runKind(kindFile, tree, bin);
    assertEquals(1, orphaned.code(), orphaned.out());
    assertTrue(orphaned.out().contains("has no TestOwnPacts"), orphaned.out());

    // Every package with the test, each from its own directory (a nested module's too), and no
    // other package; vendor/ is not the repository's.
    for (String pkg : List.of("internal/contracts", "tools/contracts", "vendor/lib")) {
      Path at = Files.createDirectories(tree.resolve(pkg));
      Files.writeString(
          at.resolve("pacts_test.go"), "package contracts\n\nfunc TestOwnPacts(t *testing.T) {}\n");
    }
    Files.createDirectories(tree.resolve("other"));
    Files.writeString(
        tree.resolve("other/other_test.go"), "package other\n\nfunc TestOther(t *testing.T) {}\n");
    Run recorded = runKind(kindFile, tree, bin);
    assertEquals(0, recorded.code(), recorded.out());
    String flags = " QITS_GOLDEN_UPDATE=true CGO_ENABLED=1 test -count=1 -run ^TestOwnPacts$ .\n";
    assertEquals(
        tree.resolve("internal/contracts") + flags + tree.resolve("tools/contracts") + flags,
        Files.readString(log));
  }

  private record Run(int code, String out) {}

  private static Run runKind(Path kindFile, Path tree, Path bin) throws Exception {
    ProcessBuilder builder =
        new ProcessBuilder("sh", "-eu", kindFile.toString()).directory(tree.toFile());
    builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    builder.redirectErrorStream(true);
    Process process = builder.start();
    String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    return new Run(process.waitFor(), out);
  }

  // --- the composed entity-exposure automation (qits-1958) --------------------------------------

  private static final String EXPOSURE_KIND_PATH =
      "ci/src/main/resources/platform-pipelines/automations/entity-exposure.yml";

  @Test
  public void theEntityExposureKindRunsOnlyTheExposureTestInUpdateModeAsTheBuildUser(
      @TempDir Path dir) throws Exception {
    String composed = composedKind("entity-exposure");
    CiEventTrigger trigger = triggerParser.parse(EXPOSURE_KIND_PATH, composed);
    assertEquals("ReleaseRequestAutomation", trigger.eventName());
    assertEquals(null, trigger.checkout(), "recorded at main's head, never at the fold");
    assertTrue(composed.contains("  - kind: { exact: 'entity-exposure' }\n"), composed);
    assertEquals(1, trigger.pipeline().steps().size());
    CiStepDecl step = trigger.pipeline().steps().get(0);
    assertEquals(null, step.image(), "image: is ignored, and no kind file declares one");
    assertEquals("build", step.user());
    assertEquals(1800, step.timeoutSeconds());
    // No CLI: the test writes the map itself.
    assertFalse(composed.contains("qits CLI, pinned, on PATH"), composed);

    String script = step.script();
    int body = script.indexOf("cat > " + CiAutomationComposer.KIND_SCRIPT);
    int noPom = script.indexOf("no pom.xml: entity-exposure");
    int maven = script.indexOf("QITS_GOLDEN_UPDATE=true ./mvnw -B -ntp ${settings}");
    int add = script.indexOf("git add -A --");
    assertTrue(script.indexOf("superseded before start") < body, "the prelude comes first");
    assertTrue(body < noPom && noPom < maven && maven < add, script);
    for (String line :
        List.of(
            "qits_domain=${QITS_DOMAIN:?this step was told no QITS_DOMAIN}",
            "export QITS_MAVEN_REPOSITORY_URL=\"${QITS_MAVEN_REPOSITORY_URL:-https://registry.qits.$qits_domain/artifacts/maven/maven}\"",
            "export QITS_MAVEN_CENTRAL_URL=\"${QITS_MAVEN_CENTRAL_URL:-https://mirror.qits.$qits_domain/mirror/maven/central}\"",
            "-Dgolden.update=true",
            "-Dtest=EntityExposureTest -Dsurefire.failIfNoSpecifiedTests=false")) {
      assertTrue(script.contains(line), line);
    }
    // The test phase only: no ITs, nothing packaged, nothing skipped.
    String kind = kindScript(script);
    String mvnw = kind.substring(kind.indexOf("./mvnw"));
    assertTrue(mvnw.strip().endsWith("test"), mvnw);
    for (String word : List.of("verify", "install", "package", "skipTests", "maven.test.skip")) {
      assertFalse(mvnw.contains(word), word + " in: " + mvnw);
    }
    syntax(dir, kind, EXPOSURE_KIND_PATH + " (the kind's script)");
  }

  @Test
  public void theEntityExposureKindPassesNoFlagJavaServicesQaDoesNot() throws Exception {
    // qits-1516: a kind that runs a repository's tests passes only what its QA archetype passes,
    // besides the update and selection switches. java-service's verify passes both of these
    // unconditionally.
    String javaService = Files.readString(RELEASE_ARCHETYPES.resolve("java-service.yml"));
    String kind =
        kindScript(
            triggerParser
                .parse(EXPOSURE_KIND_PATH, composedKind("entity-exposure"))
                .pipeline()
                .steps()
                .get(0)
                .script());
    String mvnw = kind.substring(kind.indexOf("./mvnw"));
    Matcher flags = Pattern.compile("-D[A-Za-z0-9_.-]+").matcher(mvnw);
    List<String> found = new java.util.ArrayList<>();
    while (flags.find()) {
      found.add(flags.group());
    }
    Set<String> switches =
        Set.of("-Dgolden.update", "-Dtest", "-Dsurefire.failIfNoSpecifiedTests");
    for (String flag : found) {
      if (switches.contains(flag)) {
        continue;
      }
      assertTrue(
          javaService.contains("        " + flag + "="), "java-service's QA does not pass " + flag);
    }
    assertEquals(
        List.of(
            "-Dqits.maven.repository.url",
            "-Dquarkus.quinoa",
            "-Dgolden.update",
            "-Dtest",
            "-Dsurefire.failIfNoSpecifiedTests"),
        found);
  }

  @Test
  public void theEntityExposureKindNeverNamesWhatItCommits() throws Exception {
    // The carry-over invariant: docs/entities.json is the payload's to name and the test's to
    // write, never this kind's input, so the script never mentions it.
    String kindFile = Files.readString(SOURCE.resolve("automations/entity-exposure.yml"));
    String script = kindFile.substring(kindFile.indexOf("\nscript: |\n"));
    assertFalse(script.contains("entities.json"), script);
    String composed = composedKind("entity-exposure");
    Matcher adds = Pattern.compile("git add[^\n]*").matcher(composed);
    List<String> found = new java.util.ArrayList<>();
    while (adds.find()) {
      found.add(adds.group().strip());
    }
    assertEquals(List.of("git add -A -- \"$@\""), found);
    assertFalse(composed.contains("docs/entities.json"), "a path the payload did not name");
    Matcher matcher = GUARD.matcher(composed);
    assertTrue(matcher.find(), "the composed automation has no commit guard");
    assertTrue(matcher.group().contains("--ignore-submodules=none"), matcher.group());
    assertFalse(composed.contains("--force"), "a forced push");
  }

  // --- the composed dependency-bump automation (qits-1133) --------------------------------------

  private static final String DEPENDENCY_BUMP = "dependency-bump";

  private static final String BUMP_KIND_PATH =
      "ci/src/main/resources/platform-pipelines/automations/dependency-bump.yml";

  private static String composedDependencyBump() {
    return packaged().stream()
        .filter(file -> file.path().equals(BUMP_KIND_PATH))
        .findFirst()
        .orElseThrow(() -> new AssertionError(BUMP_KIND_PATH + " is not in the set"))
        .content();
  }

  @Test
  public void theDependencyBumpKindAppliesEveryEcosystemInOneStepAndCommitsAsABump(
      @TempDir Path dir) throws Exception {
    String composed = composedDependencyBump();
    CiEventTrigger trigger = triggerParser.parse(BUMP_KIND_PATH, composed);
    assertEquals("ReleaseRequestAutomation", trigger.eventName());
    assertEquals(null, trigger.checkout(), "recorded at main's head, never at the fold");
    assertTrue(composed.contains("  - kind: { exact: 'dependency-bump' }\n"), composed);
    assertEquals(1, trigger.pipeline().steps().size(), "maven, npm, docker and gitlink: ONE step");
    CiStepDecl step = trigger.pipeline().steps().get(0);
    // The image with node, npm, jq, git and awk; no ecosystem here runs maven.
    assertEquals(null, step.image(), "image: is ignored, and no kind file declares one");
    assertEquals(1800, step.timeoutSeconds());

    String script = step.script();
    int body = script.indexOf("cat > " + CiAutomationComposer.KIND_SCRIPT);
    assertTrue(script.indexOf("superseded before start") < body, "the prelude comes first");
    for (String ecosystem : List.of("maven)", "npm)", "docker)", "gitlink)")) {
      assertTrue(script.indexOf(ecosystem, body) > body, "the script applies " + ecosystem);
    }
    // bump(<item>): N dependencies, never chore(<item>): update dependency bump.
    assertFalse(script.contains("update dependency bump"), script);
    assertTrue(script.contains("  subject=\"bump($item): $description\"\n"), script);
    assertTrue(script.contains("printf '%d dependencies\\n' \"$count\""), script);
    assertTrue(
        script.indexOf("export " + CiAutomationComposer.MESSAGE_ENV) < body,
        "the message file is named before the script runs");
    // qits-893: the changelog CLI composes the body and names the tickets heading the subject.
    StringBuilder fetch = new StringBuilder();
    CiReleaseComposer.cliFetch(fetch, step.image(), CiReleaseComposer.CliFetch.AUTOMATION);
    int fetched = script.indexOf(fetch.toString());
    assertTrue(fetched > 0 && fetched < body, "the pinned CLI is on PATH before the script runs");
    assertTrue(
        script.indexOf("export " + CiAutomationComposer.TICKETS_ENV) < body,
        "the tickets file is named before the script runs");
    assertTrue(script.indexOf("qits changelog bump-message", body) > body, script);
    assertTrue(script.contains("commit -q --cleanup=verbatim -F "), "the `# <version>` headings survive");
    String kindScript =
        script.substring(
            script.indexOf('\n', body) + 1,
            script.indexOf("\n" + CiAutomationComposer.HEREDOC_DELIMITER + "\n"));
    syntax(dir, kindScript, BUMP_KIND_PATH + " (the kind's script)");
  }

  @Test
  public void theDependencyBumpKindReadsOnlyItsChangesAndFetchesOnlyASiblingsTag()
      throws Exception {
    String kindFile = Files.readString(SOURCE.resolve("automations/dependency-bump.yml"));
    String script = kindFile.substring(kindFile.indexOf("\nscript: |\n"));
    // The payload: two reads, of `.changes` and - a pact adopt's check of the poms it may edit,
    // qits-1952 - of `.commitPaths`, which stages nothing; branch, baseRef and foldSha stay the
    // prelude's.
    assertEquals(2, script.split("QITS_EVENT_PAYLOAD", -1).length - 1, script);
    assertTrue(script.contains("printf '%s' \"$QITS_EVENT_PAYLOAD\" | jq -r '\n    .changes\n"));
    assertTrue(
        script.contains("printf '%s' \"$QITS_EVENT_PAYLOAD\" | jq -r '.commitPaths[]' > "), script);
    assertEquals(1, script.split("\\.commitPaths", -1).length - 1, script);
    for (String field : List.of(".branch", ".baseRef", ".foldSha", ".workItem")) {
      assertFalse(script.contains(field), "the kind reads the prelude's " + field);
    }
    siblingReads(script);
  }

  /**
   * How a gitlink kind reads a sibling (qits-2305): its tag is RESOLVED with one {@code ls-remote},
   * never fetched into this repository - which shares no commit with a sibling, so every such fetch
   * pulled the sibling's whole history. The one fetch left is a populated submodule's (qits-1696),
   * shallow and into that checkout, and the only FETCH_HEAD read is that checkout's own.
   */
  private static void siblingReads(String script) {
    Matcher fetches = Pattern.compile("git (?:-C \"\\$manifest\" )?fetch[^\n]*").matcher(script);
    List<String> found = new java.util.ArrayList<>();
    while (fetches.find()) {
      found.add(fetches.group().strip());
    }
    assertEquals(
        List.of("git -C \"$manifest\" fetch -q --depth=1 \"$sibling\" \"refs/tags/$to\"; then"),
        found);
    Matcher remotes = Pattern.compile("git ls-remote[^\n]*").matcher(script);
    found.clear();
    while (remotes.find()) {
      found.add(remotes.group().strip());
    }
    assertEquals(
        List.of("git ls-remote \"$sibling\" \"refs/tags/$to\" \"refs/tags/$to^{}\"); then"), found);
    Matcher heads = Pattern.compile("[^\n]*FETCH_HEAD[^\n]*").matcher(script);
    found.clear();
    while (heads.find()) {
      if (!heads.group().strip().startsWith("#")) {
        found.add(heads.group().strip());
      }
    }
    assertEquals(
        List.of("fetched=$(git -C \"$manifest\" rev-parse --verify \"FETCH_HEAD^{commit}\")"), found);
  }

  @Test
  public void theDependencyBumpAutomationStagesOnlyThePayloadsPathsAndNeverForces() {
    String composed = composedDependencyBump();
    Matcher adds = Pattern.compile("git add[^\n]*").matcher(composed);
    List<String> found = new java.util.ArrayList<>();
    while (adds.find()) {
      found.add(adds.group().strip());
    }
    // The apply stages one thing itself, a gitlink, the way the postlude will - so its guard
    // reads what the commit is going to hold (qits-1696).
    assertEquals(
        List.of("git add -A -- \"$manifest\"", "git add -A -- \"$@\""),
        found,
        "the apply stages nothing but a gitlink itself");
    assertFalse(composed.contains("--force"), "a forced push in the composed automation");
    assertFalse(composed.contains("push -f"), "a forced push in the composed automation");
    Matcher matcher = GUARD.matcher(composed);
    assertTrue(matcher.find(), "the composed automation has no commit guard");
    assertTrue(matcher.group().contains("--ignore-submodules=none"), matcher.group());
  }

  @Test
  public void theDependencyBumpKindAppliesWhatTheRetiredMavenStepApplied() throws Exception {
    // `bump-property.awk` and `bump-dependency.awk` were lifted from maintenance-bump.yml's own
    // maven step when the GROUP arm moved here (qits-1133) - a per-repository dependency bump is
    // this kind now, not a `maintenance/<group>` branch. That step is gone from
    // maintenance-bump.yml, which applies no maven change any more (its one caller, estate-pins,
    // sends gitlinks only), so there is nothing left there to compare these two against: this kind
    // file is their only copy on the platform now.
    String kindFile = Files.readString(SOURCE.resolve("automations/dependency-bump.yml"));
    for (String program : List.of("bump-property.awk", "bump-dependency.awk")) {
      assertTrue(kindFile.contains("cat > /tmp/" + program + " <<'AWK'\n"), program + " is not in " + kindFile);
    }
  }

  @Test
  public void theDependencyBumpKindAppliesWhatMaintenanceBumpStillApplies() throws Exception {
    // The two docker programs are maintenance-bump.yml's own node step, which the targeted path
    // still runs: lifted, not rewritten, so the two files cannot drift on how a docker pin is
    // edited.
    String bump = Files.readString(SOURCE.resolve("maintenance-bump.yml"));
    String kindFile = Files.readString(SOURCE.resolve("automations/dependency-bump.yml"));
    for (String program : List.of("bump-from.awk", "bump-arg.awk")) {
      assertEquals(
          awkProgram(bump, program, "      "),
          awkProgram(kindFile, program, "  "),
          program + " drifted from maintenance-bump.yml");
    }
  }

  /** The body of one {@code cat > /tmp/<name> <<'AWK'} heredoc, with its indentation removed. */
  private static String awkProgram(String file, String name, String indent) {
    int start = file.indexOf("cat > /tmp/" + name + " <<'AWK'\n");
    assertTrue(start >= 0, name + " is not in the file");
    int from = file.indexOf('\n', start) + 1;
    int end = file.indexOf("\n" + indent + "AWK\n", from);
    StringBuilder out = new StringBuilder();
    for (String line : file.substring(from, end).split("\n", -1)) {
      String bare = line.startsWith(indent) ? line.substring(indent.length()) : line;
      // A comment is the file's own prose; the code is what has to agree.
      if (!bare.strip().startsWith("#")) {
        out.append(bare).append('\n');
      }
    }
    return out.toString();
  }

  // --- the composed estate-pins automation (qits-1258) -------------------------------------------

  private static final String ESTATE_PINS = "estate-pins";

  private static final String ESTATE_PINS_PATH =
      "ci/src/main/resources/platform-pipelines/automations/estate-pins.yml";

  private static String composedEstatePins() {
    return packaged().stream()
        .filter(file -> file.path().equals(ESTATE_PINS_PATH))
        .findFirst()
        .orElseThrow(() -> new AssertionError(ESTATE_PINS_PATH + " is not in the set"))
        .content();
  }

  @Test
  public void theEstatePinsKindComposesOneStepOnNodeBrowserBaseAndCommitsAsABump(
      @TempDir Path dir) throws Exception {
    String composed = composedEstatePins();
    CiEventTrigger trigger = triggerParser.parse(ESTATE_PINS_PATH, composed);
    assertEquals("ReleaseRequestAutomation", trigger.eventName());
    assertEquals(null, trigger.checkout(), "recorded at main's head, never at the fold");
    assertTrue(composed.contains("  - kind: { exact: 'estate-pins' }\n"), composed);
    assertEquals(1, trigger.pipeline().steps().size(), "gitlink only: ONE step");
    CiStepDecl step = trigger.pipeline().steps().get(0);
    assertEquals(null, step.image(), "image: is ignored, and no kind file declares one");
    assertEquals(600, step.timeoutSeconds());

    String script = step.script();
    int body = script.indexOf("cat > " + CiAutomationComposer.KIND_SCRIPT);
    assertTrue(script.indexOf("superseded before start") < body, "the prelude comes first");
    assertTrue(script.indexOf("gitlink", body) > body, "the script applies gitlink pins");
    // bump(<item>): N dependencies, never chore(<item>): update estate pins.
    assertFalse(script.contains("update estate pins"), script);
    assertTrue(script.contains("  subject=\"bump($item): $description\"\n"), script);
    assertTrue(script.contains("printf '%d dependencies\\n' \"$count\""), script);
    assertTrue(
        script.indexOf("export " + CiAutomationComposer.MESSAGE_ENV) < body,
        "the message file is named before the script runs");
    StringBuilder fetch = new StringBuilder();
    CiReleaseComposer.cliFetch(fetch, step.image(), CiReleaseComposer.CliFetch.AUTOMATION);
    int fetched = script.indexOf(fetch.toString());
    assertTrue(fetched > 0 && fetched < body, "the pinned CLI is on PATH before the script runs");
    assertTrue(
        script.indexOf("export " + CiAutomationComposer.TICKETS_ENV) < body,
        "the tickets file is named before the script runs");
    assertTrue(script.indexOf("qits changelog bump-message", body) > body, script);
    assertTrue(
        script.contains("commit -q --cleanup=verbatim -F "), "the `# <version>` headings survive");
    String kindScript =
        script.substring(
            script.indexOf('\n', body) + 1,
            script.indexOf("\n" + CiAutomationComposer.HEREDOC_DELIMITER + "\n"));
    syntax(dir, kindScript, ESTATE_PINS_PATH + " (the kind's script)");
  }

  @Test
  public void theEstatePinsKindRefusesAnythingButAGitlinkChange() throws Exception {
    String kindFile = Files.readString(SOURCE.resolve("automations/estate-pins.yml"));
    String script = kindFile.substring(kindFile.indexOf("\nscript: |\n"));
    assertTrue(
        script.contains(
            "if [ \"$ecosystem\" != \"gitlink\" ]; then\n"
                + "      echo \"refusing a $ecosystem change: estate-pins writes gitlink pins only\""
                + " >&2\n"
                + "      exit 1\n"
                + "    fi\n"),
        script);
    // No ecosystem but gitlink is ever applied: unlike dependency-bump.yml, there is no
    // maven/npm/docker branch to drift out of sync.
    for (String word : List.of("maven", "npm", "docker", ".awk", "package.json", "<dependency>")) {
      assertFalse(script.contains(word), "estate-pins applies gitlinks only, found: " + word);
    }
  }

  @Test
  public void theEstatePinsKindReadsOnlyItsChangesAndFetchesOnlyASiblingsTag() throws Exception {
    String kindFile = Files.readString(SOURCE.resolve("automations/estate-pins.yml"));
    String script = kindFile.substring(kindFile.indexOf("\nscript: |\n"));
    // The payload: one read, of `.changes`; branch, baseRef and foldSha stay the prelude's.
    assertEquals(1, script.split("QITS_EVENT_PAYLOAD", -1).length - 1, script);
    assertTrue(script.contains("printf '%s' \"$QITS_EVENT_PAYLOAD\" | jq -r '\n    .changes\n"));
    for (String field : List.of(".branch", ".baseRef", ".foldSha", ".commitPaths", ".workItem")) {
      assertFalse(script.contains(field), "the kind reads the prelude's " + field);
    }
    siblingReads(script);
  }

  @Test
  public void theEstatePinsAutomationStagesOnlyThePayloadsPathsAndNeverForces() {
    String composed = composedEstatePins();
    Matcher adds = Pattern.compile("git add[^\n]*").matcher(composed);
    List<String> found = new java.util.ArrayList<>();
    while (adds.find()) {
      found.add(adds.group().strip());
    }
    // The apply stages one thing itself, a gitlink, the way the postlude will - so its guard
    // reads what the commit is going to hold (qits-1696).
    assertEquals(
        List.of("git add -A -- \"$manifest\"", "git add -A -- \"$@\""),
        found,
        "the apply stages nothing but a gitlink itself");
    assertFalse(composed.contains("--force"), "a forced push in the composed automation");
    assertFalse(composed.contains("push -f"), "a forced push in the composed automation");
    assertFalse(composed.contains("+HEAD:"), "a forced refspec in the composed automation");
    Matcher matcher = GUARD.matcher(composed);
    assertTrue(matcher.find(), "the composed automation has no commit guard");
    assertTrue(matcher.group().contains("--ignore-submodules=none"), matcher.group());
  }

  @Test
  public void theEstatePinsKindSharesTheGitlinkMechanismOfDependencyBump() throws Exception {
    // qits-1258: the name charset check, the sibling's ls-remote (qits-2305), the peel, the populated-or-empty
    // handling of the path and the staged-entry guard (qits-1696) are lifted from dependency-bump.yml's gitlink arm rather than shared code - two
    // YAML kind files cannot `import` one Java string - so this is the drift guard.
    String dependencyBump = Files.readString(SOURCE.resolve("automations/dependency-bump.yml"));
    String estatePins = Files.readString(SOURCE.resolve("automations/estate-pins.yml"));
    assertEquals(
        gitlinkMechanism(dependencyBump, "        "),
        gitlinkMechanism(estatePins, "    "),
        "the gitlink mechanism drifted between dependency-bump.yml and estate-pins.yml");
  }

  /**
   * The gitlink mechanism of a kind file: from the submodule name's charset check through the
   * guard that the entry staged at the tag's commit, comments stripped and {@code indent} removed.
   */
  private static String gitlinkMechanism(String file, String indent) {
    int start = file.indexOf("case \"$name\" in\n");
    assertTrue(start >= 0, "no multi-line gitlink name check in the file");
    int guard = file.indexOf("staged=$(git ls-files -s -- \"$manifest\"", start);
    assertTrue(guard >= 0, "no staged-entry guard in the file");
    String marker = "  fi\n";
    int end = file.indexOf(marker, guard) + marker.length();
    StringBuilder out = new StringBuilder();
    for (String line : file.substring(start, end).split("\n", -1)) {
      String bare = line.startsWith(indent) ? line.substring(indent.length()) : line;
      if (!bare.strip().startsWith("#") && !bare.isBlank()) {
        out.append(bare).append('\n');
      }
    }
    return out.toString();
  }

  // --- the commit guard ------------------------------------------------------------------------

  private static final Pattern GUARD = Pattern.compile("git diff --cached --quiet[^\\n;]*");

  @Test
  public void everyCommitGuardSeesAStagedGitlink() {
    int guards = 0;
    for (EventTriggerFile file : packaged()) {
      Matcher matcher = GUARD.matcher(file.content());
      while (matcher.find()) {
        guards++;
        assertTrue(
            matcher.group().contains("--ignore-submodules=none"),
            file.path() + ": a commit guard lacks --ignore-submodules=none, so a staged gitlink"
                + " move would be dropped silently: " + matcher.group());
      }
    }
    assertTrue(guards > 0, "no commit guard found in any platform pipeline");
  }

  @Test
  public void aStagedGitlinkIsInvisibleWithoutTheFlagAndVisibleWithIt(@TempDir Path work)
      throws Exception {
    Path sub = work.resolve("sub");
    Path sup = work.resolve("super");
    git(work, "init", "-q", sub.toString());
    commit(sub, "one");
    String old = out(sub, "rev-parse", "HEAD");
    commit(sub, "two");
    String moved = out(sub, "rev-parse", "HEAD");

    git(work, "init", "-q", sup.toString());
    Files.writeString(
        sup.resolve(".gitmodules"),
        "[submodule \"sub\"]\n\tpath = sub\n\turl = ../sub\n\tignore = all\n");
    git(sup, "add", ".gitmodules");
    git(sup, "update-index", "--add", "--cacheinfo", "160000," + old + ",sub");
    commit(sup, "base");

    assertEquals(0, status(sup, "diff", "--cached", "--quiet", "--ignore-submodules=none"));
    git(sup, "update-index", "--add", "--cacheinfo", "160000," + moved + ",sub");
    assertEquals(
        0,
        status(sup, "diff", "--cached", "--quiet"),
        "a bare guard now sees a staged gitlink under ignore = all; the flag may be redundant");
    assertEquals(1, status(sup, "diff", "--cached", "--quiet", "--ignore-submodules=none"));
  }

  // --- helpers ---------------------------------------------------------------------------------

  private static List<EventTriggerFile> packaged() {
    return new CiPlatformPipelines().files();
  }

  private static void commit(Path repo, String message) throws Exception {
    git(repo, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", message);
  }

  private static void git(Path dir, String... args) throws Exception {
    assertEquals(0, status(dir, args), "git " + String.join(" ", args));
  }

  private static String out(Path dir, String... args) throws Exception {
    Process process = start(dir, args);
    String text = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
    assertTrue(process.waitFor(30, TimeUnit.SECONDS));
    return text;
  }

  private static int status(Path dir, String... args) throws Exception {
    Process process = start(dir, args);
    process.getInputStream().readAllBytes();
    assertTrue(process.waitFor(30, TimeUnit.SECONDS));
    return process.exitValue();
  }

  private static Process start(Path dir, String... args) throws Exception {
    List<String> command = new java.util.ArrayList<>();
    command.add("git");
    command.addAll(List.of(args));
    return new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
  }

  private static void syntax(Path dir, String script, String what) throws Exception {
    Path file = Files.createTempFile(dir, "script", ".sh");
    Files.writeString(file, script);
    Process process = new ProcessBuilder("bash", "-n", file.toString()).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(process.waitFor(30, TimeUnit.SECONDS), "bash -n did not return for " + what);
    assertEquals(0, process.exitValue(), "bash -n refused a step of " + what + ":\n" + output);
  }
}
