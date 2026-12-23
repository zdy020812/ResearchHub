/**
 * 应用入口、路由与登录用户状态。App 决定展示登录页还是应用布局，管理菜单与路由按角色展示；后端仍执行真正的权限校验。
 * Dashboard 是工作台，Profile 修改本人资料，AdminUsers 管理账号。先从 api.ts 理解统一请求，再跟踪页面函数。
 */
import React, { lazy, Suspense, useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import {
  BrowserRouter,
  Link,
  Navigate,
  Route,
  Routes,
  useNavigate,
  useLocation,
} from "react-router-dom";
import {
  Button,
  Card,
  ConfigProvider,
  Form,
  Input,
  Layout,
  Menu,
  message,
  Result,
  Space,
  Spin,
  Alert,
  Table,
  Tag,
  Typography,
  Modal,
  Badge,
} from "antd";
import {
  BookOutlined,
  GlobalOutlined,
  EditOutlined,
  DashboardOutlined,
  LogoutOutlined,
  TeamOutlined,
  UserOutlined,
  ExperimentOutlined,
  MessageOutlined,
  CommentOutlined,
  SettingOutlined,
  ThunderboltOutlined,
  ClockCircleOutlined,
} from "@ant-design/icons";
import { api, displayName, type User, type AdminUser } from "./api";
import zhCN from "antd/locale/zh_CN";
import "./style.css";
import Login from "./auth/Login";
import UserAvatar from "./profile/UserAvatar";
import AvatarEditor from "./profile/AvatarEditor";
import useImNotifications from "./im/useImNotifications";
import { VoiceCallProvider } from "./im/VoiceCalls";
const Library = lazy(() => import("./library/Library"));
const ResearchCenter = lazy(() => import("./research/ResearchCenter"));
const Websites = lazy(() => import("./websites/Websites"));
const TaskCenter = lazy(() => import("./tasks/TaskCenter"));
const Chat = lazy(() => import("./ai/Chat"));
const SystemSettings = lazy(() => import("./settings/SystemSettings"));
const GpuOverview = lazy(() => import("./gpu/GpuOverview"));
const Attendance = lazy(() => import("./attendance/Attendance"));
const AttendanceAdministration = lazy(() => import("./attendance/AttendanceAdministration"));
const MessageCenter = lazy(() => import("./im/MessageCenter"));
const Community = lazy(() => import("./community/Community"));
const CommunityAdministration = lazy(() => import("./community/CommunityAdministration"));
const { Sider, Content, Header } = Layout;
const { Title, Text, Paragraph } = Typography;
/**
 * 渲染App组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
function App() {
  const [user, setUser] = useState<User | null>(null),
    [loading, setLoading] = useState(true);
  // 登录后维持全局即时通讯连接，切换页面时仍能接收未读提醒。
  const im = useImNotifications(user?.id);
  const nav = useNavigate();
  const location = useLocation();
  const [connectionError, setConnectionError] = useState(false);
  const refresh = () => {
    setLoading(true);
    setConnectionError(false);
    api<User>("/me")
      .then(setUser)
      .catch((e) => {
        setUser(null);
        setConnectionError(e.status !== 401);
      })
      .finally(() => setLoading(false));
  };
  useEffect(() => {
    refresh();
    const expired = () => setUser(null);
    window.addEventListener("auth-expired", expired);
    return () => window.removeEventListener("auth-expired", expired);
  }, []);
  if (loading)
    return (
      <div className="center">
        <Spin size="large" />
      </div>
    );
  if (connectionError)
    return (
      <Result
        status="warning"
        title="暂时无法连接服务"
        subTitle="请确认后端、MySQL 和 Redis 已启动后重试。"
        extra={<Button onClick={refresh}>重新连接</Button>}
      />
    );
  const routes = (
    <Routes>
      <Route
        path="/login"
        element={
          user ? (
            <Navigate to="/dashboard" />
          ) : (
            <Login
              onLogin={(u) => {
                setUser(u);
                nav("/dashboard");
              }}
            />
          )
        }
      />
      <Route
        path="/*"
        element={
          user ? (
            <Layout className="shell">
              <Sider width={240} theme="light" className="sider">
                <div className="brand">
                  <div className="brandIcon">R</div>
                  <div>
                    <b>ResearchHub</b>
                    <small>科研协作工作台</small>
                  </div>
                </div>
                <Menu
                  mode="inline"
                  selectedKeys={[location.pathname]}
                  items={[
                    {
                      key: "/dashboard",
                      icon: <DashboardOutlined />,
                      label: <Link to="/dashboard">工作台</Link>,
                    },
                    {
                      key: "/library",
                      icon: <BookOutlined />,
                      label: <Link to="/library">资料库</Link>,
                    },
                    {
                      key: "/websites",
                      icon: <GlobalOutlined />,
                      label: <Link to="/websites">网页收藏</Link>,
                    },
                    {
                      key: "/messages",
                      icon: <CommentOutlined />,
                      label: (
                        <Link to="/messages">
                          消息中心{" "}
                          <Badge count={im.badge.unread + im.badge.requests} overflowCount={99} />
                          {!!im.badge.mentions && (
                            <span
                              className="imNavMention"
                              aria-label="有群成员@我"
                              title="有群成员@我"
                            >
                              @
                            </span>
                          )}
                        </Link>
                      ),
                    },
                    {
                      key: "/community",
                      icon: <TeamOutlined />,
                      label: <Link to="/community">经验社区</Link>,
                    },
                    {
                      key: "/resources",
                      icon: <ThunderboltOutlined />,
                      label: <Link to="/resources">算力中心</Link>,
                    },
                    {
                      key: "/chat",
                      icon: <MessageOutlined />,
                      label: <Link to="/chat">AI 科研问答</Link>,
                    },
                    {
                      key: "/research",
                      icon: <ExperimentOutlined />,
                      label: <Link to="/research">实验与报告</Link>,
                    },
                    {
                      key: "/tasks",
                      icon: <ExperimentOutlined />,
                      label: <Link to="/tasks">任务中心</Link>,
                    },
                    {
                      key: "/attendance",
                      icon: <ClockCircleOutlined />,
                      label: <Link to="/attendance">我的打卡</Link>,
                    },
                    {
                      key: "/profile",
                      icon: <UserOutlined />,
                      label: <Link to="/profile">个人信息</Link>,
                    },
                    ...(user.role === "ADMIN"
                      ? [
                          {
                            key: "/admin/library",
                            icon: <BookOutlined />,
                            label: <Link to="/admin/library">公共文档管理</Link>,
                          },
                          {
                            key: "/admin/tasks",
                            icon: <ExperimentOutlined />,
                            label: <Link to="/admin/tasks">任务运维</Link>,
                          },
                          {
                            key: "/admin/settings",
                            icon: <SettingOutlined />,
                            label: <Link to="/admin/settings">系统配置</Link>,
                          },
                          {
                            key: "/admin/community",
                            icon: <TeamOutlined />,
                            label: <Link to="/admin/community">社区管理</Link>,
                          },
                          {
                            key: "/admin/attendance",
                            icon: <ClockCircleOutlined />,
                            label: <Link to="/admin/attendance">打卡管理</Link>,
                          },
                          {
                            key: "/admin/statistics",
                            icon: <DashboardOutlined />,
                            label: <Link to="/admin/statistics">平台统计</Link>,
                          },
                          {
                            key: "/admin/users",
                            icon: <TeamOutlined />,
                            label: <Link to="/admin/users">用户管理</Link>,
                          },
                        ]
                      : []),
                  ]}
                />
                <div className="siderFoot">ResearchHub · 研究始于连接</div>
              </Sider>
              <Layout>
                <Header className="topbar">
                  <span>单实验室科研平台</span>
                  <Space>
                    <Tag color="blue">{user.role === "ADMIN" ? "管理员" : "普通用户"}</Tag>
                    <UserAvatar user={user} />
                    <Text>{displayName(user)}</Text>
                    <Button
                      type="text"
                      icon={<LogoutOutlined />}
                      onClick={async () => {
                        try {
                          await api("/auth/logout", { method: "POST" });
                          setUser(null);
                          nav("/login");
                        } catch (e) {
                          message.error((e as Error).message);
                        }
                      }}
                    >
                      退出
                    </Button>
                  </Space>
                </Header>
                <nav className="mobileNav">
                  <Link to="/dashboard">工作台</Link>
                  <Link to="/attendance">我的打卡</Link>
                  <Link to="/profile">个人信息</Link>
                  <Link to="/library">资料库</Link>
                  <Link to="/websites">网页收藏</Link>
                  <Link to="/messages">
                    消息中心{" "}
                    <Badge count={im.badge.unread + im.badge.requests} overflowCount={99} />
                    {!!im.badge.mentions && (
                      <span className="imNavMention" aria-label="有群成员@我" title="有群成员@我">
                        @
                      </span>
                    )}
                  </Link>
                  <Link to="/community">经验社区</Link>
                  <Link to="/resources">算力中心</Link>
                  <Link to="/tasks">任务中心</Link>
                  <Link to="/chat">AI 问答</Link>
                  <Link to="/research">实验与报告</Link>
                  {user.role === "ADMIN" && (
                    <>
                      <Link to="/admin/tasks">任务运维</Link>
                      <Link to="/admin/users">用户管理</Link>
                      <Link to="/admin/settings">系统配置</Link>
                      <Link to="/admin/community">社区管理</Link>
                      <Link to="/admin/attendance">打卡管理</Link>
                      <Link to="/admin/statistics">平台统计</Link>
                    </>
                  )}
                </nav>
                <Content
                  className={
                    location.pathname === "/websites" ? "content websiteContent" : "content"
                  }
                >
                  <Routes>
                    <Route path="dashboard" element={<Dashboard user={user} />} />
                    <Route
                      path="research"
                      element={
                        <Suspense fallback={<Spin />}>
                          <ResearchCenter />
                        </Suspense>
                      }
                    />
                    <Route
                      path="profile"
                      element={
                        <Profile
                          user={user}
                          onProfileChanged={setUser}
                          onPasswordChanged={() => {
                            setUser(null);
                            nav("/login");
                          }}
                        />
                      }
                    />
                    <Route
                      path="chat"
                      element={
                        <Suspense fallback={<Spin />}>
                          <Chat />
                        </Suspense>
                      }
                    />
                    <Route
                      path="admin/gpus"
                      element={
                        user.role === "ADMIN" ? (
                          <Navigate to="/resources?tab=manage" replace />
                        ) : (
                          <Result status="403" title="无管理权限" />
                        )
                      }
                    />
                    <Route
                      path="resources"
                      element={
                        <Suspense fallback={<Spin />}>
                          <GpuOverview admin={user.role === "ADMIN"} userId={user.id} />
                        </Suspense>
                      }
                    />
                    <Route
                      path="attendance"
                      element={
                        <Suspense fallback={<Spin />}>
                          <Attendance />
                        </Suspense>
                      }
                    />
                    <Route
                      path="admin/attendance"
                      element={
                        user.role === "ADMIN" ? (
                          <Suspense fallback={<Spin />}>
                            <AttendanceAdministration />
                          </Suspense>
                        ) : (
                          <Result status="403" title="无管理权限" />
                        )
                      }
                    />
                    <Route
                      path="messages"
                      element={
                        <Suspense fallback={<Spin />}>
                          <MessageCenter key={user.id} user={user} connected={im.connected} />
                        </Suspense>
                      }
                    />
                    <Route
                      path="community"
                      element={
                        <Suspense fallback={<Spin />}>
                          <Community user={user} />
                        </Suspense>
                      }
                    />
                    <Route
                      path="admin/community"
                      element={
                        user.role === "ADMIN" ? (
                          <Suspense fallback={<Spin />}>
                            <CommunityAdministration />
                          </Suspense>
                        ) : (
                          <Result status="403" title="无管理权限" />
                        )
                      }
                    />
                    <Route
                      path="admin/statistics"
                      element={
                        user.role === "ADMIN" ? (
                          <Suspense fallback={<Spin />}>
                            <CommunityAdministration statistics />
                          </Suspense>
                        ) : (
                          <Result status="403" title="无管理权限" />
                        )
                      }
                    />
                    <Route
                      path="admin/settings"
                      element={
                        user.role === "ADMIN" ? (
                          <Suspense fallback={<Spin />}>
                            <SystemSettings />
                          </Suspense>
                        ) : (
                          <Result status="403" title="无管理权限" />
                        )
                      }
                    />
                    <Route
                      path="admin/models"
                      element={
                        user.role === "ADMIN" ? (
                          <Navigate to="/admin/settings?tab=models" replace />
                        ) : (
                          <Result status="403" title="无管理权限" />
                        )
                      }
                    />
                    <Route
                      path="tasks"
                      element={
                        <Suspense fallback={<Spin />}>
                          <TaskCenter />
                        </Suspense>
                      }
                    />
                    <Route
                      path="admin/tasks"
                      element={
                        user.role === "ADMIN" ? (
                          <Suspense fallback={<Spin />}>
                            <TaskCenter admin />
                          </Suspense>
                        ) : (
                          <Result status="403" title="无管理权限" />
                        )
                      }
                    />
                    <Route
                      path="library"
                      element={
                        <Suspense fallback={<Spin />}>
                          <Library />
                        </Suspense>
                      }
                    />
                    <Route
                      path="websites"
                      element={
                        <Suspense fallback={<Spin />}>
                          <Websites />
                        </Suspense>
                      }
                    />
                    <Route
                      path="admin/library"
                      element={
                        user.role === "ADMIN" ? (
                          <Suspense fallback={<Spin />}>
                            <Library admin />
                          </Suspense>
                        ) : (
                          <Result status="403" title="无管理权限" />
                        )
                      }
                    />
                    <Route
                      path="admin/users"
                      element={
                        user.role === "ADMIN" ? (
                          <AdminUsers />
                        ) : (
                          <Result status="403" title="无管理权限" />
                        )
                      }
                    />
                    <Route path="*" element={<Navigate to="/dashboard" />} />
                  </Routes>
                </Content>
              </Layout>
            </Layout>
          ) : (
            <Navigate to="/login" />
          )
        }
      />
    </Routes>
  );
  // 通话组件包住登录后的路由树，切换页面时保持麦克风及媒体连接。
  return user ? (
    <VoiceCallProvider key={user.id} userId={user.id}>
      {routes}
    </VoiceCallProvider>
  ) : (
    routes
  );
}
/**
 * 渲染Dashboard组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
function Dashboard({ user }: { user: User }) {
  return (
    <>
      <div className="pageHead">
        <div>
          <div className="eyebrow">RESEARCH WORKSPACE</div>
          <Title level={2}>你好，{displayName(user)}</Title>
          <Paragraph type="secondary">欢迎来到你的科研工作台。</Paragraph>
        </div>
        <Tag color="green">已连接真实服务</Tag>
      </div>
      <div className="heroCard">
        <div>
          <div className="heroEyebrow">从清晰的起点，开始每一次探索</div>
          <h2>你的研究，正在这里汇聚。</h2>
          <p>整理论文、追问原文证据，预约完整实验，也把实践中的发现分享给同伴。</p>
        </div>
        <div className="heroShape">✦</div>
      </div>
      <div className="sectionTitle">当前可用</div>
      <div className="cardGrid">
        <Card>
          <div className="featureIcon">
            <TeamOutlined />
          </div>
          <Title level={4}>经验社区</Title>
          <Paragraph type="secondary">
            写科研笔记、交流排障经验，关注感兴趣的作者并查看动态。
          </Paragraph>
          <Link to="/community">浏览社区 →</Link>
        </Card>
        <Card>
          <div className="featureIcon">
            <ExperimentOutlined />
          </div>
          <Title level={4}>任务中心</Title>
          <Paragraph type="secondary">创建模拟任务，查看排队进度、失败和已保存的结果。</Paragraph>
          <Link to="/tasks">打开任务中心 →</Link>
        </Card>
        <Card>
          <div className="featureIcon">
            <BookOutlined />
          </div>
          <Title level={4}>资料库</Title>
          <Paragraph type="secondary">上传 PDF / Markdown，整理标签、收藏与研究笔记。</Paragraph>
          <Link to="/library">打开资料库 →</Link>
        </Card>
        <Card>
          <div className="featureIcon">
            <GlobalOutlined />
          </div>
          <Title level={4}>网页收藏</Title>
          <Paragraph type="secondary">保存常用学习和科研网址，在标签页之间快速切换浏览。</Paragraph>
          <Link to="/websites">打开网页收藏 →</Link>
        </Card>
        <Card>
          <div className="featureIcon">
            <UserOutlined />
          </div>
          <Title level={4}>个人信息</Title>
          <Paragraph type="secondary">查看邮箱、角色与账号资料。</Paragraph>
          <Link to="/profile">查看资料 →</Link>
        </Card>
        {user.role === "ADMIN" && (
          <Card>
            <div className="featureIcon">
              <TeamOutlined />
            </div>
            <Title level={4}>用户管理</Title>
            <Paragraph type="secondary">管理普通用户状态和登录会话。</Paragraph>
            <Link to="/admin/users">管理用户 →</Link>
          </Card>
        )}
      </div>
    </>
  );
}
/**
 * 渲染Profile组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
function Profile({
  user,
  onPasswordChanged,
  onProfileChanged,
}: {
  user: User;
  onProfileChanged: (updated: User) => void;
  onPasswordChanged: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [form] = Form.useForm();
  const [nicknameOpen, setNicknameOpen] = useState(false),
    [nicknameSaving, setNicknameSaving] = useState(false);
  const [nicknameForm] = Form.useForm();
  /**
   * 保存本人昵称并刷新用户展示状态。
   */
  async function saveNickname() {
    try {
      const values = await nicknameForm.validateFields();
      setNicknameSaving(true);
      const updated = await api<User>("/me", {
        method: "PATCH",
        body: JSON.stringify({ nickname: values.nickname?.trim() ?? "" }),
      });
      onProfileChanged(updated);
      setNicknameOpen(false);
      message.success("昵称已更新");
    } catch (e) {
      if (e instanceof Error) message.error(e.message);
    } finally {
      setNicknameSaving(false);
    }
  }
  /**
   * 提交密码变更，按服务端要求重新登录。
   */
  async function savePassword() {
    try {
      const values = await form.validateFields();
      setSaving(true);
      await api("/me/password", {
        method: "PUT",
        body: JSON.stringify({
          newPassword: values.newPassword,
          ...(user.hasPassword ? { currentPassword: values.currentPassword } : {}),
        }),
      });
      message.success("密码已更新，请重新登录");
      setOpen(false);
      onPasswordChanged();
    } catch (e) {
      if (e instanceof Error) message.error(e.message);
    } finally {
      setSaving(false);
    }
  }
  return (
    <>
      <div className="pageHead">
        <div>
          <div className="eyebrow">ACCOUNT</div>
          <Title level={2}>个人信息</Title>
          <Text type="secondary">你的 ResearchHub 账号概览</Text>
        </div>
      </div>
      <Card className="profileCard">
        <AvatarEditor user={user} onChanged={onProfileChanged} />
        <Title level={3}>{displayName(user)}</Title>
        <Tag color={user.role === "ADMIN" ? "gold" : "blue"}>
          {user.role === "ADMIN" ? "管理员" : "普通用户"}
        </Tag>
        <div className="infoRow">
          <span>邮箱地址</span>
          <b>{user.email}</b>
        </div>
        <div className="infoRow nicknameRow">
          <span>昵称</span>
          <Space>
            <b>{user.nickname?.trim() || <Text type="secondary">未设置</Text>}</b>
            <Button
              aria-label="修改昵称"
              type="link"
              icon={<EditOutlined />}
              onClick={() => {
                nicknameForm.setFieldsValue({ nickname: user.nickname ?? "" });
                setNicknameOpen(true);
              }}
            >
              修改
            </Button>
          </Space>
        </div>
        <div className="infoRow">
          <span>账号状态</span>
          <b>正常</b>
        </div>
      </Card>
      <Modal
        open={nicknameOpen}
        title="修改昵称"
        okText="保存昵称"
        cancelText="取消"
        confirmLoading={nicknameSaving}
        onCancel={() => !nicknameSaving && setNicknameOpen(false)}
        onOk={saveNickname}
      >
        <Form
          form={nicknameForm}
          layout="vertical"
          requiredMark={false}
          disabled={nicknameSaving}
          style={{ marginTop: 20 }}
        >
          <Form.Item
            name="nickname"
            label="昵称"
            rules={[
              { max: 40, message: "昵称最多 40 个字符" },
              {
                validator: (_, value) =>
                  !value || !/[\u0000-\u001f\u007f-\u009f]/.test(value)
                    ? Promise.resolve()
                    : Promise.reject(new Error("昵称不能包含换行等控制字符")),
              },
            ]}
          >
            <Input
              maxLength={40}
              showCount
              placeholder="填写你希望展示的昵称"
              autoComplete="nickname"
              onPressEnter={() => {
                if (!nicknameSaving) void saveNickname();
              }}
            />
          </Form.Item>
          <Text type="secondary">填写后，平台将优先显示昵称；留空则显示完整注册邮箱。</Text>
        </Form>
      </Modal>
      <Card className="securityCard" title="账号安全">
        <div className="securityRow">
          <div>
            <b>登录密码</b>
            <Paragraph type="secondary" style={{ marginBottom: 0 }}>
              {user.hasPassword
                ? "已设置，可使用邮箱和密码登录。"
                : "尚未设置，当前可使用邮箱验证码登录。"}
            </Paragraph>
          </div>
          <Button
            onClick={() => {
              form.resetFields();
              setOpen(true);
            }}
          >
            {user.hasPassword ? "修改密码" : "设置密码"}
          </Button>
        </div>
      </Card>
      <Modal
        open={open}
        title={user.hasPassword ? "修改登录密码" : "设置登录密码"}
        okText="保存密码"
        cancelText="取消"
        confirmLoading={saving}
        onCancel={() => setOpen(false)}
        onOk={savePassword}
      >
        <Form form={form} layout="vertical" requiredMark={false} style={{ marginTop: 20 }}>
          {user.hasPassword && (
            <Form.Item
              name="currentPassword"
              label="当前密码"
              rules={[{ required: true, message: "请输入当前密码" }]}
            >
              <Input.Password autoComplete="current-password" />
            </Form.Item>
          )}
          <Form.Item
            name="newPassword"
            label="新密码"
            rules={[
              { required: true, min: 6, message: "密码至少 6 个字符" },
              {
                validator: (_, v) =>
                  !v || new TextEncoder().encode(v).length <= 72
                    ? Promise.resolve()
                    : Promise.reject(new Error("密码 UTF-8 长度不超过 72 字节")),
              },
            ]}
          >
            <Input.Password autoComplete="new-password" />
          </Form.Item>
          <Form.Item
            name="confirmPassword"
            label="确认新密码"
            dependencies={["newPassword"]}
            rules={[
              { required: true, message: "请再次输入新密码" },
              ({ getFieldValue }) => ({
                validator: (_, v) =>
                  !v || getFieldValue("newPassword") === v
                    ? Promise.resolve()
                    : Promise.reject(new Error("两次输入的密码不一致")),
              }),
            ]}
          >
            <Input.Password autoComplete="new-password" />
          </Form.Item>
          <Text type="secondary">保存后将退出所有已登录设备，请使用新密码重新登录。</Text>
        </Form>
      </Modal>
    </>
  );
}
/**
 * 渲染AdminUsers组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
function AdminUsers() {
  const [error, setError] = useState("");
  const [rows, setRows] = useState<AdminUser[]>([]),
    [total, setTotal] = useState(0),
    [page, setPage] = useState(1),
    [loading, setLoading] = useState(true);
  const load = (p: number) => {
    setLoading(true);
    setError("");
    api<{ items: AdminUser[]; total: number }>("/admin/users?page=" + p + "&size=10")
      .then((d) => {
        setRows(d.items);
        setTotal(d.total);
        setPage(p);
      })
      .catch((e) => setError(e.message))
      .finally(() => setLoading(false));
  };
  useEffect(() => {
    load(1);
  }, []);
  const change = (u: AdminUser) =>
    Modal.confirm({
      title: u.status === "ENABLED" ? "禁用该用户？" : "启用该用户？",
      content:
        u.status === "ENABLED"
          ? "禁用后将立即撤销其所有登录会话。"
          : "该用户可重新通过邮箱验证码登录。",
      okText: "确认",
      cancelText: "取消",
      onOk: async () => {
        try {
          await api(`/admin/users/${u.id}/status`, {
            method: "PATCH",
            body: JSON.stringify({ enabled: u.status !== "ENABLED" }),
          });
          message.success("操作成功");
          load(page);
        } catch (e) {
          message.error((e as Error).message);
        }
      },
    });
  return (
    <>
      <div className="pageHead">
        <div>
          <div className="eyebrow">ADMINISTRATION</div>
          <Title level={2}>用户管理</Title>
          <Text type="secondary">查看成员，并管理普通用户的访问权限</Text>
        </div>
        <Tag>{total} 位成员</Tag>
      </div>
      {error && (
        <Alert
          type="error"
          showIcon
          message={error}
          action={<Button onClick={() => load(page)}>重试</Button>}
          style={{ marginBottom: 16 }}
        />
      )}
      <Card>
        <Table
          locale={{ emptyText: "暂无用户" }}
          scroll={{ x: 650 }}
          rowKey="id"
          loading={loading}
          dataSource={rows}
          pagination={{ current: page, total, pageSize: 10, onChange: load }}
          columns={[
            {
              title: "成员",
              dataIndex: "nickname",
              render: (_: string, u: AdminUser) => (
                <Space size={12}>
                  <UserAvatar user={u} size={36} />
                  <div>
                    <b>{displayName(u)}</b>
                    {displayName(u) !== u.email && <div className="muted">{u.email}</div>}
                  </div>
                </Space>
              ),
            },
            {
              title: "角色",
              dataIndex: "role",
              render: (v: string) => (
                <Tag color={v === "ADMIN" ? "gold" : "blue"}>
                  {v === "ADMIN" ? "管理员" : "普通用户"}
                </Tag>
              ),
            },
            {
              title: "状态",
              dataIndex: "status",
              render: (v: string) => (
                <Tag color={v === "ENABLED" ? "green" : "default"}>
                  {v === "ENABLED" ? "正常" : "已禁用"}
                </Tag>
              ),
            },
            {
              title: "操作",
              render: (_: unknown, u: AdminUser) =>
                u.role === "ADMIN" ? (
                  <Text type="secondary">—</Text>
                ) : (
                  <Button danger={u.status === "ENABLED"} onClick={() => change(u)}>
                    {u.status === "ENABLED" ? "禁用" : "启用"}
                  </Button>
                ),
            },
          ]}
        />
      </Card>
    </>
  );
}
createRoot(document.getElementById("root")!).render(
  <React.StrictMode>
    <ConfigProvider
      locale={zhCN}
      theme={{
        token: {
          colorPrimary: "#315fa8",
          borderRadius: 10,
          fontFamily: 'Inter, -apple-system, BlinkMacSystemFont, "PingFang SC", sans-serif',
        },
      }}
    >
      <BrowserRouter>
        <App />
      </BrowserRouter>
    </ConfigProvider>
  </React.StrictMode>,
);
