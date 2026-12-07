package eu.wohlben.qits.ci.control;

import eu.wohlben.qits.ci.control.CiPipeline.CiStepDecl;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The lease's dependency addresses check (qits-3462): a step may not replace a Maven, npm or Go
 * address the lease gives it with a value of its own.
 *
 * <h2>Why</h2>
 *
 * <p>Every CI lease is told where to read dependencies: {@code QITS_MAVEN_REPOSITORY_URL}, {@code
 * QITS_MAVEN_CENTRAL_URL}, {@code QITS_NPM_REGISTRY_URL}, {@code QITS_NPM_PROXY_URL} and {@code
 * GOPROXY}. On a node with the artifacts mirror on, the runner points them at the node mirror over
 * plain http, and the lease bootstrap then empties the Maven credential (qits-3401), because that
 * hop needs none. A step that sets one of these back to the platform's https address asks the
 * platform with no credential and gets 401. The shared Maven cache hid this until qits-3419 removed
 * it. A step must let the lease's value win: {@code export X="${X:-https://…}"}, and a {@code
 * -Dqits.maven.repository.url} or {@code -Dqits.maven.central.url} option reads the variable.
 *
 * <h2>What it reads</h2>
 *
 * <p>The script of every step of a repository's {@code release.yml} and of the archetype it names,
 * line by line, with comment lines skipped. It refuses:
 *
 * <ul>
 *   <li>an assignment {@code NAME=value} to one of the five names whose value does not start with
 *       {@code $NAME} or {@code ${NAME}; an empty value is allowed, because it is the documented off
 *       switch of a repository's Maven settings (qits-mirror-service reads Central directly);
 *   <li>a {@code -Dqits.maven.repository.url=} or {@code -Dqits.maven.central.url=} option whose
 *       value does not start with its variable.
 * </ul>
 *
 * <p>Image build arguments ({@code build-arg:NAME=}, {@code --build-arg NAME=}) are not checked: an
 * image build gets its addresses and credential another way, and its Dockerfile decides what it
 * reads.
 *
 * <h2>Where it fires</h2>
 *
 * <p>Beside {@link CiReleaseConsistency}, when the QA half of a release cycle is composed: the
 * first QA step prints the sentence and exits 1, so the request ends REJECTED with it. Every
 * release request is composed there, so no fold gets past it. A pure function: slots in, a sentence
 * per offending line or null out.
 */
public final class CiLeaseAddresses {

  /** The variables a lease sets for its dependency addresses, which a step may only default. */
  static final List<String> NAMES =
      List.of(
          "QITS_MAVEN_REPOSITORY_URL",
          "QITS_MAVEN_CENTRAL_URL",
          "QITS_NPM_REGISTRY_URL",
          "QITS_NPM_PROXY_URL",
          "GOPROXY");

  /** The Maven properties a repository's pom reads its addresses from, and their variables. */
  static final Map<String, String> MAVEN_PROPERTIES =
      Map.of(
          "qits.maven.repository.url", "QITS_MAVEN_REPOSITORY_URL",
          "qits.maven.central.url", "QITS_MAVEN_CENTRAL_URL");

  private static final Pattern ASSIGNMENT =
      Pattern.compile("(?<![A-Za-z0-9_.{$/:-])(" + String.join("|", NAMES) + ")=");

  private static final Pattern PROPERTY =
      Pattern.compile("-D(qits\\.maven\\.repository\\.url|qits\\.maven\\.central\\.url)=");

  private static final Pattern BUILD_ARG_BEFORE = Pattern.compile("--build-arg\\s+$");

  private static final Pattern COMMENT = Pattern.compile("(^|\\s)#.*$");

  private CiLeaseAddresses() {}

  /**
   * Why this fold must be refused in QA, or null when it must not.
   *
   * @param slots the repository's own parsed {@code release.yml}
   * @param archetype the archetype recipe it names, or null
   * @return one sentence per offending line, or null
   */
  public static String refusal(CiReleaseSlots slots, CiReleaseSlots archetype) {
    List<String> refusals = new ArrayList<>();
    for (CiReleaseSlots source : new CiReleaseSlots[] {slots, archetype}) {
      if (source == null) {
        continue;
      }
      check(source.configPath(), "release-request", source.releaseRequest(), refusals);
      check(source.configPath(), "release", source.release(), refusals);
    }
    return refusals.isEmpty() ? null : String.join("\n", refusals);
  }

  private static void check(
      String configPath, String slot, CiPipeline pipeline, List<String> refusals) {
    if (pipeline == null) {
      return;
    }
    List<CiStepDecl> steps = pipeline.steps();
    for (int i = 0; i < steps.size(); i++) {
      String where = configPath + " '" + slot + "' step " + i;
      for (String offence : offences(steps.get(i).script())) {
        refusals.add(where + ": " + offence);
      }
    }
  }

  /** One sentence per offending line of {@code script}, in order; empty when it is clean. */
  static List<String> offences(String script) {
    List<String> offences = new ArrayList<>();
    if (script == null) {
      return offences;
    }
    for (String raw : script.split("\n", -1)) {
      String line = COMMENT.matcher(raw).replaceFirst("");
      if (line.isBlank()) {
        continue;
      }
      Matcher assignment = ASSIGNMENT.matcher(line);
      while (assignment.find()) {
        String before = line.substring(0, assignment.start());
        if (BUILD_ARG_BEFORE.matcher(before).find()) {
          continue;
        }
        String name = assignment.group(1);
        String value = value(line, assignment.end());
        if (!value.isEmpty() && !readsVariable(value, name)) {
          offences.add(sentence(name, name + "=" + value, raw.trim()));
        }
      }
      Matcher property = PROPERTY.matcher(line);
      while (property.find()) {
        String name = MAVEN_PROPERTIES.get(property.group(1));
        String value = value(line, property.end());
        if (!value.isEmpty() && !readsVariable(value, name)) {
          offences.add(sentence(name, "-D" + property.group(1) + "=" + value, raw.trim()));
        }
      }
    }
    return offences;
  }

  private static String sentence(String name, String what, String line) {
    return "`"
        + what
        + "` replaces the "
        + name
        + " the lease gives this step (line: `"
        + line
        + "`). On a node that routes through its mirror the lease's address needs no"
        + " credential, and the platform's https address then answers 401. Let the lease's value"
        + " win: `\"${"
        + name
        + ":-https://...}\"`, and pass `\"$"
        + name
        + "\"` to Maven's -D option. (qits-3462)";
  }

  /** The value at {@code from}: a quoted string's inside, or an unquoted word. */
  static String value(String line, int from) {
    if (from >= line.length()) {
      return "";
    }
    char first = line.charAt(from);
    if (first == '"' || first == '\'') {
      int end = from + 1;
      while (end < line.length()) {
        char c = line.charAt(end);
        if (c == '\\' && first == '"' && end + 1 < line.length()) {
          end += 2;
          continue;
        }
        if (c == first) {
          break;
        }
        end++;
      }
      return line.substring(from + 1, Math.min(end, line.length()));
    }
    int end = from;
    while (end < line.length() && " \t;|&)\"'".indexOf(line.charAt(end)) < 0) {
      end++;
    }
    String word = line.substring(from, end);
    return word.equals("\\") ? "" : word;
  }

  /** Whether {@code value} starts with {@code $name} or {@code ${name…}}. */
  static boolean readsVariable(String value, String name) {
    if (value.startsWith("${" + name)) {
      int after = 2 + name.length();
      return after < value.length() && "}:-=+?".indexOf(value.charAt(after)) >= 0;
    }
    if (value.startsWith("$" + name)) {
      int after = 1 + name.length();
      return after == value.length() || !isIdentifier(value.charAt(after));
    }
    return false;
  }

  private static boolean isIdentifier(char c) {
    return Character.isLetterOrDigit(c) || c == '_';
  }
}
