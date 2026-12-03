package de.gesellix.docker.client.filesocket;

import static com.sun.jna.platform.win32.WinBase.INVALID_HANDLE_VALUE;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.sun.jna.platform.win32.WinNT;

import okio.BufferedSink;
import okio.BufferedSource;
import okio.Okio;
import okio.Timeout;

public class NamedPipeJniSocket extends FileSocket {

  private static final Logger log = LoggerFactory.getLogger(NamedPipeJniSocket.class);

  private WinNT.HANDLE handle;
  private volatile boolean connected = false;
  private volatile boolean closed = false;

  private BufferedSource source;
  private BufferedSink sink;

  // shared and mutable: setSoTimeout() updates this instance, which NamedPipeSource/NamedPipeSink
  // read from on every call, so a timeout change takes effect immediately without recreating the streams.
  // 0 means no timeout (blocks indefinitely), matching java.net.Socket's default SO_TIMEOUT.
  private final Timeout ioTimeout = new Timeout();

  @Override
  public void connect(SocketAddress endpoint, int timeout) throws IOException {
    if (!(endpoint instanceof InetSocketAddress)) {
      throw new IllegalArgumentException("Expected endpoint to be a InetSocketAddress");
    }

    InetSocketAddress inetSocketAddress = (InetSocketAddress) endpoint;
    InetAddress address = inetSocketAddress.getAddress();
    String socketPath = decodeHostname(address);
    connect(socketPath, timeout);
  }

  void connect(String socketPath) throws IOException {
    connect(socketPath, 10_000);
  }

  void connect(String socketPath, int timeoutMs) throws IOException {
    socketPath = socketPath.replace("/", "\\");
    log.debug("connect via '{}'...", socketPath);

    handle = NamedPipeUtils.connect(socketPath, timeoutMs, 500, 50);

    connected = true;
    source = Okio.buffer(new NamedPipeSource(handle, ioTimeout));
    sink = Okio.buffer(new NamedPipeSink(handle, ioTimeout));
  }

  @Override
  public void setSoTimeout(int timeout) throws SocketException {
    if (timeout < 0) {
      throw new IllegalArgumentException("timeout can't be negative");
    }
    if (timeout == 0) {
      ioTimeout.clearTimeout();
    }
    else {
      ioTimeout.timeout(timeout, TimeUnit.MILLISECONDS);
    }
  }

  @Override
  public int getSoTimeout() throws SocketException {
    return (int) (ioTimeout.timeoutNanos() / 1_000_000);
  }

  @Override
  public InputStream getInputStream() throws IOException {
    ensureOpen();
    return source.inputStream();
  }

  @Override
  public OutputStream getOutputStream() throws IOException {
    ensureOpen();
    return sink.outputStream();
  }

  @Override
  public synchronized void close() throws IOException {
    if (closed) {
      return;
    }
    log.debug("closing handle {}...", handle);
    try {
      if (handle != null && !INVALID_HANDLE_VALUE.equals(handle)) {
        // Cancel any pending read/write before closing to avoid CloseHandle() hang
        ExtendedKernel32.INSTANCE.CancelIoEx(handle, null);
      }

      if (source != null) {
        log.debug("closing source {}...", source);
        source.close();
      }
      if (sink != null) {
        log.debug("closing sink {}...", sink);
        sink.close();
      }
    } finally {
      if (handle != null) {
        NamedPipeUtils.closeHandle(handle);
      }
      closed = true;
      connected = false;
    }
  }

  @Override
  public boolean isConnected() {
    return connected;
  }

  @Override
  public boolean isClosed() {
    return closed;
  }

  @Override
  public boolean isBound() {
    return connected;
  }

  @Override
  public void shutdownOutput() throws SocketException {
    // Named pipes have no half-close, see NamedPipeSocket#shutdownOutput(). Without this override, the
    // inherited implementation would fail, because it relies on a SocketImpl that is never connected.
    if (!connected) {
      throw new SocketException("Socket is not connected");
    }
  }

  @Override
  public void shutdownInput() throws SocketException {
    if (!connected) {
      throw new SocketException("Socket is not connected");
    }
  }

  private void ensureOpen() throws IOException {
    if (closed) {
      throw new IOException("NamedPipeSocket is closed");
    }
    if (!connected) {
      throw new IOException("NamedPipeSocket is not connected");
    }
  }
}
