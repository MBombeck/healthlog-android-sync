#!/usr/bin/env python3
"""A record its app deletes and writes again under the same id, against real servers.

    scripts/rewritten.py --seed seed.apk --old app-0.5.1.apk --new app-0.6.1.apk \
        --order server|app --old-server IMAGE --new-server IMAGE --out DIR

The old app is paired with the old server, where such a record gets lost. Then
both are updated, in the order asked for, the app over the one that is there.
Every case is looked up in the database of the server and named pass or fail.
"""
import argparse
import datetime
import json
import pathlib
import re
import secrets
import subprocess
import sys
import tempfile
import time

import smoke
from smoke import APP, SEED, Failure, adb, log, shell, until

PORT = 3443
URL = f"https://{smoke.HOST}:{PORT}"
RESULTS = []


def run(*args, check=True, **kw):
    done = subprocess.run(args, capture_output=True, text=True, **kw)
    if check and done.returncode:
        raise Failure(f"{args[:3]}: {(done.stdout + done.stderr)[-800:]}")
    return done.stdout


def sql(query):
    return [line.split("|") for line in run("docker", "exec", "db", "psql", "-U", "healthlog", "-At", "-c", query).splitlines()]


class Server:
    def __init__(self, folder, cert, key):
        self.env = {
            "DATABASE_URL": "postgresql://healthlog:throwaway@db:5432/healthlog?schema=public",
            "ENCRYPTION_KEY": secrets.token_hex(32), "API_TOKEN_HMAC_KEY": secrets.token_hex(32),
            "APP_URL": URL, "NEXT_PUBLIC_APP_URL": URL, "SETUP_TOKEN": secrets.token_hex(24),
        }
        self.folder = folder
        run("docker", "network", "create", "proof")
        run("docker", "run", "-d", "--name", "db", "--network", "proof", "-e", "POSTGRES_USER=healthlog",
            "-e", "POSTGRES_PASSWORD=throwaway", "-e", "POSTGRES_DB=healthlog", "postgres:18-alpine")
        until("the database", 60, lambda: subprocess.run(["docker", "exec", "db", "pg_isready", "-h", "127.0.0.1", "-U", "healthlog"], capture_output=True).returncode == 0)
        conf = folder / "default.conf"
        conf.write_text(
            "server { listen 443 ssl; ssl_certificate /tls/stub.pem; ssl_certificate_key /tls/stub.key; client_max_body_size 20m;"
            " location / { resolver 127.0.0.11 valid=1s; set $up http://app:3000; proxy_pass $up; proxy_set_header Host $http_host;"
            " proxy_set_header X-Forwarded-Proto https; proxy_set_header X-Forwarded-For $remote_addr; } }")
        folder.chmod(0o755)
        for f in folder.iterdir():
            f.chmod(0o644)
        run("docker", "run", "-d", "--name", "tls", "--network", "proof", "-p", f"{PORT}:443", "-v", f"{folder}:/tls:ro",
            "-v", f"{conf}:/etc/nginx/conf.d/default.conf:ro", "nginx:1.29-alpine")

    def start(self, image):
        run("docker", "rm", "-f", "app", check=False)
        args = [a for k, v in self.env.items() for a in ("-e", f"{k}={v}")]
        run("docker", "run", "-d", "--name", "app", "--network", "proof", *args, image)
        said = until(f"{image} answers", 300, lambda: self.call("GET", "/api/version", check=False))
        log(f"server is {said}")

    def call(self, method, path, body=None, check=True):
        args = ["curl", "-sk", "--max-time", "20", "--connect-to", f"{smoke.HOST}:{PORT}:127.0.0.1:{PORT}", "-X", method,
                "-b", str(self.folder / "jar"), "-c", str(self.folder / "jar"), "-H", f"Origin: {URL}"]
        if body is not None:
            args += ["-H", "Content-Type: application/json", "--data-binary", json.dumps(body)]
        try:
            answer = json.loads(run(*args, URL + path, check=False))
        except ValueError:
            answer = {}
        if check and not answer.get("data"):
            raise Failure(f"{method} {path}: {answer.get('error')}")
        return answer.get("data") or {}


def instrument(op, day, grams=79900, **extra):
    extra["grams"] = grams
    args = ["am", "instrument", "-w", "-e", "day", day, "-e", "op", op]
    for k, v in extra.items():
        args += ["-e", k, str(v)]
    out = shell(*args, f"{SEED}/.Seed")
    smoke.expect("INSTRUMENTATION_CODE: -1" in out, f"seed {op} {day}: {' '.join(out.split())}")
    found = re.search(r"ids=(\S*)", out)
    return set(filter(None, found[1].split(","))) if found else set()


def held(day):
    """The readings of this day the server shows: weight, minutes per sleep stage, pulse."""
    got = {"weight": [], "sleep": [], "heart": []}
    for kind, stage, value in sql(
            "select type, coalesce(sleep_stage::text,''), round(value::numeric,2) from measurements where source='HEALTH_CONNECT' and deleted_at is null"
            f" and type in ('WEIGHT','SLEEP_DURATION','PULSE') and measured_at >= '{day}' and measured_at < date '{day}' + 1 order by measured_at, type, value"):
        if kind == "SLEEP_DURATION":
            got["sleep"].append(f"{stage} {float(value):g}")
        else:
            got["weight" if kind == "WEIGHT" else "heart"].append(float(value))
    got["sleep"].sort()
    return got


FIRST = {"weight": [81.4], "sleep": ["CORE 120", "DEEP 180"], "heart": [61.0, 64.0]}
SECOND = {"weight": [79.9], "sleep": ["CORE 60", "DEEP 180", "REM 90"], "heart": [71.0, 74.0, 77.0]}
GONE = {"weight": [], "sleep": [], "heart": []}


def ask():
    """Migration 0745 as it ships."""
    with open(pathlib.Path(__file__).with_name("0745.sql")) as f:
        run("docker", "exec", "-i", "db", "psql", "-U", "healthlog", "-1", "-v", "ON_ERROR_STOP=1", "-f", "-", stdin=f)


def case(name, day, want):
    """Waits for the state, then looks again after another sync, so a deletion that comes later counts as well."""
    try:
        until(f"{name}: {day}", 150, lambda: held(day) == want)
        good = True
    except Failure:
        good = False
    RESULTS.append([name, day, want, good])
    log(f"{'PASS' if good else 'FAIL'} {name} {day}: {held(day)}" + ("" if good else f", wanted {want}"))


def sync():
    """Opens the app afresh and waits until its run is through."""
    shell("am", "force-stop", APP)
    before = sql("select coalesce(max(last_seen)::text,'') from devices")
    shell("am", "start", "-W", "-n", f"{APP}/.ui.MainActivity")
    until("the phone asked the server", 120, lambda: sql("select coalesce(max(last_seen)::text,'') from devices") != before)
    smoke.see("Synced", 240)
    time.sleep(8)
    smoke.healthy()


def rows(day):
    for line in sql("select type, coalesce(sleep_stage::text,''), value, right(coalesce(external_id,'none'),14), created_at, deleted_at, apple_health_deleted_at from measurements"
                    f" where type in ('WEIGHT','SLEEP_DURATION','PULSE') and measured_at >= '{day}' and measured_at < date '{day}' + 1 order by type, created_at"):
        log("   row " + " ".join(line))


def main():
    parser = argparse.ArgumentParser()
    for name in ("seed", "old", "new", "out"):
        parser.add_argument(f"--{name}", type=pathlib.Path, required=True)
    for name in ("order", "old-server", "new-server"):
        parser.add_argument(f"--{name}", required=True)
    a = parser.parse_args()
    today = datetime.datetime.now(datetime.timezone.utc).date()

    def ago(n):
        return str(today - datetime.timedelta(days=n))

    folder = pathlib.Path(tempfile.mkdtemp())
    ca, cert, key, name = smoke.certificates(folder)
    smoke.trust(ca, name)
    for scale in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        shell("settings", "put", "global", scale, "0")
    shell("settings", "put", "global", "hide_error_dialogs", "1")
    server = Server(folder, cert, key)
    server.start(a.old_server)
    server.call("POST", "/api/auth/register", {
        "username": "proof", "email": "proof@example.org", "password": f"Rk7-{secrets.token_hex(12)}", "timezone": "Europe/Berlin", "setupToken": server.env["SETUP_TOKEN"]})
    link = server.call("POST", "/api/health-connect/pairing")["link"]

    adb("install", "-r", "-g", str(a.seed), seconds=300)
    adb("install", "-g", str(a.old), seconds=300)
    log(shell("dumpsys", "package", APP).split("versionName=")[1].split()[0])
    ids = {}
    days = [ago(n) for n in range(2, 14)]
    for day in days + [ago(1), ago(14), ago(15), ago(16), ago(40), ago(41)]:
        smoke.seed(day, 81400)
        ids[day] = instrument("write", day, grams=81400)
    shell("am", "start", "-W", "-n", f"{APP}/.ui.MainActivity")
    smoke.see("Scan the code")
    shell("am", "start", "-W", "-a", "android.intent.action.VIEW", "-d", link)
    time.sleep(3)
    smoke.tap("Connect")
    smoke.see("Synced", 300)
    for day in days:
        until(f"{day} at the old server", 240, lambda: held(day) == FIRST)
    for n in (1, 14, 15, 16, 40, 41):
        until(f"the night {n} days ago at the old server", 240, lambda: held(ago(n))["sleep"] == FIRST["sleep"])
    paired = sql("select id, token, api_token_id, created_at from devices")

    def rewrite(day, types="weight,sleep,heart"):
        again = instrument("rewrite", day, grams=79900, types=types)
        smoke.expect(again and again <= ids[day], f"the ids changed: {again} not in {ids[day]}")
        log(f"ok: {types} of {day} written again under the same ids")

    def part(**second):
        return {**FIRST, **{k: SECOND[k] for k in second if second[k] is True}, **{k: [] for k in second if second[k] is None}}

    both, weight, heart, night, dropped, beside, keep, later, really, along, early, plain = days
    by_hand = ago(1)
    one_stage = ago(14)
    far, farkeep = ago(40), ago(41)
    kept_old = ago(15)
    corrected = ago(16)
    more = [by_hand, one_stage, far, farkeep, kept_old, corrected]

    def remove(day, which=""):
        """What a person deletes in HealthLog, one row after the other."""
        for (row,) in sql(f"select id from measurements where source='HEALTH_CONNECT' and deleted_at is null and type='SLEEP_DURATION' and measured_at >= '{day}' and measured_at < date '{day}' + 1 {which}"):
            server.call("DELETE", f"/api/measurements/{row}", check=False)

    def sleeps(name, day, want):
        """Only the night: an old heart rate goes out as hourly means."""
        got = held(day)["sleep"]
        RESULTS.append([name, day, want, got == want])
        log(f"{'PASS' if got == want else 'FAIL'} {name} {day}: {got}" + ("" if got == want else f", wanted {want}"))

    def ends(day):
        return sorted(sql(f"select sleep_stage, measured_at from measurements where source='HEALTH_CONNECT' and deleted_at is null and type='SLEEP_DURATION' and measured_at >= '{day}' and measured_at < date '{day}' + 1"))

    def correct():
        """The person sets the end of a stage twenty minutes later."""
        before = ends(corrected)
        row, at = sql(f"select id, to_char(measured_at + interval '20 minutes', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') from measurements where source='HEALTH_CONNECT' and deleted_at is null and sleep_stage='DEEP' and measured_at >= '{corrected}' and measured_at < date '{corrected}' + 1")[0]
        server.call("PUT", f"/api/measurements/{row}", {"measuredAt": at})
        after = ends(corrected)
        smoke.expect(len(after) == len(before) and after != before, f"the stage was not corrected: {after}")
        log(f"   corrected by hand: {before} to {after}")
        return after

    def by_hands(when):
        """What a person did in HealthLog holds, whatever the phone sends again."""
        sleeps(f"{when}a night deleted in HealthLog stays deleted", by_hand, [])
        sleeps(f"{when}a stage deleted in HealthLog stays deleted", one_stage, ["DEEP 180"])
        got = ends(corrected)
        RESULTS.append([f"{when}a stage whose time was corrected keeps it", corrected, moved, got == moved])
        log(f"{'PASS' if got == moved else 'FAIL'} {when}a stage whose time was corrected keeps it {corrected}: {got}")

    def keep_old():
        """The person removes the new version of a doubled night and keeps the old stage."""
        old = sql(f"select id from measurements where source='HEALTH_CONNECT' and deleted_at is null and sleep_stage='DEEP' and measured_at >= '{kept_old}' and measured_at < date '{kept_old}' + 1 order by created_at limit 1")[0][0]
        remove(kept_old, f"and id <> '{old}'")
        sleeps("before: the old stage of a doubled night kept by hand", kept_old, ["DEEP 180"])

    first, second = FIRST["sleep"], SECOND["sleep"]
    # A deletion within ten seconds of the arrival is what the nightly took for a loss: known, and not this check.
    time.sleep(20)
    remove(by_hand)
    remove(one_stage, "and sleep_stage='CORE'")
    sleeps("before: a night deleted in HealthLog", by_hand, [])
    sleeps("before: a stage deleted in HealthLog", one_stage, ["DEEP 180"])
    moved = correct()
    log("--- the old app and the old server: what gets lost")
    rewrite(both)
    instrument("delete", beside)
    sync()
    case("before: a day written again is lost", both, GONE)
    case("before: a deletion in the same sync", beside, GONE)
    for day, what in ((weight, "weight"), (heart, "heart"), (night, "sleep")):
        rewrite(day, what)
        sync()
        case(f"before: {what} alone written again is lost", day, part(**{what: None}))
    instrument("delete", dropped)
    sync()
    case("before: a deletion on its own", dropped, GONE)
    for day in days[:6]:
        rows(day)

    def app():
        log("--- the new app over the old one")
        shell("am", "force-stop", APP)
        adb("install", "-r", str(a.new), seconds=300)
        log(shell("dumpsys", "package", APP).split("versionName=")[1].split()[0])

    if a.order == "app-nohistory":
        app()
        sync()
        rewrite(early)
        rewrite(far, "sleep")
        rewrite(kept_old, "sleep")
        sync()
        keep_old()
        log(f"old app gone, old server: {early} {held(early)['sleep']}, {far} {held(far)['sleep']}")
        before = [held(far)["sleep"], held(farkeep)["sleep"]]
        shell("am", "force-stop", APP)
        shell("pm", "revoke", APP, "android.permission.health.READ_HEALTH_DATA_HISTORY")
        log("history: " + " ".join(line.strip() for line in shell("dumpsys", "package", APP).splitlines() if "DATA_HISTORY: " in line))
        server.start(a.new_server)
        sync()
        # The phone has answered by now, which writes stages anew: that may ask once more, and then no more.
        ask()
        asked = sql("select kind, asked_at, from_at from health_connect_rereads order by kind")
        ask()
        again = sql("select kind, asked_at, from_at from health_connect_rereads order by kind")
        RESULTS.append(["no history: a second run of the migration asks nothing", "", asked, again == asked])
        sync()
        sync()
        for line in sql("select kind, asked_at, from_at from health_connect_rereads order by kind"):
            log("   asked " + " ".join(line))
        rows(far)
        sleeps("no history: the older doubled night stays as it was", far, before[0])
        sleeps("no history: the older plain night stays as it was", farkeep, before[1])
        sleeps("no history: the newer night is right", early, second)
        by_hands("no history: ")
        rows(kept_old)
        sleeps("no history: the old stage kept by hand is still there", kept_old, ["DEEP 180"])
        for name, day, _, good in RESULTS:
            print(f"RESULT {'pass' if good else 'FAIL'}  {name} {day}", flush=True)
        return 0 if all(r[3] for r in RESULTS) else 1
    if a.order == "nightly":
        # Somebody who ran a nightly: its first answer to the loss was narrower.
        server.start("ghcr.io/mbombeck/healthlog:nightly-20270101-98e7e541d838")
        sync()
        app()
        sync()
        log(f"after the nightly: weight alone {held(weight)}")
        server.start(a.new_server)
    elif a.order == "server":
        server.start(a.new_server)
        sync()
        log(f"the old app on the new server leaves: {held(both)}")
        app()
    else:
        app()
        sync()
        rewrite(early)
        rewrite(kept_old, "sleep")
        sync()
        keep_old()
        # Known: 1.50 never takes back a stage that is gone, so the old one stands beside the new.
        log(f"new app, old server: {held(early)}")
        sleeps("new app, old server: the night is there, one stage twice", early, sorted(second + ["DEEP 180"]))
        server.start(a.new_server)
    for line in sql("select kind, asked_at, from_at from health_connect_rereads order by kind"):
        log("   asked " + " ".join(line))
    sync()
    sync()
    log("--- both new: what was lost")
    case("b: the lost day is back in its new version", both, SECOND)
    case("b: weight alone is back", weight, part(weight=True))
    case("b: heart rate alone is back", heart, part(heart=True))
    case("b: night alone is back", night, part(sleep=True))
    case("c: deleted beside a rewrite stays deleted", beside, GONE)
    case("c: deleted on its own stays deleted", dropped, GONE)
    for day in days[:6]:
        rows(day)
    log("--- both new: written again, and deleted")
    rewrite(later)
    instrument("delete", along)
    sync()
    case("a: a day written again stays", later, SECOND)
    case("c: a deletion in the same sync deletes", along, GONE)
    instrument("delete", really)
    sync()
    case("c: a deletion on its own deletes", really, GONE)
    for what in ("weight", "sleep", "heart"):
        rewrite(plain, what)
        sync()
    case("a: each written again in a sync of its own stays", plain, SECOND)
    log("--- after one more sync everything is as it was")
    sync()
    for name, day, want, good in [r for r in RESULTS if r[0][0] in "abc" and r[0][1] == ":"]:
        if good and held(day) != want:
            RESULTS.append([name + ", later", day, want, False])
            log(f"FAIL {name}, later: {held(day)}")
    case("untouched day", keep, FIRST)
    by_hands("")
    if a.order == "app":
        rows(kept_old)
        sleeps("the old stage kept by hand is still there", kept_old, ["DEEP 180"])
    if a.order == "app":
        log(f"revised with the new app on the old server, after the update: {held(early)}")
        rows(early)
        healed = held(early) == SECOND
        RESULTS.append(["new app, old server: right by itself once the server is new", early, SECOND, healed])
        if not healed:
            log("--- the server asks once more for nights whose stages were not all written at once")
            ask()
            for line in sql("select kind, asked_at, from_at from health_connect_rereads order by kind"):
                log("   asked " + " ".join(line))
            sync()
            sync()
            case("new app, old server: right after the server has asked", early, SECOND)
            rows(early)
            rows(one_stage)
            for name, day, want in (("b", both, SECOND), ("c", beside, GONE), ("c", dropped, GONE), ("a", later, SECOND), ("c", really, GONE), ("c", along, GONE), ("untouched", keep, FIRST)):
                case(f"{name}: as before the question", day, want)
    now = sql("select id, token, api_token_id, created_at from devices")
    RESULTS.append(["the connection is the same", "", "", now == paired])
    for name, day, _, good in RESULTS:
        print(f"RESULT {'pass' if good else 'FAIL'}  {name} {day}", flush=True)
    return 0 if all(r[3] for r in RESULTS) else 1


if __name__ == "__main__":
    out = pathlib.Path(sys.argv[sys.argv.index("--out") + 1])
    try:
        code = main()
    except Exception as e:
        import traceback
        traceback.print_exc()
        print(f"::error::{e}")
        for r in RESULTS:
            print("RESULT", "pass" if r[3] else "FAIL", r[0], r[1])
        code = 2
    smoke.keep(out, "last")
    (out / "server.log").write_text(run("docker", "logs", "app", check=False))
    sys.exit(code)
