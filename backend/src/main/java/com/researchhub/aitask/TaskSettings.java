package com.researchhub.aitask;

import java.time.*;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class TaskSettings {
  public final int dailyLimit, globalConcurrency, userConcurrency, leaseSeconds, maxAttempts;
  public final int retrySeconds, slotWaitSeconds;
  public final int dailyChatLimit;
  public final boolean maintenance;
  public final ZoneId zone;
  public TaskSettings(Environment env) {
    dailyChatLimit=number(env,"daily-chat-limit",100,1,1000);
    dailyLimit=number(env,"daily-task-limit",20,1,1000);
    globalConcurrency=number(env,"global-concurrency",4,1,100);
    userConcurrency=number(env,"user-concurrency",2,1,100);
    leaseSeconds=number(env,"lease-seconds",12,3,120);
    maxAttempts=number(env,"max-attempts",3,1,10);
    retrySeconds=number(env,"retry-seconds",2,1,60);
    slotWaitSeconds=number(env,"slot-wait-seconds",2,1,30);
    zone=ZoneId.of(env.getProperty("app.ai-timezone","Asia/Shanghai"));
    maintenance=env.getProperty("app.ai-maintenance-enabled",Boolean.class,true)
        && env.getProperty("spring.task.scheduling.enabled",Boolean.class,true);
  }
  private int number(Environment env,String name,int fallback,int min,int max) {
    int value=env.getProperty("app.ai-"+name,Integer.class,fallback);
    if(value<min || value>max) throw new IllegalArgumentException("Invalid AI setting: "+name);
    return value;
  }
}
