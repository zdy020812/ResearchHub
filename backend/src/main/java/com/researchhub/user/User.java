package com.researchhub.user;

import com.baomidou.mybatisplus.annotation.*;
import java.time.LocalDateTime;

/**
 * 映射 app_user 的用户实体。字段对应数据库里的身份、展示资料、角色、启用状态和认证版本；实体用于持久化，API 使用单独的视图过滤不应公开的字段。
 *
 * 阅读提示：先分清数据结构、工具方法与框架配置的用途，再通过调用位置理解它参与的流程。
 */
@TableName("app_user")
public class User {

  @TableId(type = IdType.AUTO)
  public Long id;

  /**
   * 读取用户邮箱，供框架或调用方访问实体字段。
   */
  public String getEmail() {
    return email;
  }

  public String email;

  @TableField("password_hash")
  @com.fasterxml.jackson.annotation.JsonIgnore
  public String passwordHash;

  public String nickname;
  public String avatar;
  public Integer role;
  public Integer status;

  @TableField("auth_version")
  public Long authVersion;

  @TableField("created_at")
  public LocalDateTime createdAt;

  @TableField("updated_at")
  public LocalDateTime updatedAt;
}
