import { Button, Collapse, Space, Typography } from "antd";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import type { Citation } from "./types";
const { Text } = Typography;
// 原文中的 <pos pad> 等记号按文字显示；HTML 仍不执行，代码围栏/行内代码保持原样。
function literalHtml() {
  return (tree: { type: string; children?: unknown[] }) => {
    function walk(node: { type: string; children?: unknown[] }) {
      if (node.type === "html") node.type = "text";
      node.children?.forEach(child => walk(child as typeof node));
    }
    walk(tree);
  };
}
export type RetrievalCoverage = { providedDocuments: number; selectedDocuments: number; providedSections: number; totalSections?: number; providedCharacters: number; systemReply: boolean; complete?: boolean };
export default function AnswerContent({ text, citations, onCitation, coverage }: { text: string; citations: Citation[]; onCitation: (c: Citation) => void; coverage?: RetrievalCoverage }) {
  const markdown = text.replace(/\[(C[0-9]+)\](?!\()/g, (all, code: string) => citations.some(c => c.code === code) ? `[${code}](#citation-${code})` : all);
  return <>
    {coverage && !coverage.systemReply && coverage.providedSections > 0 && <Text className="evidenceCoverage" type="secondary">本次提供 {coverage.providedDocuments}/{coverage.selectedDocuments} 份资料 · {coverage.providedSections}{coverage.totalSections !== undefined ? `/${coverage.totalSections}` : ""} 段原文上下文 · {coverage.providedCharacters.toLocaleString()} 字符{coverage.complete === true ? " · 已覆盖全部索引正文" : coverage.complete === false ? " · 本轮仅使用部分正文" : ""}{coverage.providedDocuments < coverage.selectedDocuments ? " · 部分资料未进入本次证据，请缩小范围后重试" : ""}</Text>}
    <article className="taskResult aiAnswerMarkdown"><ReactMarkdown skipHtml remarkPlugins={[remarkGfm, literalHtml]} components={{ img: ({ alt }) => <span>[图片：{alt || "未命名"}]</span>, a: ({ href, children }) => {
      const code = href?.startsWith("#citation-") ? href.slice(10) : undefined, citation = citations.find(c => c.code === code);
      return citation ? <Button className="citationInline" type="link" size="small" onClick={() => onCitation(citation)} aria-label={`查看引用 ${citation.code}`}>{children}</Button> : <a href={href} target="_blank" rel="noopener noreferrer">{children}</a>;
    } }}>{markdown}</ReactMarkdown></article>
    {citations.length > 0 && <div className="citationSources"><Text type="secondary">引用来源 · 点击定位原文</Text><Space wrap style={{ marginTop: 8 }}>{citations.map(c => <Button size="small" key={c.code} onClick={() => onCitation(c)} title={c.title}>[{c.code}] {c.title.length > 22 ? c.title.slice(0, 22) + "…" : c.title} · {c.page ? `第 ${c.page} 页` : c.section}</Button>)}</Space><Collapse ghost size="small" items={[{ key: "evidence", label: "查看完整页/章节证据", children: citations.map(c => <blockquote key={c.code}><Text strong>[{c.code}] {c.title} · {c.page ? `第 ${c.page} 页` : c.section}</Text><div className="aiAnswerMarkdown"><ReactMarkdown skipHtml remarkPlugins={[remarkGfm, literalHtml]} components={{ img: ({ alt }) => <span>[图片：{alt || "见原文"}]</span>, a: ({ href, children }) => <a href={href} target="_blank" rel="noopener noreferrer">{children}</a> }}>{c.quote}</ReactMarkdown></div></blockquote>) }]} /></div>}
  </>;
}
