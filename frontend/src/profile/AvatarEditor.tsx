/**
 * 头像选择、解码、预览与提交弹窗。选择后本地编辑，确认才上传到当前用户头像接口。
 * 异步读取需忽略过期结果，临时对象URL在不再使用时释放；取消保留原头像。
 */
import { useEffect, useRef, useState } from "react";
import { Alert, Button, Modal, Space, Spin, Typography, message } from "antd";
import { CameraOutlined, UploadOutlined } from "@ant-design/icons";
import { api, type User } from "../api";
import UserAvatar from "./UserAvatar";
import AvatarCropper, { drawCrop, type CropSource, type CropArea } from "./AvatarCropper";

// 原图只在浏览器中读取，保留完整画面用于选区；不再按固定宽高拒绝图片。
/**
 * 异步读取待编辑图片，失败时向弹窗显示可处理的错误。
 */
async function readSource(file: File): Promise<CropSource> {
  if (!/\.(png|jpe?g)$/i.test(file.name) || !file.size || file.size > 5 * 1024 * 1024)
    throw new Error("请选择不超过 5 MB 的 JPG 或 PNG 图片");
  const signature = new Uint8Array(await file.slice(0, 8).arrayBuffer());
  const png = [137, 80, 78, 71, 13, 10, 26, 10].every((byte, i) => signature[i] === byte);
  const jpeg = signature[0] === 255 && signature[1] === 216 && signature[2] === 255;
  if (!png && !jpeg) throw new Error("图片无法读取，请重新选择");
  const url = URL.createObjectURL(file);
  try {
    const image = new Image();
    image.src = url;
    await image.decode().catch(() => {
      throw new Error("图片无法读取，请重新选择");
    });
    return { url, image };
  } catch (error) {
    URL.revokeObjectURL(url);
    throw error;
  }
}

/**
 * 渲染AvatarEditor组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function AvatarEditor({
  user,
  onChanged,
}: {
  user: User;
  onChanged: (user: User) => void;
}) {
  const [open, setOpen] = useState(false),
    [preparing, setPreparing] = useState(false),
    [saving, setSaving] = useState(false),
    [error, setError] = useState("");
  const [source, setSource] = useState<CropSource | null>(null);
  const [crop, setCrop] = useState<CropArea | null>(null);
  const input = useRef<HTMLInputElement>(null);
  const busy = preparing || saving;
  useEffect(
    () => () => {
      if (source) URL.revokeObjectURL(source.url);
    },
    [source],
  );
  /**
   * 清理当前弹窗/面板状态并交还控制给父组件。
   */
  function close() {
    if (busy) return;
    setOpen(false);
    setSource(null);
    setCrop(null);
    setError("");
  }
  async function select(file?: File) {
    if (!file) return;
    setError("");
    setSource(null);
    setCrop(null);
    setPreparing(true);
    try {
      setSource(await readSource(file));
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setPreparing(false);
    }
  }
  /**
   * 提交当前草稿；成功后刷新数据，失败保留输入供继续修改。
   */
  async function save(remove = false) {
    if (busy || (!remove && (!source || !crop))) return;
    setSaving(true);
    setError("");
    try {
      const form = new FormData();
      if (!remove && source && crop) {
        // 只上传用户选中的 512px 头像；原始大图不传到后端，也不落盘。
        const canvas = document.createElement("canvas");
        drawCrop(canvas, source, crop);
        const blob = await new Promise<Blob>((resolve, reject) =>
          canvas.toBlob(
            (b) => (b ? resolve(b) : reject(new Error("图片处理失败，请重试"))),
            "image/png",
          ),
        );
        form.append("file", blob, "avatar.png");
      }
      const updated = await api<User>("/me/avatar", {
        method: remove ? "DELETE" : "POST",
        ...(remove ? {} : { body: form }),
      });
      onChanged(updated);
      setOpen(false);
      setSource(null);
      setCrop(null);
      message.success(remove ? "已恢复默认头像" : "头像已更新");
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setSaving(false);
    }
  }
  return (
    <>
      <div className="profileAvatarEditor">
        <button
          type="button"
          className="profileAvatarButton"
          aria-label="点击更换头像"
          onClick={() => setOpen(true)}
        >
          <UserAvatar user={user} size={80} />
          <span className="avatarCamera">
            <CameraOutlined />
          </span>
        </button>
        <Button type="link" onClick={() => setOpen(true)}>
          更换头像
        </Button>
      </div>
      <Modal
        title="更换头像"
        width={640}
        centered
        styles={{ body: { maxHeight: "70vh", overflowY: "auto" } }}
        open={open}
        onCancel={close}
        onOk={() => void save()}
        okText="保存头像"
        cancelText="取消"
        confirmLoading={saving}
        okButtonProps={{ disabled: busy || !source || !crop }}
        cancelButtonProps={{ disabled: busy }}
        closable={!busy}
        maskClosable={!busy}
        keyboard={!busy}
      >
        <div className="avatarPicker">
          {source ? (
            <AvatarCropper key={source.url} source={source} onChange={setCrop} disabled={saving} />
          ) : (
            <>
              <Spin spinning={preparing}>
                <UserAvatar user={user} size={128} />
              </Spin>
              <Typography.Text type="secondary">选择一张图片作为你的头像</Typography.Text>
            </>
          )}
          <Space>
            <Button
              icon={<UploadOutlined />}
              disabled={busy}
              onClick={() => input.current?.click()}
            >
              {source ? "重新选图" : "选择图片"}
            </Button>
            {user.avatar && (
              <Button type="text" disabled={busy} onClick={() => void save(true)}>
                恢复默认
              </Button>
            )}
          </Space>
          <input
            ref={input}
            type="file"
            accept="image/png,image/jpeg,.png,.jpg,.jpeg"
            aria-label="选择头像图片"
            hidden
            disabled={busy}
            onChange={(e) => {
              const file = e.target.files?.[0];
              e.target.value = "";
              void select(file);
            }}
          />
          <Typography.Text type="secondary" className="avatarHint">
            支持 JPG、PNG，最大 5 MB。可自由调整裁剪区域，保存后生效。
          </Typography.Text>
          {error && <Alert type="error" showIcon message={error} />}
        </div>
      </Modal>
    </>
  );
}
