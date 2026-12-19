/**
 * Markdown 原文与目录阅读器。标题锚点、当前章节、滚动位置与目录面板协作。
 * 程序滚动期间暂时固定目标高亮；用户滚轮/触摸/键盘打断后恢复正常跟踪，卸载时清理监听与动画。
 */
import { useCallback, useEffect, useId, useRef, useState } from "react";
import { Alert, Button, Drawer, Spin, message } from "antd";
import { UnorderedListOutlined } from "@ant-design/icons";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import remarkPreviewAnchors from "./remarkPreviewAnchors";
import { externalDocumentHref } from "./documentLinks";

type Heading = { id: string; label: string; level: number };
type ReadingNavigation = { id?: string };
const headingSelector = [1, 2, 3, 4, 5, 6]
  .map((level) => `h${level}[data-markdown-anchor]`)
  .join(",");

/**
 * 渲染MarkdownReader组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function MarkdownReader({
  id,
  initialAnchor,
}: {
  id: number;
  initialAnchor?: string;
}) {
  const initialJump = useRef<string>();
  const article = useRef<HTMLElement>(null);
  const toc = useRef<HTMLElement>(null);
  const mobileToc = useRef<HTMLElement>(null);
  const mobileTools = useRef<HTMLDivElement>(null);
  const pendingHeading = useRef<string>();
  const navigation = useRef<ReadingNavigation>();
  const navigationFrame = useRef(0);
  const syncScroll = useRef<() => void>(() => {});
  const elements = useRef<HTMLElement[]>([]);
  const prefix = `markdown-${useId()}-`;
  const [text, setText] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(true);
  const [headings, setHeadings] = useState<Heading[]>([]);
  const [activeId, setActiveId] = useState("");
  const [compact, setCompact] = useState(() => window.matchMedia("(max-width: 760px)").matches);
  const [tocOpen, setTocOpen] = useState(false);

  const stopNavigation = useCallback((stopScrolling = false) => {
    const wasNavigating = Boolean(navigation.current);
    navigation.current = undefined;
    cancelAnimationFrame(navigationFrame.current);
    navigationFrame.current = 0;
    const body = article.current?.closest<HTMLElement>(".ant-drawer-body");
    if (wasNavigating && stopScrolling && body)
      body.scrollTo({ top: body.scrollTop, behavior: "instant" });
  }, []);

  useEffect(() => {
    const media = window.matchMedia("(max-width: 760px)");
    const update = () => {
      setCompact(media.matches);
      setTocOpen(false);
      pendingHeading.current = undefined;
      stopNavigation(true);
      syncScroll.current();
    };
    media.addEventListener("change", update);
    return () => media.removeEventListener("change", update);
  }, [stopNavigation]);

  useEffect(() => {
    const controller = new AbortController();
    setBusy(true);
    setError("");
    setText("");
    setHeadings([]);
    setActiveId("");
    setTocOpen(false);
    pendingHeading.current = undefined;
    stopNavigation(true);
    fetch(`/api/documents/${id}/content`, {
      credentials: "same-origin",
      signal: controller.signal,
    })
      .then(async (response) => {
        if (!response.ok) throw new Error("正文加载失败，请关闭后重试");
        return response.text();
      })
      .then((value) => {
        if (!controller.signal.aborted) setText(value);
      })
      .catch((error) => {
        if (error.name !== "AbortError") setError(error.message);
      })
      .finally(() => {
        if (!controller.signal.aborted) setBusy(false);
      });
    return () => {
      controller.abort();
      stopNavigation();
    };
  }, [id, stopNavigation]);

  useEffect(() => {
    const root = article.current;
    const body = root?.closest<HTMLElement>(".ant-drawer-body");
    if (busy || error || !root || !body) return;
    const nodes = Array.from(root.querySelectorAll<HTMLElement>(headingSelector));
    elements.current = nodes;
    setHeadings(
      nodes.map((element) => ({
        id: element.id,
        label: element.textContent?.trim() || "未命名章节",
        level: Number(element.tagName.slice(1)),
      })),
    );
    let positions: number[] = [],
      frame = 0;
    /**
     * 根据正文位置更新目录当前章节。
     */
    function updateActive() {
      frame = 0;
      // 点击跳转期间保留目标高亮，不把经过的章节逐一标成当前章节。
      if (navigation.current) return;
      if (!nodes.length) {
        setActiveId("");
        return;
      }
      const boundary = body!.scrollTop + (mobileTools.current?.offsetHeight ?? 0) + 28;
      let low = 0,
        high = positions.length;
      while (low < high) {
        const mid = (low + high) >> 1;
        if (positions[mid] <= boundary) low = mid + 1;
        else high = mid;
      }
      const bottom =
        body!.scrollTop > 0 && body!.scrollTop + body!.clientHeight >= body!.scrollHeight - 2;
      const index = bottom ? nodes.length - 1 : Math.max(0, low - 1);
      setActiveId((previous) => (previous === nodes[index].id ? previous : nodes[index].id));
    }
    /**
     * 合并高频滚动更新，避免每个事件都同步重算布局。
     */
    function schedule() {
      if (!frame) frame = requestAnimationFrame(updateActive);
    }
    /**
     * 读取当前视口/元素尺寸，计算布局或滚动定位。
     */
    function measure() {
      // 只在正文尺寸变化时测量标题位置；滚动时二分查找，长目录不逐项触发布局读取。
      const top = body!.getBoundingClientRect().top;
      positions = nodes.map((element) => {
        const previous = element.previousElementSibling;
        const anchor =
          previous?.textContent?.trim() === ""
            ? previous.querySelector<HTMLElement>(".markdownAnchor")
            : null;
        // 手写目录常把空锚点放在标题前，二者视为同一章节的起点。
        return (anchor ?? element).getBoundingClientRect().top - top + body!.scrollTop;
      });
      schedule();
    }
    const observer = new ResizeObserver(measure);
    observer.observe(root);
    observer.observe(body);
    body.addEventListener("scroll", schedule, { passive: true });
    syncScroll.current = schedule;
    /**
     * 用户主动滚动时终止程序定位，交还正常阅读控制。
     */
    function interrupt(event: Event) {
      if (!navigation.current) return;
      if (
        event.target instanceof Element &&
        event.target.closest(".markdownToc, .markdownMobileTools")
      )
        return;
      if (
        event instanceof KeyboardEvent &&
        !["ArrowUp", "ArrowDown", "PageUp", "PageDown", "Home", "End", " "].includes(event.key)
      )
        return;
      // 用户主动阅读即中止动画，并恢复当前实际位置的高亮；目录自身滚动不干扰正文。
      stopNavigation();
      schedule();
    }
    for (const type of ["wheel", "touchstart", "pointerdown", "keydown"])
      body.addEventListener(type, interrupt, { passive: true });
    measure();
    return () => {
      observer.disconnect();
      body.removeEventListener("scroll", schedule);
      for (const type of ["wheel", "touchstart", "pointerdown", "keydown"])
        body.removeEventListener(type, interrupt);
      cancelAnimationFrame(frame);
      elements.current = [];
      syncScroll.current = () => {};
    };
  }, [text, busy, error, stopNavigation]);

  const keepActiveVisible = useCallback(() => {
    const list = compact ? mobileToc.current : toc.current;
    const selected = list?.querySelector<HTMLElement>('[aria-current="location"]');
    if (!list || !selected) return;
    // 只滚动目录自身，避免 scrollIntoView 顺带移动正文或背景页面。
    const parent = list.getBoundingClientRect(),
      item = selected.getBoundingClientRect();
    if (item.top < parent.top) list.scrollTop += item.top - parent.top - 8;
    else if (item.bottom > parent.bottom) list.scrollTop += item.bottom - parent.bottom + 8;
  }, [activeId, compact]);
  useEffect(keepActiveVisible, [keepActiveVisible, tocOpen]);

  const scrollTo = useCallback(
    (destination: HTMLElement) => {
      const body = article.current?.closest<HTMLElement>(".ant-drawer-body");
      if (!body) return;
      stopNavigation(true);
      const heading = elements.current.find(
        (element) =>
          element === destination || element.previousElementSibling?.contains(destination),
      );
      const top = Math.max(
        0,
        Math.min(
          body.scrollHeight - body.clientHeight,
          body.scrollTop +
            destination.getBoundingClientRect().top -
            body.getBoundingClientRect().top -
            (mobileTools.current?.offsetHeight ?? 0) -
            16,
        ),
      );
      const intent: ReadingNavigation = { id: heading?.id };
      navigation.current = intent;
      if (intent.id) setActiveId(intent.id);
      // 远距离直接定位，近距离才平滑过渡；减少动态效果的偏好始终优先。
      const instant =
        Math.abs(top - body.scrollTop) > body.clientHeight * 0.75 ||
        window.matchMedia("(prefers-reduced-motion: reduce)").matches;
      const from = body.scrollTop;
      destination.focus({ preventScroll: true });
      const started = performance.now();
      const duration = Math.min(220, 140 + Math.abs(top - from) * 0.2);
      /**
       * 结束程序定位阶段，恢复普通滚动跟踪。
       */
      function release(remaining = 2) {
        if (navigation.current !== intent) return;
        if (remaining === 0) {
          stopNavigation();
          if (!intent.id) syncScroll.current();
        } else navigationFrame.current = requestAnimationFrame(() => release(remaining - 1));
      }
      /**
       * 在允许动态效果时执行短距离滚动动画。
       */
      function animate(now: number) {
        if (navigation.current !== intent) return;
        const progress = Math.max(0, Math.min(1, (now - started) / duration));
        const eased = 1 - Math.pow(1 - progress, 3);
        // 每帧直接定位，由本组件掌握取消权，用户操作后不会被原生 smooth 动画拉回。
        body!.scrollTo({
          top: from + (top - from) * eased,
          behavior: "instant",
        });
        if (progress < 1) navigationFrame.current = requestAnimationFrame(animate);
        else release();
      }
      if (instant || Math.abs(top - from) < 1) {
        body.scrollTo({ top, behavior: "instant" });
        release();
      } else navigationFrame.current = requestAnimationFrame(animate);
    },
    [stopNavigation],
  );

  /**
   * 选择目录项并定位对应正文锚点。
   */
  function selectHeading(headingId: string) {
    setActiveId(headingId);
    if (compact && tocOpen) {
      // 等手机目录关闭并归还焦点后再定位，避免关闭抽屉时把正文拉回目录按钮。
      pendingHeading.current = headingId;
      stopNavigation(true);
      navigation.current = { id: headingId };
      setTocOpen(false);
      return;
    }
    const destination = elements.current.find((element) => element.id === headingId);
    if (destination) scrollTo(destination);
  }

  /**
   * 定位到指定页码或锚点，同步阅读器当前选择。
   */
  function jump(href: string) {
    let fragment: string;
    try {
      fragment = decodeURIComponent(href.slice(1));
    } catch {
      void message.info("链接中的位置标识无效");
      return;
    }
    const root = article.current;
    const destination = !fragment
      ? root
      : Array.from(root?.querySelectorAll<HTMLElement>("[id]") ?? []).find(
          (element) => element.dataset.markdownAnchor === fragment || element.id === fragment,
        );
    if (!destination) {
      void message.info("未找到链接指向的文档位置");
      return;
    }
    scrollTo(destination);
  }

  useEffect(() => {
    if (
      busy ||
      !initialAnchor ||
      initialJump.current === `${id}:${initialAnchor}` ||
      !headings.length
    )
      return;
    const destination = Array.from(
      article.current?.querySelectorAll<HTMLElement>("[id]") ?? [],
    ).find(
      (element) => element.dataset.markdownAnchor === initialAnchor || element.id === initialAnchor,
    );
    if (destination) {
      initialJump.current = `${id}:${initialAnchor}`;
      requestAnimationFrame(() => scrollTo(destination));
    }
  }, [id, initialAnchor, busy, headings, scrollTo]);
  const baseLevel = headings.length
    ? headings.reduce((minimum, heading) => Math.min(minimum, heading.level), 6)
    : 1;
  const active = headings.find((heading) => heading.id === activeId);
  /**
   * 按标题层级生成目录内容。
   */
  function renderToc(mobile = false) {
    return (
      <nav ref={mobile ? mobileToc : toc} className="markdownTocList" aria-label="文档目录">
        <ol>
          {headings.map((heading) => (
            <li key={heading.id}>
              <button
                type="button"
                className="markdownTocLink"
                data-level={heading.level}
                style={{
                  paddingLeft: 12 + Math.min(4, heading.level - baseLevel) * 12,
                }}
                aria-current={heading.id === activeId ? "location" : undefined}
                title={heading.label}
                onClick={() => selectHeading(heading.id)}
              >
                <span className="markdownTocLabel">{heading.label}</span>
              </button>
            </li>
          ))}
        </ol>
      </nav>
    );
  }

  return (
    <Spin spinning={busy}>
      {error ? (
        <Alert type="error" message={error} />
      ) : (
        <>
          {compact && headings.length > 0 && (
            <div ref={mobileTools} className="markdownMobileTools">
              <span title={active?.label}>{active?.label || "文档章节"}</span>
              <Button
                icon={<UnorderedListOutlined />}
                aria-label="打开文档目录"
                aria-expanded={tocOpen}
                onClick={() => setTocOpen(true)}
              >
                目录
              </Button>
            </div>
          )}
          <div className={`markdownReaderLayout${!compact && headings.length ? " hasToc" : ""}`}>
            <article ref={article} className="markdownPreview" tabIndex={-1}>
              <ReactMarkdown
                skipHtml
                remarkPlugins={[remarkGfm, [remarkPreviewAnchors, { prefix }]]}
                components={{
                  img: ({ alt }) => (
                    <span className="imagePlaceholder">
                      [图片：{alt || "未命名"}，预览不加载外部图片]
                    </span>
                  ),
                  a: ({ node: _node, children, href, ...props }) => {
                    const internal = href?.startsWith("#"),
                      external = externalDocumentHref(href);
                    return (
                      <a
                        {...props}
                        href={internal ? href : (external ?? "#")}
                        target={external ? "_blank" : undefined}
                        rel="noreferrer noopener"
                        onClick={(event) => {
                          if (internal) {
                            event.preventDefault();
                            jump(href!);
                          } else if (!external) {
                            event.preventDefault();
                            void message.info("此链接无法在当前文档中打开");
                          }
                        }}
                      >
                        {children}
                      </a>
                    );
                  },
                }}
              >
                {text}
              </ReactMarkdown>
            </article>
            {!compact && headings.length > 0 && (
              <aside className="markdownToc" aria-label="章节导航">
                <div className="markdownTocHeader">
                  <span>目录</span>
                  <span>{headings.length} 个章节</span>
                </div>
                {renderToc()}
              </aside>
            )}
          </div>
          <Drawer
            className="markdownTocDrawer"
            title="文档目录"
            placement="bottom"
            height="min(70dvh, 560px)"
            push={false}
            destroyOnClose
            open={compact && tocOpen}
            onClose={() => {
              pendingHeading.current = undefined;
              setTocOpen(false);
            }}
            afterOpenChange={(open) => {
              if (open) keepActiveVisible();
              if (!open && pendingHeading.current) {
                const target = pendingHeading.current;
                pendingHeading.current = undefined;
                selectHeading(target);
              }
            }}
          >
            {compact && renderToc(true)}
          </Drawer>
        </>
      )}
    </Spin>
  );
}
