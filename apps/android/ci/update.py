"""
Кнопка «Обновить» на эмуляторе: старая отладочная сборка находит новую, скачивает её с этого компьютера и ставит — сама и через
окно Android, как на Xiaomi.
"""
import functools, hashlib, http.server, json, pathlib, re, shutil, subprocess, sys, tempfile, threading, time
import xml.etree.ElementTree as ET

PKG = "online.qubiteapp.app"
PORT = 4190
SHOTS = pathlib.Path("shots"); SHOTS.mkdir(exist_ok=True)

def adb(*args): return subprocess.run(["adb", *args], capture_output=True, timeout=240)
def sh(cmd): return adb("shell", cmd).stdout.decode(errors="replace")
def shot(name): (SHOTS / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p").stdout)
def version(): return int((re.findall(r"versionCode=(\d+)", sh(f"dumpsys package {PKG}")) or [0])[0])
def find(label):
    sh("uiautomator dump /sdcard/ui.xml"); text = adb("exec-out", "cat", "/sdcard/ui.xml").stdout.decode(errors="replace")
    try: tree = ET.fromstring(text[text.index("<?xml"):])
    except (ValueError, ET.ParseError): return None
    for n in tree.iter("node"):
        if label in (n.get("text"), n.get("content-desc")):
            a = list(map(int, re.findall(r"\d+", n.get("bounds")))); return (a[0] + a[2]) // 2, (a[1] + a[3]) // 2
def wait(what, limit, ready):
    end = time.time() + limit
    while time.time() < end:
        got = ready()
        if got: return got
        time.sleep(1)
    shot("u-net"); print(sh("logcat -d -s QubiteUpdate")); sys.exit(f"не дождались: {what}")

old, new = (pathlib.Path(sys.argv[1]) / name for name in ("app-debug.apk", "app-debug-next.apk"))
site = pathlib.Path(tempfile.mkdtemp()); shutil.copy(new, site / "qubite.apk"); body = new.read_bytes()
asset = {"name": "qubite.apk", "size": len(body), "digest": "sha256:" + hashlib.sha256(body).hexdigest(), "browser_download_url": f"http://localhost:{PORT}/qubite.apk"}
(site / "releases.json").write_text(json.dumps([{"tag_name": "android-v0.1.2", "draft": False, "assets": [asset]}]))
taken = []
class Site(http.server.SimpleHTTPRequestHandler):
    def do_GET(self): taken.append(self.path); super().do_GET()
handler = functools.partial(Site, directory=str(site))
threading.Thread(target=http.server.ThreadingHTTPServer(("127.0.0.1", PORT), handler).serve_forever, daemon=True).start()

def begin(installer):
    """Старая сборка с чистого листа; ставить приложения из Qubite человек уже разрешил."""
    adb("uninstall", PKG); print(adb("install", "-t", str(old)).stdout.decode().strip())
    adb("reverse", f"tcp:{PORT}", f"tcp:{PORT}"); sh(f"setprop debug.qubite.releases http://localhost:{PORT}/releases.json"); sh(f"setprop debug.qubite.installer '{installer}'")
    sh(f"appops set {PKG} REQUEST_INSTALL_PACKAGES allow"); sh(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS"); taken.clear()
    sh(f"am start -W -n {PKG}/.shell.MainActivity"); return version()
def press(label, limit=90):
    at = wait(f"кнопка «{label}»", limit, lambda: find(label)); sh(f"input tap {at[0]} {at[1]}")

before = begin(""); wait("кнопка «Обновить»", 90, lambda: find("Обновить")); shot("u1-vyshla")
press("Обновить"); time.sleep(.6); shot("u2-hod")
wait("новая версия", 120, lambda: version() > before); print("версия:", before, "→", version())
wait("уведомление «обновлён»", 40, lambda: "Qubite обновлён до 0.1.2" in sh("dumpsys notification --noredact"))
sh(f"am start -W -n {PKG}/.shell.MainActivity"); time.sleep(6); shot("u3-gotovo")
if find("Обновить"): sys.exit("новая версия опять предлагает обновиться")

# Через окно Android. Передумал — скачанное не пропало: второй раз его не качают.
before = begin("window"); press("Обновить"); wait("окно установки", 60, lambda: find("Cancel")); shot("u4-okno")
press("Cancel", 5); press("Поставить", 20); press("Update", 30)
wait("новая версия из окна", 120, lambda: version() > before); print("через окно:", before, "→", version())
if taken.count("/qubite.apk") != 1: sys.exit(f"скачано не один раз: {taken}")
sh("setprop debug.qubite.releases ''"); sh("setprop debug.qubite.installer ''"); adb("uninstall", PKG)
print("обновление: ок")
