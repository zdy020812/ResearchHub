package com.researchhub;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@org.springframework.scheduling.annotation.EnableScheduling
@SpringBootApplication
@MapperScan(
    basePackages = "com.researchhub",
    annotationClass = org.apache.ibatis.annotations.Mapper.class)
public class ResearchHubApplication {
  public static void main(String[] args) {
    boolean command =
        java.util.Arrays.stream(args)
            .anyMatch(arg -> arg.startsWith("--init-admin=") || arg.startsWith("--import-model=") || arg.equals("--check-mail"));
    SpringApplication application = new SpringApplication(ResearchHubApplication.class);
    if (command)
      application.setWebApplicationType(org.springframework.boot.WebApplicationType.NONE);
    var context = application.run(args);
    // CLI 完成后关闭调度线程与连接池，避免后台重试任务让一次性初始化命令挂起。
    if (command) context.close();
  }
}
