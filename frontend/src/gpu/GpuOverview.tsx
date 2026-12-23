/**
 * 显卡观测、预约记录及管理员配置界面。刷新采样和历史趋势，同时维护预约操作的独立草稿状态。
 * 模拟/真实来源与采样新鲜度需要明确展示；当前空闲不能作为未来一定可用的保证。
 */
import { useEffect, useState } from "react";
import {
  Alert,
  Button,
  Card,
  DatePicker,
  Empty,
  Form,
  Input,
  InputNumber,
  Modal,
  Progress,
  Select,
  Space,
  Spin,
  Table,
  Tabs,
  Tag,
  Typography,
  message,
} from "antd";
import { ReloadOutlined, ThunderboltOutlined } from "@ant-design/icons";
import { useSearchParams } from "react-router-dom";
import dayjs from "dayjs";
import { api } from "../api";
import ExperimentBooking from "./ExperimentBooking";
const { Title, Text } = Typography;
type Gpu = {
  id: string;
  server_id: string;
  server_name: string;
  source: "REAL" | "MOCK";
  gpu_uuid: string;
  gpu_index: number;
  model: string;
  enabled: boolean;
  server_enabled: boolean;
  memory_total_mib: number;
  memory_used_mib: number | null;
  utilization_percent: number | null;
  temperature_c: number | null;
  power_w: number | null;
  fan_percent: number | null;
  received_at: string | null;
  fresh: boolean;
  observation: string;
};
type Server = { id: string; name: string; source: string; scenario: string };
type Slot = { id: string; status: string; start_at: string; end_at: string };
type Booking = Slot & {
  slot_id: string;
  device_id: string;
  purpose: string;
  duration_hours: number;
  finished_at: string | null;
  server_name: string;
  gpu_index: number;
  source: string;
  reason: string;
  cancel_reason: string;
  usage_status: string;
  user_id?: number;
};
type Point = { at: string; memory_used_mib: number; utilization_percent: number };
const scenarios = [
  { value: "NORMAL", label: "自动使用周期" },
  { value: "TRAINING", label: "持续训练" },
  { value: "CONFLICT", label: "平台外占用" },
  { value: "RELEASE", label: "释放与冷却" },
  { value: "PARTIAL_LOSS", label: "单卡采集失败" },
  { value: "OFFLINE", label: "整机采集失联" },
  { value: "STOPPED", label: "停止模拟上报" },
];
const states: Record<string, string> = {
  PENDING: "确认中",
  CONFIRMED: "预约成功",
  REJECTED: "预约失败",
  CANCELLED: "已取消",
  COMPLETED: "已结束",
};
const usages: Record<string, string> = {
  NOT_STARTED: "尚未记录",
  IN_USE: "使用中",
  USED: "按计划使用",
  CONFLICT: "因实际占用受阻",
  NOT_USED: "未使用",
};
const observations: Record<string, string> = {
  UNKNOWN: "状态未知",
  BUSY: "检测到占用",
  LIKELY_IDLE: "当前较空闲",
  OBSERVING: "继续观察",
};
const time = (s: string) =>
  new Date(s).toLocaleString("zh-CN", {
    timeZone: "Asia/Shanghai",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  });
const clockTime = (s: string) =>
  new Date(s).toLocaleTimeString("zh-CN", {
    timeZone: "Asia/Shanghai",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  });
/**
 * 渲染Trend组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
function Trend({ points, total }: { points: Point[]; total: number }) {
  const rows = [...points].reverse();
  if (rows.length < 2)
    return <Text type="secondary">正在积累历史采样，收到至少两次上报后显示曲线</Text>;
  const line = (f: (p: Point) => number) =>
    rows
      .map((p, i) => `${(i / (rows.length - 1)) * 600},${100 - Math.min(100, Math.max(0, f(p)))}`)
      .join(" ");
  return (
    <>
      <svg className="gpuTrend" viewBox="0 0 600 110" role="img" aria-label="历史显存与利用率曲线">
        <path d="M0 0H600M0 50H600M0 100H600" stroke="#e4eaf2" fill="none" />
        <polyline
          points={line((p) => (p.memory_used_mib / total) * 100)}
          fill="none"
          stroke="#315da8"
          strokeWidth="2"
        />
        <polyline
          points={line((p) => p.utilization_percent)}
          fill="none"
          stroke="#20a88a"
          strokeWidth="2"
        />
      </svg>
      <div className="gpuTrendLegend">
        <span>蓝色：显存占比</span>
        <span>绿色：GPU 利用率</span>
        <Text type="secondary">
          {clockTime(rows[0].at)} — {clockTime(rows[rows.length - 1].at)} · {rows.length} 次实收采样
        </Text>
      </div>
    </>
  );
}
/**
 * 显示二次确认后执行选中的预约/管理操作。
 */
function confirmAction(
  options: Parameters<typeof Modal.confirm>[0],
  action: () => Promise<unknown>,
  success: () => void,
) {
  let running = false;
  const modal = Modal.confirm({
    ...options,
    onOk: (close: () => void) => {
      if (running) return;
      running = true;
      modal.update({ okButtonProps: { loading: true }, cancelButtonProps: { disabled: true } });
      void action().then(
        () => {
          close();
          success();
        },
        (e) => {
          running = false;
          message.error((e as Error).message);
          modal.update({
            okButtonProps: { loading: false },
            cancelButtonProps: { disabled: false },
          });
        },
      );
    },
  });
}
/**
 * 渲染GpuOverview组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function GpuOverview({
  admin = false,
  userId,
}: {
  admin?: boolean;
  userId: number;
}) {
  const [search, setSearch] = useSearchParams();
  const tab = search.get("tab") || "overview";
  const [gpus, setGpus] = useState<Gpu[]>([]),
    [servers, setServers] = useState<Server[]>([]),
    [bookings, setBookings] = useState<Booking[]>([]),
    [all, setAll] = useState<Booking[]>([]);
  const [loading, setLoading] = useState(true),
    [error, setError] = useState(""),
    [selected, setSelected] = useState<string>(),
    [points, setPoints] = useState<Point[]>([]),
    [busy, setBusy] = useState(false),
    [tick, setTick] = useState(0),
    [refreshing, setRefreshing] = useState(false);
  const [create, setCreate] = useState<"server" | "device" | "period" | "close" | "reopen">(),
    [form] = Form.useForm();
  const current = gpus.find((g) => g.id === selected);
  const demo = servers.find((s) => s.source === "MOCK");
  const fresh = (g: Gpu) =>
    g.fresh && !!g.received_at && Date.now() - Date.parse(g.received_at) <= 90000;
  const refresh = () => setTick((v) => v + 1);
  useEffect(() => {
    let alive = true;
    setRefreshing(true);
    Promise.all([
      api<Gpu[]>("/resources/gpus"),
      api<Server[]>("/resources/servers"),
      api<Booking[]>("/reservations"),
      admin && tab === "manage" ? api<Booking[]>("/admin/reservations") : Promise.resolve([]),
    ])
      .then(([gs, ss, bs, as]) => {
        if (alive) {
          setGpus(gs);
          setServers(ss);
          setBookings(bs);
          setAll(as);
          setSelected((old) => (gs.some((g) => g.id === old) ? old : gs[0]?.id));
          setError("");
        }
      })
      .catch((e) => {
        if (alive) setError(e.message);
      })
      .finally(() => {
        if (alive) {
          setLoading(false);
          setRefreshing(false);
        }
      });
    return () => {
      alive = false;
    };
  }, [tick, admin, tab]);
  useEffect(() => {
    const timer = window.setInterval(refresh, 5000);
    return () => window.clearInterval(timer);
  }, []);
  useEffect(() => {
    let alive = true;
    if (!selected) return;
    api<Point[]>(`/resources/gpus/${selected}/history`)
      .then((p) => {
        if (alive) setPoints(p);
      })
      .catch((e) => {
        if (alive) message.error(e.message);
      });
    return () => {
      alive = false;
    };
  }, [selected, tick]);
  /**
   * 统一执行当前资源写入并刷新观测/预约列表。
   */
  async function mutate(path: string, body: unknown) {
    setBusy(true);
    try {
      await api(path, { method: "POST", body: JSON.stringify(body) });
      refresh();
      message.success("已更新");
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  /**
   * 发起显式取消请求，最终是否取消以服务端状态为准。
   */
  function cancel(b: Booking, administration = false) {
    let reason = "";
    confirmAction(
      {
        title: administration ? "管理员取消预约" : "取消这笔预约？",
        content: administration ? (
          <Input.TextArea
            aria-label="取消原因"
            maxLength={160}
            onChange={(e) => (reason = e.target.value)}
            placeholder="填写处理原因"
          />
        ) : (
          "取消后，该未来时段可以再次登记。"
        ),
        okText: "确认取消",
        cancelText: "返回",
      },
      () =>
        api(`${administration ? "/admin" : ""}/reservations/${b.id}/cancel`, {
          method: "POST",
          body: JSON.stringify({ reason }),
        }),
      refresh,
    );
  }
  /**
   * 登记预约使用的现场核验结果。
   */
  function verify(b: Booking) {
    const gpu = gpus.find((g) => g.id === b.device_id);
    Modal.info({
      title: "核验实际占用",
      content: gpu ? (
        <>
          <p>
            {gpu.server_name} · GPU {gpu.gpu_index} ·{" "}
            {gpu.source === "MOCK" ? "模拟数据" : "真实采集"}
          </p>
          <p>
            {observations[fresh(gpu) ? gpu.observation : "UNKNOWN"]}；显存{" "}
            {gpu.memory_used_mib == null
              ? "未知"
              : (gpu.memory_used_mib / 1024).toFixed(2) + " GiB"}
          </p>
          <p>
            依据最近采样提供建议，不能由此识别任务所有者或保证独占。预约开始后可按实际情况记录使用结果。
          </p>
        </>
      ) : (
        "未收到该设备的可用采样"
      ),
    });
  }
  /**
   * 登记实验提前结束，释放后续预约区间。
   */
  function finish(b: Booking) {
    confirmAction(
      {
        title: "结束使用并释放剩余预约？",
        content: "记录实验已完成，并立即开放还未开始的剩余时间。实际运行的GPU进程由你自行结束。",
        okText: "结束并释放",
        cancelText: "继续使用",
      },
      () =>
        api(`/reservations/${b.id}/usage`, {
          method: "POST",
          body: JSON.stringify({ status: "USED" }),
        }),
      () => {
        refresh();
        message.success("已结束使用，剩余预约时间已释放");
      },
    );
  }
  /**
   * 提交新的结束时间，冲突时保留原预约。
   */
  function extend(b: Booking) {
    let extra = Math.min(4, 168 - b.duration_hours);
    confirmAction(
      {
        title: "延长这次实验预约",
        content: (
          <>
            <p>当前结束时间：{time(b.end_at)}</p>
            <Space>
              <Text>再使用</Text>
              <InputNumber
                aria-label="续约小时"
                min={0.5}
                max={168 - b.duration_hours}
                step={0.5}
                defaultValue={extra}
                onChange={(v) => {
                  if (v != null) extra = v;
                }}
              />
              <Text>小时</Text>
            </Space>
            <p>后续时间全部可用时才会续约，失败保留原预约。</p>
          </>
        ),
        okText: "确认续约",
        cancelText: "返回",
      },
      () =>
        api(`/reservations/${b.id}/extend`, {
          method: "POST",
          body: JSON.stringify({
            expectedEnd: b.end_at,
            to: new Date(Date.parse(b.end_at) + extra * 3600000).toISOString(),
          }),
        }),
      () => {
        refresh();
        message.success("已续约，仍是一条实验预约");
      },
    );
  }
  /**
   * 打开资源配置的新建表单。
   */
  function openCreate(kind: "server" | "device" | "period" | "close" | "reopen") {
    form.resetFields();
    form.setFieldsValue({
      serverId: servers.find((s) => s.source === "REAL")?.id,
      deviceId: selected,
      model: "NVIDIA GeForce RTX 5090",
      memoryTotalMiB: 32604,
      index: 0,
    });
    setCreate(kind);
  }
  /**
   * 提交当前草稿；成功后刷新数据，失败保留输入供继续修改。
   */
  async function save() {
    const v = await form.validateFields();
    setBusy(true);
    try {
      if (create === "server")
        await api("/admin/gpu-servers", { method: "POST", body: JSON.stringify(v) });
      else if (create === "device")
        await api("/admin/gpus", { method: "POST", body: JSON.stringify(v) });
      else
        await api(`/admin/gpus/${v.deviceId}/${create === "period" ? "slots" : "period-enabled"}`, {
          method: "POST",
          body: JSON.stringify({
            ...(create !== "period" ? { enabled: create === "reopen" } : {}),
            from: new Date(v.range[0].format("YYYY-MM-DDTHH:mm:ss") + "+08:00").toISOString(),
            to: new Date(v.range[1].format("YYYY-MM-DDTHH:mm:ss") + "+08:00").toISOString(),
          }),
        });
      setCreate(undefined);
      message.success("已保存");
      refresh();
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  const bookingTable = (rows: Booking[], administration = false) => (
    <Table<Booking>
      rowKey="id"
      dataSource={rows}
      pagination={{ pageSize: 8 }}
      scroll={{ x: 1000 }}
      columns={[
        {
          title: "设备 / 时间",
          render: (_, b) => (
            <>
              <Text strong>
                {b.server_name} · GPU {b.gpu_index}
              </Text>
              <br />
              <Tag>{b.source === "MOCK" ? "模拟设备" : "真实设备"}</Tag>
              <Text>
                {time(b.start_at)} → {time(b.end_at)} · {b.duration_hours ?? 0.5} 小时
              </Text>
              {b.purpose && <p>{b.purpose}</p>}
              {b.finished_at && (
                <p>
                  <Text type="secondary">实际结束 {time(b.finished_at)}</Text>
                </p>
              )}
              {administration && <p>用户 {b.user_id}</p>}
            </>
          ),
        },
        {
          title: "预约状态",
          render: (_, b) => (
            <>
              <Tag
                color={
                  b.status === "CONFIRMED"
                    ? "green"
                    : b.status === "PENDING"
                      ? "blue"
                      : b.status === "REJECTED"
                        ? "red"
                        : "default"
                }
              >
                {states[b.status]}
              </Tag>
              <p>{b.reason || b.cancel_reason}</p>
              <Text type="secondary">{usages[b.usage_status]}</Text>
            </>
          ),
        },
        {
          title: "操作",
          width: 420,
          render: (_, b) => (
            <Space wrap size={0}>
              <Button type="link" onClick={() => verify(b)}>
                核验占用
              </Button>
              {!administration &&
                b.status === "CONFIRMED" &&
                b.duration_hours < 168 &&
                Date.parse(b.end_at) > Date.now() && (
                  <Button type="link" disabled={busy} onClick={() => extend(b)}>
                    续约
                  </Button>
                )}
              {["PENDING", "CONFIRMED"].includes(b.status) && (
                <Button
                  type="link"
                  danger
                  disabled={busy || (!administration && Date.parse(b.start_at) <= Date.now())}
                  onClick={() => cancel(b, administration)}
                >
                  取消预约
                </Button>
              )}
              {!administration &&
                b.status === "CONFIRMED" &&
                Date.parse(b.start_at) <= Date.now() && (
                  <>
                    <Button
                      type="link"
                      disabled={busy || !["NOT_STARTED", "IN_USE"].includes(b.usage_status)}
                      onClick={() => mutate(`/reservations/${b.id}/usage`, { status: "IN_USE" })}
                    >
                      开始使用
                    </Button>
                    <Button type="link" disabled={busy} onClick={() => finish(b)}>
                      结束并释放
                    </Button>
                    <Button
                      type="link"
                      disabled={busy}
                      onClick={() => mutate(`/reservations/${b.id}/usage`, { status: "CONFLICT" })}
                    >
                      占用受阻
                    </Button>
                    <Button
                      type="link"
                      disabled={busy}
                      onClick={() => mutate(`/reservations/${b.id}/usage`, { status: "NOT_USED" })}
                    >
                      未使用并释放
                    </Button>
                  </>
                )}
            </Space>
          ),
        },
      ]}
    />
  );
  return (
    <>
      <div className="pageHead">
        <div>
          <div className="eyebrow">COMPUTE RESOURCES</div>
          <Title level={2}>算力中心</Title>
          <Text type="secondary">查看显卡状态、登记使用时段，并核验计划与实际占用 · 北京时间</Text>
        </div>
        <Button aria-label="刷新" icon={<ReloadOutlined />} loading={refreshing} onClick={refresh}>
          刷新
        </Button>
      </div>
      {error && <Alert type="error" showIcon message={error} style={{ marginBottom: 16 }} />}
      {servers.some((s) => s.source === "MOCK") && (
        <Alert
          className="gpuSourceAlert"
          type="info"
          showIcon
          message="模拟数据 · 一台服务器，五张 RTX 5090"
          description="演示服务器的指标由场景模拟器产生；预约登记、权限校验与冲突处理实际执行。登记成功不代表显卡独占，到时仍需核验实际占用。"
        />
      )}
      {!loading && !demo && (
        <Alert
          className="gpuSourceAlert"
          type="info"
          showIcon
          message={gpus.length ? "真实 GPU 观测" : "等待实验室 GPU 上报"}
          description="数据来自服务器 NVIDIA 驱动，超过 90 秒未上报将显示未知。预约登记后仍需核验实际占用。"
        />
      )}
      {loading ? (
        <Spin />
      ) : (
        <Tabs
          activeKey={tab}
          onChange={(value) => setSearch({ tab: value })}
          items={[
            {
              key: "overview",
              label: "GPU 状态",
              children: (
                <>
                  <div className="gpuSummary">
                    <Card>
                      <Text type="secondary">登记显卡</Text>
                      <strong>{gpus.length} 张</strong>
                    </Card>
                    <Card>
                      <Text type="secondary">当前较空闲</Text>
                      <strong>
                        {gpus.filter((g) => fresh(g) && g.observation === "LIKELY_IDLE").length} 张
                      </strong>
                    </Card>
                    <Card>
                      <Text type="secondary">检测到占用</Text>
                      <strong>
                        {gpus.filter((g) => fresh(g) && g.observation === "BUSY").length} 张
                      </strong>
                    </Card>
                    <Card>
                      <Text type="secondary">未知 / 数据过期</Text>
                      <strong>{gpus.filter((g) => !fresh(g)).length} 张</strong>
                    </Card>
                  </div>
                  <div className="gpuCards">
                    {gpus.map((g) => (
                      <Card
                        key={g.id}
                        className={selected === g.id ? "gpuCard selected" : "gpuCard"}
                        title={
                          <Space>
                            <ThunderboltOutlined />
                            GPU {g.gpu_index}
                            <Tag color={g.source === "MOCK" ? "blue" : "green"}>
                              {g.source === "MOCK" ? "模拟" : "真实"}
                            </Tag>
                          </Space>
                        }
                        extra={
                          <Tag
                            color={
                              !fresh(g)
                                ? "default"
                                : g.observation === "BUSY"
                                  ? "orange"
                                  : g.observation === "LIKELY_IDLE"
                                    ? "green"
                                    : "blue"
                            }
                          >
                            {observations[fresh(g) ? g.observation : "UNKNOWN"]}
                          </Tag>
                        }
                      >
                        <Text strong>{g.model}</Text>
                        <p>
                          <Text type="secondary">{g.server_name}</Text>
                        </p>
                        <div className={!fresh(g) ? "gpuStale" : ""}>
                          <div>
                            显存{" "}
                            {g.memory_used_mib == null
                              ? "—"
                              : (g.memory_used_mib / 1024).toFixed(2)}{" "}
                            / {(g.memory_total_mib / 1024).toFixed(2)} GiB
                          </div>
                          <Progress
                            percent={Math.round(
                              ((g.memory_used_mib || 0) / g.memory_total_mib) * 100,
                            )}
                            showInfo={false}
                            strokeColor={fresh(g) ? "#315da8" : "#b8c1ce"}
                          />
                          <div className="gpuMetrics">
                            <span>
                              利用率 <b>{g.utilization_percent ?? "—"}%</b>
                            </span>
                            <span>
                              温度 <b>{g.temperature_c ?? "—"}°C</b>
                            </span>
                            <span>
                              功耗 <b>{g.power_w ?? "—"} W</b>
                            </span>
                            <span>
                              风扇 <b>{g.fan_percent ?? "—"}%</b>
                            </span>
                          </div>
                        </div>
                        <p>
                          <Text type="secondary">
                            {g.received_at ? `最近上报 ${time(g.received_at)}` : "等待首次上报"}
                            {!fresh(g) && g.received_at ? " · 旧值仅供参考" : ""}
                          </Text>
                        </p>
                        <Space>
                          <Button onClick={() => setSelected(g.id)}>查看趋势</Button>
                          <Button
                            type="primary"
                            disabled={!g.enabled || !g.server_enabled}
                            onClick={() => {
                              setSelected(g.id);
                              setSearch({ tab: "slots" });
                            }}
                          >
                            预约这张显卡
                          </Button>
                        </Space>
                      </Card>
                    ))}
                  </div>
                  {!gpus.length && (
                    <Empty description="尚无已登记显卡，请启动服务器上的 GPU 采集器" />
                  )}
                  {current && (
                    <Card
                      className="gpuHistory"
                      title={`${current.server_name} · GPU ${current.gpu_index} 历史趋势`}
                    >
                      <Trend points={points} total={current.memory_total_mib} />
                    </Card>
                  )}
                </>
              ),
            },
            {
              key: "slots",
              label: "预约实验",
              children: (
                <ExperimentBooking
                  gpus={gpus}
                  selected={selected}
                  onSelect={setSelected}
                  userId={userId}
                  admin={admin}
                  refreshKey={tick}
                  onManage={() => openCreate("period")}
                  onSubmitted={() => {
                    refresh();
                    setSearch({ tab: "mine" });
                  }}
                />
              ),
            },
            {
              key: "mine",
              label: (
                <>
                  我的预约{" "}
                  {bookings.some((b) => b.status === "PENDING") && <Tag color="blue">确认中</Tag>}
                </>
              ),
              children: bookingTable(bookings),
            },
            ...(admin
              ? [
                  {
                    key: "manage",
                    label: "GPU 管理",
                    children: (
                      <>
                        {demo && (
                          <Card title="模拟场景">
                            <Space wrap>
                              <Select
                                aria-label="模拟场景"
                                value={demo?.scenario}
                                style={{ minWidth: 230 }}
                                disabled={busy || !demo}
                                options={scenarios}
                                onChange={(value) =>
                                  mutate("/admin/gpu-scenario", { scenario: value })
                                }
                              />
                              <Text type="secondary">
                                场景变化在下一次采样后可见；失联需超过90秒后判定，单卡失败仅影响 GPU
                                3。
                              </Text>
                            </Space>
                          </Card>
                        )}
                        <div className="gpuFilters">
                          <Button onClick={() => openCreate("server")}>登记真实服务器</Button>
                          <Button onClick={() => openCreate("device")}>添加真实显卡</Button>
                          <Button type="primary" onClick={() => openCreate("period")}>
                            发布开放时间
                          </Button>
                          <Button onClick={() => openCreate("close")}>关闭一段时间</Button>
                          <Button onClick={() => openCreate("reopen")}>重新开放时间</Button>
                        </div>
                        <Table<Gpu>
                          rowKey="id"
                          dataSource={gpus}
                          pagination={false}
                          scroll={{ x: 900 }}
                          columns={[
                            {
                              title: "设备",
                              render: (_, g) => (
                                <>
                                  {g.server_name} · GPU {g.gpu_index}
                                  <br />
                                  <Text type="secondary">{g.gpu_uuid}</Text>
                                </>
                              ),
                            },
                            {
                              title: "来源",
                              render: (_, g) => (
                                <Tag>{g.source === "MOCK" ? "模拟设备" : "真实设备"}</Tag>
                              ),
                            },
                            {
                              title: "状态",
                              render: (_, g) => (
                                <Tag color={g.enabled ? "green" : "default"}>
                                  {g.enabled ? "已启用" : "已停用"}
                                </Tag>
                              ),
                            },
                            {
                              title: "操作",
                              render: (_, g) => (
                                <Button
                                  type="link"
                                  disabled={busy}
                                  onClick={() =>
                                    mutate(`/admin/gpus/${g.id}/enabled`, { enabled: !g.enabled })
                                  }
                                >
                                  {g.enabled ? "停用" : "启用"}
                                </Button>
                              ),
                            },
                          ]}
                        />
                        <Title level={4} style={{ marginTop: 30 }}>
                          全部预约
                        </Title>
                        {bookingTable(all, true)}
                      </>
                    ),
                  },
                ]
              : []),
          ]}
        />
      )}
      <Modal
        open={!!create}
        title={
          create === "server"
            ? "登记真实服务器"
            : create === "device"
              ? "添加真实显卡"
              : create === "close"
                ? "关闭一段时间"
                : create === "reopen"
                  ? "重新开放时间"
                  : "发布开放时间"
        }
        okText="保存"
        cancelText="取消"
        confirmLoading={busy}
        onCancel={() => setCreate(undefined)}
        onOk={save}
        destroyOnClose
      >
        <Form layout="vertical" form={form} style={{ marginTop: 20 }}>
          {create === "server" ? (
            <>
              <Form.Item
                name="id"
                label="服务器标识"
                rules={[{ required: true, pattern: /^[A-Za-z0-9_-]{1,80}$/ }]}
              >
                <Input placeholder="lab-gpu-01" />
              </Form.Item>
              <Form.Item name="name" label="服务器名称" rules={[{ required: true, max: 100 }]}>
                <Input />
              </Form.Item>
            </>
          ) : create === "device" ? (
            <>
              <Form.Item name="serverId" label="真实服务器" rules={[{ required: true }]}>
                <Select
                  options={servers
                    .filter((s) => s.source === "REAL")
                    .map((s) => ({ value: s.id, label: s.name }))}
                />
              </Form.Item>
              <Form.Item name="uuid" label="GPU UUID" rules={[{ required: true }]}>
                <Input placeholder="从 nvidia-smi 读取 GPU-..." />
              </Form.Item>
              <Form.Item name="index" label="显卡编号" rules={[{ required: true }]}>
                <InputNumber min={0} max={255} />
              </Form.Item>
              <Form.Item name="model" label="显卡型号" rules={[{ required: true, max: 120 }]}>
                <Input />
              </Form.Item>
              <Form.Item name="memoryTotalMiB" label="总显存 MiB" rules={[{ required: true }]}>
                <InputNumber min={1} max={1048576} />
              </Form.Item>
            </>
          ) : (
            <>
              <Form.Item name="deviceId" label="显卡" rules={[{ required: true }]}>
                <Select
                  options={gpus.map((g) => ({
                    value: g.id,
                    label: `${g.server_name} · GPU ${g.gpu_index}`,
                  }))}
                />
              </Form.Item>
              <Form.Item name="range" label="开放时间范围（北京时间）" rules={[{ required: true }]}>
                <DatePicker.RangePicker
                  showTime={{ format: "HH:mm", minuteStep: 30 }}
                  format="YYYY-MM-DD HH:mm"
                />
              </Form.Item>
              <Text type="secondary">
                按时间范围调整开放安排，已存在的有效预约需要先处理。新发布不会覆盖已有的关闭设置。
              </Text>
            </>
          )}
        </Form>
      </Modal>
    </>
  );
}
