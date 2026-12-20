import { Card, Empty, Select, Space, Typography } from "antd";
import { useMemo, useState } from "react";
import type { Snapshot, Metric } from "./types";
const colors = ["#305da8", "#169779", "#d49035", "#9254ba", "#cf5362", "#5d788b"];
/** 图表只渲染真实数值。按指标、单位、方向、横轴分组，缺失的数据点不会补零。 */
export default function MetricChart({ experiments }: { experiments: Snapshot[] }) {
  const groups = useMemo(
    () =>
      Array.from(
        new Set(
          experiments.flatMap((e) =>
            e.experiment.metrics.map((m) => JSON.stringify([m.name, m.unit, m.direction, m.axis])),
          ),
        ),
      ),
    [experiments],
  );
  const [selected, setSelected] = useState<string>();
  const key = selected && groups.includes(selected) ? selected : groups[0];
  if (!key)
    return (
      <Card title="指标可视化">
        <Empty description="暂未记录可绘制的指标" />
      </Card>
    );
  const [name, unit, , axis] = JSON.parse(key) as string[];
  const series = experiments
    .map((e, i) => ({
      title: e.experiment.title,
      color: colors[i % colors.length],
      points: e.experiment.metrics
        .filter((m) => JSON.stringify([m.name, m.unit, m.direction, m.axis]) === key)
        .sort((a, b) => (a.step ?? 0) - (b.step ?? 0)),
    }))
    .filter((e) => e.points.length);
  const values = series.flatMap((s) => s.points.map((p) => p.value));
  const coordinates = series.flatMap((s) => s.points.map((p) => p.step ?? 0));
  const low = Math.min(...values, axis === "FINAL" ? 0 : Infinity),
    high = Math.max(...values, axis === "FINAL" ? 0 : -Infinity),
    min = low === high ? low - Math.max(1, Math.abs(low) * 0.05) : low,
    max = low === high ? high + Math.max(1, Math.abs(high) * 0.05) : high;
  const xmin = Math.min(...coordinates),
    xmax = Math.max(...coordinates),
    y = (v: number) => 255 - ((v - min) / (max - min)) * 205;
  const xPos = (p: Metric) => 70 + (((p.step ?? 0) - xmin) / Math.max(1, xmax - xmin)) * 580;
  const fmt = (n: number) => Number(n.toPrecision(5)).toString();
  return (
    <Card
      title="指标可视化"
      extra={
        <Select
          aria-label="图表指标"
          value={key}
          style={{ minWidth: 155, maxWidth: 300 }}
          onChange={setSelected}
          options={groups.map((g) => {
            const [n, u, d, a] = JSON.parse(g);
            return {
              value: g,
              label: `${n}${u ? " · " + u : ""} · ${a === "FINAL" ? "最终值" : a} · ${d === "HIGHER" ? "越高越好" : d === "LOWER" ? "越低越好" : "仅记录"}`,
            };
          })}
        />
      }
    >
      <Typography.Text type="secondary">
        {name}
        {unit ? `（${unit}）` : ""} · {axis === "FINAL" ? "最终指标" : axis}
      </Typography.Text>
      <svg
        role="img"
        aria-label={`${name} 指标图`}
        viewBox="0 0 710 305"
        style={{ width: "100%", display: "block", maxHeight: 380 }}
      >
        {[0, 0.25, 0.5, 0.75, 1].map((t) => {
          const v = min + (max - min) * t,
            yy = y(v);
          return (
            <g key={t}>
              <line x1={70} x2={660} y1={yy} y2={yy} stroke="#e4e9f1" />
              <text x={62} y={yy + 4} textAnchor="end" fontSize={11} fill="#65758a">
                {fmt(v)}
              </text>
            </g>
          );
        })}
        {axis === "FINAL" ? (
          series.map((s, i) => {
            const value = s.points[0].value,
              cx = 70 + ((i + 0.5) * 590) / series.length,
              w = Math.min(70, 400 / series.length),
              top = Math.min(y(0), y(value));
            return (
              <g key={i}>
                <rect
                  x={cx - w / 2}
                  y={top}
                  width={w}
                  height={Math.max(1, Math.abs(y(0) - y(value)))}
                  fill={s.color}
                  rx={4}
                >
                  <title>
                    {s.title}：{value} {unit}
                  </title>
                </rect>
                <text x={cx} y={top - 7} textAnchor="middle" fontSize={12}>
                  {fmt(value)}
                </text>
              </g>
            );
          })
        ) : (
          <>
            {series.map((s, i) => (
              <g key={i}>
                <polyline
                  fill="none"
                  stroke={s.color}
                  strokeWidth={2.5}
                  points={s.points.map((p) => `${xPos(p)},${y(p.value)}`).join(" ")}
                />
                {s.points.map((p) => (
                  <circle key={p.step} cx={xPos(p)} cy={y(p.value)} r={3} fill={s.color}>
                    <title>
                      {s.title} · {p.step}: {p.value} {unit}
                    </title>
                  </circle>
                ))}
              </g>
            ))}
            {[xmin, ...(xmax === xmin ? [] : [Math.round((xmin + xmax) / 2), xmax])].map((v, i) => (
              <text
                key={i}
                x={xPos({ step: v } as Metric)}
                y={280}
                textAnchor="middle"
                fontSize={12}
              >
                {v}
              </text>
            ))}
          </>
        )}
      </svg>
      <Space wrap>
        {series.map((s, i) => (
          <span key={i}>
            <i className="researchLegend" style={{ background: s.color }} /> {s.title}
          </span>
        ))}
      </Space>
    </Card>
  );
}
