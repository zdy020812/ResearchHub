package com.researchhub.auth;

import com.researchhub.common.ApiException;
import java.nio.charset.StandardCharsets;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 密码编码与比对工具。保存 BCrypt 摘要而非明文；登录调用 matches 比对，修改密码调用 encode 校验并编码。不要把数据库摘要作为前端用户资料返回。
 *
 * 阅读提示：先分清数据结构、工具方法与框架配置的用途，再通过调用位置理解它参与的流程。
 */
@Component
public class Passwords {

  private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(12);
  private final String dummyHash = encoder.encode("unregistered-account-timing-placeholder");

  /**
   * 校验新密码的长度及输入边界，然后生成 BCrypt 摘要；后续只能比对，不能还原明文。
   */
  public String encode(String password) {
    // BCrypt 自带随机盐；不保存明文，也不使用适合高速计算的 SHA-256 作为密码摘要。
    if (
      password == null ||
      password.length() < 6 ||
      password.getBytes(StandardCharsets.UTF_8).length > 72
    ) {
      throw new ApiException(400, "BAD_PASSWORD", "密码至少 6 个字符，UTF-8 长度不超过 72 字节");
    }
    return encoder.encode(password);
  }

  /**
   * 以 BCrypt 校验输入密码与已存摘要；不做明文密码比较。
   */
  public boolean matches(String password, String hash) {
    // 不存在的账号也执行 BCrypt，减少从耗时判断账户状态的差异。
    boolean validLength =
      password != null && password.getBytes(StandardCharsets.UTF_8).length <= 72;
    boolean matches = encoder.matches(validLength ? password : "", hash == null ? dummyHash : hash);
    return validLength && hash != null && matches;
  }
}
