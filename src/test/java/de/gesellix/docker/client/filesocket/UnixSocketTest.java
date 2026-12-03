package de.gesellix.docker.client.filesocket;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.newsclub.net.unix.AFUNIXServerSocket;
import org.newsclub.net.unix.AFUNIXSocket;
import org.newsclub.net.unix.AFUNIXSocketAddress;

/**
 * Uses an in-process unix domain socket server, no Docker engine required.
 */
@EnabledIf("isSupported")
class UnixSocketTest {

  static boolean isSupported() {
    return AFUNIXSocket.isSupported();
  }

  private File socketFile;
  private AFUNIXServerSocket server;

  @BeforeEach
  void startServer() throws IOException {
    socketFile = new File(Files.createTempDirectory("filesocket").toFile(), "test.sock");
    server = AFUNIXServerSocket.newInstance();
    server.bind(AFUNIXSocketAddress.of(socketFile));
  }

  @AfterEach
  void stopServer() throws IOException {
    server.close();
    socketFile.delete();
    socketFile.getParentFile().delete();
  }

  private Socket connect() throws IOException {
    UnixSocket socket = new UnixSocket();
    InetAddress address = InetAddress.getByAddress(socket.encodeHostname(socketFile.getAbsolutePath()), new byte[]{0, 0, 0, 0});
    socket.connect(new InetSocketAddress(address, 0), 5000);
    return socket;
  }

  @Test
  void halfCloseSignalsEndOfInputToThePeer() throws Exception {
    // OkHttp calls shutdownOutput() when it finishes writing to a hijacked (attach/exec) stream.
    // The peer must see EOF on its input, while our input stays open for the response.
    AtomicReference<Throwable> serverError = new AtomicReference<>();
    Thread serverThread = new Thread(() -> {
      try (Socket peer = server.accept()) {
        InputStream in = peer.getInputStream();
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        byte[] buf = new byte[64];
        int n;
        while ((n = in.read(buf)) != -1) {
          received.write(buf, 0, n);
        }
        OutputStream out = peer.getOutputStream();
        out.write(("#" + received.toString("UTF-8") + "#").getBytes(StandardCharsets.UTF_8));
        out.flush();
      }
      catch (Throwable t) {
        serverError.set(t);
      }
    });
    serverThread.start();

    try (Socket client = connect()) {
      assertTrue(client.isConnected());
      assertTrue(client.isBound());

      client.getOutputStream().write("hello".getBytes(StandardCharsets.UTF_8));
      client.getOutputStream().flush();
      assertDoesNotThrow(client::shutdownOutput);
      assertTrue(client.isOutputShutdown());
      assertFalse(client.isInputShutdown());

      ByteArrayOutputStream response = new ByteArrayOutputStream();
      byte[] buf = new byte[64];
      int n;
      while ((n = client.getInputStream().read(buf)) != -1) {
        response.write(buf, 0, n);
      }
      assertEquals("#hello#", response.toString("UTF-8"));
    }
    serverThread.join(5000);
    if (serverError.get() != null) {
      throw new AssertionError("Server failed", serverError.get());
    }
  }

  @Test
  void readRespectsSoTimeout() throws Exception {
    CountDownLatch done = new CountDownLatch(1);
    Thread serverThread = new Thread(() -> {
      try (Socket ignored = server.accept()) {
        done.await(10, TimeUnit.SECONDS); // stay idle
      }
      catch (Exception ignored) {
      }
    });
    serverThread.start();

    try (Socket client = connect()) {
      client.setSoTimeout(300);
      assertEquals(300, client.getSoTimeout());

      long start = System.currentTimeMillis();
      assertThrows(SocketTimeoutException.class, () -> client.getInputStream().read(new byte[16]));
      long duration = System.currentTimeMillis() - start;
      assertTrue(duration >= 250 && duration < 5000, "unexpected timeout duration: " + duration + "ms");
    }
    finally {
      done.countDown();
      serverThread.join(5000);
    }
  }

  @Test
  void soTimeoutSetBeforeConnectIsApplied() throws Exception {
    Thread serverThread = new Thread(() -> {
      try (Socket ignored = server.accept()) {
        Thread.sleep(1000);
      }
      catch (Exception ignored) {
      }
    });
    serverThread.start();

    UnixSocket socket = new UnixSocket();
    socket.setSoTimeout(1234);
    assertEquals(1234, socket.getSoTimeout());
    InetAddress address = InetAddress.getByAddress(socket.encodeHostname(socketFile.getAbsolutePath()), new byte[]{0, 0, 0, 0});
    socket.connect(new InetSocketAddress(address, 0), 5000);
    try {
      assertEquals(1234, socket.getSoTimeout());
    }
    finally {
      socket.close();
      serverThread.join(5000);
    }
  }
}
