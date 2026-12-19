/**
 * 我的打卡页面与社区小卡片。共享打卡数据，展示当前可执行动作、当天总时长及分段时间线。
 * 按钮行为以服务端返回的状态/版本为准；打开 PunchDialog 才获取本次定位并确认授权。
 */
import { useEffect, useRef, useState } from "react";
import { Alert, Button, Card, DatePicker, Space, Spin, Tag, Typography, message } from "antd";
import {
  ClockCircleOutlined,
  LoginOutlined,
  LogoutOutlined,
  ReloadOutlined,
} from "@ant-design/icons";
import { Link } from "react-router-dom";
import dayjs from "dayjs";
import { api } from "../api";
import AttendanceCalendar from "./AttendanceCalendar";
import AttendanceTimeline from "./AttendanceTimeline";
import PunchDialog from "./PunchDialog";
import {
  duration,
  liveTotal,
  preciseTime,
  siteDay,
  type Attendance as AttendanceData,
} from "./types";
import { useAttendance, useAttendanceClock } from "./useAttendance";
const { Title, Text, Paragraph } = Typography;

/**
 * 渲染PunchButton组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
function PunchButton({
  data,
  disabled,
  onClick,
}: {
  data: AttendanceData;
  disabled?: boolean;
  onClick: () => void;
}) {
  const action = data.state === "IN" ? "签退" : "签到";
  return (
    <Button
      aria-label={action}
      type="primary"
      size="large"
      block
      disabled={disabled}
      icon={data.state === "IN" ? <LogoutOutlined /> : <LoginOutlined />}
      onClick={onClick}
    >
      {action}
    </Button>
  );
}
/**
 * 渲染AttendanceMiniCard组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export function AttendanceMiniCard() {
  const { data, setData, error, loading, refresh } = useAttendance("/attendance/me");
  const serverNow = useAttendanceClock(data),
    [modal, setModal] = useState<AttendanceData | null>(null);
  const boundary = useRef("");
  useEffect(() => {
    if (
      data &&
      siteDay(serverNow) !== siteDay(data.serverNow) &&
      boundary.current !== siteDay(serverNow)
    ) {
      boundary.current = siteDay(serverNow);
      refresh();
    }
  }, [serverNow, data]);
  return (
    <Card
      title={
        <Space>
          <ClockCircleOutlined />
          今日打卡
        </Space>
      }
      className="attendanceMini"
    >
      {error && (
        <Alert type="error" message={error} action={<Button onClick={refresh}>重试</Button>} />
      )}{" "}
      {!data ? (
        loading && <Spin />
      ) : (
        <>
          <Tag color={data.state === "IN" ? "blue" : "default"}>
            {data.state === "IN"
              ? "签到中，只能签退"
              : data.version === 0
                ? "尚未签到，可开始打卡"
                : "已签退，可再次签到"}
          </Tag>
          <div className="attendanceMiniTotal">
            <Text type="secondary">今日累计</Text>
            <strong>{duration(liveTotal(data, serverNow))}</strong>
          </div>
          <PunchButton data={data} disabled={loading} onClick={() => setModal(data)} />
          {data.activeSession && (
            <p>
              <Text type="secondary">本段开始 {preciseTime(data.activeSession.checkInAt)}</Text>
            </p>
          )}
          <p className="attendanceFootnote">打卡时获取本次位置，只供本人和管理员查看。</p>
          <Link to="/attendance">查看时间线与历史 →</Link>
        </>
      )}
      <PunchDialog
        data={modal}
        onClose={() => setModal(null)}
        onSaved={(value) => {
          if (value) setData(value);
          refresh();
          window.dispatchEvent(new Event("attendance-changed"));
        }}
      />
    </Card>
  );
}
/**
 * 渲染Attendance组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function Attendance() {
  const [date, setDate] = useState<string>(),
    [modal, setModal] = useState<AttendanceData | null>(null),
    [loadingMore, setLoadingMore] = useState(false);
  const { data, setData, loading, error, refresh } = useAttendance(
    "/attendance/me" + (date ? "?date=" + date : ""),
  );
  const serverNow = useAttendanceClock(data),
    today = data ? siteDay(serverNow) : siteDay(Date.now()),
    boundary = useRef("");
  useEffect(() => {
    if (
      data &&
      !date &&
      siteDay(serverNow) !== siteDay(data.serverNow) &&
      boundary.current !== siteDay(serverNow)
    ) {
      boundary.current = siteDay(serverNow);
      refresh();
    }
  }, [serverNow, date, data]);
  /**
   * 按当前游标加载下一页并合并已加载记录。
   */
  async function more() {
    if (!data?.nextCursor) return;
    setLoadingMore(true);
    try {
      const result = await api<AttendanceData>(
        `/attendance/me?date=${data.day}&before=${data.nextCursor}`,
      );
      setData((old) =>
        old
          ? {
              ...result,
              sessions: [
                ...old.sessions,
                ...result.sessions.filter((s) => !old.sessions.some((x) => x.id === s.id)),
              ],
            }
          : result,
      );
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setLoadingMore(false);
    }
  }
  return (
    <>
      <div className="pageHead communityPageHead">
        <div>
          <div className="eyebrow">MY ATTENDANCE</div>
          <Title level={2}>我的打卡</Title>
          <Paragraph type="secondary">每天可多次签到与签退，按北京时间累计每一段时间。</Paragraph>
        </div>
        <Space wrap>
          <DatePicker
            aria-label="打卡记录日期"
            allowClear={false}
            value={data ? dayjs(date || data.day) : undefined}
            disabledDate={(d) =>
              d.format("YYYY-MM-DD") > today || d.format("YYYY-MM-DD") < "2020-01-01"
            }
            onChange={(d) => d && setDate(d.format("YYYY-MM-DD"))}
          />
          <Button
            aria-label="刷新打卡"
            icon={<ReloadOutlined />}
            loading={loading}
            onClick={refresh}
          >
            刷新
          </Button>
        </Space>
      </div>
      {error && (
        <Alert
          type="error"
          showIcon
          message={error}
          action={<Button onClick={refresh}>重试</Button>}
          style={{ marginBottom: 20 }}
        />
      )}
      {!data ? (
        <Spin />
      ) : (
        <>
          <div className="attendanceSummary">
            <Card>
              <Text type="secondary">{data.day === today ? "今日" : "所选日期"}累计打卡时长</Text>
              <strong data-testid="attendance-total">{duration(liveTotal(data, serverNow))}</strong>
              <Text type="secondary">{data.day} · 跨夜时按零点切分</Text>
            </Card>
            <Card>
              <Text type="secondary">当前状态</Text>
              <strong>
                {data.state === "IN" ? "签到中" : data.version === 0 ? "未签到" : "已签退"}
              </strong>
              <Text type="secondary">
                {data.activeSession
                  ? `本段开始 ${preciseTime(data.activeSession.checkInAt)}`
                  : "当前没有进行中的时段"}
              </Text>
            </Card>
            <Card>
              <Text type="secondary">
                {data.state === "IN" ? "结束当前时段" : "开始下一段时间"}
              </Text>
              <PunchButton data={data} disabled={loading} onClick={() => setModal(data)} />
              <Text type="secondary">签到后只能签退；签退后可再次签到。</Text>
            </Card>
          </div>
          <div className="attendanceColumns">
            <section>
              <div className="attendanceSectionHead">
                <Title level={4}>{data.day} 打卡时间线</Title>
                <Text type="secondary">最新时段在前 · 精确服务器时间</Text>
              </div>
              <AttendanceTimeline
                data={data}
                serverNow={serverNow}
                loadingMore={loadingMore}
                onMore={more}
              />
            </section>
            <aside>
              <AttendanceCalendar onDate={setDate} />
              <Card title="定位与时间记录">
                <Paragraph>
                  每次打卡分别记录本次定位及设备报告的精度。定位失败时可以注明原因，管理员会看到“未获得定位”。
                </Paragraph>
                <Paragraph type="secondary">
                  定位信息只供本人和管理员查看。未签退时继续计时，不会在零点伪造签退；历史日签到不会自动推算时长。
                </Paragraph>
              </Card>
            </aside>
          </div>
        </>
      )}
      <PunchDialog
        data={modal}
        onClose={() => setModal(null)}
        onSaved={() => {
          refresh();
          window.dispatchEvent(new Event("attendance-changed"));
        }}
      />
    </>
  );
}
