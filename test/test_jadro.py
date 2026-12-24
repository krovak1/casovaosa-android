"""Porovná jádro aplikace pro Android s programem pro počítač nad stejnými daty a napodobenými cloudy.

python3 test/test_jadro.py [složka programu pro počítač] – potřebuje JDK, sqlite-jdbc a program pro počítač (výchozí ../casovaosa).
"""
import json
import os
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PC = Path(sys.argv[1] if len(sys.argv) > 1 else ROOT.parent / "casovaosa").resolve()
sys.path.insert(0, str(PC / "tests"))
import test_vse as V  # noqa: E402
from casova_osa_app import cloud, config, geo, server  # noqa: E402
from casova_osa_app.db import DB  # noqa: E402

OUT, JDBC = Path(tempfile.mkdtemp()), os.environ.get("SQLITE_JDBC", "/usr/share/java/sqlite-jdbc.jar:/usr/share/java/slf4j-api.jar:/usr/share/java/slf4j-nop.jar")
SRC = [str(f) for f in (ROOT / "app/src/main/java/cz/marek/casovaosa").glob("*.java") if "import android" not in f.read_text()]
subprocess.run(["javac", "-encoding", "UTF-8", "-nowarn", "-d", OUT, *SRC, *map(str, (ROOT / "test").glob("*.java"))], check=True, stderr=subprocess.DEVNULL)


class Phone:
    def __init__(self, fakes=None):
        self.dir = Path(tempfile.mkdtemp())
        self.p = subprocess.Popen(["java", "-Duser.timezone=Europe/Prague", "-cp", f"{OUT}:{JDBC}", "cz.marek.casovaosa.Pocitac", self.dir, ROOT / "app/src/main/assets/web", *([fakes] if fakes else [])],
                                  stdout=subprocess.PIPE, stderr=open(self.dir / "err", "w"))
        self.url = f"http://127.0.0.1:{int(self.p.stdout.readline())}"

    def post(self, path, body):
        return urllib.request.urlopen(urllib.request.Request(self.url + path, data=body.encode()), timeout=60).read()

    def __call__(self, name, /, **a):
        r = json.loads(self.post("/api/" + name, json.dumps(a)))
        assert "error" not in r, r
        return r["ok"]

    def job(self, name, /, **a):
        assert self(name, **a)["job"]
        while (j := self("job"))["on"]:
            time.sleep(.02)
        assert j.get("ok"), (j, (self.dir / "err").read_text())
        return j["msg"]

    def load(self, *files):
        self.post("/test/files", "\n".join(map(str, files)))
        return self.job("import")


def norm(x):
    """15 a 15.0 je totéž, pořadí klíčů nehraje roli."""
    if isinstance(x, dict):
        return {k: norm(v) for k, v in x.items()}
    if isinstance(x, list):
        return [norm(v) for v in x]
    return round(float(x), 5) if isinstance(x, (int, float)) and not isinstance(x, bool) else x


def same(ph, db, what):
    a, b = norm(ph("days")), norm({"days": [[d, json.loads(s)] for d, s in db.sums()], "names": db.names(), "photos": [list(p) for p in db.photos()]})
    assert a["days"] == b["days"], (what, [(x, y) for x, y in zip(a["days"], b["days"]) if x != y][:1], len(a["days"]), len(b["days"]))
    assert sorted(map(str, a["photos"])) == sorted(map(str, b["photos"])), (what, a["photos"], b["photos"])
    assert sorted(map(str, a["names"])) == sorted(map(str, b["names"])), what
    for d, _ in db.sums():
        rec = db.day(d)
        x, y = norm(ph("day", d=d)), norm({"segs": rec["segs"], "track": geo.track(d, rec)})
        assert x == y, (what, geo.day_iso(d), x, y)


def test_import():
    gpx = '<?xml version="1.0"?><gpx xmlns="http://www.topografix.com/GPX/1/1"><trk><trkseg>' + "".join(f'<trkpt lat="{49 + k * .002:.4f}" lon="16.6"><ele>1</ele><time>2024-05-12T{8 + k // 60:02}:{k % 60:02}:00Z</time></trkpt>' for k in range(90)) + "</trkseg></trk></gpx>"
    jp = {"semanticSegments": [{"startTime": "2024-05-12T03:00:00+02:00", "endTime": "2024-05-12T05:00:00+02:00", "startTimeTimezoneUtcOffsetMinutes": 540, "visit": {"topCandidate": {"placeId": "T", "placeLocation": {"latLng": "35.6°, 139.7°"}}}},
                               {"startTime": "2024-05-12T03:00:00+02:00", "endTime": "2024-05-12T05:00:00+02:00", "timelinePath": [{"point": "35.6°, 139.7°", "time": "2024-05-12T03:10:00+02:00"}]}]}
    f = {"android": V.put("a.json", V.android), "ios": V.put("i.json", V.ios), "takeout": V.put("o.json", V.old), "records": V.put("r.json", V.recs), "tokio": V.put("t.json", jp), "gpx": V.put("g.gpx", gpx.encode())}
    for combo in [[k] for k in f] + [["takeout", "android"], ["records", "android", "ios"], ["gpx", "takeout"]]:
        ph, db = Phone(), DB(Path(tempfile.mkdtemp()) / "x.db")
        for k in combo:
            m = ph.load(f[k])
            db.add_days(geo.parse(f[k]))
        same(ph, db, combo)
        assert "Všechno už" in ph.load(f[combo[-1]]), (combo, m)
        ph.p.kill()
    ph = Phone()
    for bad in ("{", "[]", '{"a":1}', "<gpx>", "", '{"semanticSegments":[{"startTime"'):
        ph.post("/test/files", V.put("bad", bad.encode()))
        ph("import")
        while (j := ph("job"))["on"]:
            time.sleep(.02)
        assert j.get("error"), bad
    ph.load(f["android"])
    assert ph("export", d=V.D)["saved"].endswith("2024-05-12.gpx")
    x = (ph.dir / "casova-osa-2024-05-12.gpx").read_text()
    db = DB(Path(tempfile.mkdtemp()) / "x.db")
    db.add_days(geo.parse(f["android"]))
    assert x.count("<trkpt") == geo.to_gpx(V.D, db.day(V.D), lambda g: "").count("<trkpt") and "2024-05-12T06:00:00Z" in x
    ph.p.kill()


def test_cloud():
    srv = ThreadingHTTPServer(("127.0.0.1", 0), V.Fake)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    h = f"127.0.0.1:{srv.server_port}"
    cloud.GRAPH, cloud.PC_SCHEME = f"http://{h}/graph", "http"
    V.Fake.files.update({"thumb": (b"\xff\xd8\xffod" + b"." * 20, "1"), "foto": (V.jpeg() + b"\0" * 400000, "1"),
                         "odfoto": (V.jpeg(pad=60000) + b"\0" * 400000, "1"), "bezexif": (b"\xff\xd8\xff\xda" + b"x" * 50000, "1")})
    V.Fake.dirs.add("Fotky")
    pc = server.Core()
    pc.db = DB(Path(tempfile.mkdtemp()) / "pc.db")
    pc.svc["od"].acc, pc.svc["od"]._acc = {"refresh": "r", "user": "m"}, ("tok", time.time() + 9999)
    pc.svc["pc"].acc = {"token": "pt", "host": h, "user": "m"}
    pc.svc["dav"].acc = {"url": f"http://{h}/dav", "user": "já", "password": "tajné"}
    pc.db.add_days(geo.parse(V.put("a.json", V.android)))
    V.wait(pc, pc.do_scan({"src": "od", "path": "Fotky"}))
    V.wait(pc, pc.do_scan({"src": "pc", "path": "Foto"}))
    pc.do_name({"key": "A", "la": 49.2, "lo": 16.6, "name": "Doma"})
    for sid in ("od", "pc", "dav"):
        ph = Phone(h)
        ph.post("/test/acc/od", '{"refresh":"r","user":"m"}')
        ph.post("/test/acc/pc", json.dumps({"token": "pt", "host": h, "user": "m"}))
        ph.job("login", src="dav", url=f"http://{h}/dav/", user="já", password="tajné")
        folder = f"Vlastní {sid} x/dáta"
        assert ph("mkdir", src=sid, path=f"Vlastní {sid} x", name="dáta") == folder
        r = ph("folders", src=sid, path=f"Vlastní {sid} x", db=True)
        assert r == {"dirs": ["2024" if sid == "pc" else "dáta"], "db": False}, r
        pc.do_dbdir({"src": sid, "path": folder})
        ph("dbdir", src=sid, path=folder)
        ph("sync", src=sid)
        while (j := ph("job"))["on"]:
            time.sleep(.02)
        assert "databáze není" in j["error"], j
        V.wait(pc, pc.do_sync({"src": sid}))
        assert ph("folders", src=sid, path=folder, db=True)["db"]
        n = V.Fake.ver[0]
        assert "Z cloudu" in ph.job("sync", src=sid)
        assert V.Fake.ver[0] == n, "telefon jen stahoval"
        same(ph, pc.db, "počítač -> telefon přes " + sid)
        # změna v telefonu se dostane do počítače
        x = V.put("b.json", json.loads(json.dumps(V.android).replace("2024-05-1", f"2024-0{6 + ('od', 'pc', 'dav').index(sid)}-1")))
        ph.load(x)
        ph("name", key="B", la=1.5, lo=2.5, name="Z telefonu")
        ph.job("sync", src=sid)
        assert V.Fake.ver[0] == n + 1
        V.wait(pc, pc.do_sync({"src": sid}))
        assert V.Fake.ver[0] == n + 1
        same(ph, pc.db, "telefon -> počítač přes " + sid)
        ph.job("sync", src=sid)
        assert V.Fake.ver[0] == n + 1, "nesmí se to přetahovat"
        if sid != "dav":
            pid = {"od": "od:p1", "pc": "pc:foto"}[sid]
            assert urllib.request.urlopen(f"{ph.url}/photo?s=m&id={pid}").read()[:2] == b"\xff\xd8"
            assert urllib.request.urlopen(f"{ph.url}/photo?s=l&id={pid}").read()[:3] == b"\xff\xd8\xff" and ph("photoerror", id=pid, big=True) == ""
            if sid == "od":
                assert urllib.request.urlopen(f"{ph.url}/photo?s=l&id=od:p2").read() == b"\xff\xd8\xffm", "bez náhledu se zmenší originál"
                assert [p[2:5] for p in ph("days")["photos"] if p[0] == "od:p1"] == [[V.W, 49.2, -16.6]]
            before = {str(p) for p in norm(ph("days"))["photos"]}
            ph.job("scan", src=sid, path="Fotky" if sid == "od" else "Foto")
            assert {str(p) for p in norm(ph("days"))["photos"]} == before, "telefon musí číst fotky stejně jako počítač"
        ph.p.kill()
    srv.shutdown()


def test_ukazka():
    ph = Phone()
    ph("demo")
    d = ph("days")
    assert len(d["days"]) == 125 and len(d["photos"]) > 80 and ph("state")["demo"]
    assert urllib.request.urlopen(f"{ph.url}/photo?s=m&id={d['photos'][0][0]}").read()[:4] == b"<svg"
    ph("wipe")
    assert not ph("days")["days"]
    ph.p.kill()


if __name__ == "__main__":
    for n, f in list(globals().items()):
        if n.startswith("test_"):
            f()
            print("✔", n)
