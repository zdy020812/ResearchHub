package com.researchhub.admin;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.researchhub.user.*;
import org.springframework.boot.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 命令行管理员初始化工具。通过启动参数决定是否执行，密码从环境读取；它属于运维入口，不是普通用户可调用的注册接口。阅读 run 可了解管理员是怎样首次进入数据库的。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class AdminInit implements ApplicationRunner {

  private final UserMapper users;
  private final JdbcTemplate jdbc;
  private final com.researchhub.auth.Passwords passwords;
  private final org.springframework.core.env.Environment env;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public AdminInit(
    UserMapper users,
    JdbcTemplate jdbc,
    com.researchhub.auth.Passwords passwords,
    org.springframework.core.env.Environment env
  ) {
    this.users = users;
    this.jdbc = jdbc;
    this.passwords = passwords;
    this.env = env;
  }

  /**
   * 执行启动或命令行入口；先看参数/配置开关，再看是否进入初始化分支。
   */
  @Override
  public void run(ApplicationArguments args) {
    if (!args.containsOption("init-admin")) return;
    String email = com.researchhub.auth.AuthService.normalizeEmail(
      args.getOptionValues("init-admin").get(0)
    );
    if (!email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) throw new IllegalArgumentException(
      "Invalid admin email"
    );
    String password = env.getProperty("ADMIN_INIT_PASSWORD");
    User existing = users.selectOne(new LambdaQueryWrapper<User>().eq(User::getEmail, email));
    if (existing == null) {
      User u = new User();
      u.email = email;
      u.nickname = "";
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
          existing.id
        );
      }
      System.out.println("Administrator already exists: " + email);
    } else throw new IllegalStateException("Email belongs to a regular user; refusing promotion");
  }
}
