"""本地 Docling 版面/表格解析。只读取传入的文件字节，不启用云 OCR 或远程模型。"""
from functools import lru_cache
from io import BytesIO
from pathlib import Path
import hashlib
import json
import os
import re
import threading
from config import ROOT

PARSER_VERSION='docling-2.156.0-accurate-noocr-v2'
_lock=threading.Lock()

@lru_cache(maxsize=1)
def converter():
    from docling.datamodel.base_models import InputFormat
    from docling.datamodel.pipeline_options import PdfPipelineOptions,TableFormerMode
    from docling.datamodel.accelerator_options import AcceleratorOptions,AcceleratorDevice
    from docling.datamodel.settings import settings
    from docling.document_converter import DocumentConverter,PdfFormatOption
    settings.cache_dir=ROOT/'.data/models/docling'
    opts=PdfPipelineOptions(do_ocr=False,do_table_structure=True,enable_remote_services=False,document_timeout=300)
    opts.accelerator_options=AcceleratorOptions(num_threads=2,device=AcceleratorDevice.CPU)
    opts.table_structure_options.mode=TableFormerMode.ACCURATE
    opts.heading_hierarchy_options.enabled=True
    return DocumentConverter(format_options={InputFormat.PDF:PdfFormatOption(pipeline_options=opts)})

def pdf_sections(content):
    from docling.datamodel.base_models import DocumentStream
    from docling_core.types.doc import DocItemLabel,ContentLayer
    cache=ROOT/'.data/parsed';cache.mkdir(parents=True,exist_ok=True,mode=0o700)
    digest=hashlib.sha256(content).hexdigest();path=cache/(PARSER_VERSION+'-'+digest+'.json')
    with _lock:
        if path.exists():return json.loads(path.read_text())
        result=converter().convert(DocumentStream(name='document.pdf',stream=BytesIO(content)))
        if str(result.status).split('.')[-1].lower()!='success':raise ValueError('PDF structured conversion was incomplete')
        sections=[]
        for page in sorted(result.document.pages):
            # 按真实页码导出，保留表格行列、标题、图注与页眉；不调用外部图片/公式识别。
            text=result.document.export_to_markdown(page_no=page,labels=set(DocItemLabel),included_content_layers=set(ContentLayer)).strip()
            lines=[]
            for line in text.splitlines():
                if line.startswith('|'):
                    cells=[cell.strip() for cell in line.split('|')]
                    cells=[re.sub(r'^:?-{3,}:?$', '---',cell) for cell in cells]
                    values=[cell for cell in cells[1:-1] if cell]
                    if len(values)>1 and len(set(values))==1 and values[0]!='---':cells=[cells[0],values[0]]+['']*(len(cells)-2)
                    line='|'.join(cells)
                lines.append(line)
            text='\n'.join(lines).strip()
            if text:sections.append({'page':page,'section':f'第 {page} 页','anchor':'','text':text})
        temporary=path.with_suffix('.tmp');temporary.write_text(json.dumps(sections,ensure_ascii=False));temporary.chmod(0o600);temporary.replace(path)
        return sections
