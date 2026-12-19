/**
 * 头像方形裁剪工作区。把用户拖动与缩放映射为原图选区，Canvas 只导出最终头像区域。
 * 界面坐标与图像像素不是同一单位，缩放与偏移共同决定实际导出位置。
 */
import { useEffect, useMemo, useRef, useState, type PointerEvent } from "react";
import { Button, Typography } from "antd";
import { ReloadOutlined, MinusOutlined, PlusOutlined } from "@ant-design/icons";

export type CropSource = { url: string; image: HTMLImageElement };
export type CropArea = { x: number; y: number; side: number };

/**
 * 按最终选区绘制导出头像，和工作区展示分开。
 */
export function drawCrop(canvas: HTMLCanvasElement, source: CropSource, area: CropArea) {
  canvas.width = 512;
  canvas.height = 512;
  const context = canvas.getContext("2d");
  if (!context) throw new Error("当前浏览器无法处理图片");
  context.imageSmoothingQuality = "high";
  context.drawImage(source.image, area.x, area.y, area.side, area.side, 0, 0, 512, 512);
}

const clamp = (value: number, min: number, max: number) => Math.max(min, Math.min(max, value));

/**
 * 渲染AvatarCropper组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function AvatarCropper({
  source,
  onChange,
  disabled,
}: {
  source: CropSource;
  onChange: (area: CropArea) => void;
  disabled: boolean;
}) {
  const width = source.image.naturalWidth,
    height = source.image.naturalHeight;
  const [zoom, setZoom] = useState(1),
    [center, setCenter] = useState({ x: width / 2, y: height / 2 }),
    [size, setSize] = useState(280),
    [dragging, setDragging] = useState(false);
  const frame = useRef<HTMLDivElement>(null),
    preview = useRef<HTMLCanvasElement>(null);
  const drag = useRef<{
    id: number;
    x: number;
    y: number;
    cx: number;
    cy: number;
  } | null>(null);
  const side = Math.min(width, height) / zoom,
    scale = size / side;
  const cx = clamp(center.x, side / 2, width - side / 2),
    cy = clamp(center.y, side / 2, height - side / 2);
  const area = useMemo(() => ({ x: cx - side / 2, y: cy - side / 2, side }), [cx, cy, side]);
  useEffect(() => {
    const element = frame.current!;
    const observer = new ResizeObserver(() => setSize(element.clientWidth));
    observer.observe(element);
    setSize(element.clientWidth);
    return () => observer.disconnect();
  }, []);
  useEffect(() => {
    if (preview.current) drawCrop(preview.current, source, area);
    onChange(area);
  }, [source, area, onChange]);
  /**
   * 在保持选区中心的前提下改变缩放，并限制可拖动范围。
   */
  function changeZoom(value: number) {
    const next = clamp(value, 1, 8),
      half = Math.min(width, height) / next / 2;
    setCenter({
      x: clamp(cx, half, width - half),
      y: clamp(cy, half, height - half),
    });
    setZoom(next);
  }
  useEffect(() => {
    const element = frame.current!;
    const wheel = (event: WheelEvent) => {
      event.preventDefault();
      if (disabled) return;
      changeZoom(zoom * Math.exp(-event.deltaY * 0.002));
    };
    element.addEventListener("wheel", wheel, { passive: false });
    return () => element.removeEventListener("wheel", wheel);
  }, [zoom, cx, cy, width, height, disabled]);
  /**
   * 结束指针拖动并释放捕获，避免离开控件后仍继续移动。
   */
  function endDrag(event: PointerEvent<HTMLDivElement>) {
    if (drag.current?.id !== event.pointerId) return;
    drag.current = null;
    setDragging(false);
    if (event.currentTarget.hasPointerCapture(event.pointerId))
      event.currentTarget.releasePointerCapture(event.pointerId);
  }
  return (
    <div className="avatarCropper">
      <div className="avatarCropWorkspace">
        <div
          ref={frame}
          className={`avatarCropFrame${dragging ? " isDragging" : ""}`}
          role="group"
          aria-label="头像裁剪区域"
          aria-describedby="avatar-crop-help"
          tabIndex={disabled ? -1 : 0}
          onPointerDown={(event) => {
            if (disabled || event.button !== 0) return;
            event.preventDefault();
            event.currentTarget.focus();
            event.currentTarget.setPointerCapture(event.pointerId);
            drag.current = {
              id: event.pointerId,
              x: event.clientX,
              y: event.clientY,
              cx,
              cy,
            };
            setDragging(true);
          }}
          onPointerMove={(event) => {
            const start = drag.current;
            if (!start || start.id !== event.pointerId || disabled) return;
            setCenter({
              x: clamp(start.cx - (event.clientX - start.x) / scale, side / 2, width - side / 2),
              y: clamp(start.cy - (event.clientY - start.y) / scale, side / 2, height - side / 2),
            });
          }}
          onPointerUp={endDrag}
          onPointerCancel={endDrag}
          onLostPointerCapture={() => {
            drag.current = null;
            setDragging(false);
          }}
          onKeyDown={(event) => {
            if (disabled) return;
            const directions: Record<string, [number, number]> = {
              ArrowLeft: [-1, 0],
              ArrowRight: [1, 0],
              ArrowUp: [0, -1],
              ArrowDown: [0, 1],
            };
            const delta = directions[event.key];
            if (delta) {
              event.preventDefault();
              const step = (event.shiftKey ? 30 : 10) / scale;
              setCenter({
                x: clamp(cx + delta[0] * step, side / 2, width - side / 2),
                y: clamp(cy + delta[1] * step, side / 2, height - side / 2),
              });
            }
          }}
        >
          <img
            className="avatarCropImage"
            src={source.url}
            alt="待裁剪原图"
            draggable={false}
            style={{
              width: width * scale,
              height: height * scale,
              left: size / 2 - cx * scale,
              top: size / 2 - cy * scale,
            }}
          />
          <div className="avatarCropMask" aria-hidden="true" />
          <div className="avatarCropGuides" aria-hidden="true" />
        </div>
        <div className="avatarCropPreview">
          <canvas ref={preview} role="img" aria-label="裁剪后的头像预览" />
          <Typography.Text type="secondary">头像预览</Typography.Text>
        </div>
      </div>
      <Typography.Text id="avatar-crop-help" type="secondary" className="avatarHint">
        拖动图片调整位置，滚轮或滑块缩放；也可用方向键微调。
      </Typography.Text>
      <div className="avatarCropZoom">
        <Button
          type="text"
          aria-label="缩小图片"
          icon={<MinusOutlined />}
          disabled={disabled || zoom <= 1}
          onClick={() => changeZoom(zoom / 1.2)}
        />
        <input
          type="range"
          aria-label="缩放图片"
          min={1}
          max={8}
          step={0.01}
          value={zoom}
          disabled={disabled}
          onChange={(e) => changeZoom(Number(e.target.value))}
        />
        <Button
          type="text"
          aria-label="放大图片"
          icon={<PlusOutlined />}
          disabled={disabled || zoom >= 8}
          onClick={() => changeZoom(zoom * 1.2)}
        />
        <span className="avatarCropPercent">{Math.round(zoom * 100)}%</span>
        <Button
          type="text"
          icon={<ReloadOutlined />}
          disabled={disabled}
          onClick={() => {
            setCenter({ x: width / 2, y: height / 2 });
            setZoom(1);
          }}
        >
          重置
        </Button>
      </div>
    </div>
  );
}
