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
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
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
    core = server.Core.__new__(server.Core)
    core.db = db
    r = {"from": -9999, "to": 99999}
    assert norm(ph("year", **r)) == norm(core.do_year(r)), (what, "roční trasy")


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


def test_nazvy():
    """Názvy míst: otevřený den první, tempo, vypnutí, neznámé místo, předání jinému zařízení."""
    hits = []

    class N(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def do_GET(self):
            la = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)["lat"][0]
            hits.append((la, time.monotonic(), self.headers["User-Agent"]))
            b = json.dumps({"error": "Unable to geocode"} if la == "3.0" else {"name": "Krám", "address": {"road": "Ulice", "house_number": la, "city": "Brno"}}).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(b)))
            self.end_headers()
            self.wfile.write(b)
    srv = ThreadingHTTPServer(("127.0.0.1", 0), N)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    src = (ROOT / "app/src/main/java/cz/marek/casovaosa/Names.java").read_text()
    assert "FAST = 1100, SLOW = 15000" in src, "pravidla Nominatim: nejvýš 1 za sekundu, dlouhodobě 4 za minutu"
    ph = Phone(f"127.0.0.1:{srv.server_port}")

    def until(f):
        for _ in range(400):
            if f():
                return
            time.sleep(.02)
        raise AssertionError((hits, ph("addrs", n=0), (ph.dir / "err").read_text()))
    ph("set", names=False)
    ph("addrq", all=[[str(i), i, 16] for i in range(1, 7)])
    time.sleep(.4)
    assert not hits and ph("addrs", n=0)["left"] == 6 and ph("state")["names"] is False
    ph("set", names=True)
    ph("addrq", first=[["5", 5, 16]])
    until(lambda: ph("addrs", n=0)["left"] == 0)
    assert [h[0] for h in hits] == ["5.0", "1.0", "2.0", "3.0", "4.0", "6.0"] and "CasovaOsa" in hits[0][2], hits
    assert ph("addrs", n=4)["new"] == [["6", 6.0, 16.0, "Krám, Ulice 6.0, Brno"]]
    ph("addrq", all=[[str(i), i, 16] for i in range(1, 7)])
    until(lambda: ph("addrs", n=0)["left"] == 0)
    assert len(hits) == 6, "podruhé se neptá"
    ph("name", key="5", la=5, lo=16, name="Chata")
    assert [n for n in ph("days")["names"] if n["key"] == "5"][0] == {"key": "5", "la": 5, "lo": 16, "name": "Chata", "addr": "Krám, Ulice 5.0, Brno"}
    # databáze z počítače: adresa se doplní, vlastní název zůstane
    db = DB(Path(tempfile.mkdtemp()) / "x.db")
    db.name("5", 5, 16, addr="Jinak 5")
    db.name("Z", 7, 16, addr="Nová 7")
    db.snapshot(db.path.parent / "y.db")
    ph.load(db.path.parent / "y.db")
    got = {n["key"]: (n["name"], n["addr"]) for n in ph("days")["names"]}
    assert got["5"] == ("Chata", "Krám, Ulice 5.0, Brno") and got["Z"] == ("", "Nová 7"), got
    srv.shutdown()
    ph("addrq", all=[["99", 99, 16]])
    srv.server_close()
    until(lambda: "připojení" in ph("addrs", n=0)["why"])
    assert ph("addrs", n=0)["left"] == 1
    ph.p.kill()


def test_wiki():
    hits = []

    class W_(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def do_GET(self):
            q = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)
            hits.append(q["ggscoord"][0])
            b = json.dumps({"query": {"pages": [] if q["ggscoord"][0].startswith("1") else [{"pageid": 5, "title": "Zastávka", "index": 1, "extract": "Krátké."}, {"pageid": 7, "title": "Zámek Lednice", "index": 2, "extract": "Zámek " * 30}]}}).encode()
            self.send_response(200)
            self.send_header("Content-Length", str(len(b)))
            self.end_headers()
            self.wfile.write(b)
    srv = ThreadingHTTPServer(("127.0.0.1", 0), W_)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    ph = Phone(f"127.0.0.1:{srv.server_port}")
    a = {"key": "L", "la": 48.80212, "lo": 16.80587}
    assert ph("wiki", **a)["title"] == "Zámek Lednice" and ph("wiki", **a)["id"] == 7 and hits == ["48.802|16.806"], hits
    assert ph("wiki", key="N", la=1, lo=2) is None and ph("wiki", key="N", la=1, lo=2) is None and len(hits) == 2
    ph("set", wiki=False)
    assert ph("wiki", **{**a, "key": "X"}) is None and len(hits) == 2
    srv.shutdown()
    ph.p.kill()


HOME, WORK, SHOP = (49.2246, 16.582), (49.17, 16.606), (49.1895, 16.6135)


def walk_day(b):
    """Den napodobeného telefonu: domov, autem do práce, pěšky na oběd, obchod, domů. Pobyty se občas cuknou."""
    h = lambda x: b + int(x * 3600)
    w = [[h(0), *HOME, 1, 0, 1], [h(7), *HOME, 1, 0, 0], [h(7) + 120, 49.2248, 16.583, 0, 1.7, 0]]
    a, t, n = (49.2248, 16.583), h(7) + 180, 11
    for i in range(1, n + 1):
        w.append([t, a[0] + (WORK[0] - a[0]) * (i - 1) / n, a[1] + (WORK[1] - a[1]) * (i - 1) / n, 0, 0, 0])
        t += 45
        w.append([t, a[0] + (WORK[0] - a[0]) * i / n, a[1] + (WORK[1] - a[1]) * i / n, 0, 0, 0])
        t += 40 if i % 2 else 5
    return w + [[t, *WORK, 1, .1, 1], [h(12), *WORK, 1, 0, 0], [h(12) + 1, *WORK, 0, 1.8, 0], [h(12.2), 49.1735, 16.611, 1, .2, 1], [h(12.7), 49.1735, 16.611, 0, 1.8, 0], [h(12.9), *WORK, 1, .1, 1],
                [h(15.5), *WORK, 0, 0, 0], [h(15.8), *SHOP, 1, .3, 1], [h(16.6), *SHOP, 0, 0, 0], [h(17), *HOME, 1, .05, 1], [h(24), *HOME, 1, 0, 1]]


def test_sledovani():
    """Sledování: správné pobyty a cesty, GPS skoro jen cestou, sloučení s Googlem stejné jako na počítači, naučená odpověď."""
    ph, d0 = Phone(), geo.ptime("2026-11-02T00:00:00Z")[0] // geo.DAY
    use = []
    for k in range(3):
        r = json.loads(ph.post("/test/walk", json.dumps({"way": walk_day(int((d0 + k) * geo.DAY) - 3600), "seed": k})))
        use.append(r["gps"] / 3600)
        segs = ph("day", d=d0 + k)["segs"]
        near = lambda g, p: geo.dist(g["la"], g["lo"], *p) < .08
        vis = [g for g in segs if g["k"] == "v"]
        assert near(vis[0], HOME) and near(vis[1], WORK) and near(vis[-1], HOME) and any(near(g, SHOP) for g in vis) and 6 <= len(vis) <= 7, (k, segs)
        assert all(x["e"] <= y["s"] + 1 for x, y in zip(segs, segs[1:])), segs
        car = segs[1]
        assert car["k"] == "a" and 5.5 < car["km"] < 7.5 and car["m"] in ("car", "bike", "bus") and "q" not in vis[0], car
        if k == 1:                                          # odpověď na jednu cestu platí i pro příští stejnou
            for g in segs:
                if g["k"] == "a" and g["km"] > 5 and g["s"] < car["e"]:
                    ph("fix", k="a", s=g["s"], e=g["e"], m="bus")
            assert ph("day", d=d0 + k)["segs"][1]["m"] == "bus"
        if k == 2:
            assert car["m"] == "bus" and "q" not in car, car
    assert ph("now") is None, "bez zapnutého sledování se poloha neukazuje"
    ph("follow", on=True)
    now = ph("now")
    assert not now["go"] and geo.dist(now["la"], now["lo"], *HOME) < .08 and abs(now["w"] - (d0 + 3) * geo.DAY) < 700, now
    ph("follow", on=False)
    print("  GPS zapnutá denně (h):", [round(x, 1) for x in use], "z toho opravdu v pohybu asi 1.3 h")
    assert max(use) < 2.2, use
    # export z Googlu ke stejným dnům: v telefonu i na počítači vyjde totéž a nic není dvakrát
    iso = lambda t: geo.time.strftime("%Y-%m-%dT%H:%M:%S.000+01:00", geo.time.gmtime(t))
    b = int(d0 * geo.DAY)
    ll = lambda p: {"latLng": f"{p[0]}°, {p[1]}°"}
    g = V.put("nove.json", {"semanticSegments": [
        {"startTime": iso(b), "endTime": iso(b + 25200), "visit": {"topCandidate": {"placeId": "H", "semanticType": "HOME", "placeLocation": ll(HOME)}}},
        {"startTime": iso(b + 25200), "endTime": iso(b + 26500), "activity": {"start": ll(HOME), "end": ll(WORK), "distanceMeters": 6500, "topCandidate": {"type": "IN_BUS"}}},
        {"startTime": iso(b + 26500), "endTime": iso(b + 43000), "visit": {"topCandidate": {"placeId": "W", "semanticType": "WORK", "placeLocation": ll(WORK)}}}]})
    pc = DB(Path(tempfile.mkdtemp()) / "p.db")
    ph("export")
    bak = next((ph.dir).glob("*.db"))
    pc.merge_file(bak)
    assert [json.loads(s) for _, s in pc.sums()] and norm(pc.day(d0)["segs"]) == norm(ph("day", d=d0)["segs"])
    pc.add_days(geo.parse(g))
    ph.load(g)
    for d in range(int(d0), int(d0) + 3):
        assert norm(pc.day(d)["segs"]) == norm(ph("day", d=d)["segs"]), geo.day_iso(d)
        s = pc.day(d)["segs"]
        assert all(x["e"] <= y["s"] + 1 for x, y in zip(s, s[1:])), s
    s = pc.day(d0)["segs"]
    assert s[0]["pid"] == "H" and s[1]["m"] == "bus" and s[2]["pid"] == "W" and any(x.get("t") for x in s[3:]), s
    # oprava na počítači se přes databázi dostane do telefonu
    e = next(x for x in s if x["k"] == "v" and geo.dist(x["la"], x["lo"], *SHOP) < .08)
    pc.fix({"k": "v", "s": e["s"], "e": e["e"], "w": 9e9, "nm": "Datart", "la": SHOP[0], "lo": SHOP[1], "sub": ["Albert"]})
    pc.snapshot(bak)
    ph.load(bak)
    assert norm(pc.day(d0)) and norm(pc.day(d0)["segs"]) == norm(ph("day", d=d0)["segs"]) and any(x.get("nm") == "Datart" for x in ph("day", d=d0)["segs"])
    ph.p.kill()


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
