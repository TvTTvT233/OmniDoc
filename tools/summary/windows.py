"""Crash and stale-writer cases. The debugger and DB clock controls exist only in the harness."""
import subprocess
import time
import os
from pathlib import Path
from fixture import ROOT, RUN, stop, calls, actions, sql, http, wait_result

def crashes(m):
    java = Path(os.environ["JAVA_HOME"]) / "bin"
    subprocess.run([str(java/"javac"),"--add-modules","jdk.jdi","-d",str(ROOT),
                    "tools/summary/Barrier.java"],check=True)

    def launch():
        return m.app(JDK_JAVA_OPTIONS="-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:34813")

    def barrier(case, cls, line):
        directory = ROOT/(RUN+case)
        directory.mkdir()
        source = next(Path("ai-service/src/main").rglob(cls+".java")).read_text(encoding="utf-8")
        number = next(i for i,s in enumerate(source.splitlines(),1) if line in s)
        with (directory/"debug.log").open("wb") as out:
            debug = subprocess.Popen([str(java/"java"),"--add-modules","jdk.jdi","-cp",str(ROOT),
                                     "Barrier","34813",cls,str(number),str(directory)],stdout=out,stderr=out)
        m.processes.append(debug)
        m.until((directory/"ready").exists,15)
        return directory

    def log_contains(fragment):
        return any(fragment in p.read_text(errors="replace") for p in ROOT.glob(RUN+"-*.log"))

    primary = launch()
    for case,cls,line,expected in [
        ("A06","SummaryDelivery","tx.executeWithoutResult(status -> settle",1),
        ("A07","SummaryWorker","channel.basicAck(tag",1),
        ("A08-before","SummaryWorker","if (task != null) execute(task)",1),
        ("A09","SummaryWorker","String encoded = json",2)]:
        tag="QA-"+RUN+"-"+case
        directory=barrier(case,cls,line)
        j=m.job(m.submit(tag))
        m.until((directory/"hit").exists)
        if case=="A06":
            m.success(j)  # Keep the publisher crash independent of a model-process crash.
        before=sql(f"SELECT status,execution,result IS NOT NULL FROM ai_summary_job WHERE id='{j}'")
        count=calls[tag]
        stop(primary)
        # Recovery uses the configured production lease and scan without forcing the clock.
        start=time.monotonic()
        primary=launch()
        result=m.success(j)
        event=sql(f"SELECT id FROM ai_summary_event WHERE job_id='{j}' ORDER BY execution LIMIT 1")
        if case=="A06":
            secondary=m.app(34804)
            assert m.duplicate(event)["routed"] and m.duplicate(event)["routed"]
            m.until(lambda: sql(f"SELECT state FROM ai_summary_event WHERE id='{event}'")=="sent")
            stop(secondary)
        assert calls[tag]==expected and result["result"]["summary"]=="generated-"+str(expected)
        if case=="A07":
            assert before.startswith("success") and count==1
            m.until(lambda: log_contains("event="+event+" redelivered=true claimed=false"))
        if case=="A08-before": assert count==0
        if case=="A09": assert before.startswith("running") and count==1
        m.mark(case,tag,stateAtKill=before,callsAtKill=count,recoverySeconds=time.monotonic()-start)

    tag="QA-"+RUN+"-A06-late"
    directory=barrier("confirm","SummaryDelivery","tx.executeWithoutResult(status -> settle")
    import threading
    gate=threading.Event()
    actions[tag]=lambda _: 200 if gate.wait(55) else 503
    j=m.job(m.submit(tag))
    m.until((directory/"hit").exists)
    secondary=m.app(34804)
    event=sql(f"SELECT id FROM ai_summary_event WHERE job_id='{j}'")
    m.until(lambda: sql(f"SELECT state FROM ai_summary_event WHERE id='{event}'")=="sent")
    assert m.duplicate(event)["routed"] and m.duplicate(event)["routed"]
    m.until(lambda: log_contains("event="+event+" redelivered=false claimed=false"))
    (directory/"release").touch()
    gate.set()
    assert m.success(j)["result"]["summary"]=="generated-1"
    m.until(lambda: log_contains("event="+event+" attempt=1 state=sent reason=null updated=0"))
    m.mark("A06-late",tag,staleSettleRows=0)
    stop(secondary)
    tag="QA-"+RUN+"-A08-late"
    directory=barrier("late","SummaryWorker","String encoded = json")
    j=m.job(m.submit(tag))
    m.until((directory/"hit").exists)
    secondary=m.app(34804)
    sql(f"UPDATE ai_summary_job SET lease_until=NOW(3) WHERE id='{j}'")
    assert m.success(j)["result"]["summary"]=="generated-2"
    (directory/"release").touch()
    def stale():
        return any("execution=1 committed=0" in line and j in line
                   for p in ROOT.glob(RUN+"-*.log") for line in p.read_text(errors="replace").splitlines())
    m.until(stale)
    m.mark("A08-late",tag,staleRows=0)
    stop(secondary)

    tag="QA-"+RUN+"-A12-write"
    directory=barrier("rollback","SummaryWorker","String encoded = json")
    j=m.job(m.submit(tag))
    m.until((directory/"hit").exists)
    sql(
        "DELIMITER //\nCREATE TRIGGER qa_result BEFORE UPDATE ON ai_summary_job FOR EACH ROW BEGIN IF NEW.status='success' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture'; END IF; END//\nDELIMITER ;")
    try:
        (directory/"release").touch()
        m.until(lambda: any("summary write unavailable" in p.read_text(errors="replace") for p in ROOT.glob(RUN+"-*.log")))
        before=sql(f"SELECT status,result IS NOT NULL FROM ai_summary_job WHERE id='{j}'")
        assert before=="running\t0"
    finally:
        sql("DROP TRIGGER qa_result")
    sql(f"UPDATE ai_summary_job SET lease_until=NOW(3) WHERE id='{j}'")
    assert m.success(j)["result"]["summary"]=="generated-2"
    m.mark("A12-write",tag,afterRollback=before)

    # Exercise all twelve real returns. Advance only the scheduled retry time.
    tag="QA-"+RUN+"-A05-exhaust"
    path="bindings/%2F/e/ai.exchange/q/"+m.QUEUE
    m.management(path+"/"+m.ROUTE,"DELETE")
    try:
        j=m.job(m.submit(tag))
        m.until(lambda: sql(f"SELECT reason FROM ai_summary_event WHERE job_id='{j}'")=="unroutable")
        for n in range(1,12):
            m.until(lambda: int(sql(f"SELECT attempts FROM ai_summary_event WHERE job_id='{j}'")) >= n)
            sql(f"UPDATE ai_summary_event SET due=NOW(3) WHERE job_id='{j}' AND state='pending' AND reason='unroutable' AND attempts={n}")
        assert wait_result(j)["status"]=="failed" and calls[tag]==0
        m.mark("A05-exhaust",tag,acceleratedDue=True)
    finally:
        m.management(path,"POST",{"routing_key":m.ROUTE,"arguments":{}})
