"""Run with python tools/summary/matrix.py [build|basic|crash|errors|browser]. Only uses fixture ports."""
import concurrent.futures
import sys
from fixture import (ROOT, RUN, actions, app_env, calls, compose, http, json, os,
                     sql, start_app, start_model, stop, subprocess, threading, time, token, wait_result)
from urllib.request import Request, urlopen
from urllib.parse import quote

REPORT = ROOT / (RUN + ".json")
records = {}
processes = []
QUEUE = "ai.summary.v1.queue"
ROUTE = "ai.summary.v1"


def mark(case, tag, **details):
    rows = sql(f"""SELECT j.id,j.status,j.execution,j.result IS NOT NULL,
                 IFNULL(TIMESTAMPDIFF(MICROSECOND,j.submitted,j.started) DIV 1000,-1),
                 IFNULL(TIMESTAMPDIFF(MICROSECOND,j.submitted,j.finished) DIV 1000,-1),
                 e.id,e.state,e.attempts,IFNULL(e.reason,'-')
                 FROM ai_summary_job j JOIN ai_summary_event e ON e.job_id=j.id
                 WHERE j.content LIKE '{tag}%' ORDER BY j.id,e.execution""")
    records[case] = dict(calls={k:v for k,v in calls.items() if k.startswith(tag)},
                         rows=[line.split("\t") for line in rows.splitlines()], **details)
    REPORT.write_text(json.dumps(dict(run=RUN, cases=records), indent=2), encoding="utf-8")
    print(case, flush=True)


def until(fn, seconds=60):
    start = time.monotonic()
    while time.monotonic() - start < seconds:
        value = fn()
        if value:
            return value
        time.sleep(.25)
    raise TimeoutError(str(fn))


def app(port=34803, **settings):
    proc = start_app(port, **settings)
    processes.append(proc)
    return proc


def submit(tag,key=None,**kwargs):
    return http("summarize", {"content": tag, "maxLength": 200}, key or tag, **kwargs)


def job(reply):
    status, body = reply
    assert status == 200 and body["code"] == 200, reply
    return body["data"]["jobId"]


def success(j):
    data = wait_result(j)
    assert data["status"] == "success", data
    return data


def management(path, method="GET", data=None):
    req = Request("http://127.0.0.1:34673/api/" + path, method=method,
                  data=json.dumps(data).encode() if data is not None else None,
                  headers={"Authorization": "Basic Z3Vlc3Q6Z3Vlc3Q=", "Content-Type": "application/json"})
    with urlopen(req,timeout=10) as res:
        payload = res.read()
        return json.loads(payload) if payload else None


def duplicate(event):
    return management("exchanges/%2F/ai.exchange/publish","POST",
                      dict(properties={"delivery_mode":2}, routing_key=ROUTE,payload=event,payload_encoding="string"))


def basic():
    primary = app()
    secondary = app(34804)
    tag = "QA-" + RUN + "-A01"
    with concurrent.futures.ThreadPoolExecutor(20) as pool:
        replies = list(pool.map(lambda i: submit(tag,port=34803+i%2), range(20)))
    ids = {job(reply) for reply in replies}
    assert len(ids) == 1
    j = ids.pop()
    success(j)
    assert calls[tag] == 1
    mark("A01",tag, http=replies)

    tag = "QA-" + RUN + "-A02"
    j = job(http("summarize", {"content":tag}, tag))
    assert job(submit(tag)) == j
    replies = [http(path,body,tag) for path,body in [
        ("summarize",{"content":tag+" 🧪"}),
        ("summarize",{"content":tag,"maxLength":201}),
        ("summarize?model=glm-5",{"content":tag})]]
    assert [r[0] for r in replies] == [409]*3, replies
    second = job(submit(tag,user=2))
    assert second != j
    for k in ["!","x"*129,""]:
        assert http("summarize",{"content":tag},k)[0] == 400
    both = [job(submit(tag,key=k)) for k in [tag+"X",tag+"x",tag.ljust(128,"a")]]
    assert len(set(both)) == 3
    for item in [j,*both]: success(item)
    assert until(lambda: http("jobs/"+second,user=2)[1]["data"]["status"]=="success")
    mark("A02",tag,conflicts=replies)

    tag = "QA-" + RUN + "-A03"
    sql("CREATE TRIGGER qa_outbox BEFORE INSERT ON ai_summary_event FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture'")
    try:
        fail = submit(tag)
        assert fail[1]["code"] != 200
        assert sql(f"SELECT COUNT(*) FROM ai_summary_job WHERE content='{tag}'") == "0"
    finally:
        sql("DROP TRIGGER qa_outbox")
    j = job(submit(tag))
    assert job(submit(tag)) == j
    success(j)
    mark("A03",tag,failedReply=fail,rolledBackJobs=0)

    tag = "QA-" + RUN + "-A04"
    compose("stop","rabbit")
    try:
        ids = [job(submit(tag+str(i))) for i in range(20)]
        assert all(http("jobs/"+i)[1]["data"]["status"]=="queued" for i in ids)
    finally:
        start = time.monotonic()
        compose("start","rabbit")
    for i in ids: success(i)
    elapsed = time.monotonic()-start
    assert elapsed < 120 and all(calls[tag+str(i)]==1 for i in range(20))
    mark("A04",tag,budgetSeconds=120,recoverySeconds=elapsed)

    tag = "QA-" + RUN + "-A05"
    path = "bindings/%2F/e/ai.exchange/q/" + QUEUE
    binding = next(b for b in management(path) if b["routing_key"]==ROUTE)
    management(path+"/"+quote(binding["properties_key"],safe=""),"DELETE")
    try:
        j = job(submit(tag))
        state = until(lambda: sql(f"SELECT CONCAT(state,':',attempts) FROM ai_summary_event WHERE job_id='{j}' AND reason='unroutable'"))
        assert state.startswith("pending:")
    finally:
        management(path,"POST",{"routing_key":ROUTE,"arguments":{}})
    success(j)
    mark("A05-return",tag,whileUnroutable=state)
    compose("exec","-T","rabbit","rabbitmqctl","set_vm_memory_high_watermark","absolute","1")
    try:
        j = job(submit(tag+"blocked"))
        failure = until(lambda: sql(f"SELECT reason FROM ai_summary_event WHERE job_id='{j}' AND reason IS NOT NULL"),30)
        assert failure=="TimeoutException", failure
    finally:
        compose("exec","-T","rabbit","rabbitmqctl","set_vm_memory_high_watermark","0.4")
    success(j)
    mark("A05-timeout",tag+"blocked",blockedReason=failure)

    tag = "QA-" + RUN + "-A10"
    j = job(submit(tag))
    success(j)
    auth = []
    for mode in ["missing","stale","offline","restored"]:
        if mode == "stale":
            compose("exec","-T","redis","redis-cli","-n","1","set","ai:async:job:"+j,'{"status":"queued"}')
        if mode == "offline": compose("stop","redis")
        if mode == "restored": compose("start","redis")
        for uid,role,allowed in [(1,"user",True),(2,"user",False),(2,"admin",True)]:
            reply = http("jobs/"+j,user=uid,role=role)
            auth.append([mode,uid,role,reply])
            if allowed: assert reply[1]["data"]["status"]=="success"
            else: assert reply[1]["data"] is None and reply[1]["code"]!=200, reply
    mark("A10",tag,queries=auth)

    tag = "QA-" + RUN + "-A11"
    noKey = [job(http("summarize",{"content":tag})) for _ in range(2)]
    assert noKey[0]!=noKey[1]
    for j in noKey: success(j)
    # A compatibility producer shares the upgraded consumer and query implementation.
    stop(secondary)
    legacy = app(34804, AI_SUMMARY_ACCEPT="false", SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP="false")
    stop(primary)
    old = job(http("summarize", {"content":tag, "maxLength":200}, port=34804))
    assert not old.startswith("sum-")
    assert http("jobs/"+old,port=34804)[1]["data"]["status"]=="queued"
    backlog=management("queues/%2F/ai.model.request.queue")
    primary=app()
    success(old)
    assert http("jobs/"+old,user=2)[1]["data"] is None
    keyword = job(http("keywords",{"content":tag,"count":3}))
    keywordResult = wait_result(keyword)
    agent = job(http("agent/execute",{"task":"hello","dryRun":True}))
    agentResult = wait_result(agent)
    assert keywordResult["status"]=="success" and agentResult["status"]=="success",(keywordResult,agentResult)
    mark("A11",tag,oldSummary=old,queuedBeforeUpgrade=True,legacyQueue=backlog["name"],keyword=keywordResult,agentStatus=agentResult["status"])
    # Switch production back with a v1 job still running; read from rollback node.
    tag = "QA-" + RUN + "-A12-switch"
    stop(legacy)
    legacy=app(34804,AI_SUMMARY_ACCEPT="false")
    check_rollback_replays("QA-"+RUN+"-A12-replay")
    gate=threading.Event()
    actions[tag]=lambda n: 200 if n>1 or gate.wait(50) else 503
    j = job(submit(tag))
    until(lambda: calls[tag]==1)
    running_replay = submit(tag,port=34804)
    assert job(running_replay)==j and running_replay[1]["data"]["status"]=="running"
    assert calls[tag]==1
    stop(primary)
    gate.set()
    assert until(lambda: http("jobs/"+j,port=34804)[1]["data"]["status"]=="success",120)
    finished_replay = submit(tag,port=34804)
    assert job(finished_replay)==j and finished_replay[1]["data"]["status"]=="success"
    assert calls[tag] == int(sql(f"SELECT execution FROM ai_summary_job WHERE id='{j}'"))
    mark("A12-switch",tag,runningReplay=running_replay,finishedReplay=finished_replay)
    stop(legacy)


def check_rollback_replays(tag):
    def legacy_ids():
        return set(compose("exec","-T","redis","redis-cli","-n","1","--scan",
                           "--pattern","ai:async:job:*").splitlines())

    before = legacy_ids()
    original = job(submit(tag))
    success(original)
    replay = http("summarize", {"content":tag}, tag, port=34804)
    assert job(replay) == original and replay[1]["data"]["status"] == "success"
    failures = [
        (http("summarize", {"content":tag+" changed"}, tag, port=34804), 409),
        (http("summarize", {"content":tag,"maxLength":201}, tag, port=34804), 409),
        (http("summarize?model=glm-5", {"content":tag}, tag, port=34804), 409),
        (submit(tag, key=tag+"-new", port=34804), 503),
        (submit(tag, user=2, port=34804), 503),
        (http("summarize", {"content":tag}, "", port=34804), 400),
    ]
    for (status,body), expected in failures:
        assert status == expected and body["code"] == expected and body["data"] is None
    assert not (legacy_ids() - before)
    assert sql(f"SELECT COUNT(*) FROM ai_summary_job WHERE content LIKE '{tag}%'")=="1"
    assert sql(f"SELECT COUNT(*) FROM ai_summary_event WHERE job_id='{original}'")=="1"
    assert calls[tag]==1 and calls[tag+" changed"]==0
    mark("A12-replay",tag,original=original,replay=replay,errors=failures,newLegacyJobs=0)
    # The closed node's 503 did not reserve the key. Retry it on the open node.
    new = job(submit(tag, key=tag+"-new"))
    assert new != original
    success(new)
    assert job(submit(tag, key=tag+"-new", port=34804)) == new and calls[tag]==2


def errors():
    app()
    app(34804)
    tag = "QA-" + RUN + "-A12"
    for name,fn,expected,status in [
        ("transient",lambda n:503 if n==1 else 200,2,"success"),
        ("permanent",lambda n:400,1,"failed"),("exhaust",lambda n:503,3,"failed")]:
        actions[tag+name]=fn
        j=job(submit(tag+name))
        assert wait_result(j)["status"]==status and calls[tag+name]==expected
        mark("A12-"+name,tag+name)
    j=job(submit(tag+"rollback"))
    success(j)
    event=sql(f"SELECT id FROM ai_summary_event WHERE job_id='{j}'")
    sql(f"UPDATE ai_summary_job SET finished=NOW()-INTERVAL 49 HOUR WHERE id='{j}'")
    # Keep an old running job on the primary while the secondary runs its real cleanup.
    stop(processes[-1])
    gate = threading.Event()
    active_tag = tag + "active"
    actions[active_tag] = lambda _: 200 if gate.wait(50) else 503
    active = job(submit(active_tag))
    until(lambda: calls[active_tag] == 1)
    sql(f"UPDATE ai_summary_job SET submitted=NOW()-INTERVAL 72 HOUR WHERE id='{active}'")
    app(34804)
    assert http("jobs/"+active)[1]["data"]["status"] == "running"
    gate.set()
    success(active)
    mark("A12-keep-active",active_tag)
    until(lambda: sql(f"SELECT COUNT(*) FROM ai_summary_job WHERE id='{j}'")=="0")
    assert sql(f"SELECT COUNT(*) FROM ai_summary_event WHERE id='{event}'")=="0"
    assert duplicate(event)["routed"]
    new=job(submit(tag+"rollback"))
    assert new!=j
    success(new)
    assert calls[tag+"rollback"]==2
    mark("A12-clean",tag+"rollback",expired=j,replacement=new,lateEvent=event)


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8")
    start_model()
    try:
        mode=sys.argv[1] if len(sys.argv)>1 else "basic"
        if mode=="crash":
            from windows import crashes
            crashes(sys.modules[__name__])
        elif mode=="build":
            import shutil
            subprocess.run([shutil.which("mvn"), "-o", "-B", "-ntp", "-pl", "ai-service", "-am", "package"],
                           check=True,env=app_env())
        elif mode=="browser":
            app()
            tag="QA-"+RUN+"-browser"
            env=dict(os.environ,QA_SUMMARY_TAG=tag,QA_TOKEN=token(1,"user"))
            test=subprocess.run(["node","--test","tests/summary-live.test.mjs"],cwd="web",env=env,
                                capture_output=True,encoding="utf-8")
            print(test.stdout,flush=True)
            test.check_returncode()
            assert calls[tag]==2
            mark("A01-A11-editor",tag,browser=test.stdout)
        elif mode=="errors": errors()
        else: basic()
    finally:
        for proc in processes: stop(proc)
        print(REPORT, flush=True)
