package shortlink.core;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public final class Model {
  private Model() {}

  public record Link(
      String code,
      UUID owner,
      String url,
      long limit,
      long visits,
      Instant createdAt,
      Instant expiresAt) {}

  public record Notice(String code, String kind, String message, Instant at) {}

  public record User(Instant createdAt, List<Notice> notices) {
    public User {
      notices = List.copyOf(notices);
    }
  }

  public record State(Map<UUID, User> users, Map<String, Link> links, Set<String> usedCodes) {
    public static State empty() {
      return new State(new HashMap<>(), new HashMap<>(), new HashSet<>());
    }

    public State copy() {
      return new State(new HashMap<>(users), new HashMap<>(links), new HashSet<>(usedCodes));
    }
  }

  public enum Kind {
    INVALID,
    UNAUTHORIZED,
    FORBIDDEN,
    NOT_FOUND,
    EXPIRED,
    LIMIT
  }

  public static final class Problem extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final Kind kind;

    public Problem(Kind kind, String message) {
      super(message);
      this.kind = kind;
    }

    public Kind kind() {
      return kind;
    }
  }

  public static Problem invalid(String message) {
    return new Problem(Kind.INVALID, message);
  }

  public static List<Notice> append(List<Notice> old, Notice notice, int maximum) {
    var result = new ArrayList<>(old);
    result.add(notice);
    return List.copyOf(result.subList(Math.max(0, result.size() - maximum), result.size()));
  }
}
