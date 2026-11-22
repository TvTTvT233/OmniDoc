"""Loopback acceptance. Run against scripts/service-evals-runtime with no external models."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from urllib.request import Request
import base64
import json
import subprocess
import time
from pathlib import Path
from types import SimpleNamespace

from service_flows import Client, Journeys, ROOT

API = '/api/review-m0/impact/analyses'
CASES = '/api/review-m0/cases'
OLD = '截止日期：10月15日\n成绩单：须提交成绩单\n附件：须提交旧附件\n范围：本科生\n说明：甲\n说明：乙'
NEW = '成绩单：需提供成绩单\n截止日期：10月10日\n推荐信：须提交推荐信\n范围：本科生\n说明：丙\n说明：丁'


def notice(c, title, old=OLD, new=NEW):
    source = c.upload('notice.txt', old.encode())
    doc = c.api('POST', '/api/documents', {'title': title, 'fileId': source['fileId'], 'category': 'impact'})
    assert doc['content'].strip() == old
    path = '/api/documents/' + doc['id']
    c.api('PUT', path, {'expectedVersion': 1, 'contentFormat': 'PLAIN_TEXT', 'content': new, 'title': title})
    return doc['id'], source['fileId']


def analyze(c, doc):
    return c.api('POST', API, {'documentId': doc, 'oldVersion': 1, 'newVersion': 2})['analysis']


def bind(c, analysis, case, lines, additions):
    return c.api('PUT', API+'/'+analysis['id']+'/dependencies/'+case, {
        'expectedRevision': analysis['revision'], 'expectedBinding': 0,
        'scope': {'oldLines': lines, 'includesAdditions': additions}})['analysis']


def browser_flow(c, doc, case, url):
    from playwright.sync_api import sync_playwright, expect
    payload = c.token.split('.')[1]
    uid = json.loads(base64.urlsafe_b64decode(payload+'==='))['userId']
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel='msedge')
        page = browser.new_page()
        page.set_default_timeout(30000)
        page.goto(url+'/login')
        page.evaluate("([t,u])=>{localStorage.setItem('accessToken',t);localStorage.setItem('userId',u)}", [c.token, str(uid)])
        page.goto(url+'/review-m0')
        page.get_by_role('link', name='规则变更影响分析').click()
        page.get_by_label('通知', exact=True).select_option(doc)
        page.get_by_label('旧版', exact=True).select_option('1')
        page.get_by_label('新版', exact=True).select_option('2')
        page.get_by_role('button', name='生成候选差异').click()
        page.get_by_role('button', name='查看依据').first.click()
        expect(page.locator('.source .selected')).to_have_count(2)
        rows = page.locator('.change')
        rows.nth(2).get_by_label('决定').select_option('REJECT')
        # Reject the four uncertain fragments; the separate API journey re-pairs them.
        for row in rows.all():
            choice = row.get_by_label('决定')
            if choice.input_value() == 'UNCERTAIN':
                choice.select_option('REJECT')
        page.get_by_label('案例',exact=True).select_option(case)
        page.get_by_role('button',name='保存案例关联').click()
        page.get_by_role('button', name='确认决定并查看影响').click()
        expect(page.get_by_role('heading', name='案例影响', exact=True)).to_be_visible()
        analysis_url = page.url
        card = page.locator('article').filter(has_text='待复核').first
        card.get_by_role('button').first.click()
        card.get_by_role('link').click()
        expect(page).to_have_url(url+'/review-m0/'+case)
        page.reload()
        expect(page.get_by_role('heading', name='Synthetic service flow')).to_be_visible()
        page.goto(analysis_url)
        expect(page.get_by_role('heading', name='已确认的决定')).to_be_visible()
        page.reload()
        expect(page.locator('article').filter(has_text='待复核')).to_have_count(1)
        browser.close()


def material_wording_flow(c):
    before = '须提交成绩单\n须提交在读证明\n必须递交调研记录\n截止日期：10月15日'
    after = '在读证明为必交材料\n调研记录为可选材料\n成绩单为必交材料\n截止日期：10月10日'
    before += '\n须提供项目简报（2份）\n无需提交校外经历表\n仅住校生须提交住宿记录'
    after += '\n项目简报为必交材料（3份）\n须提交校外经历表\n全体学生须提交住宿记录'
    doc, _ = notice(c, '材料义务语义回归', before, after)
    a = analyze(c, doc)
    changes = a['preview']['changes']
    actual = {(r['oldLine'],r['newLine'],r['kind']) for r in changes}
    expected = {(1,3,'WORDING'),(2,1,'WORDING'),(3,2,'MATERIAL'),(4,4,'MATERIAL')}
    expected.update((n,n,'MATERIAL') for n in (5,6,7))
    assert actual == expected and len(changes)==len(expected), changes
    expected_status = {}
    for line, name in enumerate(['成绩单','在读证明','调研记录','截止日期','项目简报','校外经历表','住宿记录'], 1):
        case = c.api('POST', CASES, {'title': name, 'processingMode':'LOCAL_ONLY'}, status=201)['caseId']
        a = bind(c, a, case, [line], False)
        expected_status[case] = 'RETAIN' if line <= 2 else 'REVIEW'
    result = c.api('POST', API+'/'+a['id']+'/confirm',
                   {'expectedRevision':a['revision'], 'changes':changes})['analysis']['confirmed']
    assert {i['caseId']:i['status'] for i in result['impacts']} == expected_status
    ambiguous_doc, _ = notice(c, '待核对材料', '须提交计划书', '计划书另行通知')
    ambiguous = analyze(c, ambiguous_doc)
    pending = ambiguous['preview']['changes']
    assert pending and all(row['kind']=='UNCERTAIN' for row in pending)
    result_code, _ = c.call('POST',API+'/'+ambiguous['id']+'/confirm',
                            {'expectedRevision':ambiguous['revision'],'changes':pending},c.token)
    assert result_code == 400
    print('PASS material wording: 2 WORDING/RETAIN; 5 MATERIAL/REVIEW (optionality, deadline, count, negation, scope); unresolved requires adjudication')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--base', default='http://127.0.0.1:18080')
    parser.add_argument('--browser', action='store_true')
    parser.add_argument('--restart', action='store_true')
    parser.add_argument('--material-wording', action='store_true', help='Run the material semantics HTTP regression alone')
    args = parser.parse_args()
    semantic_user = Client(args.base)
    semantic_user.register()
    material_wording_flow(semantic_user)
    if args.material_wording:
        return
    c, stranger = Client(args.base), Client(args.base)
    c.register()
    stranger.register()
    # Real M0 publication, jobs, historical and current reports for the monitored case.
    journey = Journeys(c, stranger, SimpleNamespace(timeout=120), None)
    journey.review()
    alpha = c.api('GET', CASES)['items'][0]['caseId']
    case_base = CASES+'/'+alpha
    case_info = c.api('GET', case_base)
    snapshot_path = case_base+'/checklist-snapshots/'+case_info['currentChecklistSnapshotId']
    current_report = c.api('GET', case_base+'/reports/current')
    snapshot = c.api('GET', snapshot_path)
    first_job = journey.ids[0].split(':',1)[1]
    first_state = c.api('GET', case_base+'/jobs/'+first_job)
    historical_path = case_base+'/reports/'+first_state['resultRef']['resultId']
    historical = c.api('GET', historical_path)

    def new_case(name):
        return c.api('POST', CASES, {'title': name, 'processingMode':'LOCAL_ONLY'}, status=201)['caseId']
    beta, other_case, legacy = [new_case(n) for n in ['成绩单案例','其他通知案例','旧案例']]
    doc, file_id = notice(c,'奖学金通知')
    other_doc, _ = notice(c,'另一份通知')
    bind(c, analyze(c, other_doc), other_case,[1], True)
    a = analyze(c, doc)
    path = API+'/'+a['id']
    assert a['confirmed'] is None
    a = bind(c,a,alpha,[1],True)
    a = bind(c,a,beta,[2],False)
    expected = [(1,2,'MATERIAL'),(2,1,'WORDING'),(3,None,'REMOVED'),(None,3,'ADDED')]
    changes = a['preview']['changes']
    assert sorted(x['kind'] for x in changes) == sorted([r[2] for r in expected]+['UNCERTAIN']*4)
    decisions = [dict(oldLine=i,newLine=j,kind=k) for i,j,k in expected+[(5,6,'REJECT'),(6,5,'MATERIAL')]]
    for item in decisions[:4]:
        assert item in changes
    body = {'expectedRevision':a['revision'], 'changes':decisions}
    assert c.call('POST',path+'/confirm',dict(body,expectedRevision=0),c.token)[0] == 409
    confirmed = c.api('POST',path+'/confirm',body)['analysis']['confirmed']
    by_case = {i['caseId']:i for i in confirmed['impacts']}
    assert set(by_case) == {alpha,beta,legacy}
    assert by_case[alpha]['status']=='REVIEW' and {r['kind'] for r in by_case[alpha]['reasons']}=={'ADDED','MATERIAL'}
    assert by_case[beta]['status']=='RETAIN' and by_case[legacy]['status']=='VERIFY_LINK'
    assert c.api('POST',path+'/confirm',body)['analysis']['confirmed'] == confirmed
    doc_path = '/api/documents/'+doc
    c.api('PUT',doc_path,{'expectedVersion':2,'title':'第三版','contentFormat':'PLAIN_TEXT','content':'第三版正文'})
    assert c.api('GET',doc_path+'/versions/1/text').strip()==OLD
    assert c.api('GET',doc_path+'/versions/2/text')==NEW
    for method, target, data in [('GET',path,None),('POST',path+'/confirm',body),('GET',doc_path+'/versions/1/text',None),
                                 ('GET',case_base,None),('POST',API,a['versions'])]:
        assert stranger.call(method,target,data,stranger.token)[0] == 404
    file_request = Request(c.base+'/api/files/download/'+file_id, headers={'Authorization':'Bearer '+c.token})
    with c.opener.open(file_request,timeout=30) as downloaded:
        assert downloaded.read() == OLD.encode()
    assert c.api('GET',snapshot_path)==snapshot and c.api('GET',historical_path)==historical
    assert c.api('GET',case_base+'/reports/current')==current_report
    race = analyze(c,doc)
    race_path = API+'/'+race['id']+'/confirm'
    variants = [decisions, [dict(row,kind='REJECT') for row in decisions]]
    def submit(rows):
        return c.call('POST',race_path,{'expectedRevision':0,'changes':rows},c.token)[0]
    with ThreadPoolExecutor(max_workers=2) as workers:
        statuses = list(workers.map(submit,variants))
    assert sorted(statuses) == [200,409]
    winner = variants[statuses.index(200)]
    assert c.api('GET',API+'/'+race['id'])['analysis']['confirmed']['changes'] == winner
    if args.restart:
        proof = ROOT/'.local/service-runtime/impact-restart.private.json'
        subprocess.run(['pwsh','-File',str(ROOT/'scripts/service-evals-runtime/Restart-Ai.ps1'),'-ProofPath',str(proof)],check=True)
        deadline = time.monotonic()+90
        while time.monotonic() < deadline:
            if c.call('GET', path, token=c.token)[0]==200:
                break
            time.sleep(1)
    code, history = c.call('GET', API+'?documentId='+doc, token=c.token)
    assert code == 200 and any(h['id'] == a['id'] and h['confirmed'] for h in history)
    assert stranger.call('GET', API+'?documentId='+doc, token=stranger.token)[0] == 404
    saved = c.api('GET',path)['analysis']
    assert saved['confirmed']==confirmed and saved['preview']==a['preview'] and saved['versions']==a['versions']
    print('PASS A1 fixed matrix, ambiguity and manual re-pair')
    print('PASS A2 pinned v1/v2 after v3, read permission')
    print('PASS A3 explicit scopes, unrelated notice, unresolved legacy case')
    print('PASS A4 preview, reject, override, replay and competing decisions'
          + (', same-jar restart' if args.restart else ''))
    print('PASS A5 owner isolation, same original bytes, checklist and both reports')
    if args.browser:
        browser_flow(c,doc,alpha,'http://127.0.0.1:5173')
        print('PASS A6: Edge workbench through refresh')


if __name__=='__main__':
    main()
