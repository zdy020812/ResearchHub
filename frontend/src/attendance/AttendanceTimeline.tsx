/**
 * 把签到/签退时段呈现为时间线。每段分别显示时间、进行中状态与单次定位。
 * 跨日时长区分整段和本日交集；未签退的段落使用显示时钟动态更新。
 */
import { Alert, Button, Card, Empty, Space, Tag, Timeline, Typography } from "antd";
import LocationDetails from "./LocationDetails";
import { duration, preciseTime, type Attendance } from "./types";
/**
 * 渲染AttendanceTimeline组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function AttendanceTimeline({
  data,
  serverNow = Date.parse(data.serverNow),
  loadingMore,
  onMore,
}: {
  data: Attendance;
  serverNow?: number;
  loadingMore: boolean;
  onMore: () => void;
}) {
  return (
    <div className="attendanceTimeline">
      {data.legacyCheckins.map((item) => (
        <Alert
          key={item.at}
          type="info"
          showIcon
          message={`旧版签到：${preciseTime(item.at)}`}
          description={item.message}
        />
      ))}
      {data.sessions.length === 0 ? (
        <Card>
          <Empty description="这一天还没有签到或签退时段" />
        </Card>
      ) : (
        data.sessions.map((session) => (
          <Card
            key={session.id}
            title={
              <Space wrap>
                <Tag color={session.open ? "blue" : "default"}>
                  {session.open ? "签到中" : "已签退"}
                </Tag>
                <span>
                  本日计入{" "}
                  {duration(
                    session.open
                      ? Math.max(
                          0,
                          Math.min(serverNow, Date.parse(data.periodEnd)) -
                            Math.max(Date.parse(session.checkIn.at), Date.parse(data.periodStart)),
                        )
                      : session.dayMillis,
                  )}
                </span>
              </Space>
            }
          >
            <Timeline
              items={[
                {
                  color: "blue",
                  children: (
                    <>
                      <Typography.Text strong>
                        签到 · {preciseTime(session.checkIn.at)}
                      </Typography.Text>
                      <LocationDetails location={session.checkIn.location} />
                    </>
                  ),
                },
                session.checkOut
                  ? {
                      color: "green",
                      children: (
                        <>
                          <Typography.Text strong>
                            签退 · {preciseTime(session.checkOut.at)}
                          </Typography.Text>
                          <LocationDetails location={session.checkOut.location} />
                        </>
                      ),
                    }
                  : {
                      color: "gray",
                      children: (
                        <Typography.Text type="secondary">
                          等待签退，此段时间继续累计。请在结束时主动签退。
                        </Typography.Text>
                      ),
                    },
              ]}
            />
            {session.checkOut && (
              <Typography.Text type="secondary">
                整段时长 {duration(session.fullMillis)}；跨夜时仅将落在所选日期的部分计入本日。
              </Typography.Text>
            )}
          </Card>
        ))
      )}
      {data.nextCursor && (
        <Button block loading={loadingMore} onClick={onMore}>
          加载更早时段
        </Button>
      )}
    </div>
  );
}
