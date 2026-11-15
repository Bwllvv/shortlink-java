package shortlink.core;

import java.util.function.Function;
import shortlink.core.Model.State;

/** Transactions are serialized. Failed commits must not modify the previous state. */
public interface Repository {
  <T> T transact(Function<State, T> operation);
}
