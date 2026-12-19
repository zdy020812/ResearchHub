package com.researchhub.settings;

import static org.junit.jupiter.api.Assertions.*;

import com.researchhub.common.ApiException;
import org.junit.jupiter.api.Test;

class SmtpTransportFactoryTest {

  @Test
  void rejectsPrivateEndpointsAndPlaintextOutsideExplicitLocalTests() {
    var factory = new SmtpTransportFactory(false);
    for (String host : new String[] {
      "127.0.0.1",
      "169.254.169.254",
      "100.64.0.1",
      "192.0.2.1",
      "localhost",
      "https://smtp.qq.com",
      "user@smtp.qq.com",
    })
      assertThrows(ApiException.class, () ->
        factory.validate(new SmtpTransportFactory.Settings(host, 465, "fixture@example.org", "SSL"))
      );
    assertThrows(ApiException.class, () ->
      factory.validate(
        new SmtpTransportFactory.Settings("smtp.qq.com", 465, "fixture@example.org", "PLAIN")
      )
    );
  }

  @Test
  void tlsIsRequiredAndSenderInstancesAreIndependent() {
    var factory = new SmtpTransportFactory(true);
    var a = factory.create(
      new SmtpTransportFactory.Settings("127.0.0.1", 465, "a@example.org", "SSL"),
      "fixture-a"
    );
    var b = factory.create(
      new SmtpTransportFactory.Settings("127.0.0.1", 587, "b@example.org", "STARTTLS"),
      "fixture-b"
    );
    assertNotSame(a, b);
    assertEquals("true", a.getJavaMailProperties().getProperty("mail.smtp.ssl.enable"));
    assertEquals("true", b.getJavaMailProperties().getProperty("mail.smtp.starttls.required"));
    assertEquals(
      "true",
      b.getJavaMailProperties().getProperty("mail.smtp.ssl.checkserveridentity")
    );
    assertEquals("fixture-a", a.getPassword());
    assertEquals("b@example.org", b.getUsername());
    assertEquals("false", b.getJavaMailProperties().getProperty("mail.debug"));
  }
}
