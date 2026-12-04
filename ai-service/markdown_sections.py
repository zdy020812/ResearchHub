"""Markdown 原文、标题层级和正文的无损切分；检索命中保留所属上下文。"""
import re
from markdown_it import MarkdownIt

_empty_anchor=re.compile(r'''^\s*<a\s+(?:id|name)\s*=\s*(?:"[^"<>]+"|'[^'<>]+')\s*>\s*</a\s*>\s*$''',re.I)

def parse_markdown(text,slug):
    lines=text.splitlines(keepends=True);tokens=MarkdownIt('commonmark').parse(text);headings=[]
    for i,token in enumerate(tokens):
        if token.type!='heading_open' or token.map is None:continue
        inline=tokens[i+1]
        title=''.join(t.content for t in inline.children or [] if t.type in ('text','code_inline','image')).strip()
        start,end=token.map
        # 原文显式空锚点跟随其后标题，不能挂到上一章节末尾。
        boundary=start;j=start-1
        while j>=0 and not lines[j].strip():j-=1
        if j>=0 and _empty_anchor.fullmatch(lines[j]):boundary=j
        headings.append({'start':boundary,'headingStart':start,'end':end,'title':title,'level':int(token.tag[1:])})
    sections=[];counts={};path=[]
    if not headings or headings[0]['start']>0:
        end=headings[0]['start'] if headings else len(lines);preamble=''.join(lines[:end])
        if preamble.strip():sections.append({'page':None,'section':'正文','anchor':'','text':preamble,'level':0,'path':[],'bodyCharacters':len(preamble.strip()),'structureOnly':False})
    for i,heading in enumerate(headings):
        level=heading['level'];title=heading['title'];base=slug(title);index=counts.get(base,0);counts[base]=index+1
        while path and path[-1]['level']>=level:path.pop()
        path.append({'level':level,'title':title})
        end=headings[i+1]['start'] if i+1<len(headings) else len(lines)
        source=''.join(lines[heading['start']:end]);body=''.join(lines[heading['end']:end])
        body='\n'.join(line for line in body.splitlines() if not _empty_anchor.fullmatch(line))
        body=re.sub(r'<!--.*?-->','',body,flags=re.S).strip()
        toc=title.strip().lower() in ('目录','目錄','toc','table of contents') and all(re.match(r'^\s*(?:[-*+] |\d+[.)] )?\[.*\]\(#.*\)\s*$',line) for line in body.splitlines() if line.strip())
        sections.append({'page':None,'section':title[:240],'anchor':base+('-'+str(index) if index else ''),'text':source,'level':level,'path':list(path),'bodyCharacters':0 if toc else len(body),'structureOnly':toc or not body})
    return sections

def markdown_contexts(sections,target=5000):
    """相邻题目按所属章节组为阅读上下文，标题与原始段落均保留。

    子节点仍单独检索并保留自己的跳转锚点；标题不再成为孤立的生成证据。
    """
    contexts=[];group=[];size=0
    def flush():
        nonlocal group,size
        if not group:return
        first=group[0];ancestors=first.get('path',[])[:-1]
        prefix='\n'.join('#'*item['level']+' '+item['title'] for item in ancestors)
        body=''.join(item['text'] for item in group)
        contexts.append({**first,'text':(prefix+'\n\n' if prefix else '')+body,'children':group,'bodyCharacters':sum(item.get('bodyCharacters',0) for item in group),'structureOnly':all(item.get('structureOnly',False) for item in group)})
        group=[];size=0
    for section in sections:
        # 同级大节（如公司/面试轮次）不相互串接；小标题和其相邻正文一起保留。
        boundary=section.get('level',4)<=3 and group and any(item.get('bodyCharacters',0)>0 for item in group)
        if group and (boundary or size+len(section['text'])>target):flush()
        group.append(section);size+=len(section['text'])
    flush();return contexts
