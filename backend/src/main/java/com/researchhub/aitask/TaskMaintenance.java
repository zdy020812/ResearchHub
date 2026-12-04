package com.researchhub.aitask;

import org.slf4j.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnWebApplication
public class TaskMaintenance {
  private static final Logger log=LoggerFactory.getLogger(TaskMaintenance.class);
  private final TaskSettings settings;private final WorkerAccess access;
  private final TaskService tasks;private final TaskOutbox outbox;
  public TaskMaintenance(TaskSettings settings,WorkerAccess access,TaskService tasks,TaskOutbox outbox){this.settings=settings;this.access=access;this.tasks=tasks;this.outbox=outbox;}
  @Scheduled(fixedDelayString="${app.ai-maintenance-ms:500}",initialDelay=2500)
  public void tick(){
    if(!settings.maintenance||!access.enabled())return;
    try{tasks.maintain();outbox.repairMissingMessages();outbox.publish();}
    catch(Exception e){log.warn("AI reconciliation deferred reason={}",e.getClass().getSimpleName());}
  }
}
