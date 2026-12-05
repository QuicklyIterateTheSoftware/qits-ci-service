package eu.wohlben.qits.ci.registry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.ci.control.CiArtifact;
import eu.wohlben.qits.ci.control.CiArtifactPresence;
import eu.wohlben.qits.ci.githost.GitHostBearer;
import eu.wohlben.qits.http.QitsHttpClients;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * The sole production {@link CiArtifactPresence}: one {@code GET} against qits-artifacts' hosted
 * maven, npm or go repository, asking whether a declared artifact exists at a release version. It is
 * what {@code ReleaseJoin} asks before announcing a {@code publish: if-changed} entry.
 *
 * <ul>
 *   <li><b>maven</b> — {@code GET <maven root>/<group path>/<artifactId>/<version>/<artifactId>-<version>.pom}:
 *       200 is present, 404 absent. The pom is the file every maven deploy of a version writes, so
 *       it is the cheapest authoritative "this version exists".
 *   <li><b>npm</b> — {@code GET <npm root>/<name>}, the packument (a scoped name with its slash
 *       spelled {@code %2f}, {@code @qits%2fui-components}, which qits-artifacts' route grammar
 *       matches): present when
 *       {@code versions[<version>]} exists, absent on a 404 or a packument without that version.
 *   <li><b>go</b> (qits-3197) — {@code GET <origin>/artifacts/go/go/<escaped module>/@v/<go
 *       version>.info}, the module proxy protocol's version query against qits-artifacts' hosted
 *       GOPROXY: 200 is present, 404 or 410 absent. The module is {@code qits.<qits.ci.domain>/<name>}
 *       — a {@code go} entry declares its path below the platform's prefix, exactly as the qits CLI's
 *       {@code artifacts publish go} composes it — escaped as the protocol says (an uppercase letter
 *       is {@code !} and its lowercase). The go version is the calver's Go spelling, the CLI's
 *       {@code GoVersion} rule: {@code 2026.1204.81632} is {@code v0.20261204.81632}, month and day
 *       padded into the date, the time unpadded.
 * </ul>
 *
 * <p>Anything else — a 5xx, any other status, a timeout, a refused connection, a packument that is
 * not JSON — is {@link Verdict#INCONCLUSIVE}. One attempt per call; the retry is the join's.
 *
 * <p><b>{@link #newest}</b> (qits-620) asks qits-artifacts' content-hash door, {@code GET
 * <origin>/artifacts/content-hashes/<maven|npm>/<name>/-/newest}, which answers the newest version
 * by version order (never a dist-tag) as {@code {"version": …}}, and 404 when no version of the name
 * exists. The name goes into the path <b>as declared</b>, its {@code :} and scope {@code /} literal,
 * because that is how the store's route grammar matches a coordinate and how the qits CLI sends it;
 * it is held to the declaration charset first, so nothing else can reach the path. A <b>go</b> module's
 * newest is read from the GOPROXY's own {@code @v/list} instead: the newest platform release listed
 * (by date, then time), answered <b>as its calver</b> ({@code v0.20260919.40352} is {@code
 * 2026.919.40352}, the rule qits-maintenance's {@code Calver.fromGo} reads back), so the join's
 * {@code unchanged since <v>} is spelled like every other release version. A 404, a 410 or a list
 * with no platform release in it is absent.
 *
 * <p><b>The address is the one qits-ci already reaches the store at, never a new key</b> — {@link
 * HttpImagePins}' rule and {@link ArtifactsOrigin}'s derivation: {@code qits.artifacts.url} when a
 * deployment sets it, otherwise the origin of {@code qits.artifacts.maven.registry-url}. The maven
 * root is {@code qits.artifacts.maven.registry-url} itself when no explicit origin is set (it IS the
 * hosted maven root), and {@code <origin>/artifacts/maven/maven} when one is; the npm root is {@code
 * <origin>/artifacts/npm/npm} — the same two paths {@code CiSlotAddresses} tells a step.
 *
 * <p><b>The {@code qits} bearer when there is one</b>, for {@link HttpImagePins}' reason
 * (qits-1414): the store is reached at its edge host, {@code registry.qits.<domain>}, and every call
 * this service makes there carries its own credential. qits-artifacts' {@code PublishGuard} guards
 * only the publish verbs and lets every read through, so a missing token costs the header and never
 * the call ({@link ArtifactsOrigin#withBearer}).
 *
 * <p>An instance {@code HttpClient}, not a static one — a static client is created at image-build
 * time and native-image refuses the heap it lands in. Wrapped through {@link QitsHttpClients}, like
 * every hand-rolled client in this deployable. The packument is walked with {@code readTree}, which
 * binds nothing, so no reflection registration is owed.
 */
@ApplicationScoped
public class HttpArtifactPresence implements CiArtifactPresence {

  /** Bound on opening the socket. */
  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);

  /** Bound on the whole exchange — a packument of a long-lived package is the largest answer. */
  static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

  /** qits-artifacts' hosted maven repository under its root. */
  static final String MAVEN_PATH = "/artifacts/maven/maven";

  /** qits-artifacts' hosted npm repository under its root, the one {@code @qits/*} publishes to. */
  static final String NPM_PATH = "/artifacts/npm/npm";

  /** qits-artifacts' hosted Go modules under its root, the GOPROXY a release publishes to. */
  static final String GO_PATH = "/artifacts/go/go";

  /** A calver release version, the CLI's {@code GoVersion} grammar: {@code YYYY.MDD.HMMSS}. */
  private static final Pattern CALVER =
      Pattern.compile("([1-9][0-9]{3})\\.([1-9][0-9]{2,3})\\.(0|[1-9][0-9]*)");

  /** A platform release in Go's spelling: {@code v0.YYYYMMDD.HMMSS}. */
  private static final Pattern GO_RELEASE =
      Pattern.compile("v0\\.([0-9]{4})([0-9]{2})([0-9]{2})\\.(0|[1-9][0-9]*)");

  /** What a declared go module name may be: module path characters, {@code /}-separated. */
  private static final Pattern GO_NAME =
      Pattern.compile("[A-Za-z0-9._~-]+(?:/[A-Za-z0-9._~-]+)*");

  /** qits-artifacts' content-hash door under its root (qits-620). */
  static final String CONTENT_HASHES_PATH = "/artifacts/content-hashes";

  /** What a declared coordinate may be — the slot parser's {@code SCRIPT_SAFE}, no {@code ..}. */
  private static final String COORDINATE = "[A-Za-z0-9._:/@+-]+";

  private HttpClient client;

  private final ObjectMapper json = new ObjectMapper();

  @ConfigProperty(name = "qits.artifacts.url")
  Optional<String> artifactsUrl;

  @ConfigProperty(name = "qits.artifacts.maven.registry-url")
  String artifactsMavenRegistryUrl;

  /** The platform's domain, which the go module prefix {@code qits.<domain>} is made of. */
  @ConfigProperty(name = "qits.ci.domain")
  Optional<String> domain;

  @Inject QitsHttpClients clients;

  /** The {@code qits} oidc client's bearer ({@code IdpGitHostBearer}), sent when there is one. */
  @Inject GitHostBearer bearer;

  /**
   * Built here rather than at the field — see {@code HttpGitConfigSource#buildClient} for why a
   * field initializer cannot reach an injected collaborator.
   */
  @PostConstruct
  void buildClient() {
    client = clients.wrap(HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build());
  }

  @Override
  public Probe probe(CiArtifact.Type type, String name, String version) {
    if (type == null || name == null || name.isBlank() || version == null || version.isBlank()) {
      return Probe.inconclusive("nothing to ask: type " + type + ", name " + name + ", version " + version);
    }
    return switch (type) {
      case MAVEN -> maven(name, version);
      case NPM -> npm(name, version);
      case GO -> go(name, version);
      default -> Probe.inconclusive("qits-artifacts is not asked about a " + type.declared() + " artifact");
    };
  }

  @Override
  public Probe newest(CiArtifact.Type type, String name) {
    if (type == CiArtifact.Type.GO) {
      return goNewest(name);
    }
    if (type != CiArtifact.Type.MAVEN && type != CiArtifact.Type.NPM) {
      return Probe.inconclusive(
          "qits-artifacts keeps no newest version for a "
              + (type == null ? "null" : type.declared())
              + " artifact");
    }
    if (name == null || !name.matches(COORDINATE) || name.contains("..")) {
      return Probe.inconclusive("'" + name + "' is not a coordinate the store can be asked about");
    }
    String origin = origin();
    if (origin.isBlank()) {
      return unconfigured();
    }
    String url = origin + CONTENT_HASHES_PATH + "/" + type.declared() + "/" + name + "/-/newest";
    try {
      HttpResponse<String> response =
          client.send(
              ArtifactsOrigin.withBearer(
                      HttpRequest.newBuilder(URI.create(url))
                          .timeout(REQUEST_TIMEOUT)
                          .header("Accept", "application/json")
                          .GET(),
                      bearer)
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() == 404) {
        return Probe.absent("GET " + url + " answered 404");
      }
      if (response.statusCode() != 200) {
        return Probe.inconclusive("GET " + url + " answered HTTP " + response.statusCode());
      }
      JsonNode version = json.readTree(response.body()).path("version");
      if (!version.isTextual() || version.asText().isBlank()) {
        return Probe.inconclusive("GET " + url + " answered 200 with no 'version'");
      }
      return Probe.newest(
          version.asText(), "GET " + url + " answered version " + version.asText());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return Probe.inconclusive("GET " + url + " was not asked: interrupted");
    } catch (Exception e) {
      return Probe.inconclusive("GET " + url + " could not be asked: " + e);
    }
  }

  private Probe maven(String coordinate, String version) {
    String root = mavenRoot();
    if (root.isBlank()) {
      return unconfigured();
    }
    int colon = coordinate.indexOf(':');
    if (colon <= 0 || colon == coordinate.length() - 1 || coordinate.indexOf(':', colon + 1) >= 0) {
      return Probe.inconclusive(
          "'" + coordinate + "' is not a groupId:artifactId coordinate, so no pom path can be built");
    }
    String groupPath = coordinate.substring(0, colon).replace('.', '/');
    String artifactId = coordinate.substring(colon + 1);
    String url =
        root
            + "/"
            + segments(groupPath)
            + "/"
            + segment(artifactId)
            + "/"
            + segment(version)
            + "/"
            + segment(artifactId + "-" + version + ".pom");
    try {
      HttpResponse<Void> response =
          client.send(
              ArtifactsOrigin.withBearer(
                      HttpRequest.newBuilder(URI.create(url)).timeout(REQUEST_TIMEOUT).GET(), bearer)
                  .build(),
              HttpResponse.BodyHandlers.discarding());
      return switch (response.statusCode()) {
        case 200 -> Probe.present("GET " + url + " answered 200");
        case 404 -> Probe.absent("GET " + url + " answered 404");
        default -> Probe.inconclusive("GET " + url + " answered HTTP " + response.statusCode());
      };
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return Probe.inconclusive("GET " + url + " was not asked: interrupted");
    } catch (Exception e) {
      return Probe.inconclusive("GET " + url + " could not be asked: " + e);
    }
  }

  private Probe npm(String name, String version) {
    String origin = origin();
    if (origin.isBlank()) {
      return unconfigured();
    }
    String url = origin + NPM_PATH + "/" + npmPackageSegment(name);
    try {
      HttpResponse<String> response =
          client.send(
              ArtifactsOrigin.withBearer(
                      HttpRequest.newBuilder(URI.create(url))
                          .timeout(REQUEST_TIMEOUT)
                          .header("Accept", "application/json")
                          .GET(),
                      bearer)
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() == 404) {
        return Probe.absent("GET " + url + " answered 404");
      }
      if (response.statusCode() != 200) {
        return Probe.inconclusive("GET " + url + " answered HTTP " + response.statusCode());
      }
      JsonNode versions = json.readTree(response.body()).path("versions");
      if (!versions.isObject()) {
        return Probe.inconclusive("GET " + url + " answered 200 with no 'versions' object");
      }
      return versions.has(version)
          ? Probe.present("GET " + url + " lists versions[" + version + "]")
          : Probe.absent("GET " + url + " does not list versions[" + version + "]");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return Probe.inconclusive("GET " + url + " was not asked: interrupted");
    } catch (Exception e) {
      return Probe.inconclusive("GET " + url + " could not be asked: " + e);
    }
  }

  private Probe go(String name, String version) {
    String goVersion = goVersionOf(version);
    if (goVersion == null) {
      return Probe.inconclusive(
          "'" + version + "' is not a release version (YYYY.MDD.HMMSS), so it has no Go spelling");
    }
    String root = goModuleRoot(name);
    if (root.startsWith("!")) {
      return Probe.inconclusive(root.substring(1));
    }
    String url = root + "/@v/" + escape(goVersion) + ".info";
    try {
      HttpResponse<Void> response =
          client.send(
              ArtifactsOrigin.withBearer(
                      HttpRequest.newBuilder(URI.create(url))
                          .timeout(REQUEST_TIMEOUT)
                          .header("Accept", "application/json")
                          .GET(),
                      bearer)
                  .build(),
              HttpResponse.BodyHandlers.discarding());
      return switch (response.statusCode()) {
        case 200 -> Probe.present("GET " + url + " answered 200");
        case 404, 410 -> Probe.absent("GET " + url + " answered " + response.statusCode());
        default -> Probe.inconclusive("GET " + url + " answered HTTP " + response.statusCode());
      };
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return Probe.inconclusive("GET " + url + " was not asked: interrupted");
    } catch (Exception e) {
      return Probe.inconclusive("GET " + url + " could not be asked: " + e);
    }
  }

  private Probe goNewest(String name) {
    String root = goModuleRoot(name);
    if (root.startsWith("!")) {
      return Probe.inconclusive(root.substring(1));
    }
    String url = root + "/@v/list";
    try {
      HttpResponse<String> response =
          client.send(
              ArtifactsOrigin.withBearer(
                      HttpRequest.newBuilder(URI.create(url)).timeout(REQUEST_TIMEOUT).GET(), bearer)
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() == 404 || response.statusCode() == 410) {
        return Probe.absent("GET " + url + " answered " + response.statusCode());
      }
      if (response.statusCode() != 200) {
        return Probe.inconclusive("GET " + url + " answered HTTP " + response.statusCode());
      }
      String newestGo = null;
      for (String line : response.body().split("\\R")) {
        String candidate = line.trim();
        if (calverOfGo(candidate) != null
            && (newestGo == null || compareGo(candidate, newestGo) > 0)) {
          newestGo = candidate;
        }
      }
      if (newestGo == null) {
        return Probe.absent("GET " + url + " lists no platform release version");
      }
      String calver = calverOfGo(newestGo);
      return Probe.newest(
          calver, "GET " + url + " answered newest " + newestGo + " (release " + calver + ")");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return Probe.inconclusive("GET " + url + " was not asked: interrupted");
    } catch (Exception e) {
      return Probe.inconclusive("GET " + url + " could not be asked: " + e);
    }
  }

  /**
   * {@code <origin>/artifacts/go/go/<escaped qits.<domain>/<name>>}, or a reason prefixed with
   * {@code !} when the module cannot be addressed — no origin, no public domain, or a name that is
   * not a module path below the prefix.
   */
  private String goModuleRoot(String name) {
    if (name == null || !GO_NAME.matcher(name).matches() || name.contains("..")) {
      return "!'" + name + "' is not a module path below the platform's go prefix";
    }
    String origin = origin();
    if (origin.isBlank()) {
      return "!" + unconfigured().detail();
    }
    Optional<String> platformDomain = moduleDomain();
    if (platformDomain.isEmpty()) {
      return "!this deployment states no qits.ci.domain, so the go module prefix"
          + " qits.<domain> cannot be composed";
    }
    return origin + GO_PATH + "/" + escape("qits." + platformDomain.get() + "/" + name);
  }

  /**
   * The domain folded as {@code CiSlotAddresses} and the qits CLI fold it — trimmed, lowercased,
   * outer dots dropped. Unlike a lease address it need not be a public name: the probe only asks the
   * store about a path, and a clone's store holds its modules under {@code qits.localhost/…}.
   */
  Optional<String> moduleDomain() {
    return (domain == null ? Optional.<String>empty() : domain)
        .map(String::trim)
        .map(value -> value.toLowerCase(Locale.ROOT).replaceAll("^\\.+|\\.+$", ""))
        .filter(value -> !value.isEmpty() && value.matches("[a-z0-9.-]+"));
  }

  /**
   * A module path or version escaped as the module proxy protocol says: every uppercase letter is
   * {@code !} followed by its lowercase, so a case-insensitive file system can hold it. Everything
   * else the name grammar admits is already safe in a URL path.
   */
  static String escape(String path) {
    StringBuilder out = new StringBuilder(path.length());
    for (char c : path.toCharArray()) {
      if (c >= 'A' && c <= 'Z') {
        out.append('!').append(Character.toLowerCase(c));
      } else {
        out.append(c);
      }
    }
    return out.toString();
  }

  /**
   * The Go spelling of a calver release, the qits CLI's {@code GoVersion.of}: {@code
   * 2026.1204.81632} is {@code v0.20261204.81632}, {@code 2026.906.1} is {@code v0.20260906.1}. Null
   * for anything else.
   */
  static String goVersionOf(String calver) {
    Matcher m = CALVER.matcher(calver);
    if (!m.matches()) {
      return null;
    }
    String monthDay = m.group(2);
    int month = Integer.parseInt(monthDay.substring(0, monthDay.length() - 2));
    int day = Integer.parseInt(monthDay.substring(monthDay.length() - 2));
    if (month < 1 || month > 12 || day < 1 || day > 31) {
      return null;
    }
    return "v0." + m.group(1) + String.format("%02d%02d", month, day) + "." + m.group(3);
  }

  /**
   * The calver a platform Go version was published from, qits-maintenance's {@code Calver.fromGo}:
   * {@code v0.20261204.81632} is {@code 2026.1204.81632}, {@code v0.20260919.40352} is {@code
   * 2026.919.40352}. Null for any other version, a pseudo-version included.
   */
  public static String calverOfGo(String goVersion) {
    Matcher m = GO_RELEASE.matcher(goVersion);
    if (!m.matches()) {
      return null;
    }
    int month = Integer.parseInt(m.group(2));
    int day = Integer.parseInt(m.group(3));
    if (month < 1 || month > 12 || day < 1 || day > 31) {
      return null;
    }
    return m.group(1) + "." + (month * 100 + day) + "." + m.group(4);
  }

  /** Release order of two platform Go versions: by date, then by time, numerically. */
  private static int compareGo(String left, String right) {
    Matcher l = GO_RELEASE.matcher(left);
    Matcher r = GO_RELEASE.matcher(right);
    l.matches();
    r.matches();
    String leftDate = l.group(1) + l.group(2) + l.group(3);
    String rightDate = r.group(1) + r.group(2) + r.group(3);
    int byDate = leftDate.compareTo(rightDate);
    if (byDate != 0) {
      return byDate;
    }
    String leftTime = l.group(4);
    String rightTime = r.group(4);
    return leftTime.length() != rightTime.length()
        ? Integer.compare(leftTime.length(), rightTime.length())
        : leftTime.compareTo(rightTime);
  }

  /** The hosted maven root, {@code ""} when the deployment states no artifacts address at all. */
  String mavenRoot() {
    String explicit = ArtifactsOrigin.explicit(artifactsUrl);
    if (explicit != null) {
      return explicit + MAVEN_PATH;
    }
    String configured = artifactsMavenRegistryUrl == null ? "" : artifactsMavenRegistryUrl.trim();
    return configured.replaceAll("/+$", "");
  }

  /** The store's origin, {@code ""} when none is stated. */
  String origin() {
    return ArtifactsOrigin.of(artifactsUrl, artifactsMavenRegistryUrl);
  }

  private static Probe unconfigured() {
    return Probe.inconclusive(
        "this deployment states no qits-artifacts origin (qits.artifacts.url,"
            + " qits.artifacts.maven.registry-url), so the store cannot be asked");
  }

  /**
   * A package name as ONE path segment, the way the npm CLI sends it: a scoped name keeps its
   * literal {@code @} and has its slash spelled {@code %2f} ({@code @qits%2fui-components}). That is
   * the exact shape qits-artifacts' route grammar matches ({@code NpmPaths.PACKAGE} in
   * qits-registries-javalib) — a {@code %40} would not match it, so this is not a plain encode.
   */
  static String npmPackageSegment(String name) {
    int slash = name.indexOf('/');
    if (name.startsWith("@") && slash > 1) {
      return "@" + segment(name.substring(1, slash)) + "%2f" + segment(name.substring(slash + 1));
    }
    return segment(name);
  }

  /** Each {@code /}-separated part of a path encoded on its own, the slashes kept. */
  private static String segments(String path) {
    StringBuilder out = new StringBuilder();
    for (String part : path.split("/", -1)) {
      if (!out.isEmpty()) {
        out.append('/');
      }
      out.append(segment(part));
    }
    return out.toString();
  }

  /** One path segment, percent-encoded — a {@code /} inside it included. */
  private static String segment(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }
}
