"""Проверки холста на эмуляторе (InkViewTest): ставит отладочный APK, запускает, забирает снимки и скорость кадра."""
import pathlib, re, subprocess, sys

PKG = "online.qubiteapp.app"
SHOTS = pathlib.Path("shots"); SHOTS.mkdir(exist_ok=True)
def adb(*args): return subprocess.run(["adb", *args], capture_output=True, text=True, timeout=1_800)

folder = pathlib.Path(sys.argv[1])
shard = []
if len(sys.argv) != 2:
    index, count = map(int, sys.argv[2:])
    if not 0 <= index < count:
        sys.exit("Неверный номер части проверок холста")
    shard = ["-e", "numShards", str(count), "-e", "shardIndex", str(index)]
    print(f"Холст: часть {index + 1} из {count}", flush=True)
adb("uninstall", PKG)
for name in ("app-debug.apk", "app-debug-androidTest.apk"):
    r = adb("install", "-r", "-t", str(folder / name)); print(name, r.stdout.strip() or r.stderr.strip(), flush=True)
# Доступ ко всем файлам человек включает в настройках Android сам; здесь его даём командой.
for grant in ("MANAGE_EXTERNAL_STORAGE",): adb("shell", "appops", "set", "--uid", PKG, grant, "allow")
for grant in ("ACCESS_MEDIA_LOCATION", "POST_NOTIFICATIONS"): adb("shell", "pm", "grant", PKG, f"android.permission.{grant}")
adb("logcat", "-c")
# Чужие окна «Pixel Launcher не отвечает» закрыли бы экран посреди проверки.
adb("shell", "settings", "put", "global", "hide_error_dialogs", "1"); adb("shell", "am", "broadcast", "-a", "android.intent.action.CLOSE_SYSTEM_DIALOGS")
# Вывод — сразу в файл: если проверка зависнет, видно, какая.
LIMIT = 45 * 60
with (SHOTS / "canvas.txt").open("w") as told:
    run = subprocess.Popen(["adb", "shell", "am", "instrument", "-w", "-r", *shard, f"{PKG}.test/androidx.test.runner.AndroidJUnitRunner"], stdout=told)
    try: run.wait(LIMIT)
    except subprocess.TimeoutExpired: run.kill(); print(f"не уложились в {LIMIT // 60} минут", flush=True)
out = (SHOTS / "canvas.txt").read_text(errors="replace")
subprocess.run(["adb", "pull", f"/sdcard/Android/data/{PKG}/files/shots/.", str(SHOTS)], capture_output=True)
speed = SHOTS / "speed.txt"
if speed.exists(): print("скорость:", speed.read_text().strip())
(SHOTS / "canvas-logcat.txt").write_text(adb("logcat", "-d", "-v", "brief").stdout)
names = re.findall(r"INSTRUMENTATION_STATUS: test=(.*)", out); codes = re.findall(r"INSTRUMENTATION_STATUS_CODE: (-?\d+)", out)
for name, code in sorted({(n, c) for n, c in zip(names, codes) if c != "1"}): print({"0": "ок"}.get(code, "ПЛОХО"), name)
if codes and codes[-1] == "1": print("не закончилась:", names[len(codes) - 1])
print(out[out.rfind("INSTRUMENTATION_RESULT"):][:3000])
adb("uninstall", PKG); adb("uninstall", PKG + ".test")
sys.exit(0 if run.returncode == 0 and re.search(r"OK \([1-9]\d* tests?\)", out) else 1)
