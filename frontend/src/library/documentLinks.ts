// 文档内容不能把阅读器导航到应用路由，也不能执行 javascript/data 等协议。
export function externalDocumentHref(value: unknown): string | undefined {
  if (typeof value !== "string" || !value.trim()) return;
  try {
    const url = new URL(
      value,
      value.startsWith("//") ? window.location.href : undefined,
    );
    if (["http:", "https:", "mailto:"].includes(url.protocol)) return url.href;
  } catch {
    // 相对文件路径没有可用的文档库映射，交给界面提示，不导航当前页面。
  }
}
