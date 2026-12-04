package eu.wohlben.qits.ci.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.ci.control.CiEventSelection.Group;
import eu.wohlben.qits.ci.control.CiEventSelection.Matcher;
import eu.wohlben.qits.ci.control.CiEventSelection.PathCondition;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The trigger-file parser is pure — plain JUnit, no Quarkus. */
public class CiEventTriggerParserTest {

  private static final String PATH = ".config/qits/ci-event-ui-components-released.yml";

  private final CiEventTriggerParser parser = new CiEventTriggerParser();

  @Test
  public void parsesTheReleaseTrainShape() {
    CiEventTrigger trigger =
        parser.parse(
            PATH,
            """
            event: BuildSuccessful
            when:
              - repoId: { exact: qits-spa-ui-components }
                branch: { exact: main }
            steps:
              - image: qits/build-images/node-base:latest
                script: ./bump.sh
            """);

    assertEquals(PATH, trigger.configPath());
    assertEquals("BuildSuccessful", trigger.eventName());
    assertEquals(1, trigger.pipeline().steps().size());
    assertEquals("./bump.sh", trigger.pipeline().steps().get(0).script());

    assertEquals(1, trigger.selection().groups().size());
    Group group = trigger.selection().groups().get(0);
    assertEquals(2, group.conditions().size(), "a group's map entries are AND'd");
  }

  // --- gating: is refused, at both scopes, and a stored snapshot is the one exception ------------

  @Test
  public void aStepImageIsOptionalAndIgnored() {
    // Epic qits-1481: every step runs in the run's one ci-slot container. A step may still declare
    // an image (the cutover leaves the release.yml files that do unchanged) and the parser keeps it
    // only so the run can say it was ignored; a step that declares none is just as valid.
    CiEventTrigger trigger =
        parser.parse(
            PATH,
            """
            event: E
            steps:
              - script: ./verify.sh
              - image: qits/build-images/maven-base:latest
                script: ./publish.sh
              - image: 42
                script: ./again.sh
            """);
    assertEquals(3, trigger.pipeline().steps().size());
    assertEquals(null, trigger.pipeline().steps().get(0).image());
    assertEquals("qits/build-images/maven-base:latest", trigger.pipeline().steps().get(1).image());
    assertEquals(null, trigger.pipeline().steps().get(2).image(), "a non-string image is ignored too");
    assertTrue(CiRunService.declaresStepImages(trigger.pipeline()));
    assertEquals(
        "step images are ignored: every step runs in qits/build-images/ci-slot",
        CiSlot.STEP_IMAGES_IGNORED);
  }

  // --- name: what a step does, the label on its tile (qits-757) ---------------------------------

  @Test
  public void aStepNameIsOptionalAndTrimmed() {
    CiEventTrigger trigger =
        parser.parse(
            PATH,
            """
            event: E
            steps:
              - name: "  build and test  "
                script: ./verify.sh
              - script: ./publish.sh
            """);
    assertEquals("build and test", trigger.pipeline().steps().get(0).name());
    assertEquals(null, trigger.pipeline().steps().get(1).name(), "no name: the tile shows the image");
  }

  @Test
  public void aNameOfExactlyTheLimitIsAccepted() {
    String longest = "n".repeat(CiConfigSchema.MAX_STEP_NAME_LENGTH);
    CiEventTrigger trigger =
        parser.parse(PATH, "event: E\nsteps:\n  - name: " + longest + "\n    script: x\n");
    assertEquals(longest, trigger.pipeline().steps().get(0).name());
  }

  @Test
  public void aBlankNonStringTooLongOrMultiLineNameIsRefused() {
    for (String name :
        List.of(
            "\"   \"",
            "\"\"",
            "42",
            "true",
            "[a, b]",
            "~",
            "n".repeat(CiConfigSchema.MAX_STEP_NAME_LENGTH + 1),
            "\"two\\nlines\"")) {
      CiConfigException refused =
          assertThrows(
              CiConfigException.class,
              () -> parser.parse(PATH, "event: E\nsteps:\n  - name: " + name + "\n    script: x\n"),
              name);
      assertTrue(refused.getMessage().contains("'name'"), refused.getMessage());
      assertTrue(refused.getMessage().startsWith("Step 0"), refused.getMessage());
    }
  }

  @Test
  public void aStoredSnapshotWithAnUnreadableNameParsesWithoutIt() {
    // A trigger file that carried `name: 42` before the key existed was accepted then; the run it
    // queued must survive the upgrade that made the key strict.
    CiEventTrigger trigger =
        parser.parseSnapshot(PATH, "event: E\nsteps:\n  - name: 42\n    script: x\n", "Run 0f2c");
    assertEquals(null, trigger.pipeline().steps().get(0).name());
  }

  @Test
  public void aFileLevelGatingIsAParseErrorWhateverItSays() {
    // The key is gone as a concept (ticket 9441bc6e): every step of a pipeline gates and a run's
    // verdict is its outcome. It has to be a PARSE ERROR rather than an ignored key, because the
    // 2026-09-07 retirement of this same flag deleted the declarations, left the documents
    // prescribing it, and it came back — so a file that still carries the line is told.
    CiConfigException refused =
        assertThrows(
            CiConfigException.class,
            () ->
                parser.parse(
                    PATH,
                    """
                    event: BuildSuccessful
                    gating: false
                    steps: []
                    """));
    assertTrue(refused.getMessage().contains("gating"), refused.getMessage());
    // Better than the generic "unknown top-level key": the key was written on purpose, so the
    // refusal owes the author what replaced it.
    assertTrue(refused.getMessage().contains("every step"), refused.getMessage());
    assertTrue(refused.getMessage().contains("9441bc6e"), refused.getMessage());

    // `gating: true` is refused identically. There is no "harmless" spelling of a retired key: one
    // that parsed would be a line a repository keeps, and keeps meaning something by.
    assertThrows(
        CiConfigException.class,
        () -> parser.parse(PATH, "event: BuildSuccessful\ngating: true\nsteps: []\n"));
    assertThrows(
        CiConfigException.class,
        () -> parser.parse(PATH, "event: BuildSuccessful\ngating: nope\nsteps: []\n"));
  }

  @Test
  public void aStoredSnapshotStillCarryingGatingParsesAndIgnoresIt() {
    // THE CROSSING CONTRACT, and the thing most likely to be broken later. `parse` is the file-read
    // path: a refusal there is a repository being told to fix a line it committed. `parseSnapshot`
    // is `ci_run.trigger_config`, re-parsed to rebuild a run that was ALREADY ACCEPTED — nobody can
    // fix that text, and neither caller catches a parse failure, so a strict parser here would kill
    // every run queued across the deploy that ships this change and every retry of a historical run.
    // The key is read and thrown away; nothing can write a NEW snapshot carrying it once the
    // composer stops emitting it and `parse` refuses it, so this path drains to empty on its own.
    CiEventTrigger snapshot =
        parser.parseSnapshot(
            PATH,
            """
            event: ReleaseRequestChanged
            gating: false
            steps:
              - image: alpine:3
                gating: false
                script: publish-userflows
            """,
            "Run 0f2c");

    assertEquals("ReleaseRequestChanged", snapshot.eventName());
    assertEquals(1, snapshot.pipeline().steps().size());
    assertEquals("publish-userflows", snapshot.pipeline().steps().get(0).script());
  }

  @Test
  public void aStoredSnapshotIsOtherwiseAsStrictAsAFile() {
    // The leniency is EXACTLY the one key. A snapshot with a mistyped `wehn:` still widens a
    // selection to every event of that name, which is the failure this parser may not have — and a
    // snapshot is not a second, quieter grammar.
    assertThrows(
        CiConfigException.class,
        () -> parser.parseSnapshot(PATH, "event: E\nwehn:\n  - a: { exact: b }\n", "Run 0f2c"));
    assertThrows(
        CiConfigException.class,
        () -> parser.parseSnapshot(PATH, "steps: []\n", "Run 0f2c"));
  }

  // --- the two-way rule ---

  @Test
  public void aTriggerFileWithoutAnEventIsAParseError() {
    CiConfigException e =
        assertThrows(
            CiConfigException.class,
            () -> parser.parse(PATH, "steps:\n  - image: alpine:3\n    script: \"true\"\n"));
    assertTrue(e.getMessage().contains("event"), e.getMessage());
  }

  @Test
  public void anEmptyTriggerFileIsAParseError() {
    // A trigger that names no event is not a trigger at all, and must not look like one that simply
    // never matched. (The retired push pipeline was the opposite: an empty ci-post-receive.yml was a
    // visible opt-in with no steps. There is no such file any more, so the two-way rule that kept
    // the pair apart went with it — `aPostReceiveFileDeclaringEventOrWhenIsAParseError` was here.)
    assertThrows(CiConfigException.class, () -> parser.parse(PATH, ""));
    assertThrows(CiConfigException.class, () -> parser.parse(PATH, "# only a comment\n"));
  }

  @Test
  public void aStepDeclaringBranchesIsAParseErrorNamingTheFile() {
    // Allow-but-inert is the trap this refuses. An event-triggered run always builds the head of
    // main, so `exact: main` here would be decoration and anything else a step that is ALWAYS
    // skipped — indistinguishable at a glance from one that never got its turn. The same asymmetry
    // argument the two-way rule makes at the top level, one level down.
    CiConfigException e =
        assertThrows(
            CiConfigException.class,
            () ->
                parser.parse(
                    PATH,
                    """
                    event: SoftwareRelease
                    steps:
                      - image: alpine:3
                        script: "true"
                        branches:
                          - prefix: maintenance/
                    """));
    assertTrue(e.getMessage().contains(PATH), e.getMessage());
    assertTrue(e.getMessage().contains("branches"), e.getMessage());
    // Even the inert spelling: it is refused for what it cannot mean, not for what it happens to say.
    assertThrows(
        CiConfigException.class,
        () ->
            parser.parse(
                PATH,
                "event: SoftwareRelease\nsteps:\n  - image: alpine:3\n    script: \"true\"\n"
                    + "    branches:\n      - exact: main\n"));
  }

  @Test
  public void aBlankOrNonStringEventIsAParseError() {
    assertThrows(CiConfigException.class, () -> parser.parse(PATH, "event: \"\"\n"));
    assertThrows(CiConfigException.class, () -> parser.parse(PATH, "event: 7\n"));
    assertThrows(CiConfigException.class, () -> parser.parse(PATH, "event:\n  - a\n"));
  }

  // --- when: absent, empty, and the shapes ---

  @Test
  public void anAbsentWhenMeansUnconditional() {
    // Documented and deliberate: a repository writing only `event:` has said something complete, and
    // reading it as "matches nothing" would make the commonest trigger the one that never fires.
    CiEventTrigger trigger = parser.parse(PATH, "event: BuildSuccessful\nsteps: []\n");
    assertTrue(trigger.selection().isUnconditional());
  }

  @Test
  public void anEmptyWhenMeansUnconditionalToo() {
    assertTrue(
        parser.parse(PATH, "event: BuildSuccessful\nwhen: []\nsteps: []\n").selection()
            .isUnconditional());
  }

  @Test
  public void severalGroupsAreKeptInOrder() {
    CiEventSelection selection =
        parser
            .parse(
                PATH,
                """
                event: BuildSuccessful
                when:
                  - repoId: { exact: a }
                  - repoId: { exact: b }
                """)
            .selection();
    assertEquals(2, selection.groups().size());
    assertFalse(selection.isUnconditional());
  }

  @Test
  public void aMatcherListOnOnePathIsTheSamePathTwice() {
    // The one thing a plain map cannot spell, and the reason the list form exists.
    PathCondition condition =
        parser
            .parse(
                PATH,
                """
                event: BuildSuccessful
                when:
                  - repoId:
                      - { prefix: qits- }
                      - { exists: true }
                """)
            .selection()
            .groups()
            .get(0)
            .conditions()
            .get(0);
    assertEquals("repoId", condition.path());
    assertEquals(2, condition.matchers().size());
    assertEquals(Matcher.Kind.PREFIX, condition.matchers().get(0).kind());
    assertEquals(Matcher.Kind.EXISTS, condition.matchers().get(1).kind());
  }

  @Test
  public void severalMatcherKeysInOneMappingAreSeveralMatchers() {
    PathCondition condition =
        parser
            .parse(
                PATH,
                "event: E\nwhen:\n  - repoId: { prefix: qits-, exists: true }\n")
            .selection()
            .groups()
            .get(0)
            .conditions()
            .get(0);
    assertEquals(2, condition.matchers().size());
  }

  @Test
  public void everyMatcherKindParses() {
    CiEventSelection selection =
        parser
            .parse(
                PATH,
                """
                event: E
                when:
                  - a: { exact: one }
                    b: { prefix: two }
                    c: { exists: false }
                """)
            .selection();
    Group group = selection.groups().get(0);
    assertEquals(3, group.conditions().size());
    for (PathCondition condition : group.conditions()) {
      Matcher matcher = condition.matchers().get(0);
      switch (condition.path()) {
        case "a" -> {
          assertEquals(Matcher.Kind.EXACT, matcher.kind());
          assertEquals("one", matcher.value());
        }
        case "b" -> {
          assertEquals(Matcher.Kind.PREFIX, matcher.kind());
          assertEquals("two", matcher.value());
        }
        case "c" -> {
          assertEquals(Matcher.Kind.EXISTS, matcher.kind());
          assertFalse(matcher.expected());
        }
        default -> throw new AssertionError("unexpected path " + condition.path());
      }
    }
  }

  @Test
  public void nestedDotPathsParse() {
    assertEquals(
        "repository.url",
        parser
            .parse(PATH, "event: E\nwhen:\n  - repository.url: { prefix: \"http\" }\n")
            .selection()
            .groups()
            .get(0)
            .conditions()
            .get(0)
            .path());
  }

  // --- everything loud ---

  @Test
  public void anUnknownTopLevelKeyIsAParseError() {
    // Strict at the top level where the step list is lenient, and the reason is correctness rather
    // than taste: a mistyped `wehn:` would otherwise parse as "no selection", and no selection means
    // UNCONDITIONAL — silently widening the trigger to every event of that name.
    CiConfigException e =
        assertThrows(
            CiConfigException.class,
            () -> parser.parse(PATH, "event: E\nwehn:\n  - a: { exact: b }\n"));
    assertTrue(e.getMessage().contains("wehn"), e.getMessage());
    assertTrue(e.getMessage().contains(PATH), "the message must name the file");
  }

  @Test
  public void anUnknownMatcherIsAParseError() {
    CiConfigException e =
        assertThrows(
            CiConfigException.class,
            () -> parser.parse(PATH, "event: E\nwhen:\n  - repoId: { regex: \"^qits-\" }\n"));
    assertTrue(e.getMessage().contains("regex"), e.getMessage());
  }

  @Test
  public void malformedWhenStructureIsAParseError() {
    assertThrows(
        CiConfigException.class, () -> parser.parse(PATH, "event: E\nwhen: everything\n"));
    assertThrows(
        CiConfigException.class, () -> parser.parse(PATH, "event: E\nwhen:\n  - just-a-string\n"));
    assertThrows(CiConfigException.class, () -> parser.parse(PATH, "event: E\nwhen:\n  - {}\n"));
    assertThrows(
        CiConfigException.class, () -> parser.parse(PATH, "event: E\nwhen:\n  - repoId: qits\n"));
    assertThrows(
        CiConfigException.class, () -> parser.parse(PATH, "event: E\nwhen:\n  - repoId: []\n"));
  }

  @Test
  public void aNonStringMatcherValueIsAParseErrorRatherThanCoerced() {
    // `exact: 3` and `exact: "3"` would otherwise be the same declaration, and a repository
    // comparing against a JSON number should say so the way it reads it.
    CiConfigException e =
        assertThrows(
            CiConfigException.class,
            () -> parser.parse(PATH, "event: E\nwhen:\n  - count: { exact: 3 }\n"));
    assertTrue(e.getMessage().contains("strings"), e.getMessage());
    assertThrows(
        CiConfigException.class,
        () -> parser.parse(PATH, "event: E\nwhen:\n  - flag: { prefix: true }\n"));
  }

  @Test
  public void aNonBooleanExistsIsAParseError() {
    assertThrows(
        CiConfigException.class,
        () -> parser.parse(PATH, "event: E\nwhen:\n  - a: { exists: \"true\" }\n"));
  }

  @Test
  public void aPathThatIsNotADotPathIsAParseError() {
    // Navigation only: no wildcards, no filters, no indexing — checked here rather than discovered
    // by a walk that quietly resolves nothing.
    assertThrows(
        CiConfigException.class, () -> parser.parse(PATH, "event: E\nwhen:\n  - \"a.*\": { exists: true }\n"));
    assertThrows(
        CiConfigException.class, () -> parser.parse(PATH, "event: E\nwhen:\n  - \"a[0]\": { exists: true }\n"));
    assertThrows(
        CiConfigException.class, () -> parser.parse(PATH, "event: E\nwhen:\n  - \"$.a\": { exists: true }\n"));
    assertThrows(
        CiConfigException.class, () -> parser.parse(PATH, "event: E\nwhen:\n  - \"a..b\": { exists: true }\n"));
    assertThrows(
        CiConfigException.class, () -> parser.parse(PATH, "event: E\nwhen:\n  - 7: { exists: true }\n"));
  }

  @Test
  public void aDuplicateKeyIsAParseErrorHereThoughNotInAPipeline() {
    // A silently dropped condition WIDENS a selection, which is the one failure this file may not
    // have — so the whole document is loaded with strictDuplicateKeys. The flag exists because a
    // plain pipeline would keep SnakeYAML's last-one-wins instead; the caller that passed false
    // retired with per-push CI, and the argument is documented on CiConfigSchema.load.
    assertThrows(
        CiConfigException.class,
        () ->
            parser.parse(
                PATH,
                "event: E\nwhen:\n  - repoId: { exact: a }\n    repoId: { exact: b }\n"));
    assertThrows(
        CiConfigException.class,
        () -> parser.parse(PATH, "event: E\nsteps:\n  - image: a\n    script: x\n    script: y\n"));
  }

  @Test
  public void malformedYamlIsAParseError() {
    assertThrows(CiConfigException.class, () -> parser.parse(PATH, "event: [unclosed"));
  }

  @Test
  public void theStepSchemaIsTheSameOneAndItsErrorsAreToo() {
    // Shared machinery, asserted rather than assumed: a step must not mean something different in a
    // trigger file than it does in a pipeline.
    CiEventTrigger trigger =
        parser.parse(
            PATH,
            """
            event: E
            steps:
              - image: alpine:3
                script: "true"
                timeout-seconds: 45
                docker: true
                name: ignored-unknown-step-key
            """);
    assertEquals(45, trigger.pipeline().steps().get(0).timeoutSeconds());
    assertTrue(trigger.pipeline().steps().get(0).docker());
    assertThrows(
        CiConfigException.class,
        () -> parser.parse(PATH, "event: E\nsteps:\n  - image: alpine:3\n"));
    assertThrows(
        CiConfigException.class,
        () -> parser.parse(PATH, "event: E\nsteps:\n  - image: a\n    script: x\n    docker: 1\n"));
  }

  @Test
  public void theBuildFlagParsesLikeDockersAndRefusesTheirCombination() throws Exception {
    // build: true is the socketless generation of the same declaration; it parses to its own
    // component, holds docker's boolean strictness, and beside docker: true it is refused — the
    // socket flag already carries the whole build-mode environment, and "both" is at best
    // redundant and at worst a repo believing it dropped the socket when it did not.
    CiEventTrigger trigger =
        parser.parse(
            PATH,
            """
            event: E
            steps:
              - image: alpine:3
                script: "true"
                build: true
            """);
    assertTrue(trigger.pipeline().steps().get(0).build());
    assertFalse(trigger.pipeline().steps().get(0).docker());
    assertThrows(
        CiConfigException.class,
        () -> parser.parse(PATH, "event: E\nsteps:\n  - image: a\n    script: x\n    build: 1\n"));
    assertThrows(
        CiConfigException.class,
        () ->
            parser.parse(
                PATH,
                "event: E\nsteps:\n  - image: a\n    script: x\n    build: true\n    docker: true\n"));
  }

  // --- artifacts: what a release pipeline declares it publishes ---

  @Test
  public void aReleasePipelineDeclaresWhatItPublishes() {
    CiEventTrigger trigger =
        parser.parse(
            PATH,
            """
            event: SCMRelease
            when:
              - repository: { exact: qits-spa-ui-components }
            artifacts:
              - { type: npm, name: "@qits/ui-components" }
              - { type: maven, name: "eu.wohlben.qits:qits-eventstream" }
              - { type: docker, name: qits/qits-stt }
              - { type: daemon, name: qits-ci-daemon }
            steps:
              - image: qits/build-images/node-base:latest
                script: ./publish-tag.sh
            """);

    assertEquals(4, trigger.artifacts().size());
    assertEquals(CiArtifact.Type.NPM, trigger.artifacts().get(0).type());
    // The scope survives YAML: '@' is a reserved indicator, so the name has to be quoted and the
    // quotes are not part of it.
    assertEquals("@qits/ui-components", trigger.artifacts().get(0).name());
    assertEquals(CiArtifact.Type.MAVEN, trigger.artifacts().get(1).type());
    assertEquals("eu.wohlben.qits:qits-eventstream", trigger.artifacts().get(1).name());
    assertEquals(CiArtifact.Type.DOCKER, trigger.artifacts().get(2).type());
    // Unqualified, deliberately: no registry-qualified docker reference is portable between a step
    // container and this process.
    assertEquals("qits/qits-stt", trigger.artifacts().get(2).name());
    // A platform daemon binary: an executable qits-artifacts holds and the platform runs, named
    // bare. It is a first-class type so the one binary every CI run depends on is announced by the
    // release train like everything else it builds.
    assertEquals(CiArtifact.Type.DAEMON, trigger.artifacts().get(3).type());
    assertEquals("qits-ci-daemon", trigger.artifacts().get(3).name());
    // The keyword a repository writes is the value the wire carries — one vocabulary, not two.
    assertEquals("npm", trigger.artifacts().get(0).type().declared());
    assertEquals("maven", trigger.artifacts().get(1).type().declared());
    assertEquals("docker", trigger.artifacts().get(2).type().declared());
    assertEquals("daemon", trigger.artifacts().get(3).type().declared());
  }

  @Test
  public void mostTriggerFilesDeclareNoneAndThatIsNotAnError() {
    // An ordinary event pipeline bumps a dependency and publishes nothing. Absent means empty, which
    // is what makes the key genuinely optional rather than optional-looking.
    assertEquals(
        List.of(), parser.parse(PATH, "event: BuildSuccessful\nsteps: []\n").artifacts());
  }

  @Test
  public void anEmptyArtifactListIsAParseError() {
    // The same argument `branches: []` loses on: omitting the key already spells "publishes
    // nothing", so `[]` is an ambiguity with a better spelling.
    CiConfigException e =
        assertThrows(
            CiConfigException.class,
            () -> parser.parse(PATH, "event: SCMRelease\nartifacts: []\nsteps: []\n"));
    assertTrue(e.getMessage().contains(PATH), e.getMessage());
    assertTrue(e.getMessage().contains("empty"), e.getMessage());
  }

  @Test
  public void anUnknownArtifactTypeIsAParseError() {
    CiConfigException e =
        assertThrows(
            CiConfigException.class,
            () ->
                parser.parse(
                    PATH, "event: SCMRelease\nartifacts:\n  - { type: rubygems, name: qits-ci }\n"));
    assertTrue(e.getMessage().contains("rubygems"), e.getMessage());
    // The vocabulary is derived from the enum, so an added type cannot leave the error message
    // refusing a keyword it does not admit to knowing.
    assertTrue(e.getMessage().contains("npm, maven, go, docker, daemon and docs"), e.getMessage());
    // A missing type is the same failure: there is no default registry to fall back to.
    assertThrows(
        CiConfigException.class,
        () -> parser.parse(PATH, "event: SCMRelease\nartifacts:\n  - { name: qits-ci }\n"));
  }

  @Test
  public void aMissingOrBlankNameIsAParseError() {
    CiConfigException e =
        assertThrows(
            CiConfigException.class,
            () -> parser.parse(PATH, "event: SCMRelease\nartifacts:\n  - { type: npm }\n"));
    assertTrue(e.getMessage().contains("name"), e.getMessage());
    assertThrows(
        CiConfigException.class,
        () -> parser.parse(PATH, "event: SCMRelease\nartifacts:\n  - { type: npm, name: \"  \" }\n"));
    assertThrows(
        CiConfigException.class,
        () -> parser.parse(PATH, "event: SCMRelease\nartifacts:\n  - { type: npm, name: 7 }\n"));
  }

  @Test
  public void malformedArtifactsStructureIsAParseError() {
    assertThrows(
        CiConfigException.class,
        () -> parser.parse(PATH, "event: SCMRelease\nartifacts: everything\n"));
    assertThrows(
        CiConfigException.class,
        () -> parser.parse(PATH, "event: SCMRelease\nartifacts:\n  - just-a-string\n"));
    // Strict inside the mapping too: an artifact is exactly { type, name }, so a key nobody reads is
    // a declaration that does less than its author thinks.
    CiConfigException e =
        assertThrows(
            CiConfigException.class,
            () ->
                parser.parse(
                    PATH,
                    "event: SCMRelease\nartifacts:\n  - { type: npm, name: a, version: \"1.0.0\" }\n"));
    assertTrue(e.getMessage().contains("version"), e.getMessage());
  }

  @Test
  public void announceIsAnUnknownArtifactKeyNow() {
    // qits-648 deleted it: a composed document no longer carries it, and a hand-written one that
    // still does is told what replaced it rather than having it ignored.
    for (String value : new String[] {"if-published", "always"}) {
      CiConfigException e =
          assertThrows(
              CiConfigException.class,
              () ->
                  parser.parse(
                      PATH,
                      "event: SCMRelease\nartifacts:\n  - { type: docker, name: qits/x }\n  - {"
                          + " type: npm, name: \"@qits/x\", announce: "
                          + value
                          + " }\n"));
      assertTrue(
          e.getMessage().contains("artifact 1 declares an unknown key 'announce'"), e.getMessage());
      assertTrue(
          e.getMessage()
              .contains("announce: was deleted (qits-648); publish: if-changed replaced it"),
          e.getMessage());
    }
  }

  @Test
  public void anUnquotedScopedNameIsAYamlErrorAndTheMessageSaysHowToSpellIt() {
    // '@' is a reserved YAML indicator, so this never reaches the artifact rules at all — but the
    // guidance a repository needs is in the name error, which is where it will look.
    assertThrows(
        CiConfigException.class,
        () ->
            parser.parse(
                PATH, "event: SCMRelease\nartifacts:\n  - { type: npm, name: @qits/x }\n"));
    CiConfigException missing =
        assertThrows(
            CiConfigException.class,
            () -> parser.parse(PATH, "event: SCMRelease\nartifacts:\n  - { type: npm }\n"));
    assertTrue(missing.getMessage().contains("\"@qits/ui-components\""), missing.getMessage());
  }

  @Test
  public void anUnknownTopLevelKeyIsAParseErrorNamingWhatItAlmostWas() {
    // Strict at the top level, and the message has to name the near-miss: a mistyped `artefacts:`
    // that parsed as "no declaration" would be a release pipeline that silently publishes nothing.
    // (The step list below stays lenient — a step schema that refused unknown keys would turn every
    // forward-compatible pipeline into a parse error. That asymmetry used to be stated as one
    // between two FILES, and the lenient one, ci-post-receive.yml, retired on 2026-09-05.)
    CiConfigException e =
        assertThrows(
            CiConfigException.class,
            () -> parser.parse(PATH, "event: SCMRelease\nartefacts:\n  - { type: npm, name: a }\n"));
    assertTrue(e.getMessage().contains("artefacts"), e.getMessage());
    assertTrue(e.getMessage().contains("'artifacts'"), e.getMessage());
  }

  // --- which files are trigger files at all ---

  @Test
  public void triggerPathsAreRecognisedAndNothingElseIs() {
    assertTrue(CiEventTriggerParser.isTriggerPath(".config/qits/ci-event-a.yml"));
    assertTrue(CiEventTriggerParser.isTriggerPath(".config/qits/ci-event-ui-components.yml"));
    assertTrue(CiEventTriggerParser.isTriggerPath(".config/qits/ci-event-v1.2_x.yml"));

    assertFalse(CiEventTriggerParser.isTriggerPath(".config/qits/ci-post-receive.yml"));
    assertFalse(CiEventTriggerParser.isTriggerPath(".config/qits/ci-event-.yml"));
    assertFalse(CiEventTriggerParser.isTriggerPath(".config/qits/ci-event-a.yaml"));
    assertFalse(CiEventTriggerParser.isTriggerPath("ci-event-a.yml"));
    assertFalse(CiEventTriggerParser.isTriggerPath(null));
  }

  @Test
  public void aHostileFileNameIsSimplyNotATriggerFile() {
    // The name comes back from a git ls-tree of ANOTHER repository's tree and goes straight into a
    // `git show` argv. What it may contain is decided here rather than trusted.
    assertFalse(CiEventTriggerParser.isTriggerPath(".config/qits/ci-event-../../etc/passwd.yml"));
    assertFalse(CiEventTriggerParser.isTriggerPath(".config/qits/ci-event-a b.yml"));
    assertFalse(CiEventTriggerParser.isTriggerPath(".config/qits/ci-event--x.yml"));
    assertFalse(CiEventTriggerParser.isTriggerPath(".config/qits/ci-event-\"quoted\".yml"));
    assertFalse(
        CiEventTriggerParser.isTriggerPath(".config/qits/ci-event-" + "x".repeat(65) + ".yml"));
  }

  @Test
  public void theTwoScopesReadDisjointSetsOfFiles() {
    // A platform trigger is the same file format one prefix over, and the prefixes do not overlap:
    // `ci-platform-event-` does not start with `ci-event-`, so a file belongs to exactly one scope
    // and one listing of the directory sorts them without a second read.
    assertTrue(
        CiTriggerScope.PLATFORM.matches(".config/qits/ci-platform-event-maintenance-bump.yml"));
    assertTrue(CiTriggerScope.REPOSITORY.matches(".config/qits/ci-event-upstream.yml"));

    assertFalse(CiTriggerScope.REPOSITORY.matches(".config/qits/ci-platform-event-x.yml"));
    assertFalse(CiTriggerScope.PLATFORM.matches(".config/qits/ci-event-x.yml"));
    assertFalse(CiTriggerScope.PLATFORM.matches(".config/qits/ci-platform-event-.yml"));
    assertFalse(CiTriggerScope.PLATFORM.matches(".config/qits/ci-platform-event-a b.yml"));
  }

  // --- checkout: -------------------------------------------------------------------------------

  @Test
  public void checkoutParsesItsTwoDotPathsAndAbsenceIsNull() {
    CiEventTrigger withCheckout =
        parser.parse(
            PATH,
            """
            event: SCMPublishCommit
            when:
              - repoId: { exact: qits-githost }
            checkout:
              branch: branch
              sha: sha
            steps:
              - image: alpine:3
                script: "true"
            """);
    assertEquals("branch", withCheckout.checkout().branchPath());
    assertEquals("sha", withCheckout.checkout().shaPath());
    assertFalse(withCheckout.checkout().optional(), "a checkout is mandatory unless it says so");

    CiEventTrigger without =
        parser.parse(PATH, "event: X\nsteps:\n  - image: alpine:3\n    script: \"true\"\n");
    assertEquals(null, without.checkout(), "absent checkout is today's main-head behavior");
  }

  /**
   * <b>The release recipe's shape, parsed.</b> {@code branch: version} points at a TAG name — the
   * key is named for the run row's ref column, not for what the value may be — and {@code optional:
   * true} is what keeps a release event from before {@code commitSha} existed from costing the
   * pipeline its run. Both are ordinary members of the grammar; nothing here knows what a tag is.
   */
  @Test
  public void aCheckoutMayNameATagAndMayDeclareItselfOptional() {
    CiEventTrigger trigger =
        parser.parse(
            PATH,
            """
            event: SCMRelease
            when:
              - repository: { exact: qits-ci-service }
            checkout:
              branch: version
              sha: commitSha
              optional: true
            steps:
              - image: alpine:3
                script: "true"
            """);
    assertEquals("version", trigger.checkout().branchPath());
    assertEquals("commitSha", trigger.checkout().shaPath());
    assertTrue(trigger.checkout().optional());
  }

  /**
   * {@code optional} is a YAML boolean or an error, on this file's standing rule: both ways of
   * guessing are silent. A stray {@code "true"} that parsed as false would lose exactly the runs the
   * key exists to keep.
   */
  @Test
  public void aNonBooleanCheckoutOptionalIsAParseErrorNamingTheFile() {
    CiConfigException refused =
        assertThrows(
            CiConfigException.class,
            () ->
                parser.parse(
                    PATH,
                    "event: X\ncheckout:\n  branch: b\n  sha: s\n  optional: yes please\n"
                        + "steps:\n  - image: alpine:3\n    script: \"true\"\n"));
    assertTrue(refused.getMessage().contains(PATH), refused.getMessage());
    assertTrue(refused.getMessage().contains("checkout.optional"), refused.getMessage());
  }

  /**
   * A trigger accepted on the compatibility arm is handed on as a checkout-LESS trigger, which is
   * what {@link CiEventTrigger#withoutCheckout()} is for: every reader keyed on {@code checkout} —
   * the per-ref burst collapse above all — then gets the answer that describes the run rather than
   * the one that describes the file.
   */
  @Test
  public void aTriggerStrippedOfItsCheckoutKeepsEverythingElse() {
    CiEventTrigger declared =
        parser.parse(
            PATH,
            """
            event: SCMRelease
            checkout:
              branch: version
              sha: commitSha
              optional: true
            artifacts:
              - { type: docker, name: qits/qits-ci }
            steps:
              - image: alpine:3
                script: "true"
            """);
    CiEventTrigger stripped = declared.withoutCheckout();

    assertEquals(null, stripped.checkout());
    assertEquals(declared.eventName(), stripped.eventName());
    assertEquals(declared.configPath(), stripped.configPath());
    assertEquals(declared.artifacts(), stripped.artifacts());
    assertEquals(
        declared.pipeline().steps().size(),
        stripped.pipeline().steps().size(),
        "the pipeline is the same pipeline; only where it runs changed");
    assertEquals(
        stripped, stripped.withoutCheckout(), "idempotent — a checkout-less trigger is itself");
  }

  @Test
  public void aCheckoutMissingEitherPathOrCarryingAnythingElseIsAParseErrorNamingTheFile() {
    // Missing sha, missing branch, unknown key, non-map, non-string value, non-dot-path value —
    // strict in every direction: a checkout that silently parsed to nothing would build main's
    // head while claiming the event's commit.
    for (String broken :
        new String[] {
          "checkout:\n  branch: branch\n",
          "checkout:\n  sha: sha\n",
          "checkout:\n  branch: branch\n  sha: sha\n  ref: also\n",
          "checkout:\n  branch: branch\n  sha: sha\n  optionl: true\n",
          "checkout: branch\n",
          "checkout:\n  branch: branch\n  sha: [sha]\n",
          "checkout:\n  branch: branch\n  sha: \"payload[0]\"\n",
        }) {
      CiConfigException refused =
          assertThrows(
              CiConfigException.class,
              () ->
                  parser.parse(
                      PATH,
                      "event: X\n"
                          + broken
                          + "steps:\n  - image: alpine:3\n    script: \"true\"\n"),
              broken);
      assertTrue(refused.getMessage().contains(PATH), refused.getMessage());
    }
  }

  @Test
  public void checkoutIsNoLongerAnUnknownTopLevelKeyAndTheRejectionNamesIt() {
    CiConfigException refused =
        assertThrows(
            CiConfigException.class,
            () ->
                parser.parse(
                    PATH,
                    "event: X\ncheckut: {branch: b, sha: s}\n"
                        + "steps:\n  - image: alpine:3\n    script: \"true\"\n"));
    assertTrue(refused.getMessage().contains("'checkout'"), refused.getMessage());
  }

  // --- per-step gating: is refused too ----------------------------------------------------------

  @Test
  public void aStepDeclaringGatingIsAParseErrorNamingTheFile() {
    // The step scope matters more than the file scope, not less: unknown per-step keys are LENIENT
    // here (a forward-compatible pipeline must not be a parse error), so deleting the key without
    // leaving a refusal behind would have made `gating: false` on a step quietly ignored — which is
    // exactly how the 2026-09-07 retirement came back. `branches:` is the precedent.
    CiConfigException refused =
        assertThrows(
            CiConfigException.class,
            () ->
                parser.parse(
                    PATH,
                    """
                    event: ReleaseRequestChanged
                    steps:
                      - image: alpine:3
                        script: verify
                      - image: alpine:3
                        gating: false
                        script: publish-userflows
                    """));
    assertTrue(refused.getMessage().contains(PATH), refused.getMessage());
    assertTrue(refused.getMessage().contains("step 1"), refused.getMessage());
    assertTrue(refused.getMessage().contains("every step"), refused.getMessage());
    assertTrue(refused.getMessage().contains("9441bc6e"), refused.getMessage());
  }

  @Test
  public void publishIfChangedSurvivesTheComposedDocumentWithNoSbomBesideIt() {
    // qits-640 release B: the composer writes publish: 'if-changed' for a declared entry and for
    // every contract package, and the join reads it back from here. A trigger document carries no
    // sbom:, so the rule that an if-changed entry needs one is release.yml's, not this parser's.
    CiEventTrigger trigger =
        parser.parse(
            PATH,
            """
            event: SCMRelease
            artifacts:
              - { type: 'maven', name: 'eu.wohlben.qits:qits-projects-golden-masters', publish: 'if-changed' }
              - { type: npm, name: "@qits/projects-golden-masters", publish: always }
              - { type: maven, name: "a:b" }
            steps: []
            """);
    assertEquals(CiArtifact.Publish.IF_CHANGED, trigger.artifacts().get(0).publish());
    assertTrue(trigger.artifacts().get(0).publishIfChanged());
    assertEquals(CiArtifact.Publish.ALWAYS, trigger.artifacts().get(1).publish());
    assertEquals(CiArtifact.Publish.ALWAYS, trigger.artifacts().get(2).publish());
  }

  @Test
  public void sectionSurvivesTheComposedDocumentAndDefaultsToArtifacts() {
    // qits-666: the composer marks every contract package `section: 'contracts'`; an entry with no
    // mark is an artifacts: entry, and an unknown value is refused naming the entry.
    CiEventTrigger trigger =
        parser.parse(
            PATH,
            """
            event: SCMRelease
            artifacts:
              - { type: docker, name: qits/x }
              - { type: 'maven', name: 'eu.wohlben.qits:x-pacts-y', publish: 'if-changed', section: 'contracts' }
            steps: []
            """);
    assertEquals(CiArtifact.Section.ARTIFACTS, trigger.artifacts().get(0).section());
    assertEquals(CiArtifact.Section.CONTRACTS, trigger.artifacts().get(1).section());

    CiConfigException unknown =
        assertThrows(
            CiConfigException.class,
            () ->
                parser.parse(
                    PATH,
                    "event: SCMRelease\nartifacts:\n  - { type: docker, name: qits/x, section:"
                        + " userflows }\nsteps: []\n"));
    assertTrue(
        unknown.getMessage().contains("declares section 'userflows'"), unknown.getMessage());
  }

  @Test
  public void publishIsRefusedOnATypeThePlatformDoesNotUploadAndOnAnUnknownValue() {
    for (String type : new String[] {"docker", "daemon", "docs"}) {
      for (String value : new String[] {"if-changed", "always"}) {
        CiConfigException refused =
            assertThrows(
                CiConfigException.class,
                () ->
                    parser.parse(
                        PATH,
                        "event: SCMRelease\nartifacts:\n  - { type: "
                            + type
                            + ", name: qits/x, publish: "
                            + value
                            + " }\nsteps: []\n"));
        assertTrue(
            refused.getMessage().contains("artifact 0 ({ type: " + type + ", name: qits/x })"),
            refused.getMessage());
        assertTrue(
            refused.getMessage().contains("only a maven, npm or go entry is published by the platform"),
            refused.getMessage());
      }
    }
    CiConfigException unknown =
        assertThrows(
            CiConfigException.class,
            () ->
                parser.parse(
                    PATH,
                    "event: SCMRelease\nartifacts:\n  - { type: maven, name: \"a:b\", publish:"
                        + " sometimes }\nsteps: []\n"));
    assertTrue(
        unknown.getMessage().contains("publish 'sometimes' — it is 'always' or"
            + " 'if-changed'"),
        unknown.getMessage());
  }

  @Test
  public void aTriggerFileStepRefusesTheComposedKeys() {
    // qits-1179: qits-cli and check-outputs are composed into a release slot's steps. A trigger
    // file's step runs as written, so either key would be inert there.
    for (String key : List.of("qits-cli: true", "check-outputs: [entity-diagram]")) {
      CiConfigException refused =
          assertThrows(
              CiConfigException.class,
              () ->
                  parser.parse(
                      PATH,
                      "event: BuildSuccessful\nsteps:\n  - image: alpine:3\n    script: x\n    "
                          + key
                          + "\n"));
      assertTrue(refused.getMessage().contains(key.substring(0, key.indexOf(':'))), refused.getMessage());
    }
  }
}
