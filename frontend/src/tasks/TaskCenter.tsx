import { useEffect, useRef, useState } from "react";
import {
  Alert,
  Button,
  Card,
  Drawer,
  Empty,
  Form,
  Input,
  InputNumber,
  Modal,
  Progress,
  Select,
  Space,
  Spin,
  Table,
  Tag,
  Typography,
  message,
} from "antd";
import {
  PlusOutlined,
  ReloadOutlined,
  ExperimentOutlined,
} from "@ant-design/icons";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import { api } from "../api";
import {
  type TaskStatus,
  type TaskSummary,
  type TaskDetail,
  type TaskInput,
  type Quota,
  labels,
  colors,
  terminal,
  time,
} from "./tasks";
const { Title, Text, Paragraph } = Typography;

function Details({
  id,
  onClose,
  onCreated,
  onCancel,
}: {
  id: string;
  onClose: () => void;
  onCreated: (input: TaskInput) => void;
  onCancel: (task: TaskSummary) => void;
}) {
  const [detail, setDetail] = useState<TaskDetail>(),
    [error, setError] = useState("");
  useEffect(() => {
    let active = true,
      timer: ReturnType<typeof setTimeout>;
    async function load() {
      try {
        const data = await api<TaskDetail>(`/ai/tasks/${id}`);
        if (!active) return;
        setDetail(data);
        setError("");
        if (!terminal(data.task.status)) timer = setTimeout(load, 1000);
      } catch (e) {
        if (active) {
          setError((e as Error).message);
          timer = setTimeout(load, 3000);
        }
      }
    }
    void load();
    return () => {
      active = false;
      clearTimeout(timer);
    };
  }, [id]);
  const task = detail?.task;
  return (
    <Drawer
      open
      onClose={onClose}
      width="min(720px,100vw)"
      title="任务详情"
      rootClassName="taskDetailDrawer"
    >
      {error && (
        <Alert
          type="error"
          showIcon
          message={error}
          style={{ marginBottom: 16 }}
        />
      )}
      {!detail ? (
        <Spin />
      ) : (
        <>
          <Space>
            <Tag color="gold">模拟执行</Tag>
            <Tag color={colors[task!.status]}>{labels[task!.status]}</Tag>
          </Space>
          <Title level={3}>{task!.title}</Title>
          <Text type="secondary" copyable={{ text: id }}>
            任务编号：{id}
          </Text>
          <Progress
            percent={task!.progress}
            status={
              task!.status === "FAILED"
                ? "exception"
                : task!.status === "SUCCEEDED"
                  ? "success"
                  : "normal"
            }
          />
          <div className="taskTimestamps">
            <span>受理：{time(task!.createdAt)}</span>
            <span>开始：{time(task!.startedAt)}</span>
            <span>结束：{time(task!.finishedAt)}</span>
          </div>
          {!terminal(task!.status) && (
            <Button
              danger
              disabled={task!.status === "CANCEL_REQUESTED"}
              onClick={() => onCancel(task!)}
            >
              {task!.status === "CANCEL_REQUESTED" ? "正在取消" : "取消任务"}
            </Button>
          )}
          <section className="taskDetailSection">
            <Title level={5}>任务输入</Title>
            <div className="taskPrompt">{detail.prompt}</div>
          </section>
          <section className="taskDetailSection">
            <Title level={5}>执行结果</Title>
            {task!.status === "SUCCEEDED" ? (
              <article className="taskResult">
                <ReactMarkdown
                  skipHtml
                  remarkPlugins={[remarkGfm]}
                  components={{
                    img: ({ alt }) => <span>[图片：{alt || "未命名"}]</span>,
                    a: ({ children, href }) => (
                      <a href={href} target="_blank" rel="noreferrer noopener">
                        {children}
                      </a>
                    ),
                  }}
                >
                  {detail.result || ""}
                </ReactMarkdown>
              </article>
            ) : task!.status === "FAILED" ? (
              <Alert
                type="error"
                showIcon
                message="模拟任务执行失败"
                description="本次选择了模拟失败场景，可使用相同输入重新创建任务。"
              />
            ) : task!.status === "CANCELLED" ? (
              <Alert
                type="info"
                showIcon
                message="任务已取消"
                description="已停止后续模拟步骤，本次受理仍计入当日次数。"
              />
            ) : (
              <Text type="secondary">
                {task!.status === "QUEUED"
                  ? "任务正在等待执行，稍后会在这里显示结果。"
                  : "任务正在后台执行，结果保存后会自动显示。"}
              </Text>
            )}
          </section>
          {terminal(task!.status) && (
            <Button
              onClick={() =>
                onCreated({
                  title: task!.title!,
                  prompt: detail.prompt,
                  scenario: task!.scenario!,
                  durationSeconds: task!.durationSeconds!,
                })
              }
            >
              用相同内容新建
            </Button>
          )}
        </>
      )}
    </Drawer>
  );
}

export default function TaskCenter({ admin = false }: { admin?: boolean }) {
  const [rows, setRows] = useState<TaskSummary[]>([]),
    [total, setTotal] = useState(0),
    [page, setPage] = useState(1),
    [status, setStatus] = useState<TaskStatus | undefined>(),
    [loading, setLoading] = useState(true),
    [error, setError] = useState("");
  const [quota, setQuota] = useState<Quota>(),
    [online, setOnline] = useState<boolean>(),
    [refresh, setRefresh] = useState(0),
    [selected, setSelected] = useState<string>();
  const [open, setOpen] = useState(false),
    [saving, setSaving] = useState(false),
    [submitError, setSubmitError] = useState("");
  const [form] = Form.useForm<TaskInput>();
  const intent = useRef<{ key: string; signature: string }>();
  useEffect(() => {
    let active = true,
      timer: ReturnType<typeof setTimeout>;
    async function load() {
      if (document.hidden) {
        timer = setTimeout(load, 2000);
        return;
      }
      const results = await Promise.allSettled([
        api<{ items: TaskSummary[]; total: number }>(
          `${admin ? "/admin/tasks" : "/ai/tasks"}?page=${page}&size=12&status=${status || ""}`,
        ),
        api<{ online: boolean }>("/ai/worker-status"),
        ...(admin ? [] : [api<Quota>("/ai/quota")]),
      ]);
      if (!active) return;
      const list = results[0];
      if (list.status === "fulfilled") {
        const data = list.value as { items: TaskSummary[]; total: number };
        setRows(data.items);
        setTotal(data.total);
        setError("");
      } else setError(list.reason.message);
      if (results[1].status === "fulfilled")
        setOnline((results[1].value as { online: boolean }).online);
      else setOnline(undefined);
      if (!admin) {
        const q = results[2];
        if (q.status === "fulfilled") setQuota(q.value as Quota);
        else setError(q.reason.message);
      }
      setLoading(false);
      timer = setTimeout(load, 2000);
    }
    setLoading(true);
    void load();
    return () => {
      active = false;
      clearTimeout(timer);
    };
  }, [admin, page, status, refresh]);
  function create(input?: TaskInput) {
    intent.current = undefined;
    setSubmitError("");
    form.resetFields();
    form.setFieldsValue(
      input ?? {
        title: "科研任务演示",
        prompt: "请演示一个研究任务从排队到结果保存的过程。",
        scenario: "SUCCESS",
        durationSeconds: 8,
      },
    );
    setOpen(true);
  }
  async function submit() {
    try {
      const values = await form.validateFields();
      const input = {
        ...values,
        title: values.title.trim(),
        prompt: values.prompt.trim(),
      };
      const signature = JSON.stringify(input);
      // 网络失败重送沿用同一个提交标识；修改内容或主动新建时才生成新标识。
      if (!intent.current || intent.current.signature !== signature)
        intent.current = { key: crypto.randomUUID(), signature };
      setSaving(true);
      setSubmitError("");
      const result = await api<{ task: TaskSummary; replayed: boolean }>(
        "/ai/tasks",
        {
          method: "POST",
          headers: { "Idempotency-Key": intent.current.key },
          body: signature,
        },
      );
      setOpen(false);
      setPage(1);
      setStatus(undefined);
      setRefresh((v) => v + 1);
      setSelected(result.task.id);
      message.success(result.replayed ? "已找回本次提交的任务" : "任务已受理");
    } catch (e) {
      if (e instanceof Error) setSubmitError(e.message);
    } finally {
      setSaving(false);
    }
  }
  function cancel(task: TaskSummary) {
    Modal.confirm({
      title: "取消这项任务？",
      content:
        "排队任务立即取消，运行任务会停止后续步骤。本次受理仍计入当日任务次数。",
      okText: "确认取消",
      cancelText: "返回",
      okButtonProps: { danger: true },
      onOk: async () => {
        try {
          await api(
            `${admin ? "/admin/tasks" : "/ai/tasks"}/${task.id}/cancel`,
            { method: "POST" },
          );
          setRefresh((v) => v + 1);
          message.success("取消请求已提交");
        } catch (e) {
          message.error((e as Error).message);
        }
      },
    });
  }
  return (
    <>
      <div className="pageHead taskPageHead">
        <div>
          <div className="eyebrow">
            {admin ? "TASK OPERATIONS" : "RESEARCH TASKS"}
          </div>
          <Title level={2}>{admin ? "任务运维" : "任务中心"}</Title>
          <Text type="secondary">
            {admin
              ? "查看运行状态与异常任务，按需提交取消请求"
              : "提交后台任务，查看排队进度与已保存的结果"}
          </Text>
        </div>
        <Space>
          <Button
            icon={<ReloadOutlined />}
            onClick={() => setRefresh((v) => v + 1)}
          >
            刷新
          </Button>
          {!admin && (
            <Button
              type="primary"
              icon={<PlusOutlined />}
              onClick={() => create()}
            >
              创建任务
            </Button>
          )}
        </Space>
      </div>
      <Alert
        type="info"
        showIcon
        icon={<ExperimentOutlined />}
        message="当前为本地模拟执行"
        description={
          admin
            ? "运维视图仅展示任务运行元数据，私人标题、输入和结果仅本人可见。"
            : "模拟任务用于体验排队、进度、失败和取消，不调用真实模型，不产生模型费用。"
        }
        style={{ marginBottom: 20 }}
      />
      {!admin && quota && (
        <>
          <div className="taskQuotaGrid" aria-label="今日任务额度">
            <Card>
              <Text type="secondary">今日额度</Text>
              <strong>{quota.limit}</strong>
            </Card>
            <Card>
              <Text type="secondary">已用次数</Text>
              <strong>{quota.used}</strong>
            </Card>
            <Card>
              <Text type="secondary">剩余次数</Text>
              <strong>{quota.remaining}</strong>
            </Card>
          </div>
          <Paragraph type="secondary" className="taskQuotaPolicy">
            {quota.policy}，每日 00:00（{quota.timezone}）重置。
          </Paragraph>
          {!quota.available && (
            <Alert
              type="warning"
              showIcon
              message="额度状态需要核对，已暂停新任务准入"
              style={{ marginBottom: 16 }}
            />
          )}
        </>
      )}
      <div className="taskToolbar">
        <Select
          aria-label="按任务状态筛选"
          placeholder="全部状态"
          allowClear
          value={status}
          onChange={(value) => {
            setStatus(value);
            setPage(1);
          }}
          style={{ width: 170 }}
          options={Object.entries(labels).map(([value, label]) => ({
            value,
            label,
          }))}
        />
        <Tag color={online ? "green" : "default"}>
          {online === undefined
            ? loading
              ? "正在检查模拟服务"
              : "模拟服务状态未知"
            : online
              ? "模拟服务在线"
              : "模拟服务离线"}
        </Tag>
        <Text type="secondary">共 {total} 项</Text>
      </div>
      {online === false && (
        <Alert
          type="warning"
          showIcon
          message="模拟执行服务暂未在线，已受理任务会保持排队"
          description="本机开发时启动 Worker 即可处理尚未领取的任务，启动方式见项目说明。"
          style={{ marginBottom: 16 }}
        />
      )}
      {error && (
        <Alert
          type="error"
          showIcon
          message={error}
          action={
            <Button onClick={() => setRefresh((v) => v + 1)}>重试</Button>
          }
          style={{ marginBottom: 16 }}
        />
      )}
      <Card className="taskListCard">
        <Table<TaskSummary>
          rowKey="id"
          loading={loading}
          dataSource={rows}
          scroll={{ x: admin ? 780 : 720 }}
          locale={{
            emptyText: (
              <Empty
                description={
                  status
                    ? "没有此状态的任务"
                    : "还没有任务，创建第一项模拟任务吧"
                }
              />
            ),
          }}
          pagination={{
            current: page,
            pageSize: 12,
            total,
            showSizeChanger: false,
            onChange: setPage,
          }}
          columns={[
            {
              title: admin ? "任务编号" : "任务",
              key: "task",
              render: (_, task) =>
                admin ? (
                  <Text code>{task.id.slice(0, 8)}</Text>
                ) : (
                  <Button
                    type="link"
                    className="taskTitle"
                    onClick={() => setSelected(task.id)}
                  >
                    {task.title}
                  </Button>
                ),
            },
            ...(admin
              ? [{ title: "提交者", dataIndex: "owner", key: "owner" }]
              : []),
            {
              title: "状态",
              dataIndex: "status",
              width: 105,
              render: (value: TaskStatus) => (
                <Tag color={colors[value]}>{labels[value]}</Tag>
              ),
            },
            {
              title: "进度",
              dataIndex: "progress",
              width: 150,
              render: (value: number, task) => (
                <Progress
                  size="small"
                  percent={value}
                  status={
                    task.status === "FAILED"
                      ? "exception"
                      : task.status === "SUCCEEDED"
                        ? "success"
                        : "normal"
                  }
                />
              ),
            },
            {
              title: "受理时间",
              dataIndex: "createdAt",
              width: 180,
              render: (value: string) => time(value),
            },
            {
              title: "操作",
              width: 140,
              render: (_, task) => (
                <Space>
                  {!admin && (
                    <Button type="link" onClick={() => setSelected(task.id)}>
                      详情
                    </Button>
                  )}
                  {!terminal(task.status) && (
                    <Button
                      type="text"
                      danger
                      disabled={task.status === "CANCEL_REQUESTED"}
                      onClick={() => cancel(task)}
                    >
                      {task.status === "CANCEL_REQUESTED" ? "取消中" : "取消"}
                    </Button>
                  )}
                </Space>
              ),
            },
          ]}
        />
      </Card>
      <Modal
        open={open}
        title="创建模拟任务"
        onCancel={() => !saving && setOpen(false)}
        onOk={submit}
        okText={submitError ? "重试提交" : "提交任务"}
        cancelText="取消"
        confirmLoading={saving}
        okButtonProps={{ disabled: saving }}
        maskClosable={!saving}
        closable={!saving}
      >
        <Form
          form={form}
          layout="vertical"
          requiredMark={false}
          disabled={saving}
          style={{ marginTop: 20 }}
        >
          <Form.Item
            name="title"
            label="任务标题"
            rules={[
              { required: true, whitespace: true, message: "请输入任务标题" },
              { max: 120 },
            ]}
          >
            <Input maxLength={120} />
          </Form.Item>
          <Form.Item
            name="prompt"
            label="任务输入"
            rules={[
              { required: true, whitespace: true, message: "请输入任务内容" },
              { max: 4000 },
            ]}
          >
            <Input.TextArea rows={5} maxLength={4000} showCount />
          </Form.Item>
          <Space align="start" style={{ display: "flex" }}>
            <Form.Item
              name="scenario"
              label="模拟场景"
              rules={[{ required: true }]}
            >
              <Select
                style={{ width: 170 }}
                options={[
                  { value: "SUCCESS", label: "正常完成" },
                  { value: "FAIL", label: "模拟失败" },
                ]}
              />
            </Form.Item>
            <Form.Item
              name="durationSeconds"
              label="演示时长（秒）"
              rules={[{ required: true }]}
            >
              <InputNumber min={1} max={30} precision={0} />
            </Form.Item>
          </Space>
          <Text type="secondary">
            受理后立即计 1 次，失败或取消仍计次。关闭页面不会取消后台任务。
          </Text>
        </Form>
        {submitError && (
          <Alert
            type="error"
            showIcon
            message={submitError}
            style={{ marginTop: 16 }}
          />
        )}
      </Modal>
      {!admin && selected && (
        <Details
          key={selected}
          id={selected}
          onClose={() => setSelected(undefined)}
          onCreated={(input) => {
            setSelected(undefined);
            create(input);
          }}
          onCancel={cancel}
        />
      )}
    </>
  );
}
