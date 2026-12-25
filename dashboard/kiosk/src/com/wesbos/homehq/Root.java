package com.wesbos.homehq;

import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Runs shell commands as root on frames whose firmware ships su. Call it off the UI thread. */
final class Root {
  /** The two su dialects: "su -c CMD" (most), and "su 0 sh -c CMD" (Android's own, which rejects -c). */
  private static final String[][] DIALECTS = {{"su", "-c"}, {"su", "0", "sh", "-c"}};
  private static String[] dialect;

  private Root() {}

  /** The command's output, or null if it failed or there's no root. */
  static synchronized String run(String command) {
    if (dialect == null) {
      for (String[] form : DIALECTS) {
        String id = exec(form, "id");
        if (id != null && id.contains("uid=0")) {
          dialect = form;
          break;
        }
      }
    }
    return dialect == null ? null : exec(dialect, command);
  }

  private static String exec(String[] form, String command) {
    String[] args = java.util.Arrays.copyOf(form, form.length + 1);
    args[form.length] = command;
    try {
      Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
      process.getOutputStream().close();
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      try (InputStream in = process.getInputStream()) {
        byte[] buffer = new byte[4096];
        for (int n; (n = in.read(buffer)) > 0;) out.write(buffer, 0, n);
      }
      int code = process.waitFor();
      if (code == 0) return out.toString();
      Log.w(MainActivity.TAG, "su command exited " + code);
    } catch (IOException e) {
      Log.w(MainActivity.TAG, "su is not available");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return null;
  }
}
