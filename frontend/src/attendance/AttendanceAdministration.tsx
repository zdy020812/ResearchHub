/**
 * 管理员成员打卡查询。按日期、关键词和分页加载成员，打开某人的详细时间线。
 * 这里只调用管理接口，普通成员不会因为知道成员ID就获得他人的定位数据。
 */
import { useEffect, useRef, useState } from "react";
import {
  Alert,
  Avatar,
  Button,
  DatePicker,
  Drawer,
  Input,
  Space,
  Spin,
  Table,
  Tag,
  Typography,
  message,
} from "antd";
import { ReloadOutlined } from "@ant-design/icons";
import dayjs from "dayjs";
import { api } from "../api";
import AttendanceTimeline from "./AttendanceTimeline";
import LocationDetails from "./LocationDetails";
import { duration, liveTotal, preciseTime, siteDay, type Attendance } from "./types";
import { useAttendanceClock, mergeAttendance } from "./useAttendance";
type MemberRow = Attendance & { member: NonNullable<Attendance["member"]> };
type Page = { items: MemberRow[]; total: number; day: string; serverNow: string };
const { Title, Paragraph, Text } = Typography;

/**
 * 渲染AttendanceAdministration组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function AttendanceAdministration() {
  const [date, setDate] = useState<string>(),
    [search, setSearch] = useState(""),
    [query, setQuery] = useState(""),
    [page, setPage] = useState(1),
    [tick, setTick] = useState(0),
    [data, setData] = useState<Page>(),
    [loading, setLoading] = useState(true),
    [error, setError] = useState("");
  const [member, setMember] = useState<MemberRow>(),
    [detail, setDetail] = useState<Attendance>(),
    [detailLoading, setDetailLoading] = useState(false),
    [detailError, setDetailError] = useState(""),
    [loadingMore, setLoadingMore] = useState(false);
  const received = useRef(performance.now()),
    [, render] = useState(0),
    request = useRef(0);
  const refresh = () => setTick((v) => v + 1);
  useEffect(() => {
    let alive = true;
    setLoading(true);
    api<Page>(
      "/admin/attendance?" +
        new URLSearchParams({ search: query, page: String(page), ...(date ? { date } : {}) }),
    )
      .then((value) => {
        if (alive) {
          received.current = performance.now();
          setData(value);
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
  }, [date, query, page, tick]);
  useEffect(() => {
    const update = window.setInterval(refresh, 15000),
      clock = window.setInterval(() => render((v) => v + 1), 1000);
    return () => {
      window.clearInterval(update);
      window.clearInterval(clock);
    };
  }, []);
  useEffect(() => {
    let alive = true;
    setDetail((previous) =>
      previous?.member?.id === member?.member.id && previous?.day === (date || data?.day)
        ? previous
        : undefined,
    );
    setDetailError("");
    if (!member) return;
    setDetailLoading(true);
    api<Attendance>(`/admin/attendance/members/${member.member.id}?date=${date || data?.day || ""}`)
      .then((value) => {
        if (alive) setDetail((previous) => mergeAttendance(previous, value));
      })
      .catch((e) => {
        if (alive) setDetailError(e.message);
      })
      .finally(() => {
        if (alive) setDetailLoading(false);
      });
    return () => {
      alive = false;
    };
  }, [member?.member.id, date, tick]);
  const detailNow = useAttendanceClock(detail),
    today = siteDay(data?.serverNow || Date.now());
  /**
   * 按当前游标加载下一页并合并已加载记录。
   */
  async function more() {
    if (!detail?.nextCursor || !member) return;
    const id = ++request.current;
    setLoadingMore(true);
    try {
      const result = await api<Attendance>(
        `/admin/attendance/members/${member.member.id}?date=${detail.day}&before=${detail.nextCursor}`,
      );
      if (id === request.current)
        setDetail((old) =>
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
          <div className="eyebrow">MEMBER ATTENDANCE</div>
          <Title level={2}>打卡管理</Title>
          <Paragraph type="secondary">
            查看每位成员的签到、签退、服务器时间、定位及每日累计时长。
          </Paragraph>
        </div>
        <Space wrap>
          <DatePicker
            aria-label="管理员打卡日期"
            allowClear={false}
            value={data ? dayjs(date || data.day) : undefined}
            disabledDate={(d) =>
              d.format("YYYY-MM-DD") > today || d.format("YYYY-MM-DD") < "2020-01-01"
            }
            onChange={(d) => {
              if (d) {
                setDate(d.format("YYYY-MM-DD"));
                setPage(1);
              }
            }}
          />
          <Button
            aria-label="刷新打卡管理"
            icon={<ReloadOutlined />}
            loading={loading}
            onClick={refresh}
          >
            刷新
          </Button>
        </Space>
      </div>
      <Alert
        type="info"
        showIcon
        message="打卡定位仅本人和管理员可见"
        description="时间由服务器记录；设备定位会保留经纬度与精度。定位失败的记录保留失败原因，旧版日签到不推算时长。"
      />
      <div className="attendanceAdminFilters">
        <Input.Search
          aria-label="搜索打卡成员"
          placeholder="搜索成员昵称或邮箱"
          value={search}
          onChange={(e) => setSearch(e.target.value)}
          onSearch={(value) => {
            setQuery(value);
            setPage(1);
          }}
          allowClear
        />
        <Text type="secondary">
          {data?.day} · 北京时间 · 共 {data?.total ?? 0} 位成员
        </Text>
      </div>
      {error && (
        <Alert type="error" message={error} action={<Button onClick={refresh}>重试</Button>} />
      )}
      <Table<MemberRow>
        className="attendanceAdminTable"
        rowKey={(row) => row.member.id}
        dataSource={data?.items || []}
        loading={loading}
        scroll={{ x: 1100 }}
        pagination={{ current: page, pageSize: 20, total: data?.total || 0, onChange: setPage }}
        columns={[
          {
            title: "成员",
            width: 230,
            render: (_, row) => (
              <Space>
                <Avatar src={row.member.avatar || undefined}>{row.member.name[0]}</Avatar>
                <div>
                  <Text strong>{row.member.name}</Text>
                  <br />
                  <Text type="secondary">{row.member.email}</Text>
                  {row.member.status !== 1 && <Tag>账号已停用</Tag>}
                </div>
              </Space>
            ),
          },
          {
            title: "当前状态",
            width: 110,
            render: (_, row) => (
              <Tag color={row.state === "IN" ? "blue" : "default"}>
                {row.state === "IN" ? "签到中" : row.version === 0 ? "未签到" : "已签退"}
              </Tag>
            ),
          },
          {
            title: "本日累计",
            width: 195,
            render: (_, row) => (
              <Text strong>
                {duration(
                  liveTotal(
                    row,
                    Date.parse(row.serverNow) + Math.max(0, performance.now() - received.current),
                  ),
                )}
              </Text>
            ),
          },
          {
            title: "本日最近一次打卡",
            width: 205,
            render: (_, row) =>
              row.latestEvent ? (
                <>
                  <Tag>{row.latestEvent.action === "IN" ? "签到" : "签退"}</Tag>
                  <br />
                  {preciseTime(row.latestEvent.at)}
                </>
              ) : (
                <Text type="secondary">本日暂无新打卡</Text>
              ),
          },
          {
            title: "最近一次定位",
            width: 280,
            render: (_, row) =>
              row.latestEvent ? (
                <LocationDetails location={row.latestEvent.location} />
              ) : (
                <Text type="secondary">—</Text>
              ),
          },
          {
            title: "操作",
            width: 110,
            fixed: "right",
            render: (_, row) => (
              <Button
                aria-label={`查看${row.member.name}时间线`}
                type="link"
                onClick={() => {
                  request.current++;
                  setMember(row);
                }}
              >
                查看时间线
              </Button>
            ),
          },
        ]}
      />
      <Drawer
        title={member ? `${member.member.name} · 打卡时间线` : "打卡时间线"}
        width={900}
        open={!!member}
        destroyOnClose
        onClose={() => {
          request.current++;
          setMember(undefined);
        }}
      >
        <div className="attendanceDetailHead">
          <Text type="secondary">
            {member?.member.email} · {date || data?.day} · 北京时间
          </Text>
          <Button aria-label="刷新成员打卡" icon={<ReloadOutlined />} onClick={refresh}>
            刷新
          </Button>
        </div>
        {detailError ? (
          <Alert type="error" message={detailError} />
        ) : detailLoading && !detail ? (
          <Spin />
        ) : (
          detail && (
            <>
              <div className="attendanceDetailTotal">
                <Text>本日累计</Text>
                <strong>{duration(liveTotal(detail, detailNow))}</strong>
                <Tag color={detail.state === "IN" ? "blue" : "default"}>
                  {detail.state === "IN" ? "当前签到中" : "当前已签退"}
                </Tag>
              </div>
              <AttendanceTimeline
                data={detail}
                serverNow={detailNow}
                loadingMore={loadingMore}
                onMore={more}
              />
            </>
          )
        )}
      </Drawer>
    </>
  );
}
