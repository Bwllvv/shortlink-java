package shortlink.infra;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import shortlink.core.LinkService;

public final class ExpiryWorker implements AutoCloseable {
  private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();

  public ExpiryWorker(LinkService service, Duration interval, Consumer<String> log) {
    executor.scheduleWithFixedDelay(
        () -> {
          try {
            int removed = service.cleanup();
            if (removed > 0) {
              log.accept(
                  "TTL cleanup: deleted "
                      + removed
                      + " expired link(s). Owners: check notifications.");
            }
          } catch (RuntimeException e) {
            log.accept("TTL cleanup failed: " + e.getMessage());
          }
        },
        0,
        interval.toMillis(),
        TimeUnit.MILLISECONDS);
  }

  @Override
  public void close() {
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
