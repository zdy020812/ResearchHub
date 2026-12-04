"""本机已有索引的目标页检索复验；不调用 LLM、不修改资料或任务。

题目/人工目标页从报告 JSON 读取；只使用明确列出的文档，可用 --document-map 映射至自有同版本 PDF。
AI 内部服务必须在线，MySQL 与内部服务凭据从本机忽略的 .env 读取，禁止输出。
"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys
import time

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'ai-service'))
from config import ROOT,environment
import httpx

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--cases',type=Path,default=ROOT/'docs/RAG_QUALITY_RESULTS.json')
    parser.add_argument('--document-map',default='{}',help='原报告 documentId 到本机同版文档 ID 的 JSON 映射')
    parser.add_argument('--output',type=Path,default=ROOT/'.run/rag-quality-retrieval-results.json')
    args=parser.parse_args();mapping=json.loads(args.document_map);cases=json.loads(args.cases.read_text())['cases'];values=environment()
    def sql(query):
        return subprocess.check_output([values.get('MYSQL_CLI','/usr/local/mysql/bin/mysql'),'-h',values['MYSQL_HOST'],'-P',values['MYSQL_PORT'],'-u',values['MYSQL_USERNAME'],'-N','researchhub','-e',query],env={**os.environ,'MYSQL_PWD':values['MYSQL_PASSWORD']},text=True)
    documents={}
    for case in cases:
        id=int(mapping.get(str(case['documentId']),case['documentId']))
        if id not in documents:
            raw=sql(f"SELECT JSON_OBJECT('id',d.id,'ownerId',d.owner_id,'visibility',d.visibility,'revision',i.revision,'generation',i.generation,'embedding',i.embedding_json) FROM document d JOIN document_index i ON i.document_id=d.id WHERE d.id={id} AND d.status='ACTIVE' AND i.state='READY'")
            if not raw.strip():raise RuntimeError(f'文档 {id} 没有当前可用索引，请先在本人账号建立索引')
            documents[id]=json.loads(raw)
            if documents[id]['embedding'].get('pipelineVersion')!=2:raise RuntimeError(f'文档 {id} 需要新版索引')
    results=[]
    for case in cases:
        id=int(mapping.get(str(case['documentId']),case['documentId']));doc=documents[id];started=time.monotonic()
        response=httpx.post(values.get('AI_SERVICE_URL','http://127.0.0.1:18100')+'/retrieve',headers={'X-Worker-Token':values['AI_WORKER_TOKEN']},json={'question':case['question'],'documents':[{k:v for k,v in doc.items() if k!='embedding'}],'embedding':doc['embedding'],'analysis':False},timeout=60)
        response.raise_for_status();ids=[c['id'] for c in response.json()['candidates']]
        # 服务只返回 ID；重新读取 SQL 当前版本，与候选原始顺序一一对应，不能用 IN 查询返回顺序冒充排名。
        for chunk in ids:__import__('uuid').UUID(chunk)
        raw=sql("SELECT JSON_OBJECT('id',id,'page',page) FROM document_chunk WHERE document_id="+str(id)+" AND id IN ("+','.join("'"+chunk+"'" for chunk in ids)+")") if ids else ''
        page_by_id={row['id']:row['page'] for row in map(json.loads,raw.splitlines())};pages=[page_by_id[c] for c in ids if c in page_by_id];expected=case['expectedPages']
        results.append({'documentId':id,'question':case['question'],'expectedPages':expected,'retrievedPages':pages,'hitAt3':bool(set(expected)&set(pages[:3])),'hitAt8':bool(set(expected)&set(pages[:8])),'seconds':round(time.monotonic()-started,3)})
    report={'pipelineVersion':2,'evaluationType':'development-set target-page retrieval; not answer-quality evaluation','questions':len(results),'hitAt3':sum(row['hitAt3'] for row in results),'hitAt8':sum(row['hitAt8'] for row in results),'neuralReranker':False,'cases':results}
    args.output.parent.mkdir(parents=True,exist_ok=True);args.output.write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n');print(json.dumps({k:v for k,v in report.items() if k!='cases'},ensure_ascii=False))

if __name__=='__main__':main()
