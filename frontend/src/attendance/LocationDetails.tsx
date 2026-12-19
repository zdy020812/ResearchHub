/**
 * 单次定位明细的复用组件。成功时显示坐标、精度与采样时间，失败时显示原因。
 * 地图入口由用户点击触发；失败记录不使用虚构坐标占位。
 */
import { Space, Tag, Typography } from "antd";
import type { PunchLocation } from "./types";
const failures: Record<string, string> = {
  PERMISSION_DENIED: "未授权定位",
  POSITION_UNAVAILABLE: "定位不可用",
  TIMEOUT: "定位超时",
  UNSUPPORTED: "设备不支持定位",
  INSECURE_CONTEXT: "当前网址不支持安全定位",
};
/**
 * 渲染LocationDetails组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function LocationDetails({ location }: { location: PunchLocation }) {
  if (location.status !== "AVAILABLE")
    return (
      <div className="attendanceLocation">
        <Tag color="orange">未获得定位</Tag>
        <Typography.Text type="secondary">
          {failures[location.failureCode || ""] || "定位失败"}
        </Typography.Text>
        {location.reason && <p>{location.reason}</p>}
      </div>
    );
  const lat = Number(location.latitude),
    lon = Number(location.longitude);
  const href = `https://www.openstreetmap.org/?mlat=${lat}&mlon=${lon}#map=16/${lat}/${lon}`;
  return (
    <div className="attendanceLocation">
      <Space wrap>
        <Tag color="green">已记录定位</Tag>
        <Typography.Text>精度约 ±{Math.round(location.accuracyM || 0)} 米</Typography.Text>
      </Space>
      <p>
        <Typography.Text copyable={{ text: `${lat.toFixed(7)}, ${lon.toFixed(7)}` }}>
          纬度 {lat.toFixed(7)} · 经度 {lon.toFixed(7)}
        </Typography.Text>
      </p>
      <a
        href={href}
        target="_blank"
        rel="noopener noreferrer"
        title="点击后将坐标交给 OpenStreetMap 网站"
      >
        在地图中查看 ↗
      </a>
    </div>
  );
}
