package shortlink;

import static org.junit.jupiter.api.Assertions.*;
import static shortlink.TestSupport.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import shortlink.infra.Config;
import shortlink.infra.ExpiryWorker;
import shortlink.infra.StateStore;

class InfrastructureTest {
  @TempDir Path dir;

  @Test
  void persistsUsersLinksCountersNoticesAndCodeHistoryAcrossRestart() throws Exception {
    Path file = dir.resolve("state.db");
    var clock = new MutableClock();
    java.util.UUID user;
    String code;
    try (var store = StateStore.open(file)) {
      var s = service(store, clock);
      user = s.register();
      code = s.create(user, URL, 1L, null).code();
      s.visit(code);
    }
    try (var store = StateStore.open(file)) {
      var s = service(store, clock);
      assertEquals(1, s.list(user).get(0).visits());
      assertEquals(1, s.notifications(user).size());
      s.delete(user, code);
    }
    try (var store = StateStore.open(file)) {
      assertTrue(store.<Boolean>transact(s -> s.usedCodes().contains(code)));
      assertTrue(service(store, clock).list(user).isEmpty());
    }
  }

  @Test
  void expiredOfflineLinksAreRemovedOnStartupCleanup() throws Exception {
    Path file = dir.resolve("state.db");
    var clock = new MutableClock();
    java.util.UUID user;
    try (var store = StateStore.open(file)) {
      var s = service(store, clock);
      user = s.register();
      s.create(user, URL, null, Duration.ofSeconds(1));
    }
    clock.advance(Duration.ofDays(1));
    try (var store = StateStore.open(file)) {
      var s = service(store, clock);
      assertEquals(1, s.cleanup());
      assertEquals("TTL_EXPIRED", s.notifications(user).get(0).kind());
    }
  }

  @Test
  void secondProcessOrInstanceCannotOpenSameDatabase() throws Exception {
    Path file = dir.resolve("state.db");
    try (var first = StateStore.open(file)) {
      assertNotNull(first);
      assertThrows(IOException.class, () -> StateStore.open(file));
    }
    try (var second = StateStore.open(file)) {
      assertNotNull(second);
    }
  }

  @Test
  void corruptDatabaseFailsWithoutOverwritingIt() throws Exception {
    Path file = dir.resolve("state.db");
    Files.writeString(file, "not a database");
    assertThrows(IOException.class, () -> StateStore.open(file));
    assertEquals("not a database", Files.readString(file));
  }

  @Test
  void failedTransactionRollsBackInMemoryState() {
    var store = new StateStore();
    var user = java.util.UUID.randomUUID();
    assertThrows(
        IllegalStateException.class,
        () ->
            store.transact(
                s -> {
                  s.users()
                      .put(
                          user,
                          new shortlink.core.Model.User(
                              java.time.Instant.EPOCH, java.util.List.of()));
                  throw new IllegalStateException("abort");
                }));
    assertTrue(store.<Boolean>transact(s -> s.users().isEmpty()));
  }

  @Test
  void failedDiskCommitDoesNotPublishNewUser() throws Exception {
    Path file = dir.resolve("state.db");
    try (var store = StateStore.open(file)) {
      Files.createDirectory(file);
      var s = service(store, new MutableClock());
      assertThrows(UncheckedIOException.class, s::register);
      assertTrue(store.<Boolean>transact(state -> state.users().isEmpty()));
    }
  }

  @Test
  void backgroundWorkerDeletesWithoutRequests() throws Exception {
    var store = new StateStore();
    var clock = new MutableClock();
    var s = service(store, clock);
    var user = s.register();
    s.create(user, URL, null, Duration.ofSeconds(1));
    clock.advance(Duration.ofSeconds(2));
    var deleted = new CountDownLatch(1);
    var worker = new ExpiryWorker(s, Duration.ofMillis(10), message -> deleted.countDown());
    try {
      assertTrue(deleted.await(2, TimeUnit.SECONDS));
      assertTrue(store.<Boolean>transact(state -> state.links().isEmpty()));
    } finally {
      worker.close();
    }
  }

  @Test
  void loadsAllConfigAndResolvesStorageRelativeToConfigFile() throws Exception {
    Path file = dir.resolve("config.properties");
    Files.copy(Path.of("config.properties"), file);
    var c = Config.load(file);
    assertEquals(8080, c.port());
    assertEquals(9, c.codeBytes());
    assertEquals(dir.resolve("data/links.db"), c.dataFile());
    assertEquals(5, c.policy().defaultLimit());
  }

  @Test
  void rejectsUnknownConfigKeyInvalidDurationAndInvalidBounds() throws Exception {
    String source = Files.readString(Path.of("config.properties"));
    for (String text :
        java.util.List.of(
            source + "\nunknown=yes\n",
            source.replace("PT24H", "oops"),
            source.replace("limit.default=5", "limit.default=0"),
            source.replace("code.bytes=9", "code.bytes=1"))) {
      Path file = dir.resolve("config.properties");
      Files.writeString(file, text);
      assertThrows(RuntimeException.class, () -> Config.load(file));
    }
  }
}
