package com.researchhub.user;

import com.baomidou.mybatisplus.annotation.*;
import java.time.LocalDateTime;

@TableName("app_user")
public class User {
  @TableId(type = IdType.AUTO)
  public Long id;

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
