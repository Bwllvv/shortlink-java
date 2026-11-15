package shortlink.infra;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import java.util.function.Function;
import shortlink.core.LinkService;
import shortlink.core.Model.Link;
import shortlink.core.Model.Notice;
import shortlink.core.Model.State;
import shortlink.core.Model.User;
import shortlink.core.Repository;

public final class StateStore implements Repository, AutoCloseable {
  private static final int MAGIC = 0x534c4b31;
  private State state = State.empty();
  private Path path;
  private FileChannel lockChannel;
  private FileLock lock;
  private boolean closed;

  public StateStore() {}

  public static StateStore open(Path file) throws IOException {
    StateStore store = new StateStore();
    store.path = file.toAbsolutePath();
    Files.createDirectories(store.path.getParent());
    store.lockChannel =
        FileChannel.open(
            Path.of(store.path + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    try {
      store.lock = store.lockChannel.tryLock();
      if (store.lock == null) {
        throw new IOException("Database is already in use by another server");
      }
      if (Files.exists(store.path)) {
        store.state = read(store.path);
      }
      return store;
    } catch (IOException | RuntimeException e) {
      store.close();
      if (e instanceof OverlappingFileLockException) {
        throw new IOException("Database is already in use", e);
      }
      throw e;
    }
  }

  @Override
  public synchronized <T> T transact(Function<State, T> operation) {
    if (closed) {
      throw new IllegalStateException("Database is closed");
    }
    State next = state.copy();
    T result = operation.apply(next);
    if (!next.equals(state)) {
      if (path != null) {
        try {
          save(path, next);
        } catch (IOException e) {
          throw new UncheckedIOException("Cannot commit database", e);
        }
      }
      state = next.copy();
    }
    return result;
  }

  private static State read(Path path) throws IOException {
    try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
      if (in.readInt() != MAGIC) {
        throw new IOException("Unknown or corrupt database format");
      }
      State state = State.empty();
      int userCount = count(in);
      for (int i = 0; i < userCount; i++) {
        UUID id = UUID.fromString(in.readUTF());
        if (id.version() != 4 || id.variant() != 2 || state.users().containsKey(id)) {
          throw new IOException("Invalid user UUID");
        }
        Instant created = Instant.parse(in.readUTF());
        int noticeCount = count(in);
        var notices = new ArrayList<Notice>();
        for (int j = 0; j < noticeCount; j++) {
          notices.add(
              new Notice(in.readUTF(), in.readUTF(), in.readUTF(), Instant.parse(in.readUTF())));
        }
        state.users().put(id, new User(created, notices));
      }
      int usedCount = count(in);
      for (int i = 0; i < usedCount; i++) {
        String code = in.readUTF();
        if (!code.matches("[A-Za-z0-9_-]{8,64}") || !state.usedCodes().add(code)) {
          throw new IOException("Invalid code history");
        }
      }
      int linkCount = count(in);
      for (int i = 0; i < linkCount; i++) {
        Link link =
            new Link(
                in.readUTF(),
                UUID.fromString(in.readUTF()),
                in.readUTF(),
                in.readLong(),
                in.readLong(),
                Instant.parse(in.readUTF()),
                Instant.parse(in.readUTF()));
        LinkService.validateUrl(link.url(), 65536);
        if (!state.users().containsKey(link.owner())
            || !state.usedCodes().contains(link.code())
            || state.links().containsKey(link.code())
            || link.limit() < 1
            || link.visits() < 0
            || link.visits() > link.limit()
            || !link.expiresAt().isAfter(link.createdAt())) {
          throw new IOException("Invalid link record");
        }
        state.links().put(link.code(), link);
      }
      if (in.read() != -1) {
        throw new IOException("Trailing data in database");
      }
      return state;
    } catch (RuntimeException e) {
      throw new IOException("Corrupt database", e);
    }
  }

  private static int count(DataInputStream in) throws IOException {
    int n = in.readInt();
    if (n < 0 || n > 1_000_000) {
      throw new IOException("Invalid database record count");
    }
    return n;
  }

  private static void save(Path path, State state) throws IOException {
    Path temp = Files.createTempFile(path.getParent(), ".shortlink-", ".tmp");
    try {
      try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE);
          var out =
              new DataOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel)))) {
        out.writeInt(MAGIC);
        out.writeInt(state.users().size());
        for (var entry : state.users().entrySet()) {
          out.writeUTF(entry.getKey().toString());
          out.writeUTF(entry.getValue().createdAt().toString());
          out.writeInt(entry.getValue().notices().size());
          for (Notice notice : entry.getValue().notices()) {
            out.writeUTF(notice.code());
            out.writeUTF(notice.kind());
            out.writeUTF(notice.message());
            out.writeUTF(notice.at().toString());
          }
        }
        out.writeInt(state.usedCodes().size());
        for (String code : state.usedCodes()) {
          out.writeUTF(code);
        }
        out.writeInt(state.links().size());
        for (Link link : state.links().values()) {
          out.writeUTF(link.code());
          out.writeUTF(link.owner().toString());
          out.writeUTF(link.url());
          out.writeLong(link.limit());
          out.writeLong(link.visits());
          out.writeUTF(link.createdAt().toString());
          out.writeUTF(link.expiresAt().toString());
        }
        out.flush();
        channel.force(true);
      }
      Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  @Override
  public synchronized void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    try {
      if (lock != null) {
        lock.release();
      }
    } finally {
      if (lockChannel != null) {
        lockChannel.close();
      }
    }
  }
}
