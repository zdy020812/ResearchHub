package com.researchhub.aitask;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class TaskDiagnostics {
  private final TaskRuntime runtime;private final TaskSettings settings;private final TaskRepository repo;private final JdbcTemplate jdbc;
  public TaskDiagnostics(TaskRuntime runtime,TaskSettings settings,TaskRepository repo,JdbcTemplate jdbc){this.runtime=runtime;this.settings=settings;this.repo=repo;this.jdbc=jdbc;}
  public Map<String,Object> snapshot(){
    try{return runtime.locked(()->{
      Map<String,Object> result=new LinkedHashMap<>();result.put("ready",true);result.put("globalLimit",settings.globalConcurrency);result.put("userDefaultLimit",settings.userConcurrency);
      result.put("running",jdbc.queryForObject("SELECT COUNT(*) FROM ai_task WHERE queue_namespace=? AND status IN ('RUNNING','CANCEL_REQUESTED') AND lease_until>?",Integer.class,repo.namespace(),repo.ts(repo.now())));
      result.put("queued",count("status='QUEUED'"));result.put("waiting",count("status='RETRY_WAIT'"));result.put("confirming",count("status='CREATED'"));
      result.put("outboxPending",jdbc.queryForObject("SELECT COUNT(*) FROM ai_outbox WHERE namespace=? AND status='PENDING'",Long.class,repo.namespace()));
      result.put("deadMessages",jdbc.queryForObject("SELECT COUNT(*) FROM ai_dead_message WHERE namespace=?",Long.class,repo.namespace()));
      result.put("recoveries",jdbc.queryForObject("SELECT recovery_count FROM ai_runtime WHERE namespace=?",Long.class,repo.namespace()));result.put("workers",runtime.workerCount());return result;
    });}catch(Exception e){return Map.of("ready",false,"globalLimit",settings.globalConcurrency,"userDefaultLimit",settings.userConcurrency);}
  }
  private long count(String where){return jdbc.queryForObject("SELECT COUNT(*) FROM ai_task WHERE queue_namespace=? AND "+where,Long.class,repo.namespace());}
  public Map<String,Object> protocol(){return Map.of("protocol",4,"leaseSeconds",settings.leaseSeconds);}
  public Map<String,Object> users(String search,int page,int size){
    String filter="%"+search+"%";
    long total=jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE email LIKE ? OR nickname LIKE ?",Long.class,filter,filter);
    var rows=jdbc.query("SELECT u.id,u.email,u.nickname,u.status,COALESCE(d.daily_limit,q.daily_limit,?) daily_limit,COALESCE(q.concurrency_limit,?) concurrency_limit,(SELECT COALESCE(SUM(l.amount),0) FROM quota_ledger l WHERE l.user_id=u.id AND l.day=? AND l.quota_type='DAILY_TASK' AND l.operation='DEBIT') used FROM app_user u LEFT JOIN ai_user_quota q ON q.user_id=u.id LEFT JOIN ai_quota_day d ON d.user_id=u.id AND d.quota_day=? WHERE u.email LIKE ? OR u.nickname LIKE ? ORDER BY u.id LIMIT ? OFFSET ?",(r,n)->Map.<String,Object>of("userId",r.getLong("id"),"email",r.getString("email"),"owner",r.getString("nickname").isBlank()?r.getString("email"):r.getString("nickname"),"enabled",r.getInt("status")==1,"dailyLimit",r.getInt("daily_limit"),"concurrencyLimit",r.getInt("concurrency_limit"),"used",r.getInt("used")),settings.dailyLimit,settings.userConcurrency,runtime.day(),runtime.day(),filter,filter,size,(long)(page-1)*size);
    return Map.of("items",rows,"total",total,"page",page,"size",size);
  }
}
