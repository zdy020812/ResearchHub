package com.researchhub.research;

import com.researchhub.ai.*;
import com.researchhub.aitask.*;
import com.researchhub.aitask.Tasks.*;
import com.researchhub.common.ApiException;
import com.researchhub.gpu.GpuResources;
import com.researchhub.gpu.GpuTelemetry;
import com.researchhub.user.User;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 科研报告编排：冻结已授权来源，调用只读工具，提交可靠任务，本人确认后提供 Markdown 导出。 */
@Service
public class ReportService {

  public record Generate(
    String title,
    String kind,
    LocalDate from,
    LocalDate to,
    String requirements,
    List<Long> documentIds,
    List<String> experimentIds,
    boolean useGpu,
    boolean template,
    boolean externalConsent
  ) {}

  public record Edit(long revision, String body) {}

  public record Review(long revision) {}

  private final ExperimentService experiments;
  private final RagService rag;
  private final TaskService tasks;
  private final TaskRepository repository;
  private final AiWorkGateway gateway;
  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final GpuResources gpu;
  private final GpuTelemetry telemetry;
  private final String namespace;
  private final int contextBytes;

  public ReportService(
    ExperimentService experiments,
    RagService rag,
    TaskService tasks,
    TaskRepository repository,
    AiWorkGateway gateway,
    JdbcTemplate db,
    TransactionTemplate tx,
    GpuResources gpu,
    GpuTelemetry telemetry,
    @Value("${app.redis-prefix}") String namespace,
    @Value("${app.ai-context-max-bytes:196608}") int contextBytes
  ) {
    this.experiments = experiments;
    this.rag = rag;
    this.tasks = tasks;
    this.repository = repository;
    this.gateway = gateway;
    this.db = db;
    this.tx = tx;
    this.gpu = gpu;
    this.telemetry = telemetry;
    this.namespace = namespace;
    this.contextBytes = contextBytes;
  }

  private ApiException bad(String message) {
    return new ApiException(400, "BAD_REPORT", message);
  }

  private ApiException missing() {
    return new ApiException(404, "REPORT_NOT_FOUND", "报告不存在或无权访问");
  }

  private Map<String, Object> owned(User user, String id, boolean lock) {
    return db
      .queryForList(
        "SELECT * FROM research_report WHERE namespace=? AND owner_id=? AND task_id=?" +
          (lock ? " FOR UPDATE" : ""),
        namespace,
        user.id,
        id
      )
      .stream()
      .findFirst()
      .orElseThrow(this::missing);
  }

  private Task task(User user, String id) {
    Task t = repository.find(id, false);
    if (
      t == null || t.userId() != user.id || !t.taskType().equals("RESEARCH_REPORT")
    ) throw missing();
    gateway.readable(t);
    return t;
  }

  private String required(String value, int cap) {
    String clean = Objects.toString(value, "").strip();
    if (clean.isEmpty() || clean.length() > cap) throw bad("报告标题或正文长度无效");
    return clean;
  }

  public List<Map<String, Object>> list(User user) {
    return db.queryForList(
      "SELECT r.task_id,r.title,r.kind,r.revision,r.reviewed,r.updated_at,t.status,t.progress,t.error_code FROM research_report r JOIN ai_task t ON t.id=r.task_id WHERE r.namespace=? AND r.owner_id=? ORDER BY r.updated_at DESC,r.task_id DESC",
      namespace,
      user.id
    );
  }

  /** 固定工具输入集合，不允许模型自行指定其他用户 ID 或执行写入操作。 */
  public Submitted generate(User user, Generate input, String key, String request) {
    String title = required(input.title(), 160),
      requirements = Objects.toString(input.requirements(), "").strip();
    if (
      !Set.of("WEEKLY", "COMPARISON").contains(Objects.toString(input.kind(), "")) ||
      input.from() == null ||
      input.to() == null ||
      input.to().isBefore(input.from()) ||
      input.from().plusDays(366).isBefore(input.to()) ||
      requirements.length() > 2000
    ) throw bad("请选择报告类型及有效日期范围");
    List<Long> docs = input.documentIds() == null ? List.of() : input.documentIds();
    List<String> ids = input.experimentIds() == null ? List.of() : input.experimentIds();
    if (
      docs.size() > 10 ||
      ids.size() > 6 ||
      docs.stream().anyMatch(Objects::isNull) ||
      ids.stream().anyMatch(Objects::isNull) ||
      (docs.isEmpty() && ids.isEmpty())
    ) throw bad("至少选择一份来源，最多10篇论文与6个实验");
    if (input.kind().equals("COMPARISON") && ids.stream().distinct().count() < 2) throw bad(
      "对比报告至少选择两个实验，第一个作为基线"
    );
    if (!input.template() && !input.externalConsent()) throw bad(
      "请确认允许把所选论文、实验和工具结果发送给当前模型"
    );
    var snapshots = ids
      .stream()
      .distinct()
      .map(id -> experiments.detail(user, id, null))
      .toList();
    String question =
      (input.kind().equals("WEEKLY") ? "组会周报" : "实验对比报告") +
      "，标题：" +
      title +
      "，时间范围：" +
      input.from() +
      " 至 " +
      input.to() +
      "。要求：" +
      requirements;
    var work = new LinkedHashMap<>(
      rag.prepare(user, question, docs, input.externalConsent(), input.template())
    );
    if (!input.template() && !work.containsKey("chat")) throw bad(
      "管理员尚未启用对话模型，请选择模板模式"
    );
    // 模板可以使用本地索引证据；外部 Embedding 同样必须经过明确授权。
    work.put("mode", input.template() ? "TEMPLATE" : "REAL");
    work.put("reportTitle", title);
    work.put("reportKind", input.kind());
    work.put("from", input.from().toString());
    work.put("to", input.to().toString());
    var sources = new ArrayList<Map<String, Object>>();
    for (int i = 0; i < snapshots.size(); i++) {
      var s = snapshots.get(i);
      sources.add(
        Map.of(
          "code",
          "E" + (i + 1),
          "id",
          s.id(),
          "revision",
          s.revision(),
          "experiment",
          s.experiment()
        )
      );
    }
    work.put("experimentSources", sources);
    var comparison = ExperimentService.compareSnapshots(snapshots);
    work.put("comparison", comparison.get("rows"));
    var trace = new ArrayList<Map<String, Object>>();
    if (!docs.isEmpty()) trace.add(
      Map.of(
        "tool",
        "search_papers",
        "scope",
        docs,
        "summary",
        "任务执行时在所选已索引论文中检索，引用由Java再次核验"
      )
    );
    if (!sources.isEmpty()) trace.add(
      Map.of(
        "tool",
        "get_experiment_metrics",
        "scope",
        ids,
        "summary",
        "已冻结 " + sources.size() + " 份实验修订及指标"
      )
    );
    if (snapshots.size() > 1) trace.add(
      Map.of(
        "tool",
        "compare_experiments",
        "scope",
        ids,
        "summary",
        "由服务端计算数值差异与条件可比性"
      )
    );
    if (input.useGpu()) {
      var availability = new ArrayList<Map<String, Object>>();
      // 只取公开设备观测和本人的冲突窗口，不包含其他成员预约身份或进程信息。
      for (var row : telemetry.latest().stream().limit(20).toList()) {
        var item = new LinkedHashMap<String, Object>();
        for (String field : List.of(
          "id",
          "server_name",
          "source",
          "gpu_index",
          "model",
          "fresh",
          "observation",
          "collected_at"
        ))
          item.put(field, row.get(field));
        item.put("availability", gpu.availability(user, row.get("id").toString()));
        availability.add(item);
      }
      work.put("gpuSnapshot", availability);
      trace.add(
        Map.of(
          "tool",
          "get_gpu_availability",
          "scope",
          "当前设备与未来7天登记窗口",
          "summary",
          "已读取观测和计划，实际占用须现场核验"
        )
      );
    }
    work.put("tools", trace);
    var stable = new LinkedHashMap<String, Object>();
    stable.put("title", title);
    stable.put("kind", input.kind());
    stable.put("from", input.from().toString());
    stable.put("to", input.to().toString());
    stable.put("requirements", requirements);
    stable.put("documentIds", docs);
    stable.put("experimentIds", ids);
    stable.put("template", input.template());
    stable.put("useGpu", input.useGpu());
    stable.put("consent", input.externalConsent());
    work.put("request", stable);
    if (
      repository.encode(work).getBytes(StandardCharsets.UTF_8).length > contextBytes / 2
    ) throw bad("所选实验与工具快照过大，请减少来源范围");
    return tasks.submitWork(
      user,
      key,
      new Input(
        "科研报告：" + title.substring(0, Math.min(100, title.length())),
        question,
        "SUCCESS",
        1
      ),
      request,
      "RESEARCH_REPORT",
      work
    );
  }

  /** 每次打开报告都重新核对源资料权限；实验更新时保留旧修订并标记已变化。 */
  public Map<String, Object> detail(User user, String id) {
    var row = new LinkedHashMap<>(owned(user, id, false));
    Task t = task(user, id);
    var work = gateway.work(t);
    row.put("status", t.status());
    row.put("progress", t.progress());
    row.put("errorCode", t.errorCode());
    row.put("mode", work.get("mode"));
    row.put("from", work.get("from"));
    row.put("to", work.get("to"));
    row.put("documents", work.get("documents"));
    row.put("experiments", work.get("experimentSources"));
    row.put("tools", work.get("tools"));
    row.put("citations", gateway.citations(t));
    row.put("comparison", work.get("comparison"));
    row.put("gpuSnapshot", work.getOrDefault("gpuSnapshot", List.of()));
    var changed = new ArrayList<String>();
    for (var source : AiWorkGateway.maps(work.get("experimentSources"))) {
      var latest = experiments.detail(user, source.get("id").toString(), null);
      if (latest.revision() != AiWorkGateway.number(source.get("revision"))) changed.add(
        source.get("code").toString()
      );
    }
    row.put("changedExperiments", changed);
    return row;
  }

  private void ready(Task t, Map<String, Object> row, long expected) {
    if (!t.status().equals("SUCCEEDED") || row.get("body") == null) throw bad("报告尚未生成完成");
    if (((Number) row.get("revision")).longValue() != expected) throw new ApiException(
      409,
      "REPORT_CHANGED",
      "报告已修改，请刷新"
    );
  }

  /** 用户修改正文后重新进入待确认状态；引用编号只能指向本报告已绑定的来源。 */
  private void verifyReferences(Task task, String body) {
    Set<String> allowed = new HashSet<>();
    gateway.citations(task).forEach(c -> allowed.add(c.get("code").toString()));
    AiWorkGateway.maps(gateway.work(task).get("experimentSources")).forEach(c ->
      allowed.add(c.get("code").toString())
    );
    var matcher = Pattern.compile("\\[([CE]\\d+)\\]").matcher(body);
    while (matcher.find())
      if (!allowed.contains(matcher.group(1))) throw bad(
        "报告包含不存在的引用：" + matcher.group(1)
      );
  }

  /** 正文编辑只影响报告草稿，不修改任何实验或论文来源。 */
  public Map<String, Object> edit(User user, String id, Edit input) {
    String body = required(input.body(), 200000);
    tx.executeWithoutResult(ignored -> {
      var row = owned(user, id, true);
      Task t = task(user, id);
      ready(t, row, input.revision());
      verifyReferences(t, body);
      db.update(
        "UPDATE research_report SET body=?,reviewed=FALSE,revision=revision+1,updated_at=UTC_TIMESTAMP(6) WHERE task_id=?",
        body,
        id
      );
    });
    return detail(user, id);
  }

  /** 本人确认绑定当前修订号，之后再次编辑会自动回到待确认状态。 */
  public Map<String, Object> review(User user, String id, Review input) {
    tx.executeWithoutResult(ignored -> {
      var row = owned(user, id, true);
      Task t = task(user, id);
      ready(t, row, input.revision());
      verifyReferences(t, row.get("body").toString());
      db.update(
        "UPDATE research_report SET reviewed=TRUE,revision=revision+1,updated_at=UTC_TIMESTAMP(6) WHERE task_id=?",
        id
      );
    });
    return detail(user, id);
  }

  /** 导出时再次校验来源权限和确认版本，来源清单使用服务器绑定的编号与定位信息。 */
  public Map<String, String> export(User user, String id) {
    var report = detail(user, id);
    if (!Boolean.TRUE.equals(report.get("reviewed"))) throw bad("请先核对并确认报告");
    StringBuilder markdown = new StringBuilder(
      "# " +
        report.get("title") +
        "\n\n时间范围：" +
        report.get("from") +
        " 至 " +
        report.get("to") +
        "\n\n生成方式：" +
        report.get("mode") +
        "\n\n"
    )
      .append(report.get("body"))
      .append("\n\n## 来源清单\n\n");
    for (var c : AiWorkGateway.maps(report.get("citations")))
      markdown
        .append("- [")
        .append(c.get("code"))
        .append("] ")
        .append(c.get("title"))
        .append(" · 文档 ")
        .append(c.get("documentId"))
        .append(" · 修订 ")
        .append(c.get("revision"))
        .append(" · ")
        .append(c.get("page") == null ? c.get("section") : "第 " + c.get("page") + " 页")
        .append("\n");
    for (var e : AiWorkGateway.maps(report.get("experiments")))
      markdown
        .append("- [")
        .append(e.get("code"))
        .append("] ")
        .append(AiWorkGateway.map(e.get("experiment")).get("title"))
        .append(" · 实验 ")
        .append(e.get("id"))
        .append(" · 修订 ")
        .append(e.get("revision"))
        .append("\n");
    markdown.append("\n## 只读工具记录\n\n");
    for (var tool : AiWorkGateway.maps(report.get("tools"))) {
      markdown
        .append("- ")
        .append(tool.get("tool"))
        .append(" · ")
        .append(tool.get("summary"))
        .append("\n");
    }
    if (
      !AiWorkGateway.maps(report.get("experiments")).isEmpty() &&
      report.get("changedExperiments") instanceof List<?> changed &&
      !changed.isEmpty()
    ) {
      markdown
        .append("\n实验 ")
        .append(changed)
        .append(" 已有新修订，本报告采用上方所列历史版本。\n");
    }
    return Map.of("markdown", markdown.toString());
  }
}
