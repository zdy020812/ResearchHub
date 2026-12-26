import { useSearchParams } from "react-router-dom";
/**
 * 资料库列表与上传/编辑/收藏/发布流程。私人、公共和管理范围共用页面骨架，通过接口范围区分数据。
 * 上传使用 FormData，元数据编辑带 revision；选择文件不代表公开，预览与描述详情由独立组件负责。
 */
import { Link } from "react-router-dom";
import { indexLabel } from "../ai/types";
import { lazy, Suspense, useEffect, useState } from "react";
import {
  Alert,
  Button,
  Card,
  Checkbox,
  Empty,
  Form,
  Input,
  InputNumber,
  message,
  Modal,
  Pagination,
  Progress,
  Radio,
  Select,
  Space,
  Spin,
  Switch,
  Tabs,
  Tag,
  Typography,
  Upload,
} from "antd";
import {
  CloudUploadOutlined,
  FilePdfOutlined,
  FileMarkdownOutlined,
  PlusOutlined,
  StarFilled,
  StarOutlined,
} from "@ant-design/icons";
import { api } from "../api";
import { type Audience, type AudienceMember, type DocumentView, uploadDocument } from "./documents";
import DocumentSummary from "./DocumentSummary";
import DocumentDetails from "./DocumentDetails";
const Preview = lazy(() => import("./Preview"));
const { Title, Text } = Typography;

/**
 * 上传与范围编辑共用选择器。输入成员昵称或邮箱即可搜索，已授权的停用成员可以移除。
 * 全体公开时不提交名单；指定成员时至少选择一人。
 */
function AudienceFields({
  members,
  loading,
  error,
}: {
  members: AudienceMember[];
  loading: boolean;
  error: boolean;
}) {
  const scope = Form.useWatch("audienceScope", Form.useFormInstance());
  return (
    <>
      <Form.Item name="audienceScope" label="可见范围" rules={[{ required: true }]}>
        <Radio.Group>
          <Space direction="vertical">
            <Radio value="ALL">可向所有已登录成员公开</Radio>
            <Radio value="SELECTED">仅向指定成员公开</Radio>
          </Space>
        </Radio.Group>
      </Form.Item>
      {scope === "SELECTED" && (
        <Form.Item
          name="audienceMemberIds"
          label="可见成员"
          rules={[{ required: true, type: "array", min: 1, message: "请至少选择一位成员" }]}
        >
          <Select
            mode="multiple"
            showSearch
            placeholder="搜索昵称或邮箱，选择可见成员"
            optionFilterProp="label"
            placement="topLeft"
            listHeight={192}
            loading={loading}
            disabled={loading || error}
            options={members.map((member) => ({
              value: member.id,
              label: `${member.nickname || "未设置昵称"}（${member.email}）${member.enabled ? "" : " · 已停用"}`,
            }))}
          />
        </Form.Item>
      )}
      {error && <Alert type="error" showIcon message="成员列表加载失败，请关闭弹窗后重试" />}
      <Text type="secondary">管理员始终可以管理公共文档。</Text>
    </>
  );
}

/** 将表单中的范围转换为接口结构，避免提交全体公开时历史遗留的成员列表。 */
function audienceValues(
  values: { audienceScope: Audience["scope"]; audienceMemberIds?: number[] },
  revision: number,
): Audience {
  return {
    scope: values.audienceScope,
    memberIds: values.audienceScope === "SELECTED" ? (values.audienceMemberIds ?? []) : [],
    revision,
  };
}
/**
 * 渲染Library组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function Library({ isAdmin }: { isAdmin: boolean }) {
  const [params, setParams] = useSearchParams();
  const scope = params.get("tab") === "public" ? "public" : "private";
  return (
    <LibraryContent
      key={scope}
      scope={scope}
      admin={isAdmin && scope === "public"}
      onChange={(tab) => setParams(tab === "public" ? { tab } : {})}
    />
  );
}

function LibraryContent({ scope, admin, onChange }: {
  scope: string;
  admin: boolean;
  onChange: (tab: string) => void;
}) {
  const [search, setSearch] = useState(""),
    [query, setQuery] = useState(""),
    [tagQuery, setTagQuery] = useState(""),
    [favorites, setFavorites] = useState(false);
  const [rows, setRows] = useState<DocumentView[]>([]),
    [total, setTotal] = useState(0),
    [page, setPage] = useState(1),
    [loading, setLoading] = useState(true),
    [error, setError] = useState(""),
    [refresh, setRefresh] = useState(0);
  const [open, setOpen] = useState(false),
    [editing, setEditing] = useState<DocumentView>(),
    [file, setFile] = useState<File>(),
    [busy, setBusy] = useState(false),
    [progress, setProgress] = useState(0),
    [details, setDetails] = useState<number>(),
    [preview, setPreview] = useState<number>();
  const [form] = Form.useForm();
  const [audienceForm] = Form.useForm();
  const [audienceEditing, setAudienceEditing] = useState<DocumentView>(),
    [audienceBusy, setAudienceBusy] = useState(false),
    [members, setMembers] = useState<AudienceMember[]>([]),
    [membersLoading, setMembersLoading] = useState(false),
    [membersError, setMembersError] = useState(false);

  // 每次打开授权表单时刷新成员名单，避免使用已经过时的选项。
  useEffect(() => {
    if (!admin || (!(open && !editing) && !audienceEditing)) return;
    let active = true;
    setMembersLoading(true);
    setMembersError(false);
    api<AudienceMember[]>("/admin/documents/members")
      .then((values) => {
        if (active) setMembers(values);
      })
      .catch(() => {
        if (active) setMembersError(true);
      })
      .finally(() => {
        if (active) setMembersLoading(false);
      });
    return () => {
      active = false;
    };
  }, [admin, open, editing, audienceEditing]);
  const [tags, setTags] = useState<string[]>([]),
    [tagsLoading, setTagsLoading] = useState(true),
    [tagsError, setTagsError] = useState(false),
    [tagsRetry, setTagsRetry] = useState(0);
  useEffect(() => {
    let active = true;
    setTags([]);
    setTagsLoading(true);
    setTagsError(false);
    api<string[]>(admin ? "/admin/documents/tags" : `/documents/tags?scope=${scope}`)
      .then((values) => {
        if (active) {
          setTags(values);
          setTagQuery((current) => (values.includes(current) ? current : ""));
        }
      })
      .catch(() => {
        if (active) setTagsError(true);
      })
      .finally(() => {
        if (active) setTagsLoading(false);
      });
    return () => {
      active = false;
    };
  }, [admin, scope, refresh, tagsRetry]);
  useEffect(() => {
    setTagQuery("");
    setPage(1);
  }, [admin, scope]);
  useEffect(() => {
    let active = true;
    setLoading(true);
    setError("");
    const params = new URLSearchParams({
      scope,
      search: query,
      tag: tagQuery,
      favorites: String(favorites),
      page: String(page),
      size: "12",
    });
    api<{ items: DocumentView[]; total: number }>(
      (admin ? "/admin/documents" : "/documents") + "?" + params,
    )
      .then((d) => {
        if (active) {
          setRows(d.items);
          setTotal(d.total);
        }
      })
      .catch((e) => {
        if (active) setError(e.message);
      })
      .finally(() => {
        if (active) setLoading(false);
      });
    return () => {
      active = false;
    };
  }, [admin, scope, query, tagQuery, favorites, page, refresh]);
  useEffect(() => {
    setPage(1);
  }, [tagQuery]);
  /**
   * 按当前查询条件重新加载服务端数据。
   */
  function reload() {
    setRefresh((v) => v + 1);
  }
  /**
   * 以FormData上传文件，浏览器负责multipart编码。
   */
  function upload() {
    setEditing(undefined);
    setFile(undefined);
    setProgress(0);
    form.resetFields();
    form.setFieldsValue({ tags: [], audienceScope: "ALL", audienceMemberIds: [] });
    setOpen(true);
  }
  /**
   * 把选中对象转为表单草稿，保留修订版本供保存校验。
   */
  function edit(view: DocumentView) {
    setEditing(view);
    form.resetFields();
    form.setFieldsValue(view.document);
    setOpen(true);
  }
  /**
   * 提交当前草稿；成功后刷新数据，失败保留输入供继续修改。
   */
  async function save() {
    try {
      const values = await form.validateFields();
      if (!editing && !file) {
        message.error("请选择 PDF 或 Markdown 文件");
        return;
      }
      if (
        admin &&
        !editing &&
        values.audienceScope === "SELECTED" &&
        (membersLoading || membersError)
      ) {
        message.error("请等待成员列表加载成功");
        return;
      }
      setBusy(true);
      if (editing) {
        await api(`/documents/${editing.document.id}`, {
          method: "PUT",
          body: JSON.stringify({
            title: values.title,
            authors: values.authors ?? "",
            publicationYear: values.publicationYear ?? null,
            description: values.description ?? "",
            tags: values.tags ?? [],
            revision: editing.document.revision,
          }),
        });
        message.success("文档信息已更新");
      } else {
        await uploadDocument(
          file!,
          {
            title: values.title,
            authors: values.authors ?? "",
            publicationYear: values.publicationYear ?? undefined,
            description: values.description ?? "",
            tags: values.tags ?? [],
            revision: 1,
            ...(admin ? { audience: audienceValues(values, 1) } : {}),
          },
          admin,
          setProgress,
        );
        message.success(admin ? "公共文档已导入" : "文档上传成功");
      }
      setOpen(false);
      if (!editing) setPage(1);
      reload();
    } catch (e) {
      if (e instanceof Error) message.error(e.message);
    } finally {
      setBusy(false);
    }
  }
  /** 打开现有文档的授权草稿，保留独立修订号以检测并发修改。 */
  function editAudience(view: DocumentView) {
    if (!view.audience) return;
    audienceForm.resetFields();
    audienceForm.setFieldsValue({
      audienceScope: view.audience.scope,
      audienceMemberIds: view.audience.memberIds,
    });
    setAudienceEditing(view);
  }

  /** 单独保存授权策略，原文、元数据和已建立的 AI 索引无需重新上传。 */
  async function saveAudience() {
    if (!audienceEditing?.audience) return;
    try {
      const values = await audienceForm.validateFields();
      if (values.audienceScope === "SELECTED" && (membersLoading || membersError)) {
        message.error("请等待成员列表加载成功");
        return;
      }
      setAudienceBusy(true);
      await api(`/admin/documents/${audienceEditing.document.id}/audience`, {
        method: "PATCH",
        body: JSON.stringify(audienceValues(values, audienceEditing.audience.revision)),
      });
      message.success("可见范围已更新");
      setAudienceEditing(undefined);
      reload();
    } catch (e) {
      if (e instanceof Error) message.error(e.message);
    } finally {
      setAudienceBusy(false);
    }
  }

  /**
   * 设置收藏目标状态，成功后刷新对应展示。
   */
  async function favorite(view: DocumentView) {
    try {
      await api(`/documents/${view.document.id}/favorite`, {
        method: view.favorite ? "DELETE" : "PUT",
      });
      reload();
    } catch (e) {
      message.error((e as Error).message);
    }
  }
  /**
   * 确认后删除当前对象，完成后刷新列表。
   */
  function remove(view: DocumentView) {
    Modal.confirm({
      title: "删除这份文档？",
      content: "删除后将无法预览和下载，收藏中的记录也会隐藏。",
      okText: "删除",
      okButtonProps: { danger: true },
      cancelText: "取消",
      onOk: async () => {
        try {
          await api(`/documents/${view.document.id}?revision=${view.document.revision}`, {
            method: "DELETE",
          });
          message.success("文档已删除");
          if (rows.length === 1 && page > 1) setPage((p) => p - 1);
          else reload();
        } catch (e) {
          message.error((e as Error).message);
        }
      },
    });
  }
  /**
   * 确认后更改资料公开状态。
   */
  function publish(view: DocumentView) {
    const published = view.document.status !== "ACTIVE";
    Modal.confirm({
      title: published ? "重新发布公共文档？" : "下架这份公共文档？",
      content: published
        ? "发布后所有已登录用户都可预览和下载。"
        : "下架后普通用户将立即无法访问，包括之前收藏的入口。",
      okText: "确认",
      cancelText: "取消",
      onOk: async () => {
        try {
          await api(`/admin/documents/${view.document.id}/status`, {
            method: "PATCH",
            body: JSON.stringify({
              published,
              revision: view.document.revision,
            }),
          });
          message.success("发布状态已更新");
          reload();
        } catch (e) {
          message.error((e as Error).message);
        }
      },
    });
  }
  return (
    <>
      <div className="pageHead">
        <div>
          <div className="eyebrow">RESEARCH LIBRARY</div>
          <Title level={2}>资料库</Title>
          <Text type="secondary">整理你的论文与笔记，按需查阅实验室公共资料</Text>
        </div>
      </div>
      <Tabs
        activeKey={scope}
        onChange={onChange}
        tabBarExtraContent={(admin || scope === "private") && (
          <Button type="primary" icon={<PlusOutlined />} onClick={upload}>
            {admin ? "上传公共文档" : "上传文档"}
          </Button>
        )}
        items={[
          { key: "private", label: "我的文档" },
          { key: "public", label: "公共知识库" },
        ]}
      />
      <div className="libraryTools">
        <Input.Search
          value={search}
          onChange={(e) => setSearch(e.target.value)}
          onSearch={(v) => {
            setQuery(v);
            setPage(1);
          }}
          placeholder="搜索标题、作者或描述"
          allowClear
          style={{ maxWidth: 360 }}
        />
        <Select
          aria-label="按标签筛选"
          placeholder="按标签筛选"
          showSearch
          allowClear
          value={tagQuery || undefined}
          options={tags.map((tag) => ({ value: tag, label: tag }))}
          loading={tagsLoading}
          onChange={(value) => {
            setTagQuery(value ?? "");
            setPage(1);
          }}
          onOpenChange={(open) => {
            if (open) setTagsRetry((value) => value + 1);
          }}
          optionFilterProp="label"
          notFoundContent={
            tagsLoading ? (
              <Spin size="small" />
            ) : tagsError ? (
              <Button type="link" onClick={() => setTagsRetry((v) => v + 1)}>
                标签加载失败，点击重试
              </Button>
            ) : (
              "当前文档库暂无匹配标签"
            )
          }
          style={{ width: 220 }}
        />
        <Space>
          <Switch
            aria-label="仅看收藏"
            checked={favorites}
            onChange={(v) => {
              setFavorites(v);
              setPage(1);
            }}
            size="small"
          />
          <Text>仅看收藏</Text>
        </Space>
        <Text type="secondary">共 {total} 份</Text>
      </div>
      {error ? (
        <Alert
          type="error"
          showIcon
          message={error}
          action={<Button onClick={reload}>重试</Button>}
        />
      ) : (
        <Spin spinning={loading}>
          <div className="documentGrid">
            {rows.map((view) => {
              const d = view.document;
              return (
                <Card key={d.id} className="documentCard">
                  <div className="documentCardTop">
                    <span className={"documentFormat " + d.format}>
                      {d.format === "PDF" ? <FilePdfOutlined /> : <FileMarkdownOutlined />}
                    </span>
                    <Space>
                      <Tag
                        color={
                          d.visibility === "PRIVATE"
                            ? "blue"
                            : view.audience?.scope === "SELECTED"
                              ? "gold"
                              : "green"
                        }
                      >
                        {d.visibility === "PRIVATE"
                          ? "仅自己可见"
                          : view.audience?.scope === "SELECTED"
                            ? admin
                              ? `指定成员可见（${view.audience.memberIds.length}）`
                              : "指定成员可见"
                            : "全体成员可见"}
                      </Tag>
                      {d.status === "UNPUBLISHED" && <Tag>已下架</Tag>}
                    </Space>
                  </div>
                  <button className="documentTitle" onClick={() => setPreview(d.id)}>
                    {d.title}
                  </button>
                  <div className="documentByline">
                    {d.authors || "未填写作者"}
                    {d.publicationYear ? ` · ${d.publicationYear}` : ""}
                  </div>
                  <DocumentSummary description={d.description} onRead={() => setDetails(d.id)} />
                  <div className="documentTags">
                    {d.tags.map((t) => (
                      <Tag
                        key={t}
                        onClick={() => {
                          setTagQuery(t);
                          setPage(1);
                        }}
                      >
                        {t}
                      </Tag>
                    ))}
                  </div>
                  <div className="documentMeta">
                    {d.format}
                    {d.pageCount ? ` · ${d.pageCount} 页` : ""} · {(d.sizeBytes / 1024).toFixed(1)}{" "}
                    KB
                  </div>
                  {d.indexStatus !== "NOT_INDEXED" && (
                    <Tag color={d.indexStatus === "READY" ? "green" : "default"}>
                      {indexLabel(d.indexStatus)}
                    </Tag>
                  )}
                  <div className="documentActions">
                    <Button type="link" onClick={() => setPreview(d.id)}>
                      预览
                    </Button>
                    <Button type="link">
                      <Link
                        to={`/chat?document=${d.id}&scope=${d.visibility === "PUBLIC" ? "public" : "private"}`}
                      >
                        {d.indexStatus === "READY" ? "AI 问答" : "AI 索引"}
                      </Link>
                    </Button>
                    <Button
                      type="text"
                      aria-label={view.favorite ? "取消收藏" : "收藏"}
                      icon={
                        view.favorite ? (
                          <StarFilled style={{ color: "#c3922c" }} />
                        ) : (
                          <StarOutlined />
                        )
                      }
                      onClick={() => favorite(view)}
                    />
                    {view.canEdit && (
                      <>
                        <Button type="text" onClick={() => edit(view)}>
                          编辑
                        </Button>
                        {admin && (
                          <>
                            <Button type="text" onClick={() => editAudience(view)}>
                              可见范围
                            </Button>
                            <Button type="text" onClick={() => publish(view)}>
                              {d.status === "ACTIVE" ? "下架" : "发布"}
                            </Button>
                          </>
                        )}
                        <Button type="text" danger onClick={() => remove(view)}>
                          删除
                        </Button>
                      </>
                    )}
                  </div>
                </Card>
              );
            })}
          </div>
          {!loading && rows.length === 0 && (
            <Card>
              <Empty
                description={
                  query || tagQuery || favorites
                    ? "没有找到符合条件的文档"
                    : admin
                      ? "还没有公共文档，导入第一份资料吧"
                      : scope === "private"
                        ? "还没有文档，上传第一篇论文或笔记吧"
                        : "公共知识库暂时没有资料"
                }
              />
            </Card>
          )}
        </Spin>
      )}
      {total > 12 && (
        <Pagination
          className="libraryPagination"
          current={page}
          pageSize={12}
          total={total}
          onChange={setPage}
          showSizeChanger={false}
        />
      )}
      <div className="libraryFootnote">
        支持 PDF 与 Markdown 预览、文档解析与向量检索。进入 AI
        科研问答后可建立索引、选择资料并查看原文引用。
      </div>
      <Modal
        open={open}
        width={620}
        centered
        styles={{ body: { maxHeight: "calc(100dvh - 180px)", overflowY: "auto" } }}
        title={editing ? "编辑文档信息" : admin ? "上传公共文档" : "上传私人文档"}
        onCancel={() => !busy && setOpen(false)}
        onOk={save}
        okText={editing ? "保存" : "确认上传"}
        cancelText="取消"
        confirmLoading={busy}
        maskClosable={!busy}
        closable={!busy}
      >
        <Form
          name="document-upload"
          form={form}
          layout="vertical"
          requiredMark={false}
          style={{ marginTop: 20 }}
        >
          {!editing && (
            <div style={{ marginBottom: 20 }}>
              <Upload.Dragger
                accept=".pdf,.md,.markdown"
                maxCount={1}
                disabled={busy}
                fileList={file ? [{ uid: "selected", name: file.name, status: "done" }] : []}
                beforeUpload={(selected) => {
                  setFile(selected);
                  if (!form.getFieldValue("title"))
                    form.setFieldValue("title", selected.name.replace(/\.(pdf|md|markdown)$/i, ""));
                  return false;
                }}
                onRemove={() => {
                  setFile(undefined);
                  return true;
                }}
              >
                <p>
                  <CloudUploadOutlined style={{ fontSize: 30, color: "#315fa8" }} />
                </p>
                <p>点击选择或拖拽文件到这里</p>
                <Text type="secondary">PDF 最大 20 MB，UTF-8 Markdown 最大 2 MB</Text>
              </Upload.Dragger>
            </div>
          )}
          <Form.Item
            name="title"
            label="标题"
            rules={[
              { required: true, whitespace: true, message: "请输入标题" },
              { max: 200, message: "标题最多 200 字符" },
            ]}
          >
            <Input maxLength={200} />
          </Form.Item>
          <Space.Compact style={{ width: "100%", gap: 16 }}>
            <Form.Item name="authors" label="作者" style={{ flex: 1 }}>
              <Input maxLength={300} />
            </Form.Item>
            <Form.Item name="publicationYear" label="年份">
              <InputNumber min={1000} max={2200} placeholder="可选" />
            </Form.Item>
          </Space.Compact>
          <Form.Item
            name="tags"
            label="标签"
            rules={[
              {
                validator: (_, v: string[]) =>
                  !v || (v.length <= 12 && v.every((t) => t.trim().length > 0 && t.length <= 30))
                    ? Promise.resolve()
                    : Promise.reject(new Error("最多 12 个标签，每个 1～30 字符")),
              },
            ]}
          >
            <Select mode="tags" tokenSeparators={[",", "，"]} placeholder="输入标签后按回车" />
          </Form.Item>
          <Form.Item name="description" label="描述">
            <Input.TextArea rows={3} maxLength={2000} showCount />
          </Form.Item>
          {admin && !editing && (
            <>
              <AudienceFields members={members} loading={membersLoading} error={membersError} />
              <Form.Item
                style={{ marginTop: 16 }}
                name="authorized"
                valuePropName="checked"
                rules={[
                  {
                    validator: (_, v) =>
                      v ? Promise.resolve() : Promise.reject(new Error("请确认文档公开授权")),
                  },
                ]}
              >
                <Checkbox>我确认该文件已获授权，可向所选范围内的成员公开</Checkbox>
              </Form.Item>
            </>
          )}
          {busy && !editing && <Progress percent={progress} />}
        </Form>
      </Modal>
      <Modal
        open={!!audienceEditing}
        title="编辑文档可见范围"
        width={560}
        centered
        styles={{ body: { maxHeight: "calc(100dvh - 180px)", overflowY: "auto" } }}
        onCancel={() => !audienceBusy && setAudienceEditing(undefined)}
        onOk={saveAudience}
        okText="保存"
        cancelText="取消"
        confirmLoading={audienceBusy}
        maskClosable={!audienceBusy}
        closable={!audienceBusy}
      >
        <Form
          name="document-audience"
          form={audienceForm}
          layout="vertical"
          requiredMark={false}
          style={{ marginTop: 16 }}
          disabled={audienceBusy}
        >
          <Text strong>{audienceEditing?.document.title}</Text>
          <div style={{ marginTop: 20 }}>
            <AudienceFields members={members} loading={membersLoading} error={membersError} />
          </div>
        </Form>
      </Modal>
      {details !== undefined && (
        <DocumentDetails
          key={details}
          id={details}
          onClose={() => setDetails(undefined)}
          onPreview={(id) => {
            setDetails(undefined);
            setPreview(id);
          }}
        />
      )}
      {preview !== undefined && (
        <Suspense fallback={<Spin />}>
          <Preview key={preview} id={preview} onClose={() => setPreview(undefined)} />
        </Suspense>
      )}
    </>
  );
}
