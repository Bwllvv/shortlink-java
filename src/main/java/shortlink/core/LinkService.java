package shortlink.core;

import static shortlink.core.Model.*;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

public final class LinkService {
  public record Policy(
      Duration defaultTtl,
      Duration maxTtl,
      long defaultLimit,
      long maxLimit,
      int maxUrlLength,
      int maxNotices) {
    public Policy {
      if (defaultTtl == null
          || maxTtl == null
          || defaultTtl.compareTo(Duration.ofSeconds(1)) < 0
          || maxTtl.compareTo(defaultTtl) < 0
          || maxTtl.compareTo(Duration.ofDays(3650)) > 0
          || defaultLimit < 1
          || maxLimit < defaultLimit
          || maxUrlLength < 64
          || maxUrlLength > 65536
          || maxNotices < 1
          || maxNotices > 10000) {
        throw invalid(
            "Invalid policy: TTL 1s..3650d, positive limits, URL length 64..65536, notices"
                + " 1..10000");
      }
    }
  }

  public record Visit(String url, long remaining) {}

  private record Outcome<T>(T value, Problem problem) {}

  @FunctionalInterface
  private interface Operation<T> {
    T apply(State state, Instant now, Set<String> expired);
  }

  private final Repository repository;
  private final Policy policy;
  private final Clock clock;
  private final Supplier<UUID> users;
  private final Supplier<String> codes;

  public LinkService(
      Repository repository,
      Policy policy,
      Clock clock,
      Supplier<UUID> users,
      Supplier<String> codes) {
    this.repository = repository;
    this.policy = policy;
    this.clock = clock;
    this.users = users;
    this.codes = codes;
  }

  private <T> T transaction(Operation<T> op) {
    Outcome<T> result =
        repository.transact(
            state -> {
              Instant now = clock.instant();
              Set<String> expired = purge(state, now);
              try {
                return new Outcome<>(op.apply(state, now, expired), null);
              } catch (Problem problem) {
                return new Outcome<>(null, problem);
              }
            });
    if (result.problem() != null) {
      throw result.problem();
    }
    return result.value();
  }

  public UUID register() {
    return transaction(
        (state, now, expired) -> {
          for (int i = 0; i < 32; i++) {
            UUID id = users.get();
            if (id == null || id.version() != 4 || id.variant() != 2) {
              throw new IllegalStateException("UUID generator must return RFC 4122 UUID v4");
            }
            if (!state.users().containsKey(id)) {
              state.users().put(id, new User(now, List.of()));
              return id;
            }
          }
          throw new IllegalStateException("Cannot allocate a unique user UUID");
        });
  }

  public Link create(UUID owner, String url, Long requestedLimit, Duration requestedTtl) {
    validateUrl(url, policy.maxUrlLength());
    long limit = checkedLimit(requestedLimit == null ? policy.defaultLimit() : requestedLimit);
    Duration ttl = checkedTtl(requestedTtl == null ? policy.defaultTtl() : requestedTtl);
    return transaction(
        (state, now, expired) -> {
          requireUser(state, owner);
          for (int i = 0; i < 32; i++) {
            String code = codes.get();
            if (code == null || !code.matches("[A-Za-z0-9_-]{8,64}")) {
              throw new IllegalStateException("Invalid generated short code");
            }
            if (state.usedCodes().add(code)) {
              Link link = new Link(code, owner, url, limit, 0, now, now.plus(ttl));
              state.links().put(code, link);
              return link;
            }
          }
          throw new IllegalStateException("Cannot allocate a unique short code");
        });
  }

  public List<Link> list(UUID owner) {
    return transaction(
        (state, now, expired) -> {
          requireUser(state, owner);
          return state.links().values().stream()
              .filter(link -> link.owner().equals(owner))
              .sorted(Comparator.comparing(Link::createdAt).thenComparing(Link::code))
              .toList();
        });
  }

  public Visit visit(String code) {
    return transaction(
        (state, now, expired) -> {
          Link link = requireLink(state, code, expired);
          if (link.visits() >= link.limit()) {
            throw new Problem(Kind.LIMIT, "Visit limit reached. Ask the owner to increase it.");
          }
          long visits = link.visits() + 1;
          state
              .links()
              .put(
                  code,
                  new Link(
                      code,
                      link.owner(),
                      link.url(),
                      link.limit(),
                      visits,
                      link.createdAt(),
                      link.expiresAt()));
          if (visits == link.limit()) {
            limitNotice(state, link, now);
          }
          return new Visit(link.url(), link.limit() - visits);
        });
  }

  public Link edit(UUID owner, String code, String url, Long limit, Duration ttl) {
    if (url == null && limit == null && ttl == null) {
      throw invalid("Specify --url, --limit or --ttl");
    }
    if (url != null) {
      validateUrl(url, policy.maxUrlLength());
    }
    if (limit != null) {
      checkedLimit(limit);
    }
    if (ttl != null) {
      checkedTtl(ttl);
    }
    return transaction(
        (state, now, expired) -> {
          requireUser(state, owner);
          Link old = requireLink(state, code, expired);
          requireOwner(old, owner);
          long nextLimit = limit == null ? old.limit() : limit;
          if (nextLimit < old.visits()) {
            throw invalid("Limit cannot be lower than the visits already counted");
          }
          Link updated =
              new Link(
                  code,
                  owner,
                  url == null ? old.url() : url,
                  nextLimit,
                  old.visits(),
                  old.createdAt(),
                  ttl == null ? old.expiresAt() : now.plus(ttl));
          state.links().put(code, updated);
          if (old.visits() < old.limit() && updated.visits() == updated.limit()) {
            limitNotice(state, updated, now);
          }
          return updated;
        });
  }

  public void delete(UUID owner, String code) {
    transaction(
        (state, now, expired) -> {
          requireUser(state, owner);
          Link link = requireLink(state, code, expired);
          requireOwner(link, owner);
          state.links().remove(code);
          return null;
        });
  }

  public List<Notice> notifications(UUID owner) {
    return transaction((state, now, expired) -> requireUser(state, owner).notices());
  }

  public int cleanup() {
    return transaction((state, now, expired) -> expired.size());
  }

  private Set<String> purge(State state, Instant now) {
    Set<String> expired = new HashSet<>();
    var iterator = state.links().values().iterator();
    while (iterator.hasNext()) {
      Link link = iterator.next();
      if (!now.isBefore(link.expiresAt())) {
        notice(state, link, "TTL_EXPIRED", "TTL expired; link was automatically deleted", now);
        expired.add(link.code());
        iterator.remove();
      }
    }
    return expired;
  }

  private void limitNotice(State state, Link link, Instant now) {
    notice(
        state,
        link,
        "LIMIT_REACHED",
        "Visit limit reached; link is blocked until the limit is increased",
        now);
  }

  private void notice(State state, Link link, String kind, String message, Instant now) {
    User user = state.users().get(link.owner());
    state
        .users()
        .put(
            link.owner(),
            new User(
                user.createdAt(),
                Model.append(
                    user.notices(),
                    new Notice(link.code(), kind, message, now),
                    policy.maxNotices())));
  }

  private static User requireUser(State state, UUID id) {
    User user = id == null ? null : state.users().get(id);
    if (user == null) {
      throw new Problem(Kind.UNAUTHORIZED, "Unknown or missing user UUID. Run: user create");
    }
    return user;
  }

  private static void requireOwner(Link link, UUID owner) {
    if (!link.owner().equals(owner)) {
      throw new Problem(Kind.FORBIDDEN, "Only the owner can edit or delete this link");
    }
  }

  private static Link requireLink(State state, String code, Set<String> expired) {
    if (expired.contains(code)) {
      throw new Problem(Kind.EXPIRED, "TTL expired; link was automatically deleted");
    }
    Link link = state.links().get(code);
    if (link == null) {
      throw new Problem(
          Kind.NOT_FOUND,
          "Link not found; it may have expired and been deleted. Owner: check notifications");
    }
    return link;
  }

  private long checkedLimit(long limit) {
    if (limit < 1 || limit > policy.maxLimit()) {
      throw invalid("Limit must be in 1.." + policy.maxLimit());
    }
    return limit;
  }

  private Duration checkedTtl(Duration ttl) {
    if (ttl.compareTo(Duration.ofSeconds(1)) < 0 || ttl.compareTo(policy.maxTtl()) > 0) {
      throw invalid("TTL must be between PT1S and " + policy.maxTtl());
    }
    return ttl;
  }

  public static void validateUrl(String raw, int maximum) {
    if (raw == null
        || raw.isEmpty()
        || raw.length() > maximum
        || raw.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 60000
        || raw.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
      throw invalid("URL is empty, too long or contains whitespace");
    }
    try {
      URI uri = URI.create(raw);
      String scheme = uri.getScheme();
      if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
          || uri.getHost() == null
          || uri.getUserInfo() != null
          || uri.getPort() == 0
          || uri.getPort() > 65535) {
        throw invalid(
            "Use an absolute http(s) URL without embedded credentials and with a valid host/port");
      }
    } catch (IllegalArgumentException e) {
      throw invalid("Invalid URL: " + e.getMessage());
    }
  }
}
