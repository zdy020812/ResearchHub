import {
  Alert,
  Button,
  Col,
  DatePicker,
  Form,
  Input,
  Modal,
  Row,
  Select,
  Space,
  Typography,
  message,
} from "antd";
import dayjs from "dayjs";
import { useEffect, useRef, useState } from "react";
import { api } from "../api";
import type { AiDocument } from "../ai/types";
import type { PostPage } from "../community/types";
import {
  dateText,
  downloadJson,
  emptyDraft,
  statuses,
  type Draft,
  type Snapshot,
  type Metric,
} from "./types";
import MetricEditor from "./MetricEditor";

/** 新建、编辑和 JSON 导入共用一次草稿；上传前先请求服务端校验和预览。 */
export default function ExperimentEditor({
  initial,
  documents,
  onClose,
  onSaved,
}: {
  initial?: Snapshot;
  documents: AiDocument[];
  onClose: () => void;
  onSaved: (snapshot: Snapshot) => void;
}) {
  const [draft, setDraft] = useState<Draft>(initial?.experiment || emptyDraft());
  const [config, setConfig] = useState(JSON.stringify(draft.config, null, 2));
  const [busy, setBusy] = useState(false),
    [preview, setPreview] = useState<Draft>();
  const [error, setError] = useState("");
  const key = useRef(crypto.randomUUID());
  const file = useRef<HTMLInputElement>(null);
  const [bookings, setBookings] = useState<
    { id: string; purpose: string; server_name: string; gpu_index: number; start_at: string }[]
  >([]);
  const [posts, setPosts] = useState<{ value: number; label: string }[]>([]);
  const [linkError, setLinkError] = useState("");
  // 预约列表仅包含本人预约；社区搜索复用有权限的列表接口，保存时服务端再次鉴权。
  useEffect(() => {
    api<typeof bookings>("/reservations")
      .then(setBookings)
      .catch((e) => setLinkError(e.message));
    void findPosts("");
  }, []);
  async function findPosts(term: string) {
    try {
      const pages = await Promise.all(
        ["mine", "latest"].map((mode) =>
          api<PostPage>(`/posts?mode=${mode}&size=30&search=${encodeURIComponent(term)}`),
        ),
      );
      setPosts(
        Array.from(
          new Map(
            pages
              .flatMap((page) => page.items)
              .map((post) => [
                post.id,
                { value: post.id, label: `${post.title} · ${post.author.name}` },
              ]),
          ).values(),
        ),
      );
    } catch (e) {
      setLinkError((e as Error).message);
    }
  }

  function field<K extends keyof Draft>(name: K, value: Draft[K]) {
    setDraft((old) => ({ ...old, [name]: value }));
  }
  // 导入只修改编辑器草稿。用户确认后才可通过保存接口创建或修改数据库记录。
  async function pick(f?: File) {
    if (!f) return;
    setBusy(true);
    setError("");
    try {
      if (f.size > 2 * 1024 * 1024) throw Error("JSON 文件最多2MB");
      const body = JSON.parse(await f.text());
      const normalized = await api<Draft>("/experiments/preview", {
        method: "POST",
        body: JSON.stringify(body),
      });
      setPreview(normalized);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
      if (file.current) file.current.value = "";
    }
  }
  // 新建请求携带幂等标识；编辑请求附带当前修订号，避免重试重复写入和并发覆盖。
  async function save() {
    setBusy(true);
    setError("");
    try {
      const parsed = JSON.parse(config);
      if (!parsed || typeof parsed !== "object" || Array.isArray(parsed))
        throw Error("参数配置应为 JSON 对象");
      const value = { ...draft, config: parsed };
      const result = await api<Snapshot>(initial ? `/experiments/${initial.id}` : "/experiments", {
        method: initial ? "PUT" : "POST",
        headers: initial ? {} : { "Idempotency-Key": key.current },
        body: JSON.stringify(initial ? { revision: initial.revision, experiment: value } : value),
      });
      message.success("实验记录已保存");
      onSaved(result);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  const fields: { key: keyof Draft; label: string; placeholder?: string }[] = [
    { key: "title", label: "实验名称" },
    { key: "dataset", label: "数据集" },
    { key: "datasetVersion", label: "数据集版本" },
    { key: "model", label: "模型" },
    { key: "codeVersion", label: "代码版本 / Commit" },
    { key: "seed", label: "随机种子" },
    { key: "protocol", label: "评估协议" },
  ];
  return (
    <Modal
      open
      title={initial ? "编辑实验" : "新建实验"}
      onCancel={onClose}
      width={1100}
      confirmLoading={busy}
      onOk={save}
      okText="保存实验"
      maskClosable={false}
    >
      <Space wrap style={{ marginBottom: 18 }}>
        <input
          ref={file}
          type="file"
          accept=".json,application/json"
          hidden
          onChange={(e) => void pick(e.target.files?.[0])}
        />
        <Button onClick={() => file.current?.click()} disabled={busy}>
          导入完整实验 JSON
        </Button>
        <Button
          onClick={() =>
            downloadJson("experiment-template.json", {
              ...emptyDraft(),
              title: "示例实验",
              metrics: [
                {
                  name: "Accuracy",
                  unit: "%",
                  direction: "HIGHER",
                  axis: "FINAL",
                  step: null,
                  value: 80,
                },
              ],
            })
          }
        >
          下载 JSON 模板
        </Button>
      </Space>
      {error && <Alert showIcon type="error" message={error} style={{ marginBottom: 12 }} />}
      <Form layout="vertical">
        <Row gutter={16}>
          {fields.map((f) => (
            <Col xs={24} md={12} key={f.key}>
              <Form.Item label={f.label} required={f.key === "title"}>
                <Input
                  aria-label={f.label}
                  value={draft[f.key] as string}
                  onChange={(e) => field(f.key, e.target.value)}
                  placeholder={f.placeholder}
                />
              </Form.Item>
            </Col>
          ))}
          <Col xs={24} md={12}>
            <Form.Item label="实验状态">
              <Select
                value={draft.status}
                onChange={(v) => field("status", v)}
                options={Object.entries(statuses).map(([value, label]) => ({ value, label }))}
              />
            </Form.Item>
          </Col>
          <Col xs={24} md={12}>
            <Form.Item label="实际开始时间">
              <DatePicker
                showTime
                value={draft.startedAt ? dayjs(draft.startedAt) : null}
                onChange={(d) => field("startedAt", d?.toISOString() || null)}
                style={{ width: "100%" }}
              />
            </Form.Item>
          </Col>
          <Col xs={24} md={12}>
            <Form.Item label="实际结束时间">
              <DatePicker
                showTime
                value={draft.finishedAt ? dayjs(draft.finishedAt) : null}
                onChange={(d) => field("finishedAt", d?.toISOString() || null)}
                style={{ width: "100%" }}
              />
            </Form.Item>
          </Col>
        </Row>
        <Form.Item label="研究目标">
          <Input.TextArea
            rows={3}
            value={draft.objective}
            onChange={(e) => field("objective", e.target.value)}
          />
        </Form.Item>
        <Typography.Title level={5}>参数配置</Typography.Title>
        <Space wrap className="researchParameterRow">
          {["learning_rate", "batch_size", "epochs"].map((k) => (
            <label key={k}>
              {k}
              <Input
                value={(() => {
                  try {
                    return String(JSON.parse(config)[k] ?? "");
                  } catch {
                    return "";
                  }
                })()}
                onChange={(e) => {
                  try {
                    const obj = JSON.parse(config);
                    if (e.target.value === "") delete obj[k];
                    else
                      obj[k] = Number.isFinite(Number(e.target.value))
                        ? Number(e.target.value)
                        : e.target.value;
                    setConfig(JSON.stringify(obj, null, 2));
                  } catch {
                    message.warning("请先修正 JSON 配置");
                  }
                }}
              />
            </label>
          ))}
        </Space>
        <Form.Item label="完整自定义参数 JSON">
          <Input.TextArea
            className="researchCode"
            rows={5}
            value={config}
            onChange={(e) => setConfig(e.target.value)}
          />
        </Form.Item>
        <Typography.Title level={5}>指标数据</Typography.Title>
        <MetricEditor values={draft.metrics} onChange={(v: Metric[]) => field("metrics", v)} />
        <Form.Item label="日志摘要">
          <Input.TextArea
            rows={4}
            value={draft.logs}
            onChange={(e) => field("logs", e.target.value)}
          />
        </Form.Item>
        <Form.Item label="结论 / 失败原因 / 备注">
          <Input.TextArea
            rows={4}
            value={draft.notes}
            onChange={(e) => field("notes", e.target.value)}
          />
        </Form.Item>
        <Form.Item label="关联论文">
          <Select
            mode="multiple"
            value={draft.documentIds}
            onChange={(v) => field("documentIds", v)}
            options={documents.map((d) => ({ value: d.id, label: d.title }))}
            optionFilterProp="label"
          />
        </Form.Item>
        {linkError && <Alert type="warning" message={linkError} />}
        <Form.Item label="关联本人 GPU 预约（可选）">
          <Select
            showSearch
            allowClear
            value={draft.reservationId || undefined}
            onChange={(v) => field("reservationId", v || "")}
            optionFilterProp="label"
            placeholder="选择实验使用的预约"
            options={[
              ...bookings.map((b) => ({
                value: b.id,
                label: `${b.server_name} · GPU ${b.gpu_index} · ${dateText(b.start_at)} · ${b.purpose}`,
              })),
              ...(draft.reservationId && !bookings.some((b) => b.id === draft.reservationId)
                ? [{ value: draft.reservationId, label: `预约 ${draft.reservationId}` }]
                : []),
            ]}
          />
        </Form.Item>
        <Form.Item label="关联社区笔记（可选）">
          <Select
            mode="multiple"
            showSearch
            filterOption={false}
            onSearch={findPosts}
            placeholder="搜索本人或公开笔记"
            value={draft.postIds}
            onChange={(v) => field("postIds", v)}
            options={[
              ...posts,
              ...draft.postIds
                .filter((id) => !posts.some((p) => p.value === id))
                .map((id) => ({ value: id, label: `笔记 ${id}` })),
            ]}
          />
        </Form.Item>
      </Form>
      <Modal
        open={!!preview}
        title="导入预览"
        onCancel={() => setPreview(undefined)}
        onOk={() => {
          if (preview) {
            setDraft(preview);
            setConfig(JSON.stringify(preview.config, null, 2));
            setPreview(undefined);
          }
        }}
        okText="将数据填入表单"
      >
        {preview && (
          <>
            <Typography.Title level={4}>{preview.title}</Typography.Title>
            <p>
              状态 {statuses[preview.status]} · {preview.metrics.length} 个指标数据点 ·{" "}
              {Object.keys(preview.config).length} 项参数
            </p>
            <p>确认后填入当前表单，点击保存才会写入实验记录。</p>
            <pre className="researchCode researchImportPreview">
              {JSON.stringify(preview, null, 2)}
            </pre>
          </>
        )}
      </Modal>
    </Modal>
  );
}
