/**
 * PDF 连续阅读器。按视口渲染页面 Canvas、维护页码，并提供缩放/旋转与链接跳转。
 * 异步渲染任务需要在页面切换或卸载时取消，避免旧任务覆盖新页面或占用过多内存。
 */
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Alert, Button, InputNumber, Space, Spin, Typography } from "antd";
import * as pdfjs from "pdfjs-dist";
import worker from "pdfjs-dist/build/pdf.worker.min.mjs?url";
import { pageLinks, type PdfDestination, type PdfPageLink } from "./pdfPageLinks";
pdfjs.GlobalWorkerOptions.workerSrc = worker;
const GAP = 20,
  FOOTER = 26,
  PADDING = 16;
type Size = { width: number; height: number };
type Layout = Size & { top: number; scale: number; number: number };

/**
 * 渲染PageCanvas组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
function PageCanvas({
  pdf,
  layout,
  onNavigate,
}: {
  pdf: pdfjs.PDFDocumentProxy;
  layout: Layout;
  onNavigate: (destination?: PdfDestination, action?: string) => void;
}) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const [busy, setBusy] = useState(true),
    [error, setError] = useState(""),
    [retry, setRetry] = useState(0),
    [links, setLinks] = useState<PdfPageLink[]>([]);
  useEffect(() => {
    let active = true,
      render: pdfjs.RenderTask | undefined;
    const target = canvas.current;
    if (!target) return;
    setBusy(true);
    setError("");
    setLinks([]);
    pdf
      .getPage(layout.number)
      .then((page) => {
        if (!active) return;
        const viewport = page.getViewport({ scale: layout.scale });
        const ratio = Math.min(window.devicePixelRatio || 1, 2);
        target.width = Math.ceil(viewport.width * ratio);
        target.height = Math.ceil(viewport.height * ratio);
        render = page.render({
          canvas: target,
          viewport,
          transform: ratio === 1 ? undefined : [ratio, 0, 0, ratio, 0, 0],
        });
        return Promise.all([
          render.promise,
          pageLinks(page, layout.scale).then((value) => {
            if (active) setLinks(value);
          }),
        ]);
      })
      .then(() => {
        if (active) setBusy(false);
      })
      .catch((error) => {
        if (active && error.name !== "RenderingCancelledException") {
          setError(`第 ${layout.number} 页渲染失败`);
          setBusy(false);
        }
      });
    return () => {
      active = false;
      render?.cancel();
      // 离开可见区域的 Canvas 卸载后释放像素内存；不影响其余页面的文档数据。
      const finished = render?.promise ?? Promise.resolve();
      void finished
        .catch(() => {})
        .then(() => {
          if (!target.isConnected) {
            target.width = 0;
            target.height = 0;
          }
        });
    };
  }, [pdf, layout.number, layout.scale, retry]);
  return (
    <section
      className="pdfPage"
      data-page-number={layout.number}
      style={{ top: layout.top, width: layout.width }}
      aria-label={`PDF 第 ${layout.number} 页`}
    >
      <div className="pdfPagePaper" style={{ height: layout.height }}>
        <canvas
          ref={canvas}
          style={{ width: layout.width, height: layout.height }}
          aria-label={`PDF 第 ${layout.number} 页预览`}
        />
        <div className="pdfLinkLayer" aria-label={`第 ${layout.number} 页链接`}>
          {links.map((link) => (
            <a
              key={link.id}
              className="pdfLinkAnnotation"
              style={{
                left: link.left,
                top: link.top,
                width: link.width,
                height: link.height,
              }}
              href={link.href ?? "#"}
              target={link.href ? "_blank" : undefined}
              rel="noopener noreferrer"
              aria-label={link.href ? `打开链接：${link.href}` : "跳转到文档中的位置"}
              title={link.href ? `在新标签页打开：${link.href}` : "跳转到文档中的位置"}
              onClick={(event) => {
                if (!link.href) {
                  event.preventDefault();
                  onNavigate(link.destination, link.action);
                }
              }}
            />
          ))}
        </div>
        {busy && (
          <div className="pdfPageLoading">
            <Spin />
            <span>第 {layout.number} 页加载中</span>
          </div>
        )}
        {error && (
          <div className="pdfPageLoading">
            <Alert
              type="error"
              message={error}
              action={<Button onClick={() => setRetry((v) => v + 1)}>重试</Button>}
            />
          </div>
        )}
      </div>
      <div className="pdfPageNumber">{layout.number}</div>
    </section>
  );
}

// 返回某一纵向位置所在的页面；二分查找避免长文档滚动时遍历全部页面。
/**
 * 根据滚动位置判断最接近的PDF页面。
 */
function pageAt(layouts: Layout[], y: number) {
  let low = 0,
    high = layouts.length - 1;
  while (low < high) {
    const mid = (low + high) >> 1;
    if (layouts[mid].top + layouts[mid].height + FOOTER + GAP <= y) low = mid + 1;
    else high = mid;
  }
  return low;
}

/**
 * 渲染PdfReader组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function PdfReader({ id, initialPage }: { id: number; initialPage?: number }) {
  const initialJump = useRef<string>();
  const scroll = useRef<HTMLDivElement>(null);
  const [pdf, setPdf] = useState<pdfjs.PDFDocumentProxy>(),
    [sizes, setSizes] = useState<Size[]>([]),
    [error, setError] = useState(""),
    [linkError, setLinkError] = useState("");
  const navigation = useRef(0);
  const [current, setCurrent] = useState(1),
    [target, setTarget] = useState<number | null>(1),
    [viewport, setViewport] = useState({ width: 800, height: 650, top: 0 });
  const editing = useRef(false),
    currentRef = useRef(1),
    draft = useRef("1");
  const anchor = useRef({ page: 1, fraction: 0 });
  useEffect(() => {
    let active = true;
    const task = pdfjs.getDocument({
      url: `/api/documents/${id}/content`,
      withCredentials: true,
      isEvalSupported: false,
      cMapUrl: "/pdfjs/cmaps/",
      cMapPacked: true,
      standardFontDataUrl: "/pdfjs/standard_fonts/",
      wasmUrl: "/pdfjs/wasm/",
    });
    setError("");
    setLinkError("");
    navigation.current++;
    setSizes([]);
    setPdf(undefined);
    setCurrent(1);
    setTarget(1);
    currentRef.current = 1;
    draft.current = "1";
    task.promise
      .then(async (document) => {
        // 只读取页面尺寸，最多四个请求并行；Canvas 仅绘制可视区及附近页面。
        const dimensions = new Array<Size>(document.numPages);
        let next = 1;
        /**
         * 读取当前视口/元素尺寸，计算布局或滚动定位。
         */
        async function measure() {
          while (active && next <= document.numPages) {
            const number = next++;
            const page = await document.getPage(number);
            const view = page.getViewport({ scale: 1 });
            dimensions[number - 1] = { width: view.width, height: view.height };
          }
        }
        await Promise.all(Array.from({ length: Math.min(4, document.numPages) }, measure));
        if (active) {
          setSizes(dimensions);
          setPdf(document);
        }
      })
      .catch((error: Error) => {
        if (active) {
          if (import.meta.env.DEV) console.warn("PDF 预览加载失败", error.name, error.message);
          setError("PDF 加载失败，请关闭后重试");
        }
      });
    return () => {
      active = false;
      navigation.current++;
      void task.destroy().catch(() => {});
    };
  }, [id]);
  const layouts = useMemo(() => {
    let top = 0;
    return sizes.map((size, index) => {
      const scale = Math.min(1.5, Math.max(1, viewport.width - PADDING * 2) / size.width);
      const item = {
        width: size.width * scale,
        height: size.height * scale,
        scale,
        top,
        number: index + 1,
      };
      top += item.height + FOOTER + GAP;
      return item;
    });
  }, [sizes, viewport.width]);
  const layoutsRef = useRef(layouts);
  layoutsRef.current = layouts;
  useEffect(() => {
    const element = scroll.current;
    if (!element) return;
    const observer = new ResizeObserver(() => {
      setViewport((previous) => ({
        ...previous,
        width: element.clientWidth,
        height: element.clientHeight,
      }));
    });
    observer.observe(element);
    return () => observer.disconnect();
  }, []);
  const measureVisible = useCallback(() => {
    const element = scroll.current,
      items = layoutsRef.current;
    if (!element || !items.length) return;
    const top = Math.max(0, element.scrollTop - PADDING),
      bottom = top + element.clientHeight;
    const first = pageAt(items, top);
    let visible = first,
      best = -1;
    for (let index = first; index < items.length && items[index].top < bottom; index++) {
      const item = items[index],
        overlap = Math.max(0, Math.min(bottom, item.top + item.height) - Math.max(top, item.top));
      if (overlap > best) {
        best = overlap;
        visible = index;
      }
    }
    const number = visible + 1;
    currentRef.current = number;
    setCurrent(number);
    if (!editing.current) {
      draft.current = String(number);
      setTarget(number);
    }
    anchor.current = {
      page: first + 1,
      fraction: Math.max(0, (top - items[first].top) / (items[first].height + FOOTER + GAP)),
    };
    setViewport((previous) => ({ ...previous, top: element.scrollTop }));
  }, []);
  // 适配窗口宽度时保持阅读位置；仅尺寸改变触发，普通滚动不被程序抢回。
  useEffect(() => {
    const element = scroll.current;
    if (!element || !layouts.length) return;
    const item = layouts[Math.min(anchor.current.page - 1, layouts.length - 1)];
    element.scrollTop = item.top + anchor.current.fraction * (item.height + FOOTER + GAP) + PADDING;
    measureVisible();
  }, [layouts, measureVisible]);
  useEffect(() => {
    const element = scroll.current;
    if (!element) return;
    let frame = 0;
    /**
     * 根据最新视口位置刷新当前阅读状态。
     */
    function update() {
      if (!frame)
        frame = requestAnimationFrame(() => {
          frame = 0;
          measureVisible();
        });
    }
    element.addEventListener("scroll", update, { passive: true });
    return () => {
      element.removeEventListener("scroll", update);
      cancelAnimationFrame(frame);
    };
  }, [measureVisible]);
  useEffect(() => {
    measureVisible();
  }, [viewport.height, measureVisible]);
  /**
   * 定位到指定页码或锚点，同步阅读器当前选择。
   */
  function jump(number: number | null) {
    if (!layouts.length || !scroll.current) return;
    const wanted =
      number !== null && Number.isFinite(number)
        ? Math.min(layouts.length, Math.max(1, Math.trunc(number)))
        : currentRef.current;
    editing.current = false;
    draft.current = String(wanted);
    setTarget(wanted);
    scroll.current.scrollTo({
      top: layouts[wanted - 1].top + PADDING,
      behavior: "instant",
    });
    measureVisible();
  }
  useEffect(() => {
    const key = `${id}:${initialPage}`;
    if (!initialPage || !layouts.length || initialJump.current === key) return;
    initialJump.current = key;
    jump(initialPage);
  }, [id, initialPage, layouts]);
  /**
   * 校验用户输入的页码后调用统一跳页入口。
   */
  function jumpDraft() {
    jump(
      typeof draft.current === "string" && draft.current.trim() !== ""
        ? Number(draft.current)
        : null,
    );
  }
  const first = layouts.length ? pageAt(layouts, Math.max(0, viewport.top - viewport.height)) : 0;
  const last = layouts.length ? pageAt(layouts, viewport.top + viewport.height * 2) : 0;
  const totalHeight = layouts.length
    ? layouts[layouts.length - 1].top + layouts[layouts.length - 1].height + FOOTER
    : 0;
  const navigate = useCallback(
    async (destination?: PdfDestination, action?: string) => {
      if (!pdf) return;
      const request = ++navigation.current;
      setLinkError("");
      try {
        const namedPage =
          action === "FirstPage"
            ? 0
            : action === "LastPage"
              ? pdf.numPages - 1
              : action === "NextPage"
                ? Math.min(pdf.numPages - 1, currentRef.current)
                : action === "PrevPage"
                  ? Math.max(0, currentRef.current - 2)
                  : undefined;
        const explicit =
          namedPage !== undefined
            ? [namedPage, { name: "Fit" }]
            : typeof destination === "string"
              ? await pdf.getDestination(destination)
              : destination;
        if (!Array.isArray(explicit) || !explicit.length) throw new Error("Missing destination");
        const ref = explicit[0];
        const index =
          typeof ref === "number"
            ? ref
            : ref &&
                typeof ref === "object" &&
                Number.isInteger(ref.num) &&
                Number.isInteger(ref.gen)
              ? await pdf.getPageIndex(ref as { num: number; gen: number })
              : -1;
        if (!Number.isInteger(index) || index < 0 || index >= pdf.numPages)
          throw new Error("Invalid page");
        const page = await pdf.getPage(index + 1);
        if (request !== navigation.current || !scroll.current) return;
        const layout = layoutsRef.current[index];
        if (!layout) return;
        const viewport = page.getViewport({ scale: layout.scale });
        const type = explicit[1]?.name;
        let x = page.view[0],
          y = page.view[3];
        if (type === "XYZ") {
          x = explicit[2] ?? x;
          y = explicit[3] ?? y;
        } else if (type === "FitH" || type === "FitBH") y = explicit[2] ?? y;
        else if (type === "FitV" || type === "FitBV") x = explicit[2] ?? x;
        else if (type === "FitR") {
          x = explicit[2] ?? x;
          y = explicit[5] ?? y;
        }
        let offset = 0;
        if (type !== "Fit" && type !== "FitB") {
          const point = viewport.convertToViewportPoint(x, y);
          offset = Math.min(layout.height, Math.max(0, point[1]));
        }
        if (!Number.isFinite(offset)) throw new Error("Invalid position");
        // 跳转直接使用虚拟页面的完整布局，目标页尚未挂载也能定位；保持当前适宽比例。
        editing.current = false;
        draft.current = String(index + 1);
        setTarget(index + 1);
        scroll.current.scrollTo({
          top: layout.top + offset + PADDING,
          behavior: "instant",
        });
        measureVisible();
        scroll.current.focus({ preventScroll: true });
      } catch {
        if (request === navigation.current) setLinkError("无法找到此 PDF 链接指向的位置");
      }
    },
    [pdf, measureVisible],
  );
  return (
    <div className="pdfReader">
      <Space className="pdfToolbar" wrap>
        <Button disabled={!pdf || current <= 1} onClick={() => jump(current - 1)}>
          上一页
        </Button>
        <Typography.Text className="pdfCurrentPage" aria-live="polite" aria-atomic="true">
          当前第 {current} / {pdf?.numPages ?? "…"} 页
        </Typography.Text>
        <Button disabled={!pdf || current >= pdf.numPages} onClick={() => jump(current + 1)}>
          下一页
        </Button>
        <span className="pdfToolbarDivider" />
        <InputNumber
          aria-label="PDF 页码"
          min={1}
          max={pdf?.numPages ?? 1}
          precision={0}
          controls={false}
          disabled={!pdf}
          value={target}
          onFocus={() => {
            editing.current = true;
          }}
          onBlur={() => {
            editing.current = false;
          }}
          onInput={(value) => {
            editing.current = true;
            draft.current = value;
          }}
          onChange={(value) => {
            editing.current = true;
            draft.current = value == null ? "" : String(value);
            setTarget(value);
          }}
          onPressEnter={(event) => {
            if (event.target instanceof HTMLInputElement) draft.current = event.target.value;
            jumpDraft();
          }}
          style={{ width: 76 }}
        />
        <Button disabled={!pdf} onClick={jumpDraft}>
          跳转
        </Button>
      </Space>
      {linkError && (
        <Alert
          type="warning"
          showIcon
          message={linkError}
          closable
          onClose={() => setLinkError("")}
        />
      )}
      <div
        className="pdfScroll"
        ref={scroll}
        role="region"
        aria-label="PDF 连续阅读区"
        tabIndex={0}
      >
        {error ? (
          <Alert type="error" showIcon message={error} />
        ) : !pdf ? (
          <div className="pdfLoading">
            <Spin />
            <span>正在准备文档页面…</span>
          </div>
        ) : (
          <div className="pdfPageStack" style={{ height: totalHeight }}>
            {layouts.slice(first, last + 1).map((layout) => (
              <PageCanvas
                key={layout.number}
                pdf={pdf}
                layout={layout}
                onNavigate={(destination, action) => {
                  void navigate(destination, action);
                }}
              />
            ))}
          </div>
        )}
      </div>
    </div>
  );
}
