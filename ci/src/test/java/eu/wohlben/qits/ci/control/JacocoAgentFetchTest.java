package eu.wohlben.qits.ci.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * qits-3401: the JaCoCo agent fetch of the three Maven QA recipes, run through bash against
 * stand-ins that record the {@code Authorization} header they get.
 *
 * <p>The block is cut out of each packaged recipe as it ships, from {@code jacoco_version=} to the
 * {@code fi} that closes the fetch. Only its two {@code /tmp/qits-jacoco} paths move under this
 * test's directory, and only the success cases swap the pinned hash for the stand-in jar's own.
 *
 * <ul>
 *   <li>The node mirror's plain-http address gets no header.
 *   <li>An https host under {@code qits.$QITS_DOMAIN} gets the run's bearer. The domain here is
 *       {@code localhost}, because curl resolves every {@code *.localhost} name to the loopback
 *       address, and curl trusts the stand-in's certificate through {@code CURL_CA_BUNDLE}.
 *   <li>An https host outside the platform gets no header.
 *   <li>A jar that does not match the pinned hash fails the step and is not kept.
 * </ul>
 */
public class JacocoAgentFetchTest {

  private static final String TOKEN = "qits_tok_jacoco-fetch-test";

  private static final byte[] JAR = "not really a jar".getBytes(StandardCharsets.UTF_8);

  private static final String PINNED =
      "jacoco_sha256=3fb76eea65f81bd9415202bab34b6571728841dff1ab8e6bbe81adc2e299face";

  private static final List<String> RECIPES = List.of("java-service", "maven-library", "cli");

  @TempDir Path work;

  private final List<String> authorizations = new ArrayList<>();
  private HttpServer server;

  @AfterEach
  void stop() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  public void everyRecipeCarriesTheSameBlockWithThePinnedHash() throws Exception {
    String first = block("java-service");
    for (String recipe : RECIPES) {
      String block = block(recipe);
      assertEquals(first, block, recipe + " differs from java-service.yml's block");
      assertTrue(block.contains(PINNED + "\n"), recipe + " pins no JaCoCo hash");
    }
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  public void theNodeMirrorGetsNoCredentialAndTheJarIsChecked() throws Exception {
    assumeTools();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    serveJar(server);
    String central = "http://127.0.0.1:" + server.getAddress().getPort() + "/artifacts/mirror";

    for (String recipe : RECIPES) {
      authorizations.clear();
      Result result = run(recipe, central, "example.org", true, Map.of());
      assertEquals(0, result.exit, result.toString());
      assertEquals(List.of("none"), authorizations, recipe);
      assertTrue(result.stdout.contains("matches its pinned SHA-256"), result.toString());
      assertTrue(result.stdout.contains("OPTIONS=-javaagent:"), result.toString());
    }
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  public void aJarThatDoesNotMatchThePinFailsTheStep() throws Exception {
    assumeTools();
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    serveJar(server);
    String central = "http://127.0.0.1:" + server.getAddress().getPort() + "/artifacts/mirror";

    Result result = run("java-service", central, "example.org", false, Map.of());

    assertEquals(1, result.exit, result.toString());
    assertTrue(result.stderr.contains("not the pinned"), result.toString());
    assertFalse(result.stdout.contains("OPTIONS=-javaagent:"), result.toString());
    assertFalse(
        Files.exists(work.resolve("jacoco/org.jacoco.agent-0.8.14-runtime.jar")),
        "the refused jar is deleted");
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  public void anHttpsPlatformHostStillGetsTheBearerAndNoOtherHostDoes() throws Exception {
    assumeTools();
    Path keystore = work.resolve("standin.p12");
    Path pem = work.resolve("standin.pem");
    keytool(
        "-genkeypair", "-alias", "standin", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
        "-dname", "CN=mirror.qits.localhost", "-ext",
        "SAN=dns:mirror.qits.localhost,dns:mirror.elsewhere.localhost", "-storetype", "PKCS12",
        "-keystore", keystore.toString(), "-storepass", "changeit", "-keypass", "changeit");
    keytool(
        "-exportcert", "-rfc", "-alias", "standin", "-keystore", keystore.toString(),
        "-storepass", "changeit", "-file", pem.toString());
    KeyStore store = KeyStore.getInstance("PKCS12");
    try (InputStream in = Files.newInputStream(keystore)) {
      store.load(in, "changeit".toCharArray());
    }
    KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    keys.init(store, "changeit".toCharArray());
    SSLContext tls = SSLContext.getInstance("TLS");
    tls.init(keys.getKeyManagers(), null, null);
    HttpsServer https = HttpsServer.create(new InetSocketAddress(0), 0);
    https.setHttpsConfigurator(new HttpsConfigurator(tls));
    serveJar(https);
    server = https;
    int port = https.getAddress().getPort();
    Map<String, String> trust = Map.of("CURL_CA_BUNDLE", pem.toString());

    Result platform =
        run("java-service", "https://mirror.qits.localhost:" + port + "/mirror", "localhost", true,
            trust);
    assertEquals(0, platform.exit, platform.toString());
    assertEquals(List.of("Bearer " + TOKEN), authorizations);

    authorizations.clear();
    Result elsewhere =
        run("java-service", "https://mirror.elsewhere.localhost:" + port + "/mirror", "localhost",
            true, trust);
    assertEquals(0, elsewhere.exit, elsewhere.toString());
    assertEquals(List.of("none"), authorizations);
  }

  // --- the block -----------------------------------------------------------------------------------

  /** The fetch block of one packaged recipe, its six-space script indent removed. */
  private static String block(String recipe) throws Exception {
    String resource = CiReleaseArchetypes.PACKAGED_DIR + recipe + CiEventTriggerParser.CONFIG_SUFFIX;
    String text;
    try (InputStream in = JacocoAgentFetchTest.class.getClassLoader().getResourceAsStream(resource)) {
      assertNotNull(in, resource);
      text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    StringBuilder out = new StringBuilder();
    boolean inside = false;
    for (String line : text.split("\n", -1)) {
      if (line.equals("      jacoco_version=0.8.14")) {
        inside = true;
      }
      if (inside) {
        out.append(line.startsWith("      ") ? line.substring(6) : line).append('\n');
        if (line.equals("      fi")) {
          return out.toString();
        }
      }
    }
    throw new AssertionError(recipe + " carries no JaCoCo fetch block");
  }

  private Result run(
      String recipe, String central, String domain, boolean jarMatches, Map<String, String> extra)
      throws Exception {
    String block = block(recipe).replace("/tmp/qits-jacoco", work.resolve("jacoco").toString());
    if (jarMatches) {
      String sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JAR));
      assertTrue(block.contains(PINNED), "the block pins a hash");
      block = block.replace(PINNED, "jacoco_sha256=" + sum);
    }
    String script =
        "set -eu\nqits_domain=${QITS_DOMAIN:?}\n" + block + "echo \"OPTIONS=$jacoco_options\"\n";
    Path file = work.resolve("fetch.sh");
    Files.writeString(file, script);
    ProcessBuilder builder = new ProcessBuilder("bash", file.toString()).directory(work.toFile());
    Map<String, String> env = builder.environment();
    env.keySet()
        .removeIf(
            key ->
                key.startsWith("QITS_")
                    || key.startsWith("CURL_")
                    || key.toLowerCase(java.util.Locale.ROOT).endsWith("_proxy"));
    env.put("QITS_DOMAIN", domain);
    env.put("QITS_TOKEN", TOKEN);
    env.put("QITS_MAVEN_CENTRAL_URL", central);
    env.putAll(extra);
    Path out = work.resolve("stdout");
    Path err = work.resolve("stderr");
    builder.redirectOutput(out.toFile()).redirectError(err.toFile());
    Process process = builder.start();
    assertTrue(process.waitFor(60, TimeUnit.SECONDS), "the fetch never ended");
    Result result =
        new Result(process.exitValue(), Files.readString(out), Files.readString(err));
    assertFalse(result.stdout.contains(TOKEN) || result.stderr.contains(TOKEN), "never logged");
    return result;
  }

  private void serveJar(HttpServer target) {
    target.createContext(
        "/",
        exchange -> {
          String authorization = exchange.getRequestHeaders().getFirst("Authorization");
          synchronized (authorizations) {
            authorizations.add(authorization == null ? "none" : authorization);
          }
          exchange.sendResponseHeaders(200, JAR.length);
          exchange.getResponseBody().write(JAR);
          exchange.close();
        });
    target.start();
  }

  private static void keytool(String... args) throws Exception {
    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
    command.addAll(List.of(args));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(process.waitFor(60, TimeUnit.SECONDS), "keytool never ended");
    assertEquals(0, process.exitValue(), "keytool " + String.join(" ", args) + ":\n" + output);
  }

  private static void assumeTools() {
    for (String tool : List.of("bash", "curl", "sha256sum")) {
      assumeTrue(onPath(tool), tool + " is required for this test");
    }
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

  private record Result(int exit, String stdout, String stderr) {
    @Override
    public String toString() {
      return "exit " + exit + "\nstdout:\n" + stdout + "\nstderr:\n" + stderr;
    }
  }
}
