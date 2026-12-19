/**
 * 验证码发件邮箱的管理表单。编辑草稿、厂商预设、连接测试、启用与删除分开处理。
 * 表单只拿到脱敏状态，授权码不回显；保存/切换失败需要保留可继续修改的输入。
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
import { PlusOutlined, MailOutlined } from "@ant-design/icons";
import { api } from "../api";
const { Text, Title } = Typography;
type Profile = {
  id: string;
  name: string;
  provider: string;
  email: string;
  host: string;
  port: number;
  security: string;
  revision: number;
  hasSecret: boolean;
  active: boolean;
};
type Preset = {
  provider: string;
  label: string;
  host: string;
  port: number;
  security: string;
  domains: string[];
};
type Data = {
  profiles: Profile[];
  presets: Preset[];
  mode: "ENV" | "DATABASE" | "DISABLED";
  legacyFrom: string;
  encryptionReady: boolean;
};
/**
 * 渲染MailSettings组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function MailSettings() {
  const [data, setData] = useState<Data>(),
    [loading, setLoading] = useState(true),
    [error, setError] = useState(""),
    [refresh, setRefresh] = useState(0);
  const [open, setOpen] = useState(false),
    [target, setTarget] = useState<Profile>(),
    [saving, setSaving] = useState(false),
    [busy, setBusy] = useState<string>();
  const [form] = Form.useForm();
  const provider = Form.useWatch("provider", form),
    email = Form.useWatch("email", form),
    host = Form.useWatch("host", form),
    port = Form.useWatch("port", form),
    security = Form.useWatch("security", form);
  useEffect(() => {
    let active = true;
    setLoading(true);
    api<Data>("/admin/mail-profiles")
      .then((value) => {
        if (active) {
          setData(value);
          setError("");
        }
      })
      .catch((e) => active && setError(e.message))
      .finally(() => active && setLoading(false));
    return () => {
      active = false;
    };
  }, [refresh]);
  const current = data?.profiles.find((p) => p.active),
    preset = data?.presets.find((p) => p.provider === provider);
  const changedEndpoint =
    target &&
    (target.provider !== provider ||
      target.email !== email?.trim().toLowerCase() ||
      (provider === "CUSTOM" &&
        (target.host !== host || target.port !== port || target.security !== security)));
  /**
   * 把选中对象转为表单草稿，保留修订版本供保存校验。
   */
  function edit(profile?: Profile) {
    setTarget(profile);
    form.resetFields();
    form.setFieldsValue(
      profile
        ? {
            name: profile.name,
            provider: profile.provider,
            email: profile.email,
            host: profile.host,
            port: profile.port,
            security: profile.security,
            authorizationCode: "",
          }
        : {
            name: "QQ 验证码邮箱",
            provider: "QQ",
            email: "",
            host: "smtp.qq.com",
            port: 465,
            security: "SSL",
            authorizationCode: "",
          },
    );
    setOpen(true);
  }
  /**
   * 提交当前草稿；成功后刷新数据，失败保留输入供继续修改。
   */
  async function save() {
    const value = await form.validateFields();
    setSaving(true);
    try {
      await api(`/admin/mail-profiles${target ? "/" + target.id : ""}`, {
        method: target ? "PUT" : "POST",
        body: JSON.stringify({
          name: value.name,
          provider: value.provider,
          email: value.email,
          host: value.host,
          port: value.port,
          security: value.security,
          authorizationCode: value.authorizationCode,
          revision: target?.revision,
        }),
      });
      setOpen(false);
      form.resetFields();
      setRefresh((v) => v + 1);
      message.success(
        target?.active
          ? "邮箱配置已更新，后续验证码使用新配置"
          : "已保存，点击启用即可用于发送验证码",
      );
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
    /**
     * 执行已选中的配置操作并管理处理中状态。
     */
    async function perform() {
      setBusy(profile.id);
      try {
        await api(`/admin/mail-profiles/${profile.id}/activate`, {
          method: "POST",
          body: JSON.stringify({ enabled: !profile.active, revision: profile.revision }),
        });
        setRefresh((v) => v + 1);
        message.success(profile.active ? "验证码邮件发送已停用" : "已启用，后续验证码由此邮箱发送");
      } finally {
        setBusy(undefined);
      }
    }
    if (profile.active)
      Modal.confirm({
        title: "停用验证码邮件发送？",
        content: "邮箱验证码将暂时无法发送。已有账号仍可使用密码登录，启用其他邮箱后可恢复。",
        okText: "停用发送",
        cancelText: "取消",
        okButtonProps: { danger: true },
        onOk: perform,
      });
    else
      try {
        await perform();
      } catch (e) {
        message.error((e as Error).message);
      }
  }
  /**
   * 检查已保存连接的可用性，并展示测试结果。
   */
  async function test(profile: Profile) {
    setBusy(profile.id);
    try {
      const result = await api<{ message: string }>(`/admin/mail-profiles/${profile.id}/test`, {
        method: "POST",
        body: JSON.stringify({ revision: profile.revision }),
      });
      Modal.success({ title: "邮箱连接测试成功", content: result.message });
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setBusy(undefined);
    }
  }
  /**
   * 确认后删除当前对象，完成后刷新列表。
   */
  function remove(profile: Profile) {
    Modal.confirm({
      title: "删除这组邮箱配置？",
      content: "删除后需重新填写邮箱与授权码。当前启用的邮箱需要先切换或停用。",
      okText: "删除配置",
      cancelText: "取消",
      okButtonProps: { danger: true },
      onOk: async () => {
        await api(`/admin/mail-profiles/${profile.id}?revision=${profile.revision}`, {
          method: "DELETE",
        });
        setRefresh((v) => v + 1);
      },
    });
  }
  return (
    <>
      <div className="settingsToolbar">
        <div>
          <Title level={4}>验证码邮件</Title>
          <Text type="secondary">配置注册与登录验证码的发件邮箱</Text>
        </div>
        <Button
          type="primary"
          icon={<PlusOutlined />}
          onClick={() => edit()}
          disabled={data?.encryptionReady === false}
        >
          添加邮箱配置
        </Button>
      </div>
      {data?.encryptionReady === false && (
        <Alert
          type="warning"
          showIcon
          message="服务端加密主密钥尚未配置，暂不能保存授权码"
          style={{ marginBottom: 16 }}
        />
      )}
      <Alert
        showIcon
        type="info"
        icon={<MailOutlined />}
        message="同时启用一个发件邮箱，切换后立即用于新的验证码邮件"
        description="支持 QQ、网易及其他 SMTP 邮箱。启用前自动校验连接和授权；失败时保留原启用项。授权码加密保存，编辑留空可保留。连接测试不发送邮件。"
        style={{ marginBottom: 20 }}
      />
      <Card className="mailCurrent">
        <Text type="secondary">当前验证码发件邮箱</Text>
        <Title level={4}>
          {current?.email || (data?.mode === "ENV" ? data.legacyFrom : "未启用")}
        </Title>
        <Space wrap>
          <Tag color={data?.mode === "DISABLED" ? "default" : "green"}>
            {data?.mode === "ENV" ? "使用启动配置" : current ? "已启用" : "已停用"}
          </Tag>
          <Text type="secondary">
            {current
              ? `${current.name} · ${current.host}:${current.port} · ${current.security === "SSL" ? "SSL/TLS" : current.security}`
              : data?.mode === "DISABLED"
                ? "请启用一组邮箱配置以恢复验证码发送"
                : "新增并启用邮箱后，即可在此页面切换"}
          </Text>
        </Space>
      </Card>
      {error && (
        <Alert
          type="error"
          showIcon
          message={error}
          action={<Button onClick={() => setRefresh((v) => v + 1)}>重试</Button>}
        />
      )}
      <Card className="modelTable">
        <Table<Profile>
          rowKey="id"
          loading={loading}
          dataSource={data?.profiles || []}
          pagination={false}
          scroll={{ x: 900 }}
          columns={[
            {
              title: "配置 / 发件邮箱",
              render: (_, p) => (
                <>
                  <Text strong>{p.name}</Text>
                  <br />
                  <Text>{p.email}</Text>
                  <br />
                  <Text type="secondary">
                    {data?.presets.find((v) => v.provider === p.provider)?.label}
                  </Text>
                </>
              ),
            },
            {
              title: "SMTP",
              render: (_, p) => (
                <>
                  <Text>
                    {p.host}:{p.port}
                  </Text>
                  <br />
                  <Text type="secondary">{p.security === "SSL" ? "SSL/TLS" : p.security}</Text>
                </>
              ),
            },
            { title: "授权码", width: 100, render: () => <Tag>已加密保存</Tag> },
            {
              title: "状态",
              width: 100,
              render: (_, p) => (
                <Tag color={p.active ? "green" : "default"}>{p.active ? "已启用" : "未启用"}</Tag>
              ),
            },
            {
              title: "操作",
              width: 300,
              render: (_, p) => (
                <Space wrap size={0}>
                  <Button
                    type="link"
                    loading={busy === p.id}
                    disabled={!!busy && busy !== p.id}
                    onClick={() => activate(p)}
                  >
                    {p.active ? "停用" : "启用此邮箱"}
                  </Button>
                  <Button type="link" disabled={!!busy} onClick={() => test(p)}>
                    测试连接
                  </Button>
                  <Button type="link" disabled={!!busy} onClick={() => edit(p)}>
                    编辑
                  </Button>
                  <Button
                    type="link"
                    danger
                    disabled={!!busy || p.active}
                    onClick={() => remove(p)}
                  >
                    删除
                  </Button>
                </Space>
              ),
            },
          ]}
        />
      </Card>
      <Modal
        open={open}
        title={target ? "编辑邮箱配置" : "添加邮箱配置"}
        onCancel={() => !saving && setOpen(false)}
        onOk={save}
        confirmLoading={saving}
        okText="保存配置"
        cancelText="取消"
        destroyOnClose
        maskClosable={!saving}
      >
        <Form form={form} layout="vertical" disabled={saving} style={{ marginTop: 20 }}>
          <Form.Item
            name="name"
            label="配置名称"
            rules={[{ required: true, whitespace: true, max: 80 }]}
          >
            <Input maxLength={80} placeholder="例如：网易注册验证码" />
          </Form.Item>
          <Form.Item name="provider" label="邮箱服务商" rules={[{ required: true }]}>
            <Select
              options={data?.presets.map((p) => ({ value: p.provider, label: p.label }))}
              onChange={(value) => {
                const p = data?.presets.find((p) => p.provider === value);
                if (p)
                  form.setFieldsValue({
                    host: p.host,
                    port: p.port,
                    security: p.security,
                    name: target ? form.getFieldValue("name") : p.label + " 验证码邮箱",
                  });
              }}
            />
          </Form.Item>
          <Form.Item
            name="email"
            label="发件邮箱"
            rules={[{ required: true, type: "email", max: 254 }]}
          >
            <Input
              autoComplete="off"
              placeholder={
                preset?.domains[0] ? `yourname@${preset.domains[0]}` : "sender@example.com"
              }
            />
          </Form.Item>
          {provider === "CUSTOM" ? (
            <>
              <Form.Item name="host" label="SMTP 服务器" rules={[{ required: true, max: 253 }]}>
                <Input placeholder="smtp.example.com" />
              </Form.Item>
              <Space align="start" style={{ width: "100%" }}>
                <Form.Item
                  name="port"
                  label="端口"
                  rules={[{ required: true }, { type: "integer", min: 1, max: 65535 }]}
                >
                  <InputNumber min={1} max={65535} precision={0} />
                </Form.Item>
                <Form.Item name="security" label="加密方式" rules={[{ required: true }]}>
                  <Select
                    style={{ width: 180 }}
                    options={[
                      { value: "SSL", label: "SSL/TLS" },
                      { value: "STARTTLS", label: "STARTTLS" },
                    ]}
                  />
                </Form.Item>
              </Space>
            </>
          ) : (
            <>
              <Form.Item name="host" hidden>
                <Input />
              </Form.Item>
              <Form.Item name="port" hidden>
                <InputNumber />
              </Form.Item>
              <Form.Item name="security" hidden>
                <Input />
              </Form.Item>
              <p className="smtpPreset">
                <Text type="secondary">
                  {preset?.host} · {preset?.port} · SSL/TLS（自动配置）
                </Text>
              </p>
            </>
          )}
          <Form.Item
            name="authorizationCode"
            label="授权码"
            rules={[
              {
                required: !target?.hasSecret || !!changedEndpoint,
                message: "请输入该邮箱的 SMTP 授权码",
              },
              { max: 1024 },
            ]}
            extra={
              target?.hasSecret
                ? "留空保留现有授权码；修改邮箱或 SMTP 地址后需重新填写。"
                : "请先在邮箱网页中开启 SMTP，并填写生成的授权码。"
            }
          >
            <Input.Password
              autoComplete="new-password"
              placeholder={target?.hasSecret ? "留空保留现有授权码" : "输入邮箱授权码"}
            />
          </Form.Item>
          {target?.active && (
            <Text type="secondary">
              当前配置已启用，保存前会校验连接，成功后用于新的验证码邮件。
            </Text>
          )}
        </Form>
      </Modal>
    </>
  );
}
