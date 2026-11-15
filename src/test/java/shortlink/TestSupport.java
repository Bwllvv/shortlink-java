package shortlink;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import shortlink.core.LinkService;
import shortlink.infra.StateStore;

final class TestSupport {
  static final String URL = "https://example.com/path?q=hello&lang=ru#part";
  static final LinkService.Policy POLICY =
      new LinkService.Policy(Duration.ofHours(1), Duration.ofDays(7), 5, 1000, 4096, 100);

  static final class MutableClock extends Clock {
    private volatile Instant now = Instant.parse("2026-11-15T12:00:00Z");

    void advance(Duration duration) {
      now = now.plus(duration);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      if (!zone.equals(getZone())) {
        throw new IllegalArgumentException();
      }
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  static LinkService service(StateStore store, Clock clock) {
    var n = new AtomicInteger();
    return new LinkService(
        store,
        POLICY,
        clock,
        UUID::randomUUID,
        () -> String.format("code%08d", n.incrementAndGet()));
  }
}
