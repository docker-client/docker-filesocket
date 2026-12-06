package de.gesellix.docker.client.filesocket;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

public class NamedPipeSocket extends FileSocket {

  private static final Logger log = LoggerFactory.getLogger(NamedPipeSocket.class);

  private AsynchronousFileByteChannel channel;
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final AtomicBoolean connected = new AtomicBoolean(false);
  private InputStream inputStream;
  private OutputStream outputStream;
  private volatile int soTimeout = 0;

  @Override
  public void connect(SocketAddress endpoint, int timeout) throws IOException {
    if (!(endpoint instanceof InetSocketAddress)) {
      throw new IllegalArgumentException("Expected endpoint to be a InetSocketAddress");
    }
    if (timeout < 0) {
      throw new IllegalArgumentException("timeout can't be negative");
    }

    InetSocketAddress inetSocketAddress = (InetSocketAddress) endpoint;
    InetAddress address = inetSocketAddress.getAddress();
    String socketPath = decodeHostname(address);
    log.debug("connect via '{}'...", socketPath);

    socketPath = socketPath.replace("/", "\\\\");

    // timeout == 0 means "wait indefinitely", matching java.net.Socket#connect,
    // but a pipe that doesn't exist (e.g. the server isn't running) fails after a default timeout
    long deadline = timeout == 0 ? Long.MAX_VALUE : System.currentTimeMillis() + timeout;
    long notFoundDeadline = timeout == 0 ? System.currentTimeMillis() + NamedPipeUtils.DEFAULT_NOT_FOUND_TIMEOUT_MS : deadline;
    while (true) {
      try {
        channel = new AsynchronousFileByteChannel(
            AsynchronousFileChannel.open(
                Paths.get(socketPath),
                StandardOpenOption.READ,
                StandardOpenOption.WRITE
            )
        );
        connected.set(true);
        break;
      }
      catch (NoSuchFileException e) {
        if (System.currentTimeMillis() >= notFoundDeadline) {
          throw new SocketTimeoutException("Named pipe " + socketPath + " not found within "
              + (timeout == 0 ? NamedPipeUtils.DEFAULT_NOT_FOUND_TIMEOUT_MS : timeout) + "ms");
        }
        sleepBeforeRetry();
      }
      catch (FileSystemException e) {
        if (System.currentTimeMillis() >= deadline) {
          throw new SocketTimeoutException("Connect timed out after " + timeout + "ms: " + e.getMessage());
        }
        // requires a bit more code and the net.java.dev.jna:jna dependency
//        Kernel32.INSTANCE.WaitNamedPipe(socketFileName, 100);
        sleepBeforeRetry();
      }
    }
  }

  private static void sleepBeforeRetry() throws InterruptedIOException {
    try {
      Thread.sleep(100);
    }
    catch (InterruptedException ignored) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Connect interrupted");
    }
  }

  @Override
  public synchronized void setSoTimeout(int timeout) throws SocketException {
    if (timeout < 0) {
      throw new IllegalArgumentException("timeout can't be negative");
    }
    this.soTimeout = timeout;
  }

  @Override
  public synchronized int getSoTimeout() throws SocketException {
    return soTimeout;
  }

  @Override
  public boolean isConnected() {
    // The base Socket implementation tracks this via its own SocketImpl, which our connect() override
    // never touches -- so the inherited isConnected() would always report false. That in turn breaks
    // shutdownOutput()/shutdownInput() (their default Socket implementation requires isConnected()),
    // which e.g. OkHttp calls when finishing writing to a hijacked attach/exec stream.
    return connected.get();
  }

  @Override
  public boolean isBound() {
    return connected.get();
  }

  @Override
  public void shutdownOutput() throws SocketException {
    // Named pipes have no OS-level half-close (unlike a TCP socket's SO_SHUTDOWN_WR), so there's nothing
    // to actually shut down here; treat it as a no-op rather than delegating to the (nonexistent) SocketImpl.
    // The read side stays open, matching the intent of a half-close.
    if (!connected.get()) {
      throw new SocketException("Socket is not connected");
    }
  }

  @Override
  public void shutdownInput() throws SocketException {
    if (!connected.get()) {
      throw new SocketException("Socket is not connected");
    }
  }

  @Override
  public synchronized InputStream getInputStream() {
    if (inputStream == null) {
      this.inputStream = new TimeoutAwareInputStream();
    }
    return inputStream;
  }

  @Override
  public synchronized OutputStream getOutputStream() {
    if (outputStream == null) {
      this.outputStream = new TimeoutAwareOutputStream();
    }
    return outputStream;
  }

  @Override
  public boolean isClosed() {
    return closed.get();
  }

  @Override
  public void close() throws IOException {
    if (!closed.compareAndSet(false, true)) {
      // if compareAndSet() returns false closed was already true
      return;
    }
    if (channel != null) {
      channel.close();
    }
  }

  private void ensureOpen() throws SocketException {
    if (closed.get()) {
      throw new SocketException("Socket is closed");
    }
    if (!connected.get()) {
      throw new SocketException("Socket is not connected");
    }
  }

  /**
   * {@link java.nio.channels.Channels#newInputStream(java.nio.channels.AsynchronousByteChannel)} blocks on
   * {@link Future#get()} with no timeout at all, so {@link #setSoTimeout(int)} (and e.g. OkHttp's readTimeout,
   * which relies on it) would silently have no effect and a stalled/idle hijacked stream would block forever.
   * This reimplements the stream on top of {@link Future#get(long, TimeUnit)} instead, honoring soTimeout.
   * <p>
   * Reads go into an internal buffer owned by this stream. When a read times out, the underlying channel read
   * can't be cancelled and stays pending; it's kept and awaited again by the next {@link #read(byte[], int, int)}.
   * That way no bytes get lost, the caller's array is never written to after read() has returned, and there is
   * never more than one outstanding read on the pipe.
   */
  private class TimeoutAwareInputStream extends InputStream {

    private final ByteBuffer readBuffer = (ByteBuffer) ByteBuffer.allocate(8192).limit(0);
    private Future<Integer> pendingRead;

    @Override
    public int read() throws IOException {
      byte[] b = new byte[1];
      int n = read(b, 0, 1);
      return n == -1 ? -1 : (b[0] & 0xff);
    }

    @Override
    public synchronized int read(byte[] b, int off, int len) throws IOException {
      if (off < 0 || len < 0 || len > b.length - off) {
        throw new IndexOutOfBoundsException();
      }
      if (len == 0) {
        return 0;
      }
      if (pendingRead == null && readBuffer.hasRemaining()) {
        return drainTo(b, off, len);
      }

      if (pendingRead == null) {
        ensureOpen();
        readBuffer.clear();
        pendingRead = channel.read(readBuffer);
      }
      int timeout = soTimeout;
      int n;
      try {
        n = timeout > 0
            ? pendingRead.get(timeout, TimeUnit.MILLISECONDS)
            : pendingRead.get();
      }
      catch (TimeoutException e) {
        // keep pendingRead, the next read() continues waiting for it
        throw new SocketTimeoutException("Read timed out after " + timeout + "ms");
      }
      catch (ExecutionException e) {
        pendingRead = null;
        readBuffer.limit(0);
        Throwable cause = e.getCause();
        if (cause instanceof IOException) {
          throw (IOException) cause;
        }
        throw new IOException(cause);
      }
      catch (InterruptedException e) {
        // keep pendingRead, it's still owned by the channel
        Thread.currentThread().interrupt();
        throw new InterruptedIOException("Read interrupted");
      }

      pendingRead = null;
      if (n < 0) {
        readBuffer.limit(0);
        return -1;
      }
      readBuffer.flip();
      return drainTo(b, off, len);
    }

    private int drainTo(byte[] b, int off, int len) {
      int count = Math.min(len, readBuffer.remaining());
      readBuffer.get(b, off, count);
      return count;
    }

    @Override
    public synchronized int available() {
      return pendingRead == null ? readBuffer.remaining() : 0;
    }

    @Override
    public void close() throws IOException {
      NamedPipeSocket.this.close();
    }
  }

  private class TimeoutAwareOutputStream extends OutputStream {

    @Override
    public void write(int b) throws IOException {
      write(new byte[]{(byte) b}, 0, 1);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      if (len == 0) {
        return;
      }
      ensureOpen();
      ByteBuffer buffer = ByteBuffer.wrap(b, off, len);
      while (buffer.hasRemaining()) {
        Future<Integer> future = channel.write(buffer);
        try {
          int written = future.get();
          if (written <= 0) {
            throw new IOException("No bytes written to Named Pipe");
          }
        }
        catch (ExecutionException e) {
          Throwable cause = e.getCause();
          if (cause instanceof IOException) {
            throw (IOException) cause;
          }
          throw new IOException(cause);
        }
        catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new InterruptedIOException("Write interrupted");
        }
      }
    }

    @Override
    public void close() throws IOException {
      NamedPipeSocket.this.close();
    }
  }
}
