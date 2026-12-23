"""只绑定回环地址的 AI 内部服务，统一持有 Qdrant 本地文件，支持切换远端 Qdrant。"""
from contextlib import asynccontextmanager
import secrets
from pathlib import Path
from fastapi import FastAPI, Depends, Header, Body
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import BaseModel, Field
from config import environment, ROOT, validate
from rag_core import AiError, VectorStore, parse_sections, chunk_sections, parent_sections
import httpx

VALUES=environment();PREFIX,TOKEN,BACKEND=validate(VALUES)
store=None
@asynccontextmanager
async def lifespan(app):
    global store
    store=VectorStore(path=VALUES.get('QDRANT_PATH',str(ROOT/'.data/qdrant')),url=VALUES.get('QDRANT_URL') or None,namespace=PREFIX)
    yield
    store.close()
async def authorized(x_worker_token:str=Header(default='')):
    if not secrets.compare_digest(x_worker_token,TOKEN):raise AiError('UNAUTHORIZED','内部服务凭据无效')
app=FastAPI(title='ResearchHub AI',docs_url=None,redoc_url=None,openapi_url=None,lifespan=lifespan,dependencies=[Depends(authorized)])
@app.exception_handler(AiError)
async def ai_error(request,error):return JSONResponse(status_code=401 if error.code=='UNAUTHORIZED' else 503 if error.retryable else 400,content={'code':error.code,'message':error.message,'retryable':error.retryable})
@app.exception_handler(RequestValidationError)
async def validation_error(request,error):return JSONResponse(status_code=400,content={'code':'BAD_AI_REQUEST','message':'内部请求格式无效','retryable':False})
class Index(BaseModel):
    taskId:str;runVersion:int;leaseToken:str;document:dict;embedding:dict
class Retrieve(BaseModel):
    question:str=Field(max_length=4000);documents:list[dict]=Field(max_length=10);embedding:dict;analysis:bool=False;history:list[dict]=Field(default_factory=list,max_length=3)
class Cleanup(BaseModel):documentId:int;generation:str
@app.get('/health')
def health():return {'ready':store is not None,'vectorMode':'SERVER' if VALUES.get('QDRANT_URL') else 'LOCAL_PERSISTENT'}
@app.post('/index')
def index(body:Index):
    document=body.document
    try:
        with httpx.Client(timeout=20,follow_redirects=False) as client:
            response=client.get(BACKEND+f"/internal/ai/tasks/{body.taskId}/documents/{document['id']}",headers={'X-Worker-Token':TOKEN,'X-Task-Version':str(body.runVersion),'X-Task-Lease':body.leaseToken})
            if response.status_code!=200:raise AiError('SOURCE_CHANGED','源文档或运行租约不可用')
            if len(response.content)>20*1024*1024:raise AiError('DOCUMENT_FILE_LIMIT','原文件超过 20 MB，请拆分后重试')
            source=parse_sections(response.content,document['format']);sections=parent_sections(source,document,body.embedding);chunks=chunk_sections(sections,document,body.embedding)
            store.index(document,chunks,body.embedding,sections)
            return {'chunks':chunks,'sections':[{k:v for k,v in s.items() if k!='children'} for s in sections],'markdownVersion':3 if document['format']=='MARKDOWN' else None,'sourceCharacters':sum(len(s['text']) for s in source),'sourceSections':len(source),'sourceComplete':document['format']=='MARKDOWN'}
    except AiError:raise
    except Exception:raise AiError('AI_SERVICE_UNAVAILABLE','文档解析或向量索引暂不可用',True) from None
@app.post('/retrieve')
def retrieve(body:Retrieve):
    try:return store.retrieve_with_coverage(body.question,body.documents,body.embedding,body.analysis,body.history)
    except AiError:raise
    except Exception:raise AiError('AI_SERVICE_UNAVAILABLE','向量检索暂不可用',True) from None
@app.post('/cleanup')
def cleanup(body:Cleanup):store.cleanup(body.documentId,body.generation);return {'ok':True}

# 会议音频仅通过受 Worker 凭据保护的回环服务转写，汇总使用业务服务提供的当前模型配置。
class MeetingSummary(BaseModel):
    model: dict
    transcript: list[dict]
    startedMs: int
    failedChunks: int = 0

@app.post('/meeting/transcribe')
def meeting_transcribe(trimStartMs: int, trimEndMs: int,
                       audio: bytes = Body(media_type='application/octet-stream')):
    from meeting_work import transcribe
    return transcribe(audio, trimStartMs, trimEndMs)

@app.post('/meeting/summarize')
def meeting_summarize(body: MeetingSummary):
    from meeting_work import summarize
    return summarize(body.model, body.transcript, body.startedMs, body.failedChunks)
