import { useEffect, useRef, useState } from "react";
import {
  Alert,
  Button,
  Card,
  Empty,
  Form,
  Input,
  InputNumber,
  Modal,
  Progress,
  Select,
  Space,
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
import { api } from "../api";
import {
  type TaskStatus,
  type TaskSummary,
  type TaskInput,
  type Quota,
  labels,
  colors,
  taskLabel,
  terminal,
  time,
} from "./tasks";
import TaskDetails from "./TaskDetails";
import TaskAdministration from "./TaskAdministration";
const { Title, Text, Paragraph } = Typography;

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
        timer = setTimeout(load, 4000);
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
      timer = setTimeout(load, 4000);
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
        task.admitted ? "排队与等待任务会取消，运行任务停止后续步骤。本次受理仍计入当日任务次数。" : "停止本次受理确认，尚未受理的任务不计次数。",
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
              创建模拟任务
            </Button>
          )}
        </Space>
      </div>
      <Alert
        type="info"
        showIcon
        icon={<ExperimentOutlined />}
        message="后台任务与恢复"
        description={
          admin
            ? "运维视图仅展示任务运行元数据，私人标题、输入和结果仅本人可见。"
            : "上传文档后，在资料库或 AI 科研问答中建立索引；本页查看进度、失败原因和已保存的分析结果。“创建模拟任务”只演示排队、重试与取消，不会调用对话模型。"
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
            每用户最多同时运行 {quota.concurrencyLimit} 项。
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
      {admin && <TaskAdministration refresh={refresh} onUpdated={() => setRefresh(value => value + 1)} />}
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
              : "执行服务状态未知"
            : online
              ? "执行服务在线"
              : "执行服务离线"}
        </Tag>
        <Text type="secondary">共 {total} 项</Text>
      </div>
      {online === false && (
        <Alert
          type="warning"
          showIcon
          message="模拟执行服务暂未在线，已受理任务会保持排队"
          description="本机开发时启动 Worker 即可处理尚未领取的任务，启动方式见项目说明；中断的执行会在租约到期后自动恢复。"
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
                    : "还没有任务，可先到资料库上传文档并建立索引"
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
              render: (value: TaskStatus, task: TaskSummary) => (
                <Tag color={colors[value]}>{taskLabel(task)}</Tag>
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
                style={{ width: 190 }}
                options={[
                  { value: "SUCCESS", label: "正常完成" },
                  { value: "FAIL", label: "模拟失败" },
                  { value: "FAIL_ONCE", label: "首次失败后恢复" },
                  { value: "RETRY_EXHAUSTION", label: "重试耗尽演示" },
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
            受理后计 1 次；同一任务的重试不重复计次，失败/取消不退还。关闭页面不会取消后台任务。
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
        <TaskDetails
          key={selected}
          id={selected}
          onClose={() => setSelected(undefined)}
          onCreated={(input) => {
            setSelected(undefined);
            create(input);
          }}
          onCancel={cancel}
          onUpdated={() => setRefresh(value => value + 1)}
        />
      )}
    </>
  );
}
