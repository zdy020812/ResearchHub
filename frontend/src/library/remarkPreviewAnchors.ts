/**
 * Markdown 标题与锚点转换插件。目录和正文共用稳定标识，处理中文、重复标题与显式锚点。
 * 只遍历语法树节点，代码块中的井号不会被当成真正章节。
 */
import GithubSlugger from "github-slugger";

type Node = {
  type: string;
  value?: string;
  alt?: string | null;
  children?: Node[];
  data?: { hName?: string; hProperties?: Record<string, unknown> };
};

/**
 * 从标题子节点提取用于目录显示的纯文本。
 */
function headingText(node: Node): string {
  if (node.type === "html") return "";
  return node.value ?? node.alt ?? node.children?.map(headingText).join("") ?? "";
}

// 只识别没有事件、样式、href 或内容的空锚点，其余原始 HTML 继续由 skipHtml 过滤。
const attribute = String.raw`(?:id|name)\s*=\s*(?:"([^"<>]+)"|'([^'<>]+)')`;
const emptyAnchor = new RegExp(String.raw`^\s*<a\s+${attribute}\s*>\s*</a\s*>\s*$`, "i");
const openAnchor = new RegExp(String.raw`^\s*<a\s+${attribute}\s*>\s*$`, "i");

/**
 * 为标题与显式锚点建立稳定的原文定位信息。
 */
export default function remarkPreviewAnchors({ prefix }: { prefix: string }) {
  return (tree: Node) => {
    const slugger = new GithubSlugger();
    /**
     * 提取当前语法节点需要的受控属性。
     */
    function properties(id: string) {
      return { id: prefix + id, "data-markdown-anchor": id, tabIndex: -1 };
    }
    /**
     * 递归处理语法树节点，普通代码文字不当作HTML执行。
     */
    function visit(node: Node) {
      if (node.type === "heading") {
        const id = slugger.slug(headingText(node));
        node.data = { ...node.data, hProperties: properties(id) };
      }
      const children = node.children;
      if (!children) return;
      for (let index = 0; index < children.length; index++) {
        const child = children[index];
        if (child.type === "html") {
          let match = emptyAnchor.exec(child.value ?? "");
          // 行内 HTML 会被解析成相邻的起止标签，需要成对验证后才保留锚点。
          if (
            !match &&
            children[index + 1]?.type === "html" &&
            /^\s*<\/a\s*>\s*$/i.test(children[index + 1].value ?? "")
          ) {
            match = openAnchor.exec(child.value ?? "");
            if (match) children.splice(index + 1, 1);
          }
          if (match) {
            children[index] = {
              type: "text",
              value: "",
              data: {
                hName: "span",
                hProperties: {
                  ...properties(match[1] ?? match[2]),
                  className: ["markdownAnchor"],
                },
              },
            };
          }
        }
        visit(children[index]);
      }
    }
    visit(tree);
  };
}
