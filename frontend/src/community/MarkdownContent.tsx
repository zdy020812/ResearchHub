/**
 * 社区共用的 Markdown 渲染组件，编辑预览、成员详情和管理员预览使用同一规则。
 * 只允许受控社区图片地址；HTML图片通过窄范围转换读取宽度，高度保持比例，其他原始HTML仍过滤。
 */
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import remarkCommunityImages, { communityImageWidth } from "./markdownImages";

/**
 * 渲染MarkdownContent组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function MarkdownContent({ body }: { body: string }) {
  return (
    <div className="communityMarkdown">
      <ReactMarkdown
        remarkPlugins={[remarkGfm, remarkCommunityImages]}
        skipHtml
        components={{
          img: ({ src, alt, width }) =>
            src && /^\/api\/community\/images\/[a-f0-9-]{36}$/.test(src) ? (
              <img
                src={src}
                alt={alt || "笔记图片"}
                loading="lazy"
                style={{
                  width: communityImageWidth(width),
                  maxWidth: "100%",
                  height: "auto",
                  objectFit: "contain",
                }}
              />
            ) : (
              <span className="communityImagePlaceholder">
                [外部图片：{alt || "请上传图片后插入"}]
              </span>
            ),
          a: ({ href, children }) =>
            href && /^https?:\/\//.test(href) ? (
              <a href={href} target="_blank" rel="noopener noreferrer">
                {children}
              </a>
            ) : (
              <span>{children}</span>
            ),
        }}
      >
        {body}
      </ReactMarkdown>
    </div>
  );
}
