/**
 * 邮箱验证码与密码登录页。表单状态、发送倒计时和提交中状态保存在组件内，登录成功把用户交回 App。
 * 记住邮箱和记住登录是不同选项：前者辅助输入，真正的登录有效期由服务端会话决定。
 */
import { useEffect, useState } from "react";
import { Button, Card, Checkbox, Form, Input, message, Space, Tabs, Typography } from "antd";
import { BookOutlined, LockOutlined, MailOutlined } from "@ant-design/icons";
import { api, type User } from "../api";
const { Title, Paragraph } = Typography;

type Mode = "PASSWORD" | "CODE";
const EMAIL_KEY = "researchhub:remembered-email";
/**
 * 读取本地保存的邮箱辅助输入，不将其作为登录凭据。
 */
function savedEmail() {
  try {
    return localStorage.getItem(EMAIL_KEY) ?? "";
  } catch {
    return "";
  }
}
/**
 * 渲染Login组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function Login({ onLogin }: { onLogin: (user: User) => void }) {
  const [form] = Form.useForm();
  const [rememberMe, setRememberMe] = useState(true);
  const [mode, setMode] = useState<Mode>("PASSWORD");
  const [busy, setBusy] = useState(false);
  const [sending, setSending] = useState(false);
  const [cooldowns, setCooldowns] = useState<Record<string, number>>({});
  const [now, setNow] = useState(Date.now());
  const email = Form.useWatch("email", form)?.trim().toLowerCase() ?? "";
  const seconds = Math.max(0, Math.ceil(((cooldowns[email] ?? 0) - now) / 1000));
  useEffect(() => {
    const id = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(id);
  }, []);
  /**
   * 执行当前发送操作，并更新倒计时或消息状态。
   */
  async function send() {
    try {
      await form.validateFields(["email"]);
      setSending(true);
      await api("/auth/code", {
        method: "POST",
        body: JSON.stringify({ email }),
      });
      setCooldowns((c) => ({ ...c, [email]: Date.now() + 60000 }));
      setNow(Date.now());
      message.success("验证码已发送，请查看邮箱");
    } catch (e) {
      if (e instanceof Error) message.error(e.message);
    } finally {
      setSending(false);
    }
  }
  /**
   * 提交当前表单，避免重复操作并处理服务端错误。
   */
  async function submit(values: { email: string; code?: string; password?: string }) {
    try {
      setBusy(true);
      const body =
        mode === "PASSWORD"
          ? { email: values.email, method: mode, password: values.password }
          : { email: values.email, method: mode, code: values.code };
      const user = await api<User>("/auth/login", {
        method: "POST",
        body: JSON.stringify({ ...body, rememberMe }),
      });
      // 本地只记邮箱；密码始终交给浏览器密码管理器，登录凭据使用 HttpOnly Cookie。
      try {
        if (rememberMe) localStorage.setItem(EMAIL_KEY, user.email);
        else localStorage.removeItem(EMAIL_KEY);
      } catch {
        /* 浏览器禁用本地存储时仍可正常登录。 */
      }
      onLogin(user);
      message.success("欢迎回来");
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <div className="loginPage">
      <div className="loginIntro">
        <div className="wordmark">
          <div className="brandIcon">R</div> ResearchHub
        </div>
        <div className="introBody">
          <div className="eyebrow">科研协作 · 从这里开始</div>
          <h1>
            让研究工作
            <br />
            更有条理。
          </h1>
          <p>一个简洁、可信的科研工作台。用邮箱连接你的知识、想法与协作。</p>
          <div className="introDecor">
            <BookOutlined />
            记录想法，连接知识与协作
          </div>
        </div>
        <div className="introFooter">让每一步探索都有迹可循</div>
      </div>
      <div className="loginSide">
        <Card className="loginCard" bordered={false}>
          <div className="miniLabel">欢迎使用</div>
          <Title level={2}>登录 ResearchHub</Title>
          <Paragraph type="secondary">选择适合你的登录方式</Paragraph>
          <Tabs
            activeKey={mode}
            onChange={(key) => {
              setMode(key as Mode);
              form.setFields([
                { name: "password", errors: [] },
                { name: "code", errors: [] },
              ]);
            }}
            items={[
              {
                key: "PASSWORD",
                label: (
                  <span>
                    <LockOutlined /> 密码登录
                  </span>
                ),
              },
              {
                key: "CODE",
                label: (
                  <span>
                    <MailOutlined /> 验证码登录
                  </span>
                ),
              },
            ]}
          />
          <Form
            form={form}
            initialValues={{ email: savedEmail() }}
            layout="vertical"
            onFinish={submit}
            requiredMark={false}
          >
            <Form.Item
              name="email"
              label="邮箱地址"
              rules={[{ required: true, type: "email", message: "请输入有效邮箱" }]}
            >
              <Input size="large" placeholder="name@lab.edu" autoComplete="username" />
            </Form.Item>
            {mode === "PASSWORD" ? (
              <Form.Item
                name="password"
                label="密码"
                rules={[{ required: true, message: "请输入密码" }]}
                preserve={false}
              >
                <Input.Password
                  size="large"
                  placeholder="请输入密码"
                  autoComplete="current-password"
                  maxLength={72}
                />
              </Form.Item>
            ) : (
              <Form.Item
                name="code"
                label="验证码"
                rules={[
                  {
                    required: true,
                    pattern: /^\d{6}$/,
                    message: "请输入 6 位验证码",
                  },
                ]}
                preserve={false}
              >
                <Space.Compact style={{ width: "100%" }}>
                  <Input
                    size="large"
                    placeholder="6 位数字"
                    maxLength={6}
                    autoComplete="one-time-code"
                  />
                  <Button
                    size="large"
                    disabled={seconds > 0 || busy}
                    loading={sending}
                    onClick={send}
                  >
                    {seconds ? `${seconds}s 后重发` : "获取验证码"}
                  </Button>
                </Space.Compact>
              </Form.Item>
            )}
            <div className="rememberLogin">
              <Checkbox
                checked={rememberMe}
                onChange={(event) => {
                  setRememberMe(event.target.checked);
                  if (!event.target.checked) {
                    try {
                      localStorage.removeItem(EMAIL_KEY);
                    } catch {}
                  }
                }}
              >
                保持登录 7 天
              </Checkbox>
            </div>
            <Button
              size="large"
              type="primary"
              block
              htmlType="submit"
              loading={busy}
              disabled={sending}
            >
              进入工作台
            </Button>
          </Form>
          <div className="formNote">
            {mode === "PASSWORD"
              ? "尚未设置密码？请用验证码登录后，在个人信息中设置。"
              : "首次验证码登录将自动创建普通用户账号"}
          </div>
        </Card>
      </div>
    </div>
  );
}
