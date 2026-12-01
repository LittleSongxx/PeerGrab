#!/usr/bin/env python3
"""Disposable Docker validation and controlled single-JVM/two-JVM comparison. Run under Linux/WSL."""
import argparse, concurrent.futures, http.client, json, os, pathlib, re, shutil, statistics
import subprocess, time, urllib.request, uuid, zipfile

ROOT = pathlib.Path(__file__).resolve().parents[2]
P = argparse.ArgumentParser()
P.add_argument("--output", type=pathlib.Path, required=True)
P.add_argument("--mysql-container", default="peergrab-hardening-mysql-20261126")
P.add_argument("--redis-container", default="peergrab-hardening-redis-20261126")
P.add_argument("--password", default=os.getenv("PEERGRAB_TEST_DB_PASSWORD", "peergrab-test-only"))
P.add_argument("--seconds", type=int, default=30)
P.add_argument("--skip-bench", action="store_true")
P.add_argument("--mq-blackhole", action="store_true")
A = P.parse_args()
OUT = A.output.resolve(); OUT.mkdir(parents=True, exist_ok=True)
DOCKER = ["docker", "--host", os.getenv("PEERGRAB_DOCKER_HOST", "unix:///var/run/docker.sock")]
RUN = "peergrab-topology-" + uuid.uuid4().hex[:8]
SCHEMA = RUN.replace("-", "_")
NETWORK = RUN
CONTAINERS = []
RESULT = {"schema":SCHEMA, "checks":[], "measurements":[],
          "load":"real reconciliation SQL + synthetic 4 MiB allocations every 30 ms, retained window 32 MiB",
          "budget":{"total_cpu":3,"total_container_memory_mib":1920,"total_max_heap_mib":1280},
          "measurement_seconds":A.seconds, "warmup_seconds":10, "order":["combined","split","split","combined"]}

def run(args, *, input=None, check=True):
    result=subprocess.run(args, input=input, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    if check and result.returncode:
        # Do not print the complete argv: Docker environment arguments may contain test credentials.
        raise RuntimeError(f"{args[0]} exited {result.returncode}:\n"+result.stdout[-8000:])
    return result

def docker(*args, **kwargs):
    return run(DOCKER+list(args), **kwargs)

def sql(statement):
    return docker("exec","-i","-e","MYSQL_PWD="+A.password,A.mysql_container,
                  "mysql","-uroot","-N","-B",input=statement+";\n").stdout.strip()

def persist():
    (OUT/"result.json").write_text(json.dumps(RESULT,ensure_ascii=False,indent=2),encoding="utf-8")

def get_http(port,path="/actuator/health/readiness"):
    with urllib.request.urlopen(f"http://127.0.0.1:{port}{path}", timeout=3) as response:
        return response.read().decode()

def ready(name,port,timeout=60):
    end=time.monotonic()+timeout
    while time.monotonic()<end:
        if docker("inspect","-f","{{.State.Running}}",name).stdout.strip()!="true":
            raise RuntimeError(name+" exited: "+docker("logs","--tail","35",name).stdout)
        try:
            if json.loads(get_http(port)).get("status")=="UP":return
        except Exception:pass
        time.sleep(0.5)
    raise RuntimeError(name+" readiness timeout: "+docker("logs","--tail","35",name).stdout)

def env():
    return [
        "SPRING_DATASOURCE_URL=jdbc:mysql://"+A.mysql_container+":3306/"+SCHEMA+"?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Shanghai",
        "SPRING_DATASOURCE_USERNAME=root", "SPRING_DATASOURCE_PASSWORD="+A.password,
        "SPRING_DATA_REDIS_HOST="+A.redis_container,"SPRING_DATA_REDIS_PORT=6379",
        "SPRING_DATA_REDIS_DATABASE=12","PEERGRAB_AUTH_MODE=session","TZ=Asia/Shanghai"]

def start(mode, *, load=False, port=18282, maintenance=True, mismatch=False, mq=False):
    name=RUN+"-"+mode+"-"+uuid.uuid4().hex[:4]
    cpu,memory,heap={"api":("2","1152m","768m"),"worker":("1","768m","512m"),"combined":("3","1920m","1280m")}[mode]
    args=["run","-d","--name",name,"--network",NETWORK,"--label","org.peergrab.test.disposable=true",
          "--cpus",cpu,"--memory",memory,"--memory-swap",memory,
          "-v",str(ROOT)+":/workspace:ro","-v",str(OUT)+":/harness:ro"]
    if mode in ("api","combined"):args+=["-p","127.0.0.1:18280:8080"]
    if mode in ("worker","combined"):args+=["-p",f"127.0.0.1:{port}:8082"]
    settings=env()+["TOPOLOGY_LOAD="+str(load).lower(),"PEERGRAB_WORKER_ROLES_MAINTENANCE="+str(maintenance).lower()]
    if mq:settings+=["TOPOLOGY_MQ=true","PEERGRAB_MQ_ENDPOINTS="+RUN+"-blackhole:8081"]
    if mismatch:settings+=["PEERGRAB_SETTLE_COMMISSION_RATE=0.07"]
    for setting in settings:args+=["-e",setting]
    args+=["eclipse-temurin:21-jre-alpine","java","-Xms128m","-Xmx"+heap,
           "-Xlog:gc","-cp","/harness/classes:/harness/api/BOOT-INF/classes:/harness/worker/BOOT-INF/classes:/harness/api/BOOT-INF/lib/*:/harness/extra/*",
           "TopologyHarness",mode]
    docker(*args);CONTAINERS.append(name)
    return name

def stop(name, kill=False):
    docker("kill" if kill else "stop",name,check=False)
    (OUT/(name+".log")).write_text(docker("logs",name,check=False).stdout,encoding="utf-8")
    docker("rm","-f",name,check=False)
    if name in CONTAINERS:CONTAINERS.remove(name)

def measure(seconds, rate=100):
    samples=[];errors=[];start_at=time.perf_counter()
    def request(_):
        begin=time.perf_counter()
        try:
            connection=http.client.HTTPConnection("127.0.0.1",18280,timeout=5)
            connection.request("GET","/api/errands?campusId=1&limit=20",headers={"X-User-Id":"1001"})
            response=connection.getresponse();body=json.loads(response.read());connection.close()
            if response.status!=200 or body.get("code")!="OK":raise RuntimeError(str(body)[:160])
            return (time.perf_counter()-begin)*1000,None
        except Exception as error:return (time.perf_counter()-begin)*1000,str(error)
    with concurrent.futures.ThreadPoolExecutor(max_workers=32) as executor:
        futures=[]
        for n in range(seconds*rate):
            delay=start_at+n/rate-time.perf_counter()
            if delay>0:time.sleep(delay)
            futures.append(executor.submit(request,n))
        for future in futures:
            elapsed,error=future.result();samples.append(elapsed)
            if error:errors.append(error)
    values=sorted(samples)
    return {"requests":len(values),"errors":len(errors),"error_examples":errors[:3],
            "achieved_rps":len(values)/(time.perf_counter()-start_at),
            "p50_ms":statistics.median(values),"p95_ms":values[int(.95*(len(values)-1))],
            "p99_ms":values[int(.99*(len(values)-1))],"max_ms":max(values)}

try:
    for container in (A.mysql_container,A.redis_container):
        label=docker("inspect","-f",'{{index .Config.Labels "org.peergrab.test.disposable"}}',container).stdout.strip()
        if label!="true":raise RuntimeError("Refusing non-disposable middleware: "+container)
    docker("network","create",NETWORK)
    for container in (A.mysql_container,A.redis_container):docker("network","connect",NETWORK,container)
    sql("CREATE DATABASE "+SCHEMA+" CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci")
    for role,module in (("api","peergrab-bootstrap"),("worker","peergrab-worker")):
        jar=ROOT/module/"target"/(module+"-1.0.0-SNAPSHOT.jar")
        with zipfile.ZipFile(jar) as z:z.extractall(OUT/role)
    (OUT/"classes").mkdir(exist_ok=True);(OUT/"extra").mkdir(exist_ok=True)
    for jar in (OUT/"worker/BOOT-INF/lib").glob("*.jar"):
        if not (OUT/"api/BOOT-INF/lib"/jar.name).exists():shutil.copy2(jar,OUT/"extra"/jar.name)
    cp=":".join(str(OUT/p) for p in ("api/BOOT-INF/classes","worker/BOOT-INF/classes","api/BOOT-INF/lib/*","extra/*"))
    run(["javac","--release","21","-cp",cp,"-d",str(OUT/"classes"),str(ROOT/"bench/topology/TopologyHarness.java")])
    migration=["run","--rm","--network",NETWORK,"--memory","384m","--cpus","0.5","-v",str(ROOT)+":/workspace:ro"]
    for setting in env():migration+=["-e",setting]
    migration+=["eclipse-temurin:21-jre-alpine","java","-Xmx192m","-jar",
                "/workspace/peergrab-bootstrap/target/peergrab-bootstrap-1.0.0-SNAPSHOT.jar",
                "--peergrab.migration.only=true","--spring.flyway.enabled=true"]
    migrated=docker(*migration);(OUT/"migration.log").write_text(migrated.stdout,encoding="utf-8")
    assert sql("SELECT MAX(CAST(version AS UNSIGNED)) FROM "+SCHEMA+".flyway_schema_history")=="15"
    assert sql("SELECT COUNT(*) FROM "+SCHEMA+".runtime_contract_member")=="0"
    RESULT["checks"].append("standalone schema migration V15; no API/Worker contract member started");persist()
    print("Migration passed",flush=True)

    api=start("api");ready(api,18280)
    worker=start("worker");ready(worker,18282)
    second=start("worker",port=18283,maintenance=False);ready(second,18283)
    metrics=get_http(18283,"/actuator/prometheus")
    assert 'scheduler="maintenanceTaskScheduler"' not in metrics
    assert 'scheduler="paymentScheduler"' in metrics
    RESULT["checks"].append("two Worker JVMs ready; maintenance-disabled instance keeps critical lanes")
    bad=start("worker",port=18284,mismatch=True)
    for _ in range(60):
        if docker("inspect","-f","{{.State.Running}}",bad).stdout.strip()!="true":break
        time.sleep(.5)
    assert docker("inspect","-f","{{.State.Running}}",bad).stdout.strip()=="false"
    assert "Shared business contract differs" in docker("logs",bad).stdout
    RESULT["checks"].append("effective configuration drift rejected at startup");stop(bad)
    stop(worker,kill=True);stop(second,kill=True)
    # Abruptly stopped members are deliberately retained until their leases expire.
    assert json.loads(get_http(18280)).get("status")=="UP"
    event="topology-"+uuid.uuid4().hex
    task=int(sql("SELECT MIN(id) FROM "+SCHEMA+".errand"))
    sql(f"INSERT INTO {SCHEMA}.fund_event_outbox(biz_no,event_type,errand_id,publisher_id,runner_id,amount_cents,commission_cents) VALUES('{event}','SETTLED',{task},1001,2001,100,5)")
    assert sql(f"SELECT status FROM {SCHEMA}.fund_event_outbox WHERE biz_no='{event}'")=="PENDING"
    worker=start("worker");ready(worker,18282)
    deadline=time.monotonic()+30
    while time.monotonic()<deadline:
        if sql(f"SELECT status FROM {SCHEMA}.fund_event_outbox WHERE biz_no='{event}'")=="SENT":break
        time.sleep(.5)
    assert sql(f"SELECT status FROM {SCHEMA}.fund_event_outbox WHERE biz_no='{event}'")=="SENT"
    assert sql(f"SELECT COUNT(*) FROM {SCHEMA}.notification WHERE msg_key='{event}:pub'")=="1"
    sql(f"UPDATE {SCHEMA}.fund_event_outbox SET status='PENDING', next_retry_at=NOW(3) WHERE biz_no='{event}'")
    time.sleep(4)
    assert sql(f"SELECT COUNT(*) FROM {SCHEMA}.notification WHERE msg_key='{event}:pub'")=="1"
    RESULT["checks"].append("Worker SIGKILL leaves API ready; durable notification resumes and replay stays idempotent")
    persist();print("Crash/recovery, roles and contract checks passed",flush=True)
    stop(worker);stop(api)

    if A.mq_blackhole:
        # Use a fresh schema: do not bypass live-contract lease checks to change MQ semantics.
        old_schema=SCHEMA; SCHEMA += "_mq"
        RESULT["mq_fault_schema"]=SCHEMA
        sql("CREATE DATABASE "+SCHEMA+" CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci")
        docker(*[arg.replace("/"+old_schema+"?", "/"+SCHEMA+"?") for arg in migration])
        blackhole=RUN+"-blackhole"
        server="import socketserver,time; H=type('H',(socketserver.BaseRequestHandler,),{'handle':lambda self:time.sleep(600)}); socketserver.ThreadingTCPServer(('0.0.0.0',8081),H).serve_forever()"
        docker("run","-d","--name",blackhole,"--network",NETWORK,"--memory","96m","--cpus","0.2",
               "--label","org.peergrab.test.disposable=true","python:3.11-slim","python","-u","-c",server)
        CONTAINERS.append(blackhole)
        api=start("api",mq=True);ready(api,18280)
        worker=start("worker",mq=True);ready(worker,18282)
        task=int(sql("SELECT MIN(id) FROM "+SCHEMA+".errand"))
        sql(f"UPDATE {SCHEMA}.errand SET status='DELIVERED',grabber_id=2001,version=version+1,auto_settle_deadline_at=DATE_SUB(NOW(3),INTERVAL 1 SECOND) WHERE id={task}")
        end=time.monotonic()+30
        while time.monotonic()<end:
            if sql(f"SELECT status FROM {SCHEMA}.errand WHERE id={task}")=="SETTLED":break
            time.sleep(.5)
        assert sql(f"SELECT status FROM {SCHEMA}.errand WHERE id={task}")=="SETTLED"
        time.sleep(12)  # MQ metadata/send has an outstanding blackholed RPC.
        assert json.loads(get_http(18280)).get("status")=="UP"
        assert sql(f"SELECT status FROM {SCHEMA}.fund_event_outbox WHERE biz_no='settle:{task}'")=="PENDING"
        assert sql(f"SELECT SUM(CASE WHEN direction='CREDIT' THEN amount ELSE -amount END) FROM {SCHEMA}.wallet_ledger WHERE biz_no='settle:{task}'")=="0"
        metrics=get_http(18282,"/actuator/prometheus")
        ages=re.findall(r'peergrab_worker_scheduler_heartbeat_age_seconds\{[^\n]*scheduler="fastTaskScheduler"[^\n]*\} ([0-9.eE+-]+)',metrics)
        assert ages and float(ages[0])<15, ages
        RESULT["checks"].append("MQ TCP blackhole: automatic settlement commits, balanced ledger, API ready, fast lane alive, unsent event stays durable")
        persist();print("MQ blackhole isolation passed",flush=True)
        stop(worker,kill=True);stop(api,kill=True);stop(blackhole,kill=True)
        SCHEMA=old_schema

    if not A.skip_bench:
        for number,mode in enumerate(RESULT["order"],1):
            names=[]
            if mode=="combined":
                names=[start("combined",load=True)];ready(names[0],18280);ready(names[0],18282)
            else:
                names=[start("api"),start("worker",load=True)];ready(names[0],18280);ready(names[1],18282)
            time.sleep(10)
            result=measure(A.seconds);result.update({"round":number,"topology":mode})
            RESULT["measurements"].append(result);persist()
            print(json.dumps(result),flush=True)
            for name in names:stop(name,kill=True)
            assert result["errors"]==0, "Invalid measurement: HTTP/business failures"
        assert all(x["errors"]==0 for x in RESULT["measurements"]), "HTTP/business failures during comparison"
    RESULT["complete"]=True;persist()
finally:
    for name in list(CONTAINERS):stop(name,kill=True)
    for container in (A.mysql_container,A.redis_container):docker("network","disconnect",NETWORK,container,check=False)
    docker("network","rm",NETWORK,check=False)
    persist()
