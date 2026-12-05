#!/usr/bin/env python3
"""Create ONLY the three requested local demo accounts; publish via existing user APIs.

Run with ai-service/.venv/bin/python scripts/seed-community-demo.py --apply.
Repeat runs reuse post keys, images, comments and normal idempotent relationships.
No mail is sent; existing non-demo accounts are never overwritten.
"""
import argparse
from collections import Counter
import hashlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
from urllib.parse import urlparse
import httpx
from PIL import Image,ImageDraw,ImageFont

sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'ai-service'))
from config import ROOT,environment
from community_demo_content import NOTES

V=environment()
NS=V.get('REDIS_PREFIX','researchhub:')
MARKER='community-demo-v1'
PEOPLE=[dict(email=f'test{i}@qq.com',password=f'test{i}',name=name) for i,name in enumerate(['林序（测试）','周予（测试）','沈禾（测试）'],1)]

def quoted(value):
    return "CONVERT(X'"+str(value).encode().hex()+"' USING utf8mb4)"

def sql(query):
    return subprocess.check_output(['/usr/local/mysql/bin/mysql','--default-character-set=utf8mb4','-h',V['MYSQL_HOST'],'-P',V['MYSQL_PORT'],'-u',V['MYSQL_USERNAME'],'-N','researchhub','-e',"SET time_zone='+00:00'; "+query],env={**os.environ,'MYSQL_PWD':V['MYSQL_PASSWORD']},text=True).strip()

def rows(query):
    return [json.loads(line) for line in sql(query).splitlines() if line]

def ensure_account(person):
    found=rows(f"SELECT JSON_OBJECT('id',id,'name',nickname,'role',role,'status',status) FROM app_user WHERE email={quoted(person['email'])}")
    if found:
        current=found[0]
        owned=sql(f"SELECT COUNT(*) FROM audit_log WHERE target_user_id={int(current['id'])} AND action='DEMO_ACCOUNT_CREATE' AND request_id={quoted(MARKER)}")=='1'
        if not owned or current['role']!=0 or current['status']!=1:
            raise RuntimeError('Requested email already exists as a non-demo or disabled account; nothing overwritten: '+person['email'])
        return int(current['id']),False
    # These user-requested five-character passwords are fixture credentials only.
    # Provision BCrypt directly; do not weaken the normal password-setting policy.
    encoded=subprocess.check_output(['/usr/sbin/htpasswd','-n','-i','-B','-C','12','fixture'],input=person['password']+'\n',text=True).strip().split(':',1)[1]
    sql(f"START TRANSACTION; INSERT INTO app_user(email,nickname,password_hash,role,status) VALUES({quoted(person['email'])},{quoted(person['name'])},{quoted(encoded)},0,1); INSERT INTO audit_log(action,target_user_id,request_id) VALUES('DEMO_ACCOUNT_CREATE',LAST_INSERT_ID(),{quoted(MARKER)}); COMMIT;")
    return int(sql(f"SELECT id FROM app_user WHERE email={quoted(person['email'])}")),True

def font(size):
    for file in ['/System/Library/Fonts/Supplemental/Arial.ttf','/Library/Fonts/Arial.ttf']:
        if Path(file).exists():return ImageFont.truetype(file,size)
    return ImageFont.load_default(size=size)

def png(image):
    buffer=io.BytesIO();image.save(buffer,format='PNG');return buffer.getvalue()

def avatar(index):
    image=Image.new('RGB',(512,512),['#e6edf9','#e2f2eb','#f6eadf'][index]);d=ImageDraw.Draw(image)
    d.ellipse((56,56,456,456),fill=['#315da8','#28816d','#b57642'][index]);d.text((256,245),['LX','ZY','SH'][index],font=font(140),fill='white',anchor='mm')
    d.text((256,425),'DEMO',font=font(26),fill='white',anchor='mm');return png(image)

def diagram(title):
    labels={
        'Run manifest':['Code revision','Configuration','Data version','Run artifacts'],
        'Request retry':['Create intent','Stable request key','SQL transaction','Original result'],
        'GPU signals':['Memory allocated','Compute activity','Sample freshness','Verify process'],
        'Evidence path':['Source file','Parse & index','Retrieve context','Answer & cite'],
        'Read permission':['Cached IDs','SQL visibility','Viewer permission','Readable content'],
        'Reading card':['Problem','Method','Evidence','Limitations'],
    }[title]
    image=Image.new('RGB',(1200,640),'#f2f5fa');d=ImageDraw.Draw(image)
    d.rounded_rectangle((32,32,1168,608),radius=28,fill='white')
    d.text((76,78),'RESEARCHHUB / FIELD NOTES',font=font(20),fill='#6a83a7');d.text((76,128),title,font=font(46),fill='#233f65')
    for n,label in enumerate(labels):
        x=76+n*270;d.rounded_rectangle((x,250,x+238,440),radius=16,fill=['#e8f0fd','#e7f3ef','#fcf0df','#f0eafa'][n])
        d.text((x+22,276),f'0{n+1}',font=font(22),fill='#6c80a0')
        words=label.split();line='';lines=[]
        for word in words:
            if len(line+' '+word)>15:lines.append(line);line=word
            else:line=(line+' '+word).strip()
        lines.append(line)
        for j,line in enumerate(lines):d.text((x+22,330+j*34),line,font=font(25),fill='#243f63')
        if n<3:d.line((x+242,342,x+264,342),fill='#91a4be',width=3);d.polygon([(x+264,342),(x+257,336),(x+257,348)],fill='#91a4be')
    d.text((76,505),'A checklist for review, not a measured benchmark.',font=font(22),fill='#647a98')
    d.text((76,550),'ResearchHub demo / synthetic illustration',font=font(18),fill='#94a1b4');return png(image)

def request(client,method,path,**kwargs):
    response=client.request(method,'/api'+path,**kwargs)
    if not response.is_success:raise RuntimeError(f'{method} {path}: HTTP {response.status_code}; '+str(response.json().get('message','request failed')))
    return response.json()

def main():
    parser=argparse.ArgumentParser(description=__doc__);parser.add_argument('--apply',action='store_true');args=parser.parse_args()
    assert len(NOTES)==36 and Counter(n['author'] for n in NOTES)=={1:12,2:12,3:12}
    base=V.get('AI_BACKEND_URL','http://127.0.0.1:18080').rstrip('/')
    parsed=urlparse(base)
    if parsed.scheme!='http' or parsed.hostname not in ('127.0.0.1','localhost','::1') or parsed.path or parsed.username:raise RuntimeError('Demo seeding is restricted to the local backend')
    if NS!='researchhub:':raise RuntimeError('Run against the normal local ResearchHub namespace only')
    if not args.apply:
        print('Plan: 3 normal test accounts, 36 public demo notes, 108 tailored comments, 6 illustrations, 3 avatars. Use --apply to seed.');return
    created=Counter({key:0 for key in ('accounts','avatars','images','posts','comments')});sessions=[];identities=[];active=[]
    try:
        for i,person in enumerate(PEOPLE):
            uid,is_new=ensure_account(person);created['accounts']+=int(is_new);identities.append(uid)
            client=httpx.Client(base_url=base,headers={'Origin':'http://127.0.0.1:5174'},timeout=30);sessions.append(client)
            request(client,'GET','/auth/csrf');client.headers['X-CSRF-Token']=client.cookies.get('rh_csrf')
            me=request(client,'POST','/auth/login',json={'email':person['email'],'password':person['password'],'method':'PASSWORD'})
            assert me['id']==uid and me['role']=='USER'
            client.headers['X-CSRF-Token']=client.cookies.get('rh_csrf')
            if not me['avatar']:
                request(client,'POST','/me/avatar',files={'file':('demo-avatar.png',avatar(i),'image/png')});created['avatars']+=1
        for index,note in enumerate(NOTES):
            owner=note['author']-1;uid=identities[owner];client=sessions[owner];key=MARKER+'-'+note['slug']
            existing=rows(f"SELECT JSON_OBJECT('id',id,'deleted',deleted,'hidden',hidden,'visibility',visibility) FROM community_post WHERE namespace={quoted(NS)} AND author_id={uid} AND idempotency_key={quoted(key)}")
            if existing:
                row=existing[0]
                if row['deleted'] or row['hidden'] or row['visibility']!='PUBLIC':continue
                post=request(client,'GET','/posts/'+str(row['id']))
            else:
                body=note['body'];title=note['diagram']
                if note['slug']=='reading-card':title='Reading card';body=body.replace('\n\n---','\n\n{image}\n\n---')
                if title:
                    result=request(client,'POST','/community/images',files={'file':('demo-diagram.png',diagram(title),'image/png')});created['images']+=1
                    body=body.replace('{image}',f"![{title} 示意图]({result['url']})")
                assert '{image}' not in body
                post=request(client,'POST','/posts',headers={'Idempotency-Key':key},json={'title':note['title'],'body':body,'tags':note['tags'],'visibility':'PUBLIC','publicConsent':True});created['posts']+=1
            post_id=post['id'];active.append(post_id)
            # Two peers discuss a specific point; the author adds a follow-up.
            for turn,body in enumerate(note['comments']):
                actor=(owner+turn+1)%3 if turn<2 else owner;author_id=identities[actor]
                digest=hashlib.sha256(body.encode()).hexdigest()
                seen=sql(f"SELECT COUNT(*) FROM community_comment WHERE namespace={quoted(NS)} AND post_id={int(post_id)} AND author_id={author_id} AND SHA2(body,256)={quoted(digest)}")
                if seen=='0':request(sessions[actor],'POST',f'/posts/{post_id}/comments',json={'body':body});created['comments']+=1
            for other in range(3):
                if other==owner:continue
                if (index+other)%4!=0:request(sessions[other],'PUT',f'/posts/{post_id}/like')
                if (index+other)%3==0:request(sessions[other],'PUT',f'/posts/{post_id}/favorite')
            if (index+1)%6==0:print(f'Prepared {index+1}/36 demo notes',flush=True)
        for i,client in enumerate(sessions):
            for j,target in enumerate(identities):
                if i!=j:request(client,'PUT',f'/users/{target}/follow')
        members=[request(sessions[0],'GET',f'/community/members/{uid}') for uid in identities]
        counts=[]
        for person,uid in zip(PEOPLE,identities):
            count=int(sql(f"SELECT COUNT(*) FROM community_post WHERE namespace={quoted(NS)} AND author_id={uid} AND idempotency_key LIKE 'community-demo-v1-%' AND visibility='PUBLIC' AND deleted=FALSE AND hidden=FALSE"))
            counts.append({'email':person['email'],'nickname':person['name'],'role':'USER','publicDemoNotes':count})
        post_ids=','.join(map(str,active)) or '0'
        comments=int(sql(f"SELECT COUNT(*) FROM community_comment WHERE namespace={quoted(NS)} AND post_id IN ({post_ids}) AND author_id IN ({','.join(map(str,identities))}) AND deleted=FALSE"))
        images=int(sql(f"SELECT COUNT(*) FROM community_image WHERE namespace={quoted(NS)} AND post_id IN ({post_ids})"))
        # Every illustration is attached and readable by another signed-in member.
        for post_id in active:
            post=request(sessions[0],'GET',f'/posts/{post_id}')
            import re
            for url in re.findall(r'/api/community/images/[a-f0-9-]{36}',post['body']):
                response=sessions[1].get(url);assert response.status_code==200 and response.headers['Content-Type'].startswith('image/png')
        result={'date':'2026-12-05','accounts':counts,'publicDemoNotes':sum(c['publicDemoNotes'] for c in counts),'tailoredComments':comments,'attachedIllustrations':images,'mutualFollows':sum(m['followingCount'] for m in members),'createdThisRun':dict(created),'emailsSent':0,'modelsCalled':0,'normalPasswordPolicyChanged':False,'otherAccountsOverwritten':False,'publicationViaExistingUserApi':True}
        (ROOT/'docs/COMMUNITY_DEMO_RESULTS.json').write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n')
        print(json.dumps(result,ensure_ascii=False,indent=2))
    finally:
        for client in sessions:
            try:request(client,'POST','/auth/logout')
            except (httpx.HTTPError,RuntimeError):pass
            client.close()

if __name__=='__main__':
    try:main()
    except (RuntimeError,AssertionError) as error:print(str(error),file=sys.stderr);sys.exit(1)
