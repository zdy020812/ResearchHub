import { useEffect, useState } from "react";
import {
  Alert,
  Button,
  Empty,
  Form,
  Input,
  message,
  Modal,
  Popconfirm,
  Space,
  Spin,
  Tabs,
  Typography,
} from "antd";
import {
  DeleteOutlined,
  EditOutlined,
  ExportOutlined,
  GlobalOutlined,
  PlusOutlined,
  ReloadOutlined,
} from "@ant-design/icons";
import { useSearchParams } from "react-router-dom";
import { api } from "../api";
import "./websites.css";

type Website = { id: number; title: string; url: string };
type WebsiteDraft = { title?: string; url: string };
const { Title, Text } = Typography;

function normalizeUrl(input: string): string {
  const value = input.trim();
  if (!value || value.includes("\\")) throw new Error("请输入有效的网页网址");
  let url: URL;
  try {
    url = new URL(/^[a-z][a-z\d+.-]*:\/\//i.test(value) ? value : `https://${value}`);
  } catch {
    throw new Error("请输入有效的网页网址");
  }
  if (!["https:", "http:"].includes(url.protocol) || url.username || url.password) {
    throw new Error("仅支持不含登录凭据的 HTTP 或 HTTPS 网址");
  }
  if (url.origin === window.location.origin) throw new Error("请添加 ResearchHub 以外的网页");
  if (url.href.length > 2048) throw new Error("网页网址不能超过 2048 个字符");
  return url.href;
}

function WebsiteReader({
  website,
  onEdit,
  onDelete,
  deleting,
}: {
  website: Website;
  onEdit: () => void;
  onDelete: () => Promise<void>;
  deleting: boolean;
}) {
  const [reload, setReload] = useState(0);
  const url = new URL(website.url);
  const sameOrigin = url.origin === window.location.origin;
  const mixedContent = window.location.protocol === "https:" && url.protocol === "http:";
  const canEmbed = !sameOrigin && !mixedContent;
  const handwriteSite =
    url.origin === "https://js-handwrite-practice-deyong.halvedbeach9.chatgpt.site";
  const frameUrl = new URL(website.url);
  if (handwriteSite && ["/", "/practice", "/practice.html"].includes(frameUrl.pathname)) {
    frameUrl.pathname = "/practice";
    frameUrl.searchParams.set("embed", "1");
  }

  return (
    <div className="websiteReader">
      <div className="websiteToolbar">
        <div className="websiteAddress">
          <Text strong>{website.title}</Text>
          <Text type="secondary" title={website.url}>
            {website.url}
          </Text>
        </div>
        <Space wrap size={6} className="websiteActions">
          <Button
            icon={<ReloadOutlined />}
            disabled={!canEmbed}
            onClick={() => setReload((n) => n + 1)}
          >
            刷新
          </Button>
          <Button icon={<EditOutlined />} onClick={onEdit} disabled={deleting}>
            编辑
          </Button>
          <Popconfirm
            title="删除网页收藏？"
            description={website.title}
            okText="删除"
            cancelText="取消"
            okButtonProps={{ danger: true, loading: deleting }}
            onConfirm={onDelete}
          >
            <Button danger icon={<DeleteOutlined />} loading={deleting}>
              删除
            </Button>
          </Popconfirm>
          <Button
            type="primary"
            icon={<ExportOutlined />}
            href={website.url}
            target="_blank"
            rel="noopener noreferrer"
          >
            新标签页打开
          </Button>
        </Space>
      </div>
      <div className="websiteEmbedHint">
        {sameOrigin
          ? "请在新标签页打开 ResearchHub 内部页面。"
          : mixedContent
            ? "当前页面使用 HTTPS，HTTP 网页请在新标签页打开。"
            : handwriteSite
              ? "首次内嵌使用手撕 JS 时，请在页面中点击授权登录，在独立窗口核对校验码并确认。"
              : "需登录的网页若持续加载，请检查浏览器是否允许该站点的第三方 Cookie。禁止嵌入的网页可在新标签页打开。"}
      </div>
      {canEmbed ? (
        <iframe
          key={`${website.url}:${reload}`}
          className="websiteFrame"
          src={frameUrl.href}
          title={website.title}
          sandbox={
            "allow-scripts allow-same-origin allow-forms allow-popups allow-popups-to-escape-sandbox allow-storage-access-by-user-activation" +
            (handwriteSite ? " allow-downloads" : "")
          }
          referrerPolicy="no-referrer"
        />
      ) : (
        <div className="websiteFallback">
          <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="此网页需要在独立标签页中浏览" />
        </div>
      )}
    </div>
  );
}

export default function Websites() {
  const [websites, setWebsites] = useState<Website[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState("");
  const [retry, setRetry] = useState(0);
  const [search, setSearch] = useSearchParams();
  const [dialogOpen, setDialogOpen] = useState(false);
  const [editing, setEditing] = useState<Website>();
  const [saving, setSaving] = useState(false);
  const [formError, setFormError] = useState("");
  const [deleting, setDeleting] = useState<number>();
  const [form] = Form.useForm<WebsiteDraft>();
  const active = websites.find((site) => String(site.id) === search.get("site")) ?? websites[0];

  useEffect(() => {
    let current = true;
    setLoading(true);
    setLoadError("");
    api<Website[]>("/websites")
      .then((list) => {
        if (current) setWebsites(list);
      })
      .catch((error: Error) => {
        if (current) setLoadError(error.message);
      })
      .finally(() => {
        if (current) setLoading(false);
      });
    return () => {
      current = false;
    };
  }, [retry]);

  function select(id?: number) {
    setSearch(
      (previous) => {
        const next = new URLSearchParams(previous);
        if (id === undefined) next.delete("site");
        else next.set("site", String(id));
        return next;
      },
      { replace: true },
    );
  }

  function openEditor(site?: Website) {
    setEditing(site);
    form.resetFields();
    form.setFieldsValue({ title: site?.title ?? "", url: site?.url ?? "" });
    setFormError("");
    setDialogOpen(true);
  }

  async function save(draft: WebsiteDraft) {
    setFormError("");
    setSaving(true);
    try {
      const url = normalizeUrl(draft.url);
      const saved = await api<Website>(editing ? `/websites/${editing.id}` : "/websites", {
        method: editing ? "PUT" : "POST",
        body: JSON.stringify({ url, title: draft.title?.trim() ?? "" }),
      });
      setWebsites((current) =>
        editing
          ? current.map((site) => (site.id === saved.id ? saved : site))
          : [...current, saved],
      );
      select(saved.id);
      setDialogOpen(false);
      message.success(editing ? "网页收藏已更新" : "网页已收藏");
    } catch (error) {
      setFormError((error as Error).message);
    } finally {
      setSaving(false);
    }
  }

  async function remove(site: Website) {
    setDeleting(site.id);
    try {
      await api(`/websites/${site.id}`, { method: "DELETE" });
      const index = websites.findIndex((item) => item.id === site.id);
      setWebsites((current) => current.filter((item) => item.id !== site.id));
      if (active?.id === site.id) select(websites[index + 1]?.id ?? websites[index - 1]?.id);
      message.success("网页收藏已删除");
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setDeleting(undefined);
    }
  }

  return (
    <section className="websitesPage">
      <div className="pageHead">
        <div>
          <Title level={2}>网页收藏</Title>
          <Text type="secondary">将常用的科研、学习网址集中保存，随时切换浏览。</Text>
        </div>
        <Button
          type="primary"
          icon={<PlusOutlined />}
          size="large"
          disabled={loading || !!loadError}
          onClick={() => openEditor()}
        >
          添加网页
        </Button>
      </div>
      <div className="websitePanel">
        {loading ? (
          <div className="websiteFallback">
            <Spin size="large" />
          </div>
        ) : loadError ? (
          <div className="websiteLoadError">
            <Alert
              type="error"
              showIcon
              message="网页收藏加载失败"
              description={loadError}
              action={<Button onClick={() => setRetry((n) => n + 1)}>重试</Button>}
            />
          </div>
        ) : !websites.length ? (
          <div className="websiteFallback websiteEmpty">
            <div className="websiteEmptyIcon">
              <GlobalOutlined />
            </div>
            <Title level={4}>添加你的第一个网页</Title>
            <Text type="secondary">收藏常用资料网站、技术文档和在线工具。</Text>
            <Button type="primary" icon={<PlusOutlined />} onClick={() => openEditor()}>
              添加网页
            </Button>
          </div>
        ) : (
          <Tabs
            type="card"
            className="websiteTabs"
            destroyOnHidden={false}
            activeKey={String(active?.id)}
            onChange={(key) => select(Number(key))}
            items={websites.map((site) => ({
              key: String(site.id),
              label: (
                <span className="websiteTabLabel" title={site.title}>
                  <GlobalOutlined /> {site.title}
                </span>
              ),
              children: (
                <WebsiteReader
                  website={site}
                  onEdit={() => openEditor(site)}
                  onDelete={() => remove(site)}
                  deleting={deleting === site.id}
                />
              ),
            }))}
          />
        )}
      </div>
      <Modal
        title={editing ? "编辑网页" : "添加网页"}
        open={dialogOpen}
        forceRender
        onCancel={() => setDialogOpen(false)}
        okButtonProps={{ htmlType: "submit", form: "website-editor-form" }}
        okText="保存网页"
        cancelText="取消"
        confirmLoading={saving}
        closable={!saving}
        maskClosable={!saving}
        keyboard={!saving}
        cancelButtonProps={{ disabled: saving }}
      >
        <Form
          id="website-editor-form"
          form={form}
          layout="vertical"
          onFinish={save}
          disabled={saving}
        >
          <Form.Item
            label="网页网址"
            name="url"
            rules={[{ required: true, whitespace: true, message: "请输入网页网址" }]}
          >
            <Input placeholder="https://javaguide.cn" maxLength={2048} inputMode="url" />
          </Form.Item>
          <Form.Item label="标签名称" name="title" extra="留空时自动使用网址的域名。">
            <Input placeholder="例如：JavaGuide" maxLength={80} />
          </Form.Item>
        </Form>
        {formError && <Alert type="error" showIcon message={formError} />}
      </Modal>
    </section>
  );
}
