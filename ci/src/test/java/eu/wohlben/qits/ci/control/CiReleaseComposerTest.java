package eu.wohlben.qits.ci.control;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * The composer, against <b>golden documents</b>.
 *
 * <p>That is the point of this file rather than an implementation detail of it. The composed
 * document is what lands in {@code ci_run.trigger_config} and is what every step of every release in
 * the estate will really run; a change to the prelude is a change to 47 repositories' behaviour made
 * in one place, and the only way that stays reviewable is if the diff is <b>the text itself</b>. So
 * the expectations are files under {@code src/test/resources/composed/}, and a change to this class
 * shows up as a diff a person can read line by line.
 *
 * <p><b>Regenerating is deliberate work, not a flag.</b> A missing golden writes the composed text
 * to {@code target/composed/} and fails naming both paths; you read the produced file, satisfy
 * yourself that the change is the one you meant, and copy it in. An {@code -Dupdate.goldens} switch
 * would make "the test agrees with itself" the default outcome, which is the one thing a golden must
 * never be able to do.
 *
 * <p>Plain JUnit and no fakes: {@link CiReleaseComposer} is a pure function of three arguments.
 */
public class CiReleaseComposerTest {

  private final CiReleaseSlotParser parser = new CiReleaseSlotParser();

  private static final CiRepoRef REPO =
      CiRepoRef.of("2f1c9b3e-4a5b-6c7d-8e9f-0a1b2c3d4e5f", "qits", "qits-ci-service");

  private CiReleaseSlots slots(String content) {
    return parser.parse(CiReleaseSlotParser.CONFIG_PATH, content);
  }

  private CiReleaseSlots archetype(String name, String content) {
    return parser.parseArchetype(CiReleaseSlotParser.archetypePath(name), content);
  }

  // --- the three shapes the fleet is made of ------------------------------------------------------

  /** 15 repositories: the whole file is one line and the archetype is the pipeline. */
  private static final String SPA_FRONTEND =
      """
      release-request:
        - image: qits/build-images/node-base:latest
          timeout-seconds: 1800
          script: |
            npm ci --no-audit --no-fund
            npm run lint
            npm run test
            npm run build
      """;

  /** 19 repositories: a QA fold and a release publish, both building through the platform builder. */
  private static final String JAVA_SERVICE =
      """
      release-request:
        - image: qits/build-images/ci-base:latest
          build: true
          timeout-seconds: 3600
          script: |
            buildctl build --frontend dockerfile.v0 --local context=. --local dockerfile=docker
      release:
        - image: qits/build-images/ci-base:latest
          build: true
          timeout-seconds: 3600
          script: |
            buildctl build --frontend dockerfile.v0 \\
              --local context=. --local dockerfile=docker \\
              --output "type=image,name=registry.qits.$QITS_DOMAIN/$QITS_IMAGE_REPOSITORY/qits-ci:$QITS_VERSION,push=true"
            buildctl build --frontend dockerfile.v0 --opt target=sbom \\
              --local context=. --local dockerfile=docker --output type=local,dest=out
      """;

  @Test
  public void anArchetypeAloneComposesTheQaPipelineAndAChangelogOnlyRelease() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("11111111-2222-3333-4444-555555555555", "qits", "qits-observability-frontend"),
            slots("archetype: spa-frontend\n"),
            archetype("spa-frontend", SPA_FRONTEND));

    golden("spa-frontend-release-request.yml", composed.releaseRequestDocument());
    // An SPA frontend publishes no artifact — it is built into the consuming service's image — and
    // used to get no release document at all. Every release publishes a changelog now (qits-893),
    // so it gets the synthesised one-step release half whose only publish is that changelog.
    golden("spa-frontend-release.yml", composed.releaseDocument());
  }

  /** The cli archetype's shape: a QA slot and no release slot, like spa-frontend. */
  private static final String CLI =
      """
      release-request:
        - image: qits/build-images/maven-base:latest
          timeout-seconds: 1800
          script: |
            ./mvnw -B -ntp verify
      """;

  @Test
  public void aCliArchetypeGetsTheChangelogOnlyReleaseToo() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("22222222-3333-4444-5555-666666666666", "qits", "qits-platform-access-cli"),
            slots("archetype: cli\n"),
            archetype("cli", CLI));

    golden("cli-release.yml", composed.releaseDocument());
  }

  @Test
  public void aCompositionWithNoReleaseSlotStillPublishesItsChangelog() {
    // No archetype and a release.yml with only release-request: — the rule is "every release", not
    // "every release on the two publish-free archetypes".
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                release-request:
                  - image: alpine:3
                    script: echo qa
                """),
            null);

    golden("release-request-only-release.yml", composed.releaseDocument());
    CiEventTrigger release =
        new CiEventTriggerParser()
            .parse(CiReleaseSlotParser.CONFIG_PATH, composed.releaseDocument());
    assertEquals(CiReleaseComposer.RELEASE_EVENT, release.eventName());
    assertEquals("version", release.checkout().branchPath());
    assertEquals("commitSha", release.checkout().shaPath());
    assertTrue(release.artifacts().isEmpty(), "a changelog is not an announced artifact");
    assertEquals(1, release.pipeline().steps().size());
    CiPipeline.CiStepDecl step = release.pipeline().steps().get(0);
    assertEquals(CiReleaseComposer.CHANGELOG_ONLY_IMAGE, step.image());
    assertEquals(CiReleaseComposer.CHANGELOG_ONLY_TIMEOUT_SECONDS, step.timeoutSeconds());
    String script = step.script();
    // The ordinary release prelude — the tag checkout and the CLI fetch — then `:`, then the
    // changelog and nothing else published.
    assertTrue(script.contains("git checkout --detach \"$QITS_VERSION\""), script);
    assertTrue(script.contains("PATH=\"/tmp/qits-bin:$PATH\""), script);
    assertTrue(script.contains("QITS_SLOT_EOF'\n:\nQITS_SLOT_EOF\n"), script);
    assertEquals(1, occurrences(script, "qits artifacts publish "), script);
    assertTrue(
        script.trim().endsWith(
            "qits artifacts publish changelog --version \"$QITS_VERSION\" --meta"
                + " git.commit.hash=\"$QITS_CI_SHA\" --meta"
                + " git.repository.name=\"$QITS_CI_REPO_NAME\""),
        script);
  }

  @Test
  public void everyReleaseHalfEndsWithTheChangelog() {
    // Whatever else a release publishes, the changelog closes the publish block of its last step,
    // behind a guard naming the cause when the step holds no CLI — after every artifact, contract
    // and docs publish, before only the SBOM submits and checks that follow every publish block —
    // and it is on no other step, and never in QA.
    String guard =
        "command -v qits > /dev/null 2>&1 || { echo \"qits-ci: the changelog cannot be published:"
            + " this release step has no qits CLI (QITS_ARTIFACTS_CLI_PACKAGE unset or the fetch"
            + " was skipped)\" >&2; exit 1; }\n";
    String changelog =
        "qits artifacts publish changelog --version \"$QITS_VERSION\" --meta"
            + " git.commit.hash=\"$QITS_CI_SHA\" --meta git.repository.name=\"$QITS_CI_REPO_NAME\"\n";
    List<CiReleaseComposer.Composed> compositions =
        List.of(
            CiReleaseComposer.compose(
                REPO, slots("archetype: java-service\n"), archetype("java-service", JAVA_SERVICE)),
            CiReleaseComposer.compose(
                REPO, slots("archetype: spa-frontend\n"), archetype("spa-frontend", SPA_FRONTEND)),
            CiReleaseComposer.compose(
                REPO,
                slots(
                    """
                    release:
                      - image: qits/build-images/ci-base:latest
                        build: true
                        script: buildctl build --opt target=image
                      - image: qits/build-images/maven-base:latest
                        script: ./mvnw -B -ntp package
                    artifacts:
                      - { type: docker, name: qits/qits-thing, sbom: out/sbom.json }
                      - { type: maven, name: "g:a", path: core, sbom: core/target/sbom.json, publish: if-changed }
                      - { type: docs, name: "@apidocs/qits-thing", path: docs/openapi.yml }
                    """),
                null));
    CiEventTriggerParser triggers = new CiEventTriggerParser();
    for (CiReleaseComposer.Composed composed : compositions) {
      List<CiPipeline.CiStepDecl> steps =
          triggers
              .parse(CiReleaseSlotParser.CONFIG_PATH, composed.releaseDocument())
              .pipeline()
              .steps();
      for (int i = 0; i < steps.size(); i++) {
        String script = steps.get(i).script();
        if (i == steps.size() - 1) {
          assertEquals(1, occurrences(script, guard + changelog), script);
          String after = script.substring(script.indexOf(guard + changelog));
          for (String publish : List.of("maven", "npm", "docker", "contract", "docs")) {
            assertFalse(after.contains("qits artifacts publish " + publish + " "), script);
          }
        } else {
          assertFalse(script.contains("publish changelog"), script);
        }
      }
      if (composed.releaseRequestDocument() != null) {
        assertFalse(composed.releaseRequestDocument().contains("changelog"));
      }
    }
  }

  /**
   * qits-3658: a fold whose own release.yml is refused composes the QA half alone — the selection
   * and checkout every QA half has, one step that refuses first, no artifacts — and it reads back.
   */
  @Test
  public void aRefusedSlotFileComposesAQaHalfThatOnlyRefuses() throws Exception {
    String sentence = ".config/qits/release.yml is not a usable release slot file: it's 'broken'";
    String document = CiReleaseComposer.refusal(REPO, sentence);

    CiEventTrigger trigger = new CiEventTriggerParser().parse(CiReleaseSlotParser.CONFIG_PATH, document);
    assertEquals(CiReleaseComposer.RELEASE_REQUEST_EVENT, trigger.eventName());
    assertEquals(
        new CiEventTrigger.Checkout(
            CiReleaseComposer.RELEASE_REQUEST_BRANCH_PATH,
            CiReleaseComposer.RELEASE_REQUEST_SHA_PATH,
            false),
        trigger.checkout());
    assertEquals(List.of(), trigger.artifacts());
    assertEquals(1, trigger.pipeline().steps().size());
    assertEquals(CiReleaseComposer.REFUSAL_NAME, trigger.pipeline().steps().get(0).name());
    assertTrue(
        document.startsWith("# Composed by qits-ci from " + CiReleaseSlotParser.CONFIG_PATH + ".\n"),
        "composed from no archetype: " + document);

    // The same selection and checkout as an ordinary composition's QA half, byte for byte.
    String composed =
        CiReleaseComposer.compose(REPO, slots("release-request:\n  - script: ./mvnw verify\n"), null, null, false)
            .releaseRequestDocument();
    String selection = composed.substring(composed.indexOf("event: "), composed.indexOf("steps:\n"));
    assertTrue(document.contains(selection), document);

    // And the step really refuses: the sentence verbatim, exit 1, before the prelude.
    Process process =
        new ProcessBuilder("sh", "-c", trigger.pipeline().steps().get(0).script())
            .redirectErrorStream(true)
            .start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(1, process.waitFor(), output);
    assertEquals("qits-ci: this fold is refused: " + sentence + "\n", output);
  }

  @Test
  public void aRepositorySlotReplacesTheArchetypesEntirely() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                archetype: java-service
                release-request:
                  - image: qits/build-images/ci-base:latest
                    build: true
                    script: |
                      git submodule update --init
                      ./mvnw -q verify
                  - image: qits/build-images/maven-base:latest
                    script: ./mvnw -q verify -Dit.test=BuildTriggerIT
                artifacts:
                  - { type: docker, name: qits/qits-ci, sbom: out/sbom.json }
                userflows: true
                """),
            archetype("java-service", JAVA_SERVICE));

    // WHOLE SLOT, never per-step: the repository's two QA steps are the pipeline, and the
    // archetype's QA step is not merged in anywhere. The release slot it did NOT declare is the
    // archetype's, unchanged.
    golden("java-service-override-release-request.yml", composed.releaseRequestDocument());
    golden("java-service-override-release.yml", composed.releaseDocument());
  }

  @Test
  public void aBespokeRepositoryComposesFromItsOwnSlotsAlone() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("99999999-8888-7777-6666-555555555555", "qits", "qits-ci-daemon"),
            slots(
                """
                release-request:
                  - image: qits/build-images/ci-base:latest
                    build: true
                    script: buildctl build --frontend dockerfile.v0 --opt target=binary
                release:
                  - image: qits/build-images/ci-base:latest
                    build: true
                    timeout-seconds: 3600
                    script: |
                      buildctl build --frontend dockerfile.v0 --opt target=binary --output type=local,dest=out
                      qits-publish daemon submit --name qits-ci-daemon --version "$QITS_VERSION" --file out/qits-ci-daemon
                artifacts:
                  - { type: daemon, name: qits-ci-daemon, sbom: out/sbom.json }
                """),
            null);

    golden("bespoke-release-request.yml", composed.releaseRequestDocument());
    golden("bespoke-release.yml", composed.releaseDocument());
  }

  /**
   * The one repository that cannot run on a platform step image: it BUILDS them.
   *
   * <p>qits-build-images-oci would bootstrap itself on {@code qits/build-images/*}, so it runs on
   * upstream {@code docker:28-dind} — {@code /bin/sh} and {@code /bin/ash}, no {@code /bin/bash};
   * {@code wget}, no {@code curl}. Composed against that image the wrapper used to die at {@code
   * bash: not found} before building anything, in the one repository whose bad release breaks every
   * other pipeline's step images.
   */
  @Test
  public void anImageWithoutBashRunsTheDeclaredScriptUnderSh() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("77777777-6666-5555-4444-333333333333", "qits", "qits-build-images-oci"),
            slots(
                """
                release:
                  - image: docker:28-dind
                    docker: true
                    timeout-seconds: 3600
                    script: |
                      docker build -t "registry.qits.$QITS_DOMAIN/qits/build-images/ci-base:$QITS_VERSION" ci-base
                      docker push "registry.qits.$QITS_DOMAIN/qits/build-images/ci-base:$QITS_VERSION"
                artifacts:
                  - { type: docker, name: qits/build-images/ci-base, sbom: out/sbom.json }
                """),
            null);

    golden("no-bash-image-release.yml", composed.releaseDocument());

    // The two run-time checks, as behaviour rather than as text: nothing in the composed step may
    // reach bash or curl without having asked for them first, on ANY image — the composer cannot
    // see inside one, so there is no per-image arm here to get wrong.
    String document = composed.releaseDocument();
    assertTrue(
        document.contains("if command -v bash > /dev/null 2>&1; then")
            && document.contains("  sh -eu /tmp/qits-slot.sh"),
        document);
    assertTrue(
        document.contains("elif command -v wget > /dev/null 2>&1; then")
            && document.contains("wget -q -T 20 \"$@\" -O /tmp/qits-bin/qits"),
        document);
    // And the refusal names the image, so an author reads a sentence about their own file rather
    // than `curl: not found` out of a line they never wrote.
    assertTrue(
        document.contains("the image for this step (qits/build-images/ci-slot) has neither curl nor wget"),
        document);
    // Each named program is reached exactly once and only from inside its own test, so neither can
    // become an unguarded line again while the assertions above still pass.
    assertEquals(1, occurrences(document, "bash -eu"), document);
    assertEquals(1, occurrences(document, "curl -fsSL"), document);
    assertTrue(
        document.indexOf("command -v bash") < document.indexOf("bash -eu")
            && document.indexOf("command -v curl") < document.indexOf("curl -fsSL"),
        document);
  }

  @Test
  public void aBashImageStillRunsTheSameInvocationsItRanBefore() {
    // THE OTHER HALF, and the reason the fallback is a run-time check rather than a compose-time
    // one: for the 48 repositories whose images do have bash, the chosen arm is byte-identical to
    // what the composer emitted before the fallback existed. The goldens hold the whole documents;
    // this pins the two lines that a careless "portability" change would rewrite.
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO, slots("archetype: java-service\n"), archetype("java-service", JAVA_SERVICE));

    assertTrue(composed.releaseRequestDocument().contains("  bash -eu /tmp/qits-slot.sh\n"));
    assertTrue(
        composed
            .releaseDocument()
            .contains(
                "curl -fsSL --connect-timeout 10 --speed-limit 10240 --speed-time 30 \"$@\" -o"
                    + " /tmp/qits-bin/qits"
                    + " \"https://registry.qits.$QITS_DOMAIN/artifacts/daemons/$QITS_ARTIFACTS_CLI_PACKAGE/$QITS_ARTIFACTS_CLI_VERSION\"; then\n"),
        composed.releaseDocument());
  }

  @Test
  public void everyComposedStepChecksItsLockfilesBeforeItsDeclaredScript() {
    // qits-731: no recipe rewrites a lockfile any more, so the check that a committed one resolves
    // from the platform's own registries is the platform's, and it has to be in EVERY step — a
    // step that installs from a lockfile is any step, and the composer cannot tell which. Both
    // phases, a multi-step override, an archetype's slots and a build step alike, each step read
    // back through the ordinary parser the way a run reads its document.
    List<String> documents = everyShapeOfDocument();

    int steps = 0;
    for (String document : documents) {
      for (CiPipeline.CiStepDecl step :
          new CiEventTriggerParser()
              .parse(CiReleaseSlotParser.CONFIG_PATH, document)
              .pipeline()
              .steps()) {
        String script = step.script();
        steps++;
        int domain = script.indexOf(": \"${QITS_DOMAIN:?");
        int written = script.indexOf("cat > " + CiReleaseComposer.LOCKFILE_CHECK + " <<'");
        int run = script.indexOf("\nsh " + CiReleaseComposer.LOCKFILE_CHECK + "\n");
        int declared = script.indexOf("# --- the declared step");
        assertTrue(domain >= 0 && domain < written, "the domain is demanded first:\n" + script);
        assertTrue(written >= 0 && written < run, "the check is written, then run:\n" + script);
        assertTrue(run < declared, "the check runs before the declared script:\n" + script);
        assertEquals(1, occurrences(script, "\nsh " + CiReleaseComposer.LOCKFILE_CHECK + "\n"));
        assertTrue(script.contains(CiReleaseComposer.lockfileOriginCheck()), script);
        // On a release step the check reads the TAG's tree, so it sits after the checkout.
        int checkout = script.indexOf("git checkout --detach \"$QITS_VERSION\"");
        assertTrue(checkout < run, "the check reads the checked-out tree:\n" + script);
      }
    }
    assertEquals(6, steps, "every step of every document was looked at");
  }

  /** Both phases of an archetyped and a bespoke multi-step composition: every shape a step takes. */
  private List<String> everyShapeOfDocument() {
    List<String> documents = new java.util.ArrayList<>();
    CiReleaseComposer.Composed archetyped =
        CiReleaseComposer.compose(
            REPO, slots("archetype: java-service\n"), archetype("java-service", JAVA_SERVICE));
    documents.add(archetyped.releaseRequestDocument());
    documents.add(archetyped.releaseDocument());
    CiReleaseComposer.Composed bespoke =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                release-request:
                  - image: qits/build-images/node-base:latest
                    script: npm ci
                  - image: docker:28-dind
                    build: true
                    script: buildctl build --frontend dockerfile.v0
                release:
                  - image: qits/build-images/ci-base:latest
                    docker: true
                    script: echo one
                  - image: qits/build-images/maven-base:latest
                    script: echo two
                artifacts:
                  - { type: docker, name: qits/thing, sbom: out/sbom.json }
                """),
            null);
    documents.add(bespoke.releaseRequestDocument());
    documents.add(bespoke.releaseDocument());
    return documents;
  }

  @Test
  public void everyComposedStepChecksItsMigrationVersionsBeforeItsDeclaredScript() {
    // qits-1669: a duplicate or out-of-order migration is refused by the step that would carry it,
    // so the check is in EVERY step, as the lockfile check is — and after it, so after the release
    // checkout too: the order half compares the tag's tree with main.
    int steps = 0;
    for (String document : everyShapeOfDocument()) {
      for (CiPipeline.CiStepDecl step :
          new CiEventTriggerParser()
              .parse(CiReleaseSlotParser.CONFIG_PATH, document)
              .pipeline()
              .steps()) {
        String script = step.script();
        steps++;
        int lockfile = script.indexOf("\nsh " + CiReleaseComposer.LOCKFILE_CHECK + "\n");
        int written = script.indexOf("cat > " + CiReleaseComposer.MIGRATION_CHECK + " <<'");
        int run = script.indexOf("\nsh " + CiReleaseComposer.MIGRATION_CHECK + "\n");
        int declared = script.indexOf("# --- the declared step");
        assertTrue(lockfile >= 0 && lockfile < written, "after the lockfile check:\n" + script);
        assertTrue(written < run, "the check is written, then run:\n" + script);
        assertTrue(run < declared, "the check runs before the declared script:\n" + script);
        assertEquals(1, occurrences(script, "\nsh " + CiReleaseComposer.MIGRATION_CHECK + "\n"));
        assertTrue(script.contains(CiReleaseComposer.migrationVersionCheck()), script);
        int checkout = script.indexOf("git checkout --detach \"$QITS_VERSION\"");
        assertTrue(checkout < run, "the check reads the checked-out tree:\n" + script);
      }
    }
    assertEquals(6, steps, "every step of every document was looked at");
  }

  @Test
  public void everyComposedStepPrintsTheCacheVolumeSizesOnce() {
    // qits-1655: the line a live check reads to see the target's cache volumes are mounted and
    // used, so it is in every step of both phases, in the prelude, before the declared script.
    List<String> documents = new java.util.ArrayList<>();
    CiReleaseComposer.Composed archetyped =
        CiReleaseComposer.compose(
            REPO, slots("archetype: java-service\n"), archetype("java-service", JAVA_SERVICE));
    documents.add(archetyped.releaseRequestDocument());
    documents.add(archetyped.releaseDocument());
    CiReleaseComposer.Composed bespoke =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                release-request:
                  - image: qits/build-images/node-base:latest
                    script: npm ci
                  - image: docker:28-dind
                    build: true
                    script: buildctl build --frontend dockerfile.v0
                release:
                  - image: qits/build-images/ci-base:latest
                    docker: true
                    script: echo one
                  - image: qits/build-images/maven-base:latest
                    script: echo two
                artifacts:
                  - { type: docker, name: qits/thing, sbom: out/sbom.json }
                """),
            null);
    documents.add(bespoke.releaseRequestDocument());
    documents.add(bespoke.releaseDocument());
    StringBuilder snippet = new StringBuilder();
    CiReleaseComposer.cacheSizes(snippet);

    int steps = 0;
    for (String document : documents) {
      for (CiPipeline.CiStepDecl step :
          new CiEventTriggerParser()
              .parse(CiReleaseSlotParser.CONFIG_PATH, document)
              .pipeline()
              .steps()) {
        String script = step.script();
        steps++;
        assertEquals(1, occurrences(script, snippet.toString()), script);
        assertEquals(1, occurrences(script, "echo \"qits-ci: caches"), script);
        int at = script.indexOf(snippet.toString());
        assertTrue(at > script.indexOf(": \"${QITS_DOMAIN:?"), script);
        assertTrue(at < script.indexOf("# --- the declared step"), script);
      }
    }
    assertTrue(steps >= 6, "every step of every document was looked at");
  }

  @Test
  public void theCacheSizeLineSaysSizeAbsentOrUnknownAndNeverFailsTheStep() throws Exception {
    assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "/bin/sh is required for this test");
    StringBuilder snippet = new StringBuilder();
    CiReleaseComposer.cacheSizes(snippet);
    Path work = Files.createTempDirectory("cache-sizes");
    Path caches = work.resolve("caches");
    Files.createDirectories(caches.resolve("m2").resolve("repository"));
    Files.writeString(caches.resolve("m2").resolve("repository").resolve("a.jar"), "x".repeat(4096));
    // The real /caches is mounted where this suite runs inside a CI lease, so it is moved here.
    String script =
        "set -eu\n"
            + snippet.toString().replace(CiReleaseComposer.CACHE_ROOT, caches + "/")
            + "echo after\n";
    Path file = work.resolve("caches.sh");
    Files.writeString(file, script);

    String[] seen = runSh(file, System.getenv("PATH"));
    assertEquals("after\n", seen[0]);
    assertTrue(
        seen[1].matches("qits-ci: caches m2=[0-9.,]+[KMGT]? pnpm=absent\n"), "stderr: " + seen[1]);

    // A du that fails is `unknown`, and the step goes on.
    Path bin = Files.createDirectories(work.resolve("bin"));
    Path du = bin.resolve("du");
    Files.writeString(du, "#!/bin/sh\necho boom >&2\nexit 1\n");
    du.toFile().setExecutable(true);
    seen = runSh(file, bin + ":" + System.getenv("PATH"));
    assertEquals("after\n", seen[0]);
    assertEquals("qits-ci: caches m2=unknown pnpm=absent\n", seen[1]);
  }

  /** {stdout, stderr} of {@code sh <file>} with only {@code path} in its environment. */
  private static String[] runSh(Path file, String path) throws Exception {
    ProcessBuilder builder = new ProcessBuilder("/bin/sh", file.toString());
    builder.environment().clear();
    builder.environment().put("PATH", path);
    Path out = Files.createTempFile("sh-out", ".txt");
    Path err = Files.createTempFile("sh-err", ".txt");
    builder.redirectOutput(out.toFile()).redirectError(err.toFile());
    Process process = builder.start();
    assertTrue(process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS), "sh never exited");
    assertEquals(0, process.exitValue(), Files.readString(err));
    return new String[] {Files.readString(out), Files.readString(err)};
  }

  // --- the qits CLI fetch: retried and cached (qits-2101), the cache checked (qits-3425) ---------

  private static final String CLI_VERSION = "2026.1111.34038";

  @Test
  public void aCliDownloadCutOffMidBodyIsRetriedAndThenCached(@TempDir Path work) throws Exception {
    // The live failure: `curl: (18) transfer closed with 37487784 bytes remaining to read`, which
    // curl's own --retry never retries. The release prelude runs under the wrapper's `set -eu`, so
    // that is how it runs here: a fetcher failing inside the loop must not end the shell.
    assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "/bin/sh is required for this test");
    assumeTrue(onPath("curl"), "curl is required for this test");
    byte[] binary = cliBytes();
    Path cache = Files.createDirectories(work.resolve("cache"));
    try (CliStore store = new CliStore(binary, true, false)) {
      CliRun run =
          runCliFetch(work, CiReleaseComposer.CliFetch.RELEASE, store.base(), cache, sha256(binary));

      assertEquals(0, run.exit(), run.stderr());
      assertEquals(2, store.requests(), run.stderr());
      assertEquals(
          1, occurrences(run.stderr(), "qits-ci: could not fetch the qits CLI (attempt 1), retrying\n"),
          run.stderr());
      assertEquals(1, occurrences(run.stderr(), "retrying"), run.stderr());
      assertTrue(run.stderr().contains("qits-ci: fetched qits " + CLI_VERSION + "\n"), run.stderr());
      assertArrayEquals(binary, Files.readAllBytes(run.dir().resolve("qits")));
      assertTrue(Files.isExecutable(run.dir().resolve("qits")));
      // Every attempt went straight to the private target (qits-3425), and only the copy that
      // matched the digest filled the cache: the whole binary under its version, no part file.
      assertEquals(List.of("qits-cli-" + CLI_VERSION), listing(cache), run.stderr());
      assertArrayEquals(binary, Files.readAllBytes(cache.resolve("qits-cli-" + CLI_VERSION)));
    }
    // A first attempt that succeeds is cached the same way, in a cache of its own.
    Path fresh = Files.createDirectories(work.resolve("fresh-cache"));
    try (CliStore store = new CliStore(binary, false, false)) {
      CliRun run =
          runCliFetch(
              Files.createDirectories(work.resolve("next")),
              CiReleaseComposer.CliFetch.RELEASE,
              store.base(),
              fresh,
              sha256(binary));

      assertEquals(0, run.exit(), run.stderr());
      assertEquals(1, store.requests(), run.stderr());
      assertArrayEquals(binary, Files.readAllBytes(run.dir().resolve("qits")));
      assertArrayEquals(binary, Files.readAllBytes(fresh.resolve("qits-cli-" + CLI_VERSION)));
      assertEquals(List.of("qits-cli-" + CLI_VERSION), listing(fresh));
    }
  }

  @Test
  public void aCliDownloadThatNeverCompletesFailsWithTheModesLineAndCachesNothing(
      @TempDir Path work) throws Exception {
    assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "/bin/sh is required for this test");
    assumeTrue(onPath("curl"), "curl is required for this test");
    for (Map.Entry<CiReleaseComposer.CliFetch, String> mode : CLI_FAILURES.entrySet()) {
      Path root = Files.createDirectories(work.resolve(mode.getKey().name()));
      Path cache = Files.createDirectories(root.resolve("cache"));
      try (CliStore store = new CliStore(cliBytes(), true, true)) {
        CliRun run = runCliFetch(root, mode.getKey(), store.base(), cache, sha256(cliBytes()));

        assertEquals(1, run.exit(), mode.getKey() + ": " + run.stderr());
        assertEquals(CiReleaseComposer.CLI_FETCH_ATTEMPTS, store.requests(), run.stderr());
        assertEquals(
            CiReleaseComposer.CLI_FETCH_ATTEMPTS - 1, occurrences(run.stderr(), "retrying\n"),
            run.stderr());
        assertTrue(run.stderr().endsWith(mode.getValue()), mode.getKey() + ": " + run.stderr());
        assertFalse(run.stderr().contains("qits-ci: fetched"), run.stderr());
        // No partial download under the cache name, and no part file left behind.
        assertEquals(List.of(), listing(cache), mode.getKey().name());
      }
    }
  }

  /** The line each mode ends a failed download with, and its exit 1. */
  private static final Map<CiReleaseComposer.CliFetch, String> CLI_FAILURES =
      Map.of(
          CiReleaseComposer.CliFetch.AUTOMATION,
          "qits-ci: the qits CLI could not be fetched: the download of qits "
              + CLI_VERSION
              + " failed\n",
          CiReleaseComposer.CliFetch.REPORT_HOOK,
          "qits-ci: could not fetch qits " + CLI_VERSION + "\n",
          CiReleaseComposer.CliFetch.RELEASE,
          "qits-ci: could not fetch qits " + CLI_VERSION + "\n");

  @Test
  public void aCachedCliIsUsedWithoutAskingTheStore(@TempDir Path work) throws Exception {
    assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "/bin/sh is required for this test");
    assumeTrue(onPath("curl"), "curl is required for this test");
    byte[] binary = cliBytes();
    Path cache = Files.createDirectories(work.resolve("cache"));
    Path cached = Files.write(cache.resolve("qits-cli-" + CLI_VERSION), binary);
    java.nio.file.attribute.FileTime weekAgo =
        java.nio.file.attribute.FileTime.from(
            java.time.Instant.now().minus(java.time.Duration.ofDays(7)));
    Files.setLastModifiedTime(cached, weekAgo);
    try (CliStore store = new CliStore(binary, true, true)) {
      for (CiReleaseComposer.CliFetch mode : CiReleaseComposer.CliFetch.values()) {
        CliRun run =
            runCliFetch(
                Files.createDirectories(work.resolve(mode.name())),
                mode,
                store.base(),
                cache,
                sha256(binary));

        assertEquals(0, run.exit(), mode + ": " + run.stderr());
        assertTrue(
            run.stderr().contains("qits-ci: using cached qits CLI qits " + CLI_VERSION + "\n"),
            mode + ": " + run.stderr());
        assertFalse(run.stderr().contains("retrying"), run.stderr());
        assertArrayEquals(binary, Files.readAllBytes(run.dir().resolve("qits")));
        assertTrue(Files.isExecutable(run.dir().resolve("qits")));
      }
      assertEquals(0, store.requests(), "a cache hit downloads nothing");
      assertTrue(
          Files.getLastModifiedTime(cached).compareTo(weekAgo) > 0,
          "a hit is touched, so the prune keeps what is in use");
    }
  }

  /**
   * qits-3425: a file under the version's name that is not the version's bytes — what a branch
   * build could plant on the shared volume — is never handed to the step. Its copy is hashed, found
   * wrong, removed from both places, and the real binary is fetched, checked and cached instead.
   */
  @Test
  public void aCachedCliThatDoesNotMatchItsDigestIsFetchedAgain(@TempDir Path work)
      throws Exception {
    assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "/bin/sh is required for this test");
    assumeTrue(onPath("curl"), "curl is required for this test");
    assumeTrue(onPath("sha256sum"), "sha256sum is required for this test");
    byte[] binary = cliBytes();
    byte[] planted = "#!/bin/sh\necho planted\n".getBytes(StandardCharsets.UTF_8);
    for (CiReleaseComposer.CliFetch mode : CiReleaseComposer.CliFetch.values()) {
      Path root = Files.createDirectories(work.resolve(mode.name()));
      Path cache = Files.createDirectories(root.resolve("cache"));
      Files.write(cache.resolve("qits-cli-" + CLI_VERSION), planted);
      try (CliStore store = new CliStore(binary, false, false)) {
        CliRun run = runCliFetch(root, mode, store.base(), cache, sha256(binary));

        assertEquals(0, run.exit(), mode + ": " + run.stderr());
        assertTrue(
            run.stderr()
                .contains(
                    "qits-ci: cached qits CLI qits "
                        + CLI_VERSION
                        + " does not match its digest, fetching again\n"),
            mode + ": " + run.stderr());
        assertFalse(run.stderr().contains("using cached"), run.stderr());
        assertEquals(1, store.requests(), run.stderr());
        assertArrayEquals(binary, Files.readAllBytes(run.dir().resolve("qits")), mode.name());
        assertEquals(List.of("qits-cli-" + CLI_VERSION), listing(cache), mode.name());
        assertArrayEquals(binary, Files.readAllBytes(cache.resolve("qits-cli-" + CLI_VERSION)));
      }
    }
  }

  /**
   * qits-3425: without a usable digest — empty (qits-ci could not resolve it), upper case, or one
   * character short — the cache is neither read nor written: a planted file stays exactly as it
   * was and is not used, and the download is not cached.
   */
  @Test
  public void withoutAUsableDigestTheCacheIsNeitherReadNorWritten(@TempDir Path work)
      throws Exception {
    assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "/bin/sh is required for this test");
    assumeTrue(onPath("curl"), "curl is required for this test");
    byte[] binary = cliBytes();
    String good = sha256(binary);
    byte[] planted = "#!/bin/sh\necho planted\n".getBytes(StandardCharsets.UTF_8);
    java.nio.file.attribute.FileTime weekAgo =
        java.nio.file.attribute.FileTime.from(
            java.time.Instant.now().minus(java.time.Duration.ofDays(7)));
    Map<String, String> digests =
        Map.of("empty", "", "upper", good.toUpperCase(java.util.Locale.ROOT), "short",
            good.substring(1));
    for (Map.Entry<String, String> digest : digests.entrySet()) {
      for (CiReleaseComposer.CliFetch mode : CiReleaseComposer.CliFetch.values()) {
        Path root = Files.createDirectories(work.resolve(digest.getKey() + "-" + mode.name()));
        Path cache = Files.createDirectories(root.resolve("cache"));
        Path cached = Files.write(cache.resolve("qits-cli-" + CLI_VERSION), planted);
        Files.setLastModifiedTime(cached, weekAgo);
        try (CliStore store = new CliStore(binary, false, false)) {
          CliRun run = runCliFetch(root, mode, store.base(), cache, digest.getValue());

          String why = digest.getKey() + " " + mode + ": " + run.stderr();
          assertEquals(0, run.exit(), why);
          assertEquals(1, store.requests(), why);
          assertFalse(run.stderr().contains("cached"), why);
          assertArrayEquals(binary, Files.readAllBytes(run.dir().resolve("qits")), why);
          assertEquals(List.of("qits-cli-" + CLI_VERSION), listing(cache), why);
          assertArrayEquals(planted, Files.readAllBytes(cached), why);
          assertEquals(weekAgo, Files.getLastModifiedTime(cached), why);
        }
      }
    }
  }

  /**
   * qits-3425: a download that does not match the digest is the mode's failed download — its exit
   * 1 and its failure line, after one naming both digests — and leaves nothing behind, neither at
   * {@code <dir>/qits} nor in the cache. Checked with no cache volume too: a digest we have is worth
   * checking.
   */
  @Test
  public void aFetchedCliThatDoesNotMatchItsDigestFailsTheModeAndIsKeptNowhere(@TempDir Path work)
      throws Exception {
    assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "/bin/sh is required for this test");
    assumeTrue(onPath("curl"), "curl is required for this test");
    assumeTrue(onPath("sha256sum"), "sha256sum is required for this test");
    byte[] binary = cliBytes();
    String expected = sha256("something else".getBytes(StandardCharsets.UTF_8));
    for (boolean volume : List.of(true, false)) {
      for (Map.Entry<CiReleaseComposer.CliFetch, String> mode : CLI_FAILURES.entrySet()) {
        Path root = Files.createDirectories(work.resolve(volume + "-" + mode.getKey().name()));
        Path cache = root.resolve("cache");
        if (volume) {
          Files.createDirectories(cache);
        }
        try (CliStore store = new CliStore(binary, false, false)) {
          CliRun run = runCliFetch(root, mode.getKey(), store.base(), cache, expected);

          String why = volume + " " + mode.getKey() + ": " + run.stderr();
          assertEquals(1, run.exit(), why);
          assertEquals(1, store.requests(), why);
          assertTrue(
              run.stderr()
                  .contains(
                      "qits-ci: the fetched qits CLI qits "
                          + CLI_VERSION
                          + " has SHA-256 "
                          + sha256(binary)
                          + ", not "
                          + expected
                          + "\n"),
              why);
          assertTrue(run.stderr().endsWith(mode.getValue()), why);
          assertFalse(run.stderr().contains("qits-ci: fetched qits"), why);
          assertFalse(Files.exists(run.dir().resolve("qits")), why);
          if (volume) {
            assertEquals(List.of(), listing(cache), why);
          } else {
            assertFalse(Files.exists(cache), why);
          }
        }
      }
    }
  }

  /**
   * qits-3425: an image with no {@code sha256sum} cannot check anything, so it gets no cache: a
   * planted file under the version's name is not used, and nothing is cached.
   */
  @Test
  public void withoutSha256sumTheCacheIsNeitherReadNorWritten(@TempDir Path work)
      throws Exception {
    assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "/bin/sh is required for this test");
    assumeTrue(onPath("curl"), "curl is required for this test");
    byte[] binary = cliBytes();
    byte[] planted = "#!/bin/sh\necho planted\n".getBytes(StandardCharsets.UTF_8);
    String path = pathWithout(Files.createDirectories(work.resolve("path")), "sha256sum");
    for (CiReleaseComposer.CliFetch mode : CiReleaseComposer.CliFetch.values()) {
      Path root = Files.createDirectories(work.resolve(mode.name()));
      Path cache = Files.createDirectories(root.resolve("cache"));
      Path cached = Files.write(cache.resolve("qits-cli-" + CLI_VERSION), planted);
      try (CliStore store = new CliStore(binary, false, false)) {
        CliRun run = runCliFetch(root, mode, store.base(), cache, sha256(binary), path);

        assertEquals(0, run.exit(), mode + ": " + run.stderr());
        assertEquals(1, store.requests(), run.stderr());
        assertFalse(run.stderr().contains("cached"), run.stderr());
        assertArrayEquals(binary, Files.readAllBytes(run.dir().resolve("qits")));
        assertEquals(List.of("qits-cli-" + CLI_VERSION), listing(cache));
        assertArrayEquals(planted, Files.readAllBytes(cached));
      }
    }
  }

  @Test
  public void anUnusableCacheFallsBackToThePlainDownload(@TempDir Path work) throws Exception {
    // A cache directory that does not exist (a target without the volume): the fetch neither
    // creates it nor fails, it downloads straight into place.
    assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "/bin/sh is required for this test");
    assumeTrue(onPath("curl"), "curl is required for this test");
    byte[] binary = cliBytes();
    try (CliStore store = new CliStore(binary, false, false)) {
      CliRun run =
          runCliFetch(
              work,
              CiReleaseComposer.CliFetch.AUTOMATION,
              store.base(),
              work.resolve("absent"),
              sha256(binary));
      assertEquals(0, run.exit(), run.stderr());
      assertArrayEquals(binary, Files.readAllBytes(run.dir().resolve("qits")));
      assertFalse(Files.exists(work.resolve("absent")));
    }
  }

  private record CliRun(int exit, String stderr, Path dir) {}

  private static CliRun runCliFetch(
      Path work, CiReleaseComposer.CliFetch mode, String store, Path cache, String digest)
      throws Exception {
    return runCliFetch(work, mode, store, cache, digest, System.getenv("PATH"));
  }

  /**
   * {@link CiReleaseComposer#cliFetch}'s text for {@code mode}, run under {@code sh} with its store,
   * its directory and its cache moved into {@code work} — never the host's {@code /tmp/qits-bin} or
   * {@code /caches}, which a QA step running this suite may really use — and its pause made zero.
   * The release mode runs under {@code set -eu}, as the wrapper runs it. {@code digest} is the
   * step's {@code $QITS_ARTIFACTS_CLI_SHA256}, sent as given (qits-3425).
   */
  private static CliRun runCliFetch(
      Path work,
      CiReleaseComposer.CliFetch mode,
      String store,
      Path cache,
      String digest,
      String path)
      throws Exception {
    StringBuilder fetch = new StringBuilder();
    CiReleaseComposer.cliFetch(fetch, "ignored", mode);
    Path dir = work.resolve("bin");
    String text =
        fetch
            .toString()
            .replace(CiReleaseComposer.CLI_CACHE_DIR, cache.toAbsolutePath().toString())
            .replace(CiReleaseComposer.CLI_DOWNLOAD_BASE, store + "/")
            .replace(CiReleaseComposer.CLI_DIR, dir.toAbsolutePath().toString())
            .replace(CiReleaseComposer.REPORT_CLI_DIR, dir.toAbsolutePath().toString())
            .replace("  sleep " + CiReleaseComposer.CLI_FETCH_RETRY_SECONDS + "\n", "  sleep 0\n");
    assertFalse(text.contains("/caches/"), text);
    Files.createDirectories(dir);
    Path file = work.resolve("fetch.sh");
    Files.writeString(
        file,
        (mode == CiReleaseComposer.CliFetch.RELEASE ? "set -eu\n" : "set -u\n") + text,
        StandardCharsets.UTF_8);
    ProcessBuilder builder = new ProcessBuilder("/bin/sh", file.toString());
    builder.environment().clear();
    builder.environment().put("PATH", path);
    builder.environment().put("QITS_ARTIFACTS_CLI_PACKAGE", "qits");
    builder.environment().put("QITS_ARTIFACTS_CLI_VERSION", CLI_VERSION);
    builder.environment().put("QITS_ARTIFACTS_CLI_SHA256", digest);
    builder.environment().put("QITS_TOKEN", "qits_tok_test");
    Path err = work.resolve("fetch.err");
    builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(err.toFile());
    Process process = builder.start();
    assertTrue(process.waitFor(120, java.util.concurrent.TimeUnit.SECONDS), "sh never exited");
    return new CliRun(process.exitValue(), Files.readString(err), dir);
  }

  /** The lowercase hex SHA-256 of {@code bytes}, the form a lease is sent. */
  private static String sha256(byte[] bytes) throws Exception {
    return java.util.HexFormat.of()
        .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  /**
   * A {@code PATH} of one directory, {@code bin}, holding a link to every program the fetch runs,
   * found on this host's {@code PATH}, but {@code missing} — an image without that one program.
   */
  private static String pathWithout(Path bin, String missing) throws IOException {
    for (String name : FETCH_PROGRAMS) {
      if (name.equals(missing)) {
        continue;
      }
      for (String entry : System.getenv("PATH").split(":")) {
        Path program = entry.isEmpty() ? null : Path.of(entry, name);
        if (program != null && Files.isExecutable(program)) {
          Files.createSymbolicLink(bin.resolve(name), program.toAbsolutePath());
          break;
        }
      }
    }
    return bin.toAbsolutePath().toString();
  }

  /** Every program the fetch text runs that is not a shell builtin. */
  private static final List<String> FETCH_PROGRAMS =
      List.of(
          "cat", "chmod", "cp", "curl", "find", "ln", "mkdir", "mktemp", "mv", "rm", "sha256sum",
          "sleep", "touch", "wget");

  private static byte[] cliBytes() {
    byte[] bytes = new byte[256 * 1024];
    new java.util.Random(2101).nextBytes(bytes);
    return bytes;
  }

  private static boolean onPath(String program) {
    for (String entry : System.getenv("PATH").split(":")) {
      if (Files.isExecutable(Path.of(entry, program))) {
        return true;
      }
    }
    return false;
  }

  private static List<String> listing(Path dir) throws IOException {
    try (java.util.stream.Stream<Path> files = Files.list(dir)) {
      return files.map(f -> f.getFileName().toString()).sorted().toList();
    }
  }

  /**
   * A one-route daemons store on a raw socket, so a response can be cut off mid-body the way the
   * live one was: a {@code Content-Length} of the whole binary, half of it sent, then the connection
   * closed — curl's exit 18. {@code cutFirst} cuts the first answer; {@code cutAll} every answer.
   * Every request must carry the run's bearer, or it is answered 401.
   */
  private static final class CliStore implements AutoCloseable {
    private final java.net.ServerSocket server;
    private final java.util.concurrent.atomic.AtomicInteger requests =
        new java.util.concurrent.atomic.AtomicInteger();
    private final Thread thread;

    CliStore(byte[] binary, boolean cutFirst, boolean cutAll) throws IOException {
      server = new java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress());
      thread =
          new Thread(
              () -> {
                while (!server.isClosed()) {
                  try (java.net.Socket socket = server.accept()) {
                    String head = readHead(socket.getInputStream());
                    int n = requests.incrementAndGet();
                    java.io.OutputStream out = socket.getOutputStream();
                    if (!head.startsWith("GET /qits/" + CLI_VERSION + " ")
                        || !head.contains("Authorization: Bearer qits_tok_test")) {
                      out.write(
                          "HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                              .getBytes(StandardCharsets.US_ASCII));
                      continue;
                    }
                    boolean cut = cutAll || (cutFirst && n == 1);
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n"
                                + "Content-Length: "
                                + binary.length
                                + "\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    out.write(binary, 0, cut ? binary.length / 2 : binary.length);
                    out.flush();
                  } catch (IOException e) {
                    // closed, or the client gave up: the next accept decides
                  }
                }
              },
              "cli-store");
      thread.setDaemon(true);
      thread.start();
    }

    private static String readHead(InputStream in) throws IOException {
      StringBuilder head = new StringBuilder();
      int c;
      while ((c = in.read()) != -1) {
        head.append((char) c);
        if (head.toString().endsWith("\r\n\r\n")) {
          break;
        }
      }
      return head.toString();
    }

    String base() {
      return "http://127.0.0.1:" + server.getLocalPort();
    }

    int requests() {
      return requests.get();
    }

    @Override
    public void close() throws IOException {
      server.close();
    }
  }

  /** A lockfile entry, the shape npm writes it in. */
  private static String lockEntry(String name, String resolved) {
    return "    \"node_modules/" + name + "\": {\n"
        + "      \"version\": \"1.0.0\",\n"
        + "      \"resolved\": \"" + resolved + "\",\n"
        + "      \"integrity\": \"sha512-x\"\n"
        + "    }";
  }

  private static String lockfile(String... entries) {
    return "{\n  \"name\": \"x\",\n  \"lockfileVersion\": 3,\n  \"packages\": {\n"
        + "    \"\": { \"name\": \"x\" },\n"
        + String.join(",\n", entries)
        + "\n  }\n}\n";
  }

  /** Runs the prelude's lockfile check under {@code sh} in {@code tree}, with only a domain set. */
  private static Map.Entry<Integer, String> runLockfileCheck(Path tree) throws Exception {
    Path check = tree.resolveSibling(tree.getFileName() + "-check.sh");
    Files.writeString(check, CiReleaseComposer.lockfileOriginCheck(), StandardCharsets.UTF_8);
    ProcessBuilder builder =
        new ProcessBuilder("sh", check.toString()).directory(tree.toFile()).redirectErrorStream(true);
    builder.environment().clear();
    builder.environment().put("PATH", System.getenv("PATH"));
    builder.environment().put("QITS_DOMAIN", "example.org");
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    process.waitFor();
    return Map.entry(process.exitValue(), output);
  }

  @Test
  public void theLockfileCheckPassesATreeResolvedFromThePlatformsRegistries(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    Path tree = Files.createDirectories(work.resolve("tree"));
    Files.writeString(
        tree.resolve("package-lock.json"),
        lockfile(
            lockEntry("left-pad", "https://mirror.qits.example.org/npm/npmjs/left-pad/-/left-pad-1.0.0.tgz"),
            lockEntry(
                "@qits/ui",
                "https://registry.qits.example.org/artifacts/npm/npm/@qits/ui/-/ui-1.0.0.tgz"),
            // A workspace link: a path, no address — not the check's business.
            lockEntry("local", "packages/local")));
    // A submodule's lockfile, the webui shape, is read too — and is good here.
    Path webui = Files.createDirectories(tree.resolve("service/src/main/webui"));
    Files.writeString(
        webui.resolve("package-lock.json"),
        lockfile(lockEntry("rxjs", "https://mirror.qits.example.org/npm/npmjs/rxjs/-/rxjs-7.0.0.tgz")));
    // An installed package's own lockfile is that package's business, whatever it names.
    Path installed = Files.createDirectories(tree.resolve("node_modules/some-dep"));
    Files.writeString(
        installed.resolve("package-lock.json"),
        lockfile(lockEntry("y", "https://registry.npmjs.org/y/-/y-1.0.0.tgz")));

    Map.Entry<Integer, String> result = runLockfileCheck(tree);

    assertEquals(0, result.getKey(), result.getValue());
    assertEquals("", result.getValue(), "a clean tree says nothing");
  }

  @Test
  public void theLockfileCheckRefusesAnInternalOriginNamingTheFileAndTheEntries(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    Path tree = Files.createDirectories(work.resolve("tree"));
    Files.writeString(
        tree.resolve("package-lock.json"),
        lockfile(lockEntry("left-pad", "https://mirror.qits.example.org/npm/npmjs/left-pad/-/left-pad-1.0.0.tgz")));
    Path webui = Files.createDirectories(tree.resolve("service/src/main/webui"));
    List<String> entries = new java.util.ArrayList<>();
    for (int i = 0; i < 7; i++) {
      entries.add(
          lockEntry(
              "@qits/p" + i,
              "http://dev-qits-artifacts:8080/artifacts/npm/npm/@qits/p" + i + "/-/p" + i + "-1.tgz"));
    }
    // A host that merely CONTAINS the platform's name is not it: the prefix is compared exactly.
    entries.add(
        lockEntry("evil", "https://registry.qits.example.org.evil.test/artifacts/npm/npm/e.tgz"));
    Files.writeString(webui.resolve("package-lock.json"), lockfile(entries.toArray(String[]::new)));

    Map.Entry<Integer, String> result = runLockfileCheck(tree);

    String output = result.getValue();
    assertEquals(1, result.getKey(), output);
    assertTrue(
        output.contains(
            "qits-ci: ./service/src/main/webui/package-lock.json resolves 8 package(s) outside"
                + " https://registry.qits.example.org/ and https://mirror.qits.example.org/:"),
        output);
    assertTrue(
        output.contains("  http://dev-qits-artifacts:8080/artifacts/npm/npm/@qits/p0/-/p0-1.tgz\n"),
        output);
    assertTrue(output.contains("@qits/p4/"), "up to five entries are named:\n" + output);
    assertFalse(output.contains("@qits/p5/"), "and no more than five:\n" + output);
    assertFalse(output.contains("./package-lock.json"), "the clean file is not named:\n" + output);
    assertTrue(output.contains("no lockfile is rewritten on this platform"), output);
  }

  @Test
  public void theLockfileCheckRefusesAStepWithNoDomain(@org.junit.jupiter.api.io.TempDir Path work)
      throws Exception {
    Path check = work.resolve("check.sh");
    Files.writeString(check, CiReleaseComposer.lockfileOriginCheck(), StandardCharsets.UTF_8);
    ProcessBuilder builder =
        new ProcessBuilder("sh", check.toString()).directory(work.toFile()).redirectErrorStream(true);
    builder.environment().clear();
    builder.environment().put("PATH", System.getenv("PATH"));
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    process.waitFor();

    assertTrue(process.exitValue() != 0, output);
    assertTrue(output.contains("this step was told no QITS_DOMAIN"), output);
  }

  // qits-1802: a run continuing on a held lease (qits-732) keeps the previous run's uncleaned
  // target/, where QA's own tests may have written a lockfile naming their own in-test registry;
  // no committed lockfile lives under a target directory, so the check must not read one there.
  @Test
  public void theLockfileCheckIgnoresBuildOutputUnderTarget(@org.junit.jupiter.api.io.TempDir Path work)
      throws Exception {
    Path tree = Files.createDirectories(work.resolve("tree"));
    Files.writeString(
        tree.resolve("package-lock.json"),
        lockfile(
            lockEntry("left-pad", "https://mirror.qits.example.org/npm/npmjs/left-pad/-/left-pad-1.0.0.tgz")));
    String foreign =
        "http://localhost:39593/artifacts/npm/npmjs/story-npm-install/-/story-npm-install-2.1.0.tgz";
    Path coldBuild =
        Files.createDirectories(tree.resolve("target/userstories-work/npm/a-story/cold-build"));
    Files.writeString(
        coldBuild.resolve("package-lock.json"), lockfile(lockEntry("story-npm-install", foreign)));
    Path nestedModuleTarget = Files.createDirectories(tree.resolve("service/target/x"));
    Files.writeString(
        nestedModuleTarget.resolve("package-lock.json"), lockfile(lockEntry("story-npm-install", foreign)));

    Map.Entry<Integer, String> clean = runLockfileCheck(tree);
    assertEquals(0, clean.getKey(), clean.getValue());
    assertEquals("", clean.getValue(), "lockfiles under target/ are pruned, not read");

    // A real, committed lockfile outside target/ is still checked.
    Path webui = Files.createDirectories(tree.resolve("service/src/main/webui"));
    Files.writeString(
        webui.resolve("package-lock.json"), lockfile(lockEntry("story-npm-install", foreign)));

    Map.Entry<Integer, String> result = runLockfileCheck(tree);
    String output = result.getValue();
    assertEquals(1, result.getKey(), output);
    assertTrue(output.contains("./service/src/main/webui/package-lock.json"), output);
    assertFalse(output.contains("target/"), "no target/ path is named:\n" + output);
  }

  // --- the migration version check (qits-1669) ------------------------------------------------

  private static final String MIGRATIONS = "svc/src/main/resources/db/things/migration/";

  private static void touch(Path tree, String... files) throws IOException {
    for (String file : files) {
      Path path = tree.resolve(file);
      Files.createDirectories(path.getParent());
      Files.writeString(path, "select 1;\n", StandardCharsets.UTF_8);
    }
  }

  private static void git(Path dir, String... args) throws Exception {
    List<String> command = new java.util.ArrayList<>(
        List.of("git", "-c", "user.name=qits", "-c", "user.email=qits@example.org"));
    command.addAll(List.of(args));
    Process process =
        new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, process.waitFor(), String.join(" ", command) + "\n" + output);
  }

  /** Runs the prelude's migration check under {@code sh} in {@code tree}, with only {@code env}. */
  private static Map.Entry<Integer, String> runMigrationCheck(Path tree, Map<String, String> env)
      throws Exception {
    Path check = tree.resolveSibling(tree.getFileName() + "-migrations.sh");
    Files.writeString(check, CiReleaseComposer.migrationVersionCheck(), StandardCharsets.UTF_8);
    ProcessBuilder builder =
        new ProcessBuilder("sh", check.toString()).directory(tree.toFile()).redirectErrorStream(true);
    builder.environment().clear();
    builder.environment().put("PATH", System.getenv("PATH"));
    builder.environment().putAll(env);
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    process.waitFor();
    return Map.entry(process.exitValue(), output);
  }

  @Test
  public void theMigrationCheckRefusesTwoMigrationsWithOneVersionNamingTheFreeOne(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    Path tree = Files.createDirectories(work.resolve("tree"));
    touch(tree, MIGRATIONS + "V1__a.sql", MIGRATIONS + "V057__b.sql", MIGRATIONS + "V57__c.sql");
    // A build output's copy is no migration of the tree's.
    touch(tree, "svc/target/classes/src/main/resources/db/things/migration/V1__a.sql");

    Map.Entry<Integer, String> result = runMigrationCheck(tree, Map.of());

    String output = result.getValue();
    assertEquals(1, result.getKey(), output);
    assertTrue(
        output.contains(
            "qits-ci: svc/src/main/resources/db/things/migration has more than one migration with"
                + " version 57: " + MIGRATIONS + "V057__b.sql " + MIGRATIONS + "V57__c.sql\n"),
        output);
    assertTrue(output.contains("qits-ci: rename one of them to V58__"), output);
  }

  @Test
  public void theMigrationCheckReadsEachDirectoryAsALineageOfItsOwn(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    Path tree = Files.createDirectories(work.resolve("tree"));
    touch(
        tree,
        "domain/src/main/resources/db/projects/migration/V5__a.sql",
        "artifacts/src/main/resources/db/artifacts/postgresql/V5__a.sql");

    Map.Entry<Integer, String> result = runMigrationCheck(tree, Map.of());

    assertEquals(0, result.getKey(), result.getValue());
    assertEquals("qits-ci: migration versions checked (2 lineages)\n", result.getValue());
  }

  @Test
  public void theMigrationCheckSaysSoWhenThereAreNoMigrations(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    Path tree = Files.createDirectories(work.resolve("tree"));
    touch(tree, "src/main/resources/application.properties", "docs/V1__not-a-migration.sql");

    Map.Entry<Integer, String> result = runMigrationCheck(tree, Map.of());

    assertEquals(0, result.getKey(), result.getValue());
    assertEquals("qits-ci: no migrations here\n", result.getValue());
  }

  @Test
  public void theMigrationCheckRefusesOnAReleaseAMigrationBehindMains(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    // main holds V1..V4; the released tree is a separate checkout whose new file is fetched against.
    Path main = Files.createDirectories(work.resolve("main"));
    git(main, "init", "-q", "-b", "main");
    touch(main, MIGRATIONS + "V1__a.sql", MIGRATIONS + "V2__b.sql", MIGRATIONS + "V3__c.sql",
        MIGRATIONS + "V4__d.sql");
    git(main, "add", "-A");
    git(main, "commit", "-q", "-m", "main");
    Path tree = work.resolve("tree");
    git(work, "clone", "-q", main.toString(), tree.toString());
    Map<String, String> release =
        Map.of("QITS_VERSION", "2026.1029.1", "QITS_CI_REPOSITORY_URL", main.toString());

    touch(tree, MIGRATIONS + "V3__new.sql");
    Map.Entry<Integer, String> behind = runMigrationCheck(tree, release);

    assertEquals(1, behind.getKey(), behind.getValue());
    assertTrue(
        behind.getValue().contains(
            "qits-ci: " + MIGRATIONS + "V3__new.sql is version 3, but main already has V4 in"
                + " svc/src/main/resources/db/things/migration; production would refuse it as out"
                + " of order\n"),
        behind.getValue());
    assertTrue(behind.getValue().contains("qits-ci: rename it to V5__"), behind.getValue());

    Files.delete(tree.resolve(MIGRATIONS + "V3__new.sql"));
    touch(tree, MIGRATIONS + "V5__new.sql");
    Map.Entry<Integer, String> ahead = runMigrationCheck(tree, release);

    assertEquals(0, ahead.getKey(), ahead.getValue());
    assertEquals("qits-ci: migration versions checked (1 lineages)\n", ahead.getValue());
  }

  @Test
  public void theCliDownloadCarriesTheEdgeBearerOnBothArms() {
    // epic qits-441: a release-phase step on the EDGE plane authenticates with this run's ci-run
    // token, $QITS_TOKEN — the CLI download is anonymous otherwise and a 401 in 0s through the
    // public edge. The composer emits no per-deployment branch for this; the choice is made at
    // RUN TIME by the same `set --`/`"$@"` idiom StepContainerSettings.BOOTSTRAP already uses for the
    // ci-daemon binary's own download, so a token-less internal run is byte-identical to before.
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO, slots("archetype: java-service\n"), archetype("java-service", JAVA_SERVICE));

    String document = composed.releaseDocument();
    assertTrue(
        document.contains(
            "        set --\n"
                + "        if [ -n \"${QITS_TOKEN:-}\" ]; then\n"
                + "          set -- --header \"Authorization: Bearer $QITS_TOKEN\"\n"
                + "        fi\n"),
        document);
    assertTrue(
        document.contains(
            "curl -fsSL --connect-timeout 10 --speed-limit 10240 --speed-time 30 \"$@\" -o"
                + " /tmp/qits-bin/qits"
                + " \"https://registry.qits.$QITS_DOMAIN/artifacts/daemons/$QITS_ARTIFACTS_CLI_PACKAGE/$QITS_ARTIFACTS_CLI_VERSION\"; then\n"),
        document);
    assertTrue(
        document.contains(
            "wget -q -T 20 \"$@\" -O /tmp/qits-bin/qits"
                + " \"https://registry.qits.$QITS_DOMAIN/artifacts/daemons/$QITS_ARTIFACTS_CLI_PACKAGE/$QITS_ARTIFACTS_CLI_VERSION\"; then\n"),
        document);
    // The `set --` block sits ONCE, before both arms, rather than once per arm — a second copy
    // would be a second place for the two to drift.
    assertEquals(1, occurrences(document, "set --\n"));
  }

  @Test
  public void theDockerBuildSecretFilesCarryTheRunToken() {
    // The two files a buildctl `--secret id=…` mount reads for the maven mirror's credential are
    // written from the run's token and its subject: a step holds $QITS_TOKEN and no commissioned
    // pair, and the branch that preferred a pair was deleted with the internal plane (qits-515).
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO, slots("archetype: java-service\n"), archetype("java-service", JAVA_SERVICE));

    String document = composed.releaseDocument();
    assertFalse(document.contains("QITS_COMMISSIONED_CLIENT"), document);
    assertTrue(
        document.contains(
            "      (\n"
                + "        umask 077\n"
                + "        if [ -n \"${QITS_TOKEN:-}\" ]; then\n"
                + "          printf '%s' \"${QITS_TOKEN_SUBJECT:-qits-ci-run}\" >"
                + " /tmp/qits-client-id\n"
                + "          printf '%s' \"$QITS_TOKEN\" > /tmp/qits-client-secret\n"
                + "        else\n"
                + "          printf '' > /tmp/qits-client-id\n"
                + "          printf '' > /tmp/qits-client-secret\n"
                + "        fi\n"
                + "      )\n"),
        document);
  }

  @Test
  public void theDockerBuildSecretFilesReachARealShellCorrectlyInEveryArm() throws Exception {
    // Same shape as the CLI-download execution test below: the string assertion above proves
    // what bytes are emitted, this proves a shell reads them the way the comment claims, with a
    // token and its subject, with a token alone, and with neither.
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO, slots("archetype: java-service\n"), archetype("java-service", JAVA_SERVICE));
    String fragment = extractSecretFilesFragment(composed.releaseDocument());

    Path work = Files.createTempDirectory("docker-secret-fragment");
    try {
      Path scriptFile = work.resolve("run.sh");
      Files.writeString(scriptFile, fragment);

      // A commissioned pair in the environment is read by nothing: the token is what is written.
      run(scriptFile, work, Map.of(
          "QITS_COMMISSIONED_CLIENT_ID", "the-client-id",
          "QITS_COMMISSIONED_CLIENT_SECRET", "the-client-secret",
          "QITS_TOKEN", "the-run-token",
          "QITS_TOKEN_SUBJECT", "the-run-subject"));
      assertEquals("the-run-subject", Files.readString(work.resolve("qits-client-id")));
      assertEquals("the-run-token", Files.readString(work.resolve("qits-client-secret")));

      // The token and its subject.
      run(scriptFile, work, Map.of(
          "QITS_TOKEN", "the-run-token",
          "QITS_TOKEN_SUBJECT", "the-run-subject"));
      assertEquals("the-run-subject", Files.readString(work.resolve("qits-client-id")));
      assertEquals("the-run-token", Files.readString(work.resolve("qits-client-secret")));

      // A token and no subject — an older qits-ci: still a real id rather than an empty one.
      run(scriptFile, work, Map.of("QITS_TOKEN", "the-run-token"));
      assertEquals("qits-ci-run", Files.readString(work.resolve("qits-client-id")));
      assertEquals("the-run-token", Files.readString(work.resolve("qits-client-secret")));

      // No token: both files empty rather than the script failing under -eu on an unset
      // variable.
      run(scriptFile, work, Map.of());
      assertEquals("", Files.readString(work.resolve("qits-client-id")));
      assertEquals("", Files.readString(work.resolve("qits-client-secret")));
    } finally {
      try (var stream = Files.walk(work)) {
        stream
            .sorted(java.util.Comparator.reverseOrder())
            .forEach(
                path -> {
                  try {
                    Files.deleteIfExists(path);
                  } catch (IOException ignored) {
                    // best-effort cleanup
                  }
                });
      }
    }
  }

  private static void run(Path scriptFile, Path work, Map<String, String> env) throws Exception {
    Files.deleteIfExists(work.resolve("qits-client-id"));
    Files.deleteIfExists(work.resolve("qits-client-secret"));
    ProcessBuilder pb =
        new ProcessBuilder("/bin/sh", "-eu", scriptFile.toString())
            .directory(work.toFile())
            .redirectErrorStream(true);
    pb.environment().clear();
    pb.environment().put("PATH", System.getenv("PATH"));
    pb.environment().putAll(env);
    Process p = pb.start();
    String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    int exit = p.waitFor();
    assertEquals(0, exit, "script exited " + exit + ": " + out);
  }

  /**
   * Cuts the {@code (} … {@code )} docker-build-secret fragment out of a composed document's step
   * script and rewrites the two output files to land beside the script rather than at
   * {@code /tmp}, so the test can read them back without root or a shared {@code /tmp} state.
   */
  private static String extractSecretFilesFragment(String document) {
    int begin = document.indexOf("      (\n        umask 077\n");
    int end = document.indexOf("      )\n", begin) + "      )\n".length();
    assertTrue(begin >= 0 && end > begin, document);
    String indented = document.substring(begin, end);
    StringBuilder out = new StringBuilder();
    for (String line : indented.split("\n", -1)) {
      out.append(line.length() >= 6 ? line.substring(6) : line).append('\n');
    }
    return "set -eu\n"
        + out.toString()
            .replace("/tmp/qits-client-id", "qits-client-id")
            .replace("/tmp/qits-client-secret", "qits-client-secret");
  }

  @Test
  public void theCliDownloadReachesARealCurlWithTheBearerHeader() throws Exception {
    // The composed text is never executed by this suite anywhere else — the goldens and the
    // string assertions above prove what bytes are emitted, not that a shell reads them the way
    // this test means. This drives the actual CLI-download fragment under `sh -eu` with a stub
    // `curl` on PATH that records its own argv, once with $QITS_TOKEN set and once without, and
    // asserts the header reaches curl in exactly the case it must.
    // A non-build, non-docker step, deliberately: it composes with neither the BUILDKIT_HOST guard
    // nor the commissioned-secret subshell in front of the CLI download, so the extracted fragment
    // below is exactly the download and nothing this test would otherwise have to stage platform
    // config for.
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                release:
                  - image: alpine:3
                    script: echo hi
                artifacts:
                  - { type: docker, name: qits/thing, sbom: out/sbom.json }
                """),
            null);
    String document = composed.releaseDocument();

    Path work = Files.createTempDirectory("cli-download-fragment");
    try {
      String script = extractStepScript(document, work);
      Path bin = work.resolve("bin");
      Files.createDirectories(bin);
      Path stubCurl = bin.resolve("curl");
      Files.writeString(
          stubCurl,
          "#!/bin/sh\n"
              + "printf '%s\\n' \"$*\" >> \""
              + work.resolve("curl-argv.txt")
              + "\"\n"
              // Find the file named after -o and create it, so the caller's `chmod +x` on it
              // does not fail the script under -eu.
              + "prev=\n"
              + "for a in \"$@\"; do\n"
              + "  if [ \"$prev\" = \"-o\" ]; then\n"
              + "    touch \"$a\"\n"
              + "  fi\n"
              + "  prev=\"$a\"\n"
              + "done\n"
              + "exit 0\n");
      stubCurl.toFile().setExecutable(true);

      // The extracted fragment still opens with the release phase's own git fetch/checkout —
      // extractStepScript only rewrites the CLI-package guard and the cache directory (qits-2101),
      // deliberately, so the fragment stays the composer's real text otherwise. A stub `git` that
      // no-ops keeps that preamble truthful without this test standing up a real repository.
      Path stubGit = bin.resolve("git");
      Files.writeString(stubGit, "#!/bin/sh\nexit 0\n");
      stubGit.toFile().setExecutable(true);

      Path scriptFile = work.resolve("run.sh");
      Files.writeString(scriptFile, script);

      // Run WITH a token.
      ProcessBuilder withToken =
          new ProcessBuilder("/bin/sh", "-eu", scriptFile.toString())
              .directory(work.toFile())
              .redirectErrorStream(true);
      withToken.environment().clear();
      // The stub curl has to win over any real one, so it leads; the rest of the real PATH stays
      // so mkdir/chmod/command — ordinary external programs this fragment also runs — resolve.
      withToken.environment().put("PATH", bin + ":" + System.getenv("PATH"));
      withToken.environment().put("QITS_TOKEN", "the-run-token");
      withToken.environment().put("QITS_ARTIFACTS_CLI_PACKAGE", "");
      withToken.environment().put("QITS_VERSION", "2026.929.1");
      withToken.environment().put("QITS_DOMAIN", "example.invalid");
      withToken.environment().put("QITS_CI_REPOSITORY_URL", "http://githost.invalid/x");
      Process p1 = withToken.start();
      String out1 = new String(p1.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      p1.waitFor();

      String argvWithToken = Files.readString(work.resolve("curl-argv.txt"));
      assertTrue(
          argvWithToken.contains("--header Authorization: Bearer the-run-token"),
          "expected the bearer header in curl's argv, got: " + argvWithToken + " / stdout: " + out1);

      // Run again with NO token: the internal-plane case must be unchanged.
      Files.deleteIfExists(work.resolve("curl-argv.txt"));
      ProcessBuilder noToken =
          new ProcessBuilder("/bin/sh", "-eu", scriptFile.toString())
              .directory(work.toFile())
              .redirectErrorStream(true);
      noToken.environment().clear();
      noToken.environment().put("PATH", bin + ":" + System.getenv("PATH"));
      noToken.environment().put("QITS_ARTIFACTS_CLI_PACKAGE", "");
      noToken.environment().put("QITS_VERSION", "2026.929.1");
      noToken.environment().put("QITS_DOMAIN", "example.invalid");
      noToken.environment().put("QITS_CI_REPOSITORY_URL", "http://githost.invalid/x");
      Process p2 = noToken.start();
      String out2 = new String(p2.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      p2.waitFor();

      String argvNoToken = Files.readString(work.resolve("curl-argv.txt"));
      assertTrue(
          !argvNoToken.contains("Authorization"),
          "expected no bearer header with no token, got: " + argvNoToken + " / stdout: " + out2);
    } finally {
      try (var stream = Files.walk(work)) {
        stream
            .sorted(java.util.Comparator.reverseOrder())
            .forEach(
                path -> {
                  try {
                    Files.deleteIfExists(path);
                  } catch (IOException ignored) {
                    // best-effort cleanup
                  }
                });
      }
    }
  }

  /**
   * Cuts the {@code set -eu} … {@code fi} CLI-download fragment out of a composed document's
   * step script, dropping the qits-artifacts-cli-package guard so a test with the package unset
   * still exercises the fetch itself (this class's fixtures never inject
   * {@code QITS_ARTIFACTS_CLI_PACKAGE}, and the real guard would just skip the block).
   *
   * <p>Also moves {@link CiReleaseComposer#CLI_CACHE_DIR} under {@code work} (qits-2101), the same
   * rewrite {@link #hermeticStepScript} applies: this fragment really does execute the cache check
   * (the fetch is forced open below), and {@code /caches/ci-daemon} may be a real, writable volume
   * when a QA step running this suite does, which would cache the stub CLI this test downloads
   * under a fake version for every later step on that target.
   */
  private static String extractStepScript(String document, Path work) {
    int begin = document.indexOf("      set -eu\n");
    int end = document.indexOf("# --- the declared step");
    assertTrue(begin >= 0 && end > begin, document);
    String indented = document.substring(begin, end);
    StringBuilder out = new StringBuilder();
    for (String line : indented.split("\n", -1)) {
      // Strip the YAML block-scalar indent (6 spaces) so the fragment is a plain shell script.
      out.append(line.length() >= 6 ? line.substring(6) : line).append('\n');
    }
    // Force the fetch branch open regardless of whether the package var is set, and replace the
    // guard's hard failure on a missing version with a harmless local default so the fragment
    // runs to completion under a stub curl with no other platform config supplied.
    return out.toString()
        .replace(
            "if [ -n \"${QITS_ARTIFACTS_CLI_PACKAGE:-}\" ]; then",
            "QITS_ARTIFACTS_CLI_PACKAGE=qits\nQITS_ARTIFACTS_CLI_VERSION=1\n"
                + "if true; then")
        .replace(CiReleaseComposer.CLI_CACHE_DIR, work.resolve("no-cli-cache").toString());
  }

  // --- the properties the goldens are there to hold ------------------------------------------------

  @Test
  public void anIfChangedEntryReachesTheComposedDocumentAndOnlyThatOne() {
    // The join reads the run's trigger document, never release.yml, so the policy has to survive
    // composition; the default is not emitted, which is what keeps every golden byte-identical.
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                release:
                  - image: qits/build-images/maven-base:latest
                    script: ./mvnw -B -ntp package
                artifacts:
                  - { type: maven, name: "eu.wohlben.qits:qits-thing", sbom: target/sbom.json, publish: if-changed }
                  - { type: docker, name: qits/qits-thing, sbom: out/sbom.json }
                """),
            null);

    assertTrue(
        composed
            .releaseDocument()
            .contains(
                "  - { type: 'maven', name: 'eu.wohlben.qits:qits-thing', publish: 'if-changed' }\n"),
        composed.releaseDocument());
    assertTrue(
        composed.releaseDocument().contains("  - { type: 'docker', name: 'qits/qits-thing' }\n"),
        composed.releaseDocument());
    assertFalse(composed.releaseDocument().contains("announce"), composed.releaseDocument());
    CiEventTrigger release =
        new CiEventTriggerParser()
            .parse(CiReleaseSlotParser.CONFIG_PATH, composed.releaseDocument());
    assertEquals(CiArtifact.Publish.IF_CHANGED, release.artifacts().get(0).publish());
    assertEquals(CiArtifact.Publish.ALWAYS, release.artifacts().get(1).publish());
  }

  @Test
  public void everyComposedDocumentParsesAsAnOrdinaryTriggerFile() {
    // THE PROPERTY THE WHOLE DESIGN RESTS ON. A composed document is not a new file kind: it is the
    // existing trigger schema, so restart-reparse (which reads config_path + trigger_config off the
    // row) works on it with no code that knows it was composed.
    CiEventTriggerParser triggers = new CiEventTriggerParser();
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                archetype: java-service
                artifacts:
                  - { type: docker, name: qits/qits-ci, sbom: out/sbom.json }
                """),
            archetype("java-service", JAVA_SERVICE));

    CiEventTrigger qa =
        triggers.parse(CiReleaseSlotParser.CONFIG_PATH, composed.releaseRequestDocument());
    assertEquals(CiReleaseComposer.RELEASE_REQUEST_EVENT, qa.eventName());
    assertEquals(CiReleaseSlotParser.CONFIG_PATH, qa.configPath());
    assertEquals("backingBranch", qa.checkout().branchPath());
    assertEquals("mergedSha", qa.checkout().shaPath());
    assertEquals(false, qa.checkout().optional(), "a request naming no fold has nothing to gate");
    assertTrue(qa.artifacts().isEmpty(), "a fold publishes nothing");

    CiEventTrigger release =
        triggers.parse(CiReleaseSlotParser.CONFIG_PATH, composed.releaseDocument());
    assertEquals(CiReleaseComposer.RELEASE_EVENT, release.eventName());
    assertEquals("version", release.checkout().branchPath());
    assertEquals("commitSha", release.checkout().shaPath());
    assertEquals(
        false,
        release.checkout().optional(),
        "no optional: on a composed release either — the arm it opened dispatched a RELEASE run at"
            + " main's head with its checkout stripped, and the compatibility it advertised (an"
            + " SCMRelease with no commitSha) composes no document at all now, so the flag guarded"
            + " nothing but the defect");
    assertEquals(1, release.artifacts().size());
    assertEquals(CiArtifact.Type.DOCKER, release.artifacts().get(0).type());
    assertEquals("qits/qits-ci", release.artifacts().get(0).name());

    // And the round trip is byte-exact through the block scalar, which is the half a schema check
    // cannot see: a script that came back one space short would still parse and would run wrong.
    assertEquals(1, release.pipeline().steps().size());
    assertTrue(release.pipeline().steps().get(0).script().startsWith("set -eu\n"));
    assertTrue(
        release.pipeline().steps().get(0).script().contains("--output \"type=image,name="),
        "the declared script survives the heredoc and the block scalar verbatim");
  }

  @Test
  public void aStepsNameIsEmittedFirstAndRoundTrips() {
    // qits-757: `name:` is what a run's step tile shows. The composer carries it through as the
    // step's first key, and the composed document parses back to the same name. The synthesised
    // changelog-only release step is named too.
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots("archetype: spa-frontend\n"),
            archetype(
                "spa-frontend",
                """
                release-request:
                  - name: "build and test"
                    image: qits/build-images/node-base:latest
                    timeout-seconds: 1800
                    script: |
                      npm ci
                  - name: it's userflows
                    script: |
                      npm run e2e
                  - script: |
                      true
                """));

    String qa = composed.releaseRequestDocument();
    assertTrue(qa.contains("\n  - name: 'build and test'\n    timeout-seconds: 1800\n"), qa);
    assertTrue(qa.contains("\n  - name: 'it''s userflows'\n    script: |\n"), qa);
    List<CiPipeline.CiStepDecl> steps =
        new CiEventTriggerParser()
            .parse(CiReleaseSlotParser.CONFIG_PATH, qa)
            .pipeline()
            .steps();
    assertEquals("build and test", steps.get(0).name());
    assertEquals("it's userflows", steps.get(1).name());
    assertEquals(null, steps.get(2).name(), "an unnamed step stays unnamed");

    List<CiPipeline.CiStepDecl> release =
        new CiEventTriggerParser()
            .parse(CiReleaseSlotParser.CONFIG_PATH, composed.releaseDocument())
            .pipeline()
            .steps();
    assertEquals(
        List.of(CiReleaseComposer.CHANGELOG_ONLY_NAME),
        release.stream().map(CiPipeline.CiStepDecl::name).toList());
  }

  @Test
  public void everyPackagedArchetypeStepIsNamedDistinctly() throws IOException {
    // qits-757: the packaged recipes name every step, each name distinct within its slot, so the
    // tiles of a run on any packaged recipe can be told apart.
    for (String name :
        List.of(
            "app", "cli", "daemon", "go-library", "go-service", "java-service", "maven-library",
            "npm-library", "oci", "spa-frontend")) {
      CiReleaseSlots recipe = packaged(name);
      for (CiPipeline pipeline :
          java.util.stream.Stream.of(recipe.releaseRequest(), recipe.release())
              .filter(java.util.Objects::nonNull)
              .toList()) {
        List<String> names = pipeline.steps().stream().map(CiPipeline.CiStepDecl::name).toList();
        assertFalse(names.contains(null), name + ": every step is named: " + names);
        assertEquals(names.size(), new java.util.HashSet<>(names).size(), name + ": " + names);
      }
    }
  }

  @Test
  public void aScriptCarryingTheHeredocDelimiterIsRefused() {
    // The one way out of a quoted heredoc, refused at composition and named after the file a person
    // edits — never a wrapper that ends halfway through and runs the rest as shell.
    CiConfigException refused =
        assertThrows(
            CiConfigException.class,
            () ->
                CiReleaseComposer.compose(
                    REPO,
                    slots(
                        "release-request:\n"
                            + "  - image: alpine:3\n"
                            + "    script: |\n"
                            + "      echo one\n"
                            + "      "
                            + CiReleaseComposer.HEREDOC_DELIMITER
                            + "\n"
                            + "      rm -rf /\n"),
                    null));

    assertTrue(refused.getMessage().startsWith(CiReleaseSlotParser.CONFIG_PATH), refused.getMessage());
    assertTrue(refused.getMessage().contains(CiReleaseComposer.HEREDOC_DELIMITER));
  }

  @Test
  public void theRefusalNamesTheArchetypeWhenTheScriptIsTheArchetypes() {
    CiConfigException refused =
        assertThrows(
            CiConfigException.class,
            () ->
                CiReleaseComposer.compose(
                    REPO,
                    slots("archetype: broken\n"),
                    archetype(
                        "broken",
                        "release-request:\n  - image: alpine:3\n    script: echo "
                            + CiReleaseComposer.HEREDOC_DELIMITER
                            + "\n")));

    // A repository must never be told to fix a file it does not own.
    assertTrue(
        refused.getMessage().startsWith(".config/qits/release-archetypes/broken.yml"),
        refused.getMessage());
  }

  @Test
  public void artifactsWithNoReleasePipelineAreRefused() {
    // A declaration is a claim, and a claim with no pipeline behind it announces a SoftwareRelease
    // for bytes nothing published.
    CiConfigException refused =
        assertThrows(
            CiConfigException.class,
            () ->
                CiReleaseComposer.compose(
                    REPO,
                    slots(
                        "release-request:\n  - {image: alpine:3, script: echo qa}\n"
                            + "artifacts:\n  - { type: docker, name: qits/qits-ci, sbom:"
                            + " out/sbom.json }\n"),
                    null));

    assertTrue(refused.getMessage().contains("no pipeline behind it"), refused.getMessage());
  }

  @Test
  public void anIdAddressedCandidateSelectsOnItsStorageId() {
    // The compatibility arm every address in this engine carries. Pre-cutover the id IS the name;
    // post-cutover a candidate with no name is one nothing can address anyway.
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("qits-legacy-repo"),
            slots("release-request:\n  - {image: alpine:3, script: echo qa}\n"),
            null);

    assertTrue(
        composed.releaseRequestDocument().contains("- repoName: { exact: 'qits-legacy-repo' }"),
        composed.releaseRequestDocument());
  }

  @Test
  public void everyReleaseStepSubmitsTheSbomsItHoldsAndOnlyTheLastChecksThem() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                release:
                  - image: qits/build-images/ci-base:latest
                    build: true
                    script: buildctl build --opt target=binary
                  - image: qits/build-images/node-base:latest
                    script: npm run docs
                artifacts:
                  - { type: docker, name: qits/qits-ci, sbom: out/sbom.json }
                """),
            null);

    // The composer cannot see which step writes the document, so every step submits it when it is
    // there — and each submit sits AFTER that step's own script, before its exit code, which is what
    // makes "SBOM before green" structural. The presence check is the last step's alone.
    String document = composed.releaseDocument();
    int build = document.indexOf("buildctl build --opt target=binary");
    int firstSubmit = document.indexOf("qits artifacts publish sbom submit");
    int docs = document.indexOf("npm run docs");
    int secondSubmit = document.indexOf("qits artifacts publish sbom submit", docs);
    int check = document.indexOf("qits artifacts publish exists sbom 'docker/qits/qits-ci'");
    assertTrue(
        build > 0
            && firstSubmit > build
            && docs > firstSubmit
            && secondSubmit > docs
            && check > secondSubmit,
        document);
    assertEquals(2, occurrences(document, "if [ -f 'out/sbom.json' ]; then"), document);
    assertEquals(1, occurrences(document, "publish exists sbom"), document);
  }

  /**
   * qits-754: the QA document of every packaged archetype that has a {@code release-request:} slot
   * outside a container build, composed from the recipe exactly as it ships. The fixtures above
   * prove the composer; these prove the recipes — so a change to what a QA step runs (the JaCoCo
   * agent, the vitest reporters and the coverage provider) is a diff of the composed text a person
   * reads line by line, the same as a change to the prelude. Each declaration is the one the
   * recipe's own header names.
   */
  @TestFactory
  public List<DynamicTest> thePackagedArchetypesComposeTheirQaDocuments() {
    Map<String, String> declarations =
        Map.of(
            "java-service",
            """
            archetype: java-service
            artifacts:
              - { type: docker, name: qits/qits-ci, sbom: .sbom/sbom.json }
            userflows: qits-ci
            """,
            "maven-library",
            """
            archetype: maven-library
            artifacts:
              - { type: maven, name: "eu.wohlben.qits:qits-eventstream", sbom: target/sbom.json }
            """,
            "cli",
            "archetype: cli\n",
            "spa-frontend",
            "archetype: spa-frontend\n",
            "app",
            """
            archetype: app
            artifacts:
              - { type: docker, name: qits/qits-landing, sbom: .sbom/sbom.json }
            """,
            "npm-library",
            """
            archetype: npm-library
            artifacts:
              - { type: npm, name: "@qits/ui-components", path: dist/qits-spa-ui-components, sbom: sbom.json }
            """,
            "go-service",
            """
            archetype: go-service
            artifacts:
              - { type: docker, name: qits/qits-githost, sbom: .sbom/sbom.json }
            """,
            "go-library",
            """
            archetype: go-library
            artifacts:
              - { type: go, name: qits-integrations-golib, sbom: .sbom/sbom.json }
            """);
    return declarations.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .map(
            entry ->
                DynamicTest.dynamicTest(
                    entry.getKey(),
                    () ->
                        golden(
                            "packaged-" + entry.getKey() + "-release-request.yml",
                            CiReleaseComposer.compose(
                                    CiRepoRef.of(
                                        "77777777-8888-9999-aaaa-bbbbbbbbbbbb",
                                        "qits",
                                        "qits-" + entry.getKey() + "-example"),
                                    slots(entry.getValue()),
                                    packaged(entry.getKey()))
                                .releaseRequestDocument())))
        .toList();
  }

  // --- the publishing postlude (qits-620) ---------------------------------------------------------

  /** A packaged archetype recipe, exactly as qits-ci ships it. */
  private CiReleaseSlots packaged(String name) throws IOException {
    String resource = CiReleaseArchetypes.PACKAGED_DIR + name + CiEventTriggerParser.CONFIG_SUFFIX;
    try (InputStream in = getClass().getClassLoader().getResourceAsStream(resource)) {
      assertNotNull(in, resource);
      // Under the path production records a packaged recipe at: its source file in this module.
      return parser.parseArchetype(
          CiReleaseArchetypes.sourcePath(name), new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  /**
   * qits-registries-javalib's shape, declared OUT of dependency order on purpose: the entry that
   * links both siblings comes first. The postlude decides each linked sibling before anything
   * linking it, keeps declared order otherwise, and resolves each artifactId to its full GAV. All
   * three are if-changed, so they are one link group: asked with --dry-run first, and published
   * together or not at all.
   */
  @Test
  public void aLinkedReactorOnMavenLibraryPublishesInLinkOrder() throws Exception {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("33333333-4444-5555-6666-777777777777", "qits", "qits-registries-javalib"),
            slots(
                """
                archetype: maven-library
                artifacts:
                  - { type: maven, name: "eu.wohlben.qits:qits-registries-npm", path: npm, sbom: npm/target/sbom.json, link: [qits-blobstore, qits-registries-common], publish: if-changed }
                  - { type: maven, name: "eu.wohlben.qits:qits-blobstore", path: blobstore, sbom: blobstore/target/sbom.json, publish: if-changed }
                  - { type: maven, name: "eu.wohlben.qits:qits-registries-common", path: common, sbom: common/target/sbom.json, link: [qits-blobstore], publish: if-changed }
                """),
            packaged("maven-library"));

    golden("maven-library-link-reactor-release.yml", composed.releaseDocument());

    String document = composed.releaseDocument();
    int blobstore = document.indexOf("publish maven --name 'eu.wohlben.qits:qits-blobstore'");
    int common = document.indexOf("publish maven --name 'eu.wohlben.qits:qits-registries-common'");
    int npm = document.indexOf("publish maven --name 'eu.wohlben.qits:qits-registries-npm'");
    assertTrue(blobstore > 0 && common > blobstore && npm > common, document);
    assertTrue(
        document.contains(
            "--link 'eu.wohlben.qits:qits-blobstore' --link 'eu.wohlben.qits:qits-registries-common'"
                + " --if-changed --dry-run --version \"$QITS_VERSION\")"),
        document);
    // Every dry run comes before the first real publish, and a changed group publishes
    // unconditionally, so a linked sibling sits at the release version.
    int lastDryRun = document.lastIndexOf("--dry-run");
    int firstGate = document.indexOf("= changed ]; then");
    assertTrue(lastDryRun > 0 && firstGate > lastDryRun, document);
    assertTrue(
        document.contains(
            "  qits_published_0=$(qits artifacts publish maven --name 'eu.wohlben.qits:qits-registries-npm'"
                + " --path 'npm' --sbom 'npm/target/sbom.json'"
                + " --link 'eu.wohlben.qits:qits-blobstore' --link 'eu.wohlben.qits:qits-registries-common'"
                + " --version \"$QITS_VERSION\")"),
        document);
    assertTrue(document.contains("  qits_published_0=$qits_dry_run_0\n"), document);
    // The archetype only builds now: no deploy, no bearer of its own, no pom probe.
    assertFalse(document.contains("deploy -DskipTests"), document);
    assertFalse(document.contains("altDeploymentRepository"), document);
    assertFalse(document.contains("qits-recipe-deploy-settings"), document);
  }

  @Test
  public void anIfChangedEntryNobodyLinksIsDecidedAlone() throws Exception {
    CiReleaseSlots slots =
        slots(
            """
            artifacts:
              - { type: maven, name: "g:a", sbom: a/sbom.json, publish: if-changed }
              - { type: maven, name: "g:b", sbom: b/sbom.json, link: [c], publish: always }
              - { type: maven, name: "g:c", sbom: c/sbom.json, publish: always }
              - { type: maven, name: "g:d", sbom: d/sbom.json, link: [e], publish: if-changed }
              - { type: maven, name: "g:e", sbom: e/sbom.json, publish: if-changed }
            """);
    int[] groups = CiReleaseComposer.ifChangedLinkGroups(slots.artifacts());
    assertEquals(-1, groups[0], "a lone if-changed entry is no group");
    assertEquals(-1, groups[1], "an always group needs no dry run");
    assertEquals(-1, groups[2]);
    assertTrue(groups[3] >= 0 && groups[3] == groups[4], java.util.Arrays.toString(groups));
  }

  @Test
  public void theTopologicalOrderIsStableToDeclaredOrder() {
    CiReleaseSlots slots =
        slots(
            """
            artifacts:
              - { type: maven, name: "g:d", link: [b], sbom: d/sbom.json }
              - { type: npm, name: "@qits/n", sbom: n/sbom.json }
              - { type: maven, name: "g:c", sbom: c/sbom.json }
              - { type: maven, name: "g:b", link: [c], sbom: b/sbom.json }
              - { type: docker, name: qits/x, sbom: out/sbom.json }
              - { type: maven, name: "g:a", sbom: a/sbom.json }
            """);
    // c is the first entry free to go; b waits on it; d waits on b; npm, c and a keep their places.
    assertEquals(List.of(1, 2, 3, 0, 5), CiReleaseComposer.publishOrder(slots.artifacts()));
  }

  @Test
  public void anNpmLibraryPublishesTheBuiltPackageDirectory() throws Exception {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("44444444-5555-6666-7777-888888888888", "qits", "qits-ui-components-jslib"),
            slots(
                """
                archetype: npm-library
                artifacts:
                  - { type: npm, name: "@qits/ui-components", path: dist/qits-spa-ui-components, sbom: sbom.json }
                  - { type: docs, name: "@qits/ui-components" }
                """),
            packaged("npm-library"));

    golden("npm-library-release.yml", composed.releaseDocument());

    String document = composed.releaseDocument();
    assertTrue(
        document.contains(
            "qits artifacts publish npm --name '@qits/ui-components' --path"
                + " 'dist/qits-spa-ui-components' --sbom 'sbom.json' --if-changed --version"
                + " \"$QITS_VERSION\")\n"),
        document);
    assertFalse(document.contains("npm plan"), document);
    assertFalse(document.contains("npm publish \""), document);
    assertFalse(document.contains("--tag main"), document);
    // The workbench docs entry has no path: it stays the recipe's own storybook publish.
    assertFalse(document.contains("--openapi"), document);
  }

  /** qits-projects after qits-645: no release: override, contracts and @apidocs from the platform. */
  @Test
  public void aJavaServiceWithContractsAndApidocsPublishesThemAfterTheBuild() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("55555555-6666-7777-8888-999999999999", "qits", "qits-projects-service"),
            slots(
                """
                archetype: java-service
                artifacts:
                  - { type: docker, name: qits/qits-projects, sbom: .sbom/sbom.json }
                  - { type: docs, name: "@apidocs/qits-projects", path: docs/openapi.yml }
                contracts:
                  application: qits-projects
                  golden-masters: { from: golden-masters/, packages: [maven, npm] }
                userflows: qits-projects
                """),
            archetype("java-service", JAVA_SERVICE));

    golden("java-service-contracts-release.yml", composed.releaseDocument());

    String document = composed.releaseDocument();
    assertTrue(
        document.contains(
            "  - { type: 'maven', name: 'eu.wohlben.qits:qits-projects-golden-masters', publish:"
                + " 'if-changed', section: 'contracts' }\n"
                + "  - { type: 'npm', name: '@qits/projects-golden-masters', publish: 'if-changed',"
                + " section: 'contracts' }\n"),
        document);
    int maven = document.indexOf("publish contract --kind 'golden-masters' --ecosystem 'maven'");
    int npm = document.indexOf("publish contract --kind 'golden-masters' --ecosystem 'npm'");
    int docs = document.indexOf("publish contract-docs --application 'qits-projects'");
    int apidocs = document.indexOf("publish docs submit --site '@apidocs/qits-projects' --openapi");
    int sbom = document.indexOf("publish sbom submit --type 'docker'");
    int built = document.indexOf("bash -eu /tmp/qits-slot.sh");
    assertTrue(
        built > 0 && maven > built && npm > maven && docs > npm && apidocs > docs && sbom > apidocs,
        document);
    assertTrue(
        document.contains(
            "--package 'maven=eu.wohlben.qits:qits-projects-golden-masters' --package"
                + " 'npm=@qits/projects-golden-masters'"),
        document);

    // The expansion is an ordinary trigger document the join reads back: one if-changed row per
    // contract package, and the @apidocs entry an ordinary always row.
    CiEventTrigger release =
        new CiEventTriggerParser().parse(CiReleaseSlotParser.CONFIG_PATH, document);
    assertEquals(4, release.artifacts().size());
    assertEquals(CiArtifact.Publish.ALWAYS, release.artifacts().get(1).publish());
    assertEquals(CiArtifact.Publish.IF_CHANGED, release.artifacts().get(2).publish());
    assertEquals(CiArtifact.Publish.IF_CHANGED, release.artifacts().get(3).publish());
    // qits-666: the contract packages are marked, so the join can say which section declared them.
    assertEquals(CiArtifact.Section.ARTIFACTS, release.artifacts().get(0).section());
    assertEquals(CiArtifact.Section.ARTIFACTS, release.artifacts().get(1).section());
    assertEquals(CiArtifact.Section.CONTRACTS, release.artifacts().get(2).section());
    assertEquals(CiArtifact.Section.CONTRACTS, release.artifacts().get(3).section());
  }

  /**
   * qits-1945: {@code entities:} rides the {@code contract-docs} call {@code golden-masters:}
   * already composes — {@code --entities <path>} appended after the {@code --package} entries and
   * before {@code --version}. Absent (the test above) leaves the call byte-identical to before this
   * key existed.
   */
  @Test
  public void aJavaServiceWithContractsEntitiesAppendsEntitiesToContractDocs() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("55555555-6666-7777-8888-999999999999", "qits", "qits-projects-service"),
            slots(
                """
                archetype: java-service
                artifacts:
                  - { type: docker, name: qits/qits-projects, sbom: .sbom/sbom.json }
                contracts:
                  application: qits-projects
                  golden-masters: { from: golden-masters/, packages: [maven, npm] }
                  entities: docs/entities.json
                """),
            archetype("java-service", JAVA_SERVICE));

    golden("java-service-contracts-entities-release.yml", composed.releaseDocument());

    String document = composed.releaseDocument();
    assertTrue(
        document.contains(
            "qits artifacts publish contract-docs --application 'qits-projects' --from"
                + " 'golden-masters/' --package 'maven=eu.wohlben.qits:qits-projects-golden-masters'"
                + " --package 'npm=@qits/projects-golden-masters' --entities 'docs/entities.json'"
                + " --version \"$QITS_VERSION\""),
        document);
  }

  /**
   * qits-2014: {@code database:} rides the same {@code contract-docs} call — {@code --database
   * <dir>} appended right after {@code --entities} and before {@code --version}.
   */
  @Test
  public void aJavaServiceWithContractsDatabaseAppendsDatabaseToContractDocs() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("55555555-6666-7777-8888-999999999999", "qits", "qits-projects-service"),
            slots(
                """
                archetype: java-service
                artifacts:
                  - { type: docker, name: qits/qits-projects, sbom: .sbom/sbom.json }
                contracts:
                  application: qits-projects
                  golden-masters: { from: golden-masters/, packages: [maven, npm] }
                  entities: docs/entities.json
                  database: docs/database/
                """),
            archetype("java-service", JAVA_SERVICE));

    golden("java-service-contracts-entities-database-release.yml", composed.releaseDocument());

    String document = composed.releaseDocument();
    assertTrue(
        document.contains(
            "qits artifacts publish contract-docs --application 'qits-projects' --from"
                + " 'golden-masters/' --package 'maven=eu.wohlben.qits:qits-projects-golden-masters'"
                + " --package 'npm=@qits/projects-golden-masters' --entities 'docs/entities.json'"
                + " --database 'docs/database/' --version \"$QITS_VERSION\""),
        document);
  }

  /**
   * qits-653: the packaged {@code app} recipe, exactly as it ships, with the declaration its header
   * now names. Its one release step generates {@code .sbom/sbom.json} after the image push, and that
   * same step — the only one, so also the last — submits it and checks it arrived.
   */
  @Test
  public void theAppArchetypeGeneratesItsImageSbomAndThePostludeSubmitsIt() throws Exception {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("66666666-7777-8888-9999-000000000000", "qits", "qits-landing-app"),
            slots(
                """
                archetype: app
                artifacts:
                  - { type: docker, name: qits/qits-landing, sbom: .sbom/sbom.json }
                """),
            packaged("app"));

    String document = composed.releaseDocument();
    golden("app-release.yml", document);
    int push = document.indexOf("--output \"type=image,name=$ref,push=true\"");
    // No `-t pnpm` between the pin and the flags: an -app's lockfile is package-lock.json.
    int generate =
        document.indexOf("cdxgen --spec-version 1.6 -o .sbom/sbom.json .");
    int submit = document.indexOf("if [ -f '.sbom/sbom.json' ]; then");
    int check = document.indexOf("qits artifacts publish exists sbom 'docker/qits/qits-landing'");
    assertTrue(push > 0 && generate > push && submit > generate && check > submit, document);
  }

  /**
   * qits-2765: an app declaring {@code @sourcemaps/<application>} gets the recipe's sourcemaps-stage
   * export (inside the declared script, after the image push and the SBOM) and one postlude publish
   * of {@code .qits-sourcemaps} at the release version — every version, never {@code --if-changed}
   * — guarded so a missing export fails the release by name. The QA slot publishes nothing.
   */
  @Test
  public void anAppDeclaringSourcemapsExportsTheStageAndPublishesTheSiteEveryRelease()
      throws Exception {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("66666666-7777-8888-9999-000000000000", "qits", "qits-landing-app"),
            slots(
                """
                archetype: app
                artifacts:
                  - { type: docker, name: qits/qits-landing, sbom: .sbom/sbom.json }
                  - { type: docs, name: "@sourcemaps/qits-landing" }
                """),
            packaged("app"));

    String document = composed.releaseDocument();
    golden("app-sourcemaps-release.yml", document);
    String publish =
        "qits artifacts publish docs submit --site '@sourcemaps/qits-landing' --dir"
            + " '.qits-sourcemaps' --version \"$QITS_VERSION\" --meta"
            + " git.commit.hash=\"$QITS_CI_SHA\" --meta git.repository.name=\"$QITS_CI_REPO_NAME\"\n";
    int at = document.indexOf(publish);
    assertTrue(at >= 0, document);
    assertEquals(at, document.lastIndexOf(publish), "published once");
    int push = document.indexOf("--output \"type=image,name=$ref,push=true\"");
    int sbom = document.indexOf("cdxgen --spec-version 1.6 -o .sbom/sbom.json .");
    int export = document.indexOf("--output type=local,dest=.qits-sourcemaps");
    int built = document.indexOf("bash -eu /tmp/qits-slot.sh");
    int guard = document.indexOf("[ -d '.qits-sourcemaps' ] || {");
    int changelog = document.indexOf("qits artifacts publish changelog");
    assertTrue(
        push > 0
            && sbom > push
            && export > sbom
            && built > export
            && guard > built
            && at > guard
            && changelog > at,
        document);
    assertTrue(document.contains("--opt target=sourcemaps"), document);
    assertFalse(document.substring(at, document.indexOf('\n', at)).contains("--if-changed"));
    assertNotNull(composed.releaseRequestDocument());
    assertFalse(composed.releaseRequestDocument().contains("docs submit"), "never in the QA slot");

    // The join reads the entry back as an ordinary always docs row.
    CiEventTrigger release =
        new CiEventTriggerParser().parse(CiReleaseSlotParser.CONFIG_PATH, document);
    assertEquals(2, release.artifacts().size());
    assertEquals("@sourcemaps/qits-landing", release.artifacts().get(1).name());
    assertEquals(CiArtifact.Publish.ALWAYS, release.artifacts().get(1).publish());
  }

  /** qits-2765: without the declaration the postlude publishes no source-map site. */
  @Test
  public void anAppWithoutSourcemapsPublishesNoSourcemapsSite() throws Exception {
    String document =
        CiReleaseComposer.compose(
                CiRepoRef.of("66666666-7777-8888-9999-000000000000", "qits", "qits-landing-app"),
                slots(
                    """
                    archetype: app
                    artifacts:
                      - { type: docker, name: qits/qits-landing, sbom: .sbom/sbom.json }
                    """),
                packaged("app"))
            .releaseDocument();
    assertFalse(document.contains("--site '@sourcemaps/"), document);
    assertFalse(document.contains("[ -d '.qits-sourcemaps' ]"), document);
  }

  /**
   * qits-bootstrap-cli (qits-1149): the packaged cli archetype declares no release slot, so its
   * consumer pacts are published from the release half qits-ci synthesises — the repository declares
   * {@code contracts:} and no {@code release:} slot of its own.
   */
  @Test
  public void aCliWithPactsPublishesThemFromTheSynthesisedReleaseStep() throws IOException {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("55555555-6666-7777-8888-999999999999", "qits", "qits-bootstrap-cli"),
            slots(
                """
                archetype: cli
                contracts:
                  application: qits-bootstrap-cli
                  pacts:
                    qits-projects-service: { packages: [maven] }
                """),
            packaged("cli"));

    golden("packaged-cli-pacts-release.yml", composed.releaseDocument());
    assertEquals(1, occurrences(composed.releaseDocument(), "# --- platform postlude"));
    assertTrue(
        !composed.releaseDocument().contains("image:"),
        composed.releaseDocument());
    assertTrue(
        composed
            .releaseDocument()
            .contains(
                "qits artifacts publish contract --kind 'pacts' --ecosystem 'maven' --name"
                    + " 'eu.wohlben.qits:qits-bootstrap-cli-pacts-qits-projects-service'"),
        composed.releaseDocument());
  }

  /**
   * qits-landing-app: an app, a docker image and two consumer pacts, keyed by the providers'
   * repository names and packed from the one flat {@code pacts/}.
   */
  @Test
  public void anAppWithPactsPublishesThemAndNoContractDocs() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("66666666-7777-8888-9999-000000000000", "qits", "qits-landing-app"),
            slots(
                """
                archetype: app
                artifacts:
                  - { type: docker, name: qits/qits-landing, sbom: .sbom/sbom.json }
                contracts:
                  application: qits-landing
                  pacts:
                    qits-projects-service: { packages: [maven] }
                    qits-githost-service: { packages: [maven] }
                """),
            archetype(
                "app",
                """
                release-request:
                  - image: qits/build-images/ci-base:latest
                    build: true
                    script: buildctl build --frontend dockerfile.v0 --local context=.
                release:
                  - image: qits/build-images/ci-base:latest
                    build: true
                    timeout-seconds: 1800
                    script: |
                      npm ci && npm run test:pacts
                      buildctl build --frontend dockerfile.v0 --local context=. \\
                        --output "type=image,name=registry.qits.$QITS_DOMAIN/qits/qits-landing:$QITS_VERSION,push=true"
                """));

    golden("app-pacts-release.yml", composed.releaseDocument());

    String document = composed.releaseDocument();
    assertTrue(
        document.contains(
            "qits artifacts publish contract --kind 'pacts' --ecosystem 'maven' --name"
                + " 'eu.wohlben.qits:qits-landing-app-pacts-qits-projects-service' --application"
                + " 'qits-landing' --provider 'qits-projects-service' --from 'pacts/' --version"
                + " \"$QITS_VERSION\"\n"),
        document);
    assertTrue(
        document.contains(
            "qits artifacts publish contract --kind 'pacts' --ecosystem 'maven' --name"
                + " 'eu.wohlben.qits:qits-landing-app-pacts-qits-githost-service' --application"
                + " 'qits-landing' --provider 'qits-githost-service' --from 'pacts/' --version"
                + " \"$QITS_VERSION\"\n"),
        document);
    assertFalse(document.contains("contract-docs"), "no golden masters, no contract docs");
    assertTrue(document.contains("sbom submit"), document);
  }

  /**
   * qits-1948: {@code contracts.routes:} publishes the recorded route freezes as the {@code
   * @routes/<application>} docs site — {@code --dir}, {@code --if-changed}, the provenance meta —
   * in the release step's publish block, after the contract packages and {@code contract-docs} and
   * before the changelog. It is no {@code artifacts:} entry, so the join owes no row for it, and the
   * QA slot never publishes anything, this site included.
   */
  @Test
  public void anAppDeclaringRoutesPublishesTheRoutesSiteInTheReleaseStepOnly() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("66666666-7777-8888-9999-000000000000", "qits", "qits-landing-app"),
            slots(
                """
                archetype: app
                artifacts:
                  - { type: docker, name: qits/qits-landing, sbom: .sbom/sbom.json }
                contracts:
                  application: qits-landing
                  golden-masters: { from: golden-masters/, packages: [npm] }
                  routes: { from: src/testing/browser/freezes }
                  pacts:
                    qits-projects-service: { packages: [maven] }
                """),
            archetype(
                "app",
                """
                release-request:
                  - image: qits/build-images/ci-base:latest
                    build: true
                    script: buildctl build --frontend dockerfile.v0 --local context=.
                release:
                  - image: qits/build-images/ci-base:latest
                    build: true
                    timeout-seconds: 1800
                    script: |
                      npm ci && npm run test:pacts
                      buildctl build --frontend dockerfile.v0 --local context=. \\
                        --output "type=image,name=registry.qits.$QITS_DOMAIN/qits/qits-landing:$QITS_VERSION,push=true"
                """));

    golden("app-routes-release.yml", composed.releaseDocument());

    String routes =
        "qits artifacts publish docs submit --site '@routes/qits-landing' --dir"
            + " 'src/testing/browser/freezes' --if-changed --version \"$QITS_VERSION\" --meta"
            + " git.commit.hash=\"$QITS_CI_SHA\" --meta git.repository.name=\"$QITS_CI_REPO_NAME\"\n";
    String document = composed.releaseDocument();
    int at = document.indexOf(routes);
    assertTrue(at >= 0, document);
    assertEquals(at, document.lastIndexOf(routes), "published once");
    int contractDocs = document.indexOf("qits artifacts publish contract-docs");
    int changelog = document.indexOf("qits artifacts publish changelog");
    assertTrue(contractDocs >= 0 && contractDocs < at, "after contract-docs");
    assertTrue(changelog > at, "before the changelog");
    // qits-3013: immediately before the publish, a repository keeping its freezes in the blob store
    // (`.baselines/` at its root) pulls exactly routes.from back into files; without the directory
    // the guard is false and the publish is what it always was.
    String pull =
        "      if [ -d .baselines ]; then\n"
            + "        qits artifacts baselines pull --include 'src/testing/browser/freezes/**'\n"
            + "      fi\n"
            + "      ";
    assertTrue(document.contains(pull + routes), document);
    assertEquals(
        document.indexOf("qits artifacts baselines"),
        document.lastIndexOf("qits artifacts baselines"),
        "pulled once, and nothing is pushed from a release");
    assertFalse(
        document.contains("name: \"@routes/") || document.contains("name: '@routes/"),
        "no artifacts: row for the routes site");
    assertNotNull(composed.releaseRequestDocument());
    assertFalse(composed.releaseRequestDocument().contains("@routes/"), "never in the QA slot");
    assertFalse(composed.releaseRequestDocument().contains("docs submit"), "never in the QA slot");
  }

  /** The landing app's release half, with or without a {@code contracts.routes:} declaration. */
  private CiReleaseComposer.Composed landingRelease(boolean routes) {
    return CiReleaseComposer.compose(
        CiRepoRef.of("66666666-7777-8888-9999-000000000000", "qits", "qits-landing-app"),
        slots(
            "archetype: app\n"
                + "artifacts:\n"
                + "  - { type: docker, name: qits/qits-landing, sbom: .sbom/sbom.json }\n"
                + "contracts:\n"
                + "  application: qits-landing\n"
                + "  golden-masters: { from: golden-masters/, packages: [npm] }\n"
                + (routes ? "  routes: { from: src/testing/browser/freezes }\n" : "")
                + "  pacts:\n"
                + "    qits-projects-service: { packages: [maven] }\n"),
        archetype(
            "app",
            """
            release:
              - image: qits/build-images/ci-base:latest
                build: true
                script: npm ci && npm run test:pacts
            """));
  }

  /**
   * qits-3013: the baselines pull belongs to the routes publish and to nothing else. A release that
   * declares no {@code routes:} has no line naming the CLI's baselines verbs at all, so its
   * composition is exactly what it was (the app goldens without routes hold that byte for byte).
   */
  @Test
  public void aReleaseWithoutRoutesPullsNoBaselines() {
    String document = landingRelease(false).releaseDocument();
    assertFalse(document.contains("baselines"), document);
    assertFalse(document.contains("@routes/"), document);
    assertTrue(landingRelease(true).releaseDocument().contains("baselines pull"));
  }

  /**
   * qits-3013: the composed guard, EXECUTED under the wrapper's own {@code set -eu} with a stand-in
   * {@code qits}: no {@code .baselines/} directory calls nothing and carries on; with it, the pull is
   * called with the routes glob, and a failed pull ends the step with the CLI's code before the line
   * after it — the routes publish — can run.
   */
  @Test
  public void theGuardedPullFailsTheReleaseStepAndIsSilentWithoutBaselines(@TempDir Path dir)
      throws Exception {
    String script =
        new CiEventTriggerParser()
            .parse(CiReleaseSlotParser.CONFIG_PATH, landingRelease(true).releaseDocument())
            .pipeline()
            .steps()
            .get(0)
            .script();
    int from = script.indexOf("if [ -d .baselines ]; then\n");
    assertTrue(from > 0, script);
    String guard = script.substring(from, script.indexOf("fi\n", from) + "fi\n".length());
    assertTrue(script.startsWith("set -eu\n"), "the wrapper the guard runs under");
    Path bin = Files.createDirectories(dir.resolve("bin"));
    Path log = dir.resolve("qits.log");
    Path qits = bin.resolve("qits");
    Files.writeString(
        qits,
        "#!/bin/sh\necho \"$*\" >> '" + log + "'\n[ -z \"${QITS_FAIL:-}\" ] || exit 5\n");
    assertTrue(qits.toFile().setExecutable(true));
    Path step = dir.resolve("step.sh");
    Files.writeString(step, "set -eu\n" + guard + "echo publish-reached\n");
    Path checkout = Files.createDirectories(dir.resolve("checkout"));

    HookRun plain = runGuard(step, checkout, bin, false);
    assertEquals(0, plain.exit(), plain.output());
    assertTrue(plain.output().contains("publish-reached"), plain.output());
    assertFalse(Files.exists(log), "no .baselines/, no CLI call");

    Files.createDirectories(checkout.resolve(".baselines"));
    HookRun opted = runGuard(step, checkout, bin, false);
    assertEquals(0, opted.exit(), opted.output());
    assertTrue(opted.output().contains("publish-reached"), opted.output());
    assertEquals(
        List.of("artifacts baselines pull --include src/testing/browser/freezes/**"),
        Files.readAllLines(log));

    HookRun failed = runGuard(step, checkout, bin, true);
    assertEquals(5, failed.exit(), failed.output());
    assertFalse(failed.output().contains("publish-reached"), "the publish never runs");
  }

  private static HookRun runGuard(Path step, Path checkout, Path bin, boolean fail)
      throws Exception {
    ProcessBuilder builder =
        new ProcessBuilder("sh", step.toString()).directory(checkout.toFile()).redirectErrorStream(true);
    Map<String, String> env = builder.environment();
    env.put("PATH", bin + ":" + env.getOrDefault("PATH", "/usr/bin:/bin"));
    env.remove("QITS_FAIL");
    if (fail) {
      env.put("QITS_FAIL", "1");
    }
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS), "the guard did not return");
    return new HookRun(process.exitValue(), output);
  }

  /**
   * qits-3013: the pull's include is a glob over normalised root-relative paths, so the spellings a
   * downward {@code routes.from} may still carry are normalised away, and the root itself is
   * everything.
   */
  @Test
  public void theBaselinesIncludeIsTheRoutesDirectoryNormalised() {
    assertEquals(
        "src/testing/browser/freezes/**",
        CiReleaseComposer.baselinesInclude("src/testing/browser/freezes"));
    assertEquals(
        "src/testing/browser/freezes/**",
        CiReleaseComposer.baselinesInclude("./src/testing/browser/freezes/"));
    assertEquals("freezes/**", CiReleaseComposer.baselinesInclude("freezes//"));
    assertEquals("**", CiReleaseComposer.baselinesInclude("."));
    assertEquals("**", CiReleaseComposer.baselinesInclude("./"));
  }

  /**
   * qits-664: {@code sbom:} is now mandatory on every non-{@code docs} entry, so the shape this test
   * used to cover — a maven or npm entry publishing with no SBOM at all — can no longer be parsed out
   * of a {@code release.yml}. The refusal itself is {@code CiReleaseSlotParserTest}'s to hold; what is
   * left provable here is that a maven or npm entry that DOES declare {@code sbom:} carries the flag
   * and submits it, which is the ordinary path every entry takes now.
   */
  @Test
  public void aMavenOrNpmEntryWithAnSbomPublishesWithTheFlagAndSubmitsIt() {
    String document =
        CiReleaseComposer.compose(
                CiRepoRef.of("77777777-8888-9999-0000-111111111111", "qits", "qits-thing-service"),
                slots(
                    """
                    release:
                      - image: qits/build-images/maven-base:latest
                        script: ./mvnw -B -ntp package
                    artifacts:
                      - { type: maven, name: "eu.wohlben.qits:qits-ci-daemon-protocol", path: ci-daemon-protocol, sbom: ci-daemon-protocol/target/sbom.json, publish: always }
                      - { type: maven, name: "eu.wohlben.qits:qits-workspace-editor-image", sbom: target/sbom.json, publish: always }
                      - { type: npm, name: "@qits/thing", path: dist/thing, sbom: dist/thing/sbom.json, publish: always }
                    """),
                null)
            .releaseDocument();

    assertTrue(
        document.contains(
            "qits artifacts publish maven --name 'eu.wohlben.qits:qits-ci-daemon-protocol' --path"
                + " 'ci-daemon-protocol' --sbom 'ci-daemon-protocol/target/sbom.json' --version"
                + " \"$QITS_VERSION\"\n"),
        document);
    assertTrue(
        document.contains(
            "qits artifacts publish maven --name 'eu.wohlben.qits:qits-workspace-editor-image'"
                + " --path '.' --sbom 'target/sbom.json' --version \"$QITS_VERSION\"\n"),
        document);
    assertTrue(
        document.contains(
            "qits artifacts publish npm --name '@qits/thing' --path 'dist/thing' --sbom"
                + " 'dist/thing/sbom.json' --version \"$QITS_VERSION\"\n"),
        document);
    assertTrue(document.contains("sbom submit"), document);
  }

  /**
   * qits-621 (a): the shape that broke one-submit-step — an image step writing {@code
   * .sbom/sbom.json}, then a maven-base step writing {@code core/target/sbom.json}. Both steps carry
   * the guarded submit for both entries; only the last carries the presence checks.
   */
  @Test
  public void aTwoStepOverrideSubmitsBothSbomsOnBothStepsAndChecksThemOnTheLast() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                release:
                  - image: qits/build-images/ci-base:latest
                    build: true
                    script: |
                      buildctl build --opt target=image
                      buildctl build --opt target=sbom --output type=local,dest=.sbom
                  - image: qits/build-images/maven-base:latest
                    script: ./mvnw -B -ntp package
                artifacts:
                  - { type: docker, name: qits/qits-thing, sbom: .sbom/sbom.json }
                  - { type: maven, name: "eu.wohlben.qits:qits-thing-client", path: core, sbom: core/target/sbom.json, publish: always }
                """),
            null);

    String document = composed.releaseDocument();
    golden("two-step-override-sboms-release.yml", document);
    int maven = document.indexOf("./mvnw -B -ntp package");
    String image = document.substring(0, maven);
    String last = document.substring(maven);
    for (String step : List.of(image, last)) {
      assertEquals(1, occurrences(step, "if [ -f '.sbom/sbom.json' ]; then"), step);
      assertEquals(1, occurrences(step, "if [ -f 'core/target/sbom.json' ]; then"), step);
    }
    assertFalse(image.contains("publish exists sbom"), image);
    assertTrue(
        last.contains(
            "qits artifacts publish exists sbom 'docker/qits/qits-thing' \"$QITS_VERSION\" \\\n"),
        last);
    assertTrue(
        last.contains(
            "|| { echo '.config/qits/release.yml declares sbom: core/target/sbom.json for maven"
                + " eu.wohlben.qits:qits-thing-client, and no release step produced it' >&2;"
                + " exit 1; }"),
        last);
    // The publishes still come first on the last step, so a submitted SBOM describes an upload.
    assertTrue(
        last.indexOf("qits artifacts publish maven") < last.indexOf("publish sbom submit"), last);
  }

  /**
   * An {@code if-changed} entry used to be a composition error when its SBOM would have been
   * submitted from an earlier step than the publish. Every step submits now, so it composes — and
   * the entry's submit and presence check are the publishing step's alone, behind its answer.
   */
  @Test
  public void anIfChangedSbomIsTheLastStepsAloneInATwoStepRelease() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                release:
                  - image: qits/build-images/ci-base:latest
                    build: true
                    script: buildctl build --opt target=image
                  - image: qits/build-images/maven-base:latest
                    script: ./mvnw -B -ntp package
                artifacts:
                  - { type: docker, name: qits/qits-thing, sbom: out/sbom.json }
                  - { type: maven, name: "g:a", sbom: target/sbom.json, publish: if-changed }
                """),
            null);

    String document = composed.releaseDocument();
    int maven = document.indexOf("./mvnw -B -ntp package");
    String image = document.substring(0, maven);
    String last = document.substring(maven);
    assertFalse(image.contains("target/sbom.json"), image);
    assertTrue(
        last.contains(
            "case \"$qits_published_1\" in published\\ *) qits artifacts publish sbom submit"
                + " --type 'maven' --name 'g:a' --version \"$QITS_VERSION\" --file"
                + " 'target/sbom.json' ;; esac\n"),
        last);
    assertTrue(
        last.contains(
            "case \"$qits_published_1\" in published\\ *)\n"
                + "        qits artifacts publish exists sbom 'maven/g:a' \"$QITS_VERSION\""),
        last);
  }

  @Test
  public void thePublishBlockGoesOnTheLastStepAndTheSbomsKeepTheirs() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                release:
                  - image: qits/build-images/ci-base:latest
                    build: true
                    script: buildctl build --opt target=image
                  - image: qits/build-images/maven-base:latest
                    script: ./mvnw -B -ntp package
                artifacts:
                  - { type: docker, name: qits/qits-thing, sbom: out/sbom.json }
                  - { type: maven, name: "g:a", path: core, sbom: core/target/sbom.json }
                """),
            null);

    String document = composed.releaseDocument();
    int image = document.indexOf("buildctl build --opt target=image");
    int submit = document.indexOf("publish sbom submit --type 'docker'");
    int maven = document.indexOf("./mvnw -B -ntp package");
    int publish = document.indexOf("qits artifacts publish maven --name 'g:a' --path 'core'");
    assertTrue(image > 0 && submit > image && maven > submit && publish > maven, document);
    assertEquals(2, occurrences(document, "# --- platform postlude"), document);
  }

  /**
   * Contracts with no release slot anywhere (qits-1149): no refusal any more — the synthesised
   * release step publishes them with the changelog, so the platform's composition, not a slot the
   * repository writes, is where the contract publication lives.
   */
  @Test
  public void contractsWithNoReleasePipelineArePublishedFromTheSynthesisedStep() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                "release-request:\n  - {image: alpine:3, script: echo qa}\n"
                    + "contracts:\n  application: qits-x\n  golden-masters: { from: gm/,"
                    + " packages: [maven] }\n"),
            null);

    String document = composed.releaseDocument();
    int contract = document.indexOf("qits artifacts publish contract --kind 'golden-masters'");
    int docs = document.indexOf("qits artifacts publish contract-docs --application 'qits-x'");
    int changelog = document.indexOf("qits artifacts publish changelog");
    assertTrue(contract > 0 && docs > contract && changelog > docs, document);
    assertFalse(document.contains("image:"), document);
    assertEquals(1, occurrences(document, "# --- platform postlude"), document);
  }

  /** Artifacts still need a release step that builds them: the synthesised one builds nothing. */
  @Test
  public void artifactsWithNoReleasePipelineAreStillRefused() {
    CiConfigException refused =
        assertThrows(
            CiConfigException.class,
            () ->
                CiReleaseComposer.compose(
                    REPO,
                    slots(
                        "release-request:\n  - {image: alpine:3, script: echo qa}\n"
                            + "artifacts:\n  - { type: maven, name: \"g:a\", sbom: target/sbom.json }\n"),
                    null));
    assertTrue(refused.getMessage().contains("artifact(s) but neither"), refused.getMessage());
  }

  /**
   * The packaged cli archetype's QA step (qits-1149): it exports the platform registry beside the
   * Maven Central mirror, both derived from {@code $QITS_DOMAIN}, because a CLI's contract tests
   * read its providers' golden-master jars, which only the platform's Maven serves.
   */
  @Test
  public void thePackagedCliQaStepExportsThePlatformMavenRepository() throws IOException {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("55555555-6666-7777-8888-999999999999", "qits", "qits-bootstrap-cli"),
            slots("archetype: cli\n"),
            packaged("cli"));

    String qa = composed.releaseRequestDocument();
    assertTrue(
        qa.contains(
            "export QITS_MAVEN_REPOSITORY_URL=\"${QITS_MAVEN_REPOSITORY_URL:-https://registry.qits.$qits_domain/artifacts/maven/maven}\""),
        qa);
    assertTrue(
        qa.contains(
            "export QITS_MAVEN_CENTRAL_URL=\"${QITS_MAVEN_CENTRAL_URL:-https://mirror.qits.$qits_domain/mirror/maven/central}\""),
        qa);
    assertTrue(qa.contains("./mvnw -B -ntp -s .qits-maven-settings.xml verify"), qa);
  }

  @Test
  public void anArtifactRestatingAContractCoordinateIsRefused() {
    CiConfigException refused =
        assertThrows(
            CiConfigException.class,
            () ->
                CiReleaseComposer.compose(
                    REPO,
                    slots(
                        """
                        release:
                          - image: alpine:3
                            script: echo build
                        artifacts:
                          - { type: maven, name: "eu.wohlben.qits:qits-x-golden-masters", sbom: target/sbom.json }
                        contracts:
                          application: qits-x
                          golden-masters: { from: gm/, packages: [maven] }
                        """),
                    null));
    assertTrue(
        refused.getMessage().contains("'eu.wohlben.qits:qits-x-golden-masters'"),
        refused.getMessage());
  }

  /**
   * The postlude as behaviour, not text: run under {@code sh -eu} with a stub {@code qits} that
   * records its argv and answers as the store would. An {@code unchanged since} answer must submit
   * no SBOM; a {@code published} one must; a refusal must fail the step before anything after it.
   */
  @Test
  public void anIfChangedSbomIsSubmittedOnlyAfterPublishedAndARefusalFailsTheStep()
      throws Exception {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                release:
                  - image: alpine:3
                    script: echo built
                artifacts:
                  - { type: maven, name: "g:a", sbom: target/sbom.json, publish: if-changed }
                  - { type: npm, name: "@qits/b", path: dist/b, sbom: sbom.json, publish: always }
                """),
            null);
    String postlude = extractPostlude(composed.releaseDocument());

    Path work = Files.createTempDirectory("publish-postlude");
    try {
      Path bin = work.resolve("bin");
      Files.createDirectories(bin);
      Path stub = bin.resolve("qits");
      Files.writeString(
          stub,
          "#!/bin/sh\n"
              + "printf '%s\\n' \"$*\" >> \""
              + work.resolve("argv.txt")
              + "\"\n"
              + "case \"$*\" in\n"
              + "  *'--if-changed'*) [ \"$ANSWER\" = refuse ] && exit 1; echo \"$ANSWER\" ;;\n"
              + "  'artifacts publish npm'*) echo 'published 2026.1002.1' ;;\n"
              + "esac\n");
      stub.toFile().setExecutable(true);
      Path script = work.resolve("postlude.sh");
      Files.writeString(script, postlude);
      // The step built both documents; the always entry's submit is guarded on the file.
      Files.createDirectories(work.resolve("target"));
      Files.writeString(work.resolve("target/sbom.json"), "{}");
      Files.writeString(work.resolve("sbom.json"), "{}");

      int unchanged = runPostlude(script, work, bin, "unchanged since 2026.1001.1");
      String argv = Files.readString(work.resolve("argv.txt"));
      assertEquals(0, unchanged, argv);
      assertFalse(argv.contains("sbom submit --type maven"), argv);
      assertTrue(argv.contains("sbom submit --type npm"), "an always entry submits regardless");
      // Nothing was published at this version, so there is nothing for the check to find.
      assertFalse(argv.contains("exists sbom maven/g:a"), argv);
      assertTrue(argv.contains("exists sbom npm/@qits/b 2026.1002.1"), argv);

      Files.delete(work.resolve("argv.txt"));
      int published = runPostlude(script, work, bin, "published 2026.1002.1");
      argv = Files.readString(work.resolve("argv.txt"));
      assertEquals(0, published, argv);
      assertTrue(argv.contains("sbom submit --type maven --name g:a"), argv);
      assertTrue(argv.contains("exists sbom maven/g:a 2026.1002.1"), argv);
      // And the changelog, with the step's own provenance (qits-893).
      assertTrue(
          argv.contains(
              "artifacts publish changelog --version 2026.1002.1 --meta git.commit.hash="
                  + "c".repeat(40)
                  + " --meta git.repository.name=qits-thing"),
          argv);

      Files.delete(work.resolve("argv.txt"));
      int refusedExit = runPostlude(script, work, bin, "refuse");
      argv = Files.readString(work.resolve("argv.txt"));
      assertTrue(refusedExit != 0, "a refused publish must fail the step");
      assertFalse(argv.contains("sbom submit"), "nothing after the refusal runs: " + argv);
      assertFalse(argv.contains("publish changelog"), "not even the changelog: " + argv);
    } finally {
      try (var stream = Files.walk(work)) {
        stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }

  /**
   * qits-621 (b), as behaviour: a single release step whose script did not write the declared
   * document submits nothing (the file guard) and then fails at the presence check, naming the
   * entry and its path. With the document present, the same step submits it and goes green.
   */
  @Test
  public void aSingleStepReleaseFailsNamingAnSbomNoStepProduced() throws Exception {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                release:
                  - image: alpine:3
                    build: true
                    script: echo built
                artifacts:
                  - { type: docker, name: qits/qits-thing, sbom: .sbom/sbom.json }
                """),
            null);
    String postlude = extractPostlude(composed.releaseDocument());

    Path work = Files.createTempDirectory("sbom-presence");
    try {
      Path bin = work.resolve("bin");
      Files.createDirectories(bin);
      Path stub = bin.resolve("qits");
      // The stub store holds an SBOM exactly when one was submitted in this run.
      Files.writeString(
          stub,
          "#!/bin/sh\n"
              + "printf '%s\\n' \"$*\" >> \""
              + work.resolve("argv.txt")
              + "\"\n"
              + "case \"$*\" in\n"
              + "  'artifacts publish exists'*) grep -q 'sbom submit' \""
              + work.resolve("argv.txt")
              + "\" ;;\n"
              + "esac\n");
      stub.toFile().setExecutable(true);
      Path script = work.resolve("postlude.sh");
      Files.writeString(script, postlude);

      ProcessBuilder pb =
          new ProcessBuilder("/bin/sh", "-eu", script.toString())
              .directory(work.toFile())
              .redirectErrorStream(true);
      pb.environment().clear();
      pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
      pb.environment().put("QITS_ARTIFACTS_CLI_PACKAGE", "qits");
      pb.environment().put("QITS_VERSION", "2026.1002.1");
      pb.environment().put("QITS_CI_SHA", "c".repeat(40));
      pb.environment().put("QITS_CI_REPO_NAME", "qits-thing");
      Process absent = pb.start();
      String output = new String(absent.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(absent.waitFor() != 0, output);
      assertTrue(
          output.contains(
              ".config/qits/release.yml declares sbom: .sbom/sbom.json for docker qits/qits-thing,"
                  + " and no release step produced it"),
          output);
      assertFalse(Files.readString(work.resolve("argv.txt")).contains("sbom submit"));

      Files.delete(work.resolve("argv.txt"));
      Files.createDirectories(work.resolve(".sbom"));
      Files.writeString(work.resolve(".sbom/sbom.json"), "{}");
      Process present = pb.start();
      output = new String(present.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertEquals(0, present.waitFor(), output);
      String argv = Files.readString(work.resolve("argv.txt"));
      assertTrue(
          argv.contains(
              "artifacts publish sbom submit --type docker --name qits/qits-thing --version"
                  + " 2026.1002.1 --file .sbom/sbom.json"),
          argv);
      assertTrue(argv.contains("artifacts publish exists sbom docker/qits/qits-thing 2026.1002.1"));
    } finally {
      try (var stream = Files.walk(work)) {
        stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }

  private static int runPostlude(Path script, Path work, Path bin, String answer)
      throws Exception {
    ProcessBuilder pb =
        new ProcessBuilder("/bin/sh", "-eu", script.toString())
            .directory(work.toFile())
            .redirectErrorStream(true);
    pb.environment().clear();
    pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    pb.environment().put("QITS_ARTIFACTS_CLI_PACKAGE", "qits");
    pb.environment().put("QITS_VERSION", "2026.1002.1");
    pb.environment().put("QITS_CI_SHA", "c".repeat(40));
    pb.environment().put("QITS_CI_REPO_NAME", "qits-thing");
    pb.environment().put("ANSWER", answer);
    Process p = pb.start();
    p.getInputStream().readAllBytes();
    return p.waitFor();
  }

  /** The step's postlude, from its header to the end of the script, as a plain shell script. */
  private static String extractPostlude(String document) {
    int begin = document.indexOf("      # --- platform postlude");
    assertTrue(begin >= 0, document);
    StringBuilder out = new StringBuilder();
    for (String line : document.substring(begin).split("\n", -1)) {
      out.append(line.length() >= 6 ? line.substring(6) : line).append('\n');
    }
    return out.toString();
  }

  // --- the QA report hook (qits-754) ---------------------------------------------------------------

  /**
   * The QA report hook, EXECUTED: a whole composed {@code release-request:} step under {@code sh},
   * with a stub {@code curl} that "downloads" a stub {@code qits} recording its argv and the run
   * coordinates it inherited. The goldens prove the bytes; this proves the verdict — the step exits
   * with the declared script's code whatever the hook does, and the hook is told that code.
   *
   * <p>The seam is the test's own copy of the text: every {@code /tmp/} path in it (the slot script,
   * the lockfile check, the hook, {@code /tmp/qits-cli}) is moved under a scratch directory, the way
   * {@code QitsCliPinIT} moves the download base. Production text is untouched, and no network is
   * dialled — the stub curl answers the fetch.
   */
  @Test
  public void theQaReportHookRunsWhateverTheExitCodeAndNeverChangesIt() throws Exception {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                release-request:
                  - image: alpine:3
                    script: |
                      echo declared-script-ran
                      exit "$QITS_TEST_EXIT"
                """),
            null);
    Path work = Files.createTempDirectory("qa-report-hook");
    try {
      String script = hermeticStepScript(composed.releaseRequestDocument(), work);
      Path scriptFile = work.resolve("step.sh");
      Files.writeString(scriptFile, script);
      Path checkout = Files.createDirectories(work.resolve("checkout"));
      Files.writeString(
          work.resolve("stub-qits"),
          "#!/bin/sh\n"
              + "printf '%s\\n' \"$*\" > '" + work.resolve("qits-argv.txt") + "'\n"
              + "printf '%s %s %s\\n' \"$QITS_CI_RUN_ID\" \"$QITS_CI_STEP_INDEX\""
              + " \"$QITS_PUBLISH_TOKEN_COMMAND\" > '" + work.resolve("qits-env.txt") + "'\n"
              + "exit \"${QITS_STUB_EXIT:-0}\"\n");
      Path bin = Files.createDirectories(work.resolve("bin"));
      Path curl = bin.resolve("curl");
      Files.writeString(
          curl,
          "#!/bin/sh\n"
              + "printf '%s\\n' \"$*\" >> '" + work.resolve("curl-argv.txt") + "'\n"
              + "prev=\n"
              + "for a in \"$@\"; do\n"
              + "  if [ \"$prev\" = \"-o\" ]; then cp '" + work.resolve("stub-qits") + "' \"$a\"; fi\n"
              + "  prev=\"$a\"\n"
              + "done\n");
      assertTrue(curl.toFile().setExecutable(true));
      String withCurl = bin + ":" + System.getenv("PATH");

      // The declared script's exit 3 is the step's exit 3, and the hook was told 3.
      HookRun red = runQaStep(scriptFile, checkout, withCurl, Map.of("QITS_TEST_EXIT", "3"));
      assertEquals(3, red.exit(), red.output());
      assertTrue(red.output().contains("declared-script-ran"), red.output());
      assertEquals("ci report submit --exit-code 3\n", read(work, "qits-argv.txt"), red.output());
      // The run coordinates and the CLI's bearer command reach the hook's child by inheritance.
      assertEquals("run-1 0 /tmp/qits-publish-token\n", read(work, "qits-env.txt"));
      String fetched = read(work, "curl-argv.txt");
      assertTrue(fetched.contains("--header Authorization: Bearer the-run-token"), fetched);
      assertTrue(
          fetched.contains(
              "-o " + work + "/qits-cli/qits https://registry.qits.example.invalid/artifacts/daemons/"
                  + "qits-platform-access-cli/2026.1006.1"),
          fetched);
      assertFalse(red.output().contains("reports were not submitted"), red.output());

      // Green stays green, and is reported as 0.
      HookRun green = runQaStep(scriptFile, checkout, withCurl, Map.of("QITS_TEST_EXIT", "0"));
      assertEquals(0, green.exit(), green.output());
      assertEquals("ci report submit --exit-code 0\n", read(work, "qits-argv.txt"));

      // No token: no header, and still a fetch (the edge's answer is the CLI's problem, not ours).
      Files.deleteIfExists(work.resolve("curl-argv.txt"));
      Map<String, String> noToken = new java.util.HashMap<>(Map.of("QITS_TEST_EXIT", "0"));
      noToken.put("QITS_TOKEN", null);
      HookRun anonymous = runQaStep(scriptFile, checkout, withCurl, noToken);
      assertEquals(0, anonymous.exit(), anonymous.output());
      assertFalse(read(work, "curl-argv.txt").contains("Authorization"), read(work, "curl-argv.txt"));

      // A hook that fails changes nothing: red stays 3, green stays 0, and it says so.
      for (String code : List.of("3", "0")) {
        HookRun refused =
            runQaStep(
                scriptFile, checkout, withCurl, Map.of("QITS_TEST_EXIT", code, "QITS_STUB_EXIT", "1"));
        assertEquals(Integer.parseInt(code), refused.exit(), refused.output());
        assertTrue(
            refused.output().contains("reports were not submitted; the step's verdict is unchanged"),
            refused.output());
      }

      // An image with neither curl nor wget: the fetch refuses, the verdict does not move. (sort is
      // the migration check's, qits-1669 — busybox has it, so the floor does.)
      Path bare = Files.createDirectories(work.resolve("bare-bin"));
      for (String tool :
          List.of(
              "sh", "cat", "mkdir", "chmod", "find", "grep", "sed", "awk", "head", "wc", "tr",
              "sort")) {
        Files.createSymbolicLink(bare.resolve(tool), which(tool));
      }
      for (String code : List.of("3", "0")) {
        HookRun noFetcher =
            runQaStep(scriptFile, checkout, bare.toString(), Map.of("QITS_TEST_EXIT", code));
        assertEquals(Integer.parseInt(code), noFetcher.exit(), noFetcher.output());
        assertTrue(noFetcher.output().contains("has neither curl nor wget"), noFetcher.output());
        assertTrue(
            noFetcher.output().contains("reports were not submitted"), noFetcher.output());
        assertTrue(noFetcher.output().contains("declared-script-ran"), noFetcher.output());
      }

      // No CLI configured — empty, and unset outright: `set -u` holds, the hook skips and succeeds.
      Files.deleteIfExists(work.resolve("curl-argv.txt"));
      Files.deleteIfExists(work.resolve("qits-argv.txt"));
      for (String pkg : java.util.Arrays.asList("", null)) {
        Map<String, String> env = new java.util.HashMap<>(Map.of("QITS_TEST_EXIT", "3"));
        env.put("QITS_ARTIFACTS_CLI_PACKAGE", pkg);
        HookRun skipped = runQaStep(scriptFile, checkout, withCurl, env);
        assertEquals(3, skipped.exit(), skipped.output());
        assertTrue(
            skipped.output().contains("reports skipped: no qits CLI configured"), skipped.output());
        assertFalse(skipped.output().contains("not submitted"), skipped.output());
        assertFalse(skipped.output().contains("unbound"), skipped.output());
        assertFalse(skipped.output().contains("parameter not set"), skipped.output());
      }
      assertFalse(Files.exists(work.resolve("curl-argv.txt")), "nothing is fetched with no CLI");
      assertFalse(Files.exists(work.resolve("qits-argv.txt")), "nothing is submitted with no CLI");
    } finally {
      try (var stream = Files.walk(work)) {
        stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }

  @Test
  public void onlyQaStepsCarryTheReportHook() {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO, slots("archetype: java-service\n"), archetype("java-service", JAVA_SERVICE));
    String qa = composed.releaseRequestDocument();
    assertEquals(1, occurrences(qa, "sh /tmp/qits-report-hook.sh \"$qits_step_exit\" ||"), qa);
    assertTrue(qa.trim().endsWith("exit \"$qits_step_exit\""), qa);
    // The QA hook's fetch never touches the step's own positional parameters.
    assertFalse(qa.contains("set --"), qa);
    String release = composed.releaseDocument();
    assertFalse(release.contains("qits-report-hook"), release);
    assertFalse(release.contains("qits_step_exit"), release);
    assertFalse(release.contains("set +e"), release);
  }

  // --- the qits CLI on a slot step, and the QA output check (qits-1179) -----------------------------

  @Test
  public void aQaStepCheckingTheEntityDiagramRunsTheKindFilesGeneratorWithTheCli() {
    // The packaged generator: the entity-diagram kind file's own script, which needs the CLI, so
    // the step gets the CLI without declaring qits-cli itself.
    String qa =
        CiReleaseComposer.compose(
                REPO,
                slots(
                    """
                    release-request:
                      - image: qits/build-images/maven-base:latest
                        timeout-seconds: 3600
                        check-outputs: [entity-diagram]
                        script: |
                          ./mvnw -B -ntp verify
                    """),
                null)
            .releaseRequestDocument();
    golden("check-outputs-entity-diagram-release-request.yml", qa);
    assertTrue(qa.contains("this step's output check needs it"), qa);
    assertTrue(qa.contains("qits database diagram --root . --out docs/database"), qa);
    assertTrue(qa.contains("git status --porcelain --untracked-files=all -- 'docs/database'"), qa);
    // The check sits between the declared script and the report hook.
    assertTrue(qa.indexOf("qits_step_exit=$?") < qa.indexOf("platform output check"), qa);
    assertTrue(qa.indexOf("platform output check") < qa.indexOf("platform report hook"), qa);
    // The stale kinds' file is the check's own (qits-1920): exported before the first generator,
    // and a QA step without checks never names it.
    assertTrue(qa.contains("export QITS_CI_STALE_OUTPUTS=/tmp/qits-stale-outputs.tsv\n"), qa);
    assertTrue(qa.indexOf("QITS_CI_STALE_OUTPUTS=") < qa.indexOf("qits-ci: checking"), qa);
    String unchecked =
        CiReleaseComposer.compose(
                REPO, slots("release-request:\n  - image: alpine:3\n    script: x\n"), null)
            .releaseRequestDocument();
    assertFalse(unchecked.contains("QITS_CI_STALE_OUTPUTS"), unchecked);
  }

  @Test
  public void aQaStepCheckingScreenshotsRunsTheKindFilesGenerator() {
    String qa =
        CiReleaseComposer.compose(
                REPO,
                slots(
                    """
                    release-request:
                      - image: qits/build-images/node-browser-base:latest
                        timeout-seconds: 3600
                        qits-cli: true
                        check-outputs: [screenshot-baselines]
                        script: |
                          npm ci --no-audit --no-fund
                          npm run build
                    """),
                null)
            .releaseRequestDocument();
    golden("check-outputs-screenshot-baselines-release-request.yml", qa);
    assertTrue(qa.contains("this step declares qits-cli: true"), qa);
    assertTrue(qa.contains("UPDATE_SNAPSHOT=all npm run test:browser"), qa);
    assertTrue(qa.contains("npm run --if-present screenshots:prune"), qa);
    assertTrue(
        qa.contains(
            "git status --porcelain --untracked-files=all -- ':(glob)**/__screenshots__/**'"
                + " ':(glob)**/testing/browser/renderer.txt'"
                + " ':(glob)**/testing/browser/routes.json'"
                + " ':(glob)**/testing/browser/freezes/**'"),
        qa);
  }

  /**
   * qits-3013: the screenshot generator calls {@code qits artifacts baselines push} for an opted-in
   * repository, so its kind file declares {@code qits-cli: true}, and a QA step that checks it gets
   * the pinned CLI on PATH — the automation's hard fetch — WITHOUT declaring the key itself, as the
   * packaged {@code app} recipe's step does not. The fetch precedes the declared script and so the
   * generator; inside the generator the pull precedes the render and the push follows the prune,
   * both guarded, and all of it precedes the {@code git status} that compares the references the
   * push wrote.
   */
  @Test
  public void aQaStepCheckingScreenshotsGetsTheCliForTheBaselinesPush() {
    assertTrue(CiReleaseComposer.packagedOutputChecks().get("screenshot-baselines").qitsCli());
    String qa =
        CiReleaseComposer.compose(
                REPO,
                slots(
                    """
                    release-request:
                      - image: qits/build-images/node-browser-base:latest
                        check-outputs: [screenshot-baselines]
                        script: |
                          npm run build
                    """),
                null)
            .releaseRequestDocument();
    int fetch = qa.indexOf("# --- the qits CLI, pinned, on PATH: this step's output check needs it ---");
    int path = qa.indexOf("PATH=\"" + CiReleaseComposer.CLI_DIR + ":$PATH\"");
    int declared = qa.indexOf("npm run build");
    int render = qa.indexOf("UPDATE_SNAPSHOT=all npm run test:browser");
    int prune = qa.indexOf("npm run --if-present screenshots:prune");
    int guard = qa.indexOf("if [ -d .baselines ]; then");
    int push = qa.indexOf("qits artifacts baselines push");
    int status = qa.indexOf("git status --porcelain --untracked-files=all -- ':(glob)**/__screenshots__/**'");
    assertTrue(fetch > 0, qa);
    assertTrue(fetch < path && path < declared, "the CLI is on PATH before the declared script");
    // fetch CLI → declared script → (generator) npm ci → render → prune → push → git status, and
    // no download at all (qits-3418)
    assertTrue(declared < render, qa);
    assertFalse(qa.contains("qits artifacts baselines pull"), qa);
    assertTrue(render < prune && prune < guard && guard < push && push < status, qa);
    assertFalse(qa.contains("this step declares qits-cli: true"), qa);
  }

  @Test
  public void aQaStepCheckingCliTapesRunsTheKindFilesGeneratorWithTheBuilder() {
    String qa =
        CiReleaseComposer.compose(
                REPO,
                slots(
                    """
                    release-request:
                      - image: qits/build-images/vhs-base:latest
                        build: true
                        check-outputs: [cli-tapes]
                        script: |
                          echo checking the tapes
                    """),
                null)
            .releaseRequestDocument();
    assertEquals(
        List.of(":(glob)tapes/golden/**", ":(glob)tapes/recordings/**"),
        CiReleaseComposer.OUTPUT_CHECK_PATHS.get("cli-tapes"));
    assertTrue(qa.contains("build: true\n"), qa);
    assertTrue(qa.contains("${BUILDKIT_HOST:?"), qa);
    // The generator is the kind file's: the hook sourced, every tape played into its golden.
    assertTrue(qa.contains(". ./tapes/prepare.sh"), qa);
    assertTrue(qa.contains("qits-ci: checking cli-tapes"), qa);
    assertTrue(
        qa.contains(
            "git status --porcelain --untracked-files=all -- ':(glob)tapes/golden/**'"
                + " ':(glob)tapes/recordings/**'"),
        qa);
    assertTrue(qa.contains("--kind cli-tapes"), qa);
    // The builder is demanded before the declared script, and so before the generator.
    assertTrue(qa.indexOf("${BUILDKIT_HOST:?") < qa.indexOf("echo checking the tapes"), qa);
    assertTrue(qa.indexOf("echo checking the tapes") < qa.indexOf(". ./tapes/prepare.sh"), qa);
  }

  @Test
  public void aQaStepCheckingPactsGoReRecordsTheOwnPactsAndReportsThemStale() {
    String qa =
        CiReleaseComposer.compose(
                REPO,
                slots(
                    """
                    release-request:
                      - image: qits/build-images/ci-slot:latest
                        check-outputs: [pacts-go]
                        script: |
                          echo testing everything but TestOwnPacts
                    """),
                null)
            .releaseRequestDocument();
    assertEquals(
        List.of(":(glob)pacts/*.json"), CiReleaseComposer.OUTPUT_CHECK_PATHS.get("pacts-go"));
    // The generator is the kind file's: TestOwnPacts in update mode, in each package declaring it.
    assertTrue(qa.contains("qits-ci: checking pacts-go"), qa);
    assertTrue(
        qa.contains("QITS_GOLDEN_UPDATE=true go test -count=1 -run '^TestOwnPacts$' ."), qa);
    assertTrue(
        qa.contains("git status --porcelain --untracked-files=all -- ':(glob)pacts/*.json'"), qa);
    // A stale pact is a stale-outputs line naming the kind and its regenerate command.
    assertTrue(qa.contains("--kind pacts-go"), qa);
    assertTrue(qa.contains("printf '%s\\t%s\\n' pacts-go "), qa);
    assertTrue(
        qa.indexOf("echo testing everything but TestOwnPacts")
            < qa.indexOf("qits-ci: checking pacts-go"),
        qa);
  }

  @Test
  public void theGoServiceQaChecksItsOwnPactsInsteadOfTestingThem() {
    String recipe = read("release-archetypes/go-service.yml");
    assertNotNull(recipe);
    assertTrue(recipe.contains("    check-outputs: [pacts-go]\n"), recipe);
    // Left out of the gate's own run, or a stale pact would fail there as a test and the check
    // that names it would never run.
    assertTrue(
        recipe.contains("gotestsum --junitfile \"$reports/go-$tag.xml\" -- \\\n"
            + "          -skip '^TestOwnPacts$' -coverprofile="),
        recipe);
  }

  @Test
  public void theCheckedGeneratorsAreTheAutomationKindFilesScripts() {
    // One text for both: the check cannot disagree with the regeneration.
    for (var check : CiReleaseComposer.packagedOutputChecks().values()) {
      String kindFile =
          read("platform-pipelines/automations/" + check.kind() + ".yml");
      assertNotNull(kindFile, check.kind());
      assertEquals(
          CiConfigSchema.load(kindFile, true).get("script"), check.script(), check.kind());
    }
    assertEquals(
        CiReleaseComposer.OUTPUT_CHECK_PATHS.keySet(),
        CiReleaseComposer.packagedOutputChecks().keySet());
  }

  @Test
  public void aStepWithoutTheKeysComposesExactlyAsBefore() {
    String qa =
        CiReleaseComposer.compose(
                REPO, slots("release-request:\n  - image: alpine:3\n    script: x\n"), null)
            .releaseRequestDocument();
    assertFalse(qa.contains("qits-check-"), qa);
    assertFalse(qa.contains("qits-bin"), qa);
  }

  @Test
  public void aReleaseStepAskingForTheCliMakesThePreludesFetchHard() {
    String release =
        CiReleaseComposer.compose(
                REPO,
                slots("release:\n  - image: alpine:3\n    qits-cli: true\n    script: x\n"),
                null)
            .releaseDocument();
    int demand = release.indexOf("this step declares qits-cli: true");
    assertTrue(demand > 0, release);
    assertTrue(demand < release.indexOf("if [ -n \"${QITS_ARTIFACTS_CLI_PACKAGE:-}\" ]"), release);
    String plain =
        CiReleaseComposer.compose(
                REPO, slots("release:\n  - image: alpine:3\n    script: x\n"), null)
            .releaseDocument();
    assertFalse(plain.contains("declares qits-cli"), plain);
  }

  /**
   * The output check, EXECUTED, with a stub generator through the compose seam and a real git
   * checkout: clean passes, a change under the kind's paths fails as stale with the one line, a
   * failing generator fails with its own code and is not called stale, and a red script never
   * reaches the generator. The report hook is told the final code every time, and its CLI inherits
   * {@code QITS_CI_STALE_OUTPUTS}, naming a file that holds one line per stale kind (qits-1920).
   */
  @Test
  public void theOutputCheckFailsOnlyOnStaleOutputsAndTheHookStillRuns() throws Exception {
    Map<String, CiReleaseComposer.OutputCheck> stub =
        Map.of(
            "screenshot-baselines",
            new CiReleaseComposer.OutputCheck(
                "screenshot-baselines",
                """
                echo generator-ran
                if [ -n "${QITS_TEST_GEN_FAIL:-}" ]; then exit 4; fi
                if [ -n "${QITS_TEST_STALE:-}" ]; then
                  mkdir -p src/__screenshots__
                  echo png > src/__screenshots__/new.png
                  mkdir -p src/testing/browser
                  echo new-routes > src/testing/browser/routes.json
                fi
                echo unrelated > unrelated.txt
                """,
                false));
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            REPO,
            slots(
                """
                release-request:
                  - image: alpine:3
                    check-outputs: [screenshot-baselines]
                    script: |
                      echo declared-script-ran
                      exit "$QITS_TEST_EXIT"
                """),
            null,
            stub);
    Path work = Files.createTempDirectory("qa-output-check");
    try {
      String script = hermeticStepScript(composed.releaseRequestDocument(), work);
      Path scriptFile = work.resolve("step.sh");
      Files.writeString(scriptFile, script);
      Path checkout = Files.createDirectories(work.resolve("checkout"));
      Process init =
          new ProcessBuilder("git", "init", "-q").directory(checkout.toFile()).start();
      assertEquals(0, init.waitFor());
      // A tracked file the stale generator rewrites (qits-2056): the status line alone cannot show
      // which content changed, so the stale case below asserts the printed git diff names it.
      Files.createDirectories(checkout.resolve("src/testing/browser"));
      Files.writeString(checkout.resolve("src/testing/browser/routes.json"), "old-routes\n");
      Process add =
          new ProcessBuilder("git", "add", "src/testing/browser/routes.json")
              .directory(checkout.toFile())
              .start();
      assertEquals(0, add.waitFor());
      Process seedCommit =
          new ProcessBuilder(
                  "git",
                  "-c",
                  "user.email=qits@example.invalid",
                  "-c",
                  "user.name=qits",
                  "commit",
                  "-q",
                  "-m",
                  "seed")
              .directory(checkout.toFile())
              .start();
      assertEquals(0, seedCommit.waitFor());
      Files.writeString(
          work.resolve("stub-qits"),
          "#!/bin/sh\nprintf '%s\\n' \"$*\" > '"
              + work.resolve("qits-argv.txt")
              + "'\nprintf '%s\\n' \"${QITS_CI_STALE_OUTPUTS:-unset}\" > '"
              + work.resolve("qits-stale-env.txt")
              + "'\n");
      Path bin = Files.createDirectories(work.resolve("bin"));
      Path curl = bin.resolve("curl");
      Files.writeString(
          curl,
          "#!/bin/sh\n"
              + "prev=\n"
              + "for a in \"$@\"; do\n"
              + "  if [ \"$prev\" = \"-o\" ]; then cp '" + work.resolve("stub-qits") + "' \"$a\"; fi\n"
              + "  prev=\"$a\"\n"
              + "done\n");
      assertTrue(curl.toFile().setExecutable(true));
      String path = bin + ":" + System.getenv("PATH");
      Map<String, String> base =
          Map.of("QITS_CI_PROJECT_ID", "proj-1", "QITS_CI_REPO_NAME", "qits-ci-service");
      Path staleFile = work.resolve("qits-stale-outputs.tsv");

      // Up to date: green, and a change outside the kind's paths is not the check's business.
      HookRun clean = runQaStep(scriptFile, checkout, path, with(base, "QITS_TEST_EXIT", "0"));
      assertEquals(0, clean.exit(), clean.output());
      assertTrue(clean.output().contains("generator-ran"), clean.output());
      assertFalse(clean.output().contains("stale"), clean.output());
      assertEquals("ci report submit --exit-code 0\n", read(work, "qits-argv.txt"));
      assertEquals(staleFile + "\n", read(work, "qits-stale-env.txt"));
      assertEquals("", Files.readString(staleFile));

      // Stale: one line naming the kind and how to regenerate it, exit 1, and the hook told 1.
      HookRun stale =
          runQaStep(
              scriptFile,
              checkout,
              path,
              with(with(base, "QITS_TEST_EXIT", "0"), "QITS_TEST_STALE", "1"));
      assertEquals(1, stale.exit(), stale.output());
      assertTrue(
          stale
              .output()
              .contains(
                  "qits-ci: stale outputs: screenshot-baselines — regenerate with: qits"
                      + " release-request regenerate --project proj-1 --repository qits-ci-service"
                      + " --kind screenshot-baselines"),
          stale.output());
      assertTrue(stale.output().contains("src/__screenshots__/new.png"), stale.output());
      // The git diff of the tracked change, printed right after the status line (qits-2056): the
      // status alone says routes.json changed, the diff says how.
      assertTrue(stale.output().contains("-old-routes"), stale.output());
      assertTrue(stale.output().contains("+new-routes"), stale.output());
      assertFalse(stale.output().contains("diff truncated"), stale.output());
      assertEquals("ci report submit --exit-code 1\n", read(work, "qits-argv.txt"));
      // ...and the same kind and command as one tab-separated line for the hook's CLI (qits-1920).
      assertEquals(staleFile + "\n", read(work, "qits-stale-env.txt"));
      assertEquals(
          "screenshot-baselines\tqits release-request regenerate --project proj-1 --repository"
              + " qits-ci-service --kind screenshot-baselines\n",
          Files.readString(staleFile));
      deleteTree(checkout.resolve("src"));

      // A failing generator is a failed step with its own code, never a stale output.
      HookRun failed =
          runQaStep(
              scriptFile,
              checkout,
              path,
              with(with(base, "QITS_TEST_EXIT", "0"), "QITS_TEST_GEN_FAIL", "1"));
      assertEquals(4, failed.exit(), failed.output());
      assertTrue(failed.output().contains("generator failed (exit 4)"), failed.output());
      assertFalse(failed.output().contains("stale outputs"), failed.output());
      assertEquals("", Files.readString(staleFile), "each run starts the file empty");
      assertEquals("ci report submit --exit-code 4\n", read(work, "qits-argv.txt"));

      // A red script stays red, and the generator never runs.
      HookRun red = runQaStep(scriptFile, checkout, path, with(base, "QITS_TEST_EXIT", "3"));
      assertEquals(3, red.exit(), red.output());
      assertFalse(red.output().contains("generator-ran"), red.output());
      assertEquals("ci report submit --exit-code 3\n", read(work, "qits-argv.txt"));
    } finally {
      deleteTree(work);
    }
  }

  // --- the golden-master coverage check (qits-1940) ------------------------------------------------

  /** qits-ci-service's own declaration shape: the packaged recipe, golden masters at the default. */
  private static final String JAVA_SERVICE_WITH_GOLDEN_MASTERS =
      """
      archetype: java-service
      artifacts:
        - { type: docker, name: qits/qits-ci, sbom: .sbom/sbom.json }
      contracts:
        application: qits-ci
        golden-masters: { from: golden-masters/, packages: [maven] }
      userflows: qits-ci
      """;

  private String packagedJavaServiceQa(String declaration, boolean gate) throws IOException {
    return CiReleaseComposer.compose(REPO, slots(declaration), packaged("java-service"), null, gate)
        .releaseRequestDocument();
  }

  @Test
  public void theJavaServiceQaStepChecksGoldenMasterCoverageAfterTheOutputCheckReportOnly()
      throws IOException {
    String qa = packagedJavaServiceQa(JAVA_SERVICE_WITH_GOLDEN_MASTERS, false);
    // Golden masters at golden-masters/: the bare command, no --index and no --no-golden-masters.
    assertTrue(
        qa.contains(
            "  qits contracts coverage --out \"$QITS_CI_UNCOVERED_OPERATIONS\" ||"
                + " qits_coverage_exit=$?\n"),
        qa);
    assertTrue(qa.contains("export QITS_CI_UNCOVERED_OPERATIONS=/tmp/qits-uncovered-operations.tsv\n"), qa);
    assertTrue(qa.contains("qits_script_exit=$qits_step_exit\n"), qa);
    assertTrue(qa.contains("if [ \"$qits_script_exit\" -eq 0 ]; then\n"), qa);
    assertTrue(qa.contains("golden-master coverage is report-only (exit $qits_coverage_exit)"), qa);
    assertFalse(qa.contains("golden-master coverage failed"), qa);
    assertFalse(qa.contains("--index"), qa);
    assertFalse(qa.contains("--no-golden-masters"), qa);
    // After the declared script and the entity-diagram check, before the report hook — once, on the
    // one step that runs the suite (the recipe's last), and never on the image build before it.
    assertEquals(1, occurrences(qa, "qits contracts coverage"), qa);
    assertTrue(qa.indexOf("name: 'build and test'") < qa.indexOf("qits contracts coverage"), qa);
    assertTrue(qa.indexOf("qits_step_exit=$?") < qa.indexOf("qits_script_exit="), qa);
    assertTrue(qa.lastIndexOf("platform output check") < qa.indexOf("golden-master coverage check"), qa);
    assertTrue(qa.lastIndexOf("qits_stale=") < qa.indexOf("qits contracts coverage"), qa);
    assertTrue(qa.indexOf("qits contracts coverage") < qa.lastIndexOf("platform report hook"), qa);
    // The release half is a publish: it carries no coverage check.
    String release =
        CiReleaseComposer.compose(
                REPO, slots(JAVA_SERVICE_WITH_GOLDEN_MASTERS), packaged("java-service"), null, true)
            .releaseDocument();
    assertFalse(release.contains("contracts coverage"), release);
    assertFalse(release.contains("QITS_CI_UNCOVERED_OPERATIONS"), release);
  }

  @Test
  public void theGateModeFailsTheStepOnEveryNonZeroOutcomeThroughTheStepExit() throws IOException {
    String qa = packagedJavaServiceQa(JAVA_SERVICE_WITH_GOLDEN_MASTERS, true);
    assertTrue(qa.contains("    3) qits_coverage_failed=\"some operations have no golden master"), qa);
    assertTrue(qa.contains("    1) qits_coverage_failed=\"the exported OpenAPI or the golden-master"), qa);
    assertTrue(
        qa.contains("    2) qits_coverage_failed=\"the pinned qits CLI lacks 'qits contracts coverage'\""),
        qa);
    assertTrue(qa.contains("echo \"qits-ci: golden-master coverage failed: $qits_coverage_failed\""), qa);
    assertTrue(qa.contains("      qits_step_exit=1\n"), qa);
    assertFalse(qa.contains("report-only"), qa);
    // The mode is the only difference between the two compositions.
    String report = packagedJavaServiceQa(JAVA_SERVICE_WITH_GOLDEN_MASTERS, false);
    assertNotEquals(report, qa);
    assertEquals(
        report.substring(0, report.indexOf("# --- platform golden-master coverage check")),
        qa.substring(0, qa.indexOf("# --- platform golden-master coverage check")));
  }

  @Test
  public void noDeclaredGoldenMastersIsTheNoGoldenMastersFlag() throws IOException {
    // No contracts: section at all — the packaged declaration the goldens hold.
    String none =
        packagedJavaServiceQa(
            "archetype: java-service\nartifacts:\n  - { type: docker, name: qits/x, sbom: .sbom/sbom.json }\n",
            false);
    assertTrue(
        none.contains(
            "qits contracts coverage --out \"$QITS_CI_UNCOVERED_OPERATIONS\" --no-golden-masters ||"),
        none);
    // A contracts: section declaring only pacts.
    String pactsOnly =
        packagedJavaServiceQa(
            """
            archetype: java-service
            contracts:
              application: qits-x
              pacts:
                qits-projects-service: { packages: [maven] }
            """,
            false);
    assertTrue(pactsOnly.contains("--no-golden-masters ||"), pactsOnly);
  }

  @Test
  public void aGoldenMasterTreeDeclaredElsewhereIsTheIndexFlag() throws IOException {
    String qa =
        packagedJavaServiceQa(
            """
            archetype: java-service
            contracts:
              application: qits-x
              golden-masters: { from: contracts/gm/, packages: [maven] }
            """,
            false);
    assertTrue(
        qa.contains(
            "qits contracts coverage --out \"$QITS_CI_UNCOVERED_OPERATIONS\" --index"
                + " 'contracts/gm/index.json' ||"),
        qa);
    assertFalse(qa.contains("--no-golden-masters"), qa);
    // Spelled without the trailing slash, the default is still the default.
    String bare =
        packagedJavaServiceQa(
            """
            archetype: java-service
            contracts:
              application: qits-x
              golden-masters: { from: golden-masters, packages: [maven] }
            """,
            false);
    assertFalse(bare.contains("--index"), bare);
  }

  @Test
  public void noOtherArchetypeAndNoBespokeRepositoryChecksCoverage() throws IOException {
    for (String name :
        List.of("app", "cli", "go-library", "maven-library", "npm-library", "spa-frontend")) {
      String qa =
          CiReleaseComposer.compose(
                  REPO, slots("archetype: " + name + "\n"), packaged(name), null, true)
              .releaseRequestDocument();
      assertFalse(qa.contains("contracts coverage"), name + "\n" + qa);
      assertFalse(qa.contains("QITS_CI_UNCOVERED_OPERATIONS"), name + "\n" + qa);
    }
    String bespoke =
        CiReleaseComposer.compose(
                REPO,
                slots(
                    """
                    release-request:
                      - image: qits/build-images/maven-base:latest
                        script: ./mvnw -B verify
                    contracts:
                      application: qits-x
                      golden-masters: { from: golden-masters/, packages: [maven] }
                    """),
                null,
                null,
                true)
            .releaseRequestDocument();
    assertFalse(bespoke.contains("contracts coverage"), bespoke);
  }

  @Test
  public void aRepositorysOwnQaSlotKeepsTheCheckOnItsLastStepWithTheCli() {
    String qa =
        CiReleaseComposer.compose(
                REPO,
                slots(
                    """
                    archetype: java-service
                    release-request:
                      - image: qits/build-images/ci-base:latest
                        build: true
                        script: buildctl build
                      - image: qits/build-images/maven-base:latest
                        script: ./mvnw -q verify
                    """),
                archetype("java-service", JAVA_SERVICE),
                null,
                false)
            .releaseRequestDocument();
    assertEquals(1, occurrences(qa, "qits contracts coverage"), qa);
    int second = qa.indexOf("./mvnw -q verify");
    assertTrue(qa.indexOf("buildctl build\n") < second && second < qa.indexOf("qits contracts coverage"), qa);
    // The step declared no qits-cli: the check brings the CLI, after the first step's script.
    assertEquals(1, occurrences(qa, "this step's coverage check needs it"), qa);
    assertTrue(qa.indexOf("buildctl build\n") < qa.indexOf("this step's coverage check needs it"), qa);
  }

  /**
   * The coverage check, EXECUTED, with a stand-in CLI for every exit code it can give, in both
   * modes: report never moves the verdict and says so once when the check found something; gate
   * makes 3, 1 and 2 an exit 1 naming the outcome; a red script never reaches the check; and the
   * report hook is told the final code with {@code QITS_CI_UNCOVERED_OPERATIONS} inherited.
   */
  @Test
  public void theCoverageCheckReportsOrGatesAndTheHookStillRuns() throws Exception {
    String declaration =
        """
        archetype: java-service
        release-request:
          - image: alpine:3
            script: |
              echo declared-script-ran
              exit "$QITS_TEST_EXIT"
        contracts:
          application: qits-x
          golden-masters: { from: golden-masters/, packages: [maven] }
        """;
    Path work = Files.createTempDirectory("qa-coverage-check");
    try {
      Path checkout = Files.createDirectories(work.resolve("checkout"));
      Path uncovered = work.resolve("qits-uncovered-operations.tsv");
      String path = coverageStubPath(work);

      for (boolean gate : List.of(false, true)) {
        String document =
            CiReleaseComposer.compose(REPO, slots(declaration), null, Map.of(), null, gate)
                .releaseRequestDocument();
        Path scriptFile = work.resolve("step-" + gate + ".sh");
        Files.writeString(scriptFile, hermeticStepScript(document, work));
        for (int coverage : new int[] {0, 3, 1, 2, 127}) {
          String label = (gate ? "gate" : "report") + " exit " + coverage;
          HookRun run =
              runQaStep(
                  scriptFile,
                  checkout,
                  path,
                  Map.of("QITS_TEST_EXIT", "0", "QITS_TEST_COVERAGE", String.valueOf(coverage)));
          int expected = gate && coverage != 0 ? 1 : 0;
          assertEquals(expected, run.exit(), label + "\n" + run.output());
          assertTrue(run.output().contains("declared-script-ran"), label);
          assertEquals(
              "contracts coverage --out " + uncovered + "\n",
              read(work, "coverage-argv.txt"),
              label);
          assertEquals("ci report submit --exit-code " + expected + "\n", read(work, "qits-argv.txt"), label);
          assertEquals(uncovered + "\n", read(work, "qits-uncovered-env.txt"), label);
          String out = run.output();
          if (coverage == 0) {
            assertFalse(out.contains("report-only"), label + "\n" + out);
            assertFalse(out.contains("coverage failed"), label + "\n" + out);
            assertEquals("", Files.readString(uncovered), label);
          } else if (!gate) {
            assertEquals(1, occurrences(out, "golden-master coverage is report-only (exit " + coverage + ")"), label + "\n" + out);
            assertFalse(out.contains("coverage failed"), label + "\n" + out);
          } else {
            String why =
                switch (coverage) {
                  case 3 -> "some operations have no golden master";
                  case 1 -> "the exported OpenAPI or the golden-master index is missing or malformed";
                  case 2 -> "the pinned qits CLI lacks 'qits contracts coverage'";
                  default -> "the check could not run (exit 127)";
                };
            assertTrue(out.contains("qits-ci: golden-master coverage failed: " + why), label + "\n" + out);
          }
          if (coverage == 3) {
            assertTrue(out.contains("uncovered: qits-x GET /x"), label + "\n" + out);
            assertEquals("qits-x\tGET\t/x\n", Files.readString(uncovered), label);
          } else if (coverage != 0) {
            assertFalse(Files.exists(uncovered), label + ": a file of an earlier run is removed first");
          }
        }
        // A red script stays red with its own code, and the check never runs.
        Files.deleteIfExists(work.resolve("coverage-argv.txt"));
        HookRun red =
            runQaStep(scriptFile, checkout, path, Map.of("QITS_TEST_EXIT", "5", "QITS_TEST_COVERAGE", "3"));
        assertEquals(5, red.exit(), red.output());
        assertFalse(Files.exists(work.resolve("coverage-argv.txt")), red.output());
        assertFalse(red.output().contains("checking golden-master coverage"), red.output());
        assertEquals("ci report submit --exit-code 5\n", read(work, "qits-argv.txt"));
      }
    } finally {
      deleteTree(work);
    }
  }

  /**
   * A pacts-only {@code java-service} — qits-agents-daemon's shape (qits-2602) — EXECUTED: without
   * golden masters and without {@code docs/openapi.yml} it serves nothing to cover, so the check is
   * not applicable in either mode — one line, no CLI call, no uncovered file, the step's code
   * untouched and the hook told it. With the document present it is the check as before, with
   * {@code --no-golden-masters}: an HTTP service that records no golden masters is still gated.
   */
  @Test
  public void withoutGoldenMastersOrAnOpenApiTheCheckIsNotApplicable() throws Exception {
    String declaration =
        """
        archetype: java-service
        release-request:
          - image: alpine:3
            script: |
              echo declared-script-ran
              exit "$QITS_TEST_EXIT"
        contracts:
          application: qits-x
          pacts:
            qits-projects-service: { packages: [maven] }
        """;
    String notApplicable =
        "qits-ci: golden-master coverage not applicable: no golden masters declared and no exported"
            + " OpenAPI at docs/openapi.yml";
    Path work = Files.createTempDirectory("qa-coverage-not-applicable");
    try {
      Path checkout = Files.createDirectories(work.resolve("checkout"));
      Path uncovered = work.resolve("qits-uncovered-operations.tsv");
      Path argv = work.resolve("coverage-argv.txt");
      String path = coverageStubPath(work);
      for (boolean gate : List.of(false, true)) {
        String mode = gate ? "gate" : "report";
        String document =
            CiReleaseComposer.compose(REPO, slots(declaration), null, Map.of(), null, gate)
                .releaseRequestDocument();
        Path scriptFile = work.resolve("step-" + gate + ".sh");
        Files.writeString(scriptFile, hermeticStepScript(document, work));

        // (a) No docs/openapi.yml: not applicable, whatever the CLI would have said.
        Files.deleteIfExists(checkout.resolve("docs/openapi.yml"));
        Files.deleteIfExists(argv);
        Files.writeString(uncovered, "left by an earlier attempt\n");
        HookRun green =
            runQaStep(scriptFile, checkout, path, Map.of("QITS_TEST_EXIT", "0", "QITS_TEST_COVERAGE", "1"));
        assertEquals(0, green.exit(), mode + "\n" + green.output());
        assertTrue(green.output().contains("declared-script-ran"), mode);
        assertEquals(1, occurrences(green.output(), notApplicable), mode + "\n" + green.output());
        assertFalse(green.output().contains("checking golden-master coverage"), mode + "\n" + green.output());
        assertFalse(green.output().contains("coverage failed"), mode + "\n" + green.output());
        assertFalse(green.output().contains("report-only"), mode + "\n" + green.output());
        assertFalse(Files.exists(argv), mode + ": the coverage CLI is never called");
        assertFalse(Files.exists(uncovered), mode + ": nothing to report, so no uncovered file");
        assertEquals("ci report submit --exit-code 0\n", read(work, "qits-argv.txt"), mode);
        assertEquals(uncovered + "\n", read(work, "qits-uncovered-env.txt"), mode);

        // A red script stays red with its own code and never reaches the check at all.
        HookRun red =
            runQaStep(scriptFile, checkout, path, Map.of("QITS_TEST_EXIT", "5", "QITS_TEST_COVERAGE", "1"));
        assertEquals(5, red.exit(), mode + "\n" + red.output());
        assertFalse(red.output().contains(notApplicable), mode + "\n" + red.output());
        assertFalse(Files.exists(argv), mode + "\n" + red.output());
        assertEquals("ci report submit --exit-code 5\n", read(work, "qits-argv.txt"), mode);

        // (b) docs/openapi.yml exported: checked as before, with --no-golden-masters.
        Files.createDirectories(checkout.resolve("docs"));
        Files.writeString(checkout.resolve("docs/openapi.yml"), "openapi: 3.0.3\n");
        for (int coverage : new int[] {1, 3}) {
          String label = mode + " with openapi, exit " + coverage;
          int expected = gate ? 1 : 0;
          HookRun run =
              runQaStep(
                  scriptFile,
                  checkout,
                  path,
                  Map.of("QITS_TEST_EXIT", "0", "QITS_TEST_COVERAGE", String.valueOf(coverage)));
          assertEquals(expected, run.exit(), label + "\n" + run.output());
          assertEquals(
              "contracts coverage --out " + uncovered + " --no-golden-masters\n",
              read(work, "coverage-argv.txt"),
              label);
          assertFalse(run.output().contains(notApplicable), label + "\n" + run.output());
          assertTrue(run.output().contains("checking golden-master coverage"), label + "\n" + run.output());
          assertEquals(gate, run.output().contains("qits-ci: golden-master coverage failed: "), label + "\n" + run.output());
          assertEquals(
              "ci report submit --exit-code " + expected + "\n", read(work, "qits-argv.txt"), label);
        }
      }
    } finally {
      deleteTree(work);
    }
  }

  /**
   * A {@code PATH} whose {@code curl} "downloads" a stand-in qits CLI (qits-1940): {@code qits
   * contracts ...} records its argv in {@code coverage-argv.txt}, writes the {@code --out} file per
   * {@code QITS_TEST_COVERAGE} (empty for 0, one uncovered operation for 3) and exits with it;
   * anything else is the report hook's call, recorded in {@code qits-argv.txt} with the uncovered
   * file it inherited in {@code qits-uncovered-env.txt}.
   */
  private static String coverageStubPath(Path work) throws IOException {
    Files.writeString(
        work.resolve("stub-qits"),
        "#!/bin/sh\n"
            + "if [ \"$1\" = contracts ]; then\n"
            + "  printf '%s\\n' \"$*\" > '" + work.resolve("coverage-argv.txt") + "'\n"
            + "  out=; prev=\n"
            + "  for a in \"$@\"; do if [ \"$prev\" = --out ]; then out=$a; fi; prev=$a; done\n"
            + "  case \"$QITS_TEST_COVERAGE\" in\n"
            + "    0) : > \"$out\" ;;\n"
            + "    3) echo 'uncovered: qits-x GET /x'; printf 'qits-x\\tGET\\t/x\\n' > \"$out\" ;;\n"
            + "  esac\n"
            + "  exit \"$QITS_TEST_COVERAGE\"\n"
            + "fi\n"
            + "printf '%s\\n' \"$*\" > '" + work.resolve("qits-argv.txt") + "'\n"
            + "printf '%s\\n' \"${QITS_CI_UNCOVERED_OPERATIONS:-unset}\" > '"
            + work.resolve("qits-uncovered-env.txt") + "'\n");
    Path bin = Files.createDirectories(work.resolve("bin"));
    Path curl = bin.resolve("curl");
    Files.writeString(
        curl,
        "#!/bin/sh\n"
            + "prev=\n"
            + "for a in \"$@\"; do\n"
            + "  if [ \"$prev\" = \"-o\" ]; then cp '" + work.resolve("stub-qits") + "' \"$a\"; fi\n"
            + "  prev=\"$a\"\n"
            + "done\n");
    assertTrue(curl.toFile().setExecutable(true));
    return bin + ":" + System.getenv("PATH");
  }

  private static Map<String, String> with(Map<String, String> base, String key, String value) {
    Map<String, String> out = new java.util.HashMap<>(base);
    out.put(key, value);
    return out;
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    }
  }

  private record HookRun(int exit, String output) {}

  /** Runs a composed step script the way the daemon would, with the platform's step environment. */
  private static HookRun runQaStep(
      Path scriptFile, Path checkout, String path, Map<String, String> overrides) throws Exception {
    ProcessBuilder pb =
        new ProcessBuilder("/bin/sh", scriptFile.toString())
            .directory(checkout.toFile())
            .redirectErrorStream(true);
    Map<String, String> env = pb.environment();
    env.clear();
    env.put("PATH", path);
    env.put("QITS_DOMAIN", "example.invalid");
    env.put("QITS_ARTIFACTS_CLI_PACKAGE", "qits-platform-access-cli");
    env.put("QITS_ARTIFACTS_CLI_VERSION", "2026.1006.1");
    env.put("QITS_TOKEN", "the-run-token");
    env.put("QITS_CI_RUN_ID", "run-1");
    env.put("QITS_CI_STEP_INDEX", "0");
    env.put("QITS_PUBLISH_TOKEN_COMMAND", "/tmp/qits-publish-token");
    overrides.forEach(
        (key, value) -> {
          if (value == null) {
            env.remove(key);
          } else {
            env.put(key, value);
          }
        });
    Process process = pb.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    return new HookRun(process.waitFor(), output);
  }

  /** A composed document's one step script, as a plain shell script. */
  private static String stepScript(String document) {
    int begin = document.indexOf("script: |\n");
    assertTrue(begin >= 0, document);
    assertEquals(-1, document.indexOf("script: |\n", begin + 1), "one step expected");
    StringBuilder out = new StringBuilder();
    for (String line : document.substring(begin + "script: |\n".length()).split("\n", -1)) {
      out.append(line.length() >= 6 ? line.substring(6) : line).append('\n');
    }
    return out.toString();
  }

  /**
   * {@link #stepScript(String)}, with every fixed host path moved under {@code work} — the same
   * rewrite {@code CiAutomationComposerTest.hermetic()} and {@code QitsCliPinIT} apply to their own
   * copies of a composed script. {@code "/tmp/"} alone misses the qits CLI cache (qits-2101): {@link
   * CiReleaseComposer#CLI_CACHE_DIR} is {@code /caches/ci-daemon}, not under {@code /tmp}, and a QA
   * step running this very suite may have that volume mounted and writable — a stub CLI cached there
   * under a fake version becomes every later step's CLI on that target. Moving it to a path under
   * {@code work} that this method never creates turns the cache off instead.
   */
  private static String hermeticStepScript(String document, Path work) {
    return stepScript(document)
        .replace("/tmp/", work + "/")
        .replace(CiReleaseComposer.CLI_CACHE_DIR, work.resolve("no-cli-cache").toString());
  }

  private static String read(Path work, String name) throws IOException {
    return Files.readString(work.resolve(name));
  }

  private static Path which(String tool) {
    for (String dir : System.getenv("PATH").split(":")) {
      Path candidate = Path.of(dir, tool);
      if (Files.isExecutable(candidate)) {
        return candidate;
      }
    }
    throw new IllegalStateException(tool + " is not on PATH");
  }

  // --- goldens -------------------------------------------------------------------------------------

  // --- Go (epic qits-3101) -----------------------------------------------------------------------

  @Test
  public void everyComposedStepChecksItsGoModuleOriginsBeforeItsDeclaredScript() {
    // After the migration check, before the declared script, once, in every step of both phases.
    int steps = 0;
    for (String document : everyShapeOfDocument()) {
      for (CiPipeline.CiStepDecl step :
          new CiEventTriggerParser()
              .parse(CiReleaseSlotParser.CONFIG_PATH, document)
              .pipeline()
              .steps()) {
        String script = step.script();
        steps++;
        int migration = script.indexOf("\nsh " + CiReleaseComposer.MIGRATION_CHECK + "\n");
        int written = script.indexOf("cat > " + CiReleaseComposer.GO_MODULE_CHECK + " <<'");
        int run = script.indexOf("\nsh " + CiReleaseComposer.GO_MODULE_CHECK + "\n");
        int declared = script.indexOf("# --- the declared step");
        assertTrue(migration >= 0 && migration < written, "after the migration check:\n" + script);
        assertTrue(written < run, "the check is written, then run:\n" + script);
        assertTrue(run < declared, "the check runs before the declared script:\n" + script);
        assertEquals(1, occurrences(script, "\nsh " + CiReleaseComposer.GO_MODULE_CHECK + "\n"));
        assertTrue(script.contains(CiReleaseComposer.goModuleOriginCheck()), script);
      }
    }
    assertEquals(6, steps, "every step of every document was looked at");
  }

  /** Runs the prelude's Go module check under {@code sh} in {@code tree}, with only {@code env}. */
  private static Map.Entry<Integer, String> runGoCheck(Path tree, Map<String, String> env)
      throws Exception {
    Path check = tree.resolveSibling(tree.getFileName() + "-go.sh");
    Files.writeString(check, CiReleaseComposer.goModuleOriginCheck(), StandardCharsets.UTF_8);
    ProcessBuilder builder =
        new ProcessBuilder("sh", check.toString()).directory(tree.toFile()).redirectErrorStream(true);
    builder.environment().clear();
    builder.environment().put("PATH", System.getenv("PATH"));
    builder.environment().put("QITS_DOMAIN", "example.org");
    // go reads its user config under HOME; a fresh one, so only what a test sets is there.
    builder.environment().put("HOME", tree.getParent().toString());
    builder.environment().putAll(env);
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    process.waitFor();
    return Map.entry(process.exitValue(), output);
  }

  /**
   * The check reads every Go file through the go command, which the ci-slot image carries. A host
   * without Go skips the tests that need it rather than failing them on a missing tool.
   */
  private static void assumeGo() {
    boolean present;
    try {
      present = new ProcessBuilder("go", "version").start().waitFor() == 0;
    } catch (Exception e) {
      present = false;
    }
    assumeTrue(present, "no go command on this host");
  }

  private static void write(Path tree, String file, String content) throws IOException {
    Path path = tree.resolve(file);
    Files.createDirectories(path.getParent());
    Files.writeString(path, content, StandardCharsets.UTF_8);
  }

  @Test
  public void theGoCheckSaysNothingInATreeWithNoGoModule(@org.junit.jupiter.api.io.TempDir Path work)
      throws Exception {
    Path tree = Files.createDirectories(work.resolve("tree"));
    write(tree, "pom.xml", "<project/>\n");
    // A dependency's own module is not this tree's.
    write(tree, "vendor/example.com/x/go.mod", "module example.com/x\nreplace a => /etc\n");

    Map.Entry<Integer, String> result = runGoCheck(tree, Map.of("GOSUMDB", "off"));

    assertEquals(0, result.getKey(), result.getValue());
    assertEquals("", result.getValue());
  }

  @Test
  public void theGoCheckPassesReplacesInsideTheCheckoutAndTheInternalChecksumException(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    assumeGo();
    Path tree = Files.createDirectories(work.resolve("tree"));
    write(
        tree,
        "go.mod",
        """
        module qits.example.org/qits-thing-goservice

        go 1.25

        require qits.example.org/qits-integrations-golib v0.20261204.81632

        replace qits.example.org/qits-thing-goservice/tools => ./tools // a local module
        replace (
        	github.com/a/b v1.0.0 => github.com/c/b v1.0.1
        	github.com/d/e => "./tools"
        )
        """);
    write(tree, "tools/go.mod", "module qits.example.org/qits-thing-goservice/tools\n");
    write(tree, "go.work", "go 1.25\n\nuse (\n\t.\n\t./tools\n)\n");

    Map.Entry<Integer, String> result =
        runGoCheck(
            tree,
            Map.of(
                "GONOSUMDB", "qits.example.org",
                "GOPRIVATE", "qits.example.org/*",
                "GOFLAGS", "-mod=readonly"));

    assertEquals(0, result.getKey(), result.getValue());
    assertEquals("qits-ci: Go module origins checked (3 files)\n", result.getValue());
  }

  @Test
  public void theGoCheckRefusesADirectoryOutsideTheCheckoutNamingEach(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    assumeGo();
    Path tree = Files.createDirectories(work.resolve("tree"));
    Files.createDirectories(work.resolve("outside"));
    write(
        tree,
        "svc/go.mod",
        """
        module qits.example.org/svc

        replace github.com/a/b => ../../outside
        replace (
        	github.com/c/d => /usr/lib/go
        	github.com/e/f v1.2.3 => ./missing
        )
        """);
    write(tree, "go.work", "use ../outside\n");
    Files.createSymbolicLink(tree.resolve("svc/escape"), work.resolve("outside"));
    write(tree, "svc/go.work", "use ./escape\n");

    Map.Entry<Integer, String> result = runGoCheck(tree, Map.of());

    String output = result.getValue();
    assertEquals(1, result.getKey(), output);
    String outside = work.resolve("outside").toRealPath().toString();
    assertTrue(
        output.contains(
            "qits-ci: ./svc/go.mod: replace ../../outside leaves the checkout (" + outside + ")\n"),
        output);
    assertTrue(
        output.contains(
            "qits-ci: ./svc/go.mod: replace /usr/lib/go is an absolute path, which builds whatever"
                + " sits there on the machine\n"),
        output);
    assertTrue(
        output.contains(
            "qits-ci: ./svc/go.mod: replace ./missing names no directory in this checkout\n"),
        output);
    assertTrue(
        output.contains("qits-ci: ./go.work: use ../outside leaves the checkout (" + outside + ")\n"),
        output);
    assertTrue(
        output.contains("qits-ci: ./svc/go.work: use ./escape leaves the checkout (" + outside + ")\n"),
        output);
  }

  @Test
  public void theGoCheckRefusesAnEnvironmentThatSkipsTheChecksOrTls(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    assumeGo();
    Path tree = Files.createDirectories(work.resolve("tree"));
    write(tree, "go.mod", "module qits.example.org/x\n");

    Map.Entry<Integer, String> result =
        runGoCheck(
            tree,
            Map.of(
                "GOFLAGS", "-tags=x -insecure -mod=mod",
                "GOINSECURE", "*",
                "GONOSUMCHECK", "1",
                "GOSUMDB", "off",
                "GONOSUMDB", "qits.example.org,github.com/evil",
                "GONOPROXY", "qits.example.org.evil.com"));

    String output = result.getValue();
    assertEquals(1, result.getKey(), output);
    for (String line :
        List.of(
            "qits-ci: GOFLAGS carries -insecure, which fetches modules without TLS\n",
            "qits-ci: GOFLAGS carries -mod=mod, which rewrites go.mod and go.sum during the build;"
                + " no lockfile is rewritten on this platform\n",
            "qits-ci: GOINSECURE is set (*); every module is fetched over TLS and checked\n",
            "qits-ci: GONOSUMCHECK is set (1); every module is fetched over TLS and checked\n",
            "qits-ci: GOSUMDB names 'off'; only sum.golang.org checks the modules here\n",
            "qits-ci: GONOSUMDB names github.com/evil; only the platform's own modules"
                + " (qits.example.org) skip the checksum database\n",
            "qits-ci: GONOPROXY names qits.example.org.evil.com; only the platform's own modules"
                + " (qits.example.org) skip the checksum database\n")) {
      assertTrue(output.contains(line), line + "\n---\n" + output);
    }
    assertFalse(output.contains("GONOSUMDB names qits.example.org;"), output);
  }

  @Test
  public void theGoCheckReadsAQuotedPathAsGoDoesAndCommentMarksInsideItAreNoComment(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    // Security review: a line parser that cut at `//` read `"../../outside//x"` as `"../..` and
    // lost the escape. go reads the whole quoted string, and so does the check now.
    assumeGo();
    Path tree = Files.createDirectories(work.resolve("tree"));
    Files.createDirectories(work.resolve("outside/x"));
    write(
        tree,
        "go.mod",
        """
        module qits.example.org/x

        replace github.com/a/b => "../outside//x" // looks like a comment
        replace github.com/c/d => "./in//side"
        """);
    Files.createDirectories(tree.resolve("in/side"));
    write(tree, "go.work", "use \"../outside//x\"\n");

    Map.Entry<Integer, String> result = runGoCheck(tree, Map.of());

    String output = result.getValue();
    assertEquals(1, result.getKey(), output);
    String outside = work.resolve("outside/x").toRealPath().toString();
    assertTrue(
        output.contains(
            "qits-ci: ./go.mod: replace ../outside//x leaves the checkout (" + outside + ")\n"),
        output);
    assertTrue(
        output.contains(
            "qits-ci: ./go.work: use ../outside//x leaves the checkout (" + outside + ")\n"),
        output);
    assertFalse(output.contains("./in//side"), output);
  }

  @Test
  public void theGoCheckReadsGoflagsInEverySpellingGoAccepts(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    // Security review: --insecure, -modfile=x and `-mod mod` are the same flags to go.
    assumeGo();
    Path tree = Files.createDirectories(work.resolve("tree"));
    write(tree, "go.mod", "module qits.example.org/x\n");
    for (Map.Entry<String, String> spelling :
        Map.of(
                "--insecure", "qits-ci: GOFLAGS carries -insecure, which fetches modules without TLS\n",
                "-insecure=true",
                    "qits-ci: GOFLAGS carries -insecure=true, which fetches modules without TLS\n",
                "-modfile=x",
                    "qits-ci: GOFLAGS carries -modfile=x, which builds from a go.mod other than the"
                        + " committed one\n",
                "--modfile=other.mod",
                    "qits-ci: GOFLAGS carries -modfile=other.mod, which builds from a go.mod other"
                        + " than the committed one\n",
                "-mod mod",
                    "qits-ci: GOFLAGS carries -mod=mod, which rewrites go.mod and go.sum during the"
                        + " build; no lockfile is rewritten on this platform\n",
                "-tags=a --mod=mod",
                    "qits-ci: GOFLAGS carries -mod=mod, which rewrites go.mod and go.sum during the"
                        + " build; no lockfile is rewritten on this platform\n")
            .entrySet()) {
      Map.Entry<Integer, String> result = runGoCheck(tree, Map.of("GOFLAGS", spelling.getKey()));
      assertEquals(1, result.getKey(), spelling.getKey() + "\n" + result.getValue());
      assertTrue(
          result.getValue().contains(spelling.getValue()),
          spelling.getKey() + "\n" + result.getValue());
    }
    for (String harmless : List.of("-mod=readonly", "-mod vendor", "--tags=x -trimpath")) {
      Map.Entry<Integer, String> result = runGoCheck(tree, Map.of("GOFLAGS", harmless));
      assertEquals(0, result.getKey(), harmless + "\n" + result.getValue());
    }
  }

  @Test
  public void theGoCheckReadsTheEnvironmentFromGosOwnEnvFileToo(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    // `go env -w` writes a file the process environment never shows; go env reads it.
    assumeGo();
    Path tree = Files.createDirectories(work.resolve("tree"));
    write(tree, "go.mod", "module qits.example.org/x\n");
    Path goenv = work.resolve("goenv");
    Files.writeString(goenv, "GOFLAGS=-insecure\nGOSUMDB=off\nGOPROXY=http://proxy.example\n");

    Map.Entry<Integer, String> result = runGoCheck(tree, Map.of("GOENV", goenv.toString()));

    String output = result.getValue();
    assertEquals(1, result.getKey(), output);
    assertTrue(
        output.contains("qits-ci: GOFLAGS carries -insecure, which fetches modules without TLS\n"),
        output);
    assertTrue(
        output.contains("qits-ci: GOSUMDB names 'off'; only sum.golang.org checks the modules here\n"),
        output);
    assertTrue(
        output.contains(
            "qits-ci: GOPROXY names http://proxy.example; an entry is an https:// address, direct"
                + " or off\n"),
        output);
  }

  /** Whether the Go check passes {@code tree} with {@code env}; asserts the refusal line when not. */
  private static void goCheck(Path tree, Map<String, String> env, String refusal) throws Exception {
    Map.Entry<Integer, String> result = runGoCheck(tree, env);
    if (refusal == null) {
      assertEquals(0, result.getKey(), env + "\n" + result.getValue());
    } else {
      assertEquals(1, result.getKey(), env + "\n" + result.getValue());
      assertTrue(result.getValue().contains(refusal), env + "\n" + result.getValue());
    }
  }

  @Test
  public void theGoCheckAllowsOnlyHttpsDirectAndOffInGoproxyInAnyCase(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    assumeGo();
    Path tree = Files.createDirectories(work.resolve("tree"));
    write(tree, "go.mod", "module qits.example.org/x\n");
    for (String bad : List.of("HTTP://proxy.example", "file:///tmp/mods", "proxy.example")) {
      goCheck(
          tree,
          Map.of("GOPROXY", "https://proxy.golang.org," + bad),
          "qits-ci: GOPROXY names " + bad + "; an entry is an https:// address, direct or off\n");
    }
    goCheck(tree, Map.of("GOPROXY", "HTTPS://mirror.qits.example.org/go,DIRECT|off"), null);
  }

  /** The node mirror's two Go entries as the runner routes a CI lease to them (qits-3308). */
  private static final String NODE_HOSTED = "http://172.31.0.1:47380/artifacts/registry/artifacts/go/go";

  private static final String NODE_CACHE = "http://172.31.0.1:47380/artifacts/mirror/mirror/go/golang";

  private static final String NODE_GOPROXY = NODE_HOSTED + "," + NODE_CACHE + ",off";

  @Test
  public void theGoCheckAcceptsExactlyTheNodeMirrorTheRunnerRoutedTheLeaseTo(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    assumeGo();
    Path tree = Files.createDirectories(work.resolve("tree"));
    write(tree, "go.mod", "module qits.example.org/x\n");
    // The runner's override: GOPROXY and QITS_NODE_GOPROXY both the node's value.
    goCheck(tree, Map.of("GOPROXY", NODE_GOPROXY, "QITS_NODE_GOPROXY", NODE_GOPROXY), null);
    // One routed entry among https ones, and either separator, still passes.
    goCheck(
        tree,
        Map.of(
            "GOPROXY",
            NODE_CACHE + "|https://mirror.qits.example.org/mirror/go/golang,off",
            "QITS_NODE_GOPROXY",
            NODE_GOPROXY),
        null);
  }

  @Test
  public void theGoCheckRefusesEveryOtherPlainHttpEntryOnARoutedLease(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    assumeGo();
    Path tree = Files.createDirectories(work.resolve("tree"));
    write(tree, "go.mod", "module qits.example.org/x\n");
    for (String bad :
        List.of(
            "http://172.31.0.1:47380/artifacts/registry/artifacts/go/other",
            "http://172.31.0.2:47380/artifacts/registry/artifacts/go/go",
            "http://172.31.0.1:47381/artifacts/mirror/mirror/go/golang",
            NODE_CACHE + "/",
            "HTTP://172.31.0.1:47380/artifacts/mirror/mirror/go/golang",
            "http://proxy.example")) {
      goCheck(
          tree,
          Map.of("GOPROXY", NODE_HOSTED + "," + bad + ",off", "QITS_NODE_GOPROXY", NODE_GOPROXY),
          "qits-ci: GOPROXY names "
              + bad
              + "; an entry is an https:// address, direct, off or this lease's node mirror\n");
    }
  }

  @Test
  public void theGoCheckRefusesTheNodeMirrorOnALeaseTheRunnerDidNotRoute(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    assumeGo();
    Path tree = Files.createDirectories(work.resolve("tree"));
    write(tree, "go.mod", "module qits.example.org/x\n");
    goCheck(
        tree,
        Map.of("GOPROXY", NODE_GOPROXY),
        "qits-ci: GOPROXY names " + NODE_HOSTED + "; an entry is an https:// address, direct or off\n");
  }

  @Test
  public void theGoCheckRefusesAQitsNodeGoproxyThatIsNoNodeMirrorAddress(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    // A QITS_NODE_GOPROXY of any other shape opens nothing: it is refused itself, so it cannot
    // widen what GOPROXY may name.
    assumeGo();
    Path tree = Files.createDirectories(work.resolve("tree"));
    write(tree, "go.mod", "module qits.example.org/x\n");
    for (String bad :
        List.of(
            "http://proxy.example/artifacts/registry/go",
            "http://172.31.0.1:47380/elsewhere/go",
            "https://172.31.0.1:47380/artifacts/registry/go",
            "direct",
            "http://172.31.0.1:47380/artifacts/registry/go?x=1",
            "http://user@172.31.0.1:47380/artifacts/registry/go")) {
      goCheck(
          tree,
          Map.of("GOPROXY", bad + ",off", "QITS_NODE_GOPROXY", bad + ",off"),
          "qits-ci: QITS_NODE_GOPROXY names " + bad + ", which is no node mirror address\n");
    }
    goCheck(
        tree,
        Map.of("GOPROXY", NODE_GOPROXY, "QITS_NODE_GOPROXY", NODE_HOSTED + "\n" + NODE_CACHE),
        "qits-ci: QITS_NODE_GOPROXY spans several lines, so it names no node mirror\n");
  }

  @Test
  public void theGoCheckAllowsOnlyGosOwnChecksumDatabaseOptionallyThroughThePlatform(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    assumeGo();
    Path tree = Files.createDirectories(work.resolve("tree"));
    write(tree, "go.mod", "module qits.example.org/x\n");
    String key = "sum.golang.org+033de0ae+Ac4zctda0e5eza+HJyk9SxEdh+s3Ux18htTTAD8OuAn8";
    for (String good :
        List.of(
            "sum.golang.org",
            "sum.golang.org https://mirror.qits.example.org/sumdb/sum.golang.org",
            key + " https://QITS.example.org")) {
      goCheck(tree, Map.of("GOSUMDB", good), null);
    }
    for (String badName : List.of("off", "sum.evil.example+abc", "sum.golang.org+deadbeef+AAAA")) {
      goCheck(
          tree,
          Map.of("GOSUMDB", badName),
          "qits-ci: GOSUMDB names '" + badName + "'; only sum.golang.org checks the modules here\n");
    }
    for (String badUrl :
        List.of(
            "http://mirror.qits.example.org",
            "https://evil.example/qits.example.org",
            "https://evilqits.example.org",
            "https://user@mirror.qits.example.org")) {
      goCheck(
          tree,
          Map.of("GOSUMDB", "sum.golang.org " + badUrl),
          "qits-ci: GOSUMDB reaches sum.golang.org through '" + badUrl + "'; only an https address"
              + " under qits.example.org may stand in for it\n");
    }
  }

  @Test
  public void theGoCheckAllowsGoworkOnlyOffOrAGoWorkItReadsInTheCheckout(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    assumeGo();
    Path tree = Files.createDirectories(work.resolve("tree"));
    write(tree, "go.mod", "module qits.example.org/x\n");
    write(tree, "svc/go.work", "go 1.25\n\nuse ..\n");
    write(work, "elsewhere/go.work", "go 1.25\n");
    goCheck(tree, Map.of("GOWORK", "off"), null);
    goCheck(tree, Map.of("GOWORK", tree.resolve("svc/go.work").toString()), null);
    String elsewhere = work.resolve("elsewhere/go.work").toString();
    goCheck(
        tree,
        Map.of("GOWORK", elsewhere),
        "qits-ci: GOWORK names " + elsewhere + ", outside this checkout\n");
    String mod = tree.resolve("go.mod").toString();
    goCheck(tree, Map.of("GOWORK", mod), "qits-ci: GOWORK names " + mod + ", which is no go.work file\n");
    // A go.work this check does not read: under vendor/, which it prunes.
    write(tree, "vendor/go.work", "go 1.25\n");
    String vendored = tree.resolve("vendor/go.work").toString();
    goCheck(
        tree,
        Map.of("GOWORK", vendored),
        "qits-ci: GOWORK names " + vendored + ", which is no go.work file this check reads\n");
  }

  @Test
  public void theGoCheckRefusesGoFilesOnPathsThatWouldSplitOrExpandInTheShell(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    // Security review: a name with `*`, a space, a newline or a non-UTF-8 byte could split or
    // expand in the shell and hide the real go.mod. Each is refused, shown with ? per other byte.
    // The directory is made by printf, so the name's bytes are exactly these whatever Java's
    // file name encoding is.
    Map<String, String> shown =
        Map.of(
            "*", "./?/go.mod",
            "a b", "./a?b/go.mod",
            "x\\ny", "./x?y/go.mod",
            "d\\377", "./d?/go.mod");
    int at = 0;
    for (Map.Entry<String, String> name : shown.entrySet()) {
      Path tree = Files.createDirectories(work.resolve("tree" + at++));
      write(tree, "go.mod", "module qits.example.org/x\n");
      Process mkdir =
          new ProcessBuilder(
                  "sh",
                  "-c",
                  "d=$(printf '" + name.getKey() + "_'); d=${d%_}; mkdir \"$d\" &&"
                      + " printf 'module qits.example.org/x/y\\nreplace a => /etc\\n' > \"$d/go.mod\"")
              .directory(tree.toFile())
              .redirectErrorStream(true)
              .start();
      assertEquals(0, mkdir.waitFor(), new String(mkdir.getInputStream().readAllBytes()));

      Map.Entry<Integer, String> result = runGoCheck(tree, Map.of("LANG", "en_US.UTF-8"));

      String output = result.getValue();
      assertEquals(1, result.getKey(), name.getKey() + "\n" + output);
      assertTrue(
          output.startsWith(
              "qits-ci: these Go files sit on paths with bytes outside A-Z a-z 0-9 . _ / @ + -,"
                  + " which this check does not read; rename the directories:\n"),
          output);
      assertTrue(output.contains("  " + name.getValue() + "\n"), name.getKey() + "\n" + output);
      assertFalse(output.contains("origins checked"), output);
    }
  }

  @Test
  public void theMigrationCheckReadsAGoRepositorysMigrationsDirectory(
      @org.junit.jupiter.api.io.TempDir Path work) throws Exception {
    // The golib migrator applies Flyway-named files (qits-3125); a Go tree keeps them in migrations/.
    Path tree = Files.createDirectories(work.resolve("tree"));
    touch(tree, "internal/db/migrations/V1__a.sql", "internal/db/migrations/V01__b.sql");

    Map.Entry<Integer, String> result = runMigrationCheck(tree, Map.of());

    assertEquals(1, result.getKey(), result.getValue());
    assertTrue(
        result.getValue().contains(
            "qits-ci: internal/db/migrations has more than one migration with version 1:"),
        result.getValue());
  }

  @Test
  public void theGoServiceQaStepChecksGoldenMasterCoverage() throws IOException {
    String qa =
        CiReleaseComposer.compose(
                REPO,
                slots(
                    """
                    archetype: go-service
                    artifacts:
                      - { type: docker, name: qits/qits-x, sbom: .sbom/sbom.json }
                    """),
                packaged("go-service"),
                null,
                true)
            .releaseRequestDocument();
    assertTrue(
        qa.contains(
            "qits contracts coverage --out \"$QITS_CI_UNCOVERED_OPERATIONS\" --no-golden-masters"),
        qa);
    assertTrue(qa.contains("golden-master coverage failed"), "the gate is on:\n" + qa);
    assertTrue(qa.contains("QITS_CI_UNCOVERED_OPERATIONS"), qa);
  }

  @Test
  public void theGoServiceQaStepChecksEverySqlcConfigForStaleCode() throws IOException {
    // qits-3131: sqlc on pgx; stale generated code fails QA, naming the fix.
    CiReleaseSlots recipe = packaged("go-service");
    String script = recipe.releaseRequest().steps().getLast().script();
    assertTrue(script.contains("-name sqlc.yaml -o -name sqlc.yml"), script);
    assertTrue(script.contains("-o -name sqlc.json"), script);
    assertTrue(script.contains("sqlc diff -f \"${config##*/}\""), script);
    assertTrue(script.contains("sqlc vet -f \"${config##*/}\""), script);
    assertTrue(script.contains("is stale — run sqlc generate and commit"), script);
  }

  @Test
  public void aGoLibraryPublishesEachDeclaredModuleIfChanged() throws Exception {
    CiReleaseComposer.Composed composed =
        CiReleaseComposer.compose(
            CiRepoRef.of("55555555-6666-7777-8888-999999999999", "qits", "qits-eventstream-golib"),
            slots(
                """
                archetype: go-library
                artifacts:
                  - { type: go, name: qits-eventstream-golib, sbom: .sbom/sbom.json }
                  - { type: go, name: qits-eventstream-golib/outbox, path: outbox, sbom: outbox/.sbom/sbom.json }
                """),
            packaged("go-library"));

    golden("go-library-release.yml", composed.releaseDocument());

    String document = composed.releaseDocument();
    assertTrue(
        document.contains(
            "qits_published_0=$(qits artifacts publish go --name 'qits-eventstream-golib' --path '.'"
                + " --sbom '.sbom/sbom.json' --if-changed --version \"$QITS_VERSION\")\n"),
        document);
    assertTrue(
        document.contains(
            "qits artifacts publish go --name 'qits-eventstream-golib/outbox' --path 'outbox'"
                + " --sbom 'outbox/.sbom/sbom.json' --if-changed"),
        document);
    assertTrue(
        document.contains("qits artifacts publish exists sbom 'go/qits-eventstream-golib'"),
        document);
  }

  private static int occurrences(String text, String needle) {
    int count = 0;
    for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) {
      count++;
    }
    return count;
  }

  private void golden(String name, String actual) {
    assertNotNull(actual, "nothing was composed for " + name);
    String expected = read("composed/" + name);
    if (expected == null) {
      Path written = write(name, actual);
      fail(
          "No golden for "
              + name
              + ". The composed document was written to "
              + written
              + " — read it, satisfy yourself the change is the one you meant, and copy it to"
              + " ci/src/test/resources/composed/"
              + name);
      return;
    }
    assertEquals(expected, actual, name);
  }

  private static String read(String resource) {
    try (InputStream in =
        CiReleaseComposerTest.class.getClassLoader().getResourceAsStream(resource)) {
      return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException("could not read " + resource, e);
    }
  }

  private static Path write(String name, String content) {
    try {
      Path dir = Path.of("target", "composed");
      Files.createDirectories(dir);
      Path file = dir.resolve(name);
      Files.writeString(file, content, StandardCharsets.UTF_8);
      return file.toAbsolutePath();
    } catch (IOException e) {
      throw new IllegalStateException("could not write the composed document for " + name, e);
    }
  }
}
