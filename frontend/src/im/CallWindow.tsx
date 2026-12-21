import {
  useEffect,
  useId,
  useRef,
  useState,
  type KeyboardEvent,
  type PointerEvent,
  type ReactNode,
} from "react";
import { createPortal } from "react-dom";
import { HolderOutlined } from "@ant-design/icons";

type Point = { x: number; y: number };

/**
 * 来电及通话共用的非模态浮窗。标题栏处理鼠标/触摸拖动，也支持方向键移动。
 * 窗口定位限制在可视区域，最小化保留位置，消息中心不被遮罩拦截。
 */
export default function CallWindow({
  title,
  width,
  hidden = false,
  children,
}: {
  title: string;
  width: number;
  hidden?: boolean;
  children: ReactNode;
}) {
  const titleId = useId();
  const panel = useRef<HTMLDivElement>(null);
  const drag = useRef<{ pointerId: number; mouse: Point; origin: Point }>();
  const [position, setPosition] = useState<Point>();

  function bounded(point: Point): Point {
    const element = panel.current;
    if (!element) return point;
    const maxX = Math.max(8, window.innerWidth - element.offsetWidth - 8);
    const maxY = Math.max(8, window.innerHeight - element.offsetHeight - 8);
    return { x: Math.min(maxX, Math.max(8, point.x)), y: Math.min(maxY, Math.max(8, point.y)) };
  }

  /** 浏览器尺寸或参与成员数量变化时重新限制边界，防止标题栏或挂断按钮移出屏幕。 */
  useEffect(() => {
    const element = panel.current;
    if (!element || hidden) return;
    function resize() {
      setPosition((old) => (old ? bounded(old) : undefined));
    }
    const observer = new ResizeObserver(resize);
    observer.observe(element);
    window.addEventListener("resize", resize);
    resize();
    return () => {
      observer.disconnect();
      window.removeEventListener("resize", resize);
    };
  }, [hidden]);

  function start(event: PointerEvent<HTMLElement>) {
    if (!event.isPrimary || event.button !== 0 || !panel.current) return;
    const rect = panel.current.getBoundingClientRect();
    const origin = { x: rect.left, y: rect.top };
    drag.current = {
      pointerId: event.pointerId,
      mouse: { x: event.clientX, y: event.clientY },
      origin,
    };
    event.currentTarget.setPointerCapture(event.pointerId);
    event.currentTarget.focus({ preventScroll: true });
    setPosition(bounded(origin));
    event.preventDefault();
  }

  function move(event: PointerEvent<HTMLElement>) {
    const current = drag.current;
    if (!current || current.pointerId !== event.pointerId) return;
    setPosition(
      bounded({
        x: current.origin.x + event.clientX - current.mouse.x,
        y: current.origin.y + event.clientY - current.mouse.y,
      }),
    );
  }

  function stop(event: PointerEvent<HTMLElement>) {
    if (drag.current?.pointerId !== event.pointerId) return;
    drag.current = undefined;
    if (event.currentTarget.hasPointerCapture(event.pointerId))
      event.currentTarget.releasePointerCapture(event.pointerId);
  }

  function keyboard(event: KeyboardEvent<HTMLElement>) {
    const delta: Record<string, Point> = {
      ArrowLeft: { x: -20, y: 0 },
      ArrowRight: { x: 20, y: 0 },
      ArrowUp: { x: 0, y: -20 },
      ArrowDown: { x: 0, y: 20 },
    };
    const offset = delta[event.key];
    if (!offset || !panel.current) return;
    const rect = panel.current.getBoundingClientRect();
    event.preventDefault();
    setPosition(bounded({ x: rect.left + offset.x, y: rect.top + offset.y }));
  }

  return createPortal(
    <div
      ref={panel}
      role="dialog"
      aria-labelledby={titleId}
      aria-modal={false}
      hidden={hidden}
      className="imCallWindow"
      style={{
        width,
        ...(position ? { left: position.x, top: position.y, transform: "none" } : {}),
      }}
    >
      <header
        className="imCallWindowHeader"
        tabIndex={0}
        title="拖动标题栏移动通话窗口"
        onPointerDown={start}
        onPointerMove={move}
        onPointerUp={stop}
        onPointerCancel={stop}
        onLostPointerCapture={() => {
          drag.current = undefined;
        }}
        onKeyDown={keyboard}
      >
        <h2 id={titleId}>{title}</h2>
        <HolderOutlined aria-hidden />
      </header>
      <div className="imCallWindowBody">{children}</div>
    </div>,
    document.body,
  );
}
