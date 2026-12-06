package de.gesellix.docker.client.filesocket;

import static com.sun.jna.platform.win32.WinBase.INVALID_HANDLE_VALUE;
import static com.sun.jna.platform.win32.WinBase.PIPE_ACCESS_DUPLEX;
import static com.sun.jna.platform.win32.WinBase.PIPE_READMODE_BYTE;
import static com.sun.jna.platform.win32.WinBase.PIPE_TYPE_BYTE;
import static com.sun.jna.platform.win32.WinBase.PIPE_WAIT;
import static com.sun.jna.platform.win32.WinError.ERROR_PIPE_CONNECTED;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinNT;
import com.sun.jna.ptr.IntByReference;

import de.gesellix.docker.client.filesocket.NamedPipeSocketFactory.Implementation;

/**
 * Runs the same scenarios against both named pipe implementations, using an in-process pipe server
 * (no Docker engine required).
 */
@EnabledOnOs(OS.WINDOWS)
class NamedPipeImplementationsTest {

  @Nested
  class Channel extends Contract {

    @Override
    Implementation implementation() {
      return Implementation.CHANNEL;
    }
  }

  @Nested
  class Jni extends Contract {

    @Override
    Implementation implementation() {
      return Implementation.JNI;
    }
  }

  abstract static class Contract {

    abstract Implementation implementation();

    @Test
    void createsExpectedSocketType() {
      Socket socket = new NamedPipeSocketFactory(implementation()).createSocket();
      assertEquals(implementation() == Implementation.JNI ? NamedPipeJniSocket.class : NamedPipeSocket.class, socket.getClass());
    }

    @Test
    void pendingReadAndWriteTransferCorrectData() throws Exception {
      // The payload exceeds the pipe buffer, so the client's write can't complete before the server reads,
      // and the server delays its response, so the client's read has to wait as well.
      byte[] payload = new byte[64 * 1024];
      for (int i = 0; i < payload.length; i++) {
        payload[i] = (byte) (i % 251);
      }
      byte[] response = "delayed response".getBytes(StandardCharsets.UTF_8);

      try (PipeServer server = new PipeServer(pipeHandle -> {
        Thread.sleep(300);
        assertArrayEquals(payload, PipeServer.readFully(pipeHandle, payload.length), "Server received corrupted payload");
        Thread.sleep(300);
        PipeServer.write(pipeHandle, response);
      });
           Socket client = connect(server)) {
        assertEquals(0, client.getSoTimeout());

        OutputStream os = client.getOutputStream();
        os.write(payload);
        os.flush();

        byte[] buf = new byte[1024];
        int read = client.getInputStream().read(buf);
        assertEquals("delayed response", new String(buf, 0, read, StandardCharsets.UTF_8));
        server.awaitAndRethrow();
      }
    }

    @Test
    void readTimeoutKeepsSocketUsableWithoutLosingData() throws Exception {
      CountDownLatch timedOut = new CountDownLatch(1);
      byte[] lateData = "late data".getBytes(StandardCharsets.UTF_8);

      try (PipeServer server = new PipeServer(pipeHandle -> {
        assertTrue(timedOut.await(10, TimeUnit.SECONDS));
        PipeServer.write(pipeHandle, lateData);
      });
           Socket client = connect(server)) {
        client.setSoTimeout(300);
        assertEquals(300, client.getSoTimeout());
        InputStream is = client.getInputStream();

        long start = System.currentTimeMillis();
        assertThrows(SocketTimeoutException.class, () -> is.read(new byte[16]));
        long duration = System.currentTimeMillis() - start;
        assertTrue(duration >= 250 && duration < 5000, "unexpected timeout duration: " + duration + "ms");

        timedOut.countDown();
        client.setSoTimeout(5000);
        byte[] buf = new byte[16];
        int read = is.read(buf);
        assertEquals("late data", new String(buf, 0, read, StandardCharsets.UTF_8));
        server.awaitAndRethrow();
      }
    }

    @Test
    void halfCloseIsSupported() throws Exception {
      // OkHttp calls shutdownOutput() when it finishes writing to a hijacked (attach/exec) stream
      try (PipeServer server = new PipeServer(pipeHandle -> PipeServer.write(pipeHandle, "bye".getBytes(StandardCharsets.UTF_8)));
           Socket client = connect(server)) {
        assertTrue(client.isConnected());
        assertTrue(client.isBound());
        assertDoesNotThrow(client::shutdownOutput);

        byte[] buf = new byte[16];
        int read = client.getInputStream().read(buf);
        assertEquals("bye", new String(buf, 0, read, StandardCharsets.UTF_8));
        server.awaitAndRethrow();
      }
    }

    @Test
    void interruptUnblocksPendingRead() throws Exception {
      // docker-remote-api-client cancels blocking frame reads (attach/exec) via Thread.interrupt(), see
      // kotlinx.coroutines' runInterruptible. A read without soTimeout must not ignore that.
      CountDownLatch done = new CountDownLatch(1);
      try (PipeServer server = new PipeServer(pipeHandle -> done.await(10, TimeUnit.SECONDS));
           Socket client = connect(server)) {
        InputStream is = client.getInputStream();
        AtomicReference<Object> result = new AtomicReference<>();
        Thread reader = new Thread(() -> {
          try {
            result.set(is.read(new byte[16]));
          }
          catch (IOException e) {
            result.set(e);
          }
        });
        reader.start();
        Thread.sleep(300);

        reader.interrupt();
        reader.join(5000);
        assertTrue(!reader.isAlive(), "interrupt didn't unblock the reader");
        assertTrue(result.get() instanceof InterruptedIOException, "expected InterruptedIOException, got " + result.get());
        done.countDown();
      }
    }

    @Test
    void closeUnblocksPendingRead() throws Exception {
      CountDownLatch done = new CountDownLatch(1);
      try (PipeServer server = new PipeServer(pipeHandle -> done.await(10, TimeUnit.SECONDS))) {
        Socket client = connect(server);
        InputStream is = client.getInputStream();
        AtomicReference<Object> result = new AtomicReference<>();
        Thread reader = new Thread(() -> {
          try {
            result.set(is.read(new byte[16]));
          }
          catch (IOException e) {
            result.set(e);
          }
        });
        reader.start();
        Thread.sleep(300);

        long start = System.currentTimeMillis();
        client.close();
        reader.join(5000);
        assertTrue(System.currentTimeMillis() - start < 5000, "close() didn't unblock the reader");
        assertTrue(client.isClosed());
        // either EOF or an IOException is fine, but the reader must not hang
        assertTrue(result.get() != null, "reader still blocked");
        done.countDown();
      }
    }

    @Test
    void connectWithoutTimeoutFailsForMissingPipe() throws IOException {
      // Regression test: OkHttp passes a connect timeout of 0 ("no timeout") by default, and a missing pipe
      // (e.g. the Docker engine isn't running) made connect() retry forever instead of failing.
      try (Socket socket = new NamedPipeSocketFactory(implementation()).createSocket()) {
        FileSocket fileSocket = (FileSocket) socket;
        String path = "//./pipe/missing_" + UUID.randomUUID();
        InetAddress address = InetAddress.getByAddress(fileSocket.encodeHostname(path), new byte[]{0, 0, 0, 0});

        long start = System.currentTimeMillis();
        assertThrows(SocketTimeoutException.class, () -> socket.connect(new InetSocketAddress(address, 0), 0));
        long duration = System.currentTimeMillis() - start;
        assertTrue(duration < NamedPipeUtils.DEFAULT_NOT_FOUND_TIMEOUT_MS + 5000, "connect took " + duration + "ms");
      }
    }

    Socket connect(PipeServer server) throws IOException {
      Socket socket = new NamedPipeSocketFactory(implementation()).createSocket();
      FileSocket fileSocket = (FileSocket) socket;
      InetAddress address = InetAddress.getByAddress(fileSocket.encodeHostname(server.path), new byte[]{0, 0, 0, 0});
      socket.connect(new InetSocketAddress(address, 0), 5000);
      return socket;
    }
  }

  /**
   * Minimal single-connection named pipe server, using plain blocking I/O on its end.
   */
  static class PipeServer implements AutoCloseable {

    interface Script {

      void run(WinNT.HANDLE pipeHandle) throws Exception;
    }

    final String path = "//./pipe/filesocket_test_" + UUID.randomUUID();
    private final Thread thread;
    private final AtomicReference<Throwable> error = new AtomicReference<>();

    PipeServer(Script script) throws InterruptedException {
      CountDownLatch created = new CountDownLatch(1);
      thread = new Thread(() -> {
        WinNT.HANDLE pipeHandle = Kernel32.INSTANCE.CreateNamedPipe(
            path.replace("/", "\\"),
            PIPE_ACCESS_DUPLEX,
            PIPE_TYPE_BYTE | PIPE_READMODE_BYTE | PIPE_WAIT,
            1, 4096, 4096, 0, null);
        created.countDown();
        try {
          if (INVALID_HANDLE_VALUE.equals(pipeHandle)) {
            throw new IllegalStateException("CreateNamedPipe failed: " + Kernel32.INSTANCE.GetLastError());
          }
          if (!Kernel32.INSTANCE.ConnectNamedPipe(pipeHandle, null) && Kernel32.INSTANCE.GetLastError() != ERROR_PIPE_CONNECTED) {
            throw new IllegalStateException("ConnectNamedPipe failed: " + Kernel32.INSTANCE.GetLastError());
          }
          script.run(pipeHandle);
          Kernel32.INSTANCE.FlushFileBuffers(pipeHandle);
        }
        catch (Throwable t) {
          error.set(t);
        }
        finally {
          Kernel32.INSTANCE.DisconnectNamedPipe(pipeHandle);
          NamedPipeUtils.closeHandle(pipeHandle);
        }
      }, "pipe-server");
      thread.setDaemon(true);
      thread.start();
      assertTrue(created.await(5, TimeUnit.SECONDS), "Server did not create pipe in time");
    }

    static byte[] readFully(WinNT.HANDLE pipeHandle, int length) {
      ByteArrayOutputStream received = new ByteArrayOutputStream();
      byte[] readBuffer = new byte[4096];
      IntByReference bytesRead = new IntByReference();
      while (received.size() < length) {
        assertTrue(NamedPipeUtils.readToBuffer(pipeHandle, readBuffer, bytesRead), "Server read failed");
        received.write(readBuffer, 0, bytesRead.getValue());
      }
      return received.toByteArray();
    }

    static void write(WinNT.HANDLE pipeHandle, byte[] data) {
      IntByReference written = new IntByReference();
      assertTrue(NamedPipeUtils.writeFromBuffer(pipeHandle, data, data.length, written), "Server write failed");
    }

    void awaitAndRethrow() throws InterruptedException {
      thread.join(10_000);
      if (error.get() != null) {
        throw new AssertionError("Server failed", error.get());
      }
    }

    @Override
    public void close() throws InterruptedException {
      thread.join(10_000);
    }
  }
}
