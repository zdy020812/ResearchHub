package com.researchhub.ai;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.researchhub.user.*;
import java.nio.file.*;
import org.springframework.boot.*;
import org.springframework.stereotype.Component;
@Component
public class ModelBootstrap implements ApplicationRunner {
 private final ModelService models;private final ObjectMapper json;private final UserMapper users;
 public ModelBootstrap(ModelService models,ObjectMapper json,UserMapper users){this.models=models;this.json=json;this.users=users;}
 @Override public void run(ApplicationArguments args)throws Exception{
  if(!args.containsOption("import-model"))return;
  if(!args.containsOption("model-admin"))throw new IllegalArgumentException("需要指定已有管理员邮箱");
  User actor=users.selectOne(new LambdaQueryWrapper<User>().eq(User::getEmail,args.getOptionValues("model-admin").get(0)));
  if(actor==null||actor.role!=1||actor.status!=1)throw new IllegalArgumentException("仅已有管理员可初始化模型配置");
  Path path=Path.of(args.getOptionValues("import-model").get(0));
  var edit=json.readValue(Files.readString(path),ModelService.Edit.class);
  String id=models.save(actor,null,edit,"model-bootstrap");models.activate(actor,id,true,"model-bootstrap");
  Files.delete(path);System.out.println("模型配置已加密导入并启用，临时凭据文件已删除。");
 }
}
