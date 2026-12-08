package eu.wohlben.qits.ci.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The lease's dependency addresses check (qits-3462): a step that replaces a Maven, npm or Go
 * address the lease gives it is refused in QA; a step that lets the lease's value win is not.
 */
public class CiLeaseAddressesTest {

  private static final CiRepoRef REPO =
      CiRepoRef.of("2f1c9b3e-4a5b-6c7d-8e9f-0a1b2c3d4e5f", "qits", "qits-foo-oci");

  private final CiReleaseSlotParser parser = new CiReleaseSlotParser();

  private CiReleaseSlots slots(String script) {
    return parser.parse(
        CiReleaseSlotParser.CONFIG_PATH,
        "release-request:\n"
            + "  - image: qits/build-images/maven-base:latest\n"
            + "    script: |\n"
            + script.lines().map(line -> "      " + line + "\n").reduce("", String::concat));
  }

  // --- what is refused ----------------------------------------------------------------------------

  /** The line that failed qits-workspace-editor-oci-rr-283 (run 01a25261): both forms at once. */
  @Test
  public void anInlineAssignmentAndALiteralPropertyAreEachRefusedNamingTheVariable() {
    String refusal =
        CiLeaseAddresses.refusal(
            slots(
                "qits_domain=${QITS_DOMAIN:-wohlben.eu}\n"
                    + "QITS_MAVEN_CENTRAL_URL=\"https://mirror.qits.$qits_domain/mirror/maven/central\" \\\n"
                    + "./mvnw -B verify \\\n"
                    + "  -Dqits.maven.repository.url=\"https://registry.qits.$qits_domain/artifacts/maven/maven\"\n"),
            null);
    assertNotNull(refusal);
    List<String> lines = refusal.lines().toList();
    assertEquals(2, lines.size(), refusal);
    assertTrue(lines.get(0).startsWith(".config/qits/release.yml 'release-request' step 0: "));
    assertTrue(lines.get(0).contains("replaces the QITS_MAVEN_CENTRAL_URL"), lines.get(0));
    assertTrue(lines.get(0).contains("\"${QITS_MAVEN_CENTRAL_URL:-https://...}\""), lines.get(0));
    assertTrue(lines.get(1).contains("-Dqits.maven.repository.url=https://"), lines.get(1));
    assertTrue(lines.get(1).contains("replaces the QITS_MAVEN_REPOSITORY_URL"), lines.get(1));
  }

  @Test
  public void everyLeaseAddressIsCoveredInEveryAssignmentForm() {
    for (String line :
        List.of(
            "export QITS_MAVEN_REPOSITORY_URL=\"https://registry.qits.x/artifacts/maven/maven\"",
            "QITS_MAVEN_CENTRAL_URL=https://mirror.qits.x/mirror/maven/central ./mvnw verify",
            "env QITS_NPM_REGISTRY_URL='https://registry.qits.x/artifacts/npm/npm/' npm ci",
            "export QITS_NPM_PROXY_URL=$npm_proxy",
            "go env -w GOPROXY=https://proxy.golang.org,direct",
            "./mvnw verify -Dqits.maven.central.url=https://mirror.qits.x/mirror/maven/central")) {
      assertEquals(1, CiLeaseAddresses.offences(line).size(), line);
    }
  }

  // --- what passes --------------------------------------------------------------------------------

  @Test
  public void theLeaseFirstFormsPass() {
    assertNull(
        CiLeaseAddresses.refusal(
            slots(
                "# QITS_MAVEN_CENTRAL_URL=\"https://mirror.qits.x/mirror/maven/central\" in a comment\n"
                    + "export QITS_MAVEN_CENTRAL_URL=\"${QITS_MAVEN_CENTRAL_URL:-https://mirror.qits.x/m}\"\n"
                    + "QITS_MAVEN_REPOSITORY_URL=\"${QITS_MAVEN_REPOSITORY_URL-https://registry.qits.x/r}\" \\\n"
                    + "./mvnw verify -Dqits.maven.repository.url=\"$QITS_MAVEN_REPOSITORY_URL\"\n"
                    + "./mvnw verify -Dqits.maven.repository.url=\"${QITS_MAVEN_REPOSITORY_URL:-https://r}\"\n"
                    + "prop=\"-Dqits.maven.repository.url=$QITS_MAVEN_REPOSITORY_URL\"\n"
                    + "env npm_config_registry=\"$QITS_NPM_PROXY_URL\" npm ci\n"),
            null));
  }

  /** qits-mirror-service reads Central directly: an empty value is the settings' off switch. */
  @Test
  public void anEmptyValueIsTheOffSwitchAndPasses() {
    assertNull(CiLeaseAddresses.refusal(slots("export QITS_MAVEN_CENTRAL_URL=\"\"\n"), null));
  }

  /** An image build gets its addresses and credential another way; its Dockerfile decides. */
  @Test
  public void imageBuildArgumentsAreNotChecked() {
    assertNull(
        CiLeaseAddresses.refusal(
            slots(
                "buildctl build \\\n"
                    + "  --opt build-arg:QITS_MAVEN_CENTRAL_URL=\"https://mirror.qits.x/m\" \\\n"
                    + "  --opt build-arg:GOPROXY=\"${GOPROXY:-}\"\n"
                    + "docker build --build-arg QITS_MAVEN_REPOSITORY_URL=https://registry.qits.x/r .\n"),
            null));
  }

  @Test
  public void aSimilarNameIsNotTheLeasesVariable() {
    assertNull(
        CiLeaseAddresses.refusal(
            slots("MY_QITS_MAVEN_CENTRAL_URL=https://x\nQITS_NODE_GOPROXY=http://x\n"), null));
    assertEquals(
        1,
        CiLeaseAddresses.offences("export QITS_MAVEN_CENTRAL_URL=\"$QITS_MAVEN_CENTRAL_URL_X\"")
            .size());
    assertFalse(
        CiLeaseAddresses.readsVariable("${QITS_MAVEN_CENTRAL_URLX}", "QITS_MAVEN_CENTRAL_URL"));
  }

  @Test
  public void theArchetypesStepsAreReadToo() {
    CiReleaseSlots archetype =
        parser.parseArchetype(
            ".config/qits/archetypes/foo.yml",
            "release:\n"
                + "  - image: qits/build-images/maven-base:latest\n"
                + "    script: |\n"
                + "      export GOPROXY=https://proxy.golang.org\n");
    String refusal = CiLeaseAddresses.refusal(slots("true\n"), archetype);
    assertNotNull(refusal);
    assertTrue(
        refusal.startsWith(".config/qits/archetypes/foo.yml 'release' step 0: "), refusal);
  }

  // --- what the run shows -------------------------------------------------------------------------

  @Test
  public void aRefusedFoldsFirstQaStepExitsOneWithTheSentence(@TempDir Path work)
      throws Exception {
    CiReleaseSlots slots =
        slots("QITS_MAVEN_CENTRAL_URL=\"https://mirror.qits.x/m\" ./mvnw verify\n");
    String refusal = CiLeaseAddresses.refusal(slots, null);
    assertNotNull(refusal);
    CiPipeline qa =
        new CiEventTriggerParser()
            .parse(
                ".config/qits/release.yml",
                CiReleaseComposer.compose(REPO, slots, null, refusal).releaseRequestDocument())
            .pipeline();

    ProcessBuilder builder =
        new ProcessBuilder("sh", "-c", qa.steps().get(0).script())
            .directory(work.toFile())
            .redirectErrorStream(true);
    builder.environment().clear();
    builder.environment().put("PATH", System.getenv("PATH"));
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(process.waitFor(60, TimeUnit.SECONDS), "sh never exited");
    assertEquals(1, process.exitValue(), output);
    assertTrue(output.contains("qits-ci: this fold is refused: " + refusal), output);
  }
}
