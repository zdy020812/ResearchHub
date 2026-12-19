/**
 * 按完整实验区间登记预约的表单。开始时间和持续时长得到结束时间，连续开放视图帮助避开冲突。
 * 后台时段以30分钟计算，但用户只提交一次连续预约；确认前再次展示起止日期与总时长。
 */
import { useEffect, useRef, useState } from "react";
import {
  Alert,
  Button,
  Card,
  DatePicker,
  Empty,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Spin,
  Tag,
  Typography,
  message,
} from "antd";
import dayjs from "dayjs";
import utc from "dayjs/plugin/utc";
import { api } from "../api";
dayjs.extend(utc);
const { Title, Text } = Typography;
type Choice = {
  id: string;
  server_name: string;
  gpu_index: number;
  enabled: boolean;
  source: string;
  memory_total_mib: number;
  memory_used_mib: number | null;
  fresh: boolean;
  observation: string;
};
type Window = { start_at: string; end_at: string; status: string };
type Availability = {
  device_id: string;
  server_now: string;
  from: string;
  to: string;
  windows: Window[];
};
const site = (s: string) => dayjs(s).utcOffset(480);
const inputISO = (v: ReturnType<typeof dayjs>) =>
  new Date(v.second(0).millisecond(0).format("YYYY-MM-DDTHH:mm:ss") + "+08:00").toISOString();
const display = (s: string) => site(s).format("MM月DD日 HH:mm");
const duration = (hours: number) => `${Number(hours.toFixed(1))} 小时`;
const label: Record<string, string> = {
  OPEN: "可申请",
  BOOKED: "已有预约",
  CLOSED: "未开放",
  UNPUBLISHED: "未开放",
  USER_BOOKED: "与你的其他预约重叠",
};
const color: Record<string, string> = {
  OPEN: "#dce9fa",
  BOOKED: "#f5caa5",
  CLOSED: "#e5e8ee",
  UNPUBLISHED: "#e5e8ee",
  USER_BOOKED: "#c9b4eb",
};
const covers = (windows: Window[], from: number, to: number) =>
  windows.some(
    (w) => w.status === "OPEN" && Date.parse(w.start_at) <= from && Date.parse(w.end_at) >= to,
  );
/**
 * 渲染ExperimentBooking组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function ExperimentBooking({
  gpus,
  selected,
  onSelect,
  onSubmitted,
  refreshKey,
  userId,
  admin,
  onManage,
}: {
  gpus: Choice[];
  selected?: string;
  onSelect: (id: string) => void;
  onSubmitted: () => void;
  refreshKey: number;
  userId: number;
  admin: boolean;
  onManage: () => void;
}) {
  const [hours, setHours] = useState(12),
    [start, setStart] = useState(
      new Date((Math.floor(Date.now() / 1800000) + 1) * 1800000).toISOString(),
    ),
    [purpose, setPurpose] = useState("");
  const [data, setData] = useState<Record<string, Availability>>({}),
    [loading, setLoading] = useState(true),
    [error, setError] = useState(""),
    [busy, setBusy] = useState(false);
  const pending = useRef(false);
  const serial = useRef(0);
  const current = gpus.find((g) => g.id === selected),
    availability = selected ? data[selected] : undefined;
  useEffect(() => {
    let alive = true;
    if (!gpus.length) {
      setLoading(false);
      return;
    }
    const n = ++serial.current;
    Promise.all(gpus.map((g) => api<Availability>(`/resources/gpus/${g.id}/availability`)))
      .then((rows) => {
        if (alive && n === serial.current) {
          setData(Object.fromEntries(rows.map((r) => [r.device_id, r])));
          setError("");
        }
      })
      .catch((e) => {
        if (alive) setError(e.message);
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => {
      alive = false;
    };
  }, [gpus.map((g) => g.id).join(","), refreshKey]);
  const from = Date.parse(start),
    to = from + hours * 3600000,
    end = new Date(to).toISOString();
  const serverNow = availability ? Date.parse(availability.server_now) : Date.now();
  const aligned = from % 1800000 === 0 && Number.isInteger(hours * 2);
  const valid =
    aligned &&
    !!current?.enabled &&
    from > serverNow &&
    !!availability &&
    covers(availability.windows, from, to);
  const conflict = availability?.windows.find(
    (w) => Date.parse(w.start_at) < to && Date.parse(w.end_at) > from && w.status !== "OPEN",
  );
  const candidates = (availability?.windows || [])
    .filter((w) => w.status === "OPEN")
    .map((w) => ({
      from: Math.max(Date.parse(w.start_at), from > serverNow ? from : 0),
      to: Date.parse(w.end_at),
    }))
    .filter((w) => w.to - w.from >= hours * 3600000)
    .slice(0, 3);
  const alternatives = gpus.filter(
    (g) => g.id !== selected && g.enabled && covers(data[g.id]?.windows || [], from, to),
  );
  /**
   * 按预约粒度选择一个可用的近期开启时间。
   */
  function soon() {
    const w = availability?.windows.find(
      (w) =>
        w.status === "OPEN" && Date.parse(w.end_at) - Date.parse(w.start_at) >= hours * 3600000,
    );
    if (w) setStart(w.start_at);
    else message.info("未来7天没有足够长的连续开放时间，可尝试其他显卡或较短时长");
  }
  /**
   * 提交当前表单，避免重复操作并处理服务端错误。
   */
  async function submit() {
    if (!valid || pending.current) return;
    pending.current = true;
    setBusy(true);
    const payload = { deviceId: selected, from: start, to: end, purpose: purpose.trim() };
    const storage = `gpu-experiment:${userId}:${JSON.stringify(payload)}`;
    let intent = sessionStorage.getItem(storage);
    if (!intent) {
      intent = crypto.randomUUID();
      sessionStorage.setItem(storage, intent);
    }
    try {
      await api("/reservations", {
        method: "POST",
        headers: { "Idempotency-Key": intent },
        body: JSON.stringify(payload),
      });
      sessionStorage.removeItem(storage);
      message.success("整段预约已提交，请在我的预约查看确认结果");
      onSubmitted();
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setBusy(false);
      pending.current = false;
    }
  }
  /**
   * 确认当前表单摘要后提交业务请求。
   */
  function confirm() {
    Modal.confirm({
      title: "确认这次实验预约",
      content: (
        <>
          <p>
            {current?.server_name} · GPU {current?.gpu_index}
          </p>
          <p>
            {display(start)} → {display(end)}
          </p>
          <p>
            预计使用 {duration(hours)}
            {purpose ? ` · ${purpose}` : ""}
          </p>
          <p>整段时间一起确认，预约结果将在“我的预约”中显示。</p>
        </>
      ),
      okText: "确认整段预约",
      cancelText: "继续调整",
      onOk: submit,
    });
  }
  return (
    <div className="experimentBooking">
      <div className="experimentHeading">
        <div>
          <Title level={4}>预约一次完整实验</Title>
          <Text type="secondary">选好显卡、开始时间和预计时长，一次提交即可跨天预约。</Text>
        </div>
        {admin && <Button onClick={onManage}>管理开放时间</Button>}
      </div>
      {error && <Alert type="error" showIcon message={error} />}
      <div className="experimentColumns">
        <Card className="experimentForm">
          <label htmlFor="experiment-gpu">使用哪张显卡</label>
          <Select
            id="experiment-gpu"
            aria-label="实验显卡"
            value={selected}
            onChange={onSelect}
            options={gpus.map((g) => ({
              value: g.id,
              label: `${g.server_name} · GPU ${g.gpu_index}`,
              disabled: !g.enabled,
            }))}
          />
          <label htmlFor="experiment-name">
            实验名称 <Text type="secondary">（选填，便于之后查找）</Text>
          </label>
          <Input
            id="experiment-name"
            aria-label="实验名称"
            placeholder="例如：模型微调、消融实验"
            maxLength={120}
            value={purpose}
            onChange={(e) => setPurpose(e.target.value)}
          />
          <div className="experimentStartLabel">
            <label htmlFor="experiment-start">计划开始时间</label>
            <Button type="link" onClick={soon}>
              最近可预约时间
            </Button>
          </div>
          <DatePicker
            id="experiment-start"
            aria-label="实验开始时间"
            value={site(start)}
            showTime={{ format: "HH:mm", minuteStep: 30 }}
            format="YYYY-MM-DD HH:mm"
            allowClear={false}
            onChange={(v) => v && setStart(inputISO(v))}
          />
          <label>预计运行多久</label>
          <div className="durationPresets">
            {[4, 8, 12, 24, 48].map((h) => (
              <Button
                key={h}
                type={hours === h ? "primary" : "default"}
                onClick={() => setHours(h)}
              >
                {h} 小时
              </Button>
            ))}
          </div>
          <Space wrap>
            <InputNumber
              aria-label="预计运行小时"
              value={hours}
              min={0.5}
              max={168}
              step={0.5}
              precision={1}
              onChange={(v) => v != null && v >= 0.5 && v <= 168 && setHours(v)}
            />
            <Text>小时</Text>
            <Text type="secondary">可自定义，单次最长7天</Text>
          </Space>
          <label htmlFor="experiment-end">预计结束时间</label>
          <DatePicker
            id="experiment-end"
            aria-label="实验结束时间"
            value={site(end)}
            showTime={{ format: "HH:mm", minuteStep: 30 }}
            format="YYYY-MM-DD HH:mm"
            allowClear={false}
            onChange={(v) => {
              if (v) {
                const h = dayjs(inputISO(v)).diff(site(start), "minute") / 60;
                if (h >= 0.5 && h <= 168) setHours(h);
                else message.info("结束时间须晚于开始，时长最长7天");
              }
            }}
          />
        </Card>
        <Card className="experimentSummary">
          <Tag color={current?.source === "MOCK" ? "blue" : "green"}>
            {current?.source === "MOCK" ? "模拟设备" : "真实设备"}
          </Tag>
          <Title level={4}>这次实验的预约</Title>
          <Text strong>
            {current?.server_name} · GPU {current?.gpu_index}
          </Text>
          <div className="experimentDates">
            <div>
              <Text type="secondary">开始</Text>
              <strong>{display(start)}</strong>
            </div>
            <span>↓</span>
            <div>
              <Text type="secondary">结束</Text>
              <strong>{display(end)}</strong>
            </div>
          </div>
          <div className="experimentDuration">
            连续使用 <strong>{duration(hours)}</strong>
          </div>
          {loading ? (
            <Spin />
          ) : valid ? (
            <Alert
              type="success"
              showIcon
              message="所选时间连续开放，可以提交预约"
              description="提交后后台将再次核对，整段一起成功或一起失败。"
            />
          ) : (
            <Alert
              type="warning"
              showIcon
              message={
                !aligned
                  ? "请选择整点/半点开始，时长以0.5小时递增"
                  : from <= serverNow
                    ? "开始时间已过去，请重新选择"
                    : "这段时间无法完整预约"
              }
              description={
                conflict
                  ? `${display(conflict.start_at)} — ${display(conflict.end_at)}：${label[conflict.status] || "不可用"}`
                  : "所选范围未完整开放，或超出了未来7天的查询范围。"
              }
            />
          )}
          <Button
            className="experimentSubmit"
            type="primary"
            size="large"
            disabled={!valid || !!error || busy}
            loading={busy}
            onClick={confirm}
          >
            提交整段预约
          </Button>
          <Text type="secondary" className="experimentNote">
            开始前可整段取消，运行中可续约或提前结束。到时请核验实际占用，平台登记不保证硬件独占。
          </Text>
        </Card>
      </div>
      {!loading && !valid && (
        <Card className="experimentAlternatives" title="换一个可用方案">
          {alternatives.length > 0 && (
            <>
              <p>保持相同起止时间，可改用：</p>
              <Space wrap>
                {alternatives.map((g) => (
                  <Button key={g.id} onClick={() => onSelect(g.id)}>
                    GPU {g.gpu_index} · {g.server_name}
                  </Button>
                ))}
              </Space>
            </>
          )}
          {candidates.length > 0 && (
            <>
              <p>继续使用当前显卡，可改为：</p>
              <Space wrap>
                {candidates.map((w) => (
                  <Button key={w.from} onClick={() => setStart(new Date(w.from).toISOString())}>
                    {display(new Date(w.from).toISOString())} 开始 · {duration(hours)}
                  </Button>
                ))}
              </Space>
            </>
          )}
          {!alternatives.length && !candidates.length && (
            <Empty description="未来7天暂无满足该时长的连续窗口，请调整时间或联系管理员开放资源" />
          )}
        </Card>
      )}
      <Card
        className="experimentCalendar"
        title="未来7天的使用安排"
        extra={<Text type="secondary">北京时间</Text>}
      >
        {availability ? (
          <>
            <div className="availabilityLegend">
              <span>
                <i style={{ background: color.OPEN }} />
                可申请
              </span>
              <span>
                <i style={{ background: color.BOOKED }} />
                已有预约
              </span>
              <span>
                <i style={{ background: color.USER_BOOKED }} />
                我的其他预约
              </span>
              <span>
                <i style={{ background: color.CLOSED }} />
                未开放
              </span>
              <span>
                <i className="selectionLegend" />
                本次选择
              </span>
            </div>
            {Array.from({ length: 8 }, (_, i) =>
              site(availability.from).startOf("day").add(i, "day"),
            )
              .filter((day) => day.valueOf() < Date.parse(availability.to))
              .map((day) => {
                const a = day.valueOf(),
                  b = day.add(1, "day").valueOf();
                const pieces = availability.windows.filter(
                  (w) => Date.parse(w.start_at) < b && Date.parse(w.end_at) > a,
                );
                const selFrom = Math.max(a, from),
                  selTo = Math.min(b, to);
                return (
                  <div className="availabilityDay" key={a}>
                    <Text>
                      {day.format("MM-DD")}
                      <small>
                        {new Date(day.toISOString()).toLocaleDateString("zh-CN", {
                          timeZone: "Asia/Shanghai",
                          weekday: "short",
                        })}
                      </small>
                    </Text>
                    <svg
                      viewBox="0 0 1000 34"
                      role="img"
                      aria-label={`${day.format("MM月DD日")}开放与占用时间`}
                    >
                      <rect width="1000" height="26" y="4" fill="#f0f2f5" rx="4" />
                      {pieces.map((w) => {
                        const x = ((Math.max(a, Date.parse(w.start_at)) - a) / 86400000) * 1000,
                          width =
                            ((Math.min(b, Date.parse(w.end_at)) -
                              Math.max(a, Date.parse(w.start_at))) /
                              86400000) *
                            1000;
                        return (
                          <rect
                            key={w.start_at}
                            x={x}
                            y="4"
                            width={width}
                            height="26"
                            fill={color[w.status]}
                          >
                            <title>
                              {display(w.start_at)} → {display(w.end_at)} · {label[w.status]}
                            </title>
                          </rect>
                        );
                      })}
                      {selTo > selFrom && (
                        <rect
                          x={((selFrom - a) / 86400000) * 1000}
                          width={((selTo - selFrom) / 86400000) * 1000}
                          y="2"
                          height="30"
                          fill="none"
                          stroke="#315da8"
                          strokeWidth="3"
                        />
                      )}
                    </svg>
                  </div>
                );
              })}
            <div className="availabilityHours">
              <span>00:00</span>
              <span>06:00</span>
              <span>12:00</span>
              <span>18:00</span>
              <span>24:00</span>
            </div>
          </>
        ) : (
          <Empty description="正在读取开放时间" />
        )}
      </Card>
    </div>
  );
}
