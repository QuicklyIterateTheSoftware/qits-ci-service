package eu.wohlben.qits.ci.targethost;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import eu.wohlben.qits.ci.HermeticEnvironment;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * The REAL {@link CiSlotSettings#BOOTSTRAP}, run through {@code /bin/sh} with the environment
 * {@link CiSlotSpecs} composes for a lease: what a lease makes of its run's {@code ci-run}
 * token — its only credential (qits-515) — proved by reading back the five files it writes and the
 * download it makes rather than by grepping the text that would.
 *
 * <p><b>The environment is the composition's, not a hand-written copy.</b> The step is composed
 * for {@code example.org} with the run's token, and only the addresses this suite
 * has to serve itself (the daemon binary) and the paths it has to keep out of {@code /tmp} are
 * replaced — so a key the composition stops sending, or a value it spells differently, fails here.
 *
 * <p>The {@code /tmp} literals are moved under this test's own directory for {@link
 * CiDaemonBootstrapFetchTest}'s measured reason (this suite runs inside a qits-ci step container,
 * whose {@code /tmp/qits-ci-daemon} is the running daemon), and every ambient {@code QITS_}
 * variable is stripped first, so nothing here depends on where it runs.
 */
public class CiDaemonBootstrapTokenTest {

  private static final String TOKEN = SlotFixtures.TOKEN;

  private static final String DAEMON_PATH = "/tmp/qits-ci-daemon";
  private static final String TOKEN_SCRIPT_PATH = CiSlotSettings.PUBLISH_TOKEN_COMMAND;
  private static final String GIT_HELPER_PATH = "/tmp/qits-git-credential";
  private static final String SETTINGS_PATH = CiSlotSettings.DEPLOY_SETTINGS_FILE;

  /** The prefix of the target's cache volumes, moved under this test's directory. */
  private static final String CACHES = "/caches/";

  /**
   * The step's {@code http.postBuffer}: 64 MiB, so an ordinary push still goes out buffered. A
   * push past this is chunked instead — qits-githost no longer caps a pack's size (qits-2512).
   */
  private static final long GIT_POST_BUFFER = 64L * 1024 * 1024;

  private HttpServer server;
  private Path work;

  /** The Authorization header each download of the daemon binary carried. */
  private final List<String> downloadAuthorizations = new ArrayList<>();

  @BeforeEach
  void start() throws IOException {
    work = Files.createTempDirectory("ci-bootstrap-edge-token");
    Files.createDirectories(work.resolve("home"));
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    // The daemon: served only to the run's bearer, as the edge serves the registry vhost, and a
    // stub that records what PID 1 inherited.
    server.createContext(
        "/artifacts/daemons/qits-ci-daemon/",
        exchange -> {
          String authorization = exchange.getRequestHeaders().getFirst("Authorization");
          downloadAuthorizations.add(String.valueOf(authorization));
          if (!("Bearer " + TOKEN).equals(authorization)) {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
            return;
          }
          byte[] body =
              ("#!/bin/sh\nprintenv QITS_PUBLISH_TOKEN > "
                      + work.resolve("inherited-token")
                      + " || true\nprintenv MAVEN_ARGS > "
                      + work.resolve("inherited-maven-args")
                      + " || true\nprintenv GOAUTH > "
                      + work.resolve("inherited-goauth")
                      + " || true\nprintenv npm_config_cache > "
                      + work.resolve("inherited-npm-cache")
                      + " || true\nprintenv npm_config_store_dir > "
                      + work.resolve("inherited-pnpm-store")
                      + " || true\nprintf '%s:%s' \"$QITS_MAVEN_AUTH_USR\" \"$QITS_MAVEN_AUTH_PSW\" > "
                      + work.resolve("inherited-maven-auth")
                      + " || true\nexit 0\n")
                  .getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  public void aStepTurnsItsTokenIntoEveryCredentialItNeeds() throws Exception {
    assumeShell();

    Map<String, String> composed = composedEnv();
    Result result = runBootstrap(composed);

    assertEquals(0, result.exitCode, result.diagnosis());
    // The download carried the run's bearer — the registry vhost refuses an anonymous one.
    assertEquals(List.of("Bearer " + TOKEN), downloadAuthorizations, result.diagnosis());
    assertEquals(TOKEN + "\n", Files.readString(work.resolve("inherited-token")));

    // 1. The publish command prints the token itself, raw, one line; 0700.
    Process print = stripped(new ProcessBuilder(path(TOKEN_SCRIPT_PATH).toString()), composed).start();
    print.getOutputStream().close();
    String printed = new String(print.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(print.waitFor(30, TimeUnit.SECONDS));
    assertEquals(0, print.exitValue());
    assertEquals(TOKEN + "\n", printed);
    assertEquals("rwx------", posixMode(path(TOKEN_SCRIPT_PATH)));

    // 2. The git helper answers the clone host with oauth2/token, and nobody else; the global git
    // config names it.
    assertEquals(
        "[credential]\n\thelper = "
            + path(GIT_HELPER_PATH)
            + "\n[http]\n\tpostBuffer = "
            + GIT_POST_BUFFER
            + "\n\tversion = HTTP/1.1\n",
        Files.readString(work.resolve("gitconfig")));
    assertEquals(
        "username=oauth2\npassword=" + TOKEN + "\n\n",
        gitCredential(composed, "https", "githost.qits.example.org"));
    assertEquals("", gitCredential(composed, "https", "evil.example.com"));
    assertEquals("", gitCredential(composed, "ssh", "githost.qits.example.org"));

    // 3. Maven: the bearer on every server id the estate's settings use, parsed, 0600, and -gs
    // appended to MAVEN_ARGS across the exec.
    assertEquals("rw-------", posixMode(path(SETTINGS_PATH)));
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setNamespaceAware(true);
    Document settings =
        factory
            .newDocumentBuilder()
            .parse(new ByteArrayInputStream(Files.readAllBytes(path(SETTINGS_PATH))));
    NodeList servers = settings.getElementsByTagName("server");
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < servers.getLength(); i++) {
      Element server = (Element) servers.item(i);
      ids.add(server.getElementsByTagName("id").item(0).getTextContent());
      assertEquals("Authorization", server.getElementsByTagName("name").item(0).getTextContent());
      assertEquals(
          "Bearer " + TOKEN, server.getElementsByTagName("value").item(0).getTextContent());
    }
    assertEquals(List.of("qits", "qits-maven-network", "qits-central-proxy"), ids);
    assertEquals(1, settings.getElementsByTagName("mirror").getLength(), "the blocker, re-declared");
    // The pair a repository's own settings read is the run's, for the https platform addresses.
    assertEquals(
        SlotFixtures.SUBJECT + ":" + TOKEN,
        Files.readString(work.resolve("inherited-maven-auth")));
    assertEquals(
        "-gs " + path(SETTINGS_PATH) + " " + CiSlotSettings.MAVEN_RETRY_ARGS + "\n",
        Files.readString(work.resolve("inherited-maven-args")));

    // 4. npm: one _authToken per npm host derived from $QITS_DOMAIN, appended to ~/.npmrc.
    assertEquals(
        "//registry.qits.example.org/:_authToken="
            + TOKEN
            + "\n//mirror.qits.example.org/:_authToken="
            + TOKEN
            + "\n",
        Files.readString(work.resolve("home").resolve(".npmrc")));

    // 5. Go: GOAUTH names a 0700 command that answers both GOPROXY hosts with the bearer. Run as
    // go runs it: GOAUTH split into words, the first exec'd as a program with no shell between.
    // "command <path>" passed only where a `command` binary exists (Fedora), never on the Debian
    // ci-slot, where go sent no header and every module fetch was 401.
    String goAuthValue = Files.readString(work.resolve("inherited-goauth")).strip();
    assertEquals(path(CiSlotSettings.GO_AUTH_COMMAND).toString(), goAuthValue);
    List<String> goAuthWords = List.of(goAuthValue.split("\\s+"));
    assertTrue(Path.of(goAuthWords.get(0)).isAbsolute(), goAuthValue);
    assertEquals("rwx------", posixMode(path(CiSlotSettings.GO_AUTH_COMMAND)));
    Process goAuth = stripped(new ProcessBuilder(goAuthWords), composed).start();
    goAuth.getOutputStream().close();
    String headers = new String(goAuth.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(goAuth.waitFor(30, TimeUnit.SECONDS));
    assertEquals(0, goAuth.exitValue());
    assertEquals(
        "https://registry.qits.example.org\nhttps://mirror.qits.example.org\n\n"
            + "Authorization: Bearer " + TOKEN + "\n\n",
        headers);

    // 6. docker: a login per public registry host, token:<value>, written from the composed doc.
    String auth =
        Base64.getEncoder().encodeToString(("token:" + TOKEN).getBytes(StandardCharsets.UTF_8));
    assertEquals(
        "{\"auths\":{\"registry.qits.example.org\":{\"auth\":\""
            + auth
            + "\"},\"mirror.qits.example.org\":{\"auth\":\""
            + auth
            + "\"}}}",
        Files.readString(work.resolve("docker").resolve("config.json")));

    // Never in the log.
    assertFalse(result.stdout.contains(TOKEN), result.diagnosis());
    assertFalse(result.stderr.contains(TOKEN), result.diagnosis());
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  public void anImageWhoseNpmrcExistsKeepsItAndGainsTheTokens() throws Exception {
    assumeShell();
    Files.writeString(work.resolve("home").resolve(".npmrc"), "fund=false\n");

    Result result = runBootstrap(composedEnv());

    assertEquals(0, result.exitCode, result.diagnosis());
    assertTrue(
        Files.readString(work.resolve("home").resolve(".npmrc")).startsWith("fund=false\n//registry"),
        "appended, never clobbered");
  }

  /**
   * qits-3300: back to the clone host alone. The helper answers https for the host {@code
   * $QITS_CI_REPOSITORY_URL} names and nothing else — no sibling host under the same domain, no
   * deeper name, no other protocol.
   */
  @Test
  @EnabledOnOs(OS.LINUX)
  public void theGitHelperAnswersOnlyTheCloneHostAndNothingElse() throws Exception {
    assumeShell();
    String answered = "username=oauth2\npassword=" + TOKEN + "\n\n";

    assertEquals(0, runBootstrap(composedEnv()).exitCode);
    Map<String, String> env = SlotFixtures.compose().env();
    assertEquals(answered, gitCredential(env, "https", "githost.qits.example.org"));
    assertEquals("", gitCredential(env, "https", "artifacts.qits.example.org"));
    assertEquals("", gitCredential(env, "https", "evil.com"));
    assertEquals("", gitCredential(env, "https", "a.b.qits.example.org"));
    assertEquals("", gitCredential(env, "https", "qits.example.org"));
    assertEquals("", gitCredential(env, "https", ".qits.example.org"));
    assertEquals("", gitCredential(env, "https", "githost.qits.example.org.evil.com"));
    assertEquals("", gitCredential(env, "https", "githostqits.example.org"));
    assertEquals("", gitCredential(env, "https", "evil.qits-example.org"));
    assertEquals("", gitCredential(env, "http", "githost.qits.example.org"));
    assertEquals("", gitCredential(env, "ssh", "githost.qits.example.org"));
  }

  /**
   * MAVEN_ARGS is appended to, never assigned: a step image may already set it, and clobbering it
   * would break that image's builds.
   */
  @Test
  @EnabledOnOs(OS.LINUX)
  public void anImagesOwnMavenArgsSurviveAndGainTheSettingsFile() throws Exception {
    assumeShell();
    Map<String, String> composed = new java.util.LinkedHashMap<>(composedEnv());
    composed.put("MAVEN_ARGS", "-Dstyle.color=never -Dfoo=bar");

    Result result = runBootstrap(composed);

    assertEquals(0, result.exitCode, result.diagnosis());
    assertEquals(
        "-Dstyle.color=never -Dfoo=bar -gs "
            + path(SETTINGS_PATH)
            + " "
            + CiSlotSettings.MAVEN_RETRY_ARGS
            + "\n",
        Files.readString(work.resolve("inherited-maven-args")));
  }

  /**
   * qits-1655: without the target's cache volumes — this test's own {@code caches} directory, which
   * does not exist — nothing points maven, npm or pnpm anywhere new: behaviour as before.
   */
  @Test
  @EnabledOnOs(OS.LINUX)
  public void withoutTheCacheVolumesNothingPointsAtThem() throws Exception {
    assumeShell();

    Result result = runBootstrap(composedEnv());

    assertEquals(0, result.exitCode, result.diagnosis());
    String mavenArgs = Files.readString(work.resolve("inherited-maven-args"));
    assertFalse(mavenArgs.contains("maven.repo.local"), mavenArgs);
    assertFalse(mavenArgs.contains("aether.syncContext"), mavenArgs);
    assertEquals("", Files.readString(work.resolve("inherited-npm-cache")), "npm_config_cache");
    assertEquals("", Files.readString(work.resolve("inherited-pnpm-store")), "npm_config_store_dir");
  }

  /**
   * qits-1655: with writable {@code /caches/m2} and {@code /caches/pnpm}, maven's local repository
   * (file-locked per GAV) and npm's cache and pnpm's store are on them, appended after the retry
   * flags.
   */
  @Test
  @EnabledOnOs(OS.LINUX)
  public void writableCacheVolumesHoldMavenNpmAndPnpmDownloads() throws Exception {
    assumeShell();
    Files.createDirectories(caches().resolve("m2"));
    Files.createDirectories(caches().resolve("pnpm"));

    Result result = runBootstrap(composedEnv());

    assertEquals(0, result.exitCode, result.diagnosis());
    assertEquals(
        "-gs "
            + path(SETTINGS_PATH)
            + " "
            + CiSlotSettings.MAVEN_RETRY_ARGS
            + " "
            + underCaches(CiSlotSettings.MAVEN_CACHE_ARGS)
            + "\n",
        Files.readString(work.resolve("inherited-maven-args")));
    assertEquals(
        underCaches(CiSlotSettings.NPM_CACHE_DIR) + "\n",
        Files.readString(work.resolve("inherited-npm-cache")));
    assertEquals(
        underCaches(CiSlotSettings.PNPM_STORE_DIR) + "\n",
        Files.readString(work.resolve("inherited-pnpm-store")));
  }

  /** qits-1655: a cache directory the build user cannot write is left alone, as if absent. */
  @Test
  @EnabledOnOs(OS.LINUX)
  public void unwritableCacheVolumesAreIgnored() throws Exception {
    assumeShell();
    assumeTrue(!"root".equals(System.getProperty("user.name")), "root writes a 0555 directory");
    for (String volume : List.of("m2", "pnpm")) {
      Path dir = Files.createDirectories(caches().resolve(volume));
      Files.setPosixFilePermissions(
          dir, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"));
    }

    Result result = runBootstrap(composedEnv());

    assertEquals(0, result.exitCode, result.diagnosis());
    assertFalse(
        Files.readString(work.resolve("inherited-maven-args")).contains("maven.repo.local"),
        result.diagnosis());
    assertEquals("", Files.readString(work.resolve("inherited-npm-cache")));
    assertEquals("", Files.readString(work.resolve("inherited-pnpm-store")));
  }

  /**
   * qits-887: git reads the bootstrap's global config as a 64 MiB post buffer, so an ordinary push
   * still goes out as one buffered POST with a Content-Length. A pack past that buffer used to go
   * through libcurl's read callback, which the step images' libcurl 7.88.1 over HTTP/2 can call
   * again after it returned EOF; git-remote-https then blocked on a pipe send-pack had finished
   * writing, and qits-landing-app's 89-image baselines push (runs 636c3918, b9ecf9ce) hung until
   * the step's 1800 s timeout. qits-githost no longer caps a pack's size at all (qits-2512:
   * receive-pack streams it rather than buffering it), so a push past the post buffer is accepted
   * and chunked rather than refused — which is exactly the body the libcurl bug above needs, so
   * {@code http.version} is pinned to {@code HTTP/1.1} to keep it off the HTTP/2 path that hung.
   * Asked of git itself, not of the text, so a config the real git does not parse fails here.
   */
  @Test
  @EnabledOnOs(OS.LINUX)
  public void gitStaysOnHttp1SoAPushPastThePostBufferIsChunkedRatherThanStuck() throws Exception {
    assumeShell();
    assumeTrue(onPath("git"), "git is required to read the config back");

    Result result = runBootstrap(composedEnv());
    assertEquals(0, result.exitCode, result.diagnosis());

    Process read =
        stripped(new ProcessBuilder("git", "config", "--global", "--int", "http.postBuffer"),
                composedEnv())
            .start();
    read.getOutputStream().close();
    String value = new String(read.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
    assertTrue(read.waitFor(30, TimeUnit.SECONDS), "git config never exited");
    assertEquals(0, read.exitValue(), "git found no http.postBuffer in the step's global config");
    assertEquals(GIT_POST_BUFFER, Long.parseLong(value));
    assertTrue(GIT_POST_BUFFER > 1024 * 1024, "not above git's 1 MB streaming default");

    Process readVersion =
        stripped(new ProcessBuilder("git", "config", "--global", "http.version"), composedEnv())
            .start();
    readVersion.getOutputStream().close();
    String version =
        new String(readVersion.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
    assertTrue(readVersion.waitFor(30, TimeUnit.SECONDS), "git config never exited");
    assertEquals(0, readVersion.exitValue(), "git found no http.version in the step's global config");
    assertEquals("HTTP/1.1", version);
  }

  /**
   * qits-515: the text holds no second credential path. It names neither the commissioned pair nor
   * the git-auth variables, and a pair left in the environment changes nothing it writes.
   */
  @Test
  @EnabledOnOs(OS.LINUX)
  public void aCommissionedPairInTheEnvironmentIsReadByNothing() throws Exception {
    assumeShell();
    assertFalse(CiSlotSettings.BOOTSTRAP.contains("QITS_COMMISSIONED_CLIENT"));
    assertFalse(CiSlotSettings.BOOTSTRAP.contains("QITS_GIT_AUTH_"));
    assertFalse(CiSlotSettings.BOOTSTRAP.contains("grant_type"));
    Map<String, String> composed = new java.util.LinkedHashMap<>(composedEnv());
    composed.put("QITS_COMMISSIONED_CLIENT_ID", "a-client");
    composed.put("QITS_COMMISSIONED_CLIENT_SECRET", "a-secret");
    composed.put("QITS_GIT_AUTH_TOKEN_URL", "http://127.0.0.1:1/idp/token");
    composed.put("QITS_GIT_AUTH_HOST", "githost.qits.example.org");

    Result result = runBootstrap(composed);

    assertEquals(0, result.exitCode, result.diagnosis());
    assertEquals(TOKEN + "\n", Files.readString(work.resolve("inherited-token")));
    assertEquals(
        "username=oauth2\npassword=" + TOKEN + "\n\n",
        gitCredential(composed, "https", "githost.qits.example.org"));
  }

  /**
   * qits-3401: on a node with the artifacts mirror on, the runner points both Maven addresses at
   * the node's plain-http mirror, which needs no credential. Neither mirror id gets the bearer in
   * {@code -gs}, and the pair a repository's own settings read is empty; the deploy id keeps its
   * bearer, because the deploy goes to the https registry. Measured on Maven 3.9.12: a header in
   * settings is sent on every request, and the pair as Basic after a 401.
   */
  @Test
  @EnabledOnOs(OS.LINUX)
  public void aRoutedLeaseGivesMavenNoCredentialForTheNodeMirror() throws Exception {
    assumeShell();
    Map<String, String> composed = new java.util.LinkedHashMap<>(composedEnv());
    composed.put(
        "QITS_MAVEN_REPOSITORY_URL",
        "http://172.18.0.1:47380/artifacts/registry/artifacts/maven/maven");
    composed.put(
        "QITS_MAVEN_CENTRAL_URL", "http://172.18.0.1:47380/artifacts/mirror/mirror/maven/central");

    Result result = runBootstrap(composed);

    assertEquals(0, result.exitCode, result.diagnosis());
    assertEquals(List.of("qits"), bearerServerIds());
    assertEquals(":", Files.readString(work.resolve("inherited-maven-auth")));
  }

  /**
   * qits-3401: an https address is not enough. The host must be under {@code qits.$QITS_DOMAIN},
   * with no user part, and a name that only starts like a platform host is not one.
   */
  @Test
  @EnabledOnOs(OS.LINUX)
  public void onlyAnHttpsHostUnderThePlatformDomainGetsTheMavenCredential() throws Exception {
    assumeShell();
    for (String elsewhere :
        List.of(
            "https://maven.example.com/maven2",
            "https://registry.qits.example.org.evil.example.com/artifacts/maven/maven",
            "https://registry.qits.example.org@evil.example.com/artifacts/maven/maven",
            "https://evil.example.com/registry.qits.example.org/maven",
            "http://registry.qits.example.org/artifacts/maven/maven")) {
      Map<String, String> composed = new java.util.LinkedHashMap<>(composedEnv());
      composed.put("QITS_MAVEN_CENTRAL_URL", elsewhere);

      Result result = runBootstrap(composed);

      assertEquals(0, result.exitCode, result.diagnosis());
      assertEquals(List.of("qits", "qits-maven-network"), bearerServerIds(), elsewhere);
      assertEquals(
          ":", Files.readString(work.resolve("inherited-maven-auth")), elsewhere);
    }
    Map<String, String> composed = new java.util.LinkedHashMap<>(composedEnv());
    composed.put("QITS_MAVEN_CENTRAL_URL", "https://mirror.qits.example.org:443/mirror/maven/central");
    assertEquals(0, runBootstrap(composed).exitCode);
    assertEquals(List.of("qits", "qits-maven-network", "qits-central-proxy"), bearerServerIds());
    assertEquals(
        SlotFixtures.SUBJECT + ":" + TOKEN, Files.readString(work.resolve("inherited-maven-auth")));
  }

  /** The server ids {@code -gs} gives the run's bearer, in file order. */
  private List<String> bearerServerIds() throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    factory.setNamespaceAware(true);
    Document settings =
        factory
            .newDocumentBuilder()
            .parse(new ByteArrayInputStream(Files.readAllBytes(path(SETTINGS_PATH))));
    NodeList servers = settings.getElementsByTagName("server");
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < servers.getLength(); i++) {
      Element server = (Element) servers.item(i);
      assertEquals(
          "Bearer " + TOKEN, server.getElementsByTagName("value").item(0).getTextContent());
      ids.add(server.getElementsByTagName("id").item(0).getTextContent());
    }
    return ids;
  }

  /**
   * Started the way the ci-slot image starts it — {@code /bin/sh -c "$QITS_CI_BOOTSTRAP"}, the
   * text read out of the composed spec's own env — as this suite's user, with a {@code HOME} under
   * the work root that does not exist yet (the target sets {@code HOME=/work/home}): the home is
   * made, npm's credential lands in it, and the daemon is exec'd.
   */
  @Test
  @EnabledOnOs(OS.LINUX)
  public void startedFromItsSpecVariableWithAFreshHomeTheBootstrapBecomesTheDaemon()
      throws Exception {
    assumeShell();
    Map<String, String> composed = composedEnv();
    assertEquals(CiSlotSettings.BOOTSTRAP, composed.get(CiSlotSettings.BOOTSTRAP_ENV));
    Path home = work.resolve("work").resolve("home");

    Path out = work.resolve("stdout");
    Path err = work.resolve("stderr");
    ProcessBuilder builder =
        stripped(new ProcessBuilder("/bin/sh", "-c", "exec /bin/sh -c \"$QITS_CI_BOOTSTRAP\""), composed);
    builder.environment().put(CiSlotSettings.BOOTSTRAP_ENV, bootstrapUnderTemp());
    builder.environment().put("HOME", home.toString());
    builder.redirectOutput(out.toFile());
    builder.redirectError(err.toFile());
    Process process = builder.start();
    assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the bootstrap never exited");
    Result result = new Result(process.exitValue(), read(out), read(err));

    assertEquals(0, result.exitCode, result.diagnosis());
    assertTrue(Files.isDirectory(work.resolve("work")), "the work root is made ready");
    assertTrue(
        Files.readString(home.resolve(".npmrc")).contains(":_authToken=" + TOKEN),
        "npm's credential is in the home the target set: " + result.diagnosis());
    assertEquals(TOKEN + "\n", Files.readString(work.resolve("inherited-token")), "exec'd");
  }

  /**
   * Every path the text writes or makes is under {@code /tmp}, {@code /work} or {@code $HOME} —
   * or under {@code $DOCKER_CONFIG}/{@code $GIT_CONFIG_GLOBAL}, which the spec points into
   * {@code /tmp} — save the daemon cache, inside its own {@code /caches/ci-daemon} (qits-1809). Read off the text itself: each redirect target and each {@code mkdir} that names
   * a path or a variable (the XML the text prints is not a redirect).
   */
  @Test
  public void theBootstrapWritesNowhereButTmpWorkAndHome() {
    java.util.regex.Matcher targets =
        java.util.regex.Pattern.compile("(?:>>?|mkdir -p)\\s*\"?([/$&][^\\s\"';)]*)")
            .matcher(
                CiSlotSettings.BOOTSTRAP
                    .lines()
                    .filter(line -> !line.strip().startsWith("#"))
                    .collect(java.util.stream.Collectors.joining("\n")));
    List<String> seen = new ArrayList<>();
    while (targets.find()) {
      String target = targets.group(1);
      if (target.startsWith("&") || target.equals("/dev/null")) {
        continue;
      }
      seen.add(target);
      assertTrue(
          target.startsWith("/tmp/")
              || target.equals(CiSlotSettings.WORK_ROOT)
              || target.startsWith(CiSlotSettings.WORK_ROOT + "/")
              || target.startsWith("$HOME")
              || target.startsWith("$DOCKER_CONFIG")
              || target.startsWith("$GIT_CONFIG_GLOBAL"),
          "the bootstrap writes " + target);
    }
    assertFalse(seen.isEmpty(), "the pattern found no write at all");
    // The target's volumes are the only other paths it names (qits-1655, qits-1809), and the one it
    // writes itself is the daemon cache: its mv, cp and mktemp are not redirects, so this is how the
    // cache stays inside its own volume.
    java.util.regex.Matcher volumes =
        java.util.regex.Pattern.compile("/caches/[^\\s\"';)/]*")
            .matcher(
                CiSlotSettings.BOOTSTRAP
                    .lines()
                    .filter(line -> !line.strip().startsWith("#"))
                    .collect(java.util.stream.Collectors.joining("\n")));
    while (volumes.find()) {
      assertTrue(
          List.of("/caches/m2", "/caches/pnpm", "/caches/ci-daemon").contains(volumes.group()),
          "the bootstrap names " + volumes.group());
    }
    Map<String, String> env = composedEnv();
    assertTrue(env.get("DOCKER_CONFIG").startsWith("/tmp/"), env.get("DOCKER_CONFIG"));
    assertTrue(env.get("GIT_CONFIG_GLOBAL").startsWith("/tmp/"), env.get("GIT_CONFIG_GLOBAL"));
  }

  /** The env the composition sends a lease holding its run's token. */
  private static Map<String, String> composedEnv() {
    return SlotFixtures.compose().env();
  }

  private Result runBootstrap(Map<String, String> composed) throws Exception {
    Path out = work.resolve("stdout");
    Path err = work.resolve("stderr");
    ProcessBuilder builder =
        stripped(new ProcessBuilder("/bin/sh", "-c", bootstrapUnderTemp()), composed);
    builder.redirectOutput(out.toFile());
    builder.redirectError(err.toFile());
    Process process = builder.start();
    if (!process.waitFor(60, TimeUnit.SECONDS)) {
      process.destroyForcibly();
      throw new AssertionError("the bootstrap never exited");
    }
    return new Result(process.exitValue(), read(out), read(err));
  }

  /**
   * Nothing ambient but PATH and HOME ({@link HermeticEnvironment}), then the composed env with
   * what this suite serves or keeps out of {@code /tmp} replaced: the daemon's origin (its path
   * kept), the docker, git-config, publish-command and home locations.
   */
  private ProcessBuilder stripped(ProcessBuilder builder, Map<String, String> composed) {
    Map<String, String> env = HermeticEnvironment.of(builder);
    env.putAll(composed);
    env.put(
        "QITS_CI_DAEMON_BINARY_URL",
        rebase(
            composed.get("QITS_CI_DAEMON_BINARY_URL"),
            "http://127.0.0.1:" + server.getAddress().getPort()));
    env.put("DOCKER_CONFIG", work.resolve("docker").toString());
    env.put("GIT_CONFIG_GLOBAL", work.resolve("gitconfig").toString());
    env.put("QITS_PUBLISH_TOKEN_COMMAND", path(TOKEN_SCRIPT_PATH).toString());
    env.put("HOME", work.resolve("home").toString());
    return builder;
  }

  private String gitCredential(Map<String, String> composed, String protocol, String host)
      throws Exception {
    Process helper =
        stripped(new ProcessBuilder(path(GIT_HELPER_PATH).toString(), "get"), composed).start();
    helper
        .getOutputStream()
        .write(("protocol=" + protocol + "\nhost=" + host + "\n\n").getBytes(StandardCharsets.UTF_8));
    helper.getOutputStream().close();
    String answer = new String(helper.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(helper.waitFor(30, TimeUnit.SECONDS), "the git helper never exited");
    assertEquals(0, helper.exitValue(), "a git helper never fails the fetch it was asked about");
    return answer;
  }

  /**
   * The shipped text with its four {@code /tmp} literals moved under this test's directory, and its
   * {@code /caches} volumes too: a qits-ci step container mounts the real ones, so leaving them would
   * make these assertions depend on where the suite runs.
   */
  private String bootstrapUnderTemp() {
    String shipped = CiSlotSettings.BOOTSTRAP;
    for (String literal :
        List.of(
            DAEMON_PATH,
            TOKEN_SCRIPT_PATH,
            GIT_HELPER_PATH,
            SETTINGS_PATH,
            CiSlotSettings.GO_AUTH_COMMAND)) {
      assertTrue(shipped.contains(literal), literal + " moved");
    }
    assertTrue(shipped.contains(CACHES), "/caches moved");
    return underCaches(shipped)
        .replace("mkdir -p /work ", "mkdir -p " + work.resolve("work") + " ")
        .replace(SETTINGS_PATH, path(SETTINGS_PATH).toString())
        .replace(TOKEN_SCRIPT_PATH, path(TOKEN_SCRIPT_PATH).toString())
        .replace(GIT_HELPER_PATH, path(GIT_HELPER_PATH).toString())
        .replace(CiSlotSettings.GO_AUTH_COMMAND, path(CiSlotSettings.GO_AUTH_COMMAND).toString())
        .replace(DAEMON_PATH, path(DAEMON_PATH).toString());
  }

  private Path caches() {
    return work.resolve("caches");
  }

  /** {@code text} with every {@code /caches/} literal moved under {@link #caches()}. */
  private String underCaches(String text) {
    return text.replace(CACHES, caches() + "/");
  }

  private Path path(String tmpLiteral) {
    return work.resolve(tmpLiteral.substring("/tmp/".length()));
  }

  private record Result(int exitCode, String stdout, String stderr) {
    String diagnosis() {
      return "exit " + exitCode + "\nstdout:\n" + stdout + "\nstderr:\n" + stderr;
    }
  }

  private static void assumeShell() {
    assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "/bin/sh is required for this test");
    assumeTrue(
        onPath("wget") || onPath("curl"),
        "one of wget/curl must be on PATH — the image contract this text probes for");
  }

  private static boolean onPath(String program) {
    String path = System.getenv("PATH");
    if (path == null) {
      return false;
    }
    for (String each : path.split(":")) {
      if (!each.isEmpty() && Files.isExecutable(Path.of(each, program))) {
        return true;
      }
    }
    return false;
  }

  private static String posixMode(Path file) throws IOException {
    return java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file));
  }

  private static String read(Path file) throws IOException {
    return Files.exists(file) ? Files.readString(file) : "";
  }

  /** {@code url} with its origin replaced by {@code origin}, its path and query kept. */
  private static String rebase(String url, String origin) {
    java.net.URI parsed = java.net.URI.create(url.trim());
    String path = parsed.getRawPath() == null ? "" : parsed.getRawPath();
    String query = parsed.getRawQuery() == null ? "" : "?" + parsed.getRawQuery();
    return origin.replaceAll("/+$", "") + path + query;
  }
}
