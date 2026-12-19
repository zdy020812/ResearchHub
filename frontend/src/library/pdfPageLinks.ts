/**
 * PDF 页面链接层。解析链接注释的外部目标、页码或命名目标，并和渲染后的缩放/旋转坐标对应。
 * 内部目标通过阅读器回调定位，外部目标继续经过安全地址检查。
 */
import { AnnotationType, type PDFPageProxy } from "pdfjs-dist";
import { externalDocumentHref } from "./documentLinks";

export type PdfDestination = string | unknown[];
export type PdfPageLink = {
  id: string;
  href?: string;
  destination?: PdfDestination;
  action?: string;
  left: number;
  top: number;
  width: number;
  height: number;
};

/**
 * 生成与当前页面缩放/旋转一致的PDF链接区域。
 */
export async function pageLinks(page: PDFPageProxy, scale: number): Promise<PdfPageLink[]> {
  const viewport = page.getViewport({ scale });
  const annotations = await page.getAnnotations({ intent: "display" });
  const links: PdfPageLink[] = [];
  for (const annotation of annotations) {
    if (annotation.annotationType !== AnnotationType.LINK) continue;
    // 仅采用 PDF.js 解析后的安全 URL；不使用 unsafeUrl，不执行 PDF JavaScript/文件动作。
    const href = externalDocumentHref(annotation.url);
    const destination =
      typeof annotation.dest === "string" || Array.isArray(annotation.dest)
        ? annotation.dest
        : undefined;
    const action = ["FirstPage", "LastPage", "NextPage", "PrevPage"].includes(annotation.action)
      ? annotation.action
      : undefined;
    if (!href && !destination && !action) continue;
    const rectangles: number[][] = [];
    const quad = annotation.quadPoints as ArrayLike<number> | undefined;
    if (quad?.length && quad.length % 8 === 0) {
      // 多行链接逐行覆盖；坐标经 viewport 转换，兼容页面旋转、缩放和非零裁切原点。
      for (let index = 0; index < quad.length; index += 8) {
        const points = [0, 2, 4, 6].map((offset) =>
          viewport.convertToViewportPoint(quad[index + offset], quad[index + offset + 1]),
        );
        rectangles.push([
          Math.min(...points.map((p) => p[0])),
          Math.min(...points.map((p) => p[1])),
          Math.max(...points.map((p) => p[0])),
          Math.max(...points.map((p) => p[1])),
        ]);
      }
    } else if (Array.isArray(annotation.rect) && annotation.rect.length === 4) {
      rectangles.push(viewport.convertToViewportRectangle(annotation.rect));
    }
    rectangles.forEach((rect, index) => {
      if (!rect.every(Number.isFinite)) return;
      const left = Math.max(0, Math.min(rect[0], rect[2]));
      const top = Math.max(0, Math.min(rect[1], rect[3]));
      const right = Math.min(viewport.width, Math.max(rect[0], rect[2]));
      const bottom = Math.min(viewport.height, Math.max(rect[1], rect[3]));
      if (right > left && bottom > top)
        links.push({
          id: `${annotation.id}-${index}`,
          href,
          destination,
          action,
          left,
          top,
          width: right - left,
          height: bottom - top,
        });
    });
  }
  return links;
}
