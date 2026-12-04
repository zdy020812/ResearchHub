"""真实解析/向量检索。Qdrant 只返回候选 ID，正文证据须再经 Java 权限/版本校验。"""
from contextlib import contextmanager
from functools import lru_cache
from pathlib import Path
import hashlib
import ipaddress
import json
import math
import os
import re
import socket
import threading
import unicodedata
import uuid
from urllib.parse import urlparse
import httpx
import pymupdf
from qdrant_client import QdrantClient, models
from config import ROOT, environment

LOCAL_MODELS={'BAAI/bge-small-zh-v1.5','BAAI/bge-small-en-v1.5','sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2'}
class AiError(Exception):
    def __init__(self,code,message,retryable=False):self.code=code;self.message=message;self.retryable=retryable


def public_url(url,allow_test=False):
    try:
        parsed=urlparse(url)
        if not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment:raise ValueError()
        if allow_test and parsed.scheme=='http' and parsed.hostname in ('127.0.0.1','localhost'):return url.rstrip('/')
        if parsed.scheme!='https' or parsed.port not in (None,443):raise ValueError()
        for item in socket.getaddrinfo(parsed.hostname,443):
            if not ipaddress.ip_address(item[4][0]).is_global:raise ValueError()
        return url.rstrip('/')
    except Exception:raise AiError('BAD_MODEL_URL','模型地址不符合公开 HTTPS 要求') from None

@lru_cache(maxsize=3)
def local_model(name):
    if name not in LOCAL_MODELS:raise AiError('EMBEDDING_CHANGED','不支持此本地 Embedding 模型')
    from fastembed import TextEmbedding
    cache=environment().get('EMBEDDING_CACHE',str(ROOT/'.data/models'))
    return TextEmbedding(name,cache_dir=cache,threads=2)


def embed(config,texts,query=False):
    if config['provider']=='LOCAL':
        model=local_model(config['model']);function=model.query_embed if query else model.embed
        return [vector.tolist() for vector in function(texts,batch_size=16)]
    url=public_url(config['baseUrl'],environment().get('AI_ALLOW_TEST_MODELS')=='1')
    try:
        response=httpx.post(url+'/embeddings',headers={'Authorization':'Bearer '+config['apiKey']},json={'model':config['model'],'input':texts},timeout=45,follow_redirects=False)
        if response.status_code in (401,403):raise AiError('MODEL_AUTH_FAILED','Embedding 凭据不可用')
        if response.status_code==429:raise AiError('MODEL_RATE_LIMIT','Embedding 服务繁忙，请稍后重试',True)
        if response.status_code!=200:raise AiError('MODEL_UPSTREAM_FAILED','Embedding 服务未正常返回',response.status_code>=500)
        data=sorted(response.json()['data'],key=lambda row:row['index']);vectors=[item['embedding'] for item in data]
        if len(vectors)!=len(texts) or not vectors or not 1<=len(vectors[0])<=4096:raise ValueError()
        size=len(vectors[0])
        if any(len(v)!=size or any(not isinstance(x,(int,float)) or not math.isfinite(x) for x in v) for v in vectors):raise ValueError()
        return vectors
    except AiError:raise
    except Exception:raise AiError('AI_SERVICE_UNAVAILABLE','Embedding 请求失败',True) from None


def slug(text):
    text=re.sub(r'!?\[([^\]]*)\]\([^)]*\)',r'\1',text)
    text=re.sub(r'[`*_~]','',text).lower().strip()
    return ''.join(c for c in text if c in '-_ ' or unicodedata.category(c)[0] in 'LN').replace(' ','-')


def parse_sections(content,format):
    if format=='PDF':
        try:
            with pymupdf.open(stream=content,filetype='pdf') as pdf:
                if pdf.is_encrypted:raise AiError('PDF_ENCRYPTED','PDF 已加密，请先提供可读取的文档')
                if len(pdf)>500:raise AiError('DOCUMENT_PAGE_LIMIT','PDF 超过 500 页，请拆分后重试')
                native={i+1:page.get_text(sort=True).strip() for i,page in enumerate(pdf)}
                if sum(len(text) for text in native.values())<15:raise AiError('PDF_NO_TEXT','未提取到足够文本，可能是扫描件；当前未启用 OCR')
            from structured_pdf import pdf_sections
            sections=pdf_sections(content)
            # 版面识别可能把只有一行的页判作页眉而省略；保留原始页码与文字，不能静默漏页。
            covered={section['page'] for section in sections}
            sections=sorted(sections+[{'page':page,'section':f'第 {page} 页（文本提取）','anchor':'','text':text} for page,text in native.items() if text and page not in covered],key=lambda s:s['page'])
        except AiError:raise
        except Exception:raise AiError('PDF_PARSE_FAILED','PDF 解析失败') from None
    else:
        try:text=content.decode('utf-8-sig')
        except UnicodeDecodeError:raise AiError('PDF_PARSE_FAILED','Markdown 不是 UTF-8 编码') from None
        from markdown_sections import parse_markdown
        sections=parse_markdown(text,slug)
        if re.sub(r'\s+','',''.join(section['text'] for section in sections))!=re.sub(r'\s+','',text):
            raise AiError('MARKDOWN_PARSE_FAILED','Markdown 正文完整性校验失败，未发布索引')
    total=sum(len(s['text']) for s in sections)
    if total>350000:raise AiError('DOCUMENT_TEXT_LIMIT','正文超过 35 万字符，请拆分文档后重试')
    if total<15:raise AiError('PDF_NO_TEXT','未提取到足够文本，可能是扫描件；本阶段不包含 OCR')
    return [s for s in sections if s['text'].strip()]


def _sentence_splitter(config,limit=420,overlap=80):
    from llama_index.core.node_parser import SentenceSplitter
    if config['provider']=='LOCAL':
        from tokenizers import Tokenizer
        tokenizer=Tokenizer.from_str(local_model(config['model']).model.tokenizer.to_str());tokenizer.no_truncation();tokenizer.no_padding()
        encode=lambda text:tokenizer.encode(text,add_special_tokens=False).ids
    else:
        import tiktoken
        encode=tiktoken.get_encoding('cl100k_base').encode
    return SentenceSplitter(chunk_size=limit,chunk_overlap=overlap,tokenizer=encode)


def parent_sections(sections,document,config):
    if any('level' in section for section in sections):
        from markdown_sections import markdown_contexts
        sections=markdown_contexts(sections)
    parents=[];splitter=None
    for section in sections:
        texts=[section['text']]
        if len(section['text'].encode('utf-16-le'))>32000:
            splitter=splitter or _sentence_splitter(config,1800,0);texts=splitter.split_text(section['text'])
        for text in texts:
            # 大段未知词另按字符拆分，避免一个 UNK 跨越整份 Markdown。
            for start in range(0,len(text),12000):
                piece=text[start:start+12000].strip()
                if piece:
                    ordinal=len(parents);parent=str(uuid.uuid5(uuid.NAMESPACE_URL,f"researchhub:parent:{document['id']}:{document['generation']}:{ordinal}"))
                    value={**section,'id':parent,'text':piece,'ordinal':ordinal}
                    # 特大单节拆分后不能把原节的全部子节点重复关联到每一个父级。
                    if len(texts)>1 or len(text)>12000:value.pop('children',None)
                    parents.append(value)
    if len(parents)>500:raise AiError('DOCUMENT_CHUNK_LIMIT','父级上下文超过当前处理上限，请拆分后重试')
    return parents


def _bounded_pieces(text,tokenizer,limit):
    def offsets(value):
        return tokenizer.encode(value,add_special_tokens=False).offsets if tokenizer else [m.span() for m in re.finditer(r'[\u3400-\u9fff]|[A-Za-z0-9]+|[^\s]',value)]
    cursor=0
    while cursor<len(text):
        window=text[cursor:cursor+3000]
        if len(window.encode('utf-16-le'))>6000:
            units=0;count=0
            for char in window:
                units+=2 if ord(char)>0xffff else 1
                if units>3000:break
                count+=1
            window=window[:count]
        tokens=offsets(window)
        if not tokens:cursor+=len(window);continue
        end=tokens[limit-1][1] if len(tokens)>limit else len(window)
        raw=window[:end];tokens=offsets(raw)
        while len(tokens)>limit:
            end=min(len(raw)-1,tokens[limit-1][1]);raw=raw[:end];tokens=offsets(raw)
        if raw.strip():yield raw.strip()
        if cursor+end>=len(text):break
        overlap=tokens[-80][0] if len(tokens)>80 else end
        cursor+=max(1,overlap,end-800)


def chunk_sections(sections,document,config):
    tokenizer=None
    if config['provider']=='LOCAL':
        from tokenizers import Tokenizer
        tokenizer=Tokenizer.from_str(local_model(config['model']).model.tokenizer.to_str());tokenizer.no_truncation();tokenizer.no_padding()
    splitter=_sentence_splitter(config,420 if tokenizer else 600,80);chunks=[]
    for ordinal,section in enumerate(sections):
        parent=section.get('id') or str(uuid.uuid5(uuid.NAMESPACE_URL,f"researchhub:parent:{document['id']}:{document['generation']}:{ordinal}"))
        for child in section.get('children',[section]):
            for semantic in splitter.split_text(child['text']):
                for piece in _bounded_pieces(semantic,tokenizer,420 if tokenizer else 600):
                    index=len(chunks);id=str(uuid.uuid5(uuid.NAMESPACE_URL,f"researchhub:{document['id']}:{document['generation']}:{index}"))
                    prefix=child['section']+'\n'+' > '.join(item['title'] for item in child.get('path',[])[:-1])
                    prefix+='\n'+next((line for line in child['text'].splitlines() if line.startswith('|')),'')
                    if tokenizer:
                        while len(tokenizer.encode(prefix,add_special_tokens=False).ids)>60:prefix=prefix[:max(0,len(prefix)*3//4)]
                    else:prefix=prefix[:180]
                    chunks.append({'id':id,'parentId':parent,'parentOrdinal':section.get('ordinal',ordinal),'embeddingText':prefix+'\n'+piece,'text':piece,'page':child['page'],'section':child['section'],'anchor':child['anchor']})
                    if len(chunks)>400:raise AiError('DOCUMENT_CHUNK_LIMIT','分块超过 400，请拆分文档后重试')
    return chunks

@lru_cache(maxsize=1)
def sparse_model():
    from fastembed import SparseTextEmbedding
    return SparseTextEmbedding('Qdrant/bm25',cache_dir=environment().get('EMBEDDING_CACHE',str(ROOT/'.data/models')))


def retrieval_queries(question,history=None):
    # 中英跨语言检索：保留用户的专名、数值，补充论文常用英语术语；不额外调用外部模型。
    terms=[]
    for words,english in [(['方法','机制','算法','原理'],'method approach mechanism algorithm'),(['实验','性能','指标','准确率','成绩'],'experiment results accuracy benchmark'),(['数据集','评测'],'dataset evaluation benchmark'),(['效率','加速','耗时'],'efficiency speedup latency inference'),(['训练','微调'],'training supervision fine tuning'),(['作者','机构'],'authors affiliations'),(['优势','局限','不足'],'advantages limitations discussion')]:
        if any(word in question for word in words):terms.append(english)
    combined=question
    if history and any(word in question for word in ['它','上文','上述','上一','这个方法','这个模型']):combined+=' '+history[-1]['question'][:500]
    return list(dict.fromkeys([combined[:1600],(combined+' '+' '.join(terms))[:2000]]))


def is_overview(question,analysis=False):
    return analysis or bool(re.search(r'介绍|总结|综述|概述|比较|对比|区别|差异|联系|讲(?:了|的|些|什么)|主要内容|什么内容|说了什么|内容大意|overview|summari[sz]e|compare|what\s+(?:is|are|does)\b.*\b(?:about|cover)',question,re.I))


class VectorStore:
    def __init__(self,path=None,url=None,namespace='researchhub:'):
        self.client=QdrantClient(url=url,api_key=environment().get('QDRANT_API_KEY') or None) if url else QdrantClient(path=path or str(ROOT/'.data/qdrant'))
        self.namespace=hashlib.sha256(namespace.encode()).hexdigest()[:10];self.lock=threading.RLock()
    def collection(self,config):return 'rh_'+self.namespace+'_'+config['fingerprint'][:20]+'_v2'
    def index(self,document,chunks,config,sections=None):
        texts=[c.get('embeddingText',c['text']) for c in chunks];vectors=embed(config,texts);sparse=list(sparse_model().embed(texts));name=self.collection(config)
        parents={s['id']:s for s in sections or []}
        with self.lock:
            if not self.client.collection_exists(name):self.client.create_collection(name,vectors_config={'dense':models.VectorParams(size=len(vectors[0]),distance=models.Distance.COSINE)},sparse_vectors_config={'lexical':models.SparseVectorParams(modifier=models.Modifier.IDF)})
            points=[]
            for i,(c,vector,lexical) in enumerate(zip(chunks,vectors,sparse)):
                parent=c.get('parentId',c['id']);source=parents.get(parent,{})
                payload={'documentId':document['id'],'revision':document['revision'],'generation':document['generation'],'ownerId':document['ownerId'],'visibility':document['visibility'],'parentId':parent,'parentOrdinal':c.get('parentOrdinal',i),'chunkOrdinal':i,'page':c.get('page'),'heading':c.get('section',''),'parentBytes':len(source.get('text',c['text']).encode()),'bodyCharacters':source.get('bodyCharacters',len(source.get('text',c['text']))),'format':document.get('format','PDF')}
                points.append(models.PointStruct(id=c['id'],vector={'dense':vector,'lexical':models.SparseVector(indices=lexical.indices.tolist(),values=lexical.values.tolist())},payload=payload))
            self.client.upsert(name,points,wait=True)
    def retrieve(self,question,documents,config,analysis=False):
        return self.retrieve_with_coverage(question,documents,config,analysis)['candidates']
    def retrieve_with_coverage(self,question,documents,config,analysis=False,history=None):
        queries=retrieval_queries(question,history);vectors=embed(config,queries,query=True);sparse=list(sparse_model().query_embed(queries));name=self.collection(config);overview=is_overview(question,analysis)
        with self.lock:
            if not self.client.collection_exists(name):return {'candidates':[],'coverage':[],'mode':'hybrid'}
            coverage=[];by_document=[];cap=max(1,48//max(1,len(documents)))
            for doc in documents:
                filt=models.Filter(must=[models.FieldCondition(key=k,match=models.MatchValue(value=doc[value])) for k,value in [('documentId','id'),('revision','revision'),('generation','generation'),('ownerId','ownerId'),('visibility','visibility')]])
                # Qdrant 原生 RRF 融合稠密语义和 BM25；每一条 prefetch 都先加权限/版本过滤。
                prefetch=[]
                for vector,lexical in zip(vectors,sparse):
                    prefetch.extend([models.Prefetch(query=vector,using='dense',filter=filt,limit=24,score_threshold=.18),models.Prefetch(query=models.SparseVector(indices=lexical.indices.tolist(),values=lexical.values.tolist()),using='lexical',filter=filt,limit=24)])
                hits=self.client.query_points(name,prefetch=prefetch,query=models.FusionQuery(fusion=models.Fusion.RRF),query_filter=filt,limit=32,with_payload=True).points
                all_points=[];offset=None
                while True:
                    batch,offset=self.client.scroll(name,scroll_filter=filt,offset=offset,limit=256,with_payload=True,with_vectors=False);all_points.extend(batch)
                    if offset is None:break
                parents={}
                for point in sorted(all_points,key=lambda p:(p.payload.get('parentOrdinal',0),p.payload.get('chunkOrdinal',0))):parents.setdefault(point.payload['parentId'],point)
                coverage.append({'documentId':doc['id'],'totalSections':len(parents)})
                selected={};budget=int(environment().get('AI_CONTEXT_MAX_BYTES','196608'))*85//100//max(1,len(documents))
                fits=len(parents)<=cap and sum(p.payload.get('parentBytes',0) for p in parents.values())<=budget
                if fits:
                    # 所选资料全文容得下时直接提供全文；细问保留相关上下文在前，随后补全其余原文。
                    if not overview:
                        for hit in hits:selected.setdefault(hit.payload['parentId'],hit)
                    selected.update({key:point for key,point in parents.items() if key not in selected})
                else:
                    for hit in hits:selected.setdefault(hit.payload['parentId'],hit)
                    if overview:
                        # 长文综述加入头部和分散页，避免同一局部高分段落占满所有证据。
                        spread=list(parents.values())
                        additions=[spread[round(i*(len(spread)-1)/max(1,min(cap,8)-1))] for i in range(min(cap,8))] if spread else []
                        selected={p.payload['parentId']:p for p in additions}|selected
                    if doc.get('format')=='MARKDOWN':
                        # 只含题目/目录的上下文保留在索引里，但不能挤掉真正的回答正文。
                        selected=dict(sorted(selected.items(),key=lambda item:item[1].payload.get('bodyCharacters',1)<=0))
                group=[];used=0
                for point in selected.values():
                    size=point.payload.get('parentBytes',0)
                    if len(group)>=cap:break
                    if used+size>budget:continue
                    group.append({'id':str(point.id),'score':float(getattr(point,'score',0.0))});used+=size
                by_document.append(group)
            # 轮流取各文档，确保多文档比较不会被一篇论文占满上下文。
            candidates=[]
            for i in range(max((len(group) for group in by_document),default=0)):
                for group in by_document:
                    if i<len(group):candidates.append(group[i])
            return {'candidates':candidates[:48],'coverage':coverage,'mode':'overview' if overview else 'hybrid'}
    def cleanup(self,document_id,generation):
        with self.lock:
            for collection in self.client.get_collections().collections:
                if not collection.name.startswith('rh_'+self.namespace+'_'):continue
                self.client.delete(collection.name,points_selector=models.FilterSelector(filter=models.Filter(must=[models.FieldCondition(key='documentId',match=models.MatchValue(value=document_id)),models.FieldCondition(key='generation',match=models.MatchValue(value=generation))])),wait=True)
    def close(self):self.client.close()
