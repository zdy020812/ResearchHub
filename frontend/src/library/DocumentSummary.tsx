/**
 * 文档卡片的折叠摘要。按实际排版判断是否被截断，需要时才显示查看完整描述入口。
 * 观察尺寸和字体变化，避免仅按字符数猜测是否溢出。
 */
import { useLayoutEffect, useRef, useState } from "react";
import { Button } from "antd";
import { ArrowRightOutlined } from "@ant-design/icons";

/**
 * 渲染DocumentSummary组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function DocumentSummary({
  description,
  onRead,
}: {
  description: string;
  onRead: () => void;
}) {
  const text = useRef<HTMLParagraphElement>(null);
  const [truncated, setTruncated] = useState(false);
  useLayoutEffect(() => {
    const element = text.current!;
    let active = true;
    // 依据真实排版判断截断，短描述不显示入口；宽度或字体变化后重新测量。
    const measure = () => {
      if (active) setTruncated(element.scrollHeight > element.clientHeight + 1);
    };
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(element);
    void document.fonts.ready.then(measure);
    return () => {
      active = false;
      observer.disconnect();
    };
  }, [description]);
  return (
    <div className="documentSummary">
      <p ref={text} className="documentDescription">
        {description || "暂无描述"}
      </p>
      <div className="documentReadMoreSlot">
        {truncated && (
          <Button
            className="documentReadMore"
            type="link"
            size="small"
            aria-label="查看完整描述"
            aria-haspopup="dialog"
            onClick={onRead}
          >
            查看完整描述 <ArrowRightOutlined aria-hidden="true" />
          </Button>
        )}
      </div>
    </div>
  );
}
