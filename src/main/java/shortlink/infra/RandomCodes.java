package shortlink.infra;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.function.Supplier;

public final class RandomCodes implements Supplier<String> {
  private final SecureRandom random = new SecureRandom();
  private final int bytes;

  public RandomCodes(int bytes) {
    if (bytes < 6 || bytes > 32) {
      throw new IllegalArgumentException("Code bytes must be 6..32");
    }
    this.bytes = bytes;
  }

  @Override
  public String get() {
    byte[] data = new byte[bytes];
    random.nextBytes(data);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
  }
}
