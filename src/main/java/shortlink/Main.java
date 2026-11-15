package shortlink;

import java.io.IOException;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import shortlink.core.LinkService;
import shortlink.infra.Config;
import shortlink.infra.ExpiryWorker;
import shortlink.infra.RandomCodes;
import shortlink.infra.StateStore;
import shortlink.ui.Browser;
import shortlink.ui.Cli;
import shortlink.ui.HttpApi;

public final class Main {
  private Main() {}

  public static void main(String[] args) {
    int status;
    try {
      var parsed = Cli.parse(args);
      if (parsed.words().equals(java.util.List.of("serve"))
          && !parsed.options().containsKey("help")) {
        if (!Set.of("config").containsAll(parsed.options().keySet())) {
          throw new IllegalArgumentException("serve accepts only --config");
        }
        serve(Config.load(Path.of(parsed.options().getOrDefault("config", "config.properties"))));
        return;
      }
      status =
          new Cli()
              .run(
                  args,
                  new PrintWriter(System.out, true),
                  new PrintWriter(System.err, true),
                  Browser.system());
    } catch (IOException | RuntimeException e) {
      System.err.println("Error: " + e.getMessage());
      status = 1;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      status = 1;
    }
    if (status != 0) {
      System.exit(status);
    }
  }

  private static void serve(Config config) throws IOException, InterruptedException {
    CountDownLatch stopped = new CountDownLatch(1);
    CountDownLatch terminated = new CountDownLatch(1);
    Thread hook =
        new Thread(
            () -> {
              stopped.countDown();
              try {
                terminated.await(15, java.util.concurrent.TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            },
            "shortlink-shutdown");
    Runtime.getRuntime().addShutdownHook(hook);
    try (StateStore store = StateStore.open(config.dataFile())) {
      var service =
          new LinkService(
              store,
              config.policy(),
              Clock.systemUTC(),
              UUID::randomUUID,
              new RandomCodes(config.codeBytes()));
      // Delete links that expired while the server was stopped before accepting requests.
      service.cleanup();
      try (var api =
          new HttpApi(
              service,
              new InetSocketAddress(config.host(), config.port()),
              config.baseUrl(),
              System.err::println)) {
        var worker = new ExpiryWorker(service, config.cleanupInterval(), System.err::println);
        System.out.println(
            "Shortlink listening on "
                + config.baseUrl()
                + " (port "
                + api.port()
                + "). Ctrl+C to stop.");
        try {
          stopped.await();
        } finally {
          worker.close();
        }
      }
    } finally {
      terminated.countDown();
      try {
        Runtime.getRuntime().removeShutdownHook(hook);
      } catch (IllegalStateException ignored) {
        /* JVM is already shutting down. */
      }
    }
  }
}
