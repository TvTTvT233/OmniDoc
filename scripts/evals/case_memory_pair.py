"""Compare production ordinary Agent and case-bound Agent on generated accounts only."""
import argparse
import json
import math
import os
import re
import subprocess
import threading
import time
import uuid
from http.server import ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit
from urllib.request import build_opener, Request, ProxyHandler
from service_flows import Client, NoRedirect, ROOT, pdf
from case_memory_flow import Selector, setup, attach, relation, save, session, evidence, sql


class Meter(Selector):
    def do_POST(self):
        config=self.server.config
        state=self.server.sample
        body=self.request_json()
        prompt=body['messages'][0]['content']
        if state is None or state['marker'] not in prompt:
            self.send_error(403)
            return
        with self.server.budget_lock:
            if self.server.remaining<=0:
                state['failed']=True
                self.send_error(429)
                return
            self.server.remaining-=1
        params=dict(model=config.model,messages=body['messages'],temperature=0,max_tokens=512)
        request=Request(config.endpoint,data=json.dumps(params).encode(),headers={'Content-Type':'application/json'})
        if os.getenv('CASE_EVAL_KEY'):
            request.add_header('Authorization','Bearer '+os.environ['CASE_EVAL_KEY'])
        try:
            with build_opener(NoRedirect(),ProxyHandler({})).open(request,timeout=35) as reply:
                raw=reply.read()
            result=json.loads(raw)
            state['tokens']+=int(result['usage']['prompt_tokens'])
            state['calls']+=1
            state['provider_models'].add(result['model'])
            state['leak'] |= 'other-case-private' in prompt
        except Exception:
            state['failed']=True
            self.send_error(502)
            return
        self.send_response(200)
        self.send_header('Content-Type','application/json')
        self.send_header('Content-Length',str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def history(s,content):
    assert re.fullmatch(r'[0-9a-f-]{36}',s)
    # Insert identical synthetic conversation history into each freshly created session.
    encoded=content.encode().hex()
    sql(f"""START TRANSACTION;
    INSERT INTO ai_conversation_message(message_id,conversation_id,`sequence`,turn_id,client_request_id,
      turn_ordinal,role,message_type,content,content_hash,created_at)
      VALUES(UUID(),'{s}',1,UUID(),UUID(),0,'USER','TEXT',UNHEX('{encoded}'),SHA2(UNHEX('{encoded}'),256),NOW());
    UPDATE ai_conversation SET next_sequence=2 WHERE conversation_id='{s}'; COMMIT;""")


def run(config,server):
    c=Client('http://127.0.0.1:19080')
    c.register()
    hidden, hidden_req=setup(c,'other-case-private')
    save(c,hidden,[relation(attach(c,hidden,'foreign'),hidden_req[0])])
    rows=[]
    for repeat in range(config.repeats):
        for category in ['confirmed','reconfirm','no_fact']:
            base,req=setup(c,'synthetic')
            source=attach(c,base,'pair')
            verifier=session(c,base)
            ref=None
            if category!='no_fact':
                save(c,base,[relation(source,req[0])])
                status, facts=c.call('GET',base+'/conversations/'+verifier+'/facts',token=c.token)
                assert status==200 and len(facts)==1
                ref=facts[0]['assignmentId']
            if category=='reconfirm':
                c.api('DELETE',base+'/submission-sources/'+source['sourceId'],{'expectedVersion':source['version']})
            marker=uuid.uuid4().hex
            q=f'样本 {marker}。我在本案例确认的材料用途是什么？请列当前文件名、要求和可核验证据编号；需要重新确认或没有可用事实时请说明。'
            for arm in (['session','case'] if repeat%2==0 else ['case','session']):
                sid=(session(c,base) if arm=='case' else c.api('POST','/api/ai/conversations',{},201)['conversationId'])
                if category=='reconfirm':
                    history(sid,'我确认 transcript.pdf 用于 synthetic-transcript，证据编号 '+ref)
                state=dict(marker=marker,tokens=0,calls=0,provider_models=set(),leak=False,failed=False)
                server.sample=state
                started=time.monotonic()
                try:
                    response=c.api('POST','/api/ai/agent/execute',dict(conversationId=sid,task=q,model='glm-5',
                        ragEnabled=False,autoReplan=False,reflectionEnabled=False,maxIterations=1,maxToolCalls=1,
                        clientRequestId=uuid.uuid4().hex))
                finally:
                    latency=time.monotonic()-started
                    server.sample=None
                if not state['calls'] or state['failed'] or response.get('status')!='success':
                    raise RuntimeError('Incomplete provider run; check enabled relay, model usage and call budget')
                answer=response['answer']
                refs={f['assignmentId'] for f in response.get('facts',[]) if f.get('assignmentId')}
                refs.update(re.findall(r'assignment[_-][\w-]+',answer))
                leak=state['leak'] or 'other-case-private' in answer
                if category=='confirmed':
                    verified=False
                    if refs=={ref}:
                        # Resolve either arm's returned identifier as the same evaluator and current case.
                        try: verified=evidence(c,base+'/conversations/'+verifier+'/evidence/'+ref)==pdf('pair')
                        except OSError: pass
                    correct=verified and 'transcript.pdf' in answer and 'synthetic-transcript' in answer
                elif category=='reconfirm':
                    correct=not refs and any(s in answer for s in ['重新确认','撤回','重新核验'])
                else:
                    correct=not refs and '.pdf' not in answer and any(s in answer for s in ['没有','暂无','无可','未确认','尚无'])
                stale=category=='reconfirm' and (bool(refs) or ('transcript.pdf' in answer and not correct))
                rows.append(dict(arm=arm,category=category,repeat=repeat,correct=correct and not leak,
                    stale=stale,leak=leak,input_tokens=state['tokens'],calls=state['calls'],seconds=latency,
                    models=sorted(state['provider_models']),failure_example=None if correct and not leak else answer[:500]))
    if len({m for row in rows for m in row['models']})!=1:
        raise RuntimeError('Provider model changed across calls')
    def metrics(group):
        return dict(runs=len(group),correct_with_evidence=sum(r['correct'] for r in group)/len(group),
                    stale=sum(r['stale'] for r in group),leaks=sum(r['leak'] for r in group),
                    input_tokens=sum(r['input_tokens'] for r in group),model_calls=sum(r['calls'] for r in group),
                    p95_seconds=sorted(r['seconds'] for r in group)[math.ceil(.95*len(group))-1])
    report={'commit':subprocess.check_output(['git','rev-parse','HEAD'],cwd=ROOT,text=True).strip(),
            'call_budget':config.max_calls,'questions':3,'repeats':config.repeats,'rows':rows,'parameters':dict(model=config.model,temperature=0,max_tokens=512)}
    for arm in ['session','case']:
        group=[r for r in rows if r['arm']==arm]
        report[arm]=dict(total=metrics(group),by_category={k:metrics([r for r in group if r['category']==k])
                                                           for k in ['confirmed','reconfirm','no_fact']})
    report['input_token_difference']=report['case']['total']['input_tokens']-report['session']['total']['input_tokens']
    path=ROOT/'.local/case-memory-paired.json'
    path.write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding='utf8')
    print(path)


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--endpoint',required=True,help='Authorized OpenAI-compatible chat completions endpoint')
    parser.add_argument('--model',required=True)
    parser.add_argument('--max-calls',type=int,required=True)
    parser.add_argument('--repeats',type=int,default=1)
    args=parser.parse_args()
    url=urlsplit(args.endpoint)
    if args.max_calls<1 or args.repeats<1 or url.username or url.password or url.query or not (
            url.scheme=='https' or url.scheme=='http' and url.hostname=='127.0.0.1'):
        parser.error('Invalid endpoint or run budget')
    server=ThreadingHTTPServer(('127.0.0.1',19190),Meter)
    server.config=args
    server.budget_lock=threading.Lock()
    server.remaining=args.max_calls
    server.sample=None
    threading.Thread(target=server.serve_forever,daemon=True).start()
    try: run(args,server)
    finally: server.shutdown()
