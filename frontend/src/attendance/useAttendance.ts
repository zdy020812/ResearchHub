/**
 * 打卡查询与显示计时的 Hook。刷新时合并已加载时段，轮询和页面恢复可见时更新服务端状态。
 * 显示时钟用服务端时间加 performance.now 的经过时间；它改善展示，最终累计仍以服务端为准。
 */
import { useEffect, useMemo, useState } from "react";
import { api } from "../api";
import type { Attendance } from "./types";

/**
 * 合并刷新结果与已加载历史，按时段ID去重并保留后续分页位置。
 */
export function mergeAttendance(previous: Attendance | undefined, value: Attendance): Attendance {
  if (!previous || previous.day !== value.day || previous.member?.id !== value.member?.id)
    return value;
  const retained = previous.sessions.filter(
    (old) => !value.sessions.some((fresh) => fresh.id === old.id),
  );
  return retained.length
    ? {
        ...value,
        sessions: [...value.sessions, ...retained].sort((a, b) => b.id - a.id),
        nextCursor: previous.nextCursor,
      }
    : value;
}

/**
 * 加载并定时刷新打卡数据，卸载时取消监听。
 */
export function useAttendance(path: string) {
  const [data, setData] = useState<Attendance>(),
    [loading, setLoading] = useState(true),
    [error, setError] = useState(""),
    [tick, setTick] = useState(0);
  const refresh = () => setTick((v) => v + 1);
  useEffect(() => {
    let alive = true;
    setLoading(true);
    api<Attendance>(path)
      .then((value) => {
        if (alive) {
          setData((previous) => mergeAttendance(previous, value));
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
  }, [path, tick]);
  useEffect(() => {
    const timer = window.setInterval(refresh, 15000);
    const visible = () => {
      if (document.visibilityState === "visible") refresh();
    };
    window.addEventListener("attendance-changed", refresh);
    document.addEventListener("visibilitychange", visible);
    return () => {
      window.clearInterval(timer);
      window.removeEventListener("attendance-changed", refresh);
      document.removeEventListener("visibilitychange", visible);
    };
  }, []);
  return { data, setData, loading, error, refresh };
}
/**
 * 以服务端时刻为锚点，用单调计时补充显示经过时间。
 */
export function useAttendanceClock(data?: Pick<Attendance, "serverNow">) {
  const anchor = useMemo(
    () => ({ server: data ? Date.parse(data.serverNow) : Date.now(), received: performance.now() }),
    [data?.serverNow],
  );
  const [, render] = useState(0);
  useEffect(() => {
    const timer = window.setInterval(() => render((v) => v + 1), 1000);
    return () => window.clearInterval(timer);
  }, []);
  return anchor.server + Math.max(0, performance.now() - anchor.received);
}
