package com.researchhub.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.researchhub.user.*;
import java.nio.file.*;
import org.springframework.boot.*;
import org.springframework.stereotype.Component;

/**
 * 模型配置启动导入入口。根据启动配置建立初始模型资料，便于已有环境迁移到数据库管理；阅读 run 理解触发条件，不能把它当作每次请求重新初始化。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class ModelBootstrap implements ApplicationRunner {

  private final ModelService models;
  private final ObjectMapper json;
  private final UserMapper users;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public ModelBootstrap(ModelService models, ObjectMapper json, UserMapper users) {
    this.models = models;
    this.json = json;
    this.users = users;
  }

  /**
   * 执行启动或命令行入口；先看参数/配置开关，再看是否进入初始化分支。
   */
  @Override
  public void run(ApplicationArguments args) throws Exception {
    if (!args.containsOption("import-model")) return;
    if (!args.containsOption("model-admin")) throw new IllegalArgumentException(
      "需要指定已有管理员邮箱"
    );
    User actor = users.selectOne(
      new LambdaQueryWrapper<User>().eq(User::getEmail, args.getOptionValues("model-admin").get(0))
    );
    if (actor == null || actor.role != 1 || actor.status != 1) throw new IllegalArgumentException(
      "仅已有管理员可初始化模型配置"
    );
    Path path = Path.of(args.getOptionValues("import-model").get(0));
    var edit = json.readValue(Files.readString(path), ModelService.Edit.class);
    String id = models.save(actor, null, edit, "model-bootstrap");
    models.activate(actor, id, true, "model-bootstrap");
    Files.delete(path);
    System.out.println("模型配置已加密导入并启用，临时凭据文件已删除。");
  }
}
