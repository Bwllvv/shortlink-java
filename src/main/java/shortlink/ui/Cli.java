package shortlink.ui;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import shortlink.core.LinkService;
import shortlink.infra.Config;

public final class Cli {
  public static final String HELP =
      """
Shortlink — Java URL shortener
java -jar target/shortlink.jar [options] COMMAND

serve                           Start server; stop with Ctrl+C
user create                     Create user and save secret UUID in profile
whoami                          Show current profile UUID
shorten URL [--ttl PT1H] [--limit 5]
list                            Show this user's active links
open CODE_OR_SHORT_URL          Count one visit and open original URL in browser
open CODE_OR_SHORT_URL --no-browser   Count one visit and print URL (headless mode)
edit CODE [--url URL] [--ttl PT2H] [--limit 10]
delete CODE                     Delete a link you own
notifications                   Show TTL / limit notices (newest 100 by default)
help                            Show this help

Common options: --config FILE (default config.properties)
                --profile FILE (default .profiles/default.uuid)
                --server URL (override server URL for CLI requests)
TTL uses ISO-8601: PT30S, PT10M, PT24H, P7D; edited TTL starts now.
Example: java -jar target/shortlink.jar --profile .profiles/alice.uuid user create
Example: java -jar target/shortlink.jar --profile .profiles/alice.uuid shorten https://example.com --limit 2
The UUID is a secret bearer credential. Never publish profile or database files.
""";

  private final HttpClient client =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(5))
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  public int run(String[] args, PrintWriter out, PrintWriter err, Browser browser) {
    try {
      Parsed p = parse(args);
      if (p.words().isEmpty()
          || p.words().get(0).equals("help")
          || p.options().containsKey("help")) {
        out.print(HELP);
        return 0;
      }
      String command = p.words().get(0);
      if (command.equals("serve")) {
        throw new IllegalArgumentException("serve is handled by the application entry point");
      }
      Set<String> allowed =
          switch (command) {
            case "shorten", "edit" -> Set.of("config", "profile", "server", "url", "ttl", "limit");
            case "open" -> Set.of("config", "profile", "server", "no-browser");
            case "user", "whoami", "list", "delete", "notifications" ->
                Set.of("config", "profile", "server");
            default ->
                throw new IllegalArgumentException("Unknown command: " + command + ". Run help.");
          };
      if (!allowed.containsAll(p.options().keySet())) {
        throw new IllegalArgumentException("Unsupported option for " + command);
      }
      int expected =
          switch (command) {
            case "user", "shorten", "open", "edit", "delete" -> 2;
            default -> 1;
          };
      if (p.words().size() != expected) {
        throw new IllegalArgumentException("Wrong arguments for " + command + ". Run help.");
      }
      if (command.equals("shorten") && p.options().containsKey("url")) {
        throw new IllegalArgumentException("Use shorten URL, not --url");
      }
      Path profile = Path.of(p.options().getOrDefault("profile", ".profiles/default.uuid"));
      if (command.equals("whoami")) {
        out.println(readProfile(profile));
        return 0;
      }
      String base = p.options().get("server");
      if (base == null) {
        base =
            Config.load(Path.of(p.options().getOrDefault("config", "config.properties"))).baseUrl();
      }
      validateBase(base);
      base = base.replaceAll("/$", "");
      if (command.equals("user")) {
        if (!p.words().get(1).equals("create")) {
          throw new IllegalArgumentException("Use: user create");
        }
        createProfile(profile, base);
        out.println(
            "User created. Secret UUID saved in "
                + profile
                + ". Use this profile for later commands.");
        return 0;
      }
      if (command.equals("open")) {
        String body =
            request(
                base, "POST", "/api/visit/" + shortCode(p.words().get(1), base), null, Map.of());
        String url = body.lines().findFirst().orElseThrow();
        out.println(body.stripTrailing());
        if (!p.options().containsKey("no-browser")) {
          try {
            browser.open(url);
            out.println("Browser opened.");
          } catch (IOException e) {
            err.println(
                "Visit counted, but browser could not start: "
                    + e.getMessage()
                    + ". Open the URL printed above manually; do not retry open just to launch"
                    + " it.");
            return 1;
          }
        }
        return 0;
      }
      UUID owner = readProfile(profile);
      Map<String, String> fields = new HashMap<>();
      for (String key : List.of("ttl", "limit", "url")) {
        if (p.options().containsKey(key)) {
          fields.put(key, p.options().get(key));
        }
      }
      String body =
          switch (command) {
            case "shorten" -> {
              fields.put("url", p.words().get(1));
              yield request(base, "POST", "/api/links", owner, fields);
            }
            case "list" -> request(base, "GET", "/api/links", owner, Map.of());
            case "notifications" -> request(base, "GET", "/api/notifications", owner, Map.of());
            case "edit" ->
                request(
                    base,
                    "PATCH",
                    "/api/links/" + shortCode(p.words().get(1), base),
                    owner,
                    fields);
            case "delete" ->
                request(
                    base,
                    "DELETE",
                    "/api/links/" + shortCode(p.words().get(1), base),
                    owner,
                    Map.of());
            default -> throw new IllegalArgumentException("Unknown command");
          };
      out.println(body.stripTrailing());
      return 0;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      err.println("Interrupted");
      return 1;
    } catch (IOException e) {
      err.println(
          "I/O error: " + e.getMessage() + ". Check the server (serve), config and profile path.");
      return 1;
    } catch (IllegalArgumentException | IllegalStateException e) {
      err.println("Error: " + e.getMessage());
      return 1;
    } finally {
      out.flush();
      err.flush();
    }
  }

  private void createProfile(Path path, String base) throws IOException, InterruptedException {
    Path absolute = path.toAbsolutePath();
    Files.createDirectories(absolute.getParent());
    if (Files.getFileStore(absolute.getParent()).supportsFileAttributeView("posix")) {
      Files.createFile(
          absolute,
          PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    } else {
      Files.createFile(absolute);
    }
    boolean saved = false;
    try {
      String id = request(base, "POST", "/api/users", null, Map.of()).strip();
      UUID.fromString(id);
      Files.writeString(absolute, id + "\n", StandardCharsets.UTF_8, StandardOpenOption.WRITE);
      saved = true;
    } finally {
      if (!saved) {
        Files.deleteIfExists(absolute);
      }
    }
  }

  private static UUID readProfile(Path path) throws IOException {
    String id = Files.readString(path, StandardCharsets.UTF_8).strip();
    if (!id.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) {
      throw new IllegalArgumentException("Invalid UUID profile: " + path);
    }
    return UUID.fromString(id);
  }

  private String request(
      String base, String method, String path, UUID owner, Map<String, String> fields)
      throws IOException, InterruptedException {
    var builder = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(15));
    if (owner != null) {
      builder.header("Authorization", "Bearer " + owner);
    }
    String body =
        String.join(
            "&",
            fields.entrySet().stream()
                .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
                .toList());
    builder.header("Content-Type", "application/x-www-form-urlencoded; charset=utf-8");
    builder.method(method, HttpRequest.BodyPublishers.ofString(body));
    var response =
        client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    if (response.statusCode() >= 400) {
      throw new IllegalStateException(
          "HTTP " + response.statusCode() + ": " + response.body().strip());
    }
    return response.body();
  }

  private static String encode(String text) {
    return URLEncoder.encode(text, StandardCharsets.UTF_8);
  }

  private static void validateBase(String base) {
    LinkService.validateUrl(base, 4096);
    URI uri = URI.create(base);
    if ((!uri.getPath().isEmpty() && !uri.getPath().equals("/"))
        || uri.getQuery() != null
        || uri.getFragment() != null) {
      throw new IllegalArgumentException("Server URL must not contain path, query or fragment");
    }
  }

  private static String shortCode(String value, String base) {
    String prefix = base + "/s/";
    String code = value.startsWith(prefix) ? value.substring(prefix.length()) : value;
    if (!code.matches("[A-Za-z0-9_-]{8,64}")) {
      throw new IllegalArgumentException("Use a short code or a short URL from this server");
    }
    return code;
  }

  public record Parsed(List<String> words, Map<String, String> options) {}

  public static Parsed parse(String[] args) {
    List<String> words = new ArrayList<>();
    Map<String, String> options = new HashMap<>();
    for (int i = 0; i < args.length; i++) {
      String arg = args[i];
      if (arg.startsWith("--")) {
        String key = arg.substring(2);
        String value = "true";
        if (!Set.of("no-browser", "help").contains(key)) {
          if (!Set.of("config", "profile", "server", "url", "ttl", "limit").contains(key)) {
            throw new IllegalArgumentException("Unknown option: " + arg);
          }
          if (++i >= args.length || args[i].startsWith("--")) {
            throw new IllegalArgumentException("Missing value for " + arg);
          }
          value = args[i];
        }
        if (options.putIfAbsent(key, value) != null) {
          throw new IllegalArgumentException("Repeated option: " + arg);
        }
      } else {
        words.add(arg);
      }
    }
    return new Parsed(List.copyOf(words), Map.copyOf(options));
  }
}
