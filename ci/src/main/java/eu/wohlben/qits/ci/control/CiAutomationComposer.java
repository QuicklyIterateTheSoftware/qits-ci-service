package eu.wohlben.qits.ci.control;

import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Composes a release-request automation's <b>kind file</b> into the platform trigger that runs it.
 *
 * <p>qits-maintenance runs one automation per kind on every fold of a release request — the
 * screenshot baselines today, more regenerations after it — and every one of them has the same
 * frame: read a fold, regenerate something, commit only what the kind owns, push one maintenance
 * branch. The frame is platform process, so it is written here, once, in Java; a kind contributes
 * only what differs. A kind file, {@code ci/src/main/resources/platform-pipelines/automations/
 * <kind>.yml}, declares exactly:
 *
 * <ul>
 *   <li>{@code image} — optional and <b>ignored</b> (epic qits-1481): every step runs in the run's
 *       {@code qits/build-images/ci-slot} container. No packaged kind file declares it any more;
 *   <li>{@code timeout-seconds} — the step's deadline;
 *   <li>{@code script} — the regeneration, with no ref handling and no commit code;
 *   <li>{@code qits-cli} — optional, and only ever {@code true}: the pinned qits CLI is fetched
 *       and put on {@code PATH} for the script. The text is {@link CiReleaseComposer#cliFetch}'s —
 *       the one download the release prelude and the QA report hook spend too — in its {@link
 *       CiReleaseComposer.CliFetch#AUTOMATION} form, which is HARD: the kind cannot run without the
 *       CLI, so no package, no version, no curl/wget or a failed download ends the step 1 with
 *       {@code the qits CLI could not be fetched}. A kind without the key is composed exactly as
 *       if the key did not exist, and pays nothing.
 *   <li>{@code commit-type} — optional, a lowercase word ({@code [a-z]+}): the kind writes its
 *       OWN commit message, under that conventional-commit type. See below; a kind without the key
 *       is composed exactly as if the key did not exist.
 *   <li>{@code user} — optional, a passwd name or a bare uid ({@code [a-z0-9_][a-z0-9_-]*}): the
 *       composed step's {@code user:}, the one moment a step container's user can be chosen (see
 *       {@link CiConfigSchema}'s {@code user}). A kind whose script runs a test suite needs it: the
 *       estate's Quarkus tests start zonky's embedded postgres, whose initdb refuses uid 0, so the
 *       {@code golden-recordings-maven} kind (qits-1516) runs as maven-base's {@code build} user,
 *       exactly as java-service's QA step does, and so does the {@code entity-exposure} kind
 *       (qits-1958), which runs one test of that suite. A kind without the key is composed exactly as if
 *       the key did not exist, and runs as the image's own user.
 *   <li>{@code build} — optional, and only ever {@code true} (qits-1377): exactly what {@code build:
 *       true} means on a slot step ({@link CiConfigSchema}'s {@code build}). The composed step
 *       declares {@code build: true} itself, and its prelude carries {@link
 *       CiReleaseComposer#buildEnvironment}'s text — the one a slot step gets, not a copy: {@code
 *       $BUILDKIT_HOST} demanded before the kind's script runs, and the run's credential written to
 *       {@code /tmp/qits-client-id} and {@code /tmp/qits-client-secret} for a buildctl {@code
 *       --secret}. The {@code cli-tapes} kind needs it: the repository's {@code tapes/prepare.sh}
 *       builds the native binary the tapes play through the platform builder. A kind without the
 *       key is composed exactly as if the key did not exist.
 * </ul>
 *
 * <p>Anything else is a {@link CiConfigException} naming the file, and so a boot error: a kind file
 * is packaged ({@link CiPlatformPipelines}), and a key nobody reads is a decision somebody thought
 * they had made.
 *
 * <h2>The composed trigger</h2>
 *
 * <p>{@code event: ReleaseRequestAutomation}, {@code when: [{kind: {exact: <kind>}}]} — the kind is
 * the file's name, never declared inside it — and one step: <b>prelude + the kind's script as DATA +
 * postlude</b>.
 *
 * <p><b>No {@code checkout:}, on purpose.</b> The step fetches the fold itself, so the run is
 * recorded at the target's {@code main} head. A run recorded at the fold sha would publish a {@code
 * BuildSuccessful} or {@code BuildFailed} that qits-projects' CI gate reads as the fold's own
 * verdict. The daemon's worktree, and the submodules it materialises from {@code .gitmodules}, are
 * nevertheless prepared at the payload's {@code foldSha} ({@code CiSlotSpecs.worktreeSha},
 * qits-1836): at {@code main}'s head a fold that renames a submodule failed worktree preparation
 * cloning a repository that no longer exists. So the prelude's checkout of {@code FETCH_HEAD} below
 * lands on the commit the worktree already sits at.
 *
 * <p>The <b>prelude</b> refuses every payload value rather than quoting it, in the style of {@code
 * maintenance-bump.yml}: {@code kind} is {@code [a-z0-9-]+} and this file's; {@code branch} passes
 * the ref charset and sits under {@code maintenance/automations/<kind>/}; {@code baseRef} is under
 * {@code release/}; {@code foldSha} is 40 or 64 lowercase hex; {@code workItem}, when sent, is
 * {@code [A-Za-z0-9-]+}; {@code commitPaths} is a non-empty array of plain relative paths, each
 * optionally {@code :(glob)}-prefixed, with no {@code ..} and no leading {@code /}. It then fetches
 * {@code refs/heads/<baseRef>} — a branch that is not there fails saying so — and refuses with
 * {@code superseded before start} unless the fold is
 * still {@code foldSha} — a newer fold has its own automation coming — checks it out, makes {@code
 * HOME} writable, and settles the commit subject's work item (the payload's, else the newest one the
 * fold's subjects name).
 *
 * <p>The <b>kind's script</b> is written through a quoted heredoc and run as a child shell, for the
 * reasons {@link CiReleaseComposer} gives: nothing in it is expanded on the way in, it cannot unset
 * the wrapper's {@code -eu}, an {@code exit 0} ends the script rather than the step — and, here, it
 * cannot reassign {@code branch} or the staged paths the postlude spends.
 *
 * <p><b>Every file the step writes lives in a directory of its own run</b> (qits-1563). The prelude
 * makes it with {@code mktemp -d} under {@code ${TMPDIR:-/tmp}} before anything is written, and the
 * kind's script, the commit paths, the message, the tickets, the composed commit message and the
 * outside-paths list all go under it. They used to be fixed {@code /tmp/qits-automation*} paths,
 * and bash reads a script as it runs it, seeking back to its offset after every command: a second
 * composed step in the same container — this repository's own suite, run by a {@code
 * golden-recordings-maven} automation — rewrote {@code /tmp/qits-automation.sh} under the running
 * one, which resumed at its old offset in the new text and died on {@code syntax error near
 * unexpected token}. The directory's name is a plain shell variable of the wrapper, never exported:
 * the kind's script runs as a child and cannot move what the postlude reads.
 *
 * <p>The <b>postlude</b> stages <b>only</b> the payload's {@code commitPaths} ({@code git add -A
 * --}), commits {@code chore(<item>): update <kind words>} ({@code chore(platform): update <kind
 * words>} with no item — qits-706: {@code platform} is a scope, not a work item, and reads true
 * when neither the caller nor the fold's own history named one; a bare {@code chore: ...} is a
 * subject qits-githost refuses outright) (or the kind's own message, below) unless the {@code
 * --ignore-submodules=none} guard finds nothing staged — then it prints {@code unchanged at fold
 * <sha> (<base>): the <kind> regeneration changed nothing under the commit paths} and exits 0 —
 * and makes a plain push, never forced, to {@code HEAD:refs/heads/<branch>}. A rejected push
 * fetches the branch: a tip whose one parent is the fold and whose tree is this step's is the same
 * step executed again after its first execution pushed (a runner re-dispatch), so it prints {@code
 * already pushed: <branch> at <sha> carries the same content (fold <sha> of <base>)} and is green,
 * the branch having moved as a fresh push would have moved it. A genuine ref rejection ({@code
 * [rejected]}, {@code non-fast-forward}, {@code fetch first}, {@code stale info}) means the fold no
 * longer contains the branch, and the step fails saying so; a push the git host instead refused by
 * HTTP status (qits-2512, below) says that instead. It ends {@code pushed <sha> to <branch> (fold
 * <sha> of <base>)}.
 *
 * <p><b>Both endings name the fold, and both report what they did not commit</b> (qits-1687). The
 * CI service keeps only a step's last lines, so a bare {@code unchanged} read beside a run list's
 * {@code main@<head>} label once let a person conclude a step had built {@code main} rather than
 * the fold it actually ran against — every ending above now carries the fold's first twelve hex
 * digits and the {@code baseRef} it ran at, so the tail says which fold on its own. And right
 * before either ending, the postlude lists every path {@code git status --porcelain
 * --untracked-files=all --ignore-submodules=none} finds that is <em>not</em> staged — a worktree
 * change or an untracked ({@code ??}) entry, since a staged one is what this run is about to
 * commit — under a {@code changed outside the commit paths, not committed by this kind:} header,
 * up to twenty paths indented two spaces, {@code ... and N more} past the cap, and one sentence
 * naming the fix: a stale file there is fixed by a commit on a source branch, not by a re-run of
 * the kind. The incident this closes: {@code golden-recordings-maven} rewrote a golden master
 * outside its own {@code :(glob)pacts/*.json} path, the step's whole tail read {@code unchanged:
 * the golden-recordings-maven regeneration changed nothing under the commit paths}, and nothing
 * in it said that anything had been written at all.
 *
 * <p><b>The git host is allowed a bad moment</b> (qits-1253). The fold fetch, the push and the
 * already-pushed fetch go through {@link #GIT_NET}: a 5xx or a dropped connection is tried three
 * times, 2s then 5s apart, and one that outlasts them is said as the host's — {@code the git host
 * is unavailable} in the prelude, {@code the git host did not answer the push} in the postlude, each
 * asking for a re-run — never as a missing branch or a fold that dropped the branch.
 *
 * <p><b>A push the git host refuses by HTTP status is not a verdict about the fold either</b>
 * (qits-2512). Run 9f14a7ab's push met a 413 — the host's own request-body-size limit — and the
 * postlude's already-pushed fetch found nothing, so the step fell through to {@code rejected - the
 * fold no longer contains it}: a cause the git host never gave, for a request it refused outright.
 * The push's own words are read a second time, after the already-pushed check and the transient
 * one: a genuine ref rejection still reads as the fold having moved, but a status the ref words do
 * not explain — {@code returned error: <nnn>} or {@code HTTP <nnn>}, 413 included — is named as the
 * git host's own refusal, {@code the git host refused the push to <branch> with HTTP <status>;
 * nothing was pushed}, and the step still fails, since nothing reached the branch either way.
 *
 * <h2>A kind that says what it changed: {@code commit-type}</h2>
 *
 * <p>{@code update <kind words>} is a true subject for a regeneration — the diagram, the baselines —
 * because what it changed is the kind. It is not one for a kind whose payload decides what moves:
 * the {@code dependency-bump} kind (qits-1133) applies N pin moves and its commit has always read
 * {@code bump(<item>): N dependencies}, the subject qits-maintenance and every reader of a
 * repository's log already know. A fixed template cannot count, so such a kind declares {@code
 * commit-type: bump} and writes the rest itself: the step exports {@value #MESSAGE_ENV} naming
 * a file in the run's own directory, the script writes the DESCRIPTION there on its first line
 * and, optionally, a body after it, and the postlude commits {@code <type>(<item>): <description>}
 * — {@code <type>(platform): <description>} with no item (qits-706: the same reason the untyped
 * subject above falls back to {@code platform} rather than dropping the scope — a bare {@code
 * <type>: ...} is a subject qits-githost refuses, and {@code bump(platform): N dependencies}
 * still fits the fixed {@code bump(<scope>): N dependencies} variant) — with that body below a
 * blank line. <b>The type and the scope stay the platform's</b>: the type is the kind file's, the
 * item is the prelude's, and a script can no more pick either than it can pick the branch. A
 * changed tree with no description is a failed step naming the variable, never a commit with an
 * empty subject; the file is only read once the guard has found something staged, so a run with
 * nothing to commit needs no message at all.
 *
 * <p><b>The tickets a commit carries head its subject</b> (qits-893). A dependency bump pulls in
 * internal releases, and their changelogs name the tickets that shipped in them: the bump commit
 * should be found by those tickets the way the work itself is. So the step also exports {@value
 * #TICKETS_ENV} naming a second file in the run's own directory, and a script that knows the
 * tickets — {@code dependency-bump} reads them off {@code qits changelog bump-message} — writes
 * them there, separated by single spaces. A script only ever names either file by its variable.
 * The postlude then commits {@code chore(<id>, <id>): <type>(<item>): <description>} ({@code
 * chore(<ids>): <type>(platform): <description>} with no item): the tickets head the subject, and
 * <b>the type and the item stay the platform's</b>, untouched behind them. The file is optional —
 * absent or empty is the plain subject — but what it says is refused rather than quoted: anything but
 * work items ({@code [A-Za-z0-9][A-Za-z0-9-]*-[0-9]{1,18}}) separated by single spaces fails the
 * step with a sentence naming the variable. The commit is {@code --cleanup=verbatim}, because a
 * changelog body carries {@code # <version>} headings that git's default cleanup would strip as
 * comments.
 *
 * <p>Every line of the mechanism is emitted only for a kind declaring the key, which is what keeps
 * every other kind's composed text byte-identical ({@code
 * composed/automation-screenshot-baselines.yml} holds that).
 *
 * <p><b>The payload is read with {@code jq}</b>, so a kind's image must carry it; one without it is
 * refused in the prelude with a sentence naming the image. Every platform image a kind runs on
 * today ({@code node-browser-base}, {@code maven-base}) does.
 *
 * <p>A pure function: inputs in, one string out, the same string every time.
 */
public final class CiAutomationComposer {

  /** The event qits-maintenance sends to run one automation kind on one release request's fold. */
  public static final String EVENT = "ReleaseRequestAutomation";

  /** The payload field the composed {@code when:} selects on, and the prelude re-checks. */
  public static final String KIND_FIELD = "kind";

  /** What a kind — and so a kind file's name — may spell. */
  public static final Pattern KIND = Pattern.compile("[a-z0-9-]+");

  static final String IMAGE_KEY = "image";

  static final String TIMEOUT_KEY = "timeout-seconds";

  static final String SCRIPT_KEY = "script";

  static final String QITS_CLI_KEY = "qits-cli";

  static final String COMMIT_TYPE_KEY = "commit-type";

  static final String USER_KEY = "user";

  static final String BUILD_KEY = "build";

  /** The whole kind-file vocabulary. Anything else is an error naming the file. */
  static final Set<String> KEYS =
      Set.of(
          IMAGE_KEY, TIMEOUT_KEY, SCRIPT_KEY, QITS_CLI_KEY, COMMIT_TYPE_KEY, USER_KEY, BUILD_KEY);

  /**
   * What a {@code user} may spell: {@link CiConfigSchema}'s own step {@code user:} charset, so the
   * composed document is never one its parser refuses.
   */
  static final Pattern USER = Pattern.compile("[a-z0-9_][a-z0-9_-]*");

  /** What a {@code commit-type} may spell: a conventional-commit type, nothing more. */
  static final Pattern COMMIT_TYPE = Pattern.compile("[a-z]+");

  /**
   * The wrapper's variable holding this run's private directory (qits-1563): {@code mktemp -d}'s
   * answer, made in the prelude before anything is written. Not exported, so the kind's script —
   * a child process — cannot move what the postlude reads.
   */
  static final String DIR_VAR = "qits_automation_dir";

  /** The {@code mktemp -d} template of {@link #DIR_VAR}: under {@code $TMPDIR}, else /tmp. */
  static final String DIR_TEMPLATE = "${TMPDIR:-/tmp}/qits-automation.XXXXXX";

  // Every per-run file below is a double-quoted shell word under DIR_VAR, emitted as is.

  /** Where a {@code commit-type} kind's script writes its commit description and body. */
  static final String MESSAGE_FILE = "\"$" + DIR_VAR + "/message\"";

  /** The variable naming {@link #MESSAGE_FILE} to a {@code commit-type} kind's script. */
  static final String MESSAGE_ENV = "QITS_AUTOMATION_MESSAGE";

  /** Where a {@code commit-type} kind's script may write the tickets heading its subject. */
  static final String TICKETS_FILE = "\"$" + DIR_VAR + "/tickets\"";

  /** The variable naming {@link #TICKETS_FILE} to a {@code commit-type} kind's script. */
  static final String TICKETS_ENV = "QITS_AUTOMATION_TICKETS";

  /** What {@link #TICKETS_FILE} may hold: work items, separated by single spaces. */
  static final String TICKETS_ERE =
      "[A-Za-z0-9][A-Za-z0-9-]*-[0-9]{1,18}( [A-Za-z0-9][A-Za-z0-9-]*-[0-9]{1,18})*";

  /** Where the postlude composes a {@code commit-type} kind's whole message for {@code -F}. */
  static final String COMMIT_MESSAGE = "\"$" + DIR_VAR + "/commit\"";

  /** Where the composed step writes the kind's script before running it. */
  static final String KIND_SCRIPT = "\"$" + DIR_VAR + "/script.sh\"";

  /** The quoted heredoc delimiter. A script containing it as a line is refused. */
  static final String HEREDOC_DELIMITER = "QITS_AUTOMATION_EOF";

  /** Where the prelude writes the validated {@code commitPaths}, one per line, for the postlude. */
  static final String COMMIT_PATHS = "\"$" + DIR_VAR + "/paths\"";

  /**
   * Where the postlude writes every path the run touched outside {@link #COMMIT_PATHS} and did
   * not stage, one per line as {@code git status --porcelain} printed it (qits-1687).
   */
  static final String OUTSIDE_PATHS = "\"$" + DIR_VAR + "/outside\"";

  /** How many outside paths the postlude lists before it says {@code ... and N more}. */
  static final int OUTSIDE_PATHS_SHOWN = 20;

  /**
   * The step's one way to reach the git host (qits-1253): {@code git_net <git args>} runs git, prints
   * what it said to stderr, and tries again — three attempts, 2s then 5s apart — only when git
   * failed AND said something a flaky host says (a 5xx, an unresolved host, a refused, reset or
   * timed-out connection, an early EOF, a failed RPC). A rejection, a missing ref and a 4xx
   * are answers, never retried. It returns git's last status and leaves its last words in {@code
   * $git_net_out}, so {@code git_net_transient} tells a caller which kind of failure it got and
   * {@code git_net_last} quotes it.
   *
   * <p>Run 135af4fc's dependency-bump push met a 503; the postlude's already-pushed fetch met it too
   * with its stderr thrown away, and the step blamed the fold ("rejected - the fold no longer
   * contains it") for a host that had not answered. Nothing re-runs an automation by itself, so the
   * release request sat held until a person did. POSIX sh, every call inside an {@code if}: the step
   * runs under {@code sh -eu} on images with no bash.
   */
  static final String GIT_NET =
      """
      # qits-1253: a git host answering 5xx, refusing or dropping a connection is a moment, not a
      # verdict - three attempts, 2s then 5s apart. A rejection, a missing ref or a 4xx is an
      # answer and is never retried. Callers read git_net_transient and git_net_last afterwards.
      git_net_out=
      git_net() {
        git_net_attempt=1
        while :; do
          git_net_status=0
          git_net_out=$(git "$@" 2>&1) || git_net_status=$?
          if [ -n "$git_net_out" ]; then printf '%s\\n' "$git_net_out" >&2; fi
          if [ "$git_net_status" -eq 0 ] || ! git_net_transient || [ "$git_net_attempt" -ge 3 ]; then
            return "$git_net_status"
          fi
          if [ "$git_net_attempt" -eq 1 ]; then git_net_delay=2; else git_net_delay=5; fi
          echo "git $1: the git host failed (attempt $git_net_attempt of 3); retrying in ${git_net_delay}s" >&2
          sleep "$git_net_delay"
          git_net_attempt=$((git_net_attempt + 1))
        done
      }
      git_net_transient() {
        # An answer first: a push refused with a 4xx says "RPC failed" too.
        if printf '%s\\n' "$git_net_out" \\
            | grep -Eqi '\\[rejected\\]|non-fast-forward|fetch first|couldn.t find remote ref|returned error: 4[0-9][0-9]|HTTP 4[0-9][0-9]'; then
          return 1
        fi
        printf '%s\\n' "$git_net_out" \\
          | grep -Eqi 'The requested URL returned error: 5[0-9][0-9]|Could not resolve host|Connection refused|Connection reset|Connection timed out|Operation timed out|early EOF|RPC failed|unexpected disconnect'
      }
      git_net_last() {
        printf '%s\\n' "$git_net_out" | sed '/^[[:space:]]*$/d' | tail -n 1
      }
      """;

  private CiAutomationComposer() {}

  /**
   * Composes one kind file.
   *
   * @param kind the kind the file is packaged as
   * @param configPath the file's path, which must be {@code .../<kind>.yml}; errors name it
   * @param content the kind file's text
   * @return the trigger document
   * @throws CiConfigException naming {@code configPath} when the kind is implausible or not the
   *     file's name, or the file declares an unknown key or an unusable value
   */
  public static String compose(String kind, String configPath, String content) {
    if (kind == null || !KIND.matcher(kind).matches()) {
      throw new CiConfigException(
          configPath + ": '" + kind + "' is not a kind — a kind file's name is [a-z0-9-]+.yml");
    }
    String fileName = configPath.substring(configPath.lastIndexOf('/') + 1);
    if (!fileName.equals(kind + ".yml")) {
      throw new CiConfigException(
          configPath
              + ": is composed as kind '"
              + kind
              + "', but a kind is its file's name — rename the file "
              + kind
              + ".yml");
    }
    Map<?, ?> root;
    try {
      root = CiConfigSchema.load(content, true);
    } catch (CiConfigException e) {
      throw new CiConfigException(configPath + ": " + e.getMessage(), e);
    }
    if (root == null) {
      throw new CiConfigException(configPath + ": an empty kind file declares no automation");
    }
    Set<String> unknown = new TreeSet<>();
    for (Object key : root.keySet()) {
      if (!(key instanceof String name) || !KEYS.contains(name)) {
        unknown.add(String.valueOf(key));
      }
    }
    if (!unknown.isEmpty()) {
      throw new CiConfigException(
          configPath
              + ": unknown key(s) "
              + unknown
              + " — a kind file declares only "
              + new TreeSet<>(KEYS)
              + "; the event, selection, refs and commit are composed by qits-ci");
    }
    // Ignored (epic qits-1481): every step runs in the run's ci-slot container.
    String image = root.get(IMAGE_KEY) instanceof String declared ? declared : null;
    int timeout = requireTimeout(root, configPath);
    String script = requireText(root, SCRIPT_KEY, configPath);
    boolean qitsCli =
        optionalTrue(root, QITS_CLI_KEY, configPath, "a kind that needs no qits CLI");
    boolean build =
        optionalTrue(
            root, BUILD_KEY, configPath, "a kind that builds nothing through the platform builder");
    String commitType = optionalCommitType(root, configPath);
    String user = optionalUser(root, configPath);
    for (String line : script.split("\n", -1)) {
      if (line.strip().equals(HEREDOC_DELIMITER)) {
        throw new CiConfigException(
            configPath
                + ": the script contains the line "
                + HEREDOC_DELIMITER
                + ", which would end the heredoc it is written through");
      }
    }

    StringBuilder out = new StringBuilder();
    out.append("# Composed by qits-ci from ").append(configPath).append(".\n");
    out.append("# Generated: this text is never committed. Edit the kind file.\n");
    out.append("event: ").append(EVENT).append('\n');
    out.append("when:\n");
    out.append("  - ").append(KIND_FIELD).append(": { exact: ").append(scalar(kind)).append(" }\n");
    out.append("steps:\n");
    // The one step is named after its kind (qits-757): that is what the run's step tile shows, and
    // the kind is exactly what the step does. KIND has already bounded its characters to
    // [a-z0-9-]+; a kind longer than a name may be simply goes unnamed.
    String lead = "  - ";
    if (kind.length() <= CiConfigSchema.MAX_STEP_NAME_LENGTH) {
      out.append(lead).append("name: ").append(scalar(kind)).append('\n');
      lead = "    ";
    }
    if (user != null) {
      out.append(lead).append("user: ").append(user).append('\n');
      lead = "    ";
    }
    out.append(lead).append("timeout-seconds: ").append(timeout).append('\n');
    if (build) {
      out.append("    build: true\n");
    }
    out.append("    script: |\n");
    block(out, step(kind, image, script, qitsCli, commitType, build), "      ");
    return out.toString();
  }

  /** The one step of a kind that declares no {@code commit-type}. */
  static String step(String kind, String image, String script, boolean qitsCli) {
    return step(kind, image, script, qitsCli, null);
  }

  /**
   * The one step: prelude, the kind's script as data, postlude.
   *
   * @param commitType the kind file's {@code commit-type}, or null for {@code chore(<item>): update
   *     <kind words>}
   */
  static String step(
      String kind, String image, String script, boolean qitsCli, String commitType) {
    return step(kind, image, script, qitsCli, commitType, false);
  }

  /**
   * The one step, with the kind file's {@code build} (qits-1377): true adds {@link
   * CiReleaseComposer#buildEnvironment}'s text after the CLI fetch and before the kind's script,
   * and nothing else.
   */
  static String step(
      String kind,
      String image,
      String script,
      boolean qitsCli,
      String commitType,
      boolean build) {
    String words = kind.replace('-', ' ');
    StringBuilder out = new StringBuilder();
    out.append("set -eu\n");
    out.append("# --- platform prelude: the ").append(kind).append(" automation ---\n");
    out.append(
        ": \"${QITS_DOMAIN:?this step was told no QITS_DOMAIN, so it has no platform address}\"\n");
    CiReleaseComposer.cacheSizes(out);
    out.append("if ! command -v jq > /dev/null 2>&1; then\n");
    out.append("  echo ")
        .append(
            shellQuote(
                "qits-ci: the image for this step ("
                    + CiSlot.IMAGE_REPOSITORY
                    + ") has no jq, so the automation payload cannot be read"))
        .append(" >&2\n");
    out.append("  exit 1\n");
    out.append("fi\n");
    // Every value is read as a string or not at all: a number or an object is refused by jq here,
    // and an absent field is "" and refused by the charset below - except workItem, where absent
    // is allowed.
    out.append("field() {\n");
    out.append(
        "  printf '%s' \"$QITS_EVENT_PAYLOAD\" | jq -r --arg f \"$1\" '.[$f] // \"\" | if type =="
            + " \"string\" then . else error(\"refusing a payload whose \\($f) is not a string\")"
            + " end'\n");
    out.append("}\n");
    out.append("expected_kind=").append(quote(kind)).append('\n');
    out.append("kind=$(field kind) || exit 1\n");
    out.append("branch=$(field branch) || exit 1\n");
    out.append("base=$(field baseRef) || exit 1\n");
    out.append("fold=$(field foldSha) || exit 1\n");
    out.append("item=$(field workItem) || exit 1\n");
    // Refused rather than quoted: every value below reaches an argv, a ref or a commit subject.
    out.append(
        "case \"$kind\" in ''|*[!a-z0-9-]*) echo \"refusing an implausible kind: $kind\" >&2;"
            + " exit 1 ;; esac\n");
    out.append("if [ \"$kind\" != \"$expected_kind\" ]; then\n");
    out.append(
        "  echo \"refusing a $kind payload: this step is composed from the $expected_kind kind"
            + " file\" >&2\n");
    out.append("  exit 1\n");
    out.append("fi\n");
    out.append("for ref in \"$branch\" \"$base\"; do\n");
    out.append("  case \"$ref\" in\n");
    out.append(
        "    ''|-*|*..*|*[!0-9A-Za-z._/-]*) echo \"refusing an implausible ref: $ref\" >&2;"
            + " exit 1 ;;\n");
    out.append("  esac\n");
    out.append("done\n");
    out.append("case \"$branch\" in\n");
    out.append("  \"maintenance/automations/$kind/\"?*) ;;\n");
    out.append(
        "  *) echo \"refusing an automation branch outside maintenance/automations/$kind/:"
            + " $branch\" >&2; exit 1 ;;\n");
    out.append("esac\n");
    out.append("case \"$base\" in\n");
    out.append("  release/?*) ;;\n");
    out.append(
        "  *) echo \"refusing a base that is not a release request's fold: $base\" >&2;"
            + " exit 1 ;;\n");
    out.append("esac\n");
    // A commit name and nothing else: sha-1 or sha-256, lowercase, as rev-parse prints it.
    out.append("case \"$fold\" in\n");
    out.append(
        "  ''|*[!0-9a-f]*) echo \"refusing an implausible foldSha: $fold\" >&2; exit 1 ;;\n");
    out.append("esac\n");
    out.append("if [ ${#fold} -ne 40 ] && [ ${#fold} -ne 64 ]; then\n");
    out.append("  echo \"refusing an implausible foldSha: $fold\" >&2\n");
    out.append("  exit 1\n");
    out.append("fi\n");
    out.append(
        "case \"$item\" in *[!0-9A-Za-z-]*) echo \"refusing an implausible work item: $item\""
            + " >&2; exit 1 ;; esac\n");
    // This run's own directory, before anything is written (qits-1563): every file below lives
    // in it, so a second composed step in the same container - a suite this step runs, say - can
    // never rewrite the script bash is reading, nor the paths the postlude stages.
    out.append(DIR_VAR)
        .append("=$(mktemp -d \"")
        .append(DIR_TEMPLATE)
        .append("\") || {\n");
    out.append(
        "  echo \"qits-ci: no private directory could be made under ${TMPDIR:-/tmp} for this"
            + " automation's files\" >&2\n");
    out.append("  exit 1\n");
    out.append("}\n");
    // The paths this run may commit, one per line for the postlude. A string carrying a newline
    // would become two lines, so it is refused with the rest.
    out.append("printf '%s' \"$QITS_EVENT_PAYLOAD\" | jq -r '\n");
    out.append("  .commitPaths\n");
    out.append(
        "  | if type == \"array\" and length > 0"
            + " and all(.[]; type == \"string\" and (contains(\"\\n\") | not))\n");
    out.append("    then .[]\n");
    out.append(
        "    else error(\"refusing a payload whose commitPaths is not a non-empty array of"
            + " paths\") end' > ")
        .append(COMMIT_PATHS)
        .append(" || exit 1\n");
    out.append("while IFS= read -r path; do\n");
    out.append("  rest=${path#':(glob)'}\n");
    out.append("  case \"$rest\" in\n");
    out.append(
        "    ''|/*|-*|*..*|*[!0-9A-Za-z._/*-]*) echo \"refusing an implausible commit path:"
            + " $path\" >&2; exit 1 ;;\n");
    out.append("  esac\n");
    out.append("done < ").append(COMMIT_PATHS).append('\n');
    // The fold, and only the fold this run was sent for: a newer one has its own automation coming,
    // and a commit built on an older one would be pushed onto a branch the fold no longer is.
    // A missing branch is said in words (qits-1167): git's own "couldn't find remote ref" names no
    // cause, and the cause is never this run. qits-projects folds the request again when its
    // backing branch is deleted, so a re-run after that re-fold finds it. A git host that did not
    // answer is not a missing branch (qits-1253): git_net retries it, and what is left is said as
    // the host's, since the same re-run then finds the branch where it always was.
    out.append(GIT_NET);
    out.append("if ! git_net fetch -q \"$QITS_CI_REPOSITORY_URL\" \"refs/heads/$base\"; then\n");
    out.append("  if git_net_transient; then\n");
    out.append(
        "    echo \"the git host is unavailable: $base could not be fetched for the fold $fold"
            + " ($(git_net_last)); re-run this automation\" >&2\n");
    out.append("    exit 1\n");
    out.append("  fi\n");
    out.append(
        "  echo \"the fold's branch is missing: $base is not on the git host, so the fold $fold"
            + " cannot be fetched. Something deleted the release request's backing branch after"
            + " it was folded; re-run this automation once the request has folded again\" >&2\n");
    out.append("  exit 1\n");
    out.append("fi\n");
    out.append("head=$(git rev-parse --verify 'FETCH_HEAD^{commit}')\n");
    out.append("if [ \"$head\" != \"$fold\" ]; then\n");
    out.append(
        "  echo \"superseded before start: $base is at $head, not at the fold $fold this run was"
            + " sent for\" >&2\n");
    out.append("  exit 1\n");
    out.append("fi\n");
    out.append("git checkout -q --detach FETCH_HEAD\n");
    // npm, a renderer, a generator: every regeneration runs unattended as any user and needs a
    // writable HOME. Exported, so the kind's script inherits it.
    out.append("[ -n \"${HOME:-}\" ] && [ -w \"$HOME\" ] || export HOME=/tmp\n");
    // The scope of the commit subject: the caller's work item, else the newest one the fold's own
    // commits name — the FIRST of a multi-id scope (`chore(qits-1, qits-2): x`), which used to match
    // nothing at all and fall through to an older single-id subject.
    out.append("if [ -z \"$item\" ]; then\n");
    out.append("  item=$(git log -n 200 --format=%s 2>/dev/null \\\n");
    out.append(
        "    | sed -nE 's/^[A-Za-z][A-Za-z0-9_\\/.-]*\\(([A-Za-z0-9][A-Za-z0-9-]*-[0-9]{1,18})"
            + "(, *[A-Za-z0-9][A-Za-z0-9-]*-[0-9]{1,18})*\\)!?: .*/\\1/p' \\\n");
    out.append("    | head -n 1)\n");
    out.append("fi\n");
    if (qitsCli) {
      out.append("# --- the qits CLI, pinned, on PATH: this kind declares qits-cli: true ---\n");
      CiReleaseComposer.cliFetch(out, image, CiReleaseComposer.CliFetch.AUTOMATION);
    }
    if (build) {
      out.append("# --- the platform builder: this kind declares build: true ---\n");
      CiReleaseComposer.buildEnvironment(out, true, false);
    }
    if (commitType != null) {
      // The kind writes its own description, into this run's fresh directory: a stale file from
      // nobody is never read as one.
      out.append("export ").append(MESSAGE_ENV).append('=').append(MESSAGE_FILE).append('\n');
      out.append("export ").append(TICKETS_ENV).append('=').append(TICKETS_FILE).append('\n');
    }
    out.append("# --- the kind's script, run as data ---\n");
    out.append("cat > ").append(KIND_SCRIPT).append(" <<'").append(HEREDOC_DELIMITER).append("'\n");
    out.append(script.endsWith("\n") ? script : script + "\n");
    out.append(HEREDOC_DELIMITER).append('\n');
    out.append("if command -v bash > /dev/null 2>&1; then\n");
    out.append("  bash -eu ").append(KIND_SCRIPT).append('\n');
    out.append("else\n");
    out.append("  sh -eu ").append(KIND_SCRIPT).append('\n');
    out.append("fi\n");
    out.append("# --- platform postlude: commit only the payload's paths, push plainly ---\n");
    // The fold's first twelve hex digits, named on every ending below (qits-1687): the CI service
    // keeps only a step's tail, and a bare "unchanged" read beside a run list's "main@<head>"
    // label once let a person believe a step had built main rather than the fold it ran against.
    out.append("fold12=$(printf '%s' \"$fold\" | cut -c1-12)\n");
    // A path that matches nothing - no file in the tree, none in the index - would make `git add`
    // fail the whole step, so it is left out: there is nothing under it to commit. An ignored,
    // untracked file is left out the same way rather than refused.
    out.append("set --\n");
    out.append("while IFS= read -r path; do\n");
    out.append(
        "  if [ -n \"$(git ls-files --cached --others --exclude-standard -- \"$path\" | head -n"
            + " 1)\" ]; then\n");
    out.append("    set -- \"$@\" \"$path\"\n");
    out.append("  fi\n");
    out.append("done < ").append(COMMIT_PATHS).append('\n');
    out.append("if [ $# -gt 0 ]; then\n");
    out.append("  git add -A -- \"$@\"\n");
    out.append("fi\n");
    // qits-1687: everything the run touched outside the commit paths and left uncommitted - a
    // worktree change or an untracked ("??") entry, never a staged one, since a staged path is
    // what this run is about to commit. Reported on every green ending, before its final line, so
    // a person reading only the step's tail can see a rewrite nothing here owns (the incident:
    // golden-recordings-maven rewrote a golden master outside its own commit path and the step's
    // whole tail said only "unchanged").
    out.append("git status --porcelain --untracked-files=all --ignore-submodules=none \\\n");
    out.append("  | grep -v '^. ' | cut -c4- > ").append(OUTSIDE_PATHS).append(" || true\n");
    out.append("qits_report_outside() {\n");
    out.append("  if [ -s ").append(OUTSIDE_PATHS).append(" ]; then\n");
    out.append("    echo 'changed outside the commit paths, not committed by this kind:'\n");
    out.append("    sed -n '1,").append(OUTSIDE_PATHS_SHOWN).append("p' ").append(OUTSIDE_PATHS)
        .append(" | sed 's/^/  /'\n");
    out.append("    qits_outside_total=$(wc -l < ").append(OUTSIDE_PATHS).append(")\n");
    out.append("    if [ \"$qits_outside_total\" -gt ").append(OUTSIDE_PATHS_SHOWN).append(" ]; then\n");
    out.append("      echo \"  ... and $((qits_outside_total - ")
        .append(OUTSIDE_PATHS_SHOWN)
        .append(")) more\"\n");
    out.append("    fi\n");
    out.append("    echo ")
        .append(
            shellQuote(
                "a stale file there is fixed by a commit on a source branch, not by a re-run of "
                    + kind))
        .append('\n');
    out.append("  fi\n");
    out.append("}\n");
    // --ignore-submodules=none for maintenance-bump.yml's reason: a repository whose .gitmodules
    // says `ignore = all` hides a staged gitlink otherwise.
    out.append("if git diff --cached --quiet --ignore-submodules=none; then\n");
    out.append("  qits_report_outside\n");
    out.append("  echo \"unchanged at fold $fold12 ($base): the ")
        .append(kind)
        .append(" regeneration changed nothing under the commit paths\"\n");
    out.append("  exit 0\n");
    out.append("fi\n");
    out.append("git diff --cached --stat --ignore-submodules=none\n");
    if (commitType == null) {
      out.append("subject=").append(quote("update " + words)).append('\n');
      out.append("if [ -n \"$item\" ]; then\n");
      out.append("  subject=\"chore($item): $subject\"\n");
      out.append("else\n");
      // qits-706: qits-githost refuses every non-merge subject outside its fixed variants, and a
      // bare `chore: ...` fits none of them. `platform` is a scope, not a work item, and reads
      // true: no caller named one, and the fold's own newest 200 subjects named none either.
      out.append("  subject=\"chore(platform): $subject\"\n");
      out.append("fi\n");
      out.append(
          "git -c user.name=\"qits maintenance\" -c user.email=\"maintenance@qits.local\" \\\n");
      out.append("    commit -q -m \"$subject\"\n");
    } else {
      // The description is the script's first line, the body the rest; the type is the kind
      // file's and the scope the prelude's. Read only now: a run with nothing staged owes none.
      out.append("description=$(head -n 1 ").append(MESSAGE_FILE).append(" 2>/dev/null || true)\n");
      out.append("if [ -z \"$description\" ]; then\n");
      out.append("  echo ")
          .append(
              shellQuote(
                  "the "
                      + kind
                      + " script changed the tree but wrote no commit description to $"
                      + MESSAGE_ENV))
          .append(" >&2\n");
      out.append("  exit 1\n");
      out.append("fi\n");
      out.append("if [ -n \"$item\" ]; then\n");
      out.append("  subject=\"").append(commitType).append("($item): $description\"\n");
      out.append("else\n");
      // qits-706: the same refusal, for a typed kind's subject — `bump: ...` fits none of
      // qits-githost's variants either, and `bump(platform): ...` is the BUMP one.
      out.append("  subject=\"").append(commitType).append("(platform): $description\"\n");
      out.append("fi\n");
      // The tickets head the subject; the type and the item behind them stay the platform's. One
      // line of work items and single spaces, or the step fails: they reach the commit subject.
      out.append("tickets=$(cat ").append(TICKETS_FILE).append(" 2>/dev/null || true)\n");
      out.append("if [ -n \"$tickets\" ]; then\n");
      out.append("  newline=$(printf '\\nx')\n");
      out.append("  newline=${newline%x}\n");
      out.append("  case \"$tickets\" in\n");
      out.append("    *\"$newline\"*) tickets_ok=no ;;\n");
      out.append("    *) if printf '%s\\n' \"$tickets\" | grep -Eqx '")
          .append(TICKETS_ERE)
          .append("'; then tickets_ok=yes; else tickets_ok=no; fi ;;\n");
      out.append("  esac\n");
      out.append("  if [ \"$tickets_ok\" != yes ]; then\n");
      out.append("    echo ")
          .append(
              shellQuote(
                  "the "
                      + kind
                      + " script wrote tickets to $"
                      + TICKETS_ENV
                      + " that are not work items separated by single spaces"))
          .append(" >&2\n");
      out.append("    exit 1\n");
      out.append("  fi\n");
      out.append("  subject=\"chore($(printf '%s' \"$tickets\" | sed 's/ /, /g')): $subject\"\n");
      out.append("fi\n");
      out.append("body=$(tail -n +2 ").append(MESSAGE_FILE).append(")\n");
      out.append("{\n");
      out.append("  printf '%s\\n' \"$subject\"\n");
      out.append("  if [ -n \"$body\" ]; then printf '\\n%s\\n' \"$body\"; fi\n");
      out.append("} > ").append(COMMIT_MESSAGE).append('\n');
      out.append(
          "git -c user.name=\"qits maintenance\" -c user.email=\"maintenance@qits.local\" \\\n");
      out.append("    commit -q --cleanup=verbatim -F ").append(COMMIT_MESSAGE).append('\n');
    }
    // Plain, never forced. After the first join the fold contains the branch, so a later run on a
    // newer fold is a fast-forward of it.
    // The push, and the check of what it left, go to $QITS_CI_PUSH_URL, which a lease is given only
    // while a githost toggle is on (qits-3142; remove with qits-3168); unset, it is the clone url.
    out.append(
        "if ! git_net push \"${QITS_CI_PUSH_URL:-$QITS_CI_REPOSITORY_URL}\""
            + " \"HEAD:refs/heads/$branch\"; then\n");
    // Which kind of failure the push was, kept before the fetch below overwrites git_net's words
    // (qits-2512: push_out is the push's own words, read again further down to tell a genuine ref
    // rejection from a host that refused the request by HTTP status).
    out.append("  push_transient=no\n");
    out.append("  push_last=\n");
    out.append("  push_out=\"$git_net_out\"\n");
    out.append("  if git_net_transient; then\n");
    out.append("    push_transient=yes\n");
    out.append("    push_last=$(git_net_last)\n");
    out.append("  fi\n");
    // A step executed again after its first execution pushed - a runner re-dispatch - commits the
    // same content under another sha, and that push is rejected. The branch's tip with the fold as
    // its one parent and our tree is exactly what this step produced: already pushed, and green -
    // the branch moved, which is what qits-maintenance reads as COMMITTED.
    out.append("  remote=\n");
    // A push the host did not answer may still have landed, so the same check runs for it - and
    // its own words are shown now (qits-1253): a 503 here used to vanish into /dev/null.
    out.append(
        "  if git_net fetch -q \"${QITS_CI_PUSH_URL:-$QITS_CI_REPOSITORY_URL}\""
            + " \"refs/heads/$branch\"; then\n");
    out.append("    remote=$(git rev-parse --verify -q 'FETCH_HEAD^{commit}' || true)\n");
    out.append("  fi\n");
    out.append("  if [ -n \"$remote\" ] \\\n");
    out.append("      && [ \"$(git rev-list --parents -n 1 \"$remote\")\" = \"$remote $fold\" ] \\\n");
    out.append(
        "      && [ \"$(git rev-parse \"$remote^{tree}\")\" = \"$(git rev-parse 'HEAD^{tree}')\" ];"
            + " then\n");
    out.append("    qits_report_outside\n");
    out.append(
        "    echo \"already pushed: $branch at $remote carries the same content (fold $fold12 of"
            + " $base)\"\n");
    out.append("    echo \"pushed $remote to $branch (fold $fold12 of $base)\"\n");
    out.append("    exit 0\n");
    out.append("  fi\n");
    // A host that never answered has said nothing about the fold (qits-1253, run 135af4fc).
    out.append("  if [ \"$push_transient\" = yes ]; then\n");
    out.append(
        "    echo \"the git host did not answer the push to $branch ($push_last); re-run this"
            + " automation\" >&2\n");
    out.append("    exit 1\n");
    out.append("  fi\n");
    // qits-2512: run 9f14a7ab's push met a 413 (the git host's own body-size limit) and this step
    // blamed the fold anyway - "rejected - the fold no longer contains it" names a cause the git
    // host never gave, the same shape of mistake qits-1253 fixed for a host that did not answer at
    // all. A GENUINE ref rejection (the branch moved, or something else holds it) is the only
    // case that sentence is true for, so push_out - the push's own words, kept above before the
    // already-pushed fetch overwrote them - is read again to tell the two apart.
    out.append("  if printf '%s\\n' \"$push_out\" \\\n");
    out.append(
        "      | grep -Eqi '\\[rejected\\]|non-fast-forward|fetch first|stale info|couldn.t find"
            + " remote ref'; then\n");
    out.append(
        "    echo \"push to $branch was rejected - the fold no longer contains it; remove the"
            + " branch or join it again\" >&2\n");
    out.append("    exit 1\n");
    out.append("  fi\n");
    // Not a ref rejection: a host that answered with an HTTP status (4xx here, since a 5xx or a
    // dropped connection already took the transient branch above) refused the REQUEST, not the
    // branch. Name the status rather than repeating the fold sentence over it.
    out.append("  push_status=$(printf '%s\\n' \"$push_out\" \\\n");
    out.append(
        "    | grep -Eo 'returned error: [0-9]{3}|HTTP [0-9]{3}' | grep -Eo '[0-9]{3}' | tail -n"
            + " 1)\n");
    out.append("  if [ -n \"$push_status\" ]; then\n");
    out.append(
        "    echo \"the git host refused the push to $branch with HTTP $push_status; nothing was"
            + " pushed\" >&2\n");
    out.append("    exit 1\n");
    out.append("  fi\n");
    // Neither a recognised ref rejection nor a named status: say what used to be said, since the
    // fold IS the likeliest cause left once both of the above are ruled out.
    out.append(
        "  echo \"push to $branch was rejected - the fold no longer contains it; remove the branch"
            + " or join it again\" >&2\n");
    out.append("  exit 1\n");
    out.append("fi\n");
    out.append("qits_report_outside\n");
    out.append("echo \"pushed $(git rev-parse HEAD) to $branch (fold $fold12 of $base)\"\n");
    return out.toString();
  }

  private static String requireText(Map<?, ?> root, String key, String configPath) {
    Object value = root.get(key);
    if (!(value instanceof String text) || text.isBlank()) {
      throw new CiConfigException(
          configPath + ": '" + key + "' is required and must be a non-empty string");
    }
    return text;
  }

  private static int requireTimeout(Map<?, ?> root, String configPath) {
    Object value = root.get(TIMEOUT_KEY);
    if (!(value instanceof Integer seconds) || seconds <= 0) {
      throw new CiConfigException(
          configPath + ": '" + TIMEOUT_KEY + "' is required and must be a positive integer");
    }
    return seconds;
  }

  /**
   * A key that is either absent or {@code true}. Any other value — {@code false} included — is a
   * boot error naming the file: {@code false} would be a key nobody reads, and a string such as
   * {@code "true"} a decision the composer cannot tell apart from a typo.
   */
  private static boolean optionalTrue(
      Map<?, ?> root, String key, String configPath, String absentMeans) {
    if (!root.containsKey(key)) {
      return false;
    }
    if (!Boolean.TRUE.equals(root.get(key))) {
      throw new CiConfigException(
          configPath
              + ": '"
              + key
              + "' may only be true (leave it out for "
              + absentMeans
              + "), not '"
              + root.get(key)
              + "'");
    }
    return true;
  }

  /**
   * The {@code commit-type}, or null when the key is absent. A value that is not a lowercase word is
   * a boot error naming the file: it reaches a commit subject and the composed shell text both.
   */
  private static String optionalCommitType(Map<?, ?> root, String configPath) {
    if (!root.containsKey(COMMIT_TYPE_KEY)) {
      return null;
    }
    Object value = root.get(COMMIT_TYPE_KEY);
    if (!(value instanceof String type) || !COMMIT_TYPE.matcher(type).matches()) {
      throw new CiConfigException(
          configPath
              + ": '"
              + COMMIT_TYPE_KEY
              + "' must be a conventional-commit type, [a-z]+ (leave it out for 'chore(<item>):"
              + " update <kind words>'), not '"
              + value
              + "'");
    }
    return type;
  }

  /**
   * The {@code user}, or null when the key is absent. A value outside {@link #USER} is a boot error
   * naming the file: a mis-spelled user that fell back to root would fail deep inside a test with
   * initdb's own message.
   */
  private static String optionalUser(Map<?, ?> root, String configPath) {
    if (!root.containsKey(USER_KEY)) {
      return null;
    }
    Object value = root.get(USER_KEY);
    if (!(value instanceof String user) || !USER.matcher(user).matches()) {
      throw new CiConfigException(
          configPath
              + ": '"
              + USER_KEY
              + "' must be a lowercase name or a bare uid, "
              + USER.pattern()
              + " (leave it out to run as the image's user), not '"
              + value
              + "'");
    }
    return user;
  }

  /** A YAML single-quoted scalar. */
  private static String scalar(String value) {
    return "'" + value.replace("'", "''") + "'";
  }

  /** A shell single-quoted word for a value already held to a charset without {@code '}. */
  private static String quote(String value) {
    return "'" + value + "'";
  }

  /** A shell single-quoted string for free text — the image, in one diagnostic. */
  private static String shellQuote(String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }

  /** A literal block scalar's body; an empty line stays empty. The first line is {@code set -eu}. */
  private static void block(StringBuilder out, String text, String indent) {
    String body = text.endsWith("\n") ? text.substring(0, text.length() - 1) : text;
    for (String line : body.split("\n", -1)) {
      if (line.isEmpty()) {
        out.append('\n');
      } else {
        out.append(indent).append(line).append('\n');
      }
    }
  }
}
