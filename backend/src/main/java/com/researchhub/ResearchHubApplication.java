package com.researchhub;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@org.springframework.scheduling.annotation.EnableScheduling
@SpringBootApplication
@MapperScan(
  basePackages = "com.researchhub",
  annotationClass = org.apache.ibatis.annotations.Mapper.class
)
/**
 * Spring Boot 启动入口。main 把组件扫描、自动配置和 Web 容器的启动交给 SpringApplication；业务请求从各 Controller 开始阅读。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
public class ResearchHubApplication {

  /**
   * 启动 Spring 应用，后续对象由容器创建并装配。
   */
  public static void main(String[] args) {
    boolean command = java.util.Arrays.stream(args).anyMatch(
      arg ->
        arg.startsWith("--init-admin=") ||
        arg.startsWith("--import-model=") ||
        arg.equals("--check-mail")
    );
    SpringApplication application = new SpringApplication(ResearchHubApplication.class);
    if (command) application.setWebApplicationType(
      org.springframework.boot.WebApplicationType.NONE
    );
    var context = application.run(args);
    // CLI 完成后关闭调度线程与连接池，避免后台重试任务让一次性初始化命令挂起。
    if (command) context.close();
  }
}
