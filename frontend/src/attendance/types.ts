/**
 * 打卡接口的数据结构与时长格式化工具。区分状态版本、单次事件、时段、定位和当天汇总。
 * 毫秒数用于计算，格式化文本只用于显示，避免把文本再解析回时长。
 */
export type PunchLocation = {
  status: "AVAILABLE" | "UNAVAILABLE";
  latitude?: number;
  longitude?: number;
  accuracyM?: number;
  capturedAt?: string;
  failureCode?: string;
  reason?: string;
};
export type AttendanceEvent = {
  id: number;
  action: "IN" | "OUT";
  at: string;
  location: PunchLocation;
};
export type AttendanceSession = {
  id: number;
  checkIn: AttendanceEvent;
  checkOut: AttendanceEvent | null;
  open: boolean;
  dayMillis: number;
  fullMillis: number;
};
export type Attendance = {
  day: string;
  serverNow: string;
  timezone: string;
  periodStart: string;
  periodEnd: string;
  version: number;
  state: "IN" | "OUT";
  expectedAction: "IN" | "OUT";
  activeSession: { id: number; checkInAt: string } | null;
  completedMillis: number;
  runningMillis: number;
  totalMillis: number;
  sessionCount: number;
  latestEvent: AttendanceEvent | null;
  sessions: AttendanceSession[];
  nextCursor: string;
  legacyCheckins: { at: string; message: string }[];
  member?: AttendanceMember;
  locationPolicy: {
    allowUnavailable: boolean;
    reasonRequired: boolean;
    visibility: string;
    coordinateSystem: string;
  };
};
export type AttendanceMember = {
  id: number;
  name: string;
  email: string;
  avatar: string | null;
  status: number;
};
export type Punch = {
  action: "IN" | "OUT";
  expectedVersion: number;
  expectedSessionId: number | null;
  location: PunchLocation;
  locationConsent: boolean;
};
export const preciseTime = (value: string) =>
  new Date(value).toLocaleString("zh-CN", {
    timeZone: "Asia/Shanghai",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
    hour12: false,
  });
/**
 * 把毫秒时长格式化为便于阅读的文本。
 */
export function duration(millis: number) {
  const seconds = Math.max(0, Math.floor(millis / 1000));
  return `${Math.floor(seconds / 3600)}小时 ${String(Math.floor((seconds % 3600) / 60)).padStart(2, "0")}分 ${String(seconds % 60).padStart(2, "0")}秒`;
}
/**
 * 计算进行中时段的即时显示累计，持久统计仍以服务器为准。
 */
export function liveTotal(
  data: Pick<Attendance, "activeSession" | "completedMillis" | "periodStart" | "periodEnd">,
  serverNow: number,
) {
  const running = data.activeSession
    ? Math.max(
        0,
        Math.min(serverNow, Date.parse(data.periodEnd)) -
          Math.max(Date.parse(data.activeSession.checkInAt), Date.parse(data.periodStart)),
      )
    : 0;
  return data.completedMillis + running;
}
export const siteDay = (serverNow: string | number) =>
  new Date(serverNow).toLocaleDateString("en-CA", {
    timeZone: "Asia/Shanghai",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  });
