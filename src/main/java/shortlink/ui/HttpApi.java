package shortlink.ui;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import shortlink.core.LinkService;
import shortlink.core.Model;
import shortlink.core.Model.Link;
import shortlink.core.Model.Problem;

public final class HttpApi implements AutoCloseable {
  private final HttpServer server;
  private final ThreadPoolExecutor executor;
  private final LinkService service;
  private final String base;
  private final Consumer<String> log;

  public HttpApi(LinkService service, InetSocketAddress address, String base, Consumer<String> log)
      throws IOException {
    this.service = service;
    this.log = log;
    server = HttpServer.create(address, 64);
    this.base = base.isEmpty() ? "http://127.0.0.1:" + server.getAddress().getPort() : base;
    executor =
        new ThreadPoolExecutor(
            4,
            8,
            30,
            TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256),
            new ThreadPoolExecutor.CallerRunsPolicy());
    server.setExecutor(executor);
    server.createContext("/", this::handle);
    server.start();
  }

  public int port() {
    return server.getAddress().getPort();
  }

  private void handle(HttpExchange exchange) throws IOException {
    try {
      exchange.getResponseHeaders().set("Cache-Control", "no-store");
      exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
      dispatch(exchange);
    } catch (Problem problem) {
      int status =
          switch (problem.kind()) {
            case INVALID -> 400;
            case UNAUTHORIZED -> 401;
            case FORBIDDEN -> 403;
            case NOT_FOUND -> 404;
            case EXPIRED -> 410;
            case LIMIT -> 429;
          };
      send(exchange, status, problem.kind() + ": " + problem.getMessage());
    } catch (IllegalArgumentException e) {
      send(exchange, 400, "INVALID: " + e.getMessage());
    } catch (RuntimeException e) {
      log.accept("Request failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
      send(exchange, 500, "STORAGE_ERROR: operation was not committed; check server log");
    } finally {
      exchange.close();
    }
  }

  private void dispatch(HttpExchange e) throws IOException {
    String path = e.getRequestURI().getPath();
    String method = e.getRequestMethod();
    if (path.equals("/healthz")) {
      if (!method.equals("GET")) {
        methodNotAllowed(e, "GET");
        return;
      }
      send(e, 200, "OK");
      return;
    }
    if (path.equals("/api/users")) {
      if (!method.equals("POST")) {
        methodNotAllowed(e, "POST");
        return;
      }
      fields(e, Set.of());
      send(e, 201, service.register().toString());
      return;
    }
    if (path.startsWith("/s/")) {
      if (!method.equals("GET")) {
        methodNotAllowed(e, "GET");
        return;
      }
      var visit = service.visit(code(path.substring(3)));
      e.getResponseHeaders().set("Location", visit.url());
      if (visit.remaining() == 0) {
        e.getResponseHeaders().set("X-Shortlink-Notice", "Last permitted visit; limit reached");
      }
      e.sendResponseHeaders(302, -1);
      return;
    }
    if (path.startsWith("/api/visit/")) {
      if (!method.equals("POST")) {
        methodNotAllowed(e, "POST");
        return;
      }
      fields(e, Set.of());
      var visit = service.visit(code(path.substring(11)));
      send(
          e,
          200,
          visit.url()
              + "\nRemaining visits: "
              + visit.remaining()
              + (visit.remaining() == 0
                  ? "\nNOTICE: visit limit reached; subsequent visits will be blocked"
                  : ""));
      return;
    }
    if (path.equals("/api/notifications")) {
      if (!method.equals("GET")) {
        methodNotAllowed(e, "GET");
        return;
      }
      var notices = service.notifications(owner(e));
      send(
          e,
          200,
          notices.isEmpty()
              ? "No notifications"
              : String.join(
                  "\n",
                  notices.stream()
                      .map(n -> n.at() + " " + n.kind() + " " + n.code() + " — " + n.message())
                      .toList()));
      return;
    }
    if (path.equals("/api/links")) {
      if (method.equals("GET")) {
        var links = service.list(owner(e));
        send(
            e,
            200,
            links.isEmpty()
                ? "No active links"
                : String.join("\n", links.stream().map(this::format).toList()));
      } else if (method.equals("POST")) {
        UUID user = owner(e);
        Map<String, String> f = fields(e, Set.of("url", "limit", "ttl"));
        send(e, 201, format(service.create(user, f.get("url"), limit(f), ttl(f))));
      } else {
        methodNotAllowed(e, "GET, POST");
      }
      return;
    }
    if (path.startsWith("/api/links/")) {
      String code = code(path.substring(11));
      if (method.equals("PATCH")) {
        UUID user = owner(e);
        Map<String, String> f = fields(e, Set.of("url", "limit", "ttl"));
        send(e, 200, format(service.edit(user, code, f.get("url"), limit(f), ttl(f))));
      } else if (method.equals("DELETE")) {
        service.delete(owner(e), code);
        send(e, 200, "Deleted " + code);
      } else {
        methodNotAllowed(e, "PATCH, DELETE");
      }
      return;
    }
    send(e, 404, "NOT_FOUND: unknown endpoint. Use the CLI help command.");
  }

  private String format(Link link) {
    return base
        + "/s/"
        + link.code()
        + "\n  URL: "
        + link.url()
        + "\n  Visits: "
        + link.visits()
        + "/"
        + link.limit()
        + "\n  Expires: "
        + link.expiresAt()
        + (link.visits() >= link.limit() ? "\n  NOTICE: limit reached; link is blocked" : "");
  }

  private static UUID owner(HttpExchange e) {
    String auth = e.getRequestHeaders().getFirst("Authorization");
    if (auth == null
        || !auth.matches(
            "Bearer [0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")) {
      throw new Problem(Model.Kind.UNAUTHORIZED, "Missing or invalid UUID bearer credential");
    }
    return UUID.fromString(auth.substring(7));
  }

  private static String code(String code) {
    if (!code.matches("[A-Za-z0-9_-]{8,64}")) {
      throw Model.invalid("Invalid short code");
    }
    return code;
  }

  private static Long limit(Map<String, String> f) {
    return f.containsKey("limit") ? Long.valueOf(f.get("limit")) : null;
  }

  private static Duration ttl(Map<String, String> f) {
    try {
      return f.containsKey("ttl") ? Duration.parse(f.get("ttl")) : null;
    } catch (java.time.DateTimeException e) {
      throw Model.invalid("TTL must use ISO-8601, e.g. PT30S or P7D");
    }
  }

  private static Map<String, String> fields(HttpExchange e, Set<String> allowed)
      throws IOException {
    byte[] bytes = e.getRequestBody().readNBytes(1_048_577);
    if (bytes.length > 1_048_576) {
      throw Model.invalid("Request body is too large");
    }
    Map<String, String> fields = new HashMap<>();
    if (bytes.length == 0) {
      return fields;
    }
    String type = e.getRequestHeaders().getFirst("Content-Type");
    if (type == null
        || !type.toLowerCase(java.util.Locale.ROOT)
            .startsWith("application/x-www-form-urlencoded")) {
      throw Model.invalid("Use application/x-www-form-urlencoded");
    }
    for (String item : new String(bytes, StandardCharsets.UTF_8).split("&", -1)) {
      String[] pair = item.split("=", 2);
      if (pair.length != 2) {
        throw Model.invalid("Malformed form field");
      }
      String key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
      String value = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
      if (!allowed.contains(key) || fields.putIfAbsent(key, value) != null) {
        throw Model.invalid("Unknown or repeated field: " + key);
      }
    }
    return fields;
  }

  private static void methodNotAllowed(HttpExchange e, String allow) throws IOException {
    e.getResponseHeaders().set("Allow", allow);
    send(e, 405, "METHOD_NOT_ALLOWED: use " + allow);
  }

  private static void send(HttpExchange e, int status, String text) throws IOException {
    byte[] bytes = (text + "\n").getBytes(StandardCharsets.UTF_8);
    e.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
    e.sendResponseHeaders(status, bytes.length);
    e.getResponseBody().write(bytes);
  }

  @Override
  public void close() {
    server.stop(1);
    executor.shutdown();
    try {
      if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
        executor.shutdownNow();
      }
    } catch (InterruptedException e) {
      executor.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }
}
