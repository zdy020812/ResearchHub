import { CodeOutlined, TableOutlined } from "@ant-design/icons";
import type { Post } from "./types";

/**
 * 笔记列表的轻量预览。正文摘要、图片与标记由服务端统一提取，
 * 这里仅渲染普通文本和少量缩略图，避免在列表中加载整篇 Markdown。
 */
export default function CommunityPostPreview({ post, onOpen }: { post: Post; onOpen: () => void }) {
  // 复用详情渲染器的内部地址规则；不把服务端返回的字符串当作 HTML，也不加载外链图片。
  const images = (post.previewImages || [])
    .filter(({ src }) => /^\/api\/community\/images\/[a-f0-9-]{36}$/.test(src))
    .slice(0, 3);
  const remaining = Math.max(0, (post.previewImageCount || 0) - images.length);
  const hasPreview = Boolean(post.excerpt || images.length || post.hasCode || post.hasTable);

  return (
    <button
      type="button"
      className="communityPostPreview"
      onClick={onOpen}
      aria-label={`查看笔记正文：${post.title}`}
    >
      {post.excerpt && <span className="communityExcerpt">{post.excerpt}</span>}
      {images.length > 0 && (
        <span
          className={`communityPreviewImages${images.length === 1 ? " communityPreviewSingle" : ""}`}
        >
          {images.map(({ src, alt }, index) => (
            <span className="communityPreviewImage" key={src}>
              <img src={src} alt={alt} loading="lazy" decoding="async" />
              {/* 图片多于三张时，在最后一张缩略图上显示未展示数量。 */}
              {index === images.length - 1 && remaining > 0 && (
                <span className="communityPreviewMore" aria-label={`另有 ${remaining} 张图片`}>
                  +{remaining}
                </span>
              )}
            </span>
          ))}
        </span>
      )}
      {(post.hasCode || post.hasTable) && (
        <span className="communityPreviewHints">
          {post.hasCode && (
            <span>
              <CodeOutlined /> 包含代码示例
            </span>
          )}
          {post.hasTable && (
            <span>
              <TableOutlined /> 包含数据表格
            </span>
          )}
        </span>
      )}
      {!hasPreview && <span className="communityExcerpt">查看笔记正文</span>}
    </button>
  );
}
