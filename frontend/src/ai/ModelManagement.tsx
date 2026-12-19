/**
 * 管理员模型配置界面。表单维护新增/编辑草稿，保存、启用、测试与删除调用配置接口。
 * 列表只显示脱敏信息；编辑密钥时的留空语义由后端协议决定，切换配置会刷新展示。
 */
import { useEffect, useState } from "react";
import {
  Alert,
  Button,
  Card,
  Form,
  Input,
  InputNumber,
  Modal,
  Select,
  Space,
  Table,
  Tag,
  Typography,
  message,
} from "antd";
import { PlusOutlined, ApiOutlined } from "@ant-design/icons";
import { api } from "../api";
const { Title, Text } = Typography;
type Profile = {
  id: string;
  name: string;
  kind: string;
  provider: string;
  baseUrl: string;
  model: string;
  keyHint: string;
  hasKey: boolean;
  active: boolean;
  revision: number;
  maxTokens: number;
};
const providers = [
  {
    value: "DEEPSEEK",
    label: "DeepSeek",
    url: "https://api.deepseek.com",
    model: "deepseek-flash",
  },
  {
    value: "DASHSCOPE",
    label: "阿里云百炼 / 千问",
    url: "https://dashscope.aliyuncs.com/compatible-mode/v1",
    model: "",
  },
  { value: "SILICONFLOW", label: "硅基流动", url: "https://api.siliconflow.cn/v1", model: "" },
  { value: "MOONSHOT", label: "Moonshot / Kimi", url: "https://api.moonshot.cn/v1", model: "" },
  { value: "ZHIPU", label: "智谱 GLM", url: "https://open.bigmodel.cn/api/paas/v4", model: "" },
  { value: "OPENAI_COMPATIBLE", label: "其他 OpenAI 兼容接口", url: "", model: "" },
  {
    value: "LOCAL",
    label: "本地 Embedding（无需 API Key）",
    url: "",
    model: "sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2",
  },
];
/**
 * 渲染ModelManagement组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function ModelManagement({ embedded = false }: { embedded?: boolean }) {
  const [profiles, setProfiles] = useState<Profile[]>([]),
    [loading, setLoading] = useState(true),
    [error, setError] = useState("");
  const [open, setOpen] = useState(false),
    [target, setTarget] = useState<Profile>(),
    [saving, setSaving] = useState(false),
    [testing, setTesting] = useState<string>();
  const [revision, setRevision] = useState(0),
    [form] = Form.useForm();
  const provider = Form.useWatch("provider", form),
    kind = Form.useWatch("kind", form),
    baseUrl = Form.useWatch("baseUrl", form);
  useEffect(() => {
    let active = true;
    setLoading(true);
    api<{ profiles: Profile[] }>("/admin/models")
      .then((data) => {
        if (active) {
          setProfiles(data.profiles);
          setError("");
        }
      })
      .catch((e) => active && setError(e.message))
      .finally(() => active && setLoading(false));
    return () => {
      active = false;
    };
  }, [revision]);
  /**
   * 把选中对象转为表单草稿，保留修订版本供保存校验。
   */
  function edit(profile?: Profile) {
    setTarget(profile);
    form.resetFields();
    form.setFieldsValue(
      profile
        ? { ...profile, apiKey: "" }
        : {
            name: "",
            kind: "CHAT",
            provider: "DEEPSEEK",
            baseUrl: "https://api.deepseek.com",
            model: "deepseek-flash",
            maxTokens: 1536,
          },
    );
    setOpen(true);
  }
  /**
   * 提交当前草稿；成功后刷新数据，失败保留输入供继续修改。
   */
  async function save() {
    const values = await form.validateFields();
    setSaving(true);
    try {
      await api(`/admin/models${target ? "/" + target.id : ""}`, {
        method: target ? "PUT" : "POST",
        body: JSON.stringify({ ...values, revision: target?.revision }),
      });
      setOpen(false);
      form.resetFields();
      setRevision((v) => v + 1);
      message.success("配置已保存，密钥仅保存在服务端");
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setSaving(false);
    }
  }
  /**
   * 请求切换启用配置，成功后重新读取实际启用项。
   */
  async function activate(profile: Profile) {
    try {
      await api(`/admin/models/${profile.id}/activate`, {
        method: "POST",
        body: JSON.stringify({ enabled: !profile.active }),
      });
      setRevision((v) => v + 1);
      message.success(profile.active ? "已停用，新请求将按可用配置处理" : "已切换启用配置");
    } catch (e) {
      message.error((e as Error).message);
    }
  }
  /**
   * 检查已保存连接的可用性，并展示测试结果。
   */
  async function test(profile: Profile) {
    setTesting(profile.id);
    try {
      const result = await api<{ ok: boolean; message: string; models?: string[] }>(
        `/admin/models/${profile.id}/test`,
        { method: "POST" },
      );
      Modal.info({
        title: result.ok ? "连接测试成功" : "连接测试未通过",
        content: (
          <>
            <p>{result.message}</p>
            {result.models && (
              <Text type="secondary">可用模型：{result.models.slice(0, 15).join("、")}</Text>
            )}
          </>
        ),
      });
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setTesting(undefined);
    }
  }
  /**
   * 确认后删除当前对象，完成后刷新列表。
   */
  function remove(profile: Profile) {
    Modal.confirm({
      title: "删除这组模型配置？",
      content:
        "使用该配置的现有任务会阻止删除。删除 Embedding 配置后，对应索引需要重新配置并重建。",
      okText: "删除配置",
      cancelText: "取消",
      okButtonProps: { danger: true },
      onOk: async () => {
        await api(`/admin/models/${profile.id}`, { method: "DELETE" });
        setRevision((v) => v + 1);
      },
    });
  }
  return (
    <>
      <div className={embedded ? "settingsToolbar" : "pageHead"}>
        <div>
          {!embedded && <div className="eyebrow">MODEL CONNECTIONS</div>}
          <Title level={embedded ? 4 : 2}>模型 API 配置</Title>
          <Text type="secondary">为科研问答选择模型，分别管理对话与向量服务</Text>
        </div>
        <Button type="primary" icon={<PlusOutlined />} onClick={() => edit()}>
          添加模型配置
        </Button>
      </div>
      <Alert
        type="info"
        showIcon
        icon={<ApiOutlined />}
        message="每种用途同时启用一组配置"
        description="可保存多家厂商、多组 API Key，再选择当前启用项。切换影响新任务；已受理任务保留原配置。密钥加密保存，页面不会回显完整值。"
        style={{ marginBottom: 24 }}
      />
      <div className="modelSummaryGrid">
        {["CHAT", "EMBEDDING"].map((type) => {
          const current = profiles.find((p) => p.kind === type && p.active);
          return (
            <Card key={type}>
              <Text type="secondary">{type === "CHAT" ? "当前对话模型" : "当前 Embedding"}</Text>
              <Title level={4}>{current?.name || "未启用"}</Title>
              <Text type="secondary">
                {current?.model ||
                  (type === "CHAT" ? "问答将明确使用模拟模式" : "请先启用后再建立索引")}
              </Text>
            </Card>
          );
        })}
      </div>
      {error && (
        <Alert
          type="error"
          showIcon
          message={error}
          action={<Button onClick={() => setRevision((v) => v + 1)}>重试</Button>}
        />
      )}
      <Card className="modelTable">
        <Table<Profile>
          rowKey="id"
          loading={loading}
          dataSource={profiles}
          pagination={false}
          scroll={{ x: 950 }}
          columns={[
            {
              title: "配置",
              render: (_, p) => (
                <>
                  <Text strong>{p.name}</Text>
                  <br />
                  <Text type="secondary">
                    {providers.find((v) => v.value === p.provider)?.label}
                  </Text>
                </>
              ),
            },
            {
              title: "用途 / 模型",
              render: (_, p) => (
                <>
                  <Tag>{p.kind === "CHAT" ? "对话生成" : "文本向量"}</Tag>
                  <br />
                  <Text>{p.model}</Text>
                </>
              ),
            },
            {
              title: "API Key",
              width: 130,
              render: (_, p) => <Text code>{p.provider === "LOCAL" ? "无需密钥" : p.keyHint}</Text>,
            },
            {
              title: "状态",
              width: 90,
              render: (_, p) => (
                <Tag color={p.active ? "green" : "default"}>{p.active ? "已启用" : "未启用"}</Tag>
              ),
            },
            {
              title: "操作",
              width: 285,
              render: (_, p) => (
                <Space wrap size={0}>
                  <Button type="link" onClick={() => activate(p)}>
                    {p.active ? "停用" : "启用此配置"}
                  </Button>
                  <Button type="link" loading={testing === p.id} onClick={() => test(p)}>
                    测试连接
                  </Button>
                  <Button type="link" onClick={() => edit(p)}>
                    编辑
                  </Button>
                  <Button type="link" danger onClick={() => remove(p)}>
                    删除
                  </Button>
                </Space>
              ),
            },
          ]}
        />
      </Card>
      <Modal
        title={target ? "编辑模型配置" : "添加模型配置"}
        open={open}
        onCancel={() => !saving && setOpen(false)}
        onOk={save}
        confirmLoading={saving}
        okText="保存配置"
        cancelText="取消"
        destroyOnClose
        maskClosable={!saving}
      >
        <Form layout="vertical" form={form} disabled={saving} style={{ marginTop: 20 }}>
          <Form.Item
            name="name"
            label="配置名称"
            rules={[{ required: true, whitespace: true, max: 80 }]}
          >
            <Input placeholder="例如：DeepSeek 科研问答" maxLength={80} />
          </Form.Item>
          <Form.Item name="kind" label="用途" rules={[{ required: true }]}>
            <Select
              disabled={!!target}
              options={[
                { value: "CHAT", label: "对话生成" },
                { value: "EMBEDDING", label: "Embedding 文本向量" },
              ]}
              onChange={(value) => {
                const p = providers.find(
                  (p) => p.value === (value === "EMBEDDING" ? "LOCAL" : "DEEPSEEK"),
                )!;
                form.setFieldsValue({
                  provider: p.value,
                  baseUrl: p.url,
                  model: p.model,
                  apiKey: "",
                });
              }}
            />
          </Form.Item>
          <Form.Item name="provider" label="模型厂商" rules={[{ required: true }]}>
            <Select
              options={providers.filter((p) =>
                kind === "EMBEDDING"
                  ? !["DEEPSEEK", "MOONSHOT"].includes(p.value)
                  : p.value !== "LOCAL",
              )}
              onChange={(value) => {
                const p = providers.find((p) => p.value === value)!;
                form.setFieldsValue({
                  baseUrl: p.url,
                  model: kind === "EMBEDDING" && p.value !== "LOCAL" ? "" : p.model,
                });
              }}
            />
          </Form.Item>
          {provider !== "LOCAL" && (
            <>
              <Form.Item
                name="baseUrl"
                label="API Base URL"
                rules={[{ required: true, type: "url" }]}
                extra="填写厂商提供的 HTTPS 兼容接口地址，不含 /chat/completions。"
              >
                <Input placeholder="https://api.example.com/v1" />
              </Form.Item>
              <Form.Item
                name="apiKey"
                label="API Key"
                rules={[
                  {
                    required:
                      !target?.hasKey || target.provider !== provider || target.baseUrl !== baseUrl,
                    message: "请输入 API Key",
                  },
                ]}
                extra={
                  target?.hasKey ? "留空保留当前密钥；填写新值即可更换。" : "保存后只显示末尾四位。"
                }
              >
                <Input.Password
                  autoComplete="new-password"
                  placeholder={target?.hasKey ? "留空保留现有密钥" : "输入厂商 API Key"}
                />
              </Form.Item>
            </>
          )}
          <Form.Item name="model" label="模型名称" rules={[{ required: true, max: 160 }]}>
            {provider === "LOCAL" ? (
              <Select
                options={[
                  "sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2",
                  "BAAI/bge-small-zh-v1.5",
                  "BAAI/bge-small-en-v1.5",
                ].map((value) => ({ value, label: value }))}
              />
            ) : (
              <Input
                placeholder={kind === "CHAT" ? "例如 deepseek-flash" : "例如 text-embedding-v4"}
              />
            )}
          </Form.Item>
          <Form.Item
            name="maxTokens"
            hidden={kind !== "CHAT"}
            label="单次最大输出 Token"
            rules={[{ required: true }, { type: "integer", min: 1, message: "请输入正整数" }]}
            extra="不设平台固定上限，实际可用范围以所选模型接口为准。"
          >
            <InputNumber min={1} precision={0} style={{ width: "100%" }} />
          </Form.Item>
        </Form>
      </Modal>
    </>
  );
}
