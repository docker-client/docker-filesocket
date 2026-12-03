package de.gesellix.docker.client.filesocket;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;

import org.newsclub.net.unix.AFUNIXSocket;
import org.newsclub.net.unix.AFUNIXSocketAddress;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class UnixSocket extends FileSocket {

  private static final Logger log = LoggerFactory.getLogger(UnixSocket.class);

  private AFUNIXSocket socket = null;
  // SO_TIMEOUT set before connect(), applied to the actual socket once it exists
  private Integer pendingSoTimeout = null;

  @Override
  public void connect(SocketAddress endpoint, int timeout) throws IOException {
    if (!(endpoint instanceof InetSocketAddress)) {
      throw new IllegalArgumentException("Expected endpoint to be a InetSocketAddress");
    }

    InetSocketAddress inetSocketAddress = (InetSocketAddress) endpoint;
    InetAddress address = inetSocketAddress.getAddress();
    String socketPath = decodeHostname(address);
    log.debug("connect via '{}'...", socketPath);

    int socketTimeout = Math.max(timeout, 0);
    File socketFile = new File(socketPath);

    socket = AFUNIXSocket.newInstance();
    socket.connect(AFUNIXSocketAddress.of(socketFile), socketTimeout);
    // keeps the previous default (read timeout = connect timeout) unless a timeout has been set explicitly
    socket.setSoTimeout(pendingSoTimeout != null ? pendingSoTimeout : socketTimeout);
  }

  // All of the following must be delegated to the actual AFUNIXSocket: the inherited java.net.Socket
  // implementations operate on this wrapper's own SocketImpl, which never gets connected. That made e.g.
  // setSoTimeout() (OkHttp's readTimeout) a no-op, and shutdownOutput() (called by OkHttp when closing the
  // request body of a hijacked attach/exec stream) fail with "SocketException: Not connected".

  @Override
  public synchronized void setSoTimeout(int timeout) throws SocketException {
    if (timeout < 0) {
      throw new IllegalArgumentException("timeout can't be negative");
    }
    if (socket == null) {
      pendingSoTimeout = timeout;
    }
    else {
      socket.setSoTimeout(timeout);
    }
  }

  @Override
  public synchronized int getSoTimeout() throws SocketException {
    if (socket == null) {
      return pendingSoTimeout != null ? pendingSoTimeout : 0;
    }
    return socket.getSoTimeout();
  }

  @Override
  public void shutdownInput() throws IOException {
    if (socket == null) {
      throw new SocketException("Socket is not connected");
    }
    socket.shutdownInput();
  }

  @Override
  public void shutdownOutput() throws IOException {
    if (socket == null) {
      throw new SocketException("Socket is not connected");
    }
    socket.shutdownOutput();
  }

  @Override
  public boolean isInputShutdown() {
    return socket != null && socket.isInputShutdown();
  }

  @Override
  public boolean isOutputShutdown() {
    return socket != null && socket.isOutputShutdown();
  }

  @Override
  public boolean isBound() {
    return socket != null && socket.isBound();
  }

  @Override
  public InputStream getInputStream() throws IOException {
    if (socket == null) {
      throw new SocketException("Socket is not initialized");
    }
    return socket.getInputStream();
  }

  @Override
  public OutputStream getOutputStream() throws IOException {
    if (socket == null) {
      throw new SocketException("Socket is not initialized");
    }
    return socket.getOutputStream();
  }

  @Override
  public void bind(SocketAddress bindpoint) throws IOException {
    if (socket == null) {
      throw new SocketException("Socket is not initialized");
    }
    socket.bind(bindpoint);
  }

  @Override
  public boolean isConnected() {
    return socket != null && socket.isConnected();
  }

  @Override
  public boolean isClosed() {
    return socket != null && socket.isClosed();
  }

  @Override
  public void close() throws IOException {
    if (socket != null) {
      synchronized (this) {
        socket.close();
      }
    }
  }
}
