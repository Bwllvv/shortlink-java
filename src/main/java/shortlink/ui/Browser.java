package shortlink.ui;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

@FunctionalInterface
public interface Browser {
  void open(String url) throws IOException, InterruptedException;

  static Browser system() {
    return url -> {
      String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
      ProcessBuilder builder;
      if (os.contains("mac")) {
        builder = new ProcessBuilder("open", url);
      } else if (os.contains("win")) {
        builder = new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url);
      } else {
        builder = new ProcessBuilder("xdg-open", url);
      }
      Process process =
          builder
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .redirectError(ProcessBuilder.Redirect.DISCARD)
              .start();
      if (!process.waitFor(10, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        throw new IOException("Browser launcher timed out");
      }
      if (process.exitValue() != 0) {
        throw new IOException("Browser launcher exited with " + process.exitValue());
      }
    };
  }
}
