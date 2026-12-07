package eu.wohlben.qits.ci.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@code screenshot-baselines} kind file's script, EXECUTED (qits-3013): the packaged text, run
 * under {@code bash -eu} — as both the automation and QA's output check run it — in a scratch
 * repository with stand-in {@code npm} and {@code qits} on {@code PATH} that record their calls in
 * one log. What it holds: a repository without {@code .baselines/} never calls the CLI; one with it
 * pulls every referenced file after {@code npm ci} and before the render — so a reference the run
 * does not re-render keeps its file and survives the push (qits-2107) — and pushes with exactly the
 * two baseline globs after the render and the prune; and a failing pull or push fails the script
 * with the CLI's own code, which is what makes it a failed run or a failed QA check rather than a
 * stale one.
 */
public class ScreenshotBaselinesKindTest {

  private static final String KIND_FILE = "platform-pipelines/automations/screenshot-baselines.yml";

  /**
   * One stand-in for both commands: each records its name and argv, one line per call; {@code
   * qits artifacts baselines <verb>} exits 7 when {@code QITS_FAIL} names that verb.
   */
  private static final String RECORDER =
      """
      #!/bin/sh
      echo "${0##*/} $*" >> "$KIND_LOG"
      if [ "${0##*/}" = qits ] && [ "${QITS_FAIL:-}" = "${3:-}" ]; then exit 7; fi
      exit 0
      """;

  private static final String PULL = "qits artifacts baselines pull";

  private static final String PUSH =
      "qits artifacts baselines push --include **/__screenshots__/** --include"
          + " **/testing/browser/freezes/**";

  @TempDir Path dir;

  private Path repo;
  private Path bin;
  private Path log;

  @BeforeEach
  void setUp() throws Exception {
    repo = Files.createDirectories(dir.resolve("repo"));
    bin = Files.createDirectories(dir.resolve("bin"));
    log = dir.resolve("kind.log");
    for (String name : List.of("npm", "qits")) {
      Path stub = bin.resolve(name);
      Files.writeString(stub, RECORDER);
      Files.setPosixFilePermissions(stub, PosixFilePermissions.fromString("rwxr-xr-x"));
    }
    Files.writeString(
        repo.resolve("package.json"), "{\"scripts\":{\"test:browser\":\"vitest --browser\"}}\n");
  }

  @Test
  public void aRepositoryWithoutBaselinesNeverCallsTheCli() throws Exception {
    Result run = run(Map.of());
    assertEquals(0, run.exit, run.output);
    List<String> calls = Files.readAllLines(log);
    assertEquals(
        List.of(
            "npm ci --no-audit --no-fund",
            "npm run test:browser",
            "npm run --if-present screenshots:prune"),
        calls,
        "exactly today's calls, and no qits");
  }

  @Test
  public void anOptedInRepositoryPullsBeforeTheRenderAndPushesAfterThePrune() throws Exception {
    Files.createDirectories(repo.resolve(".baselines"));
    Result run = run(Map.of());
    assertEquals(0, run.exit, run.output);
    assertEquals(
        List.of(
            "npm ci --no-audit --no-fund",
            PULL,
            "npm run test:browser",
            "npm run --if-present screenshots:prune",
            PUSH),
        Files.readAllLines(log));
  }

  @Test
  public void aFailedPushFailsTheScript() throws Exception {
    Files.createDirectories(repo.resolve(".baselines"));
    Result run = run(Map.of("QITS_FAIL", "push"));
    assertEquals(7, run.exit, "the CLI's own code: " + run.output);
    assertTrue(Files.readAllLines(log).contains(PUSH), run.output);
  }

  @Test
  public void aFailedPullFailsTheScriptBeforeAnythingIsRendered() throws Exception {
    Files.createDirectories(repo.resolve(".baselines"));
    Result run = run(Map.of("QITS_FAIL", "pull"));
    assertEquals(7, run.exit, "the CLI's own code: " + run.output);
    assertEquals(List.of("npm ci --no-audit --no-fund", PULL), Files.readAllLines(log));
  }

  @Test
  public void aFileNamedBaselinesIsNotAnOptIn() throws Exception {
    Files.writeString(repo.resolve(".baselines"), "not a directory\n");
    Result run = run(Map.of());
    assertEquals(0, run.exit, run.output);
    assertTrue(Files.readAllLines(log).stream().noneMatch(l -> l.startsWith("qits ")), run.output);
  }

  // --- harness -----------------------------------------------------------------------------------

  private record Result(int exit, String output) {}

  private Result run(Map<String, String> extraEnv) throws Exception {
    String script;
    try (var in = getClass().getClassLoader().getResourceAsStream(KIND_FILE)) {
      script =
          (String)
              CiConfigSchema.load(new String(in.readAllBytes(), StandardCharsets.UTF_8), true)
                  .get("script");
    }
    Path file = dir.resolve("screenshot-baselines.sh");
    Files.writeString(file, script);
    ProcessBuilder builder =
        new ProcessBuilder("bash", "-eu", file.toString())
            .directory(repo.toFile())
            .redirectErrorStream(true);
    Map<String, String> env = builder.environment();
    env.keySet().removeIf(name -> name.startsWith("QITS_") || name.startsWith("npm_"));
    env.put("PATH", bin + ":" + env.getOrDefault("PATH", "/usr/bin:/bin"));
    env.put("QITS_DOMAIN", "example.invalid");
    env.put("KIND_LOG", log.toString());
    env.putAll(extraEnv);
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the script did not return");
    return new Result(process.exitValue(), output);
  }
}
