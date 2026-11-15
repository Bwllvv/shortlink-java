package shortlink;

import static org.junit.jupiter.api.Assertions.*;
import static shortlink.TestSupport.*;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import shortlink.core.LinkService;
import shortlink.core.Model.Kind;
import shortlink.core.Model.Problem;
import shortlink.infra.RandomCodes;
import shortlink.infra.StateStore;

class LinkServiceTest {
  private StateStore store;
  private MutableClock clock;
  private LinkService service;
  private UUID alice;
  private UUID bob;

  @BeforeEach
  void setup() {
    store = new StateStore();
    clock = new MutableClock();
    service = service(store, clock);
    alice = service.register();
    bob = service.register();
  }

  @Test
  void registersDistinctRfc4122Users() {
    assertNotEquals(alice, bob);
    assertEquals(4, alice.version());
    assertEquals(2, alice.variant());
  }

  @Test
  void appliesConfiguredDefaults() {
    var link = service.create(alice, URL, null, null);
    assertEquals(5, link.limit());
    assertEquals(clock.instant().plusSeconds(3600), link.expiresAt());
  }

  @Test
  void sameUrlHasDifferentCodesForDifferentUsers() {
    var a = service.create(alice, URL, null, null);
    var b = service.create(bob, URL, null, null);
    assertNotEquals(a.code(), b.code());
    assertNotEquals(a.owner(), b.owner());
  }

  @Test
  void oneUserCanHaveSeveralLinksIncludingSameOriginal() {
    service.create(alice, URL, null, null);
    service.create(alice, URL, null, null);
    assertEquals(2, service.list(alice).size());
    assertTrue(service.list(bob).isEmpty());
  }

  @Test
  void retriesCodeCollision() {
    var n = new AtomicInteger();
    var collisionService =
        new LinkService(
            store,
            POLICY,
            clock,
            UUID::randomUUID,
            () -> n.incrementAndGet() <= 2 ? "samecode" : "new_code");
    assertEquals("samecode", collisionService.create(alice, URL, null, null).code());
    assertEquals("new_code", collisionService.create(bob, URL, null, null).code());
  }

  @Test
  void neverReusesDeletedCode() {
    var n = new AtomicInteger();
    var s =
        new LinkService(
            store,
            POLICY,
            clock,
            UUID::randomUUID,
            () -> n.incrementAndGet() <= 2 ? "samecode" : "new_code");
    var link = s.create(alice, URL, null, null);
    s.delete(alice, link.code());
    assertEquals("new_code", s.create(bob, URL, null, null).code());
  }

  @Test
  void repeatedCollisionFailsWithoutOverwritingOriginal() {
    var s = new LinkService(store, POLICY, clock, UUID::randomUUID, () -> "samecode");
    s.create(alice, URL, null, null);
    assertThrows(IllegalStateException.class, () -> s.create(bob, URL, null, null));
    assertEquals(1, s.list(alice).size());
    assertTrue(s.list(bob).isEmpty());
  }

  @Test
  void lastAllowedVisitSucceedsThenBlocks() {
    var link = service.create(alice, URL, 1L, null);
    assertEquals(new LinkService.Visit(URL, 0), service.visit(link.code()));
    assertProblem(Kind.LIMIT, () -> service.visit(link.code()));
    assertEquals(1, service.list(alice).get(0).visits());
    assertEquals("LIMIT_REACHED", service.notifications(alice).get(0).kind());
    assertEquals(1, service.notifications(alice).size());
  }

  @Test
  void concurrentVisitorsCannotBypassLimit() throws Exception {
    var link = service.create(alice, URL, 10L, null);
    var executor = Executors.newFixedThreadPool(16);
    try {
      Callable<Boolean> visit =
          () -> {
            try {
              service.visit(link.code());
              return true;
            } catch (Problem p) {
              assertEquals(Kind.LIMIT, p.kind());
              return false;
            }
          };
      var futures = executor.invokeAll(java.util.Collections.nCopies(100, visit));
      int success = 0;
      for (var f : futures) {
        if (f.get()) {
          success++;
        }
      }
      assertEquals(10, success);
      assertEquals(10, service.list(alice).get(0).visits());
      assertEquals(1, service.notifications(alice).size());
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void expiresAtExactBoundaryAndDeletesImmediately() {
    var link = service.create(alice, URL, null, Duration.ofSeconds(1));
    clock.advance(Duration.ofSeconds(1));
    assertProblem(Kind.EXPIRED, () -> service.visit(link.code()));
    assertTrue(store.<Boolean>transact(s -> s.links().isEmpty()));
    assertEquals("TTL_EXPIRED", service.notifications(alice).get(0).kind());
  }

  @Test
  void worksBeforeExpirationBoundary() {
    var link = service.create(alice, URL, null, Duration.ofSeconds(1));
    clock.advance(Duration.ofMillis(999));
    assertEquals(URL, service.visit(link.code()).url());
  }

  @Test
  void cleanupDeletesWithoutAnyVisitAndDoesNotDuplicateNotices() {
    service.create(alice, URL, null, Duration.ofSeconds(1));
    clock.advance(Duration.ofSeconds(2));
    assertEquals(1, service.cleanup());
    assertEquals(0, service.cleanup());
    assertTrue(service.list(alice).isEmpty());
    assertEquals(1, service.notifications(alice).size());
  }

  @Test
  void ownerCanChangeUrlLimitAndTtl() {
    var link = service.create(alice, URL, 1L, null);
    service.visit(link.code());
    clock.advance(Duration.ofSeconds(10));
    var edited =
        service.edit(alice, link.code(), "https://example.org/new", 3L, Duration.ofHours(2));
    assertEquals(1, edited.visits());
    assertEquals(3, edited.limit());
    assertEquals(clock.instant().plusSeconds(7200), edited.expiresAt());
    assertEquals("https://example.org/new", service.visit(link.code()).url());
  }

  @Test
  void cannotLowerLimitBelowAlreadyCountedVisits() {
    var link = service.create(alice, URL, null, null);
    service.visit(link.code());
    service.visit(link.code());
    assertProblem(Kind.INVALID, () -> service.edit(alice, link.code(), null, 1L, null));
    assertEquals(5, service.list(alice).get(0).limit());
  }

  @Test
  void loweringLimitToCountBlocksAndNotifies() {
    var link = service.create(alice, URL, null, null);
    service.visit(link.code());
    service.edit(alice, link.code(), null, 1L, null);
    assertProblem(Kind.LIMIT, () -> service.visit(link.code()));
    assertEquals(1, service.notifications(alice).size());
  }

  @Test
  void cannotEditOrDeleteAnotherUsersLink() {
    var link = service.create(alice, URL, null, null);
    assertProblem(
        Kind.FORBIDDEN, () -> service.edit(bob, link.code(), "https://other.org", null, null));
    assertProblem(Kind.FORBIDDEN, () -> service.delete(bob, link.code()));
    assertEquals(URL, service.visit(link.code()).url());
  }

  @Test
  void unknownUserCannotUseOwnerOperations() {
    UUID unknown = UUID.randomUUID();
    assertProblem(Kind.UNAUTHORIZED, () -> service.list(unknown));
    assertProblem(Kind.UNAUTHORIZED, () -> service.create(unknown, URL, null, null));
    assertProblem(Kind.UNAUTHORIZED, () -> service.notifications(unknown));
  }

  @Test
  void ownerCanDeleteAndDeletedLinkCannotBeVisited() {
    var link = service.create(alice, URL, null, null);
    service.delete(alice, link.code());
    assertProblem(Kind.NOT_FOUND, () -> service.visit(link.code()));
  }

  @Test
  void cannotResurrectExpiredLinkByEditing() {
    var link = service.create(alice, URL, null, Duration.ofSeconds(1));
    clock.advance(Duration.ofSeconds(2));
    assertProblem(
        Kind.EXPIRED, () -> service.edit(alice, link.code(), null, null, Duration.ofDays(1)));
  }

  @Test
  void noticesAreOwnerOnlyAndBounded() {
    var small = new LinkService.Policy(Duration.ofHours(1), Duration.ofDays(1), 1, 10, 4096, 2);
    var s = new LinkService(store, small, clock, UUID::randomUUID, new RandomCodes(9));
    for (int i = 0; i < 3; i++) {
      s.visit(s.create(alice, URL, null, null).code());
    }
    assertEquals(2, s.notifications(alice).size());
    assertTrue(s.notifications(bob).isEmpty());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "example.com",
        "ftp://example.com",
        "javascript:alert(1)",
        "https://user:pass@example.com",
        "https://example.com/a b",
        "http://example.com:70000",
        "http://example.com:0",
        "https://",
        "https://example.com/\nfoo"
      })
  void invalidUrlsAreRejected(String url) {
    assertProblem(Kind.INVALID, () -> service.create(alice, url, null, null));
  }

  @Test
  void invalidLimitsTtlsAndEmptyEditAreRejected() {
    for (long limit : List.of(-1L, 0L, 1001L, Long.MAX_VALUE)) {
      assertProblem(Kind.INVALID, () -> service.create(alice, URL, limit, null));
    }
    for (Duration ttl : List.of(Duration.ZERO, Duration.ofMillis(999), Duration.ofDays(8))) {
      assertProblem(Kind.INVALID, () -> service.create(alice, URL, null, ttl));
    }
    var link = service.create(alice, URL, null, null);
    assertProblem(Kind.INVALID, () -> service.edit(alice, link.code(), null, null, null));
  }

  @Test
  void randomCodesAreUrlSafe() {
    var random = new RandomCodes(9);
    for (int i = 0; i < 100; i++) {
      assertTrue(random.get().matches("[A-Za-z0-9_-]{12}"));
    }
  }

  private static void assertProblem(Kind kind, org.junit.jupiter.api.function.Executable action) {
    assertEquals(kind, assertThrows(Problem.class, action).kind());
  }
}
