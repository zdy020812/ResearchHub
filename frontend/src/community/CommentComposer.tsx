import { useEffect, useRef, useState, type ChangeEvent } from "react";
import { Button, Image, Input, Typography, message } from "antd";
import { CloseOutlined, PictureOutlined } from "@ant-design/icons";
import type { TextAreaRef } from "antd/es/input/TextArea";
import { api } from "../api";
import type { Comment } from "./types";

const { Text } = Typography;
const MAX_IMAGES = 9;
const MAX_SIZE = 10 * 1024 * 1024;

type DraftImage = {
  key: string;
  file: File;
  preview: string;
  uploadedId?: string;
};

/** 评论编辑器独立于笔记正文编辑器。选图先在本地生成缩略图，提交时才上传，
 * 支持文字、图片或两者同时发送，失败时保留草稿以便重试。 */
export default function CommentComposer({
  postId,
  replyTo,
  onCancelReply,
  onPosted,
  onBusyChange,
  onPreviewChange,
}: {
  postId: number;
  replyTo?: Comment;
  onCancelReply: () => void;
  onPosted: () => Promise<void>;
  onBusyChange: (busy: boolean) => void;
  onPreviewChange: (open: boolean) => void;
}) {
  const [body, setBody] = useState("");
  const [images, setImages] = useState<DraftImage[]>([]);
  const [busy, setBusy] = useState(false);
  const fileInput = useRef<HTMLInputElement>(null);
  const textInput = useRef<TextAreaRef>(null);
  const live = useRef(true);
  const submitting = useRef(false);
  const previewUrls = useRef(new Set<string>());

  // 切换笔记或关闭详情时回收本地 Blob URL。已在途但未绑定的上传由后端定时回收。
  useEffect(() => {
    live.current = true;
    return () => {
      live.current = false;
      for (const url of previewUrls.current) URL.revokeObjectURL(url);
      previewUrls.current.clear();
    };
  }, []);

  /** 点击某条评论的回复按钮时，将焦点带回输入区，便于直接键入回复。 */
  useEffect(() => {
    if (replyTo) textInput.current?.focus({ preventScroll: false });
  }, [replyTo?.id]);

  function chooseImages(event: ChangeEvent<HTMLInputElement>) {
    const files = Array.from(event.target.files || []);
    // 允许移除后重新选择同一张照片。
    event.target.value = "";
    if (submitting.current) return;
    const allowed = files.filter(
      (file) =>
        (["image/png", "image/jpeg"].includes(file.type) ||
          (!file.type && /\.(png|jpe?g)$/i.test(file.name))) &&
        file.size > 0 &&
        file.size <= MAX_SIZE,
    );
    if (allowed.length !== files.length) message.warning("请选择10MB以内的 PNG 或 JPG 图片");
    const remaining = MAX_IMAGES - images.length;
    if (allowed.length > remaining) message.warning("每条评论最多添加9张图片");
    const selected = allowed.slice(0, remaining).map((file) => {
      const preview = URL.createObjectURL(file);
      previewUrls.current.add(preview);
      return { key: crypto.randomUUID(), file, preview };
    });
    setImages((old) => [...old, ...selected]);
  }

  function removeImage(image: DraftImage) {
    if (submitting.current) return;
    URL.revokeObjectURL(image.preview);
    previewUrls.current.delete(image.preview);
    setImages((old) => old.filter((item) => item.key !== image.key));
  }

  /** 上传与发表评论是两个步骤，服务端仅在评论创建事务中真正绑定附件。
   * 若某张图上传失败，保留此前已成功上传的编号，重试时可复用。 */
  async function submit() {
    if (submitting.current || (!body.trim() && !images.length)) return;
    submitting.current = true;
    setBusy(true);
    onBusyChange(true);
    const imageIds: string[] = [];
    try {
      for (const image of images) {
        let id = image.uploadedId;
        if (!id) {
          const data = new FormData();
          data.append("file", image.file);
          const result = await api<{ url: string }>("/community/images", {
            method: "POST",
            body: data,
          });
          const match = result.url.match(/^\/api\/community\/images\/([a-f0-9-]{36})$/);
          if (!match) throw new Error("图片上传返回的地址无效");
          id = match[1];
          if (!live.current) return;
          setImages((old) =>
            old.map((item) => (item.key === image.key ? { ...item, uploadedId: id } : item)),
          );
        }
        imageIds.push(id);
      }
      if (!live.current) return;
      await api(`/posts/${postId}/comments`, {
        method: "POST",
        body: JSON.stringify({ body, imageIds, replyToId: replyTo?.id }),
      });
      if (!live.current) return;
      for (const url of previewUrls.current) URL.revokeObjectURL(url);
      previewUrls.current.clear();
      setImages([]);
      setBody("");
      onCancelReply();
      message.success("评论已发布");
      await onPosted();
    } catch (error) {
      if (live.current) message.error((error as Error).message);
    } finally {
      submitting.current = false;
      if (live.current) {
        setBusy(false);
        onBusyChange(false);
      }
    }
  }

  return (
    <div className="communityCommentComposer">
      {replyTo && (
        <div className="communityReplyTarget">
          <Text>
            回复 <strong>{replyTo.author.name}</strong>
          </Text>
          <Button
            type="text"
            size="small"
            icon={<CloseOutlined />}
            disabled={busy}
            onClick={onCancelReply}
            aria-label="取消回复"
          />
        </div>
      )}
      <Input.TextArea
        ref={textInput}
        aria-label="评论内容"
        value={body}
        onChange={(event) => setBody(event.target.value)}
        maxLength={4000}
        disabled={busy}
        rows={3}
        placeholder={replyTo ? `回复 ${replyTo.author.name}…` : "补充你的经验，或提出一个具体问题"}
      />
      {images.length > 0 && (
        <Image.PreviewGroup preview={{ onVisibleChange: onPreviewChange }}>
          <div className="communityCommentImages">
            {images.map((image, index) => (
              <div className="communityCommentImageDraft" key={image.key}>
                <Image src={image.preview} alt={`待发送图片 ${index + 1}`} />
                <Button
                  type="primary"
                  size="small"
                  shape="circle"
                  icon={<CloseOutlined />}
                  aria-label={`移除图片 ${index + 1}`}
                  disabled={busy}
                  onClick={() => removeImage(image)}
                />
              </div>
            ))}
          </div>
        </Image.PreviewGroup>
      )}
      <div className="communityCommentToolbar">
        <input
          ref={fileInput}
          type="file"
          accept="image/png,image/jpeg"
          multiple
          hidden
          onChange={chooseImages}
          aria-label="选择评论图片"
        />
        <Button
          icon={<PictureOutlined />}
          disabled={busy || images.length >= MAX_IMAGES}
          onClick={() => fileInput.current?.click()}
        >
          添加图片 {images.length > 0 && `(${images.length}/${MAX_IMAGES})`}
        </Button>
        <Text type="secondary" className="communityCommentCount">
          {body.length} / 4000
        </Text>
        <Button
          type="primary"
          loading={busy}
          disabled={!body.trim() && !images.length}
          onClick={() => void submit()}
        >
          {replyTo ? "发表回复" : "发表评论"}
        </Button>
      </div>
    </div>
  );
}
