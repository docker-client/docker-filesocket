package de.gesellix.docker.client.filesocket;

import java.io.IOException;

import org.jetbrains.annotations.NotNull;

import com.sun.jna.platform.win32.WinNT;

import okio.Buffer;
import okio.Sink;
import okio.Timeout;

public class NamedPipeSink implements Sink {

  private final WinNT.HANDLE handle;
  private final Timeout timeout;

  public NamedPipeSink(WinNT.HANDLE handle, Timeout timeout) {
    this.handle = handle;
    this.timeout = timeout;
  }

  @Override
  public void write(@NotNull Buffer source, long byteCount) throws IOException {
    if (byteCount < 0) {
      throw new IllegalArgumentException("Invalid buffer size: " + byteCount);
    }
    if (byteCount > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Can only write max " + Integer.MAX_VALUE + " bytes");
    }

    if (byteCount == 0) {
      return;
    }

    byte[] data = source.readByteArray(byteCount);
    int timeoutMillis = (int) (timeout.timeoutNanos() / 1_000_000);
    NamedPipeUtils.writeOverlapped(handle, data, data.length, timeoutMillis);
  }

  @Override
  public void flush() {
    // No-op for Named Pipes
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
