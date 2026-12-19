/**
 * 原文外链地址规则。验证可打开的 HTTP(S) 地址，阻止把任意协议直接交给浏览器。
 * 链接显示与跳转分开，读者点击后再打开目标。
 */
// 文档内容不能把阅读器导航到应用路由，也不能执行 javascript/data 等协议。
/**
 * 过滤原文外链协议，只返回允许打开的地址。
 */
export function externalDocumentHref(value: unknown): string | undefined {
  if (typeof value !== "string" || !value.trim()) return;
  try {
    const url = new URL(value, value.startsWith("//") ? window.location.href : undefined);
    if (["http:", "https:", "mailto:"].includes(url.protocol)) return url.href;
  } catch {
    // 相对文件路径没有可用的文档库映射，交给界面提示，不导航当前页面。
  }
}
