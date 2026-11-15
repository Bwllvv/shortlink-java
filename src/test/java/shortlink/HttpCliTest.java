package shortlink;

import static org.junit.jupiter.api.Assertions.*;
import static shortlink.TestSupport.*;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import shortlink.core.LinkService;
import shortlink.infra.StateStore;
import shortlink.ui.Browser;
import shortlink.ui.Cli;
import shortlink.ui.HttpApi;

class HttpCliTest {
  @TempDir Path dir;
  private HttpApi api;
  private LinkService service;
  private MutableClock clock;
  private String base;
  private final HttpClient client =
      HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
  private String output;
  private String error;

  @BeforeEach
  void setup() throws IOException {
    clock = new MutableClock();
    service = service(new StateStore(), clock);
    api = new HttpApi(service, new InetSocketAddress("127.0.0.1", 0), "", ignored -> {});
    base = "http://127.0.0.1:" + api.port();
  }

  @AfterEach
  void teardown() {
    if (api != null) {
      api.close();
    }
  }

  private HttpResponse<String> request(String method, String path, UUID owner, String body)
      throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create(base + path))
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .method(method, HttpRequest.BodyPublishers.ofString(body));
    if (owner != null) {
      builder.header("Authorization", "Bearer " + owner);
    }
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private int cli(Browser browser, String... args) {
    var out = new StringWriter();
    var err = new StringWriter();
    List<String> all =
        new ArrayList<>(
            List.of("--server", base, "--profile", dir.resolve("user.uuid").toString()));
    all.addAll(List.of(args));
    int code =
        new Cli()
            .run(all.toArray(String[]::new), new PrintWriter(out), new PrintWriter(err), browser);
    output = out.toString();
    error = err.toString();
    return code;
  }

  @Test
  void fullCliLifecycleWithBrowserAndOwnerAdministration() throws Exception {
    var opened = new ArrayList<String>();
    assertEquals(0, cli(opened::add, "user", "create"), error);
    assertTrue(Files.exists(dir.resolve("user.uuid")));
    assertEquals(0, cli(opened::add, "shorten", URL, "--limit", "1", "--ttl", "PT1H"), error);
    String shortUrl = output.lines().findFirst().orElseThrow();
    assertEquals(0, cli(opened::add, "open", shortUrl), error);
    assertEquals(List.of(URL), opened);
    assertTrue(output.contains("NOTICE: visit limit reached"));
    assertEquals(1, cli(opened::add, "open", shortUrl));
    assertTrue(error.contains("429"));
    assertEquals(
        0,
        cli(opened::add, "edit", shortUrl, "--limit", "2", "--url", "https://example.org"),
        error);
    assertEquals(0, cli(opened::add, "open", shortUrl, "--no-browser"), error);
    assertTrue(output.contains("https://example.org"));
    assertEquals(1, opened.size());
    assertEquals(0, cli(opened::add, "notifications"), error);
    assertTrue(output.contains("LIMIT_REACHED"));
    assertEquals(0, cli(opened::add, "delete", shortUrl), error);
    assertEquals(0, cli(opened::add, "list"), error);
    assertTrue(output.contains("No active links"));
  }

  @Test
  void httpRedirectUsesOriginalUrlAndBlocksNextVisit() throws Exception {
    UUID user = service.register();
    var link = service.create(user, URL, 1L, null);
    var first = request("GET", "/s/" + link.code(), null, "");
    assertEquals(302, first.statusCode());
    assertEquals(URL, first.headers().firstValue("Location").orElseThrow());
    assertEquals("no-store", first.headers().firstValue("Cache-Control").orElseThrow());
    assertEquals(429, request("GET", "/s/" + link.code(), null, "").statusCode());
    assertEquals(1, service.list(user).get(0).visits());
  }

  @Test
  void apiCannotEditOrDeleteForeignLinkAndListsAreIsolated() throws Exception {
    UUID alice = service.register();
    UUID bob = service.register();
    var link = service.create(alice, URL, null, null);
    assertEquals(403, request("PATCH", "/api/links/" + link.code(), bob, "limit=8").statusCode());
    assertEquals(403, request("DELETE", "/api/links/" + link.code(), bob, "").statusCode());
    assertFalse(request("GET", "/api/links", bob, "").body().contains(link.code()));
    assertEquals(401, request("GET", "/api/links", null, "").statusCode());
    assertEquals(401, request("GET", "/api/links", UUID.randomUUID(), "").statusCode());
  }

  @Test
  void expiryProduces410AndOwnerNotification() throws Exception {
    UUID user = service.register();
    var link = service.create(user, URL, null, Duration.ofSeconds(1));
    clock.advance(Duration.ofSeconds(1));
    assertEquals(410, request("GET", "/s/" + link.code(), null, "").statusCode());
    assertTrue(request("GET", "/api/notifications", user, "").body().contains("TTL_EXPIRED"));
    assertEquals(404, request("GET", "/s/" + link.code(), null, "").statusCode());
  }

  @Test
  void malformedInputsReturn400AndServerKeepsWorking() throws Exception {
    UUID user = service.register();
    String url = "url=" + URLEncoder.encode(URL, StandardCharsets.UTF_8);
    for (String body :
        List.of(
            url + "&ttl=oops",
            url + "&limit=0",
            url + "&limit=9223372036854775808",
            url + "&surprise=1",
            url + "&limit=1&limit=2",
            "url=javascript%3Aalert%281%29")) {
      assertEquals(400, request("POST", "/api/links", user, body).statusCode(), body);
    }
    assertEquals(200, request("GET", "/healthz", null, "").statusCode());
  }

  @Test
  void headAndOtherMethodsDoNotConsumeVisits() throws Exception {
    UUID user = service.register();
    var link = service.create(user, URL, null, null);
    assertEquals(405, request("HEAD", "/s/" + link.code(), null, "").statusCode());
    assertEquals(405, request("GET", "/api/visit/" + link.code(), null, "").statusCode());
    assertEquals(0, service.list(user).get(0).visits());
  }

  @Test
  void browserFailureReportsCountedVisitWithoutRetry() {
    Browser broken =
        url -> {
          throw new IOException("no browser");
        };
    assertEquals(0, cli(broken, "user", "create"));
    assertEquals(0, cli(broken, "shorten", URL));
    String shortUrl = output.lines().findFirst().orElseThrow();
    assertEquals(1, cli(broken, "open", shortUrl));
    assertTrue(error.contains("Visit counted"));
    assertTrue(output.contains(URL));
    assertEquals(0, cli(broken, "list"));
    assertTrue(output.contains("Visits: 1/5"));
  }

  @Test
  void userCreationNeverOverwritesExistingProfile() throws Exception {
    assertEquals(0, cli(url -> {}, "user", "create"));
    String old = Files.readString(dir.resolve("user.uuid"));
    assertEquals(1, cli(url -> {}, "user", "create"));
    assertEquals(old, Files.readString(dir.resolve("user.uuid")));
  }

  @Test
  void unknownCommandMissingOptionAndExtraArgumentsFailClearly() {
    for (String[] args :
        List.of(
            new String[] {"oops"},
            new String[] {"shorten"},
            new String[] {"list", "extra"},
            new String[] {"shorten", URL, "--limit"},
            new String[] {"list", "--ttl", "PT1H"})) {
      assertEquals(1, cli(url -> {}, args));
      assertFalse(error.isBlank());
    }
  }

  @Test
  void helpDoesNotNeedServerOrConfig() {
    var out = new StringWriter();
    assertEquals(
        0,
        new Cli()
            .run(
                new String[] {"help"},
                new PrintWriter(out),
                new PrintWriter(new StringWriter()),
                url -> {}));
    assertTrue(out.toString().contains("shorten URL"));
    assertTrue(out.toString().contains("notifications"));
  }

  @Test
  void twoCliProfilesHaveSeparateUsersAndSeveralLinks() throws Exception {
    assertEquals(0, cli(url -> {}, "user", "create"));
    assertEquals(0, cli(url -> {}, "shorten", URL));
    assertEquals(0, cli(url -> {}, "shorten", URL));
    UUID alice = UUID.fromString(Files.readString(dir.resolve("user.uuid")).strip());
    Path bob = dir.resolve("bob.uuid");
    int status =
        new Cli()
            .run(
                new String[] {"--server", base, "--profile", bob.toString(), "user", "create"},
                new PrintWriter(new StringWriter()),
                new PrintWriter(new StringWriter()),
                url -> {});
    assertEquals(0, status);
    UUID bobId = UUID.fromString(Files.readString(bob).strip());
    assertNotEquals(alice, bobId);
    assertEquals(2, service.list(alice).size());
    assertTrue(service.list(bobId).isEmpty());
  }
}
