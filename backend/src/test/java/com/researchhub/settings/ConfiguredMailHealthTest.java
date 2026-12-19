package com.researchhub.settings;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.springframework.mail.MailAuthenticationException;

class ConfiguredMailHealthTest {

  @Test
  void followsTheConfiguredSenderWithoutSendingMail() throws Exception {
    var sender = mock(VerificationMailSender.class);
    assertEquals(Status.UP, new ConfiguredMailHealth(sender).health().getStatus());
    verify(sender).checkConnection();
    verifyNoMoreInteractions(sender);
  }

  @Test
  void doesNotExposeProviderErrorsOrSecretsInHealthDetails() throws Exception {
    var sender = mock(VerificationMailSender.class);
    doThrow(new MailAuthenticationException("fixture-private-credential"))
      .when(sender)
      .checkConnection();
    var health = new ConfiguredMailHealth(sender).health();
    assertEquals(Status.DOWN, health.getStatus());
    assertFalse(health.getDetails().toString().contains("fixture-private-credential"));
  }
}
