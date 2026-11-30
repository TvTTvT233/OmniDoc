"""Synthetic HTTP, model-boundary and Edge acceptance on the isolated CaseMemoryRuntime."""
import argparse
import base64
import json
import re
import subprocess
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.request import Request
from service_flows import Client, ROOT, pdf

CASES = '/api/review-m0/cases'
QUESTION = '哪些材料已被我确认为哪项要求的依据？'
PROMPTS = []


class Selector(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def request_json(self):
        if self.headers.get('Transfer-Encoding','').lower()=='chunked':
            data=bytearray()
            while size:=int(self.rfile.readline().strip(),16):
                data.extend(self.rfile.read(size))
                self.rfile.readline()
            self.rfile.readline()
        else:
            data=self.rfile.read(int(self.headers['Content-Length']))
        return json.loads(data)

    def do_POST(self):
        body=self.request_json()
        prompt = body['messages'][0]['content']
        PROMPTS.append(prompt)
        ids = re.findall(r'"assignmentId":"([^"]+)"', prompt)
        result = json.dumps({'choices':[{'message':{'content':json.dumps(ids)}}]}).encode()
        self.send_response(200)
        self.send_header('Content-Type','application/json')
        self.send_header('Content-Length',str(len(result)))
        self.end_headers()
        self.wfile.write(result)


def sql(statement):
    project=(ROOT/'.local/case-runtime/project-name.txt').read_text().strip()
    assert re.fullmatch(r'omnidoc-case-memory-[a-z0-9-]+',project)
    subprocess.run(['docker','exec','-i',project+'-mysql-1','sh','-c',
                    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot omnidoc'],
                   input=statement.encode(),check=True)


def setup(client, label):
    base = CASES+'/'+client.api('POST',CASES,dict(title=label,processingMode='LOCAL_ONLY'),201)['caseId']
    names = [label+'-transcript',label+'-ranking']
    for name in names:
        draft = client.api('POST',base+'/checklist-draft/requirements',dict(displayName=name,enabled=True,
            applicability='APPLIES',minimumCount=1,fileNameRule={'kind':'NONE'}),201)
    reqs = {r['displayName']:r['requirementId'] for r in draft['items']}
    client.api('POST',base+'/checklist-snapshots',dict(expectedChecklistRevision=draft['revision'],
               acknowledgedRequirementIds=list(reqs.values())),201)
    return base, [reqs[n] for n in names]


def attach(c,base,content,name='transcript.pdf'):
    file = c.upload(name,pdf(content),True)
    return c.api('POST',base+'/submission-sources',dict(fileId=file['fileId'],submissionFileName=name),201)


def session(c,base):
    return c.api('POST',base+'/conversations')['conversationId']


def ask(c,s):
    result = c.api('POST','/api/ai/agent/execute',dict(task=QUESTION,conversationId=s,clientRequestId=uuid.uuid4().hex))
    assert result['status']=='success' and result['modelUsed'] and result['estimatedInputTokens']>0, result
    return result


def relation(source,req):
    return dict(materialId=source['materials'][0]['materialId'],requirementId=req,status='USER_CONFIRMED')


def save(c,base,rows):
    rev=c.api('GET',base+'/assignments')['assignmentRevision']
    return c.api('PUT',base+'/assignments',dict(expectedAssignmentRevision=rev,assignments=rows))


def evidence(c,path):
    with c.opener.open(Request(c.base+path,headers={'Authorization':'Bearer '+c.token}),timeout=20) as response:
        return response.read()


def browser(c,url):
    from playwright.sync_api import sync_playwright, expect
    base, reqs = setup(c,'browser')
    case = base.rsplit('/',1)[1]
    uid=json.loads(base64.urlsafe_b64decode(c.token.split('.')[1]+'==='))['userId']
    with sync_playwright() as p:
        b=p.chromium.launch(channel='msedge')
        page=b.new_page()
        page.goto(url+'/login')
        page.evaluate("([t,u])=>{localStorage.setItem('accessToken',t);localStorage.setItem('userId',u)}",[c.token,str(uid)])
        page.goto(url+'/review-m0/'+case)
        def button(name): return page.get_by_role('button',name=name,exact=True)
        def material(version):
            upload=page.get_by_label('选择提交材料')
            expect(upload).to_be_enabled()
            with page.expect_response(lambda r:r.url.endswith('/files/owned') and r.request.method=='POST') as uploaded:
                upload.set_input_files({'name':'transcript.pdf','mimeType':'application/pdf','buffer':pdf(version)})
            assert uploaded.value.ok
            page.get_by_test_id('attach-material').click()
            row=page.get_by_label('browser-transcript',exact=True)
            row.check()
            with page.expect_response(lambda r:r.request.method=='PUT' and r.url.endswith('/assignments')) as response:
                page.get_by_test_id('save-assignments').click()
            assert response.value.ok
        def question():
            with page.expect_response(lambda r:r.url.endswith('/agent/execute')) as response:
                button('提问').click()
            return response.value.json()['data']
        button('案例会话').click()
        button('新建案例会话').click()
        button('确认材料用途').click()
        material('browser-v1')
        button('案例会话').click()
        button('新建案例会话').click()
        assert 'browser-transcript' in question()['answer']
        with page.expect_download() as download: button('打开依据').click()
        assert download.value.path().read_bytes()==pdf('browser-v1')
        button('确认材料用途').click()
        page.locator('summary').filter(has_text='查看源文件').click()
        button('移除本次材料引用').click()
        button('案例会话').click()
        assert '撤回' in question()['answer']
        button('确认材料用途').click()
        material('browser-v2')
        button('案例会话').click()
        assert 'browser-transcript' in question()['answer']
        page.reload()
        with page.expect_download() as download: button('打开依据').click()
        assert download.value.path().read_bytes()==pdf('browser-v2')
        other=next(item for item in c.api('GET',CASES)['items'] if item['title']=='beta-secret')
        page.goto(url+'/review-m0/'+other['caseId'])
        button('案例会话').click()
        assert 'beta-secret-transcript' in question()['answer']
        assert 'browser-transcript' not in page.locator('main').inner_text()
        b.close()


def run(args):
    a,b=(Client(args.base) for _ in range(2))
    a.register()
    b.register()
    ca,r=setup(a,'alpha')
    cb,rb=setup(a,'beta-secret')
    cc,rc=setup(b,'gamma-secret')
    s1,s2,sb,sc=session(a,ca),session(a,ca),session(a,cb),session(b,cc)
    for c,base,rs in [(a,cb,rb),(b,cc,rc)]:
        save(c,base,[relation(attach(c,base,'other'),rs[0])])
    old=attach(a,ca,'v1')
    rel=relation(old,r[0])
    body=dict(expectedAssignmentRevision=0,assignments=[rel])
    with ThreadPoolExecutor(2) as pool:
        statuses=list(pool.map(lambda _:a.call('PUT',ca+'/assignments',body,a.token)[0],range(2)))
    assert 200 in statuses and all(i in (200,409) for i in statuses),statuses
    save(a,ca,[rel])
    root=ca+'/conversations/'+s2
    result=ask(a,s2)
    first=result['facts'][0]
    assert len(result['facts'])==1 and first['requirement']=='alpha-transcript' and first['name']=='transcript.pdf'
    path=root+'/evidence/'+first['assignmentId']
    for _ in range(10):
        assert evidence(a,path)==pdf('v1')
    assert 'beta-secret' not in PROMPTS[-1] and 'gamma-secret' not in PROMPTS[-1]
    for user,target in [(a,cb+'/conversations/'+s2+'/facts'),(a,ca+'/conversations/'+sb+'/evidence/'+first['assignmentId']),(b,path)]:
        assert user.call('GET',target,token=user.token)[0]==404
    assert 'alpha-transcript' not in ask(a,sb)['answer'] and 'alpha-transcript' not in PROMPTS[-1]
    assert 'alpha-transcript' not in ask(b,sc)['answer'] and 'alpha-transcript' not in PROMPTS[-1]
    assert ask(a,s1)['facts']==result['facts']
    attach(a,ca,'unrelated','unrelated.pdf')
    m=old['materials'][0]
    a.api('PATCH',ca+'/materials/'+m['materialId'],dict(expectedVersion=m['version'],submissionFileName='only-name-changed.pdf'))
    assert ask(a,s2)['facts'][0]['name']=='only-name-changed.pdf' and evidence(a,path)==pdf('v1')
    # A genuine former answer exists in ai_conversation_message. Seed an incompatible legacy summary.
    assert re.fullmatch(r'[0-9a-f-]{36}',s2)
    summary=dict(goal=None,constraints=[],decisions=[],openQuestions=[],todos=[],resources=[],
                 meta=dict(previousSummaryVersion=0,generatedAt='2026-12-01T00:00:00Z'),schemaVersion='1.0',conversationId=s2,summaryVersion=1,
                 coverage=dict(fromSeq=1,toSeq=2,sourceDigest='0'*64),
                 facts=[dict(id='legacy',content='OBSOLETE-SUMMARY only-name-changed.pdf confirmed',
                             status='CONFIRMED',sourceRefs=[],lastUpdatedSeq=2)])
    sql(f"""INSERT INTO ai_conversation_summary VALUES ('{s2}','1.0',1,1,2,REPEAT('0',64),
        '{json.dumps(summary)}',NOW(),NOW())""")
    a.api('DELETE',ca+'/submission-sources/'+old['sourceId'],{'expectedVersion':old['version']})
    fresh=attach(a,ca,'v2')
    result=ask(a,s2)
    assert result['facts'][0]['state']=='WITHDRAWN' and '撤回' in result['answer']
    assert all(word not in PROMPTS[-1] for word in ['OBSOLETE-SUMMARY','only-name-changed.pdf',first['assignmentId']])
    assert a.call('GET',path,token=a.token)[0]==404
    rel2=relation(fresh,r[0])
    save(a,ca,[rel2])
    second=ask(a,s2)['facts'][0]
    newpath=root+'/evidence/'+second['assignmentId']
    assert evidence(a,newpath)==pdf('v2') and a.call('PUT',ca+'/assignments',body,a.token)[0]==409
    if args.restart:
        subprocess.run(['pwsh','-File',str(ROOT/'scripts/evals/CaseMemoryRuntime.ps1'),'-Action','RestartAi','-PairedEvaluation',
                        '-ProofPath',str(ROOT/'.local/case-restart.json')],check=True)
        for _ in range(100):
            if a.call('GET',root+'/facts',token=a.token)[0]==200: break
            time.sleep(1)
        assert ask(a,s2)['facts']==[second] and evidence(a,newpath)==pdf('v2')
    save(a,ca,[relation(fresh,r[1])])
    assert ask(a,s2)['facts'][0]['requirement']=='alpha-ranking' and a.call('GET',newpath,token=a.token)[0]==404
    save(a,ca,[])
    assert ask(a,s2)['facts']==[]
    save(a,ca,[rel2])
    legacy=ask(a,s2)['facts'][0]['assignmentId']
    assert re.fullmatch(r'[a-zA-Z0-9_-]+',legacy)
    sql(f"UPDATE review_m0_material_assignment SET decided_by=NULL WHERE assignment_id='{legacy}'")
    assert ask(a,s2)['facts'][0]['state']=='RECONFIRM'
    save(a,ca,[rel2])
    third=ask(a,s2)['facts'][0]
    assert third['state']=='CONFIRMED'
    file=fresh['fileId']
    assert re.fullmatch(r'[a-zA-Z0-9_-]+',file)
    sql(f"UPDATE file_metadata SET content_signature='UNVERIFIED_FIXTURE' WHERE file_id='{file}'")
    pending=ask(a,s2)
    assert '待核验' in pending['answer'] and pending['facts'][0]['state']=='UNVERIFIED'
    assert a.call('GET',root+'/evidence/'+third['assignmentId'],token=a.token)[0]==404
    sql(f"UPDATE file_metadata SET content_signature='PDF',owner_id=NULL WHERE file_id='{file}'")
    result=ask(a,s2)
    assert 'transcript' not in PROMPTS[-1] and 'transcript' not in result['answer']
    assert a.call('GET',root+'/evidence/'+third['assignmentId'],token=a.token)[0]==404
    normal=a.api('POST','/api/ai/agent/execute',dict(task='统计文本',clientRequestId=uuid.uuid4().hex,context={'content':'synthetic text'},reflectionEnabled=False,autoReplan=False))
    assert normal['status']=='success' and 'facts' not in normal
    assert a.call('GET',ca+'/conversations/'+normal['conversationId']+'/facts',token=a.token)[0]==404
    print('PASS B1-B3, C2-C3. Controlled loopback selection requests:',len(PROMPTS),flush=True)
    if args.browser:
        browser(a,args.ui)
        print('PASS C1 Edge: confirm, new conversation, ask, download, replace, reconfirm, refresh',flush=True)


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--base',default='http://127.0.0.1:19080')
    parser.add_argument('--ui',default='http://127.0.0.1:6173')
    parser.add_argument('--restart',action='store_true')
    parser.add_argument('--browser',action='store_true')
    args=parser.parse_args()
    server=ThreadingHTTPServer(('127.0.0.1',19190),Selector)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    try:
        run(args)
        report=dict(commit=subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip(),
                    base=args.base,model='controlled loopback',case_model_requests=len(PROMPTS),
                    browser=args.browser,restart=args.restart,concurrent='same relation two writers',
                    rejected_cross_case_reads=True,stale_current_facts=0,unauthorized_evidence_reads=0)
        if args.restart:
            report['same_jar']=json.loads((ROOT/'.local/case-restart.json').read_text(encoding='utf-8-sig'))
        (ROOT/'.local/case-memory-functional.json').write_text(json.dumps(report,indent=2),encoding='utf8')
    finally: server.shutdown()
