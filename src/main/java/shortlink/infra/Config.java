package shortlink.infra;

import static shortlink.core.Model.invalid;

import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import java.util.Set;
import shortlink.core.LinkService;
import shortlink.core.LinkService.Policy;

public record Config(
    String host,
    int port,
    String baseUrl,
    Path dataFile,
    Duration cleanupInterval,
    int codeBytes,
    Policy policy) {
  public static Config load(Path path) throws IOException {
    Properties p = new Properties();
    try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
      p.load(reader);
    }
    Set<String> keys =
        Set.of(
            "listen.host",
            "listen.port",
            "public.base.url",
            "data.file",
            "cleanup.interval",
            "ttl.default",
            "ttl.max",
            "limit.default",
            "limit.max",
            "code.bytes",
            "url.max.length",
            "notifications.max");
    if (!p.stringPropertyNames().equals(keys)) {
      throw invalid("Config must contain exactly these keys: " + keys);
    }
    try {
      String host = p.getProperty("listen.host").strip();
      int port = Integer.parseInt(p.getProperty("listen.port"));
      String base = p.getProperty("public.base.url").strip();
      LinkService.validateUrl(base, 4096);
      URI uri = URI.create(base);
      if ((!uri.getPath().isEmpty() && !uri.getPath().equals("/"))
          || uri.getQuery() != null
          || uri.getFragment() != null) {
        throw invalid("public.base.url must not contain a path, query or fragment");
      }
      Duration interval = Duration.parse(p.getProperty("cleanup.interval"));
      int bytes = Integer.parseInt(p.getProperty("code.bytes"));
      if (host.isEmpty()
          || port < 1
          || port > 65535
          || bytes < 6
          || bytes > 32
          || interval.compareTo(Duration.ofMillis(1)) < 0
          || interval.compareTo(Duration.ofHours(1)) > 0) {
        throw invalid("Invalid host/port, code.bytes (6..32) or cleanup.interval (1ms..1h)");
      }
      if (p.getProperty("data.file").isBlank()) {
        throw invalid("data.file is required");
      }
      Path file = path.toAbsolutePath().getParent().resolve(p.getProperty("data.file")).normalize();
      Policy policy =
          new Policy(
              Duration.parse(p.getProperty("ttl.default")),
              Duration.parse(p.getProperty("ttl.max")),
              Long.parseLong(p.getProperty("limit.default")),
              Long.parseLong(p.getProperty("limit.max")),
              Integer.parseInt(p.getProperty("url.max.length")),
              Integer.parseInt(p.getProperty("notifications.max")));
      return new Config(host, port, base.replaceAll("/$", ""), file, interval, bytes, policy);
    } catch (IllegalArgumentException | java.time.DateTimeException e) {
      throw invalid("Invalid configuration: " + e.getMessage());
    }
  }
}
