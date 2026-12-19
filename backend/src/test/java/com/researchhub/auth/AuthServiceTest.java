package com.researchhub.auth;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class AuthServiceTest {

  @Test
  void tokenHashIsStableAndDoesNotExposeRawToken() {
    String token = "random-session-token";
    String hash = AuthService.hash(token);
    assertEquals(64, hash.length());
    assertEquals(hash, AuthService.hash(token));
    assertNotEquals(token, hash);
    assertNotEquals(hash, AuthService.hash(token + "x"));
  }

  @Test
  void hashUsesUtf8() {
    assertEquals(
      "8289e67df525e14fa3fb70e0e45da9666dd3a447c4a57a987dd36595b3665a80",
      AuthService.hash("科研")
    );
  }
}
