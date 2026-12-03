package de.gesellix.docker.client.filesocket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import de.gesellix.docker.client.filesocket.NamedPipeSocketFactory.Implementation;

class NamedPipeSocketFactoryTest {

  private final String originalValue = System.getProperty(NamedPipeSocketFactory.IMPLEMENTATION_PROPERTY);

  @AfterEach
  void restoreProperty() {
    if (originalValue == null) {
      System.clearProperty(NamedPipeSocketFactory.IMPLEMENTATION_PROPERTY);
    }
    else {
      System.setProperty(NamedPipeSocketFactory.IMPLEMENTATION_PROPERTY, originalValue);
    }
  }

  @Test
  void createsNamedPipeSocketByDefault() {
    System.clearProperty(NamedPipeSocketFactory.IMPLEMENTATION_PROPERTY);
    if (System.getenv(NamedPipeSocketFactory.IMPLEMENTATION_ENV) == null) {
      assertTrue(new NamedPipeSocketFactory().createSocket() instanceof NamedPipeSocket);
    }
  }

  @Test
  void selectsImplementationViaSystemProperty() {
    System.setProperty(NamedPipeSocketFactory.IMPLEMENTATION_PROPERTY, "jni");
    assertEquals(Implementation.JNI, new NamedPipeSocketFactory().getImplementation());
    assertTrue(new NamedPipeSocketFactory().createSocket() instanceof NamedPipeJniSocket);

    System.setProperty(NamedPipeSocketFactory.IMPLEMENTATION_PROPERTY, " Channel ");
    assertTrue(new NamedPipeSocketFactory().createSocket() instanceof NamedPipeSocket);
  }

  @Test
  void selectsImplementationExplicitly() {
    System.setProperty(NamedPipeSocketFactory.IMPLEMENTATION_PROPERTY, "jni");
    assertTrue(new NamedPipeSocketFactory(Implementation.CHANNEL).createSocket() instanceof NamedPipeSocket);
  }

  @Test
  void fallsBackToDefaultForUnknownValues() {
    assertEquals(Implementation.CHANNEL, Implementation.parse("unknown"));
    assertEquals(Implementation.CHANNEL, Implementation.parse(null));
    assertEquals(Implementation.CHANNEL, Implementation.parse(""));
  }
}
