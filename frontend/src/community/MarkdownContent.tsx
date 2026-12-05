import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import remarkCommunityImages,{communityImageWidth} from "./markdownImages";

export default function MarkdownContent({body}:{body:string}){
  return <div className="communityMarkdown"><ReactMarkdown remarkPlugins={[remarkGfm,remarkCommunityImages]} skipHtml components={{
    img:({src,alt,width})=>src&&/^\/api\/community\/images\/[a-f0-9-]{36}$/.test(src)?<img src={src} alt={alt||"笔记图片"} loading="lazy" style={{width:communityImageWidth(width),maxWidth:"100%",height:"auto",objectFit:"contain"}}/>:<span className="communityImagePlaceholder">[外部图片：{alt||"请上传图片后插入"}]</span>,
    a:({href,children})=>href&&/^https?:\/\//.test(href)?<a href={href} target="_blank" rel="noopener noreferrer">{children}</a>:<span>{children}</span>,
  }}>{body}</ReactMarkdown></div>;
}
