package com.researchhub.research;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import com.researchhub.document.DocumentService;
import com.researchhub.user.User;
import java.time.Instant;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 实验记录的事实层。每次修改保存完整、不可变的修订快照，报告可追溯到当时的配置和指标。 */
@Service
public class ExperimentService {

  /** 单个数值点，名称、单位和方向定义指标含义，axis/step 定义横轴。 */
  public record Metric(
    String name,
    String unit,
    String direction,
    String axis,
    Long step,
    Double value
  ) {}

  /** 一次完整实验输入。配置使用 JSON 对象，以允许研究者自由增加超参数。 */
  public record Draft(
    String title,
    String objective,
    String dataset,
    String datasetVersion,
    String model,
    String codeVersion,
    String seed,
    String protocol,
    Map<String, Object> config,
    String status,
    Instant startedAt,
    Instant finishedAt,
    String logs,
    String notes,
    List<Long> documentIds,
    String reservationId,
    List<Long> postIds,
    List<Metric> metrics
  ) {}

  public record Edit(long revision, Draft experiment) {}

  public record ImportMetrics(long revision, List<Metric> metrics) {}

  public record Snapshot(String id, long revision, Draft experiment) {}

  private final JdbcTemplate db;
  private final TransactionTemplate tx;
  private final ObjectMapper json;
  private final DocumentService documents;
  private final String namespace;

  public ExperimentService(
    JdbcTemplate db,
    TransactionTemplate tx,
    ObjectMapper json,
    DocumentService documents,
    @Value("${app.redis-prefix}") String namespace
  ) {
    this.db = db;
    this.tx = tx;
    this.json = json;
    this.documents = documents;
    this.namespace = namespace;
  }

  private ApiException bad(String message) {
    return new ApiException(400, "BAD_EXPERIMENT", message);
  }

  private ApiException missing() {
    return new ApiException(404, "EXPERIMENT_NOT_FOUND", "实验不存在或无权访问");
  }

  private ApiException changed() {
    return new ApiException(409, "EXPERIMENT_CHANGED", "实验已修改，请刷新后继续");
  }

  private String text(String value, int max) {
    String result = Objects.toString(value, "").strip();
    if (result.length() > max) throw bad("字段文字超过允许长度 " + max);
    return result;
  }

  private String encode(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (Exception e) {
      throw bad("数据无法转换为 JSON");
    }
  }

  private Draft decode(Object value) {
    try {
      return json.readValue(value.toString(), Draft.class);
    } catch (Exception e) {
      throw new IllegalStateException("Invalid experiment snapshot", e);
    }
  }

  /** 一个指标序列的名称、单位、方向和横轴含义必须稳定；最终指标使用 FINAL 且 step 为空。 */
  private List<Metric> normalizeMetrics(List<Metric> input) {
    if (input == null) return List.of();
    if (input.size() > 4000) throw bad("一次最多处理 4000 个指标数据点");
    Map<String, Metric> points = new LinkedHashMap<>();
    Map<String, Metric> series = new HashMap<>();
    for (Metric m : input) {
      if (m == null) throw bad("指标不能为空");
      String name = text(m.name(), 80),
        unit = text(m.unit(), 24),
        direction = text(m.direction(), 10),
        axis = text(m.axis(), 10);
      if (
        name.isEmpty() ||
        !Set.of("HIGHER", "LOWER", "NEUTRAL").contains(direction) ||
        !Set.of("FINAL", "STEP", "EPOCH").contains(axis) ||
        m.value() == null ||
        !Double.isFinite(m.value()) ||
        Math.abs(m.value()) > 1e100 ||
        (axis.equals("FINAL")
          ? m.step() != null
          : m.step() == null || m.step() < 0 || m.step() > 1_000_000_000L)
      ) throw bad("指标名称、单位、方向、横轴或数值无效");
      Metric normalized = new Metric(name, unit, direction, axis, m.step(), m.value());
      Metric oldSeries = series.putIfAbsent(name, normalized);
      if (
        oldSeries != null &&
        (!oldSeries.unit().equals(unit) || !oldSeries.direction().equals(direction))
      ) throw bad("同名指标必须使用相同单位与优劣方向：" + name);
      String key = encode(Arrays.asList(name, axis, m.step()));
      Metric old = points.putIfAbsent(key, normalized);
      if (old != null && !old.equals(normalized)) throw bad("同一指标坐标存在不同数值：" + name);
    }
    if (points.size() > 2000) throw bad("每份实验最多 2000 个不同指标数据点");
    return points
      .values()
      .stream()
      .sorted(
        Comparator.comparing(Metric::name)
          .thenComparing(Metric::axis)
          .thenComparing(Metric::step, Comparator.nullsFirst(Long::compareTo))
      )
      .toList();
  }

  /** 所有关联资源由当前用户的权限决定；只保存标识，不复制其他人的私人资料。 */
  private Draft validate(User user, Draft d) {
    if (d == null) throw bad("请填写实验记录");
    String title = text(d.title(), 160),
      status = text(d.status(), 16);
    if (
      title.isEmpty() ||
      !Set.of("PLANNED", "RUNNING", "COMPLETED", "FAILED", "CANCELLED").contains(status)
    ) throw bad("请填写实验标题与状态");
    if (
      d.finishedAt() != null && (d.startedAt() == null || d.finishedAt().isBefore(d.startedAt()))
    ) throw bad("结束时间不能早于开始时间");
    var config = d.config() == null ? Map.<String, Object>of() : d.config();
    if (encode(config).length() > 24000) throw bad("参数配置过长");
    var docs = ids(d.documentIds());
    var posts = ids(d.postIds());
    for (long id : docs) documents.detail(user, id);
    for (long id : posts)
      if (
        db.queryForObject(
          "SELECT COUNT(*) FROM community_post p JOIN app_user u ON u.id=p.author_id WHERE p.namespace=? AND p.id=? AND p.deleted=FALSE AND (p.author_id=? OR (p.visibility='PUBLIC' AND p.hidden=FALSE AND u.status=1))",
          Integer.class,
          namespace,
          id,
          user.id
        ) != 1
      ) throw bad("关联笔记不可访问");
    String booking = text(d.reservationId(), 36);
    if (
      !booking.isEmpty() &&
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_reservation WHERE namespace=? AND id=? AND user_id=?",
        Integer.class,
        namespace,
        booking,
        user.id
      ) != 1
    ) throw bad("只能关联自己的预约");
    return new Draft(
      title,
      text(d.objective(), 4000),
      text(d.dataset(), 200),
      text(d.datasetVersion(), 120),
      text(d.model(), 200),
      text(d.codeVersion(), 160),
      text(d.seed(), 80),
      text(d.protocol(), 1000),
      config,
      status,
      d.startedAt(),
      d.finishedAt(),
      text(d.logs(), 16000),
      text(d.notes(), 8000),
      docs,
      booking,
      posts,
      normalizeMetrics(d.metrics())
    );
  }

  private List<Long> ids(List<Long> values) {
    if (values == null) return List.of();
    if (values.size() > 20 || values.stream().anyMatch(v -> v == null || v <= 0)) throw bad(
      "关联资源最多20项且标识必须有效"
    );
    return values.stream().distinct().sorted().toList();
  }

  private Map<String, Object> owned(User user, String id, boolean lock) {
    return db
      .queryForList(
        "SELECT * FROM research_experiment WHERE namespace=? AND owner_id=? AND id=? AND deleted=FALSE" +
          (lock ? " FOR UPDATE" : ""),
        namespace,
        user.id,
        id
      )
      .stream()
      .findFirst()
      .orElseThrow(this::missing);
  }

  private long revision(Map<String, Object> row) {
    return ((Number) row.get("revision")).longValue();
  }

  private Snapshot snapshot(String id, long revision) {
    var rows = db.queryForList(
      "SELECT snapshot FROM research_experiment_revision WHERE experiment_id=? AND revision=?",
      id,
      revision
    );
    if (rows.isEmpty()) throw missing();
    return new Snapshot(id, revision, decode(rows.get(0).get("snapshot")));
  }

  /** 历史版本通过本人记录授权后读取，已删除的实验无法继续访问。 */
  public Snapshot detail(User user, String id, Long requested) {
    var row = owned(user, id, false);
    return snapshot(id, requested == null ? revision(row) : requested);
  }

  public List<Map<String, Object>> list(User user) {
    return db.queryForList(
      "SELECT id,title,status,revision,created_at,updated_at FROM research_experiment WHERE namespace=? AND owner_id=? AND deleted=FALSE ORDER BY updated_at DESC,id DESC",
      namespace,
      user.id
    );
  }

  public List<Map<String, Object>> history(User user, String id) {
    owned(user, id, false);
    return db.queryForList(
      "SELECT revision,created_at FROM research_experiment_revision WHERE experiment_id=? ORDER BY revision DESC",
      id
    );
  }

  /** 锁定成员行使同一成员的创建请求串行化；同一个键只能对应同一份实验输入。 */
  public Snapshot create(User user, Draft draft, String key) {
    if (key == null || !key.matches("[A-Za-z0-9_-]{8,80}")) throw bad("缺少有效的请求标识");
    Draft d = validate(user, draft);
    String hash = AuthService.hash(encode(d));
    return tx.execute(ignored -> {
      if (
        db
          .queryForList("SELECT id FROM app_user WHERE id=? AND status=1 FOR UPDATE", user.id)
          .isEmpty()
      ) throw missing();
      var old = db.queryForList(
        "SELECT * FROM research_experiment WHERE namespace=? AND owner_id=? AND idempotency_key=?",
        namespace,
        user.id,
        key
      );
      if (!old.isEmpty()) {
        var row = old.get(0);
        if (!hash.equals(row.get("request_hash"))) throw new ApiException(
          409,
          "IDEMPOTENCY_CONFLICT",
          "同一请求标识对应不同实验"
        );
        if (Boolean.TRUE.equals(row.get("deleted"))) throw missing();
        return snapshot(row.get("id").toString(), 1);
      }
      String id = UUID.randomUUID().toString();
      db.update(
        "INSERT INTO research_experiment(id,namespace,owner_id,title,status,idempotency_key,request_hash) VALUES(?,?,?,?,?,?,?)",
        id,
        namespace,
        user.id,
        d.title(),
        d.status(),
        key,
        hash
      );
      db.update(
        "INSERT INTO research_experiment_revision(experiment_id,revision,snapshot) VALUES(?,1,?)",
        id,
        encode(d)
      );
      return new Snapshot(id, 1, d);
    });
  }

  /** 主表维护当前修订号，快照表只追加；两项写入属于同一事务。 */
  private Snapshot write(String id, long prior, Draft d) {
    long next = prior + 1;
    db.update(
      "INSERT INTO research_experiment_revision(experiment_id,revision,snapshot) VALUES(?,?,?)",
      id,
      next,
      encode(d)
    );
    db.update(
      "UPDATE research_experiment SET title=?,status=?,revision=?,updated_at=UTC_TIMESTAMP(6) WHERE id=?",
      d.title(),
      d.status(),
      next,
      id
    );
    return new Snapshot(id, next, d);
  }

  /** 乐观版本号防止两个编辑页面相互覆盖，事务内行锁串行化写入。 */
  public Snapshot edit(User user, String id, Edit edit) {
    Draft d = validate(user, edit.experiment());
    return tx.execute(ignored -> {
      long prior = revision(owned(user, id, true));
      if (prior != edit.revision()) throw changed();
      return write(id, prior, d);
    });
  }

  /** 追加指标整批校验，同一坐标同值视为重复，异值拒绝，避免部分导入。 */
  public Snapshot append(User user, String id, ImportMetrics input) {
    return tx.execute(ignored -> {
      long prior = revision(owned(user, id, true));
      if (prior != input.revision()) throw changed();
      Draft d = snapshot(id, prior).experiment();
      var all = new ArrayList<>(d.metrics());
      all.addAll(normalizeMetrics(input.metrics()));
      var metrics = normalizeMetrics(all);
      if (metrics.equals(d.metrics())) return new Snapshot(id, prior, d);
      return write(
        id,
        prior,
        new Draft(
          d.title(),
          d.objective(),
          d.dataset(),
          d.datasetVersion(),
          d.model(),
          d.codeVersion(),
          d.seed(),
          d.protocol(),
          d.config(),
          d.status(),
          d.startedAt(),
          d.finishedAt(),
          d.logs(),
          d.notes(),
          d.documentIds(),
          d.reservationId(),
          d.postIds(),
          metrics
        )
      );
    });
  }

  /** 软删除使报告立即失去访问权限，同时保留数据库修订历史。 */
  public void delete(User user, String id, long expected) {
    tx.executeWithoutResult(ignored -> {
      if (revision(owned(user, id, true)) != expected) throw changed();
      db.update(
        "UPDATE research_experiment SET deleted=TRUE,updated_at=UTC_TIMESTAMP(6) WHERE id=?",
        id
      );
    });
  }

  public Draft preview(User user, Draft draft) {
    return validate(user, draft);
  }

  public List<Metric> previewMetrics(User user, String id, ImportMetrics input) {
    var d = detail(user, id, null);
    if (d.revision() != input.revision()) throw changed();
    var all = new ArrayList<>(d.experiment().metrics());
    all.addAll(normalizeMetrics(input.metrics()));
    return normalizeMetrics(all);
  }

  /** 返回由服务器计算的同口径对比：优先最终数据，否则按同名序列最后一个坐标比较。 */
  public Map<String, Object> compare(User user, List<String> ids) {
    if (
      ids == null || ids.size() < 2 || ids.size() > 6 || new HashSet<>(ids).size() != ids.size()
    ) throw bad("请选择2至6个不同实验");
    return compareSnapshots(
      ids
        .stream()
        .map(id -> detail(user, id, null))
        .toList()
    );
  }

  public static Map<String, Object> compareSnapshots(List<Snapshot> experiments) {
    if (experiments.size() < 2) return Map.of("rows", List.of());
    Draft base = experiments.get(0).experiment();
    var rows = new ArrayList<Map<String, Object>>();
    for (int i = 1; i < experiments.size(); i++) {
      Draft other = experiments.get(i).experiment();
      boolean conditions =
        !base.dataset().isBlank() &&
        !base.datasetVersion().isBlank() &&
        !base.protocol().isBlank() &&
        base.dataset().equals(other.dataset()) &&
        base.datasetVersion().equals(other.datasetVersion()) &&
        base.protocol().equals(other.protocol());
      var names = new TreeSet<String>();
      base.metrics().forEach(m -> names.add(m.name()));
      other.metrics().forEach(m -> names.add(m.name()));
      for (String name : names) {
        Metric a = latest(base, name),
          b = latest(other, name);
        boolean comparable =
          conditions &&
          a != null &&
          b != null &&
          a.unit().equals(b.unit()) &&
          a.direction().equals(b.direction()) &&
          a.axis().equals(b.axis()) &&
          Objects.equals(a.step(), b.step());
        var row = new LinkedHashMap<String, Object>();
        row.put("experimentId", experiments.get(i).id());
        row.put("name", name);
        row.put("baseline", a);
        row.put("candidate", b);
        row.put("comparable", comparable);
        row.put(
          "reason",
          comparable
            ? ""
            : a == null || b == null
              ? "指标未记录"
              : !conditions
                ? "数据集、版本或评估协议未一致确认"
                : "指标单位、方向或最终坐标不同"
        );
        row.put("delta", comparable ? b.value() - a.value() : null);
        Double relative =
          comparable && a.value() != 0
            ? ((b.value() - a.value()) / Math.abs(a.value())) * 100
            : null;
        row.put("relativePercent", relative != null && Double.isFinite(relative) ? relative : null);
        rows.add(row);
      }
    }
    return Map.of("experiments", experiments, "rows", rows);
  }

  private static Metric latest(Draft d, String name) {
    var list = d
      .metrics()
      .stream()
      .filter(m -> m.name().equals(name))
      .toList();
    return list
      .stream()
      .filter(m -> m.axis().equals("FINAL"))
      .findFirst()
      .orElseGet(() ->
        list
          .stream()
          .max(
            Comparator.comparing(Metric::axis).thenComparing(
              Metric::step,
              Comparator.nullsFirst(Long::compareTo)
            )
          )
          .orElse(null)
      );
  }
}
