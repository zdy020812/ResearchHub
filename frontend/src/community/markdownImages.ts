/**
 * 受控 HTML 图片扩展。只解析 img 标签的必要属性，转成普通 Markdown 图片节点，不执行任意 HTML。
 * width 只接受有限百分比/像素值，src 还会在 MarkdownContent 校验；代码块和行内代码不参与转换。
 */
import type { Image, Parent, PhrasingContent, Root, RootContent } from "mdast";

/** Only these small, explicit dimensions become CSS. Height always stays auto. */
/**
 * 把允许的百分比或像素宽度转换为CSS值，拒绝任意样式表达式。
 */
export function communityImageWidth(value: unknown): string | undefined {
  if (typeof value !== "string" && typeof value !== "number") return;
  const width = String(value).trim();
  if (/^\d{1,3}(?:\.\d{1,2})?%$/.test(width)) {
    const percent = Number(width.slice(0, -1));
    if (percent > 0 && percent <= 100) return `${percent}%`;
  }
  if (/^\d{1,4}(?:px)?$/i.test(width)) {
    const pixels = Number(width.replace(/px$/i, ""));
    if (pixels >= 1 && pixels <= 4096) return `${pixels}px`;
  }
}

/**
 * 把受控img属性解析为图片节点，忽略事件、style与srcset。
 */
function imageTag(tag: string): Image | undefined {
  // Parse only an img's attributes as text. Never insert untrusted HTML into a DOM.
  const attributes = tag.replace(/^<img\b/i, "").replace(/\/?\s*>$/, "");
  const token = /\s+([^\s"'<>/=]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?/gy;
  const values = new Map<string, string>();
  let offset = 0;
  while (offset < attributes.length) {
    if (!attributes.slice(offset).trim()) break;
    token.lastIndex = offset;
    const match = token.exec(attributes);
    if (!match) return;
    const name = match[1].toLowerCase();
    if (!values.has(name)) values.set(name, match[2] ?? match[3] ?? match[4] ?? "");
    offset = token.lastIndex;
  }
  const width = communityImageWidth(values.get("width"));
  return {
    type: "image",
    url: values.get("src") || "",
    alt: values.get("alt") || "笔记图片",
    ...(width ? { data: { hProperties: { width } } } : {}),
  };
}

/** A narrow HTML extension: standalone/inline img tags become ordinary Markdown
 * images. All other HTML keeps react-markdown's existing skipHtml behavior.
 * Event handlers, style, srcset, height and other attributes are never forwarded.
 */
/**
 * 遍历Markdown语法树，仅转换允许的HTML图片节点。
 */
export default function remarkCommunityImages() {
  return (tree: Root) => {
    /**
     * 递归处理语法树节点，普通代码文字不当作HTML执行。
     */
    function visit(parent: Parent) {
      parent.children = parent.children.flatMap<RootContent>((child) => {
        if ("children" in child) visit(child);
        if (child.type !== "html") return [child];
        const tags = child.value.match(/<img\b(?:[^"'<>]|"[^"]*"|'[^']*')*>/gi);
        if (!tags || child.value.replace(/<img\b(?:[^"'<>]|"[^"]*"|'[^']*')*>/gi, "").trim())
          return [child];
        const images = tags.map(imageTag);
        if (images.some((image) => !image)) return [child];
        const children: PhrasingContent[] = images.flatMap((image, i) =>
          i ? [{ type: "text", value: " " }, image!] : [image!],
        );
        return [
          parent.type === "root" || parent.type === "blockquote" || parent.type === "listItem"
            ? { type: "paragraph" as const, children }
            : children,
        ].flat();
      });
    }
    visit(tree);
  };
}
