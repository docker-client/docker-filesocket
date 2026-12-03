package de.gesellix.docker.client.filesocket;

import java.io.IOException;

import org.jetbrains.annotations.NotNull;

import com.sun.jna.platform.win32.WinNT;

import okio.Buffer;
import okio.Source;
import okio.Timeout;

public class NamedPipeSource implements Source {

  private final WinNT.HANDLE handle;
  private final Timeout timeout;

  public NamedPipeSource(WinNT.HANDLE handle, Timeout timeout) {
    this.handle = handle;
    this.timeout = timeout;
  }

  @Override
  public long read(@NotNull Buffer sink, long byteCount) throws IOException {
    if (byteCount < 0) {
      throw new IllegalArgumentException("Invalid buffer size: " + byteCount);
    }
    if (byteCount > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Can only read max " + Integer.MAX_VALUE + " bytes");
    }

    if (byteCount == 0) {
      return 0;
    }

    byte[] data = new byte[(int) byteCount];
    int timeoutMillis = (int) (timeout.timeoutNanos() / 1_000_000);
    int bytesRead = NamedPipeUtils.readOverlapped(handle, data, timeoutMillis);
    if (bytesRead < 0) {
      return -1; // EOF
    }

    sink.write(data, 0, bytesRead);
    sink.flush();
    return bytesRead;
  }

  @NotNull
  @Override
  public Timeout timeout() {
    return Timeout.NONE;
  }

  @Override
  public void close() {
    // No-op, handle closed by NamedPipeSocket
  }
}
