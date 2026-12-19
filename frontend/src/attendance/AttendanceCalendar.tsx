/**
 * 打卡月历展示与月份切换。只负责日期与签到标记的呈现，不在浏览器补造旧记录的定位或时长。
 * 自然日采用业务约定的北京时间，和浏览器所在时区分开。
 */
import { useEffect, useState } from "react";
import { Alert, Button, Card, Space, Spin, Typography } from "antd";
import { api } from "../api";
import type { Checkins } from "../community/types";
/**
 * 渲染AttendanceCalendar组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function AttendanceCalendar({ onDate }: { onDate: (date: string) => void }) {
  const [month, setMonth] = useState(""),
    [data, setData] = useState<Checkins>(),
    [error, setError] = useState(""),
    [tick, setTick] = useState(0);
  useEffect(() => {
    let alive = true;
    api<Checkins>("/checkins" + (month ? "?month=" + month : ""))
      .then((value) => {
        if (alive) {
          setData(value);
          setError("");
        }
      })
      .catch((e) => {
        if (alive) setError(e.message);
      });
    return () => {
      alive = false;
    };
  }, [month, tick]);
  useEffect(() => {
    const changed = () => setTick((v) => v + 1);
    window.addEventListener("attendance-changed", changed);
    return () => window.removeEventListener("attendance-changed", changed);
  }, []);
  /**
   * 切换所展示月份，重新查询对应月历。
   */
  function move(delta: number) {
    if (!data) return;
    const [year, value] = data.month.split("-").map(Number);
    const date = new Date(Date.UTC(year, value - 1 + delta));
    setMonth(`${date.getUTCFullYear()}-${String(date.getUTCMonth() + 1).padStart(2, "0")}`);
  }
  return (
    <Card title="打卡日历">
      {error ? (
        <Alert
          type="error"
          message={error}
          action={<Button onClick={() => setTick((v) => v + 1)}>重试</Button>}
        />
      ) : data ? (
        <>
          <div className="communityCalendarHead">
            <Button
              aria-label="上月"
              size="small"
              disabled={data.month === "2020-01"}
              onClick={() => move(-1)}
            >
              上月
            </Button>
            <Typography.Text>{data.month}</Typography.Text>
            <Button
              aria-label="下月"
              size="small"
              disabled={data.month === data.today.slice(0, 7)}
              onClick={() => move(1)}
            >
              下月
            </Button>
          </div>
          <div className="attendanceMonth" aria-label="打卡日历">
            {["一", "二", "三", "四", "五", "六", "日"].map((d) => (
              <span key={d} className="weekday">
                {d}
              </span>
            ))}
            {Array.from(
              { length: (new Date(data.month + "-01T00:00:00Z").getUTCDay() + 6) % 7 },
              (_, i) => (
                <span key={`empty-${i}`} />
              ),
            )}
            {Array.from(
              {
                length: new Date(
                  Number(data.month.slice(0, 4)),
                  Number(data.month.slice(5)),
                  0,
                ).getDate(),
              },
              (_, i) => {
                const day = data.month + "-" + String(i + 1).padStart(2, "0");
                return (
                  <Button
                    type="text"
                    size="small"
                    key={day}
                    className={data.days.includes(i + 1) ? "signed" : ""}
                    disabled={day > data.today}
                    onClick={() => onDate(day)}
                    title={`${day}${data.days.includes(i + 1) ? " 有打卡记录" : ""}`}
                  >
                    {i + 1}
                  </Button>
                );
              },
            )}
          </div>
          <Space wrap>
            <Typography.Text>本月 {data.monthTotal} 天</Typography.Text>
            <Typography.Text type="secondary">连续打卡 {data.streak} 天</Typography.Text>
          </Space>
          <Typography.Paragraph type="secondary" className="attendanceFootnote">
            保留旧版日签到；新记录以当天发生签到或签退计日。点击日期可查看当天时间线。
          </Typography.Paragraph>
        </>
      ) : (
        <Spin />
      )}
    </Card>
  );
}
