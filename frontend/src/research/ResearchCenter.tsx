import {
  Alert,
  Button,
  Card,
  Descriptions,
  Drawer,
  Empty,
  Modal,
  Select,
  Space,
  Table,
  Tabs,
  Tag,
  Typography,
  message,
} from "antd";
import { useEffect, useRef, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { api } from "../api";
import type { AiDocument } from "../ai/types";
import ExperimentEditor from "./ExperimentEditor";
import MetricChart from "./MetricChart";
import Reports from "./Reports";
import {
  dateText,
  downloadJson,
  statuses,
  type Snapshot,
  type ExperimentItem,
  type Comparison,
  type Metric,
} from "./types";
import Preview from "../library/Preview";
const { Title, Text } = Typography;

/** 实验中心管理本人记录、历史修订、批量指标追加及服务端计算的实验对比。 */
export default function ResearchCenter() {
  const [params] = useSearchParams();
  const initialReport = params.get("report") || undefined;
  const [items, setItems] = useState<ExperimentItem[]>([]),
    [documents, setDocuments] = useState<AiDocument[]>([]),
    [error, setError] = useState(""),
    [loading, setLoading] = useState(true);
  const [editor, setEditor] = useState<{ initial?: Snapshot }>(),
    [detail, setDetail] = useState<Snapshot>(),
    [history, setHistory] = useState<{ revision: number; created_at: string }[]>([]),
    [previewDoc, setPreviewDoc] = useState<number>(),
    [selection, setSelection] = useState<string[]>([]),
    [comparison, setComparison] = useState<Comparison>(),
    [tab, setTab] = useState(initialReport ? "reports" : "experiments");
  const [imported, setImported] = useState<{
      metrics: Metric[];
      added: number;
      revision: number;
      id: string;
    }>(),
    [busy, setBusy] = useState(false);
  const file = useRef<HTMLInputElement>(null);
  const [reportExperiment, setReportExperiment] = useState<string>();
  async function reload() {
    setLoading(true);
    try {
      setItems(await api<ExperimentItem[]>("/experiments"));
      setError("");
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setLoading(false);
    }
  }
  useEffect(() => {
    void reload();
    Promise.all(
      ["private", "public"].map((scope) => api<AiDocument[]>(`/ai/documents?scope=${scope}`)),
    )
      .then((results) => setDocuments(results.flat()))
      .catch((e) => setError(e.message));
  }, []);
  // 同时取实验快照和历史列表，切换修订号时重用同一详情界面。
  async function open(id: string, revision?: number) {
    try {
      const [value, revisions] = await Promise.all([
        api<Snapshot>(`/experiments/${id}${revision ? `?revision=${revision}` : ""}`),
        api<typeof history>(`/experiments/${id}/history`),
      ]);
      setDetail(value);
      setHistory(revisions);
    } catch (e) {
      message.error((e as Error).message);
    }
  }
  // 基线顺序由用户选择，所有数值和可比性判断以服务器的结果为准。
  async function compare() {
    setBusy(true);
    try {
      setComparison(
        await api<Comparison>("/experiments/compare", {
          method: "POST",
          body: JSON.stringify({ ids: selection }),
        }),
      );
      setTab("compare");
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  // 首先预览整批指标导入，不落库。确认阶段继续使用预览时的修订号。
  async function importMetrics(f?: File) {
    if (!f || !detail) return;
    setBusy(true);
    try {
      if (f.size > 2 * 1024 * 1024) throw Error("JSON 文件最多2MB");
      const metrics = JSON.parse(await f.text());
      if (!Array.isArray(metrics)) throw Error("指标 JSON 必须为数组");
      const normalized = await api<Metric[]>(`/experiments/${detail.id}/metrics/preview`, {
        method: "POST",
        body: JSON.stringify({ revision: detail.revision, metrics }),
      });
      setImported({
        metrics,
        added: normalized.length - detail.experiment.metrics.length,
        revision: detail.revision,
        id: detail.id,
      });
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setBusy(false);
      if (file.current) file.current.value = "";
    }
  }
  async function confirmImport() {
    if (!imported) return;
    setBusy(true);
    try {
      const value = await api<Snapshot>(`/experiments/${imported.id}/metrics`, {
        method: "POST",
        body: JSON.stringify({ revision: imported.revision, metrics: imported.metrics }),
      });
      setImported(undefined);
      await reload();
      await open(value.id);
      message.success("指标导入完成");
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  const current = detail && items.find((i) => i.id === detail.id)?.revision === detail.revision;
  const d = detail?.experiment;
  return (
    <>
      <div className="pageHead">
        <div>
          <div className="eyebrow">RESEARCH EXPERIMENTS</div>
          <Title level={2}>实验与报告</Title>
          <Typography.Paragraph type="secondary">
            记录实验配置与结果，对照基线，整理可追溯的科研报告。
          </Typography.Paragraph>
        </div>
        <Space wrap>
          <Button onClick={reload}>刷新</Button>
          <Button type="primary" onClick={() => setEditor({})}>
            新建实验
          </Button>
        </Space>
      </div>
      {error && <Alert type="error" showIcon message={error} />}
      <Tabs
        activeKey={tab}
        onChange={setTab}
        items={[
          {
            key: "experiments",
            label: "实验记录",
            children: (
              <Card>
                <Space wrap style={{ marginBottom: 14 }}>
                  <Text type="secondary">按选择顺序对比，首项作为 Baseline。</Text>
                  <Button
                    type="primary"
                    disabled={selection.length < 2 || selection.length > 6}
                    loading={busy}
                    onClick={compare}
                  >
                    对比选中实验（{selection.length}）
                  </Button>
                </Space>
                <Table
                  loading={loading}
                  rowKey="id"
                  dataSource={items}
                  rowSelection={{
                    selectedRowKeys: selection,
                    onChange: (keys) => setSelection(keys.map(String)),
                  }}
                  pagination={{ pageSize: 10 }}
                  scroll={{ x: 650 }}
                  columns={[
                    {
                      title: "实验名称",
                      render: (_, row) => (
                        <Button type="link" onClick={() => open(row.id)}>
                          {row.title}
                        </Button>
                      ),
                    },
                    {
                      title: "状态",
                      render: (_, row) => (
                        <Tag
                          color={
                            row.status === "COMPLETED"
                              ? "green"
                              : row.status === "FAILED"
                                ? "red"
                                : row.status === "RUNNING"
                                  ? "blue"
                                  : "default"
                          }
                        >
                          {statuses[row.status]}
                        </Tag>
                      ),
                    },
                    { title: "修订", dataIndex: "revision" },
                    { title: "更新", render: (_, row) => dateText(row.updated_at) },
                    {
                      title: "操作",
                      render: (_, row) => (
                        <Button
                          type="link"
                          onClick={async () => {
                            try {
                              setEditor({ initial: await api<Snapshot>(`/experiments/${row.id}`) });
                            } catch (e) {
                              message.error((e as Error).message);
                            }
                          }}
                        >
                          编辑
                        </Button>
                      ),
                    },
                  ]}
                />
              </Card>
            ),
          },
          {
            key: "compare",
            label: "实验对比",
            children: (
              <Space direction="vertical" size="middle" style={{ width: "100%" }}>
                <Card title="选择实验与基线">
                  <Select
                    mode="multiple"
                    style={{ width: "100%" }}
                    value={selection}
                    onChange={setSelection}
                    options={items.map((e) => ({ value: e.id, label: e.title }))}
                    optionFilterProp="label"
                    placeholder="至少选择两个实验，首项为基线"
                  />
                  <Button
                    style={{ marginTop: 12 }}
                    onClick={compare}
                    disabled={selection.length < 2 || selection.length > 6}
                    loading={busy}
                    type="primary"
                  >
                    生成对比
                  </Button>
                </Card>
                {comparison ? (
                  <>
                    <Card title="实验条件与参数差异">
                      <Text strong>基线：{comparison.experiments[0]?.experiment.title}</Text>
                      <Table
                        size="small"
                        pagination={false}
                        rowKey="field"
                        scroll={{ x: 650 }}
                        dataSource={(() => {
                          const ds = comparison.experiments.map((s) => s.experiment);
                          const fields = [
                            "dataset",
                            "datasetVersion",
                            "protocol",
                            "model",
                            "codeVersion",
                            "seed",
                          ];
                          const params = Array.from(
                            new Set(ds.flatMap((d) => Object.keys(d.config))),
                          );
                          return [...fields, ...params.map((p) => "config." + p)].map((field) => ({
                            field,
                            values: ds.map((d) =>
                              field.startsWith("config.")
                                ? d.config[field.slice(7)]
                                : (d as unknown as Record<string, unknown>)[field],
                            ),
                          }));
                        })()}
                        columns={[
                          { title: "字段", dataIndex: "field" },
                          ...comparison.experiments.map((e, i) => ({
                            title: e.experiment.title,
                            render: (_: unknown, row: { field: string; values: unknown[] }) => (
                              <Text
                                type={
                                  i > 0 &&
                                  JSON.stringify(row.values[i]) !== JSON.stringify(row.values[0])
                                    ? "warning"
                                    : undefined
                                }
                              >
                                {row.values[i] === undefined || row.values[i] === ""
                                  ? "未记录"
                                  : typeof row.values[i] === "object"
                                    ? JSON.stringify(row.values[i])
                                    : String(row.values[i])}
                              </Text>
                            ),
                          })),
                        ]}
                      />
                    </Card>
                    <MetricChart experiments={comparison.experiments} />
                    <Card title="最终指标与数值差异">
                      <Table
                        size="small"
                        pagination={{ pageSize: 12 }}
                        rowKey={(r) => `${r.experimentId}:${r.name}`}
                        dataSource={comparison.rows}
                        scroll={{ x: 850 }}
                        columns={[
                          {
                            title: "实验",
                            render: (_, r) =>
                              comparison.experiments.find((e) => e.id === r.experimentId)
                                ?.experiment.title,
                          },
                          { title: "指标", dataIndex: "name" },
                          {
                            title: "基线",
                            render: (_, r) =>
                              r.baseline ? `${r.baseline.value} ${r.baseline.unit}` : "未记录",
                          },
                          {
                            title: "改进",
                            render: (_, r) =>
                              r.candidate ? `${r.candidate.value} ${r.candidate.unit}` : "未记录",
                          },
                          {
                            title: "绝对差异",
                            render: (_, r) =>
                              r.delta === null
                                ? "—"
                                : `${Number(r.delta.toPrecision(6))} ${r.baseline?.unit === "%" ? "个百分点" : r.baseline?.unit}`,
                          },
                          {
                            title: "相对变化",
                            render: (_, r) =>
                              r.relativePercent === null
                                ? "—"
                                : `${Number(r.relativePercent.toPrecision(6))}%`,
                          },
                          {
                            title: "条件",
                            render: (_, r) =>
                              r.comparable ? (
                                <Tag color="green">条件一致</Tag>
                              ) : (
                                <Text type="warning">{r.reason}</Text>
                              ),
                          },
                        ]}
                      />
                    </Card>
                  </>
                ) : (
                  <Empty description="选择实验后查看对比结果" />
                )}
              </Space>
            ),
          },
          {
            key: "reports",
            label: "科研报告",
            children: (
              <Reports
                experiments={items}
                documents={documents}
                initialExperiment={reportExperiment}
                initialReport={initialReport}
                onInitialExperimentHandled={() => setReportExperiment(undefined)}
                onExperiment={(id, revision) => {
                  void open(id, revision);
                }}
              />
            ),
          },
        ]}
      />
      {editor && (
        <ExperimentEditor
          initial={editor.initial}
          documents={documents}
          onClose={() => setEditor(undefined)}
          onSaved={(v) => {
            setEditor(undefined);
            void reload();
            void open(v.id);
          }}
        />
      )}
      {detail && d && (
        <Drawer
          open
          width="min(1000px,100vw)"
          title={d.title}
          onClose={() => setDetail(undefined)}
          extra={
            <Space wrap>
              <Select
                aria-label="实验历史版本"
                value={detail.revision}
                onChange={(v) => open(detail.id, v)}
                options={history.map((h) => ({ value: h.revision, label: `修订 ${h.revision}` }))}
              />
              <Button
                disabled={!current}
                onClick={() => {
                  setReportExperiment(detail.id);
                  setDetail(undefined);
                  setTab("reports");
                }}
              >
                生成报告
              </Button>
              <Button disabled={!current} onClick={() => setEditor({ initial: detail })}>
                编辑
              </Button>
            </Space>
          }
        >
          <Space direction="vertical" size="middle" style={{ width: "100%" }}>
            <Descriptions
              bordered
              size="small"
              column={{ xs: 1, sm: 2 }}
              items={[
                { key: "status", label: "状态", children: statuses[d.status] },
                { key: "dataset", label: "数据集", children: d.dataset || "未记录" },
                {
                  key: "datasetVersion",
                  label: "数据版本",
                  children: d.datasetVersion || "未记录",
                },
                { key: "model", label: "模型", children: d.model || "未记录" },
                { key: "codeVersion", label: "代码版本", children: d.codeVersion || "未记录" },
                { key: "seed", label: "随机种子", children: d.seed || "未记录" },
                { key: "protocol", label: "评估协议", children: d.protocol || "未记录" },
                {
                  key: "start",
                  label: "起止时间",
                  children: `${dateText(d.startedAt)} — ${dateText(d.finishedAt)}`,
                },
              ]}
            />
            <Card title="研究目标与配置">
              <p>{d.objective || "未填写"}</p>
              <pre className="researchCode researchImportPreview">
                {JSON.stringify(d.config, null, 2)}
              </pre>
            </Card>
            <MetricChart experiments={[detail]} />
            <Card
              title="指标数据"
              extra={
                <Space wrap>
                  <input
                    ref={file}
                    hidden
                    type="file"
                    accept=".json"
                    onChange={(e) => importMetrics(e.target.files?.[0])}
                  />
                  <Button disabled={!current} onClick={() => file.current?.click()} loading={busy}>
                    追加指标 JSON
                  </Button>
                  <Button
                    onClick={() =>
                      downloadJson("metrics-template.json", [
                        {
                          name: "loss",
                          unit: "",
                          direction: "LOWER",
                          axis: "EPOCH",
                          step: 1,
                          value: 0.5,
                        },
                      ])
                    }
                  >
                    指标模板
                  </Button>
                </Space>
              }
            >
              <Table
                size="small"
                dataSource={d.metrics.map((m, i) => ({ ...m, index: i }))}
                rowKey="index"
                pagination={{ pageSize: 10 }}
                columns={[
                  { title: "指标", dataIndex: "name" },
                  { title: "单位", dataIndex: "unit" },
                  { title: "横轴", dataIndex: "axis" },
                  { title: "坐标", dataIndex: "step" },
                  { title: "数值", dataIndex: "value" },
                ]}
              />
            </Card>
            <Card title="日志与结论">
              <p className="researchText">{d.logs || "暂无日志摘要"}</p>
              <p className="researchText">{d.notes || "暂无备注"}</p>
            </Card>
            <Card title="关联来源">
              <Space wrap>
                {d.documentIds.map((id) => (
                  <Button key={id} onClick={() => setPreviewDoc(id)}>
                    {documents.find((x) => x.id === id)?.title || `文档 ${id}`}
                  </Button>
                ))}
                {d.reservationId && <Tag>预约 {d.reservationId}</Tag>}
                {d.postIds.map((id) => (
                  <Button key={id} href={`/community?tab=latest&post=${id}`}>
                    笔记 {id}
                  </Button>
                ))}
              </Space>
            </Card>
            <Space wrap>
              <Button onClick={() => downloadJson(`${d.title}.json`, d)}>导出实验 JSON</Button>
              <Button
                danger
                disabled={!current}
                onClick={() =>
                  Modal.confirm({
                    title: "删除实验？",
                    content: "关联报告将无法继续访问该来源。",
                    onOk: async () => {
                      try {
                        await api(`/experiments/${detail.id}?revision=${detail.revision}`, {
                          method: "DELETE",
                        });
                        setDetail(undefined);
                        setSelection((old) => old.filter((id) => id !== detail.id));
                        setComparison(undefined);
                        void reload();
                        message.success("已删除");
                      } catch (e) {
                        message.error((e as Error).message);
                      }
                    },
                  })
                }
              >
                删除实验
              </Button>
            </Space>
          </Space>
        </Drawer>
      )}
      <Modal
        open={!!imported}
        title="指标导入预览"
        onCancel={() => setImported(undefined)}
        onOk={confirmImport}
        okText="确认追加"
        confirmLoading={busy}
      >
        {imported && (
          <>
            <p>
              文件中 {imported.metrics.length} 个数据点，预计新增 {imported.added}{" "}
              个。重复同值点将合并。
            </p>
            <pre className="researchCode researchImportPreview">
              {JSON.stringify(imported.metrics, null, 2)}
            </pre>
          </>
        )}
      </Modal>
      {previewDoc && <Preview id={previewDoc} onClose={() => setPreviewDoc(undefined)} />}
    </>
  );
}
