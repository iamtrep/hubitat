#!/usr/bin/env bash
# Copyright (c) 2025-2026 PJ
# SPDX-License-Identifier: MIT
# TEST-LIVE: needs a reachable hub

#
# test-architecture-claims — re-checks the platform claims behind ARCHITECTURE.md
#
# Each check below backs a statement in ARCHITECTURE.md or
# the docs/hubitat-platform-*.md notes. Re-run after a firmware update; a FAIL means
# the platform changed and the docs need updating.
#
# Probes: apps/tests/ArchitectureClaimsProbe.groovy (pushed twice: as-is, and
# as "... ST" with singleThreaded: true) and
# drivers/tests/ArchitectureClaimsProbeDriver.groovy (pushed twice: as-is,
# and as "... B" so a device can switch drivers).
#
# Phases: provision, sandbox, push, threading and async callbacks, the
# singleThreaded lock matrix, state commit, scheduling, an instance never
# saved with Done, sendEvent dedup and lastActivity, device state and driver
# switch, driver limits, the zigbee helper, the HTTP subsystem, CORS.
# With --reboot it also arms scheduled jobs, REBOOTS THE HUB, and checks
# which jobs survived and when they fired (adds ~5 minutes).
#
# Usage:
#   bash apps/tests/test-architecture-claims.sh [@hub] [--reboot] [--keep]
#     --reboot  include the reboot phase (reboots the hub)
#     --keep    leave the probe apps, drivers and device on the hub
#
# Runtime budget: ~340s without --reboot.
#
# Per TESTING.md §1.1: single invocation, exit 0/1/2, [PASS]/[FAIL]/[WARN]
# labels, idempotent (re-provisions what it finds), no production mutation
# (dedicated probe instances and device), no hardcoded IPs.
#

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$SCRIPT_DIR"
while [[ "$PROJECT_ROOT" != "/" && ! -e "$PROJECT_ROOT/.hubitat.json" ]]; do
    PROJECT_ROOT="$(dirname "$PROJECT_ROOT")"
done
if [[ ! -e "$PROJECT_ROOT/.hubitat.json" ]]; then
    echo "Could not find .hubitat.json walking up from $SCRIPT_DIR" >&2
    exit 2
fi
# HUBITAT_CONFIG (absolute path) points the test at a different hub config file.
CONFIG_FILE="${HUBITAT_CONFIG:-$PROJECT_ROOT/.hubitat.json}"
APP_SOURCE="$SCRIPT_DIR/ArchitectureClaimsProbe.groovy"
DRIVER_SOURCE="$(cd "$SCRIPT_DIR/../../drivers/tests" && pwd)/ArchitectureClaimsProbeDriver.groovy"

python3 - "$CONFIG_FILE" "$APP_SOURCE" "$DRIVER_SOURCE" "$@" <<'PYTHON_SCRIPT'
import http.cookiejar, json, re, sys, threading, time, urllib.error, urllib.parse, urllib.request

config_file, app_source, driver_source = sys.argv[1:4]
args = sys.argv[4:]

HUB_NAME = next((a[1:] for a in args if a.startswith("@")), None)
DO_REBOOT = "--reboot" in args
KEEP = "--keep" in args

APP_MT, APP_ST = "Architecture Claims Probe", "Architecture Claims Probe ST"
DRV_A, DRV_B = "Architecture Claims Probe Driver", "Architecture Claims Probe Driver B"
NAMESPACE = "tests"
LABEL_MT, LABEL_MT2 = "test-arch-claims-mt", "test-arch-claims-mt2"
LABEL_ST, LABEL_ST2 = "test-arch-claims-st", "test-arch-claims-st2"
DEVICE_DNI, DEVICE_NAME = "TEST_ARCH_CLAIMS_PROBE", "test-arch-claims-device"
DATE_SAMPLE_EPOCH = 1778036863088   # 2026-05-05T23:07:43.088-0400
DOCUMENTED_ASYNC_POOL = 8            # concurrent async HTTP calls per app, docs/hubitat-platform-http-lan.md
RUNTIME_BUDGET = 340

GREEN, RED, YELLOW, CYAN, DIM, RESET = "\033[32m", "\033[31m", "\033[33m", "\033[36m", "\033[2m", "\033[0m"
passed = failed = warnings = 0
start_time = time.time()

def ok(msg):
    global passed; passed += 1; print(f"  {GREEN}[PASS]{RESET} {msg}")
def fail(msg):
    global failed; failed += 1; print(f"  {RED}[FAIL]{RESET} {msg}")
def warn(msg):
    global warnings; warnings += 1; print(f"  {YELLOW}[WARN]{RESET} {msg}")
def info(msg): print(f"  {DIM}{msg}{RESET}")
def section(msg): print(f"\n{CYAN}--- {msg} ---{RESET}")
def die(msg, code=2):
    print(f"{RED}{msg}{RESET}"); sys.exit(code)
def check(cond, msg_ok, msg_fail):
    ok(msg_ok) if cond else fail(msg_fail)

# ── Hub access ────────────────────────────────────────────────────────
try:
    with open(config_file) as f: config = json.load(f)
except (OSError, ValueError) as e:
    die(f"Cannot read {config_file}: {e}")
hub_name = HUB_NAME or config.get("default_hub", "")
hub_cfg = config.get("hubs", {}).get(hub_name)
if not hub_cfg:
    die(f"Hub '{hub_name}' not found in .hubitat.json")
hub = f"http://{hub_cfg['hub_ip']}"

cookies = http.cookiejar.CookieJar()
opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cookies))

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *_a, **_k): return None
no_redirect = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(cookies), NoRedirect())

def request(method, path, form=None, json_body=None, expect="json", timeout=30):
    """One admin request. form: dict or list of pairs. expect: json | text | url."""
    data, headers = None, {}
    if form is not None:
        data = urllib.parse.urlencode(form).encode()
        headers["Content-Type"] = "application/x-www-form-urlencoded; charset=UTF-8"
    elif json_body is not None:
        data = json.dumps(json_body).encode()
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(hub + path, data=data, method=method, headers=headers)
    with opener.open(req, timeout=timeout) as r:
        body = r.read().decode(errors="replace")
        if expect == "url": return r.geturl()
        if expect == "text": return body
        return json.loads(body) if body.strip() else None

def redirect_location(path):
    try:
        no_redirect.open(hub + path, timeout=15)
    except urllib.error.HTTPError as e:
        if e.code in (301, 302, 303, 307): return e.headers.get("Location", "")
        raise
    return ""

if hub_cfg.get("username") and hub_cfg.get("password"):
    try:
        request("POST", "/login", form={"username": hub_cfg["username"], "password": hub_cfg["password"]}, expect="text")
    except Exception as e:
        die(f"Hub login failed: {e}")

fw = (request("GET", "/hub2/hubData") or {}).get("baseModel", {}).get("buildVersion", "unknown")
info(f"Hub: {hub_name} ({hub_cfg['hub_ip']}), firmware {fw}")

def put_code(kind, name, source):
    """Create or update an app ("app") or driver ("driver") type; returns its id."""
    listing = request("GET", "/hub2/userAppTypes" if kind == "app" else "/hub2/userDeviceTypes") or []
    found = next((t for t in listing if t.get("name") == name and t.get("namespace") == NAMESPACE), None)
    if found:
        version = request("GET", f"/{kind}/ajax/code?id={found['id']}")["version"]
        r = request("POST", f"/{kind}/ajax/update", form={"id": found["id"], "version": version, "source": source}, timeout=90)
        if r.get("status") != "success": raise RuntimeError(f"{name}: {r.get('errors') or r}")
        return str(found["id"])
    r = request("POST", f"/{kind}/saveOrUpdateJson", json_body={"source": source, "version": 1}, timeout=90)
    if not r.get("success"): raise RuntimeError(f"{name}: {r.get('message') or r}")
    return str(r["id"])

def walk_apps(entries, out):
    for e in entries:
        d = e.get("data") or {}
        if isinstance(d, dict): out.append(d)
        walk_apps(e.get("children") or [], out)
    return out

def find_instance(label):
    apps = walk_apps((request("GET", "/hub2/appsList") or {}).get("apps") or [], [])
    return next((str(a["id"]) for a in apps if a.get("name") == label), None)

def save_settings(iid, label, device_ids=()):
    """Done on the probe's main page: sets the label and device input, runs installed()/updated()."""
    cfg = request("GET", f"/installedapp/configure/json/{iid}")
    fields = [("_action_update", "Done"), ("formAction", "update"), ("id", iid),
              ("version", str(cfg["app"].get("version", 1))), ("appTypeId", ""), ("appTypeName", ""),
              ("currentPage", "mainPage"), ("pageBreadcrumbs", "[]"), ("label.type", "text"), ("label", label),
              ("probeDevice.type", "capability.actuator"), ("probeDevice.multiple", "false")]
    if device_ids: fields.append(("settings[probeDevice]", ",".join(device_ids)))
    fields += [("deviceList", "probeDevice"), ("", ""), ("referrer", f"{hub}/installedapp/list"),
               ("url", f"{hub}/installedapp/configure/{iid}/mainPage"), ("_cancellable", "false")]
    r = request("POST", "/installedapp/update/json", form=fields)
    if not isinstance(r, dict) or r.get("status") != "success": raise RuntimeError(f"settings save rejected: {r}")

def ensure_instance(type_id, label, device_ids=()):
    iid = find_instance(label)
    if iid is None:
        m = re.search(r"/installedapp/configure/(\d+)", redirect_location(f"/installedapp/create/{type_id}"))
        if not m: raise RuntimeError(f"could not create an instance of app type {type_id}")
        iid = m.group(1)
    save_settings(iid, label, device_ids)
    return iid

def status_json(iid):
    return request("GET", f"/installedapp/statusJson/{iid}")

def job_names(iid):
    return sorted((j.get("handler") or j.get("methodName") or "") for j in (status_json(iid).get("scheduledJobs") or []))

def app_state(iid):
    return {s["name"]: s.get("value") for s in status_json(iid).get("appState", [])}

def run_command(device_id, command, value=None):
    args = [] if value is None else [{"type": "STRING", "value": value}]
    request("POST", "/device/runmethod", json_body={"id": int(device_id), "method": command, "args": args}, expect="text")

def compile_rejected(kind, source, expect_text, msg_ok):
    """Save a throwaway type that must not compile; remove it if it does."""
    resp = request("POST", f"/{kind}/saveOrUpdateJson", json_body={"source": source, "version": 1}, timeout=90)
    if resp.get("success") or resp.get("id"):
        fail(f"{msg_ok}: it compiled")
        try: request("GET", f"/{'app/edit' if kind == 'app' else 'driver/editor'}/deleteJson/{resp['id']}")
        except Exception: pass
    else:
        check(expect_text in str(resp), msg_ok, f"unexpected save response: {resp}")

# ── Provision ─────────────────────────────────────────────────────────
section("Provision")

with open(app_source) as f: APP_SRC = f.read()
with open(driver_source) as f: DRV_SRC = f.read()
ST_SRC = APP_SRC.replace(f'name: "{APP_MT}"', f'name: "{APP_ST}"').replace("singleThreaded: false", "singleThreaded: true")
DRV_B_SRC = DRV_SRC.replace(f'name: "{DRV_A}"', f'name: "{DRV_B}"')

try:
    drv_a = put_code("driver", DRV_A, DRV_SRC)
    drv_b = put_code("driver", DRV_B, DRV_B_SRC)
    type_mt = put_code("app", APP_MT, APP_SRC)
    type_st = put_code("app", APP_ST, ST_SRC)
except Exception as e:
    die(f"Install/push failed: {e}")

devs = walk_apps((request("GET", "/hub2/devicesList") or {}).get("devices") or [], [])   # same tree shape as appsList
dev = next((d for d in devs if d.get("dni") == DEVICE_DNI), None)
if dev:
    device_id = str(dev["id"])
else:
    final = request("POST", "/device/save", form={"name": DEVICE_NAME, "label": DEVICE_NAME,
                    "deviceNetworkId": DEVICE_DNI, "deviceTypeId": drv_a}, expect="url")
    m = re.search(r"/device/edit/(\d+)", final)
    if not m: die(f"could not create the probe device (landed on {final})")
    device_id = m.group(1)

def device_full():
    return request("GET", f"/device/fullJson/{device_id}")

def set_device_driver(type_id):
    d = device_full()["device"]
    request("POST", "/device/update", expect="text", form={
        "id": device_id, "version": d["version"], "name": d["name"], "label": d.get("label") or d["name"],
        "deviceNetworkId": d["deviceNetworkId"], "deviceTypeId": type_id, "zigbeeId": d.get("zigbeeId") or "",
        "maxEvents": d.get("maxEvents", 11), "maxStates": d.get("maxStates", 100),
        "spammyThreshold": d.get("spammyThreshold", 300), "roomId": d.get("roomId") or 0,
        "groupId": d.get("groupId") or 0, "locationId": d.get("locationId"), "hubId": d.get("hubId"),
        "meshEnabled": "false", "retryEnabled": "false", "homeKitEnabled": "false",
        "dashboardIds": "", "tags": "", "defaultIcon": "", "notes": "", "controllerType": d.get("controllerType") or ""})

if str(device_full()["device"]["deviceTypeId"]) != str(drv_a):
    set_device_driver(drv_a)

try:
    iid_mt = ensure_instance(type_mt, LABEL_MT, [device_id])
    iid_mt2 = ensure_instance(type_mt, LABEL_MT2)
    iid_st = ensure_instance(type_st, LABEL_ST)
    iid_st2 = ensure_instance(type_st, LABEL_ST2)
except Exception as e:
    die(f"Instance provisioning failed: {e}")
instances = (iid_mt, iid_mt2, iid_st, iid_st2)
tokens = {iid: app_state(iid).get("accessToken") for iid in instances}
if not all(tokens.values()):
    die(f"Probe instances have no access token: {tokens}")
ok(f"probe apps {type_mt}/{type_st}, drivers {drv_a}/{drv_b}, instances {'/'.join(instances)}, device {device_id}")

def api(iid, path, timeout=90, **params):
    q = urllib.parse.urlencode({"access_token": tokens[iid], **params})
    try:
        with urllib.request.urlopen(f"{hub}/apps/api/{iid}/{path}?{q}", timeout=timeout) as r:
            return r.status, json.loads(r.read())
    except urllib.error.HTTPError as e:
        return e.code, None

def run_cmd(cmd, value=None):
    run_command(device_id, cmd, value)
    time.sleep(1.2)   # events <1s apart coalesce; see platform notes

# ── Sandbox ───────────────────────────────────────────────────────────
section("Sandbox")

_, sb = api(iid_mt, "sandbox")
check(sb["objectClassName"] == "java.lang.Integer", "getObjectClassName(1) == java.lang.Integer", f"getObjectClassName: {sb['objectClassName']}")
check(sb["topLevel"] is None, "top-level non-@Field variable reads as null inside methods", f"top-level variable: {sb['topLevel']}")
check(sb["dateParse"] == str(DATE_SAMPLE_EPOCH), "Date.parse(ISO with -0400 offset) works in the sandbox", f"Date.parse: {sb['dateParse']}")
check(str(sb["computeIfAbsent"]).startswith("made-"), "ConcurrentHashMap.computeIfAbsent with a closure runs", f"computeIfAbsent: {sb['computeIfAbsent']}")

probe_src = 'definition(name: "Arch Claims getClass Probe", namespace: "tests", author: "PJ", description: "", category: "", iconUrl: "", iconX2Url: "")\npreferences { page(name: "p") { section { } } }\nvoid installed() { log.debug((1).getClass().name) }\n'
resp = request("POST", "/app/saveOrUpdateJson", json_body={"source": probe_src, "version": 1}, timeout=90)
if resp.get("success") or resp.get("id"):
    fail("getClass() compiled; the sandbox no longer rejects it")
    try: request("GET", f"/app/edit/deleteJson/{resp['id']}")
    except Exception: pass
else:
    check("MethodCallExpression" in str(resp), "getClass() is rejected when the code is saved", f"unexpected save response: {resp}")

fqn_src = 'definition(name: "Arch Claims FQN Probe", namespace: "tests", author: "PJ", description: "", category: "", iconUrl: "", iconX2Url: "")\npreferences { page(name: "p") { section { } } }\nvoid installed() { }\ndef m() { new java.io.File("/tmp") }\n'
compile_rejected("app", fqn_src, "Importing [java.io.File] is not allowed", "a fully qualified class name is checked like an import")
fw_src = 'metadata { definition(name: "Arch Claims FirmwareUpdate Probe", namespace: "tests", author: "PJ") { capability "FirmwareUpdate" } }\n'
compile_rejected("driver", fw_src, "Capability 'FirmwareUpdate' not found", "capability \"FirmwareUpdate\" does not exist")
_, mk = api(iid_mt, "mkp")
check("NullPointerException" in str(mk.get("nested")), "MarkupBuilder: mkp is null inside a nested tag closure", f"nested mkp: {mk}")

api(iid_mt, "shared", write="from-mt")
_, peek = api(iid_mt2, "shared")
check(peek["writer"] == f"{iid_mt}:from-mt", "@Field static is shared by instances of the same app type",
      f"second instance saw {peek['writer']!r}")

# ── Push ──────────────────────────────────────────────────────────────
section("Code push")

api(iid_mt, "subscribe", mode="default")
for _ in range(3): api(iid_mt, "info")
_, before = api(iid_mt, "info")
put_code("app", APP_MT, APP_SRC.replace('PUSH_MARK = "base"', 'PUSH_MARK = "pushed"'))
time.sleep(1)
_, after = api(iid_mt, "info")
check(after["pushMark"] == "pushed", "pushed code runs immediately", f"pushMark after push: {after['pushMark']}")
check(after["updatedCount"] == before["updatedCount"] and after["initCount"] == before["initCount"],
      "push does not call updated() or initialize()", f"counts before {before} after {after}")
check(after["fieldCounter"] == 1, f"@Field static reset by push ({before['fieldCounter']} -> {after['fieldCounter']})",
      f"@Field static survived push ({before['fieldCounter']} -> {after['fieldCounter']})")
tag = f"push{int(time.time())}"
run_cmd("emit", tag)
_, post = api(iid_mt, "info")
check(tag in post["evDefault"], "subscriptions survive a push", f"handler did not see {tag}: {post['evDefault']}")
put_code("app", APP_MT, APP_SRC)

# ── Threading and async callbacks ─────────────────────────────────────
section("singleThreaded and async callbacks")

def endpoint_burst(iid, n=3, ms=1000):
    """Fire n concurrent endpoint calls; True when they ran strictly one after another.
    Each URL is unique: concurrent identical GETs share one execution and response."""
    out = [None] * n
    def worker(i): out[i] = api(iid, "sleep", ms=ms, tag=f"{time.time()}-{i}")[1]
    ts = [threading.Thread(target=worker, args=(i,)) for i in range(n)]
    for t in ts: t.start()
    for t in ts: t.join()
    starts = sorted(o["start"] for o in out)
    return all(b - a >= ms * 0.9 for a, b in zip(starts, starts[1:]))

def max_overlap(spans_a, spans_b=None):
    """Largest number of [in, out] spans running at one moment (across both lists if two are given)."""
    spans = list(spans_a) + list(spans_b or [])
    return max((sum(1 for o in spans if o[0] < s[1] and o[1] > s[0]) for s in spans), default=0)

BURSTS = 6
mt_serial = sum(endpoint_burst(iid_mt) for _ in range(BURSTS))
st_serial = sum(endpoint_burst(iid_st) for _ in range(BURSTS))
check(mt_serial == 0, f"without singleThreaded, concurrent endpoint calls overlap ({mt_serial}/{BURSTS} bursts serialized)",
      f"without singleThreaded, {mt_serial}/{BURSTS} bursts ran serialized")
check(st_serial == BURSTS, f"singleThreaded serializes concurrent endpoint calls ({st_serial}/{BURSTS} bursts)",
      f"singleThreaded serialized only {st_serial}/{BURSTS} endpoint bursts")

sleep_path = f"/apps/api/{iid_mt2}/sleep?access_token={tokens[iid_mt2]}&ms=3000"
ONE_HOST, FOUR_HOSTS = "127.0.0.1", "127.0.0.1,127.0.0.2,127.0.0.3,127.0.0.4"

def fan_in(iid, hosts, n=20, wait_s=120):
    api(iid, "asyncFire", n=n, targetPath=sleep_path, hosts=hosts)
    deadline = time.time() + wait_s
    while time.time() < deadline:
        time.sleep(5)
        _, r = api(iid, "asyncRead")
        if r["fanInFinalWrites"] >= 1: return r   # written by the last callback; plainKeys may never reach n
    return api(iid, "asyncRead")[1]

one = fan_in(iid_mt, ONE_HOST)
info(f"one destination: {one['maxRequestsInFlight']} requests in flight at most")
mt = fan_in(iid_mt, FOUR_HOSTS)
# Counted from the @Field concurrent map: separate state keys can lose a concurrent write, so they can't count callbacks.
check(mt["fanIn"] == 20 and mt["fanInStatuses"] == ["200"], "20 async calls: all callbacks ran with HTTP 200 (none lost)",
      f"async callbacks: {mt['fanIn']}/20, statuses {mt['fanInStatuses']}")
in_flight = mt["maxRequestsInFlight"]
if in_flight == DOCUMENTED_ASYNC_POOL:
    ok(f"async calls in flight at once, spread over 4 destinations: {in_flight}, matches the documented pool")
else:
    warn(f"async calls in flight at once, spread over 4 destinations: {in_flight}, documented pool is {DOCUMENTED_ASYNC_POOL}")
if one["maxRequestsInFlight"] < in_flight:
    ok(f"a single destination caps in-flight calls lower ({one['maxRequestsInFlight']}) than the app pool ({in_flight})")
check(mt["fanIn"] == 20 and mt["fanInFinalWrites"] == 1,
      "@Field static ConcurrentHashMap + AtomicInteger: 20/20 kept, one final state write",
      f"concurrent-map fan-in kept {mt['fanIn']}/20, final writes {mt['fanInFinalWrites']}")
# Separate keys lose an occasional write (docs/hubitat-platform-events-state.md), so this reports rather than checks.
if mt["plainKeys"] == 20:
    ok("separate top-level state keys from callbacks: 20/20 kept")
else:
    warn(f"separate top-level state keys from callbacks: {mt['plainKeys']}/20 kept (documented occasional loss)")
info(f"callbacks overlapping at most: {max_overlap(mt['callbackSpans'])}")
if mt["plainMap"] < 20 and mt["atomicMap"] < 20:
    ok(f"shared-map read-modify-write loses entries in both state ({mt['plainMap']}/20) and atomicState ({mt['atomicMap']}/20)")
else:
    warn(f"no read-modify-write loss this run: state {mt['plainMap']}/20, atomicState {mt['atomicMap']}/20 (race is timing-dependent)")

# Two singleThreaded instances of one type fan in at the same time.
results = {}
def st_worker(iid): results[iid] = fan_in(iid, FOUR_HOSTS)
ts = [threading.Thread(target=st_worker, args=(i,)) for i in (iid_st, iid_st2)]
for t in ts: t.start()
for t in ts: t.join()
st, st2 = results[iid_st], results[iid_st2]
check(max_overlap(st["callbackSpans"]) == 1, "singleThreaded runs async callbacks one at a time (no overlap)",
      f"singleThreaded callbacks overlapped: {max_overlap(st['callbackSpans'])} at once")
check(st["plainMap"] == 20 and st["atomicMap"] == 20,
      "singleThreaded: shared-map read-modify-write keeps 20/20 in state and atomicState",
      f"singleThreaded fan-in: state {st['plainMap']}, atomicState {st['atomicMap']}")
across = max_overlap(st["callbackSpans"], st2["callbackSpans"])
if across > 1:
    ok(f"singleThreaded is per instance: callbacks of two instances of one type overlapped ({across} at once)")
else:
    warn("callbacks of two singleThreaded instances never overlapped; serialization may be per app type")

# ── Lock matrix: which handler types wait for each other ──────────────
section("singleThreaded lock: running handler vs arriving handler")

LOCK_EXPECT = {   # (running, arriving) -> what singleThreaded does (full matrix: test-singlethreaded.sh); the control always runs during
    ("scheduled", "scheduled"): "waited", ("scheduled", "callback"): "waited", ("scheduled", "endpoint"): "waited",
    ("callback", "scheduled"): "waited", ("callback", "callback"): "waited", ("callback", "endpoint"): "waited",
    ("endpoint", "scheduled"): "waited", ("endpoint", "callback"): "waited",
}
slow_url = f"http://127.0.0.1:8080/apps/api/{iid_mt2}/sleep?access_token={tokens[iid_mt2]}&ms=2000"

def lock_case(iid, running, arriving):
    """Run one long handler and one arriving handler; return 'during' or 'waited'."""
    if running == "endpoint":
        api(iid, "lockArm", arriving=arriving, slowUrl=slow_url)
        long_span = api(iid, "sleep", ms=6000)[1]
        time.sleep(1)
        arrive = api(iid, "lockRead")[1]["arriving"]
    else:
        api(iid, "lockArm", running=running, arriving=arriving if arriving != "endpoint" else "", slowUrl=slow_url)
        endpoint_span = None
        if arriving == "endpoint":
            time.sleep(1.8)
            endpoint_span = api(iid, "sleep", ms=100)[1]
        time.sleep(8)
        r = api(iid, "lockRead")[1]
        long_span, arrive = r["running"], (endpoint_span or r["arriving"])
    if not long_span.get("start") or not arrive.get("start"):
        return "no data"
    return "during" if long_span["start"] < arrive["start"] < long_span["end"] else "waited"

for (running, arriving), expected in LOCK_EXPECT.items():
    st_got, ctl_got = lock_case(iid_st, running, arriving), lock_case(iid_mt, running, arriving)
    label = f"{arriving} arriving while {'an' if running == 'endpoint' else 'a'} {running} handler runs"
    if ctl_got != "during":
        warn(f"{label}: the control (no singleThreaded) {ctl_got}; this cell can't be judged")
    else:
        check(st_got == expected, f"singleThreaded: {label} -> {st_got}",
              f"singleThreaded: {label} -> {st_got}, expected {expected} (update the platform notes)")

# ── State commit ──────────────────────────────────────────────────────
section("state vs atomicState commit")

_, c = api(iid_mt, "commit")
check(c["otherRequestSaw"].get("atomic") == c["wrote"] and c["otherRequestSaw"].get("plain") != c["wrote"],
      "mid-method, atomicState is visible to another request and state is not",
      f"commit visibility: {c}")
token = f"t{int(time.time())}"
code, _ = api(iid_mt, "throwWrite", token=token)
st_after = app_state(iid_mt)
check(code == 500 and st_after.get("throwAtomic") == token and st_after.get("throwPlain") != token,
      "a handler that throws keeps its atomicState write and loses its state write",
      f"after throw: HTTP {code}, atomic={st_after.get('throwAtomic')!r}, plain={st_after.get('throwPlain')!r}")

# ── Scheduling ────────────────────────────────────────────────────────
section("Scheduling")

api(iid_mt, "runIn")
jobs = job_names(iid_mt)
check(jobs.count("noopDefault") == 1 and jobs.count("noopNoOverwrite") == 2,
      "runIn overwrites a same-name job by default; [overwrite:false] keeps both",
      f"scheduled jobs: {jobs}")

# runInMillis, runOnce and schedule overwrite a same-name job by default, like runIn
api(iid_mt, "schedOverwrite")
jobs = job_names(iid_mt)
for kind, dflt, keep in (("runInMillis", "noopMillis", "noopMillisKeep"), ("runOnce", "noopOnce", "noopOnceKeep"),
                         ("schedule", "noopCron", "noopCronKeep")):
    check(jobs.count(dflt) == 1 and jobs.count(keep) == 2,
          f"{kind} overwrites a same-name job by default; [overwrite:false] keeps both",
          f"{kind}: default-handler jobs {jobs.count(dflt)} (expected 1), overwrite:false jobs {jobs.count(keep)} (expected 2); jobs {jobs}")
api(iid_mt, "runIn")   # leave only the harmless runIn jobs

# ── In-place collection changes ───────────────────────────────────────
section("In-place changes to state and atomicState collections (app)")

IP_FRESH = {"m": {"k": 0}, "l": [0], "a": {"k": 0}}
IP_PLAIN_CHANGED = {"m": {"k": 1}, "l": [0, 1], "a": {"k": 1}}
for entry in ("endpoint", "scheduled", "callback"):
    api(iid_mt, "inPlaceSetup")
    api(iid_mt, "inPlaceMutate", entry=entry)
    for _ in range(10):
        time.sleep(0.5)
        ip = api(iid_mt, "inPlaceRead")[1]
        if ip.get("entry") == entry: break
    if ip.get("entry") != entry:
        fail(f"in-place changes from a {entry}: the mutation did not complete ({ip})")
        continue
    check(ip["plain"] == IP_PLAIN_CHANGED, f"in-place changes to a state collection persist ({entry}: map key, <<, alias)",
          f"state collection after in-place changes from a {entry}: {ip['plain']}, expected {IP_PLAIN_CHANGED}")
    check(ip["atomic"] == IP_FRESH, f"in-place changes to an atomicState collection are lost ({entry}: map key, <<, alias)",
          f"atomicState collection after in-place changes from a {entry}: {ip['atomic']}, expected the unchanged {IP_FRESH}")

section("Numeric state map keys (app)")

api(iid_mt, "numKeysWrite")
_, nk = api(iid_mt, "numKeysRead")
check(nk["keyClasses"] == ["java.lang.String", "java.lang.String"] and nk["byInt"] is None and nk["byLong"] is None
      and nk["byString1"] == "int" and nk["byString2"] == "long",
      "numeric state map keys come back as Strings: lookup by the number misses, by its string hits",
      f"numeric state keys on the next call: {nk}")

# ── Instance never saved with Done ────────────────────────────────────
section("An instance never saved with Done")

m = re.search(r"/installedapp/configure/(\d+)", redirect_location(f"/installedapp/create/{type_mt}"))
if not m:
    fail("could not create an unsaved instance")
else:
    iid_new = m.group(1)
    try:
        request("POST", "/installedapp/btn", form={"id": iid_new, "name": "probeButton",
                "settings[probeButton]": "clicked", "probeButton.type": "button"})
        time.sleep(8)
        ns = app_state(iid_new).get("neverSaved")
        check(ns == "armed", "a never-saved instance runs its button handler but drops the runIn it sets",
              f"never-saved instance state after 8 s: {ns!r} (expected 'armed'; 'ran' means runIn now runs)")
    finally:
        try: request("GET", f"/installedapp/delete/{iid_new}", expect="text", timeout=60)
        except Exception as e: warn(f"could not delete the unsaved instance {iid_new}: {e}")

# ── sendEvent dedup ───────────────────────────────────────────────────
section("sendEvent dedup and subscriber filtering")

def stored(value):
    evs = request("GET", f"/device/eventsJson/{device_id}") or []
    evs = evs if isinstance(evs, list) else evs.get("events", [])
    return sum(1 for e in evs if e.get("name") == "probe" and e.get("value") == value)

def emit_series(mode):
    api(iid_mt, "subscribe", mode=mode)
    tag = f"{mode}{int(time.time())}"
    for _ in range(3): run_cmd("emit", tag)
    run_cmd("emitForced", tag)
    time.sleep(1)
    _, i = api(iid_mt, "info")
    return stored(tag), i["evDefault"].count(tag), i["evUnfiltered"].count(tag)

s, d, u = emit_series("default")
check(s == 2 and d == 2, "default subscribers only: 3 same-value emits + 1 forced -> 2 stored, 2 delivered",
      f"default only: stored {s}, delivered {d}")
s, d, u = emit_series("both")
check(s == 4 and u == 4 and d == 2,
      "with a filterEvents:false subscriber: all 4 stored and delivered to it; default subscriber still gets 2",
      f"with unfiltered subscriber: stored {s}, unfiltered {u}, default {d}")

def activity():
    d = device_full()["device"]
    cs = d.get("currentStates") or {}
    probe_state = cs.get("probe") if isinstance(cs, dict) else next((s for s in cs if s.get("name") == "probe"), None)
    return d.get("lastActivityTime"), (probe_state or {}).get("date")
tag = f"la{int(time.time())}"
run_cmd("emit", tag); time.sleep(1.5)
a1, d1 = activity()
time.sleep(1)
run_cmd("emit", tag); time.sleep(1.5)
a2, d2 = activity()
check(a1 and a2 and a2 > a1 and d1 == d2, "an unchanged sendEvent advances lastActivityTime but not the attribute's date",
      f"lastActivityTime {a1} -> {a2}, state date {d1} -> {d2}")

# ── Device state and driver switch ────────────────────────────────────
section("Device state, data values and driver switch")

_, sd = api(iid_mt, "storeDevice")
_, rd = api(iid_mt, "readDevice")
check(sd["sameCall"] == DEVICE_NAME and rd["storedClass"] == "java.util.HashMap" and str(rd["nextCall"]).startswith("exception"),
      "a DeviceWrapper in state works in the same call and comes back as a plain HashMap",
      f"DeviceWrapper in state: same call {sd}, next call {rd}")

marker = f"m{int(time.time())}"
run_cmd("markState", marker)
run_cmd("markData", marker)
full = device_full()
check(full.get("deviceState", {}).get("probeState") == marker,
      "driver state is in /device/fullJson deviceState (what the device page's State Variables card shows)",
      f"deviceState: {full.get('deviceState')}")
run_cmd("clearLifecycle")
set_device_driver(drv_b)
time.sleep(2)
full = device_full()
data = full["device"].get("data") or {}
ran = [k for k in ("probeInstalled", "probeUpdated", "probeConfigured") if k in data]
check(not ran, "a driver switch calls none of installed(), updated() or configure()", f"lifecycle methods run by the switch: {ran}")
check(str(full["device"]["deviceTypeId"]) == str(drv_b), "POST /device/update switched the driver", f"driver still {full['device']['deviceTypeId']}")
check(data.get("probeData") == marker, "data values survive a driver switch", f"data after switch: {data}")
check(not full.get("deviceState"), "a driver switch clears device state", f"state after switch: {full.get('deviceState')}")
check("probeTypeUpdated" in data, "deviceTypeUpdated() runs on a driver switch", f"data after switch: {data}")
set_device_driver(drv_a)
time.sleep(2)
back = device_full()
check(not back.get("deviceState"), "state stays cleared after switching back to the original driver",
      f"state after switching back: {back.get('deviceState')}")

# ── Driver: in-place collection changes and atomicState write order ───
section("Driver: in-place changes and the state write-back")

def drv_data(key, tag):
    return json.loads((device_full()["device"].get("data") or {}).get(key) or "{}")

def drv_cmd(cmd, value=None, wait=0.7):
    run_command(device_id, cmd, value); time.sleep(wait)

for entry in ("command", "scheduled"):
    drv_cmd("ipSetup"); drv_cmd("ipMutate", entry, wait=1.5)
    tag = f"ip{entry}{int(time.time())}"
    drv_cmd("ipRead", tag)
    ipd = drv_data("probeInPlace", tag)
    if ipd.get("tag") != tag or ipd.get("entry") != entry:
        fail(f"driver in-place changes from a {entry}: the probe did not complete ({ipd})")
        continue
    check(ipd["plain"] == IP_PLAIN_CHANGED, f"driver: in-place changes to a state collection persist ({entry}: map key, <<, alias)",
          f"driver state collection after in-place changes from a {entry}: {ipd['plain']}, expected {IP_PLAIN_CHANGED}")
    check(ipd["atomic"] == IP_FRESH, f"driver: in-place changes to an atomicState collection are lost ({entry}: map key, <<, alias)",
          f"driver atomicState collection after in-place changes from a {entry}: {ipd['atomic']}, expected the unchanged {IP_FRESH}")

tok = f"w{int(time.time())}"
drv_cmd("atomicAfterState", tok); drv_cmd("atomicBeforeState", tok)
tag = f"at{int(time.time())}"
drv_cmd("atomicRead", tag)
at = drv_data("probeAtomic", tag)
if at.get("tag") != tag or at.get("aasPlain") != tok or at.get("absPlain") != tok:
    fail(f"driver atomicState probe did not complete: {at}")
else:
    check(at.get("absAtomic") == tok, "driver: an atomicState write made before the method's first state access persists",
          f"driver atomicState written before state access reads {at.get('absAtomic')!r}, expected {tok!r}")
    check(at.get("aasAtomic") != tok, "driver: an atomicState write made after the method's first state access is overwritten by the exit write-back",
          f"driver atomicState written after state access survived: {at.get('aasAtomic')!r} (ARCHITECTURE.md says it is overwritten)")

# ── Driver limits ─────────────────────────────────────────────────────
section("What only an app can do")

pref = next((x for x in device_full().get("settings") or [] if x.get("name") == "probeDevices"), {})
check(pref.get("type") == "capability.actuator" and not pref.get("options"),
      "a driver capability input compiles but offers no devices to pick", f"driver device input: {pref}")
run_cmd("setProbeDevice", device_id)
tag = f"l{int(time.time())}"
run_cmd("probeLimits", tag)
lim = json.loads((device_full()["device"].get("data") or {}).get("probeLimits") or "{}")
if lim.get("tag") != tag:
    fail(f"probeLimits did not report: {lim}")
else:
    check(lim.get("deviceSettingClass") == "java.lang.String", "a device id saved in a driver capability input reads back as a String",
          f"driver device setting class: {lim.get('deviceSettingClass')}")
    check(lim.get("subscribe") == "MissingMethodException", "subscribe() does not exist in a driver", f"driver subscribe(): {lim.get('subscribe')}")
    check(lim.get("getGlobalVar") == "MissingMethodException", "getGlobalVar() does not exist in a driver", f"driver getGlobalVar(): {lim.get('getGlobalVar')}")

map_src = 'metadata { definition(name: "Arch Claims mappings Probe", namespace: "tests", author: "PJ") { } }\nmappings { path("/x") { action: [GET: "x"] } }\n'
resp = request("POST", "/driver/saveOrUpdateJson", json_body={"source": map_src, "version": 1}, timeout=90)
if resp.get("success") or resp.get("id"):
    fail("mappings compiled in a driver")
    try: request("GET", f"/driver/editor/deleteJson/{resp['id']}")
    except Exception: pass
else:
    check("mappings" in str(resp), "mappings fails to compile in a driver", f"unexpected save response: {resp}")

# ── zigbee helper ─────────────────────────────────────────────────────
section("What the zigbee helper builds")

tag = f"z{int(time.time())}"
run_cmd("probeZigbee", tag)
zb = json.loads((device_full()["device"].get("data") or {}).get("probeZigbee") or "{}")
if zb.get("tag") != tag:
    fail(f"probeZigbee did not report: {zb}")
else:
    check("he cmd" in zb["on"] and "rattr" not in zb["on"], "zigbee.on() builds only the On/Off command, no attribute read", f"zigbee.on(): {zb['on']}")
    check("he raw" in zb["readAttribute"] and "{10 00 00 00 00}" in zb["readAttribute"],
          "zigbee.readAttribute() builds an `he raw` ZCL Read Attributes frame", f"readAttribute: {zb['readAttribute']}")
    check(zb["swapOctets8"] == "3412", "swapOctets swaps the first two bytes and drops the rest", f"swapOctets(\"12345678\"): {zb['swapOctets8']}")
    check(zb["clusterByHex"] == "ON_OFF_CLUSTER" and zb["clusterByName"].startswith("EXC"),
          "clusterLookup takes a hex string, not a cluster name", f"clusterLookup: hex {zb['clusterByHex']}, name {zb['clusterByName']}")
    check(zb["bindConstant"].startswith("EXC"), "zigbee has no BIND_MANAGEMENT_CLUSTER constant", f"BIND_MANAGEMENT_CLUSTER: {zb['bindConstant']}")
    check(zb["propertyCount"] == "6", "zigbee.properties has 6 entries", f"zigbee.properties: {zb['propertyCount']}")
    check("commandInt" not in zb["descKeys"] and "isValidForDataType" not in zb["descKeys"] and "attrInt" in zb["descKeys"],
          "parseDescriptionAsMap on a read attr has no commandInt or isValidForDataType", f"parseDescriptionAsMap keys: {zb['descKeys']}")

# ── HTTP subsystem ────────────────────────────────────────────────────
section("HTTP subsystem")

_, hp = api(iid_mt, "httpProbes")
check("refused" in str(hp.get("ownLanIp")).lower(), "an app can't reach its own hub's LAN IP on port 80", f"own LAN IP: {hp.get('ownLanIp')}")
check(hp.get("formClass") == "java.util.LinkedHashMap" and hp.get("formKeyCount") == 1 and hp.get("formModel") is None,
      "a form-encoded contentType parses a JSON reply into a one-key map whose fields read null",
      f"form contentType on JSON: {hp}")
check(str(hp.get("textClass")).endswith("TextResponseReader"), "contentType text/plain leaves the reply unparsed", f"text/plain: {hp.get('textClass')}")

# ── Async timeout vs queue wait ───────────────────────────────────────
section("Async HTTP timeout does not run while a call waits for one of the app's 8 slots")

TIMEOUT_S = 5
# 20 calls of 3 s over 4 destinations: the app pool of 8 holds the last ones back past the 5 s timeout
api(iid_mt, "timeoutFire", n=20, timeoutSecs=TIMEOUT_S, targetPath=sleep_path, hosts=FOUR_HOSTS)
for _ in range(20):
    time.sleep(1)
    tr = api(iid_mt, "timeoutRead")[1]
    if tr["count"] >= 20: break
lat = sorted(cb - sent for sent, cb, _ in tr["spans"])
timed_out = sum(1 for _, _, st in tr["spans"] if st != "200")
info(f"dispatch-to-callback ms: {lat}; non-200 callbacks: {timed_out}")
if tr["count"] < 20:
    fail(f"async timeout probe: only {tr['count']}/20 callbacks arrived")
else:
    check(timed_out == 0 and lat[-1] > TIMEOUT_S * 1000,
          f"a call that waited for a slot still got its full {TIMEOUT_S} s: none timed out and the slowest callback came {lat[-1]} ms after dispatch",
          f"ARCHITECTURE.md says the wait for one of the app's 8 slots is not timed, but {timed_out} call(s) timed out, slowest {lat[-1]} ms ({lat})")

# ── CORS ──────────────────────────────────────────────────────────────
section("CORS on the local OAuth API")

url = f"{hub}/apps/api/{iid_mt}/info?access_token={tokens[iid_mt]}"
with urllib.request.urlopen(urllib.request.Request(url, headers={"Origin": "http://example.test"}), timeout=15) as r:
    acao = r.headers.get("Access-Control-Allow-Origin")
    check(r.status == 200 and acao is None, "cross-origin GET returns 200 with no Access-Control-Allow-Origin", f"GET {r.status}, ACAO {acao!r}")
try:
    urllib.request.urlopen(urllib.request.Request(url, method="OPTIONS", headers={"Origin": "http://example.test",
                           "Access-Control-Request-Method": "GET"}), timeout=15)
    fail("OPTIONS preflight was accepted")
except urllib.error.HTTPError as e:
    check(e.code == 405, "OPTIONS preflight returns 405", f"OPTIONS returned {e.code}")

# ── Reboot (opt-in) ───────────────────────────────────────────────────
if DO_REBOOT:
    section("Scheduled jobs across a reboot (rebooting the hub)")
    DUE_SECS = 25   # due while the hub is down, so it is overdue when the hub returns
    api(iid_mt, "rebootArm", dueSecs=DUE_SECS)
    armed = app_state(iid_mt)
    jobs_before = job_names(iid_mt)
    info(f"armed: one-shot due in {DUE_SECS} s, far job in 1 h, every-minute cron; jobs {jobs_before}")
    request("POST", "/hub/reboot", expect="text")
    reboot_at = time.time()
    time.sleep(30)
    while True:
        try:
            with urllib.request.urlopen(f"{hub}/hub2/hubData", timeout=5) as r:
                if r.status == 200: break
        except Exception:
            pass
        if time.time() - reboot_at > 600: die("hub did not come back within 10 minutes", 1)
        time.sleep(5)
    back_at = time.time()
    info(f"hub answered again after {int(back_at - reboot_at)} s; waiting for overdue jobs to settle")
    time.sleep(150)
    _, rb = api(iid_mt, "rebootRead")
    fired = rb["fired"]
    jobs_after = job_names(iid_mt)
    rel = [(f["what"], round((f["at"] - rb["armedAt"]) / 1000), f["uptime"]) for f in fired]
    info(f"fired (handler, s after arming, hub uptime s): {rel}")
    info(f"jobs after reboot: {jobs_after}")
    check("rebootFar" in jobs_after, "a far-future runIn job survives the reboot", f"rebootFar missing after reboot: {jobs_after}")
    one_shot = [f for f in fired if f["what"] == "oneShot"]
    down_at = (rb.get("lastBeatBeforeReboot") or 0) - rb["armedAt"]   # ms after arming of the last beat before the reboot
    info(f"last heartbeat before the reboot: {down_at / 1000:.0f} s after arming; one-shot due at {DUE_SECS} s")
    if down_at / 1000 >= DUE_SECS:
        warn("the hub was still up when the one-shot fell due, so this run did not test an overdue job")
    else:
        # ARCHITECTURE.md documents that an overdue one-shot is dropped; a run after the reboot contradicts it.
        check(not one_shot, "a one-shot runIn that fell due while the hub was down was dropped: it never ran and left the job list",
              f"a one-shot runIn that fell due while the hub was down ran after it returned ({len(one_shot)} time(s)); ARCHITECTURE.md says it is dropped")
        # Recorded, not asserted, until a run settles it: runOnce without misfire, and the three
        # one-shot kinds with misfire: "ignore", all due while the hub was down.
        for key, ran in (rb.get("oneShots") or {}).items():
            if ran:
                info(f"{key}: ran {round((ran['at'] - rb['armedAt']) / 1000)} s after arming, at uptime {ran['uptime']} s; in job list after: {key in jobs_after}")
            else:
                info(f"{key}: never ran; in job list after: {key in jobs_after}")
    check(any(f["what"] == "everyMinute" and f["uptime"] < 600 for f in fired), "the cron schedule resumes after the reboot",
          "the cron schedule did not fire after the reboot")
    check(any(f["what"] == "systemStart" for f in fired), "the systemStart subscription fires", "no systemStart event seen")
    api(iid_mt, "runIn")   # replaces the reboot jobs with harmless ones

# ── Cleanup ───────────────────────────────────────────────────────────
section("Cleanup")
if KEEP:
    info("--keep: leaving probe apps, drivers and device on the hub")
else:
    time.sleep(5)   # let queued singleThreaded callbacks drain; a busy instance is slow to uninstall
    steps = [f"/installedapp/delete/{iid}" for iid in instances] + [f"/device/forceDelete/{device_id}/json"] \
        + [f"/app/edit/deleteJson/{tid}" for tid in (type_mt, type_st)] \
        + [f"/driver/editor/deleteJson/{tid}" for tid in (drv_a, drv_b)]
    left = []
    for step in steps:
        try: request("GET", step, expect="text", timeout=90)
        except Exception as e: left.append(f"{step} ({e})")
    if left: warn(f"cleanup incomplete, re-run or remove by hand: {left}")
    else: info("removed probe instances, app types, device and drivers")

elapsed = int(time.time() - start_time)
print(f"\n{passed} passed, {failed} failed, {warnings} warnings (in {elapsed}s, firmware {fw})")
if elapsed > RUNTIME_BUDGET and not DO_REBOOT:
    print(f"{YELLOW}NOTE: exceeded declared runtime budget of {RUNTIME_BUDGET}s{RESET}")
sys.exit(0 if failed == 0 else 1)
PYTHON_SCRIPT
