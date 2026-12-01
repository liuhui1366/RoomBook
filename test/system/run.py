"""Run packaged RoomBook on a private disposable MySQL database; requires Docker and OpenSSL."""
import argparse
import base64
import csv
import hashlib
import json
import math
from collections import Counter
from datetime import datetime, timedelta, timezone
from pathlib import Path
import secrets
import subprocess
import tempfile
import time
from urllib.request import Request, urlopen
from urllib.parse import urlencode
from uuid import uuid4

HERE = Path(__file__).resolve().parent
K6 = "grafana/k6:1.0.0"
JDK = "maven:3.9-eclipse-temurin-17"


def command(*args, stdin=None):
    result = subprocess.run(list(map(str, args)), input=stdin, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if result.returncode:
        raise RuntimeError((result.stdout + result.stderr)[-4000:])
    return result.stdout.strip()


def until(check, seconds=90):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if check():
            return
        time.sleep(.25)
    raise RuntimeError(f"Timed out waiting for {check}")


class Lab:
    def __init__(self, directory, image):
        self.dir = directory
        self.image = image
        self.prefix = "roomqa-" + uuid4().hex[:10]
        self.db = self.prefix + "-db"
        self.owned = set()
        self.urls = {}

    def start(self, role, *args):
        name = self.prefix + "-" + role
        command("docker", "run", "-d", "--name", name, *args)
        self.owned.add(name)

    def stop(self, role):
        name = self.prefix + "-" + role
        if name in self.owned:
            command("docker", "rm", "-f", name)
            self.owned.remove(name)

    def cleanup(self):
        for name in sorted(self.owned, key=lambda n: n == self.db):
            command("docker", "rm", "-f", name)

    def shared(self):
        return ["--network", "container:" + self.db, "-v", str(self.dir) + ":/qa",
                "-v", str(HERE) + ":/scripts:ro"]

    def sql(self, query):
        return command("docker", "exec", "-i", self.db, "mysql", "-N", "-B", "-uqa", "-ptest-only", "qa", stdin=query)

    def database(self):
        self.start("db", "--tmpfs", "/var/lib/mysql", "--cpus=2", "--memory=1g",
                   "-p", "127.0.0.1::8081", "-p", "127.0.0.1::8082", "-e", "MYSQL_DATABASE=qa",
                   "-e", "MYSQL_USER=qa", "-e", "MYSQL_PASSWORD=test-only", "-e", "MYSQL_RANDOM_ROOT_PASSWORD=yes", "mysql:8.4")
        def ready():
            try:
                return self.sql("SELECT 1") == "1"
            except RuntimeError:
                return False
        until(ready)
        for node in (1, 2):
            address = command("docker", "port", self.db, str(8080 + node) + "/tcp")
            self.urls[node] = "http://" + address

    def app(self, node, mail):
        rmi = 9100 + node
        jmx = (f"-Dcom.sun.management.jmxremote.port={rmi} -Dcom.sun.management.jmxremote.rmi.port={rmi} "
               "-Dcom.sun.management.jmxremote.host=127.0.0.1 -Djava.rmi.server.hostname=127.0.0.1 "
               "-Dcom.sun.management.jmxremote.authenticate=false -Dcom.sun.management.jmxremote.ssl=false")
        self.start(str(node), *self.shared(), "--cpus=2", "--memory=600m",
                   "-e", "JAVA_TOOL_OPTIONS=-Xms128m -Xmx256m " + jmx, "-e", "SERVER_ADDRESS=0.0.0.0",
                   "-e", "ROOMBOOK_PORT=" + str(8080+node), "-e", "ROOMBOOK_MYSQL_USER=qa", "-e", "ROOMBOOK_MYSQL_PASSWORD=test-only",
                   "-e", "ROOMBOOK_MYSQL_URL=jdbc:mysql://127.0.0.1/qa?allowPublicKeyRetrieval=true&useSSL=false",
                   "-e", "SSL_CERT_FILE=/qa/mail.crt", "-e", "ROOMBOOK_SMTP_HOST=localhost", "-e", "ROOMBOOK_SMTP_PORT=2465",
                   "-e", "ROOMBOOK_SMTP_USER=qa", "-e", "ROOMBOOK_SMTP_PASSWORD=test-only", "-e", "ROOMBOOK_SMTP_FROM=qa@local.test",
                   self.image, "--spring.datasource.hikari.maximum-pool-size=4","--spring.datasource.hikari.register-mbeans=true",
                   "--roombook.mail.poll-ms=250","--roombook.jobs.enabled="+str(mail).lower())
        def ready():
            try:
                with urlopen(self.urls[node]+"/assistant", timeout=2) as response:
                    return response.status == 200
            except OSError:
                return False
        try:
            until(ready)
        except RuntimeError as exc:
            logs = subprocess.run(["docker","logs","--tail","30",self.prefix+"-"+str(node)],
                                  capture_output=True,text=True,errors="replace")
            raise RuntimeError("Application startup failed: "+logs.stdout+logs.stderr) from exc

    def api(self, node, token, path, **fields):
        request = Request(self.urls[node]+"/api/"+path, data=urlencode(fields).encode(), headers={
            "Authorization": "Bearer "+token, "Content-Type": "application/x-www-form-urlencoded"})
        with urlopen(request, timeout=10) as response:
            return json.load(response)["data"]

    def actor(self, name, admin=False):
        token = secrets.token_urlsafe(32)
        digest = base64.b64encode(hashlib.sha256(token.encode()).digest()).decode()
        self.sql(f"INSERT INTO accounts(username,salt,verifier,is_admin) VALUES ('{name}','-','-',{int(admin)});"
                 f"INSERT INTO login_sessions VALUES ('{digest}','{name}',{int(time.time()+3600)*1000});")
        return token


def mail_test(lab):
    config = lab.dir / "openssl.cnf"
    config.write_text("[req]\ndistinguished_name=subject\n[subject]\n",encoding="ascii")
    command("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj","/CN=localhost",
            "-config",config,
            "-addext","subjectAltName=DNS:localhost", "-keyout",lab.dir/"mail.key","-out",lab.dir/"mail.crt")
    mode = lab.dir / "mode"
    mode.write_text("hold")
    lab.start("smtp", *lab.shared(), "python:3.12-alpine", "python", "/scripts/smtp_fixture.py")
    lab.app(1, True)
    user = lab.actor("mailuser")
    admin = lab.actor("mailadmin", True)
    lab.api(1,user,"profile/email",email="recipient@local.test")
    day = (datetime.now(timezone(timedelta(hours=8))).date()+timedelta(days=1)).isoformat()

    def book(node, hour):
        saved = lab.api(node,user,"bookings",room=1,date=day,start=f"{hour}:00",end=f"{hour}:30",attendees=1)
        return lab.sql(f"SELECT id FROM notices WHERE booking='{saved['id']}' AND kind='BOOKED'")

    def state(notice):
        return lab.sql(f"SELECT CONCAT(state,':',attempts) FROM notices WHERE id='{notice}'")

    crash = book(1,10)
    until(lambda: (lab.dir/"holding").exists())
    assert state(crash) == "SENDING:0"
    lab.stop("1")
    mode.write_text("ok")
    lab.app(2, True)
    until(lambda: state(crash)=="SENT:1")
    lab.app(1, True)
    race = book(2,11)
    until(lambda: state(race)=="SENT:1")

    mode.write_text("fail")
    retry = book(1,12)
    until(lambda: state(retry)=="QUEUED:1")
    def remaining(notice):
        return int(lab.sql(f"SELECT TIMESTAMPDIFF(SECOND,NOW(),delivery_due) FROM notices WHERE id='{notice}'"))
    assert 0 < remaining(retry) <= 30
    mode.write_text("ok")
    until(lambda: state(retry)=="SENT:2")

    mode.write_text("fail")
    dead = book(2,13)
    for count, backoff in enumerate((30,60,120), 1):
        until(lambda: state(dead)==f"QUEUED:{count}")
        assert 0 < remaining(dead) <= backoff
        # Advance only this test notice's deadline to exercise the complete retry budget.
        lab.sql(f"UPDATE notices SET delivery_due=NOW() WHERE id='{dead}'")
    until(lambda: state(dead)=="DEAD:4")
    mode.write_text("ok")
    lab.api(1,admin,"admin/dead-letters/replay",id=dead)
    until(lambda: state(dead)=="SENT:1")
    received = Counter((lab.dir/"received").read_text().splitlines())
    assert received == Counter(f"<{key}@roombook.local>" for key in (crash,race,retry,dead)), received
    lab.stop("1")
    lab.stop("2")
    lab.stop("smtp")
    return {"smtp_messages":sum(received.values()),"unique_message_ids":len(received),
            "expired_claim_recovered":True,"transient_failure_retried":True,"dead_letter_replayed":True}


def load_fixture(lab):
    today = datetime.now(timezone(timedelta(hours=8))).date()
    days = [(today+timedelta(days=n)).isoformat() for n in range(1,25)]
    users = [[lab.actor(f"load_{g}_{i}") for i in range(12)] for g in range(5)]
    rooms = {}
    for phase, mode in enumerate(("hot","same_room","spread"),1):
        rooms[mode] = [phase*1000 + 12*g for g in range(5)]
        values = [f"({base+i},'Lab {base+i}',12)" for base in rooms[mode] for i in range(12)]
        lab.sql("INSERT INTO rooms(id,label,capacity) VALUES "+",".join(values))
    fixture = dict(days=days,users=users,rooms=rooms)
    (lab.dir/"fixture.json").write_text(json.dumps(fixture))
    return fixture


def locks(lab):
    lines = lab.sql("SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_waits','Innodb_row_lock_time')")
    return {key:int(value) for key,value in (line.split() for line in lines.splitlines())}


def check_database(lab, fixture, mode):
    bases = fixture["rooms"][mode][:-1]
    expected = Counter()
    for base in bases:
        for day in fixture["days"]:
            for i in range(1 if mode=="hot" else 12):
                room = base+i if mode=="spread" else base
                minute = 540+i*30 if mode=="same_room" else 540
                expected[(str(room),day,str(minute),str(minute+30),str(minute))] += 1
    rows = lab.sql(f"SELECT b.room,b.booked_day,b.first_min,b.last_min,s.minute_of_day FROM bookings b "+
                   "LEFT JOIN slots s ON b.id=s.booking AND b.room=s.room AND b.booked_day=s.booked_day "+
                   f"WHERE b.room BETWEEN {bases[0]} AND {bases[-1]+11}")
    assert Counter(tuple(r.split("\t")) for r in rows.splitlines()) == expected, "Unexpected booking or slot"
    count = sum(expected.values())
    anomalies = lab.sql("SELECT b.id FROM bookings b LEFT JOIN notices n ON n.booking=b.id AND n.kind='BOOKED' "+
                        f"WHERE b.room BETWEEN {bases[0]} AND {bases[-1]+11} GROUP BY b.id HAVING COUNT(n.id)<>1")
    assert not anomalies, "Missing or duplicate booking notification"
    return count


def summarize(lab, mode, fixture, before, after):
    samples = []
    codes = Counter()
    for line in (lab.dir/"metrics.json").read_text().splitlines():
        point = json.loads(line)
        if point["type"] != "Point" or point["metric"] != "http_req_duration":
            continue
        p = point["data"]
        end = datetime.fromisoformat(p["time"].replace("Z","+00:00")).timestamp()*1000
        samples.append((end-p["value"],end,p["value"]))
        codes[p["tags"]["status"]] += 1
    start, end = min(s[0] for s in samples), max(s[1] for s in samples)
    elapsed = (end-start)/1000
    durations = sorted(s[2] for s in samples)
    with (lab.dir/"pool.csv").open() as f:
        pool = [(int(a),int(b)) for t,a,b in csv.reader(f) if start <= int(t) <= end]
    committed = check_database(lab,fixture,mode)
    assert pool and len(samples)==1152 and codes["201"]==committed
    return dict(requests=len(samples),seconds=round(elapsed,3),requests_per_second=round(len(samples)/elapsed,1),
                p95_ms=round(durations[math.ceil(.95*len(samples))-1],2),http_status=dict(codes),
                matched_bookings_slots_notices=committed,
                innodb_row_lock_waits=after["Innodb_row_lock_waits"]-before["Innodb_row_lock_waits"],
                innodb_total_row_lock_wait_ms=after["Innodb_row_lock_time"]-before["Innodb_row_lock_time"],
                hikari_peak_waiters_per_instance=[max(col) for col in zip(*pool)],pool_samples=len(pool))


def load_test(lab):
    lab.app(1,False)
    lab.app(2,False)
    fixture = load_fixture(lab)
    lab.start("pool",*lab.shared(),JDK,"java","/scripts/PoolSample.java")
    until(lambda: (lab.dir/"pool.csv").exists() and (lab.dir/"pool.csv").stat().st_size>0)
    result = {}
    def run_k6(mode, warm):
        command("docker","run","--rm","--cpus=2",*lab.shared(),"--user","0",
                "-e","MODE="+mode,"-e","WARMUP="+("yes" if warm else "no"),K6,"run","--quiet",
                "--out","json=/qa/metrics.json","/scripts/booking_load.js")
    for mode in fixture["rooms"]:
        run_k6(mode,True)
    for mode in fixture["rooms"]:
        before = locks(lab)
        run_k6(mode,False)
        result[mode] = summarize(lab,mode,fixture,before,locks(lab))
        print(mode,result[mode],flush=True)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image",required=True)
    parser.add_argument("--case",choices=("mail","load","all"),default="all")
    parser.add_argument("--report",type=Path,required=True)
    args = parser.parse_args()
    report = {"started_utc":datetime.now(timezone.utc).isoformat(),
              "docker":command("docker","info","--format","{{.ServerVersion}} / {{.NCPU}} CPUs / {{.MemTotal}} bytes"),
              "image_id":command("docker","image","inspect",args.image,"--format","{{.Id}}")}
    for name, test in (("mail",mail_test),("load",load_test)):
        if args.case not in ("all",name):
            continue
        with tempfile.TemporaryDirectory(prefix="roombook-qa-") as temp:
            lab = Lab(Path(temp),args.image)
            try:
                lab.database()
                report[name] = test(lab)
                print(name,"passed",flush=True)
            finally:
                lab.cleanup()
    args.report.write_text(json.dumps(report,indent=2)+"\n",encoding="utf-8")
    print(args.report,flush=True)


if __name__=="__main__":
    main()
