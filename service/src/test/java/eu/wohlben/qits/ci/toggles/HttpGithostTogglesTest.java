package eu.wohlben.qits.ci.toggles;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The githost toggles read (qits-3142): on, off, and every failure reads as off. */
class HttpGithostTogglesTest {

  private HttpServer server;
  private final Map<String, String> bodies = new ConcurrentHashMap<>();
  private final List<String> seen = new CopyOnWriteArrayList<>();
  private final AtomicLong now = new AtomicLong(1_000_000_000L);

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/toggles/api/toggle/",
        exchange -> {
          seen.add(
              exchange.getRequestURI().getPath()
                  + " "
                  + exchange.getRequestHeaders().getFirst("Authorization"));
          String slug = exchange.getRequestURI().getPath().split("/")[4];
          String body = bodies.get(slug);
          if (body == null) {
            exchange.sendResponseHeaders(500, -1);
          } else {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
          }
          exchange.close();
        });
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop(0);
  }

  private HttpGithostToggles toggles(String url) {
    HttpGithostToggles toggles = new HttpGithostToggles();
    toggles.togglesUrl = Optional.ofNullable(url);
    toggles.bearer = () -> Optional.of("system-token");
    toggles.clock = now::get;
    toggles.buildClient();
    return toggles;
  }

  private String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  @Test
  void onWhenTheToggleAnswersTrueWithTheSystemBearer() {
    bodies.put(GithostToggles.CI_READS, "true");
    assertTrue(toggles(url()).on(GithostToggles.CI_READS));
    assertEquals(
        List.of("/toggles/api/toggle/githost-go-ci-reads/boolean Bearer system-token"), seen);
  }

  @Test
  void offWhenTheToggleAnswersFalse() {
    bodies.put(GithostToggles.WRITES, "false");
    assertFalse(toggles(url()).on(GithostToggles.WRITES));
  }

  @Test
  void offWhenTheToggleCallFails() {
    assertFalse(toggles(url()).on(GithostToggles.API_READS), "HTTP 500 reads as off");
    assertFalse(toggles("http://127.0.0.1:1").on(GithostToggles.API_READS), "refused reads off");
    assertFalse(toggles(null).on(GithostToggles.API_READS), "not configured reads off");
  }

  @Test
  void offWithoutABearer() {
    bodies.put(GithostToggles.CI_READS, "true");
    HttpGithostToggles toggles = toggles(url());
    toggles.bearer = Optional::empty;
    assertFalse(toggles.on(GithostToggles.CI_READS));
    assertTrue(seen.isEmpty());
  }

  @Test
  void anAnswerIsKeptOnlyAFewSeconds() {
    bodies.put(GithostToggles.CI_READS, "true");
    HttpGithostToggles toggles = toggles(url());
    assertTrue(toggles.on(GithostToggles.CI_READS));
    bodies.put(GithostToggles.CI_READS, "false");
    assertTrue(toggles.on(GithostToggles.CI_READS), "within the cache");
    now.addAndGet(HttpGithostToggles.CACHE_TTL.toNanos());
    assertFalse(toggles.on(GithostToggles.CI_READS), "a flip back reaches the next read");
    assertEquals(2, seen.size());
  }
}
