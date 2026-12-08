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
 * downloads nothing (qits-3418) and pushes with exactly the two baseline globs after the render and
 * the prune, keeping the reference of a screenshot the run did not render (qits-2107); and a failing
 * push fails the script with the CLI's own code, which is what makes it a failed run or a failed QA
 * check rather than a stale one. Since qits-3449 it first asks for a record of the same sources and
 * renders nothing when one is restored, and records a render after the push.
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
      if [ "${0##*/} $1 $2" = "qits ci screenshot-record" ]; then
        case "$3" in
          --help) [ -z "${QITS_OLD_CLI:-}" ] || exit 2 ;;
          restore)
            if [ -n "${QITS_RECORD:-}" ]; then
              mkdir -p .baselines/src/__screenshots__
              printf '%s\\n' "$QITS_RECORD" > .baselines/src/__screenshots__/a.png.ref
            fi
            exit "${QITS_RESTORE_EXIT:-3}" ;;
          save) exit "${QITS_SAVE_EXIT:-0}" ;;
        esac
      fi
      exit 0
      """;

  private static final String PUSH =
      "qits artifacts baselines push --include **/__screenshots__/** --include"
          + " **/testing/browser/freezes/** --keep-missing **/__screenshots__/**";

  /** The four outputs, as restore and save are given them. */
  private static final String OUTPUTS =
      "--output-glob .baselines/**/__screenshots__/**/*.ref"
          + " --output-glob .baselines/**/testing/browser/freezes/**/*.ref"
          + " --output-glob **/testing/browser/routes.json --output-glob **/testing/browser/renderer.txt";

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
  public void anOptedInRepositoryWithNoRecordRendersPushesAndRecords() throws Exception {
    Files.createDirectories(repo.resolve(".baselines"));
    Result run = run(Map.of());
    assertEquals(0, run.exit, run.output);
    assertEquals(
        List.of(
            "qits ci screenshot-record --help",
            restore(),
            "npm ci --no-audit --no-fund",
            "npm run test:browser",
            "npm run --if-present screenshots:prune",
            PUSH,
            save()),
        Files.readAllLines(log));
  }

  @Test
  public void aRestoredRecordRendersNothing() throws Exception {
    Files.createDirectories(repo.resolve(".baselines"));
    Result run = run(Map.of("QITS_RESTORE_EXIT", "0"));
    assertEquals(0, run.exit, run.output);
    assertEquals(
        List.of("qits ci screenshot-record --help", restore()),
        Files.readAllLines(log),
        "no install, no render, no push, no save");
  }

  @Test
  public void aRecordWrittenInPartFailsTheScript() throws Exception {
    Files.createDirectories(repo.resolve(".baselines"));
    Result run = run(Map.of("QITS_RESTORE_EXIT", "4"));
    assertEquals(1, run.exit, run.output);
    assertTrue(run.output.contains("written only in part"), run.output);
    assertTrue(Files.readAllLines(log).stream().noneMatch(l -> l.startsWith("npm ")), run.output);
  }

  @Test
  public void aLookupThatFailsRendersAndSaysSo() throws Exception {
    Files.createDirectories(repo.resolve(".baselines"));
    Result run = run(Map.of("QITS_RESTORE_EXIT", "1"));
    assertEquals(0, run.exit, run.output);
    assertTrue(
        run.output.contains("rendering: the screenshot record could not be looked up (exit 1)"),
        run.output);
    assertTrue(Files.readAllLines(log).contains("npm run test:browser"), run.output);
  }

  @Test
  public void aRecordThatCannotBeSavedKeepsTheVerdict() throws Exception {
    Files.createDirectories(repo.resolve(".baselines"));
    Result run = run(Map.of("QITS_SAVE_EXIT", "3"));
    assertEquals(0, run.exit, run.output);
    assertTrue(run.output.contains("this render is not recorded (exit 3)"), run.output);
  }

  @Test
  public void aCliWithoutTheCommandRendersAsBefore() throws Exception {
    Files.createDirectories(repo.resolve(".baselines"));
    Result run = run(Map.of("QITS_OLD_CLI", "1"));
    assertEquals(0, run.exit, run.output);
    assertTrue(
        run.output.contains("rendering: this qits CLI has no screenshot-record command"), run.output);
    assertEquals(
        List.of(
            "qits ci screenshot-record --help",
            "npm ci --no-audit --no-fund",
            "npm run test:browser",
            "npm run --if-present screenshots:prune",
            PUSH),
        Files.readAllLines(log));
  }

  @Test
  public void renderAlwaysSkipsTheRecord() throws Exception {
    Files.createDirectories(repo.resolve(".baselines"));
    Result run = run(Map.of("QITS_SCREENSHOTS_RENDER", "always"));
    assertEquals(0, run.exit, run.output);
    assertTrue(run.output.contains("rendering: QITS_SCREENSHOTS_RENDER=always"), run.output);
    assertTrue(
        Files.readAllLines(log).stream().noneMatch(l -> l.startsWith("qits ci ")), run.output);
  }

  /**
   * QA's check against a record (qits-3449): the restore makes the outputs the recorded ones, and the
   * composed check's own `git status` over the outputs then names the stale reference, as it names a
   * rendered one. With the record equal to the fold, it names nothing.
   */
  @Test
  public void qaFailsAsStaleWhenTheFoldDiffersFromTheRecord() throws Exception {
    git("init", "-q");
    Files.createDirectories(repo.resolve(".baselines/src/__screenshots__"));
    String committed = "sha256:" + "a".repeat(64) + " 10";
    Files.writeString(repo.resolve(".baselines/src/__screenshots__/a.png.ref"), committed + "\n");
    git("add", "-A");
    git("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "fold");

    Result equal = run(Map.of("QITS_RESTORE_EXIT", "0", "QITS_RECORD", committed));
    assertEquals(0, equal.exit, equal.output);
    assertEquals("", outputsStatus(), "the fold holds the recorded references: QA passes");

    Result stale = run(Map.of("QITS_RESTORE_EXIT", "0", "QITS_RECORD", "sha256:" + "b".repeat(64) + " 11"));
    assertEquals(0, stale.exit, stale.output);
    assertEquals(
        " M .baselines/src/__screenshots__/a.png.ref\n",
        outputsStatus(),
        "the fold's reference differs from the record: QA's check fails it as stale");
  }

  private String restore() {
    return "qits ci screenshot-record restore --script " + dir.resolve("screenshot-baselines.sh")
        + " " + OUTPUTS;
  }

  private String save() {
    return "qits ci screenshot-record save --script " + dir.resolve("screenshot-baselines.sh") + " "
        + OUTPUTS + " --run-record node_modules/.cache/@qits/angular/screenshot-references.json";
  }

  /** The composed check's own command (CiReleaseComposer), over the kind's output paths. */
  private String outputsStatus() throws Exception {
    return git(
        "status", "--porcelain", "--untracked-files=all", "--",
        ":(glob)**/__screenshots__/**", ":(glob)**/testing/browser/renderer.txt",
        ":(glob)**/testing/browser/routes.json", ":(glob)**/testing/browser/freezes/**");
  }

  private String git(String... args) throws Exception {
    List<String> command = new java.util.ArrayList<>(List.of("git"));
    command.addAll(List.of(args));
    Process process = new ProcessBuilder(command).directory(repo.toFile()).redirectErrorStream(true).start();
    String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(process.waitFor(30, TimeUnit.SECONDS));
    assertEquals(0, process.exitValue(), out);
    return out;
  }

  @Test
  public void aFailedPushFailsTheScript() throws Exception {
    Files.createDirectories(repo.resolve(".baselines"));
    Result run = run(Map.of("QITS_FAIL", "push"));
    assertEquals(7, run.exit, "the CLI's own code: " + run.output);
    assertTrue(Files.readAllLines(log).contains(PUSH), run.output);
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
