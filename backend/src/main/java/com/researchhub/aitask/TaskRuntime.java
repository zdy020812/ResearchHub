package com.researchhub.aitask;

import static com.researchhub.aitask.Tasks.*;
import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.*;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.*;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class TaskRuntime {
  private final JdbcTemplate jdbc;
  private final StringRedisTemplate redis;
  private final TaskRepository repo;
  private final TaskSettings settings;
  private final TransactionTemplate tx;
  public final String prefix;
  private final DefaultRedisScript<List> reserve=script("reserve_ai_task",List.class);
  private final DefaultRedisScript<Long> lease=script("ai_lease",Long.class);
  private final DefaultRedisScript<Long> group=new DefaultRedisScript<>("local t=redis.call('TYPE',KEYS[1]).ok;if t~='none' and t~='stream' then return -1 end;local r=redis.pcall('XGROUP','CREATE',KEYS[1],ARGV[1],'0','MKSTREAM');if r.err and not string.find(r.err,'BUSYGROUP') then return -1 end;return 1",Long.class);
  public TaskRuntime(JdbcTemplate jdbc,StringRedisTemplate redis,TaskRepository repo,TaskSettings settings,
      PlatformTransactionManager manager,@Value("${app.redis-prefix}")String prefix){
    this.jdbc=jdbc;this.redis=redis;this.repo=repo;this.settings=settings;this.prefix=prefix;
    if(prefix.length()>140)throw new IllegalArgumentException("AI namespace too long");
    tx=new TransactionTemplate(manager);tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }
  static <T> DefaultRedisScript<T> script(String file,Class<T> type){var s=new DefaultRedisScript<T>();s.setLocation(new ClassPathResource("redis/"+file+".lua"));s.setResultType(type);return s;}
  public <T>T transaction(Supplier<T> work){return tx.execute(status->work.get());}
  public String stream(){return prefix+"stream:ai:tasks";}
  public String events(String id){return prefix+"stream:ai:events:"+id;}
  public String quotaKey(long user,LocalDate day){return quotaKey(user,day,"DAILY_TASK");}
  public String quotaKey(long user,LocalDate day,String type){return prefix+(type.equals("CHAT_TURN")?"ai:chat:quota:":"ai:quota:")+user+":"+day;}
  public String quotaType(Task task){return task.taskType().equals("RAG_ANSWER")?"CHAT_TURN":"DAILY_TASK";}
  public String reservation(String id){return prefix+"ai:reserve:"+id;}
  public String idemKey(long user,String key){return prefix+"ai:idem:"+user+":"+AuthService.hash(key);}
  public LocalDate day(){return LocalDate.ofInstant(repo.now(),settings.zone);}
  public long quotaTtl(LocalDate day){return Math.max(1,Duration.between(repo.now(),day.plusDays(8).atStartOfDay(settings.zone).toInstant()).getSeconds());}
  public <T>T locked(Supplier<T> work){return transaction(()->{
    // 共享 SQL 行锁仅串行化短的跨存储确认/恢复窗口，不能用 JVM 锁或 Redis 锁替代。
    // UPSERT 直接申请排他锁，避免 INSERT IGNORE 的共享锁再升级在并发下形成死锁。
    jdbc.update("INSERT INTO ai_runtime(namespace,epoch) VALUES(?,?) ON DUPLICATE KEY UPDATE namespace=VALUES(namespace)",prefix,UUID.randomUUID().toString());
    String epoch=jdbc.queryForObject("SELECT epoch FROM ai_runtime WHERE namespace=? FOR UPDATE",String.class,prefix);
    ensureReady(epoch);
    return work.get();
  });}
  private void ensureReady(String epoch){
    String marker=redis.opsForValue().get(prefix+"ai:epoch");
    String type=redis.type(stream()).code();
    if(!List.of("none","stream").contains(type))throw unavailable();
    if(epoch.equals(marker)&&type.equals("stream"))return;
    // 恢复期间其他实例在同一 SQL 栅栏外等待；最后才写 ready epoch，失败绝不开放满额。
    String next=UUID.randomUUID().toString();
    redis.opsForValue().set(prefix+"ai:epoch","RECOVERING");
    Long created=redis.execute(group,List.of(stream()),prefix+"ai-workers");
    if(!Long.valueOf(1).equals(created))throw unavailable();
    var days=jdbc.queryForList("SELECT DISTINCT user_id,quota_day FROM ai_task WHERE queue_namespace=? AND quota_day>=?",prefix,day().minusDays(7));
    for(var row:days){long user=((Number)row.get("user_id")).longValue();LocalDate day=LocalDate.parse(row.get("quota_day").toString());syncQuota(user,day);syncQuota(user,day,"CHAT_TURN");}
    repairLeases();
    for(Task task:repo.matching("status='QUEUED'")){
      jdbc.update("UPDATE ai_task SET dispatch_version=dispatch_version+1,last_message_id=NULL,updated_at=? WHERE id=?",repo.ts(repo.now()),task.id());
      repo.enqueue(repo.find(task.id(),false));
    }
    jdbc.update("UPDATE ai_runtime SET epoch=?,recovery_count=recovery_count+1,recovered_at=? WHERE namespace=?",next,repo.ts(repo.now()),prefix);
    redis.opsForValue().set(prefix+"ai:epoch",next);
  }
  public int reserved(long user,LocalDate day){return reserved(user,day,"DAILY_TASK");}
  public int reserved(long user,LocalDate day,String type){
    var ids=jdbc.query("SELECT id FROM ai_task WHERE queue_namespace=? AND user_id=? AND quota_day=? AND status='CREATED' AND (task_type='RAG_ANSWER')=?",(r,n)->r.getString(1),prefix,user,day,type.equals("CHAT_TURN"));
    if(ids.isEmpty())return 0;
    var markers=redis.opsForValue().multiGet(ids.stream().map(this::reservation).toList());
    int count=0;for(int i=0;markers!=null&&i<ids.size();i++)if(ids.get(i).equals(markers.get(i)))count++;
    return count;
  }
  public int syncQuota(long user,LocalDate day){return syncQuota(user,day,"DAILY_TASK");}
  public int syncQuota(long user,LocalDate day,String type){
    int limit=type.equals("CHAT_TURN")?settings.dailyChatLimit:repo.dayLimit(user,day,settings.dailyLimit,false);
    int remaining=Math.max(0,limit-repo.used(user,day,type)-reserved(user,day,type));
    String key=quotaKey(user,day,type),keyType=redis.type(key).code();
    if(!List.of("none","string").contains(keyType))throw unavailable();
    if(!Integer.toString(remaining).equals(redis.opsForValue().get(key)))redis.opsForValue().set(key,Integer.toString(remaining),Duration.ofSeconds(quotaTtl(day)));
    return remaining;
  }
  public String reserve(Task task){
    syncQuota(task.userId(),task.quotaDay(),quotaType(task));
    List<?> result=redis.execute(reserve,List.of(quotaKey(task.userId(),task.quotaDay(),quotaType(task)),reservation(task.id()),idemKey(task.userId(),task.idempotencyKey())),task.id(),Long.toString(quotaTtl(task.quotaDay())));
    return result==null?"UNAVAILABLE":String.valueOf(result.get(0));
  }
  private void clearPattern(String pattern){
    try(var cursor=redis.scan(ScanOptions.scanOptions().match(pattern).count(200).build())){
      var keys=new ArrayList<String>();cursor.forEachRemaining(keys::add);if(!keys.isEmpty())redis.delete(keys);
    }
  }
  public void repairLeases(){
    // 只重建 AI 租约镜像，绝不扫描/清理会话、文档缓存或其他项目 Key。
    clearPattern(prefix+"ai:running*");clearPattern(prefix+"ai:lease:*");
    for(Task task:repo.matching("status IN ('RUNNING','CANCEL_REQUESTED') AND lease_until>?",repo.ts(repo.now()))){
      if(task.leaseToken()==null)continue;
      long left=Duration.between(repo.now(),task.leaseUntil()).toMillis();if(left<=0)continue;
      redis.opsForValue().set(prefix+"ai:lease:"+task.id(),task.leaseToken(),Duration.ofMillis(left));
      redis.opsForZSet().add(prefix+"ai:running",task.id(),task.leaseUntil().toEpochMilli());
      redis.opsForZSet().add(prefix+"ai:running:"+task.userId(),task.id(),task.leaseUntil().toEpochMilli());
    }
  }
  public boolean lease(String mode,Task task,String token,Instant until){
    Long result=redis.execute(lease,List.of(prefix+"ai:running",prefix+"ai:running:"+task.userId(),prefix+"ai:lease:"+task.id()),mode,task.id(),token,Long.toString(repo.now().toEpochMilli()),Long.toString(until.toEpochMilli()),Long.toString(settings.leaseSeconds*1000L),Integer.toString(settings.globalConcurrency),Integer.toString(repo.concurrency(task.userId(),settings.userConcurrency)));
    if(result==null||result<0)throw unavailable();return result==1;
  }
  public ApiException unavailable(){return new ApiException(503,"AI_RUNTIME_UNAVAILABLE","调度状态正在核对，请稍后重试；已保存的任务不会丢失");}
  public int workerCount(){int count=0;try(var cursor=redis.scan(ScanOptions.scanOptions().match(prefix+"ai:worker:live:*").count(100).build())){while(cursor.hasNext()){cursor.next();count++;}}return count;}
}
