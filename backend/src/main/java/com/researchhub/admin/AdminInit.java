package com.researchhub.admin;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.researchhub.user.*;
import org.springframework.boot.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class AdminInit implements ApplicationRunner {
  private final UserMapper users;
  private final JdbcTemplate jdbc;
  private final com.researchhub.auth.Passwords passwords;
  private final org.springframework.core.env.Environment env;

  public AdminInit(
      UserMapper users,
      JdbcTemplate jdbc,
      com.researchhub.auth.Passwords passwords,
      org.springframework.core.env.Environment env) {
    this.users = users;
    this.jdbc = jdbc;
    this.passwords = passwords;
    this.env = env;
  }

  @Override
  public void run(ApplicationArguments args) {
    if (!args.containsOption("init-admin")) return;
    String email =
        com.researchhub.auth.AuthService.normalizeEmail(args.getOptionValues("init-admin").get(0));
    if (!email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$"))
      throw new IllegalArgumentException("Invalid admin email");
    String password = env.getProperty("ADMIN_INIT_PASSWORD");
    User existing = users.selectOne(new LambdaQueryWrapper<User>().eq(User::getEmail, email));
    if (existing == null) {
      User u = new User();
      u.email = email;
      u.nickname = email.substring(0, email.indexOf('@'));
      if (password != null && !password.isEmpty()) u.passwordHash = passwords.encode(password);
      u.role = 1;
      u.status = 1;
      u.authVersion = 0L;
      users.insert(u);
      jdbc.update("INSERT INTO audit_log(action,target_user_id) VALUES('ADMIN_INIT',?)", u.id);
      System.out.println("Administrator initialized: " + email);
    } else if (existing.role == 1) {
      // 已有管理员仅在显式提供密码时更新摘要，并使旧会话版本失效。
      if (password != null && !password.isEmpty()) {
        existing.passwordHash = passwords.encode(password);
        existing.authVersion++;
        users.updateById(existing);
        jdbc.update(
            "INSERT INTO audit_log(action,target_user_id) VALUES('ADMIN_PASSWORD_INIT',?)",
            existing.id);
      }
      System.out.println("Administrator already exists: " + email);
    } else throw new IllegalStateException("Email belongs to a regular user; refusing promotion");
  }
}
