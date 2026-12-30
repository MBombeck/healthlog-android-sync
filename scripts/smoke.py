#!/usr/bin/env python3
"""Walks a release APK through its first start, pairing and two syncs.

    scripts/smoke.py --seed seed-debug.apk --out smoke app-github-release.apk ...

The APK is installed as it is: minified, HTTPS only. Needed are a running
emulator with Health Connect in the system (Android 15 or newer, an image that
allows `adb root`) and openssl. On the other end is a stub HealthLog in this
script, with a certificate from an authority made for the occasion, which the
emulator is told to trust. The data comes from the seed app, which writes to
Health Connect like any other app on the phone.

What is checked is what arrives at the stub. `pair()` and the worker catch what
goes wrong inside them, so a class that R8 broke shows in no crash log.
"""
import argparse
import datetime
import gzip
import http.server
import json
import pathlib
import re
import shlex
import ssl
import subprocess
import sys
import tempfile
import threading
import time
import traceback
import urllib.parse
import xml.etree.ElementTree as ET

APP = "dev.healthlog.sync"
SEED = "dev.healthlog.seed"
HOST = "10.0.2.2"  # The emulator's name for the machine it runs on.
CODE = "hcp_" + "0123456789abcdef" * 2
TOKEN = "stub-token"

TYPES = ["WeightRecord", "BloodPressureRecord", "SleepSessionRecord", "HeartRateRecord", "ExerciseSessionRecord"]
# The servers the APKs walk against in turn: what is out, and what comes next.
SERVERS = [("1.50.2", ["record-origin"]), ("1.51.0", ["record-origin", "record-detail", "workout-detail", "gzip", "day-total-replaces", "meal-replaces"])]
# What a record may carry only for a server with the capability; any other refuses it.
LATER = {
    "record-detail": {"recordingMethod", "title", "notes"},
    "workout-detail": {"totals", "samples", "route"},
}
STATE = {
    "wantedTypes": TYPES,
    "wantedAggregates": ["STEPS_COUNT_TOTAL"],
    "skipPackages": [],
    "limits": {"maxItems": 500, "maxSamples": 5000, "maxBytes": 4194304, "batchesPerMinute": 600, "backfillWindowDays": 7},
}


class Failure(Exception):
    pass


def log(text):
    print(f"[{time.strftime('%H:%M:%S')}] {text}", flush=True)


def until(what, seconds, check):
    """Asks [check] until it answers with something, and says what never came."""
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        found = check()
        if found:
            log(f"ok: {what}")
            return found
        time.sleep(1)
    raise Failure(f"not within {seconds} s: {what}")


# ------------------------------------------------------------------ the server


class Stub:
    """The four calls the app makes, and what came in with them."""

    def __init__(self, cert, key, version, capabilities):
        self.version, self.capabilities = version, capabilities
        self.pairings, self.records, self.aggregates, self.wrong = [], [], [], []
        stub = self

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *args):
                pass

            def do_GET(self):
                self.serve(None)

            def do_POST(self):
                body = self.rfile.read(int(self.headers["Content-Length"]))
                if self.headers.get("Content-Encoding") == "gzip":
                    body = gzip.decompress(body)
                self.serve(json.loads(body))

            def serve(self, body):
                log(f"server: {self.command} {self.path}")
                try:
                    status, data = 200, stub.answer(self.command, self.path, self.headers, body)
                except Failure as e:
                    stub.wrong.append(str(e))
                    status, data = 422, None
                raw = json.dumps({"data": data, "error": None if data else "refused by the stub"}).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

        self.http = http.server.ThreadingHTTPServer(("0.0.0.0", 0), Handler)
        self.http.daemon_threads = True
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(cert, key)
        self.http.socket = tls.wrap_socket(self.http.socket, server_side=True, do_handshake_on_connect=False)
        self.url = f"https://{HOST}:{self.http.server_address[1]}"
        threading.Thread(target=self.http.serve_forever, daemon=True).start()

    def answer(self, method, path, headers, body):
        call = (method, path)
        if call == ("GET", "/api/version"):
            return {"version": self.version, "features": ["health-connect.sync"]}
        if call == ("POST", "/api/health-connect/pair"):
            expect(set(body) == {"code", "installId", "deviceModel", "appVersion"}, f"pair request has {sorted(body)}")
            expect(body["code"] == CODE, "pair request carries another code")
            expect(re.fullmatch(r"[A-Za-z0-9_-]{16,128}", body["installId"]), "install id has another form")
            self.pairings.append(body)
            return {"token": TOKEN, "deviceId": "stub-device", "server": {"version": self.version}}
        expect(headers.get("Authorization") == f"Bearer {TOKEN}", f"{path} without the token")
        if call == ("GET", "/api/health-connect/state"):
            routes = {"storesRoutes": False} if "workout-detail" in self.capabilities else {}
            return STATE | {"capabilities": self.capabilities} | routes
        expect(call == ("POST", "/api/health-connect/batch"), f"unknown call {method} {path}")
        expect(re.fullmatch(r"[0-9a-f]{64}", headers.get("Idempotency-Key", "")), "batch without an idempotency key")
        expect(set(body) == {"phase", "records", "aggregates", "deletes"}, f"batch has {sorted(body)}")
        expect("gzip" in self.capabilities or not headers.get("Content-Encoding"), f"batch is compressed, {self.version} cannot read it")
        later = set().union(*(fields for capability, fields in LATER.items() if capability not in self.capabilities))
        for record in body["records"]:
            # A heart rate record has always had its samples, only a workout got them later.
            early = later & set(record) - ({"samples"} if record["type"] == "HeartRateRecord" else set())
            expect(not early, f"{record['type']} has {sorted(early)}, unknown to {self.version}")
        for total in body["aggregates"]:
            # From 1.51 a day total says what it replaces, if only that it is the first.
            named = "replaces" in total
            expect(named == ("day-total-replaces" in self.capabilities), f"{total['metric']} {'names' if named else 'does not name'} what it replaces, against {self.version}")
        self.records += body["records"]
        self.aggregates += body["aggregates"]
        kinds = {"record": "records", "aggregate": "aggregates", "delete": "deletes"}
        results = [
            {"kind": kind, "index": i, "status": "deleted" if kind == "delete" else "inserted"}
            for kind, field in kinds.items()
            for i in range(len(body[field]))
        ]
        return {"accepted": len(results), "results": results}

    def of(self, day):
        """The records that start on this day, in the order they came."""
        return [r for r in self.records if (r.get("time") or r.get("start", "")).startswith(day)]

    def record(self, kind, day):
        """The first record of this type that starts on this day."""
        for r in self.of(day):
            if r["type"] == kind:
                expect(r.get("package") == SEED, f"{kind} says it is from {r.get('package')}")
                return r
        return None

    def total(self, day):
        return next((a["value"] for a in self.aggregates if a["metric"] == "STEPS_COUNT_TOTAL" and a.get("day") == day), None)


def expect(holds, otherwise):
    if not holds:
        raise Failure(otherwise)


def certificates(folder):
    """An authority and the stub's certificate from it. Returns their paths and the name Android looks the authority up by."""
    def openssl(*args):
        return subprocess.run(["openssl", *args], cwd=folder, check=True, capture_output=True, text=True).stdout

    openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2", "-subj", "/CN=Smoke test authority",
            "-addext", "basicConstraints=critical,CA:TRUE", "-keyout", "ca.key", "-out", "ca.pem")
    openssl("req", "-newkey", "rsa:2048", "-nodes", "-subj", f"/CN={HOST}", "-keyout", "stub.key", "-out", "stub.csr")
    (folder / "ext").write_text(f"subjectAltName=IP:{HOST}\nbasicConstraints=CA:FALSE\nextendedKeyUsage=serverAuth\n")
    openssl("x509", "-req", "-in", "stub.csr", "-CA", "ca.pem", "-CAkey", "ca.key", "-CAcreateserial", "-days", "2",
            "-extfile", "ext", "-out", "stub.pem")
    name = openssl("x509", "-in", "ca.pem", "-noout", "-subject_hash_old").strip() + ".0"
    return folder / "ca.pem", folder / "stub.pem", folder / "stub.key", name


# ------------------------------------------------------------------- the phone


def adb(*args, check=True, seconds=120):
    done = subprocess.run(["adb", *args], capture_output=True, text=True, errors="replace", timeout=seconds)
    if check and done.returncode:
        raise Failure(f"adb {' '.join(args)}: {(done.stdout + done.stderr).strip()}")
    return done.stdout


def shell(*args, **kw):
    return adb("shell", shlex.join(args), **kw)


def trust(ca, name):
    """Adds the authority to the system's own, which are the only ones a release build trusts.

    From Android 14 on they are part of an update module that is mounted read
    only. The copy with one more in it is laid over it where the apps are
    started from, so every app started from now on sees it.
    """
    def root():
        # The daemon answers late after a start and goes away for a moment to come back as root.
        adb("root", check=False)
        return shell("id", "-u", check=False).strip() == "0"

    until("root on the emulator", 60, root)
    adb("push", str(ca), f"/data/local/tmp/{name}")
    adb("shell", f"""
        set -e
        store=/data/local/tmp/cacerts
        mkdir -p $store
        cp /apex/com.android.conscrypt/cacerts/* $store/
        cp /data/local/tmp/{name} $store/
        chown root:root $store/*
        chmod 755 $store
        chmod 644 $store/*
        chcon u:object_r:system_file:s0 $store $store/*
        for pid in $(pidof zygote zygote64); do
            nsenter --mount=/proc/$pid/ns/mnt -- mount --bind $store /apex/com.android.conscrypt/cacerts
        done
    """)


def screen():
    """What is on the screen: each text and the middle of the place it stands in. Empty while something still moves."""
    shell("rm", "-f", "/data/local/tmp/ui.xml", check=False)
    shell("uiautomator", "dump", "/data/local/tmp/ui.xml", check=False)
    try:
        root = ET.fromstring(shell("cat", "/data/local/tmp/ui.xml", check=False))
    except ET.ParseError:
        return {}
    found = {}
    for node in root.iter("node"):
        text = node.get("text") or node.get("content-desc")
        if text:
            left, top, right, bottom = map(int, re.findall(r"-?\d+", node.get("bounds")))
            found.setdefault(text, ((left + right) // 2, (top + bottom) // 2))
    return found


def see(text, seconds=60):
    return until(f"screen shows {text!r}", seconds, lambda: screen().get(text))


def tap(text):
    """Taps the text, scrolling down to it when it stands further below."""
    def there():
        place = screen().get(text)
        if not place:
            shell("input", "swipe", "500", "1500", "500", "900", "300")
        return place

    x, y = until(f"button {text!r}", 60, there)
    shell("input", "tap", str(x), str(y))


def seed(day, grams):
    """Writes a day to Health Connect, until it is there and its steps count.

    A day's total has only the apps on Health Connect's priority list. Its own
    permission dialog puts an app there, `adb install -g` does not. Its daily
    job makes up for that, as soon as the app has written something. The job is
    there once Health Connect has started, some time after the phone.
    """
    def counted():
        out = shell("am", "instrument", "-w", "-e", "day", day, "-e", "grams", str(grams), f"{SEED}/.Seed")
        if "INSTRUMENTATION_CODE: -1" in out:
            return True
        log("seed: " + " ".join(out.split()))
        job = re.search(r"HEALTH_CONNECT_DAILY_JOB\S*?/(-?\d+)", shell("dumpsys", "jobscheduler"))
        if job:
            log(shell("cmd", "jobscheduler", "run", "-f", "-n", "HEALTH_CONNECT_DAILY_JOB", "android", job[1], check=False).strip())
        return False

    until(f"{day} is in Health Connect", 180, counted)


def healthy():
    """No crash of the app since the log was cleared, and the app is still there."""
    crashes = adb("logcat", "-b", "crash", "-d")
    expect(f"Process: {APP}," not in crashes, f"the app crashed:\n{crashes}")
    expect(shell("pidof", APP, check=False).strip(), "the app is gone")


# -------------------------------------------------------------------- the walk


def arrived(stub, day, grams):
    """The day as the seed wrote it, in the names and units the server reads."""
    def value(kind, pick):
        return until(f"{kind} of {day} at the server", 240, lambda: stub.wrong or stub.record(kind, day)) and pick(stub.record(kind, day) or {})

    got = {
        "WeightRecord": value("WeightRecord", lambda r: r.get("fields")),
        "BloodPressureRecord": value("BloodPressureRecord", lambda r: [r.get("fields", {}).get(k) for k in ("systolic", "diastolic")]),
        "SleepSessionRecord": value("SleepSessionRecord", lambda r: [s["stage"] for s in r.get("stages", [])]),
        "HeartRateRecord": value("HeartRateRecord", lambda r: [s["bpm"] for s in r.get("samples", [])]),
        "ExerciseSessionRecord": value("ExerciseSessionRecord", lambda r: r.get("exerciseType")),
        "steps": until(f"steps of {day} at the server", 240, lambda: stub.wrong or stub.total(day)),
    }
    want = {
        "WeightRecord": {"weight": float(grams)},
        "BloodPressureRecord": [121.0, 79.0],
        "SleepSessionRecord": [4, 5],
        "HeartRateRecord": [61.0, 64.0],
        "ExerciseSessionRecord": 56,
        "steps": 4321.0,
    }
    expect(not stub.wrong, f"the stub refused: {stub.wrong}")
    expect(got == want, f"{day} arrived as {got}, not {want}")
    log(f"ok: {day} arrived as it was written")


def walk(apk, stub, turn):
    log(f"--- {apk.name} with a server {stub.version}")
    today = datetime.datetime.now(datetime.timezone.utc).date()
    # The first is further back than the 30 days an app gets without the
    # history permission. Each APK has days of its own: what the seed wrote stays.
    first, second = (str(today - datetime.timedelta(days=n + turn)) for n in (40, 1))

    # Still there, and paired, when a walk before this one failed.
    adb("uninstall", APP, check=False)
    adb("logcat", "-b", "all", "-c")
    # -g allows what the phone would ask for: the dialogs are the system's, not the app's.
    adb("install", "-g", str(apk), seconds=300)
    seed(first, 81400)

    shell("am", "start", "-W", "-n", f"{APP}/.ui.MainActivity")
    see("Scan the code")
    healthy()

    link = "healthlog-sync://pair?" + urllib.parse.urlencode({"server": stub.url, "code": CODE})
    shell("am", "start", "-W", "-a", "android.intent.action.VIEW", "-d", link)
    see("Connect to this server?")
    see(stub.url.removeprefix("https://"))
    expect(not stub.pairings, "paired before the user agreed")
    tap("Connect")
    until("pairing at the server", 60, lambda: stub.wrong or stub.pairings)
    see("Choose your data")
    expect(not stub.records and not stub.aggregates, "data was sent before the user agreed")
    tap("Continue to Health Connect")
    arrived(stub, first, 81400)
    see("Synced", 240)
    healthy()

    # A cold start finds the pairing, its sealed token and the place in the
    # change log again, and sends what is new without a tap, and only that.
    shell("am", "force-stop", APP)
    before = len(stub.of(first))
    seed(second, 80600)
    shell("am", "start", "-W", "-n", f"{APP}/.ui.MainActivity")
    arrived(stub, second, 80600)
    see("Synced", 240)
    again = [r["type"] for r in stub.of(first)[before:]]
    expect(not again, f"{first} was sent again after the cold start: {again}")
    healthy()


def keep(out, name):
    """The last screen and the log, to see afterwards what happened."""
    out.mkdir(parents=True, exist_ok=True)
    shot = subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=60).stdout
    (out / f"{name}.png").write_bytes(shot)
    (out / f"{name}.log").write_text(adb("logcat", "-d", check=False))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--seed", type=pathlib.Path, required=True)
    parser.add_argument("--out", type=pathlib.Path, required=True)
    parser.add_argument("apks", type=pathlib.Path, nargs="+")
    args = parser.parse_args()

    with tempfile.TemporaryDirectory() as folder:
        ca, cert, key, name = certificates(pathlib.Path(folder))
        trust(ca, name)
        # Nothing moves, so the screen can be read, and no dialog of the system lies over it.
        for scale in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
            shell("settings", "put", "global", scale, "0")
        shell("settings", "put", "global", "hide_error_dialogs", "1")
        adb("install", "-r", "-g", str(args.seed), seconds=300)
        for turn, apk in enumerate(args.apks):
            try:
                walk(apk, Stub(cert, key, *SERVERS[turn % len(SERVERS)]), turn)
            except Exception as e:
                if not isinstance(e, Failure):
                    traceback.print_exc()
                print(f"::error::{apk.name}: {e}", flush=True)
                return 1
            finally:
                keep(args.out, apk.stem)
    return 0


if __name__ == "__main__":
    sys.exit(main())
