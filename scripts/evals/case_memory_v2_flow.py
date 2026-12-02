"""Isolated loopback/MySQL/Edge V2 acceptance. Only synthetic actors and materials."""
import argparse
import base64
import json
import subprocess
import time
from concurrent.futures import ThreadPoolExecutor
from uuid import uuid4

from case_memory_flow import Client, ROOT, attach, evidence, pdf, relation, save, session, setup, sql
from rule_impact_flow import API, analyze, bind, notice

OUT = ROOT / '.local'
checks = []


def passed(name, **details):
    checks.append(dict(check=name, **details))
    print('PASS', name, details, flush=True)


def reminders(c, path):
    status, rows = c.call('GET', path+'/reminders', token=c.token)
    assert status == 200 and isinstance(rows, list), (status, rows)
    return rows


def review(c, base):
    return base+'/conversations/'+session(c, base)+'/timeline'


def rule(c, case):
    doc, _ = notice(c, 'V2 适用通知', '须提供项目简报（1份）', '须提供项目简报（2份）')
    a = bind(c, analyze(c, doc), case, [1], False)
    assert a['preview']['changes'] == [dict(oldLine=1, newLine=1, kind='MATERIAL')]
    return API+'/'+a['id']+'/confirm', dict(expectedRevision=a['revision'], changes=a['preview']['changes'])


def explain(c, path, page, ordinal=2):
    return c.api('GET', path+'/explain?ordinal='+str(ordinal)+'&receipt='+page['receipt'])


def ordinal_receipts(c):
    base, requirements = setup(c, 'T5-ordinal')
    source = attach(c, base, 'T5-ordinal-proof')
    conversation = session(c, base)
    timeline = base+'/conversations/'+conversation+'/timeline'
    for index in [0,1,0,1]:
        save(c,base,[relation(source,requirements[index])])
    forward = c.api('POST',timeline+'?limit=4')
    reverse = c.api('POST',timeline+'?limit=4&reverse=true')
    original = [item['seq'] for item in forward['items']]
    assert len(set(original)) == 4 and original == sorted(original)
    assert [item['seq'] for item in reverse['items']] == original[::-1]
    save(c,base,[relation(source,requirements[0])])
    for page in (forward,reverse):
        def ask(question):
            return c.api('POST','/api/ai/agent/execute',dict(task=question,conversationId=conversation,
                         context=dict(caseReviewReceipt=page['receipt']),clientRequestId=uuid4().hex))
        for question, index in [('刚才第二项为什么？',1),('刚才倒数第二项为什么？',-2)]:
            assert ask(question)['item']['seq'] == page['items'][index]['seq']
        for question in ['不是第二项','第二项的下一项为什么','除了第二项以外的那项','第一项还是第二项','倒数第五项']:
            response = ask(question)
            assert 'item' not in response and '请先' in response['answer']
    passed('T5 Agent receipt with forward, from-end and ambiguous references',displayed=original)


def suite(c, b):
    case, req = setup(c, 'v2-alpha')
    other, other_req = setup(c, 'v2-beta')
    third, third_req = setup(b, 'v2-gamma')
    first, second, elsewhere, stranger = review(c, case), review(c, case), review(c, other), review(b, third)
    sql(f"UPDATE review_m0_case SET created_at='2020-01-01' WHERE case_id='{other.rsplit('/',1)[1]}'")
    assert '旧案例' in c.api('POST',elsewhere)['coverage']
    empty = c.api('POST', first)
    assert not empty['items'] and empty['coverage']
    save(c,other,[relation(attach(c,other,'beta-version'),other_req[0])])
    save(b,third,[relation(attach(b,third,'gamma-version'),third_req[0])])
    other_page=c.api('POST',elsewhere)
    third_page=b.api('POST',stranger)
    assert len(other_page['items'])==len(third_page['items'])==1
    b.api('POST',stranger+'/'+third_page['receipt']+'/seen')
    assert not b.api('POST',stranger)['items']
    x, y = attach(c, case, 'version-x'), attach(c, case, 'version-y')
    assert x['fileId'] != y['fileId']
    passed('T1 actors, sessions, distinct same-name files, initial coverage',
           cases=[case,other,third], sessions=[first,second,elsewhere,stranger],
           files=[dict(fileId=f['fileId'],materialId=f['materials'][0]['materialId'],sourceId=f['sourceId'])
                  for f in (x,y)], coverage=empty['coverage'])
    mid = x['materials'][0]['materialId']
    body = dict(expectedAssignmentRevision=0, assignments=[relation(x, req[0])])
    # Inject a failure after event insertion inside the real business transaction.
    sql(f"""CREATE TRIGGER cm_fail AFTER INSERT ON case_memory_event FOR EACH ROW
            SET @cm_fail=IF(NEW.object_id='{mid}',JSON_EXTRACT('invalid json','$'),NULL)""")
    try:
        code, _ = c.call('PUT', case+'/assignments', body, c.token)
        assert code >= 400
        assert c.api('GET',case+'/assignments')['assignmentRevision'] == 0
        assert c.api('POST',first)['items'] == []
    finally:
        sql('DROP TRIGGER cm_fail')
    with ThreadPoolExecutor(2) as pool:
        race = list(pool.map(lambda _:c.call('PUT',case+'/assignments',body,c.token)[0],range(2)))
    assert 200 in race and set(race) <= {200,409}
    save(c,case,[relation(x,req[0])])
    c.api('PATCH',case+'/materials/'+mid,dict(expectedVersion=x['materials'][0]['version'],submissionFileName='renamed.pdf'))
    assert len(c.api('POST',first)['items']) == 1
    save(c,case,[relation(x,req[1])])
    save(c,case,[])
    save(c,case,[relation(x,req[0])])
    c.api('DELETE',case+'/submission-sources/'+x['sourceId'],dict(expectedVersion=x['version']))
    save(c,case,[relation(y,req[0])])
    actions = [i['action'] for i in c.api('POST',first)['items']]
    assert actions == ['CONFIRM','CHANGE','RELEASE','RECONFIRM','WITHDRAW','CONFIRM'], actions
    passed('T2 five transitions, retry, rename, rollback',actions=actions,race=race)
    for n in range(6):
        save(c,case,[relation(y,req[(n+1)%2])])
    one = c.api('POST',first+'?limit=5')
    two = c.api('POST',first+'?limit=7&after='+one['receipt'])
    assert len(one['items'])==5 and len(two['items'])==7 and two['last']==one['ceiling']
    seq = [i['seq'] for i in one['items']+two['items']]
    assert seq == sorted(set(seq))
    reversed_page = c.api('POST',second+'?limit=5&reverse=true')
    assert [i['seq'] for i in reversed_page['items']] == list(reversed(seq[:5]))
    assert explain(c,second,reversed_page)['item']['seq']==seq[3]
    assert explain(c,first,one)['item']['seq']==seq[1]
    confirm, decision = rule(c,case.rsplit('/',1)[1])
    assert not reminders(c,first)
    # Hold the material transaction open after allocation. The rule writer must queue on the case.
    yid = y['materials'][0]['materialId']
    lock='v2-'+uuid4().hex
    sql(f"""DELIMITER //
            CREATE TRIGGER cm_delay AFTER INSERT ON case_memory_event FOR EACH ROW
            BEGIN
              IF NEW.object_id='{yid}' THEN
                SET @locked=GET_LOCK('{lock}',0);
                DO SLEEP(4);
                DO RELEASE_LOCK('{lock}');
              END IF;
            END//
            DELIMITER ;""")
    project=(OUT/'case-runtime/project-name.txt').read_text().strip()
    probe=['docker','exec','-i',project+'-mysql-1','sh','-c',
           'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -N -uroot omnidoc']
    try:
        with ThreadPoolExecutor(2) as pool:
            material = pool.submit(save,c,case,[relation(y,req[1])])
            until=time.monotonic()+12
            while subprocess.check_output(probe,input=f"SELECT IS_USED_LOCK('{lock}') IS NOT NULL;".encode()).strip()!=b'1':
                assert time.monotonic()<until, 'material transaction did not reach the delay barrier'
                time.sleep(.05)
            decision_write = pool.submit(c.api,'POST',confirm,decision)
            during = c.api('POST',second+'?limit=50')
            material.result()
            decision_write.result()
        assert during['ceiling'] >= two['ceiling']
    finally:
        sql('DROP TRIGGER cm_delay')
    assert c.call('POST',first+'/'+two['receipt']+'/seen',token=c.token)[0]==409
    for p in [one,two,one,two]:
        c.api('POST',first+'/'+p['receipt']+'/seen')
    tail = c.api('POST',second)
    assert [i['action'] for i in tail['items']]==['CHANGE','REVIEW']
    committed=seq+[i['seq'] for i in tail['items']]
    assert [i['seq'] for i in during['items']] == [n for n in committed if n<=during['ceiling']]
    passed('T3 fixed window #12, interleaved commits #13 and #14, gap/late/replay',window=seq, concurrentCeiling=during['ceiling'],tail=[i['seq'] for i in tail['items']])
    c.api('POST',confirm,decision)
    reminders_before=reminders(c,first)
    assert len(reminders_before)==1 and reminders_before[0]['oldLine']==1 and reminders_before[0]['newLine']==1
    assert all(v in reminders_before[0]['history'] for v in ['1份','2份'])
    assert reminders(c,elsewhere)[0]['action']=='VERIFY_LINK'
    assert c.api('POST',elsewhere)['items'][0]['seq']==other_page['items'][0]['seq']
    assert not b.api('POST',stranger)['items']
    assert not reminders(b,stranger)
    assert '撤回' in explain(c,first,one)['answer'] and '改用途' in explain(c,first,one)['answer']
    assert explain(c,second,tail)['item']['action']=='REVIEW'
    new_session=review(c,case)
    assert '请先' in c.api('GET',new_session+'/explain?ordinal=2')['answer']
    def chat(task):
        return c.api('POST','/api/ai/agent/execute',dict(task=task,conversationId=new_session.split('/')[-2],
                                                         clientRequestId=uuid4().hex))
    assert '请先' in chat('第二项为什么')['answer']
    assert chat('上次查看后变了什么')['page']['items']==tail['items']
    assert chat('第二项为什么')['item']==tail['items'][1]
    assert '请先' in chat('第一项还是第二项')['answer']
    passed('T4 confirmed, anchored, idempotent rule and uncertain scope',reminder=reminders_before[0])
    passed('T5 original ordinal, withdrawn source, independent lists, clarification',historical=explain(c,first,one)['item'], reversedItem=explain(c,second,reversed_page)['item'])
    ev=tail['items'][0]['assignmentId']
    assert evidence(c,second.replace('/timeline','/evidence/')+ev)==pdf('version-y')
    for client, path in [(b,first),(c,first.replace(case,other)),(c,stranger)]:
        for method, url in [('POST',path),('POST',path+'/'+one['receipt']+'/seen'),('GET',path+'/explain?ordinal=2'),('GET',path+'/reminders')]:
            assert client.call(method,url,token=client.token)[0]==404
    assert c.call('GET',second+'/explain?ordinal=1&receipt='+one['receipt'],token=c.token)[0]==404
    sql(f"UPDATE file_metadata SET owner_id=NULL WHERE file_id='{y['fileId']}'")
    restricted=explain(c,second,tail,1)['item']
    assert restricted['action']=='UNAVAILABLE' and not restricted['assignmentId'] and 'transcript' not in str(restricted)
    assert c.call('GET',second.replace('/timeline','/evidence/')+ev,token=c.token)[0]==404
    passed('T6 case/user/session isolation, downgrade and evidence denial',redacted=restricted)
    return lambda: verify_restart(c,second,tail,reminders_before)


def verify_restart(c,path,tail,reminders_before):
    assert c.api('POST',path)['items'][1] == tail['items'][1]
    c.api('POST',path+'/'+tail['receipt']+'/seen')
    assert not c.api('POST',path)['items'] and reminders(c,path)==reminders_before
    assert explain(c,path,tail)['item']==tail['items'][1]
    item=tail['items'][1]
    body=dict(conversationId=path.split('/')[-2],task='刚才第二项为什么',context=dict(caseReviewReceipt=tail['receipt']),
              clientRequestId=uuid4().hex)
    assert c.api('POST','/api/ai/agent/execute',body)['item']['analysisId']==item['analysisId']
    doc=c.api('GET',API+'/'+item['analysisId'])['analysis']['versions']['documentId']
    c.api('DELETE','/api/documents/'+doc)
    assert reminders(c,path)==[]
    replay=c.api('POST','/api/ai/agent/execute',body)
    assert replay['item']['action']=='UNAVAILABLE' and '简报' not in replay['answer']
    redacted=explain(c,path,tail)['item']
    assert redacted['action']=='UNAVAILABLE' and not redacted['analysisId'] and '简报' not in str(redacted)
    passed('T6 revoked notice removes reminder and denies old clause reference')


def negative_rules(c):
    base,_=setup(c,'v2-retain')
    other,_=setup(c,'v2-other-notice')
    matched=review(c,base)
    foreign=review(c,other)
    original='须提交成绩单\n须提供项目简报（1份）'
    updated='成绩单为必交材料\n须提供项目简报（2份）'
    unrelated,_=notice(c,'同名通知',original,updated)
    bind(c,analyze(c,unrelated),other.rsplit('/',1)[1],[1,2],False)
    doc,_=notice(c,'同名通知',original,updated)
    analysis=bind(c,analyze(c,doc),base.rsplit('/',1)[1],[1,2],False)
    changes=analysis['preview']['changes']
    assert {r['kind'] for r in changes}=={'WORDING','MATERIAL'}
    rows=[dict(r,kind='REJECT') if r['kind']=='MATERIAL' else r for r in changes]
    result=c.api('POST',API+'/'+analysis['id']+'/confirm',dict(expectedRevision=analysis['revision'],changes=rows))
    impacts={i['caseId']:i['status'] for i in result['analysis']['confirmed']['impacts']}
    assert impacts[base.rsplit('/',1)[1]]=='RETAIN' and other.rsplit('/',1)[1] not in impacts
    assert not reminders(c,matched) and not reminders(c,foreign)
    assert not c.api('POST',matched)['items'] and not c.api('POST',foreign)['items']
    passed('T4 wording, rejection, identically named foreign notice have zero review events')


def browser_flow(c):
    from playwright.sync_api import sync_playwright, expect
    case, req = setup(c,'v2-browser')
    source = attach(c,case,'browser-v2')
    session(c,case)
    case_id = case.rsplit('/',1)[1]
    path, body = rule(c,case_id)
    uid=json.loads(base64.urlsafe_b64decode(c.token.split('.')[1]+'==='))['userId']
    with sync_playwright() as p:
        browser=p.chromium.launch(channel='msedge')
        page=browser.new_page()
        page.goto('http://127.0.0.1:6173/login')
        page.evaluate("([t,u])=>{localStorage.setItem('accessToken',t);localStorage.setItem('userId',u)}",[c.token,str(uid)])
        page.goto('http://127.0.0.1:6173/review-m0/'+case_id)
        button=lambda name:page.get_by_role('button',name=name,exact=True)
        button('2 材料与分配').click()
        page.get_by_label('v2-browser-transcript',exact=True).check()
        with page.expect_response(lambda r:r.request.method=='PUT' and r.url.endswith('/assignments')) as changed:
            page.get_by_test_id('save-assignments').click()
        assert changed.value.ok
        c.api('POST',path,body)
        button('案例会话').click()
        button('新建案例会话').click()
        button('回顾未读变更').click()
        expect(page.locator('ol li')).to_have_count(2)
        save(c,case,[relation(source,req[1])])
        button('标记本页已查看').click()
        page.get_by_role('link',name='查看两版条款').click()
        expect(page.locator('#old-1.selected')).to_contain_text('1份')
        expect(page.locator('#new-1.selected')).to_contain_text('2份')
        page.go_back()
        page.get_by_label('询问材料用途').fill('刚才第二项为什么需要复核')
        button('提问').click()
        expect(page.get_by_role('link',name='查看条款依据')).to_be_visible()
        button('回顾未读变更').click()
        expect(page.locator('ol li')).to_have_count(1)
        button('追问第 1 项').click()
        with page.expect_download() as downloaded: button('查看材料依据').click()
        assert downloaded.value.path().read_bytes()==pdf('browser-v2')
        page.reload()
        button('回顾未读变更').click()
        expect(page.locator('ol li')).to_have_count(1)
        page.screenshot(path=str(OUT/'v2-browser.png'))
        browser.close()
    passed('T7 Edge normal write, session switch, fixed acknowledgement, two anchors, ordinal, evidence, refresh')


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--ordinal-only',action='store_true',help='Run only the T5 Agent receipt regression')
    args=parser.parse_args()
    c,b=(Client('http://127.0.0.1:19080') for _ in range(2))
    c.register()
    ordinal_receipts(c)
    if args.ordinal_only:
        raise SystemExit(0)
    b.register()
    check=suite(c,b)
    negative_rules(b)
    browser_flow(c)
    proof=OUT/'v2-restart.json'
    subprocess.run(['pwsh','-File',str(ROOT/'scripts/evals/CaseMemoryRuntime.ps1'),'-Action','RestartAi',
                    '-PairedEvaluation','-ProofPath',str(proof)],check=True)
    check()
    passed('T7 same-jar restart and durable positions',**json.loads(proof.read_text(encoding='utf-8-sig')))
    (OUT/'v2-matrix.json').write_text(json.dumps(dict(commit=subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),
                                                       checks=checks),ensure_ascii=False,indent=2),encoding='utf8')
