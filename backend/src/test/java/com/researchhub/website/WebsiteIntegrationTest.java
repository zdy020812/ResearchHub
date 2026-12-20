package com.researchhub.website;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.researchhub.auth.AuthService;
import com.researchhub.auth.Passwords;
import com.researchhub.user.User;
import com.researchhub.user.UserMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(
  webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
  properties = "management.health.mail.enabled=false"
)
class WebsiteIntegrationTest {

  private static final String PREFIX = "researchhub:test:websites:" + UUID.randomUUID() + ":";
  private static final String PATH = "/api/websites";
  private static final String PASSWORD = "website-fixture-secret";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("app.redis-prefix", () -> PREFIX);
  }

  @Autowired
  TestRestTemplate http;

  @Autowired
  UserMapper users;

  @Autowired
  Passwords passwords;

  @Autowired
  AuthService auth;

  @Autowired
  JdbcTemplate jdbc;

  @Autowired
  StringRedisTemplate redis;

  private final List<Long> userIds = new ArrayList<>();

  private HttpHeaders login(int role) {
    User user = new User();
    user.email = "website-" + UUID.randomUUID() + "@example.org";
    user.nickname = "网页收藏测试";
    user.role = role;
    user.status = 1;
    user.authVersion = 0L;
    user.passwordHash = passwords.encode(PASSWORD);
    users.insert(user);
    userIds.add(user.id);
    MockHttpServletResponse response = new MockHttpServletResponse();
    auth.loginPassword(user.email, PASSWORD, "website-" + UUID.randomUUID(), false, response);
    HttpHeaders headers = new HttpHeaders();
    List<String> cookies = new ArrayList<>();
    for (String cookie : response.getHeaders("Set-Cookie")) {
      String pair = cookie.split(";", 2)[0];
      cookies.add(pair);
      if (pair.startsWith("rh_csrf=")) headers.set("X-CSRF-Token", pair.substring(8));
    }
    headers.set("Cookie", String.join("; ", cookies));
    headers.setOrigin("http://127.0.0.1:5174");
    return headers;
  }

  private ResponseEntity<JsonNode> request(
    HttpMethod method,
    String path,
    HttpHeaders headers,
    WebsiteService.Edit edit
  ) {
    return http.exchange(path, method, new HttpEntity<>(edit, headers), JsonNode.class);
  }

  @AfterEach
  void cleanup() {
    for (long id : userIds) {
      jdbc.update("DELETE FROM website_bookmark WHERE user_id=?", id);
      jdbc.update("DELETE FROM audit_log WHERE actor_id=? OR target_user_id=?", id, id);
      users.deleteById(id);
    }
    Set<String> keys = redis.keys(PREFIX + "*");
    if (keys != null && !keys.isEmpty()) redis.delete(keys);
  }

  @Test
  void bookmarksPersistAndRemainPrivateEvenFromAdmins() {
    assertEquals(HttpStatus.UNAUTHORIZED, http.getForEntity(PATH, JsonNode.class).getStatusCode());
    HttpHeaders owner = login(0);
    HttpHeaders admin = login(1);
    var first = request(
      HttpMethod.POST,
      PATH,
      owner,
      new WebsiteService.Edit("JavaGuide", "javaguide.cn")
    );
    assertEquals(HttpStatus.CREATED, first.getStatusCode());
    long id = first.getBody().get("id").asLong();
    assertEquals("https://javaguide.cn/", first.getBody().get("url").asText());
    var second = request(
      HttpMethod.POST,
      PATH,
      owner,
      new WebsiteService.Edit("", "https://example.org/docs")
    );
    assertEquals(HttpStatus.CREATED, second.getStatusCode());
    assertEquals("example.org", second.getBody().get("title").asText());
    assertEquals(2, request(HttpMethod.GET, PATH, owner, null).getBody().size());
    assertEquals(0, request(HttpMethod.GET, PATH, admin, null).getBody().size());
    assertEquals(
      HttpStatus.CONFLICT,
      request(
        HttpMethod.POST,
        PATH,
        owner,
        new WebsiteService.Edit("重复", "HTTPS://JAVAGUIDE.CN:443/")
      ).getStatusCode()
    );
    assertEquals(
      HttpStatus.BAD_REQUEST,
      request(
        HttpMethod.POST,
        PATH,
        owner,
        new WebsiteService.Edit("非法", "javascript://example.org")
      ).getStatusCode()
    );
    assertEquals(
      HttpStatus.BAD_REQUEST,
      request(
        HttpMethod.POST,
        PATH,
        owner,
        new WebsiteService.Edit("非法", "https://a:b@example.org")
      ).getStatusCode()
    );
    String item = PATH + "/" + id;
    var change = new WebsiteService.Edit("Java 指南", "https://javaguide.cn/java/");
    assertEquals(
      HttpStatus.NOT_FOUND,
      request(HttpMethod.PUT, item, admin, change).getStatusCode()
    );
    assertEquals(
      HttpStatus.NOT_FOUND,
      request(HttpMethod.DELETE, item, admin, null).getStatusCode()
    );
    assertEquals(HttpStatus.OK, request(HttpMethod.PUT, item, owner, change).getStatusCode());
    assertEquals(
      "Java 指南",
      request(HttpMethod.GET, PATH, owner, null).getBody().get(0).get("title").asText()
    );
    assertEquals(
      HttpStatus.CONFLICT,
      request(
        HttpMethod.PUT,
        item,
        owner,
        new WebsiteService.Edit("重复", "https://example.org/docs")
      ).getStatusCode()
    );
    assertEquals(HttpStatus.OK, request(HttpMethod.DELETE, item, owner, null).getStatusCode());
    assertEquals(1, request(HttpMethod.GET, PATH, owner, null).getBody().size());
  }
}
