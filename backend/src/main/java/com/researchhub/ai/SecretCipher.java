package com.researchhub.ai;

import com.researchhub.common.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 配置密钥的加密封装。使用配置主密钥对模型/邮件凭据加密，解密只供服务端连接使用；加密关联具体配置，避免把一条配置的密文直接挪给另一条配置。阅读时关注密钥来源和异常处理，不在日志输出明文。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class SecretCipher {

  private final byte[] key;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public SecretCipher(@Value("${app.model-master-key:}") String configured) {
    try {
      key = configured.isBlank() ? null : Base64.getDecoder().decode(configured);
    } catch (Exception e) {
      throw new IllegalArgumentException("MODEL_MASTER_KEY 必须是 Base64 编码的 32 字节密钥");
    }
    if (key != null && key.length != 32) throw new IllegalArgumentException(
      "MODEL_MASTER_KEY 长度无效"
    );
  }

  /**
   * 检查加密主密钥是否已配置；未就绪时不允许保存需要加密的凭据。
   */
  public boolean ready() {
    return key != null;
  }

  /**
   * 用配置主密钥加密凭据，并绑定所属配置；只在服务端处理明文。
   */
  public String encrypt(String text, String profile) {
    if (key == null) throw new ApiException(
      503,
      "MODEL_KEY_NOT_CONFIGURED",
      "请先运行 AI 配置初始化脚本"
    );
    try {
      byte[] nonce = new byte[12];
      new SecureRandom().nextBytes(nonce);
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
        Cipher.ENCRYPT_MODE,
        new SecretKeySpec(key, "AES"),
        new GCMParameterSpec(128, nonce)
      );
      // 附加认证数据绑定配置 ID，数据库中的密文不能被挪到另一配置冒用。
      cipher.updateAAD(profile.getBytes(StandardCharsets.UTF_8));
      return (
        Base64.getEncoder().encodeToString(nonce) +
        ":" +
        Base64.getEncoder().encodeToString(cipher.doFinal(text.getBytes(StandardCharsets.UTF_8)))
      );
    } catch (Exception e) {
      throw new ApiException(503, "MODEL_ENCRYPTION_FAILED", "模型凭据暂不可用");
    }
  }

  /**
   * 解密当前配置的凭据供内部连接使用，异常按业务规则转换。
   */
  public String decrypt(String text, String profile) {
    if (text == null) return "";
    try {
      var parts = text.split(":");
      var cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(
        Cipher.DECRYPT_MODE,
        new SecretKeySpec(key, "AES"),
        new GCMParameterSpec(128, Base64.getDecoder().decode(parts[0]))
      );
      cipher.updateAAD(profile.getBytes(StandardCharsets.UTF_8));
      return new String(
        cipher.doFinal(Base64.getDecoder().decode(parts[1])),
        StandardCharsets.UTF_8
      );
    } catch (Exception e) {
      throw new ApiException(503, "MODEL_DECRYPTION_FAILED", "无法解密模型凭据，请检查本机主密钥");
    }
  }
}
