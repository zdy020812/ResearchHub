import {
  Alert,
  Button,
  Card,
  Checkbox,
  DatePicker,
  Drawer,
  Empty,
  Form,
  Input,
  Modal,
  Progress,
  Select,
  Space,
  Table,
  Tag,
  Typography,
  message,
} from "antd";
import dayjs from "dayjs";
import { useEffect, useRef, useState } from "react";
import { api } from "../api";
import type { AiDocument, Citation } from "../ai/types";
import AnswerContent from "../ai/AnswerContent";
import Preview from "../library/Preview";
import { downloadText, dateText, type ExperimentItem, type ReportItem, type Report } from "./types";
import type { TaskSummary } from "../tasks/tasks";
import { taskLabel } from "../tasks/tasks";
import TaskDetails from "../tasks/TaskDetails";

/** 报告列表可恢复后台任务；生成完成后编辑独立草稿，本人确认后才允许导出。 */
export default function Reports({
  experiments,
  documents,
  initialExperiment,
  initialReport,
  onInitialExperimentHandled,
  onExperiment,
}: {
  experiments: ExperimentItem[];
  documents: AiDocument[];
  initialExperiment?: string;
  initialReport?: string;
  onInitialExperimentHandled: () => void;
  onExperiment: (id: string, revision: number) => void;
}) {
  const [items, setItems] = useState<ReportItem[]>([]),
    [error, setError] = useState(""),
    [detailError, setDetailError] = useState(""),
    [open, setOpen] = useState(false),
    [busy, setBusy] = useState(false),
    [selected, setSelected] = useState<string>(),
    [report, setReport] = useState<Report>(),
    [body, setBody] = useState(""),
    [citation, setCitation] = useState<Citation>(),
    [task, setTask] = useState<string>();
  const [title, setTitle] = useState(""),
    [kind, setKind] = useState("WEEKLY"),
    [from, setFrom] = useState(dayjs().subtract(6, "day")),
    [to, setTo] = useState(dayjs()),
    [requirements, setRequirements] = useState(""),
    [docs, setDocs] = useState<number[]>([]),
    [exps, setExps] = useState<string[]>([]),
    [template, setTemplate] = useState(true),
    [consent, setConsent] = useState(false),
    [gpu, setGpu] = useState(false);
  const key = useRef(crypto.randomUUID());
  async function reload() {
    try {
      setItems(await api<ReportItem[]>("/reports"));
      setError("");
    } catch (e) {
      setError((e as Error).message);
    }
  }
  function newReport(id?: string) {
    key.current = crypto.randomUUID();
    setTitle("");
    setKind("WEEKLY");
    setFrom(dayjs().subtract(6, "day"));
    setTo(dayjs());
    setRequirements("");
    setDocs([]);
    setExps(id ? [id] : []);
    setTemplate(true);
    setConsent(false);
    setGpu(false);
    setOpen(true);
  }
  useEffect(() => {
    void reload();
    const timer = window.setInterval(reload, 4000);
    return () => clearInterval(timer);
  }, []);
  useEffect(() => {
    if (initialExperiment) {
      newReport(initialExperiment);
      onInitialExperimentHandled();
    }
  }, [initialExperiment]);
  useEffect(() => {
    if (initialReport) setSelected(initialReport);
  }, [initialReport]);
  // 抽屉轮询正在执行的后台任务；成功后停止轮询，避免覆盖用户正在编辑的正文。
  useEffect(() => {
    if (!selected) return;
    let alive = true;
    setReport(undefined);
    setBody("");
    setDetailError("");
    const load = () =>
      api<Report>(`/reports/${selected}`)
        .then((r) => {
          if (alive) {
            setReport(r);
            if (r.status === "SUCCEEDED") {
              setBody(r.body || "");
              clearInterval(timer);
            }
          }
        })
        .catch((e) => {
          if (alive) {
            setDetailError(e.message);
            clearInterval(timer);
          }
        });
    const timer = window.setInterval(load, 2500);
    void load();
    return () => {
      alive = false;
      clearInterval(timer);
    };
  }, [selected]);
  async function generate() {
    setBusy(true);
    try {
      const response = await api<{ task: TaskSummary }>("/reports", {
        method: "POST",
        headers: { "Idempotency-Key": key.current },
        body: JSON.stringify({
          title,
          kind,
          from: from.format("YYYY-MM-DD"),
          to: to.format("YYYY-MM-DD"),
          requirements,
          documentIds: docs,
          experimentIds: exps,
          useGpu: gpu,
          template,
          externalConsent: consent,
        }),
      });
      setOpen(false);
      setSelected(response.task.id);
      void reload();
      message.success("已提交报告生成任务");
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  // 保存会产生新修订并撤销旧确认；内容确认只对当前服务端版本生效。
  async function save(review = false) {
    if (!report) return;
    setBusy(true);
    try {
      const updated = await api<Report>(`/reports/${report.task_id}${review ? "/review" : ""}`, {
        method: review ? "POST" : "PUT",
        body: JSON.stringify(
          review ? { revision: report.revision } : { revision: report.revision, body },
        ),
      });
      setReport(updated);
      setBody(updated.body || "");
      void reload();
      message.success(review ? "报告已确认" : "已保存草稿");
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  async function exportReport() {
    if (!report) return;
    try {
      const value = await api<{ markdown: string }>(`/reports/${report.task_id}/export`);
      downloadText(`${report.title}.md`, value.markdown);
      message.success("报告已导出");
    } catch (e) {
      message.error((e as Error).message);
    }
  }
  function closeReport() {
    if (report?.status === "SUCCEEDED" && report.body !== body) {
      Modal.confirm({ title: "放弃未保存的报告修改？", onOk: () => setSelected(undefined) });
      return;
    }
    setSelected(undefined);
  }
  const ready = documents.filter((d) => d.indexStatus === "READY");
  const complete = report?.status === "SUCCEEDED";
  const dirty = complete && body !== report?.body;
  return (
    <>
      {error && <Alert type="error" showIcon message={error} />}
      <Card
        title="我的科研报告"
        extra={
          <Button type="primary" onClick={() => newReport()}>
            生成报告
          </Button>
        }
      >
        <Table
          dataSource={items}
          rowKey="task_id"
          pagination={{ pageSize: 10 }}
          scroll={{ x: 650 }}
          locale={{ emptyText: <Empty description="还没有科研报告" /> }}
          columns={[
            {
              title: "报告",
              render: (_, r) => (
                <Button type="link" onClick={() => setSelected(r.task_id)}>
                  {r.title}
                </Button>
              ),
            },
            { title: "类型", render: (_, r) => (r.kind === "WEEKLY" ? "组会周报" : "实验对比") },
            {
              title: "状态",
              render: (_, r) => (
                <Tag color={r.reviewed ? "green" : r.status === "FAILED" ? "red" : "blue"}>
                  {r.reviewed
                    ? "已确认"
                    : r.status === "SUCCEEDED"
                      ? "待确认"
                      : taskLabel({ status: r.status } as TaskSummary)}
                </Tag>
              ),
            },
            { title: "进度", render: (_, r) => <Progress percent={r.progress} size="small" /> },
            { title: "更新", render: (_, r) => dateText(r.updated_at) },
          ]}
        />
      </Card>
      <Modal
        open={open}
        title="生成科研报告"
        width={760}
        onCancel={() => setOpen(false)}
        onOk={generate}
        okText="提交后台任务"
        confirmLoading={busy}
        okButtonProps={{
          disabled:
            !title.trim() ||
            (!docs.length && !exps.length) ||
            (!template && !consent) ||
            (kind === "COMPARISON" && exps.length < 2),
        }}
      >
        <Form layout="vertical">
          <Form.Item label="报告标题">
            <Input
              aria-label="报告标题"
              value={title}
              onChange={(e) => setTitle(e.target.value)}
              maxLength={160}
            />
          </Form.Item>
          <Form.Item label="报告类型">
            <Select
              value={kind}
              onChange={setKind}
              options={[
                { value: "WEEKLY", label: "组会周报" },
                { value: "COMPARISON", label: "实验对比报告" },
              ]}
            />
          </Form.Item>
          <Form.Item label="日期范围（报告周期）">
            <DatePicker.RangePicker
              value={[from, to]}
              onChange={(v) => {
                if (v?.[0] && v[1]) {
                  setFrom(v[0]);
                  setTo(v[1]);
                }
              }}
              allowClear={false}
            />
          </Form.Item>
          <Form.Item label="已索引论文（最多10篇）">
            <Select
              mode="multiple"
              aria-label="报告论文"
              value={docs}
              onChange={(v) => setDocs(v.slice(0, 10))}
              options={ready.map((d) => ({ value: d.id, label: d.title }))}
              optionFilterProp="label"
            />
          </Form.Item>
          <Form.Item label="实验记录（最多6个，首个为基线）">
            <Select
              mode="multiple"
              aria-label="报告实验"
              value={exps}
              onChange={(v) => setExps(v.slice(0, 6))}
              options={experiments.map((e) => ({ value: e.id, label: e.title }))}
              optionFilterProp="label"
            />
          </Form.Item>
          <Form.Item label="具体要求">
            <Input.TextArea
              rows={3}
              maxLength={2000}
              value={requirements}
              onChange={(e) => setRequirements(e.target.value)}
            />
          </Form.Item>
          <Form.Item label="生成方式">
            <Select
              value={template ? "TEMPLATE" : "REAL"}
              onChange={(v) => {
                setTemplate(v === "TEMPLATE");
                setConsent(false);
              }}
              options={[
                { value: "TEMPLATE", label: "本地模板草稿（不调用对话模型）" },
                { value: "REAL", label: "真实模型生成" },
              ]}
            />
          </Form.Item>
          <Space direction="vertical">
            <Checkbox checked={gpu} onChange={(e) => setGpu(e.target.checked)}>
              附上当前 GPU 观测及未来预约窗口
            </Checkbox>
            <Checkbox checked={consent} onChange={(e) => setConsent(e.target.checked)}>
              允许将所选论文、实验及工具结果发送至启用的外部模型（外部 Embedding 也需授权）
            </Checkbox>
            <Typography.Text type="secondary">
              任务计入后台任务额度。生成后由本人核对、编辑并确认。
            </Typography.Text>
          </Space>
        </Form>
      </Modal>
      <Drawer
        open={!!selected}
        onClose={closeReport}
        title={report?.title || "报告详情"}
        width="min(1050px,100vw)"
      >
        {detailError && <Alert type="error" showIcon message={detailError} />}{" "}
        {report && (
          <Space direction="vertical" size="middle" style={{ width: "100%" }}>
            <Space wrap>
              <Tag color="blue">{report.mode === "TEMPLATE" ? "本地模板" : "真实模型"}</Tag>
              <Tag>
                {report.from} 至 {report.to}
              </Tag>
              <Tag>修订 {report.revision}</Tag>
              <Tag color={report.reviewed ? "green" : "default"}>
                {report.reviewed
                  ? "已确认"
                  : complete
                    ? "待确认"
                    : taskLabel({ status: report.status } as TaskSummary)}
              </Tag>
              <Button onClick={() => setTask(report.task_id)}>查看执行任务</Button>
            </Space>
            {!complete ? (
              <Card>
                <Progress
                  percent={report.progress}
                  status={report.status === "FAILED" ? "exception" : "active"}
                />
                <p>
                  {report.status}
                  {report.errorCode && ` · ${report.errorCode}`}
                </p>
              </Card>
            ) : (
              <>
                <Alert
                  type="info"
                  showIcon
                  message="请本人核对报告内容、实验条件和引用。保存修改并确认报告后即可导出。"
                />
                {!!report.changedExperiments.length && (
                  <Alert
                    type="warning"
                    message={`实验 ${report.changedExperiments.join("、")} 已有新修订，报告保留当时版本。`}
                  />
                )}
                <Card title="编辑与预览">
                  <div className="researchReportEditor">
                    <Input.TextArea
                      aria-label="报告正文"
                      value={body}
                      onChange={(e) => setBody(e.target.value)}
                      rows={22}
                      className="researchCode"
                    />
                    <div className="researchReportPreview">
                      <AnswerContent
                        text={body}
                        citations={report.citations}
                        onCitation={setCitation}
                      />
                    </div>
                  </div>
                  <Space wrap style={{ marginTop: 14 }}>
                    <Button type="primary" disabled={!dirty} loading={busy} onClick={() => save()}>
                      保存修改
                    </Button>
                    <Button
                      disabled={dirty || report.reviewed}
                      loading={busy}
                      onClick={() =>
                        Modal.confirm({
                          title: "确认已核对报告事实和引用？",
                          onOk: () => save(true),
                        })
                      }
                    >
                      确认报告
                    </Button>
                    <Button disabled={dirty || !report.reviewed} onClick={exportReport}>
                      导出 Markdown
                    </Button>
                  </Space>
                </Card>
              </>
            )}
            <Card title="实验来源">
              <Space direction="vertical">
                {report.experiments.map((e) => (
                  <Button key={e.code} onClick={() => onExperiment(e.id, e.revision)}>
                    [{e.code}] {e.experiment.title} · 修订 {e.revision}
                  </Button>
                ))}
              </Space>
            </Card>
            <Card title="只读工具记录">
              {report.tools.map((t, i) => (
                <div key={i} className="researchTool">
                  <Tag>{t.tool}</Tag>
                  <p>{t.summary}</p>
                </div>
              ))}
            </Card>
          </Space>
        )}
      </Drawer>
      {citation && (
        <Preview
          id={citation.documentId}
          initialPage={citation.page || undefined}
          initialAnchor={citation.anchor}
          onClose={() => setCitation(undefined)}
        />
      )}
      {task && (
        <TaskDetails
          id={task}
          onClose={() => {
            setTask(undefined);
            void reload();
          }}
          onCreated={() => {}}
          onCancel={async (t) => {
            try {
              await api(`/ai/tasks/${t.id}/cancel`, { method: "POST" });
              message.success("已申请取消");
            } catch (e) {
              message.error((e as Error).message);
            }
          }}
          onUpdated={reload}
        />
      )}
    </>
  );
}
