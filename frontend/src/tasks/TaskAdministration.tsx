/**
 * 后台任务运维与用户额度管理。读取运行概况和任务元数据，管理员调整额度时使用受控接口。
 * 管理视图不以展示私人任务正文作为运维前提。
 */
import { useEffect, useRef, useState } from "react";
import {
  Alert,
  Button,
  Card,
  Collapse,
  Form,
  Input,
  InputNumber,
  Modal,
  Table,
  Typography,
  message,
} from "antd";
import { api } from "../api";
const { Text } = Typography;
type Runtime = {
  ready: boolean;
  globalLimit: number;
  userDefaultLimit: number;
  running?: number;
  queued?: number;
  waiting?: number;
  confirming?: number;
  outboxPending?: number;
  recoveries?: number;
  workers?: number;
  deadMessages?: number;
};
type UserQuota = {
  userId: number;
  owner: string;
  email: string;
  enabled: boolean;
  dailyLimit: number;
  concurrencyLimit: number;
  used: number;
};
/**
 * 渲染TaskAdministration组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function TaskAdministration({
  refresh,
  onUpdated,
}: {
  refresh: number;
  onUpdated: () => void;
}) {
  const [runtime, setRuntime] = useState<Runtime>();
  const [users, setUsers] = useState<UserQuota[]>([]),
    [total, setTotal] = useState(0),
    [page, setPage] = useState(1),
    [search, setSearch] = useState("");
  const [error, setError] = useState(""),
    [target, setTarget] = useState<UserQuota>(),
    [saving, setSaving] = useState(false);
  const [form] = Form.useForm<{ dailyLimit: number; concurrencyLimit: number }>();
  const updated = useRef(onUpdated);
  updated.current = onUpdated;
  useEffect(() => {
    let active = true;
    const abort = new AbortController();
    const load = async () => {
      try {
        const [status, data] = await Promise.all([
          api<Runtime>("/admin/ai/runtime", { signal: abort.signal }),
          api<{ items: UserQuota[]; total: number }>(
            `/admin/ai/quotas?search=${encodeURIComponent(search)}&page=${page}&size=10`,
            { signal: abort.signal },
          ),
        ]);
        if (active) {
          setRuntime(status);
          setUsers(data.items);
          setTotal(data.total);
          setError("");
        }
      } catch (error) {
        if (active) setError((error as Error).message);
      }
    };
    void load();
    const timer = setInterval(load, 4000);
    return () => {
      active = false;
      clearInterval(timer);
      abort.abort();
    };
  }, [refresh, page, search]);
  /**
   * 提交当前草稿；成功后刷新数据，失败保留输入供继续修改。
   */
  async function save() {
    if (!target) return;
    const values = await form.validateFields();
    setSaving(true);
    try {
      await api(`/admin/users/${target.userId}/quota`, {
        method: "PATCH",
        body: JSON.stringify(values),
      });
      setTarget(undefined);
      updated.current();
      message.success("额度配置已更新");
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setSaving(false);
    }
  }
  return (
    <section className="taskAdministration" aria-label="任务调度管理">
      {runtime && (
        <>
          {!runtime.ready && (
            <Alert
              type="warning"
              showIcon
              message="调度状态暂不可用，已暂停新的运行准入"
              description="系统将根据持久任务和额度流水自动核对，已有结果仍保留。"
              style={{ marginBottom: 16 }}
            />
          )}
          <div className="taskRuntimeGrid">
            <Card>
              <Text type="secondary">运行槽位</Text>
              <strong>
                {runtime.running ?? "—"} / {runtime.globalLimit}
              </strong>
            </Card>
            <Card>
              <Text type="secondary">排队 / 等待</Text>
              <strong>
                {runtime.queued ?? "—"} / {runtime.waiting ?? "—"}
              </strong>
            </Card>
            <Card>
              <Text type="secondary">等待受理确认</Text>
              <strong>{runtime.confirming ?? "—"}</strong>
            </Card>
            <Card>
              <Text type="secondary">等待投递</Text>
              <strong>{runtime.outboxPending ?? "—"}</strong>
            </Card>
          </div>
          <Text type="secondary">
            在线执行进程 {runtime.workers ?? "—"} · 状态重建 {runtime.recoveries ?? "—"} 次 ·
            异常消息 {runtime.deadMessages ?? "—"} 条
          </Text>
        </>
      )}
      {error && <Alert type="error" showIcon message={error} style={{ marginTop: 16 }} />}
      <Collapse
        style={{ marginTop: 18 }}
        items={[
          {
            key: "quota",
            label: "用户任务额度配置",
            children: (
              <>
                <Input.Search
                  aria-label="搜索额度用户"
                  placeholder="搜索昵称或邮箱"
                  allowClear
                  onSearch={(value) => {
                    setSearch(value);
                    setPage(1);
                  }}
                  style={{ maxWidth: 360, marginBottom: 16 }}
                />
                <Table<UserQuota>
                  size="small"
                  rowKey="userId"
                  dataSource={users}
                  scroll={{ x: 600 }}
                  pagination={{
                    current: page,
                    pageSize: 10,
                    total,
                    showSizeChanger: false,
                    onChange: setPage,
                  }}
                  columns={[
                    {
                      title: "用户",
                      key: "owner",
                      render: (_, row) => (
                        <>
                          <Text>{row.owner}</Text>
                          {(row.owner !== row.email || !row.enabled) && (
                            <>
                              <br />
                              <Text type="secondary">
                                {row.owner !== row.email ? row.email : ""}
                                {!row.enabled && " · 已禁用"}
                              </Text>
                            </>
                          )}
                        </>
                      ),
                    },
                    {
                      title: "今日次数",
                      key: "quota",
                      render: (_, row) => `${row.used} / ${row.dailyLimit}`,
                    },
                    { title: "运行上限", dataIndex: "concurrencyLimit", width: 90 },
                    {
                      title: "操作",
                      width: 120,
                      render: (_, row) => (
                        <Button
                          type="link"
                          onClick={() => {
                            setTarget(row);
                            form.setFieldsValue({
                              dailyLimit: row.dailyLimit,
                              concurrencyLimit: row.concurrencyLimit,
                            });
                          }}
                        >
                          调整额度
                        </Button>
                      ),
                    },
                  ]}
                />
              </>
            ),
          },
        ]}
      />
      <Modal
        title="调整用户任务额度"
        open={!!target}
        onCancel={() => !saving && setTarget(undefined)}
        onOk={save}
        confirmLoading={saving}
        okText="保存配置"
        cancelText="取消"
        maskClosable={!saving}
      >
        <Text>{target?.owner}</Text>
        <Form form={form} layout="vertical" style={{ marginTop: 20 }} disabled={saving}>
          <Form.Item label="每日任务次数" name="dailyLimit" rules={[{ required: true }]}>
            <InputNumber min={0} max={1000} precision={0} />
          </Form.Item>
          <Form.Item label="用户同时运行上限" name="concurrencyLimit" rules={[{ required: true }]}>
            <InputNumber min={1} max={100} precision={0} />
          </Form.Item>
        </Form>
        <Text type="secondary">
          立即应用于今日及后续日期，已用次数保留。每日次数设为 0
          可暂停计次后台任务，文档索引不限每日次数，所有任务仍受并发上限约束。
        </Text>
      </Modal>
    </section>
  );
}
