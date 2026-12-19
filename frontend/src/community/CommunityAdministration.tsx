/**
 * 社区管理与平台统计页面。管理动作先读取修订版本和处理原因，统计视图解释去重与公开内容口径。
 * 私人草稿不作为管理列表内容；下架/恢复后重新读取后端结果。
 */
import { useEffect, useState } from "react";
import {
  Alert,
  Button,
  Card,
  Drawer,
  Empty,
  Input,
  Modal,
  Select,
  Space,
  Spin,
  Table,
  Tag,
  Timeline,
  Typography,
  message,
} from "antd";
import { ReloadOutlined } from "@ant-design/icons";
import { api } from "../api";
import MarkdownContent from "./MarkdownContent";
import { beijing, type Post } from "./types";
const { Title, Text, Paragraph } = Typography;
type Stats = {
  from: string;
  to: string;
  generatedAt: string;
  timezone: string;
  totals: {
    members: number;
    publicPosts: number;
    comments: number;
    likes: number;
    follows: number;
    checkins: number;
  };
  visitors: { value: number; approximate: boolean; scope: string };
  series: { day: string; visitors: number; posts: number; checkins: number }[];
  rules: string[];
};
/**
 * 渲染CommunityAdministration组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function CommunityAdministration({ statistics = false }: { statistics?: boolean }) {
  const [compact, setCompact] = useState(() => window.matchMedia("(max-width:760px)").matches);
  useEffect(() => {
    const media = window.matchMedia("(max-width:760px)");
    const update = () => setCompact(media.matches);
    media.addEventListener("change", update);
    return () => media.removeEventListener("change", update);
  }, []);
  const [tick, setTick] = useState(0),
    [loading, setLoading] = useState(true),
    [error, setError] = useState(""),
    [page, setPage] = useState(1),
    [rows, setRows] = useState<Post[]>([]),
    [total, setTotal] = useState(0),
    [days, setDays] = useState(7),
    [stats, setStats] = useState<Stats>();
  const [selected, setSelected] = useState<Post>(),
    [audit, setAudit] = useState<
      { action: string; reason: string; at: string; actor_id: number }[]
    >([]),
    [moderation, setModeration] = useState<Post>(),
    [reason, setReason] = useState(""),
    [saving, setSaving] = useState(false),
    [readLoading, setReadLoading] = useState(false);
  useEffect(() => {
    let alive = true;
    setLoading(true);
    setError("");
    (statistics
      ? api<Stats>(`/admin/statistics?days=${days}`).then((s) => {
          if (alive) setStats(s);
        })
      : api<{ items: Post[]; total: number }>(`/admin/posts?page=${page}`).then((s) => {
          if (alive) {
            setRows(s.items);
            setTotal(s.total);
          }
        })
    )
      .catch((e) => {
        if (alive) setError(e.message);
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => {
      alive = false;
    };
  }, [statistics, tick, page, days]);
  async function read(p: Post) {
    setSelected(p);
    setReadLoading(true);
    setAudit([]);
    try {
      const [full, history] = await Promise.all([
        api<Post>(`/admin/posts/${p.id}`),
        api<typeof audit>(`/admin/posts/${p.id}/audit`),
      ]);
      setSelected(full);
      setAudit(history);
    } catch (e) {
      message.error((e as Error).message);
      setSelected(undefined);
    } finally {
      setReadLoading(false);
    }
  }
  /**
   * 提交当前草稿；成功后刷新数据，失败保留输入供继续修改。
   */
  async function save() {
    if (!moderation || !reason.trim()) return;
    setSaving(true);
    try {
      await api(`/admin/posts/${moderation.id}/hide`, {
        method: "POST",
        body: JSON.stringify({ revision: moderation.revision, hidden: !moderation.hidden, reason }),
      });
      message.success(moderation.hidden ? "笔记已恢复公开" : "笔记已下架");
      setModeration(undefined);
      setSelected(undefined);
      setTick((v) => v + 1);
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setSaving(false);
    }
  }
  const chartWidth = compact ? 360 : 1000,
    chartLeft = compact ? 32 : 48,
    chartRange = compact ? 304 : 912;
  const peak = Math.max(
    1,
    ...(stats?.series.flatMap((s) => [s.visitors, s.posts, s.checkins]) || []),
  );
  return (
    <>
      <div className="pageHead communityPageHead">
        <div>
          <div className="eyebrow">
            {statistics ? "COMMUNITY INSIGHTS" : "COMMUNITY MODERATION"}
          </div>
          <Title level={2}>{statistics ? "平台统计" : "社区管理"}</Title>
          <Paragraph type="secondary">
            {statistics
              ? "查看社区使用与互动趋势，所有日期按北京时间统计。"
              : "处理公开笔记，记录下架或恢复原因；私密草稿不在管理范围内。"}
          </Paragraph>
        </div>
        <Space>
          {statistics && (
            <Select
              aria-label="统计周期"
              value={days}
              onChange={setDays}
              options={[
                { value: 7, label: "最近7天" },
                { value: 30, label: "最近30天" },
              ]}
            />
          )}
          <Button aria-label="刷新" icon={<ReloadOutlined />} onClick={() => setTick((v) => v + 1)}>
            刷新
          </Button>
        </Space>
      </div>
      {error ? (
        <Alert
          type="error"
          message={error}
          action={<Button onClick={() => setTick((v) => v + 1)}>重试</Button>}
        />
      ) : loading ? (
        <Spin />
      ) : statistics ? (
        stats && (
          <>
            <div className="communityStatCards">
              {[
                ["启用成员", stats.totals.members, "平台当前启用账号"],
                ["公开笔记", stats.totals.publicPosts, "当前可见的公开笔记"],
                [
                  "独立访问成员",
                  stats.visitors.value,
                  stats.visitors.approximate ? "所选周期近似去重人数" : "所选周期数据库精确去重",
                ],
                ["有效点赞", stats.totals.likes, "当前公开内容的有效点赞"],
                ["有效评论", stats.totals.comments, "当前公开内容的有效评论"],
                ["打卡人日", stats.totals.checkins, "周期内按成员与日期去重"],
              ].map(([title, value, note]) => (
                <Card key={title}>
                  <Text type="secondary">{title}</Text>
                  <strong>{value}</strong>
                  <Text type="secondary">{note}</Text>
                </Card>
              ))}
            </div>
            <Card
              title="社区每日趋势"
              extra={
                <Text type="secondary">
                  {stats.from} — {stats.to}
                </Text>
              }
              className="communityChartCard"
            >
              <div
                className="communityChart"
                role="img"
                aria-label="每日社区访问、发布笔记与签到趋势"
              >
                <svg viewBox={`0 0 ${chartWidth} 280`}>
                  <line x1="36" x2={chartWidth - 20} y1="240" y2="240" stroke="#dbe3ef" />
                  {[0, 0.5, 1].map((t) => (
                    <g key={t}>
                      <line
                        x1="36"
                        x2={chartWidth - 20}
                        y1={240 - t * 210}
                        y2={240 - t * 210}
                        stroke="#e9edf3"
                      />
                      <text x="0" y={245 - t * 210} fontSize="12" fill="#76869b">
                        {Number((peak * t).toFixed(1))}
                      </text>
                    </g>
                  ))}
                  {stats.series.map((s, i) => {
                    const x = chartLeft + (i / Math.max(1, stats.series.length - 1)) * chartRange;
                    return (
                      <g key={s.day}>
                        <title>
                          {s.day}：访问 {s.visitors}，笔记 {s.posts}，签到 {s.checkins}
                        </title>
                        <rect
                          x={x - 8}
                          y={240 - (s.posts / peak) * 210}
                          width="16"
                          height={(s.posts / peak) * 210}
                          fill="#acc4ee"
                          rx="2"
                        />
                        {(i === 0 ||
                          i === stats.series.length - 1 ||
                          i % Math.ceil(stats.series.length / 7) === 0) && (
                          <text x={x} y="266" textAnchor="middle" fontSize="12" fill="#76869b">
                            {s.day.slice(5)}
                          </text>
                        )}
                      </g>
                    );
                  })}
                  {[
                    { field: "visitors" as const, color: "#315da8" },
                    { field: "checkins" as const, color: "#27a28a" },
                  ].map(({ field, color }) => (
                    <polyline
                      key={field}
                      fill="none"
                      stroke={color}
                      strokeWidth="3"
                      points={stats.series
                        .map(
                          (s, i) =>
                            `${chartLeft + (i / Math.max(1, stats.series.length - 1)) * chartRange},${240 - (s[field] / peak) * 210}`,
                        )
                        .join(" ")}
                    />
                  ))}
                </svg>
              </div>
              <Space wrap>
                <Tag color="blue">独立访问{stats.visitors.approximate ? "（近似）" : ""}</Tag>
                <Tag color="cyan">每日打卡活跃人数</Tag>
                <Tag>当前公开笔记发布数</Tag>
              </Space>
            </Card>
            <Card title="统计口径" className="communityRules">
              <ul>
                {stats.rules.map((rule) => (
                  <li key={rule}>{rule}</li>
                ))}
              </ul>
              <Text type="secondary">
                更新于 {beijing(stats.generatedAt)} · 关注关系 {stats.totals.follows} 条
              </Text>
            </Card>
          </>
        )
      ) : (
        <>
          <Alert
            type="info"
            showIcon
            message="只管理主动公开的社区内容"
            description="下架立即停止社区展示、互动和图片访问；作者仍可查看原因和撤回自己的笔记。恢复也需要记录原因。"
          />
          <Table<Post>
            rowKey="id"
            dataSource={rows}
            scroll={{ x: 850 }}
            pagination={{ current: page, pageSize: 15, total, onChange: setPage }}
            columns={[
              {
                title: "笔记",
                render: (_, p) => (
                  <>
                    <Button type="link" className="communityAdminTitle" onClick={() => read(p)}>
                      {p.title}
                    </Button>
                    <p>
                      <Text type="secondary">
                        {p.author.name} · {beijing(p.publishedAt || p.createdAt)}
                      </Text>
                    </p>
                  </>
                ),
              },
              {
                title: "状态",
                render: (_, p) => (
                  <>
                    <Tag color={p.hidden ? "red" : "green"}>{p.hidden ? "已下架" : "公开中"}</Tag>
                    {p.moderation_reason && <p>{p.moderation_reason}</p>}
                  </>
                ),
              },
              {
                title: "互动",
                render: (_, p) => (
                  <span>
                    {p.likes} 赞 · {p.comments} 评论
                  </span>
                ),
              },
              {
                title: "操作",
                render: (_, p) => (
                  <Space>
                    <Button onClick={() => read(p)}>查看</Button>
                    <Button
                      danger={!p.hidden}
                      onClick={() => {
                        setModeration(p);
                        setReason("");
                      }}
                    >
                      {p.hidden ? "恢复公开" : "下架"}
                    </Button>
                  </Space>
                ),
              },
            ]}
          />
        </>
      )}
      <Drawer
        open={!!selected}
        onClose={() => setSelected(undefined)}
        width={900}
        title="公开笔记与处理记录"
      >
        {readLoading ? (
          <Spin />
        ) : (
          selected && (
            <>
              <Title level={2}>{selected.title}</Title>
              <Text type="secondary">{selected.author.name}</Text>
              <MarkdownContent body={selected.body || ""} />
              <Title level={4}>操作记录</Title>
              {audit.length ? (
                <Timeline
                  items={audit.map((a, i) => ({
                    key: i,
                    children: (
                      <>
                        <Text>
                          {(
                            {
                              POST_PUBLISH: "公开发布",
                              POST_EDIT: "编辑笔记",
                              POST_HIDE: "管理员下架",
                              POST_RESTORE: "管理员恢复",
                              COMMENT_DELETE: "删除评论",
                              POST_WITHDRAW: "撤回公开",
                            } as Record<string, string>
                          )[a.action] || a.action}{" "}
                          · {beijing(a.at)}
                        </Text>
                        {a.reason && <p>{a.reason}</p>}
                      </>
                    ),
                  }))}
                />
              ) : (
                <Empty description="暂无处理记录" />
              )}
            </>
          )
        )}
      </Drawer>
      <Modal
        open={!!moderation}
        title={moderation?.hidden ? "恢复这篇公开笔记？" : "下架这篇公开笔记？"}
        okText={moderation?.hidden ? "确认恢复" : "确认下架"}
        cancelText="返回"
        confirmLoading={saving}
        onCancel={() => !saving && setModeration(undefined)}
        onOk={save}
        okButtonProps={{ disabled: !reason.trim(), danger: !moderation?.hidden }}
      >
        <p>{moderation?.title}</p>
        <Input.TextArea
          aria-label="社区处理原因"
          value={reason}
          onChange={(e) => setReason(e.target.value)}
          maxLength={200}
          showCount
          rows={3}
          placeholder="填写处理原因，作者可以看到这段说明"
        />
      </Modal>
    </>
  );
}
