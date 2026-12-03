package com.researchhub.auth;

import com.researchhub.common.ApiException;
import java.nio.charset.StandardCharsets;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

@Component
public class Passwords {
  private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(12);
  private final String dummyHash = encoder.encode("unregistered-account-timing-placeholder");

  public String encode(String password) {
    // BCrypt 自带随机盐；不保存明文，也不使用适合高速计算的 SHA-256 作为密码摘要。
    if (password == null
        || password.length() < 6
        || password.getBytes(StandardCharsets.UTF_8).length > 72) {
      throw new ApiException(400, "BAD_PASSWORD", "密码至少 6 个字符，UTF-8 长度不超过 72 字节");
    }
    return encoder.encode(password);
  }

  public boolean matches(String password, String hash) {
    // 不存在的账号也执行 BCrypt，减少从耗时判断账户状态的差异。
    boolean validLength =
        password != null && password.getBytes(StandardCharsets.UTF_8).length <= 72;
    boolean matches = encoder.matches(validLength ? password : "", hash == null ? dummyHash : hash);
    return validLength && hash != null && matches;
  }
}
