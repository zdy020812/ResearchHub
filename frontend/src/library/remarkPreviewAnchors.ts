import GithubSlugger from "github-slugger";

type Node = {
  type: string;
  value?: string;
  alt?: string | null;
  children?: Node[];
  data?: { hName?: string; hProperties?: Record<string, unknown> };
};

function headingText(node: Node): string {
  if (node.type === "html") return "";
  return (
    node.value ?? node.alt ?? node.children?.map(headingText).join("") ?? ""
  );
}

// 只识别没有事件、样式、href 或内容的空锚点，其余原始 HTML 继续由 skipHtml 过滤。
const attribute = String.raw`(?:id|name)\s*=\s*(?:"([^"<>]+)"|'([^'<>]+)')`;
const emptyAnchor = new RegExp(
  String.raw`^\s*<a\s+${attribute}\s*>\s*</a\s*>\s*$`,
  "i",
);
const openAnchor = new RegExp(String.raw`^\s*<a\s+${attribute}\s*>\s*$`, "i");

export default function remarkPreviewAnchors({ prefix }: { prefix: string }) {
  return (tree: Node) => {
    const slugger = new GithubSlugger();
    function properties(id: string) {
      return { id: prefix + id, "data-markdown-anchor": id, tabIndex: -1 };
    }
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
