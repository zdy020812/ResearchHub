package com.researchhub.ai;

import com.researchhub.aitask.*;
import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import com.researchhub.document.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import static com.researchhub.ai.AiWorkGateway.*;
import static com.researchhub.aitask.Tasks.*;

@RestController @Validated
public class RagController {
  public record IndexRequest(boolean externalConsent){}
  public record Run(@Min(1)long runVersion,@NotBlank String leaseToken){}
  public record Evidence(@Min(1)long runVersion,@NotBlank String leaseToken,@Size(max=64)List<@Size(max=36)String> chunks){}
  private final RagService rag;private final AuthService auth;private final TaskRepository tasks;private final TaskRuntime runtime;
  private final AiWorkGateway gateway;private final DocumentRepository documents;private final DocumentStorage files;
  private final org.springframework.data.redis.core.StringRedisTemplate redis;
  private final org.springframework.data.redis.core.script.DefaultRedisScript<Long> rate=new org.springframework.data.redis.core.script.DefaultRedisScript<>();
  {rate.setLocation(new org.springframework.core.io.ClassPathResource("redis/model_rate.lua"));rate.setResultType(Long.class);}
  public RagController(RagService rag,AuthService auth,TaskRepository tasks,TaskRuntime runtime,AiWorkGateway gateway,DocumentRepository documents,DocumentStorage files,org.springframework.data.redis.core.StringRedisTemplate redis){this.rag=rag;this.auth=auth;this.tasks=tasks;this.runtime=runtime;this.gateway=gateway;this.documents=documents;this.files=files;this.redis=redis;}
  private String rid(HttpServletRequest r){return String.valueOf(r.getAttribute("requestId"));}
  @GetMapping("/api/ai/settings") public Map<String,Object> settings(HttpServletRequest r){return rag.settings(auth.current(r));}
  @GetMapping("/api/ai/documents") public List<Map<String,Object>> documents(HttpServletRequest r,@RequestParam(defaultValue="private")String scope){return rag.documents(auth.current(r),scope);}
  @PostMapping("/api/documents/{id}/index") public ResponseEntity<Submitted> index(HttpServletRequest r,@PathVariable long id,@RequestHeader("Idempotency-Key")String key,@RequestBody IndexRequest body){var result=rag.index(auth.current(r),id,key,body.externalConsent(),rid(r));return ResponseEntity.status(result.replayed()?200:202).body(result);}
  @PostMapping("/api/ai/analyze") public ResponseEntity<Submitted> analyze(HttpServletRequest r,@RequestHeader("Idempotency-Key")String key,@Valid @RequestBody RagService.Analyze body){var result=rag.analyze(auth.current(r),key,body,rid(r));return ResponseEntity.status(result.replayed()?200:202).body(result);}
  @GetMapping("/api/chat/conversations") public List<Map<String,Object>> conversations(HttpServletRequest r){return rag.conversations(auth.current(r));}
  @PostMapping("/api/chat/conversations") public Map<String,String> create(HttpServletRequest r){return Map.of("id",rag.createConversation(auth.current(r)));}
  @GetMapping("/api/chat/conversations/{id}") public Map<String,Object> detail(HttpServletRequest r,@PathVariable String id){return rag.conversationDetail(auth.current(r),id);}
  @DeleteMapping("/api/chat/conversations/{id}") public Map<String,Boolean> delete(HttpServletRequest r,@PathVariable String id){rag.deleteConversation(auth.current(r),id);return Map.of("ok",true);}
  @PostMapping("/api/chat/messages") public ResponseEntity<Submitted> ask(HttpServletRequest r,@RequestHeader("Idempotency-Key")String key,@Valid @RequestBody RagService.Ask body){var result=rag.ask(auth.current(r),key,body,rid(r));return ResponseEntity.status(result.replayed()?200:202).body(result);}
  private Task run(String id,long version,String token){
    Task task=tasks.find(id,true);
    if(task==null)throw new ApiException(404,"TASK_NOT_FOUND","任务不存在");
    if(!task.status().equals("RUNNING")||task.runVersion()!=version||!Objects.equals(token,task.leaseToken())||task.leaseUntil()==null||!task.leaseUntil().isAfter(tasks.now()))throw new ApiException(409,"STALE_TASK_RUN","任务运行租约已失效");
    gateway.readable(task);return task;
  }
  @PostMapping("/internal/ai/tasks/{id}/evidence") public List<Map<String,Object>> evidence(@PathVariable String id,@Valid @RequestBody Evidence body){return runtime.locked(()->gateway.evidence(run(id,body.runVersion(),body.leaseToken()),body.chunks()==null?List.of():body.chunks()));}
  @PostMapping("/internal/ai/tasks/{id}/model-call") public Map<String,Boolean> reserve(@PathVariable String id,@Valid @RequestBody Run body){return runtime.locked(()->{
    Task task=run(id,body.runVersion(),body.leaseToken());
    // 请求频率与日任务次数、Token 预算分开：每用户每分钟 5 次，平台每分钟 30 次。
    String bucket=Long.toString(System.currentTimeMillis()/60000);String[] keys={runtime.prefix+"rate:model:user:"+task.userId()+":"+bucket,runtime.prefix+"rate:model:global:"+bucket};int[] limits={5,30};
    Long allowed=redis.execute(rate,List.of(keys),Integer.toString(limits[0]),Integer.toString(limits[1]));if(allowed==null||allowed<0)throw runtime.unavailable();if(allowed==0)throw new ApiException(429,"MODEL_RATE_LIMIT","模型请求过于频繁，请稍后重试");
    gateway.reserveModel(task);return Map.of("allowed",true);
  });}
  @GetMapping("/internal/ai/tasks/{id}/documents/{documentId}") public ResponseEntity<Resource> file(@PathVariable String id,@PathVariable long documentId,@RequestHeader("X-Task-Version")long version,@RequestHeader("X-Task-Lease")String token){
    var file=runtime.locked(()->{Task task=run(id,version,token);var work=gateway.work(task);if(!task.taskType().equals("INDEX_DOCUMENT")||number(map(work.get("document")).get("id"))!=documentId)throw new ApiException(404,"DOCUMENT_NOT_FOUND","文档不可访问");return documents.file(documentId);});
    return ResponseEntity.ok().contentLength(file.sizeBytes()).body(files.resource(file.objectKey()));
  }
}
