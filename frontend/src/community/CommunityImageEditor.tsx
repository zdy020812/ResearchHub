/**
 * 笔记图片本地编辑弹窗。解码后保存方向/裁剪/缩放状态，用 Canvas 绘制工作区与结果预览。
 * 确认才导出 File 并调用原上传接口；取消不发上传请求，失败保留编辑结果供重试。
 */
import { useEffect, useMemo, useRef, useState, type PointerEvent } from "react";
import { Alert, Button, Modal, Space, Spin, Typography } from "antd";
import {
  MinusOutlined,
  PlusOutlined,
  ReloadOutlined,
  RotateLeftOutlined,
  RotateRightOutlined,
} from "@ant-design/icons";
import { api } from "../api";
import {
  drawArea,
  editedFile,
  fit,
  makeModel,
  outputSize,
  panModel,
  readCommunityImage,
  resizeModel,
  rotatedCanvas,
  sourceArea,
  zoomModel,
  type CropModel,
  type ImageSource,
} from "./imageEditing";

/**
 * 渲染CommunityImageEditor组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function CommunityImageEditor({
  file,
  onClose,
  onUploaded,
  afterClose,
}: {
  file: File | null;
  onClose: () => void;
  onUploaded: (url: string) => void;
  afterClose: () => void;
}) {
  const [source, setSource] = useState<ImageSource>(),
    [preparing, setPreparing] = useState(false),
    [saving, setSaving] = useState(false),
    [error, setError] = useState("");
  const [rotation, setRotation] = useState(0),
    [reset, setReset] = useState(0),
    [stageSize, setStageSize] = useState({ width: 600, height: 380 }),
    [model, setModel] = useState<CropModel>();
  const stage = useRef<HTMLDivElement>(null),
    canvas = useRef<HTMLCanvasElement>(null),
    preview = useRef<HTMLCanvasElement>(null),
    generation = useRef(0),
    uploading = useRef(false);
  const drag = useRef<{ id: number; x: number; y: number; handle: string; model: CropModel }>();
  useEffect(() => {
    const request = ++generation.current;
    setSource(undefined);
    setModel(undefined);
    setRotation(0);
    setReset((v) => v + 1);
    setError("");
    if (!file) {
      setPreparing(false);
      return;
    }
    setPreparing(true);
    readCommunityImage(file)
      .then((value) => {
        if (request === generation.current) setSource(value);
      })
      .catch((e) => {
        if (request === generation.current) setError(e.message);
      })
      .finally(() => {
        if (request === generation.current) setPreparing(false);
      });
    return () => {
      generation.current++;
    };
  }, [file]);
  const rotated = useMemo(
    () => (source ? rotatedCanvas(source.canvas, rotation) : undefined),
    [source, rotation],
  );
  useEffect(() => {
    if (!file) return;
    const element = stage.current;
    if (!element) return;
    const observer = new ResizeObserver(() =>
      setStageSize({ width: element.clientWidth, height: element.clientHeight }),
    );
    observer.observe(element);
    setStageSize({ width: element.clientWidth, height: element.clientHeight });
    return () => observer.disconnect();
  }, [file, source]);
  useEffect(() => {
    if (!rotated || stageSize.width < 40 || stageSize.height < 40) return;
    setModel((old) =>
      makeModel(
        rotated.width,
        rotated.height,
        stageSize.width,
        stageSize.height,
        rotation,
        reset,
        old,
      ),
    );
  }, [rotated, stageSize.width, stageSize.height, rotation, reset]);
  const area = model ? sourceArea(model) : undefined,
    size = area ? outputSize(area) : undefined;
  useEffect(() => {
    if (!model || !rotated || !canvas.current || !preview.current) return;
    const target = canvas.current,
      dpr = Math.min(2, window.devicePixelRatio || 1);
    target.width = Math.round(model.stageWidth * dpr);
    target.height = Math.round(model.stageHeight * dpr);
    const context = target.getContext("2d");
    if (!context) return;
    context.setTransform(dpr, 0, 0, dpr, 0, 0);
    context.clearRect(0, 0, model.stageWidth, model.stageHeight);
    context.imageSmoothingQuality = "high";
    const scale = fit(model) * model.zoom;
    context.drawImage(
      rotated,
      model.offsetX,
      model.offsetY,
      model.imageWidth * scale,
      model.imageHeight * scale,
    );
    drawArea(preview.current, rotated, sourceArea(model), 320);
  }, [model, rotated]);
  useEffect(() => {
    const element = stage.current;
    if (!element || !file) return;
    const wheel = (event: WheelEvent) => {
      event.preventDefault();
      if (saving || drag.current) return;
      setModel((old) => (old ? zoomModel(old, old.zoom * Math.exp(-event.deltaY * 0.002)) : old));
    };
    element.addEventListener("wheel", wheel, { passive: false });
    return () => element.removeEventListener("wheel", wheel);
  }, [file, source, saving]);
  /**
   * 结束当前图片手势，释放指针捕获。
   */
  function end(event: PointerEvent<HTMLDivElement>) {
    if (drag.current?.id !== event.pointerId) return;
    drag.current = undefined;
    if (event.currentTarget.hasPointerCapture(event.pointerId))
      event.currentTarget.releasePointerCapture(event.pointerId);
  }
  /**
   * 提交当前草稿；成功后刷新数据，失败保留输入供继续修改。
   */
  async function save() {
    if (!source || !model || !rotated || uploading.current) return;
    uploading.current = true;
    setSaving(true);
    setError("");
    const request = generation.current;
    try {
      const processed = await editedFile(source, rotated, sourceArea(model)),
        data = new FormData();
      data.append("file", processed);
      const result = await api<{ url: string }>("/community/images", {
        method: "POST",
        body: data,
      });
      if (request === generation.current) {
        onUploaded(result.url);
        onClose();
      }
    } catch (e) {
      if (request === generation.current) setError((e as Error).message);
    } finally {
      uploading.current = false;
      setSaving(false);
    }
  }
  const busy = preparing || saving;
  return (
    <Modal
      title="编辑笔记图片"
      open={!!file}
      width={960}
      onCancel={() => !saving && onClose()}
      onOk={save}
      okText="确认并上传"
      cancelText="取消"
      confirmLoading={saving}
      okButtonProps={{ disabled: busy || !model || !source }}
      cancelButtonProps={{ disabled: saving, "aria-label": "取消" }}
      closable={!saving}
      maskClosable={false}
      keyboard={!saving}
      afterClose={afterClose}
      styles={{ body: { maxHeight: "76vh", overflowY: "auto" } }}
    >
      {error && <Alert type="error" showIcon message={error} style={{ marginBottom: 16 }} />}
      {preparing && (
        <div className="communityImagePreparing">
          <Spin />
          <Typography.Text>正在读取图片并校正方向…</Typography.Text>
        </div>
      )}
      {source && rotated && (
        <>
          <div className="communityImageTools">
            <Space wrap>
              <Button
                aria-label="逆时针旋转90度"
                icon={<RotateLeftOutlined />}
                disabled={busy}
                onClick={() => setRotation((v) => (v + 3) % 4)}
              >
                逆时针90°
              </Button>
              <Button
                aria-label="顺时针旋转90度"
                icon={<RotateRightOutlined />}
                disabled={busy}
                onClick={() => setRotation((v) => (v + 1) % 4)}
              >
                顺时针90°
              </Button>
              <Button
                aria-label="重置图片编辑"
                icon={<ReloadOutlined />}
                disabled={busy}
                onClick={() => {
                  setRotation(0);
                  setReset((v) => v + 1);
                }}
              >
                重置
              </Button>
            </Space>
            <Typography.Text type="secondary">
              {source.orientation !== 1 ? "已自动校正 EXIF 方向" : "方向已检查"}
            </Typography.Text>
          </div>
          <div className="communityImageWorkspace">
            <div
              ref={stage}
              role="group"
              aria-label="笔记图片裁剪区域"
              tabIndex={saving ? -1 : 0}
              className="communityImageStage"
              onPointerDown={(event) => {
                if (!model || saving || event.button !== 0) return;
                event.preventDefault();
                event.currentTarget.focus();
                event.currentTarget.setPointerCapture(event.pointerId);
                const handle =
                  (event.target as HTMLElement).closest<HTMLElement>("[data-crop-handle]")?.dataset
                    .cropHandle || "pan";
                drag.current = {
                  id: event.pointerId,
                  x: event.clientX,
                  y: event.clientY,
                  handle,
                  model,
                };
              }}
              onPointerMove={(event) => {
                const start = drag.current;
                if (!start || start.id !== event.pointerId || saving) return;
                const dx = event.clientX - start.x,
                  dy = event.clientY - start.y;
                setModel(
                  start.handle === "pan"
                    ? panModel(start.model, start.model.offsetX + dx, start.model.offsetY + dy)
                    : resizeModel(start.model, start.handle, dx, dy),
                );
              }}
              onPointerUp={end}
              onPointerCancel={end}
              onLostPointerCapture={() => {
                drag.current = undefined;
              }}
              onKeyDown={(event) => {
                const delta: Record<string, [number, number]> = {
                  ArrowLeft: [-1, 0],
                  ArrowRight: [1, 0],
                  ArrowUp: [0, -1],
                  ArrowDown: [0, 1],
                };
                if (!delta[event.key] || saving || !model) return;
                event.preventDefault();
                const [x, y] = delta[event.key],
                  step = event.shiftKey ? 30 : 8;
                setModel(panModel(model, model.offsetX + x * step, model.offsetY + y * step));
              }}
            >
              <canvas ref={canvas} className="communityImageCanvas" aria-label="待编辑图片" />
              {model && (
                <div
                  className="communityImageCrop"
                  style={{
                    left: model.crop.x,
                    top: model.crop.y,
                    width: model.crop.width,
                    height: model.crop.height,
                  }}
                >
                  <i className="communityImageGuides" />
                  {["nw", "n", "ne", "e", "se", "s", "sw", "w"].map((handle) => (
                    <span
                      key={handle}
                      data-crop-handle={handle}
                      className={`communityCropHandle handle-${handle}`}
                      aria-hidden="true"
                    />
                  ))}
                </div>
              )}
            </div>
            <div className="communityImageResult">
              <canvas ref={preview} aria-label="编辑结果预览" />
              <Typography.Text>编辑结果预览</Typography.Text>
              <Typography.Text type="secondary" data-testid="image-output-size">
                {size ? `${size.width} × ${size.height} 像素` : ""}
              </Typography.Text>
            </div>
          </div>
          <Typography.Paragraph type="secondary" className="communityImageHelp">
            拖动图片调整位置；拖动裁剪框边角改变选区；滚轮或滑块缩放。重置会恢复校正方向后的完整图片。
          </Typography.Paragraph>
          <div className="communityImageZoom">
            <Button
              aria-label="缩小笔记图片"
              icon={<MinusOutlined />}
              disabled={busy || !model}
              onClick={() => setModel((old) => (old ? zoomModel(old, old.zoom / 1.2) : old))}
            />
            <input
              aria-label="笔记图片缩放"
              type="range"
              min={
                model
                  ? Math.max(
                      1,
                      model.crop.width / (model.imageWidth * fit(model)),
                      model.crop.height / (model.imageHeight * fit(model)),
                    )
                  : 1
              }
              max={8}
              step={0.01}
              value={model?.zoom || 1}
              disabled={busy}
              onChange={(event) => {
                const value = Number(event.target.value);
                setModel((old) => (old ? zoomModel(old, value) : old));
              }}
            />
            <Button
              aria-label="放大笔记图片"
              icon={<PlusOutlined />}
              disabled={busy || !model || model.zoom >= 8}
              onClick={() => setModel((old) => (old ? zoomModel(old, old.zoom * 1.2) : old))}
            />
            <Typography.Text>{Math.round((model?.zoom || 1) * 100)}%</Typography.Text>
          </div>
          <Typography.Text type="secondary">
            只上传编辑后的 PNG / JPEG，最大10MB；取消不会上传图片或修改正文。
          </Typography.Text>
        </>
      )}
    </Modal>
  );
}
