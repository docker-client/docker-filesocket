package de.gesellix.docker.client.filesocket;

import java.net.Socket;
import java.util.Locale;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Creates sockets for Windows named pipes.
 * <p>
 * Two implementations are available, see {@link Implementation}. Without explicit configuration,
 * the implementation is chosen via the system property {@value #IMPLEMENTATION_PROPERTY}
 * or the environment variable {@value #IMPLEMENTATION_ENV}, e.g. {@code -Dde.gesellix.docker.client.filesocket.namedpipe.impl=jni}.
 * The default is {@link Implementation#CHANNEL}.
 */
public class NamedPipeSocketFactory extends FileSocketFactory {

  private static final Logger log = LoggerFactory.getLogger(NamedPipeSocketFactory.class);

  public static final String IMPLEMENTATION_PROPERTY = "de.gesellix.docker.client.filesocket.namedpipe.impl";
  public static final String IMPLEMENTATION_ENV = "DOCKER_FILESOCKET_NAMEDPIPE_IMPL";

  public enum Implementation {
    /**
     * {@link NamedPipeSocket}: based on {@link java.nio.channels.AsynchronousFileChannel}.
     */
    CHANNEL,
    /**
     * {@link NamedPipeJniSocket}: based on overlapped I/O via JNA.
     */
    JNI;

    public static Implementation parse(String value) {
      if (value == null || value.trim().isEmpty()) {
        return CHANNEL;
      }
      try {
        return valueOf(value.trim().toUpperCase(Locale.ROOT));
      }
      catch (IllegalArgumentException e) {
        log.warn("Unknown named pipe implementation '{}', falling back to {}", value, CHANNEL);
        return CHANNEL;
      }
    }
  }

  private final Implementation implementation;

  public NamedPipeSocketFactory() {
    this(configuredImplementation());
  }

  public NamedPipeSocketFactory(Implementation implementation) {
    this.implementation = implementation == null ? Implementation.CHANNEL : implementation;
    log.debug("using named pipe implementation {}", this.implementation);
  }

  public Implementation getImplementation() {
    return implementation;
  }

  static Implementation configuredImplementation() {
    String value = System.getProperty(IMPLEMENTATION_PROPERTY);
    if (value == null || value.trim().isEmpty()) {
      value = System.getenv(IMPLEMENTATION_ENV);
    }
    return Implementation.parse(value);
  }

  @Override
  public Socket createSocket() {
    switch (implementation) {
      case JNI:
        return new NamedPipeJniSocket();
      case CHANNEL:
      default:
        return new NamedPipeSocket();
    }
  }
}
