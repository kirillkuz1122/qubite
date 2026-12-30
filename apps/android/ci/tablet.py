"""Живая проверка на эмуляторе планшета: ставит APK, рисует стилусом, снимает экраны в shots/."""
import pathlib, re, subprocess, sys, time, zipfile
import xml.etree.ElementTree as ET

PKG = "online.qubiteapp.app"
SHOTS = pathlib.Path("shots"); SHOTS.mkdir(exist_ok=True)
failures = []

def adb(*args, check=True, binary=False):
    r = subprocess.run(["adb", *args], capture_output=True, timeout=180)
    if check and r.returncode: raise RuntimeError(f"adb {args}: {r.stderr.decode()[:400]}")
    return r.stdout if binary else r.stdout.decode(errors="replace")
def sh(cmd, check=True): return adb("shell", cmd, check=check)
def shot(name): (SHOTS / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True)); print("снимок", name, flush=True)

def nodes():
    for _ in range(4):
        sh("uiautomator dump /sdcard/ui.xml", check=False)
        text = adb("exec-out", "cat", "/sdcard/ui.xml", check=False)
        try: return list(ET.fromstring(text[text.index("<?xml"):]).iter("node"))
        except (ValueError, ET.ParseError): time.sleep(1)
    return []
def find(label, wait=12):
    end = time.time() + wait
    while True:
        for n in nodes():
            if label in (n.get("text"), n.get("content-desc")):
                a = list(map(int, re.findall(r"\d+", n.get("bounds"))))
                return (a[0] + a[2]) // 2, (a[1] + a[3]) // 2
        if time.time() > end: return None
        time.sleep(1)
def tap(label, wait=12):
    at = find(label, wait)
    if not at:
        failures.append(f"нет «{label}»"); print("НЕТ", label, flush=True); shot(f"net-{len(failures)}"); return False
    sh(f"input tap {at[0]} {at[1]}"); time.sleep(1.2); return True

def reach(label):
    """Нажать на строку, которой в окне ещё не видно: прокрутить содержимое."""
    for _ in range(4):
        if find(label, 1): return tap(label)
        sh(f"input swipe {w // 2} {int(h * .7)} {w // 2} {int(h * .4)} 300"); time.sleep(.8)
    return tap(label, 1)

def away():
    """Окошко инструмента закрывает «Назад» — или само, как только коснулись листа."""
    sh("input keyevent 4"); time.sleep(.8)
def pen(points, hold=0):
    """Линия стилусом одной командой: быстрее, чем по одной."""
    x, y = points[0]
    cmd = [f"input stylus motionevent DOWN {x} {y}"] + [f"input stylus motionevent MOVE {x} {y}" for x, y in points[1:]]
    if hold: cmd.append(f"sleep {hold}")
    x, y = points[-1]; cmd.append(f"input stylus motionevent UP {x} {y}")
    sh("; ".join(cmd)); time.sleep(.3)
def alive(where):
    if not sh(f"pidof {PKG}", check=False).strip(): failures.append(f"приложение закрылось: {where}"); print("УПАЛО", where, flush=True)

if "assets/licenses.txt" not in zipfile.ZipFile(sys.argv[1]).namelist(): failures.append("в APK нет лицензий чужого кода")
adb("install", "-r", sys.argv[1])
sh("settings put global hide_error_dialogs 1"); sh("settings put secure stylus_handwriting_enabled 0"); sh("settings put system accelerometer_rotation 0"); sh("cmd locale set-device-locale ru-RU", check=False)
adb("logcat", "-c")
size = list(map(int, re.findall(r"\d+", sh("wm size")))); w, h = max(size[:2]), min(size[:2])
print("экран", w, h, flush=True)

# 1. Весь Qubite
sh(f"am start -W -n {PKG}/.shell.MainActivity"); time.sleep(20)
if find("Повторить", 1): tap("Повторить"); time.sleep(15)
shot("01-qubite"); alive("Qubite")

# 2. Рисование: пустая библиотека и новая тетрадь
sh(f"am start -W -a android.intent.action.VIEW -n {PKG}/.ink.screen.LibraryActivity"); time.sleep(3); shot("02-pusto"); alive("библиотека")
# 2а. Приглашение и обучение: уроки в движении, все значки
if tap("Показать"): time.sleep(3); shot("02-obuchenie"); reach("Чем кисти отличаются"); time.sleep(3); shot("02-obuchenie-kisti"); tap("Все значки"); time.sleep(1); shot("02-znachki"); tap("Закрыть"); alive("обучение")
tap("Новый рисунок"); shot("03-novyi"); tap("Тетрадь"); time.sleep(3); shot("04-tetrad"); alive("тетрадь")
# Главный ряд короткий: списки выпадают из кнопок. Дальше ищем инструменты по кнопкам — включаем все.
tap("Инструменты"); shot("04-instrumenty"); away(); tap("Ручка"); shot("04-kist"); away()
tap("Ещё"); reach("Перо, жесты и кнопки"); reach("Все сразу"); shot("04-vse-knopki"); away()

# 3. Письмо стилусом: волна, квадрат с удержанием, маркер
cx, cy = w // 2, h // 2
wave = [(cx - 500 + i * 25, cy - 200 + int(60 * __import__("math").sin(i / 2))) for i in range(40)]
pen(wave); pen([(cx - 450, cy - 60), (cx + 420, cy - 52)], hold=1); shot("05-shtrihi"); alive("письмо")
tap("Маркер"); pen([(cx - 500, cy - 200), (cx - 100, cy - 200), (cx + 300, cy - 200)]); time.sleep(1); shot("06-marker")
tap("Перо"); pen([(cx - 400 + i * 30, cy + 80 + (i % 2) * 70) for i in range(20)]); tap("Карандаш"); pen([(cx - 400 + i * 30, cy + 240 + (i % 2) * 60) for i in range(20)]); shot("07-kisti")
tap("Карандаш"); shot("08-nastroika"); away()
tap("Стабилизация"); shot("08-stabilizaciya"); tap("Плавно"); shot("08-plavno"); tap("Адаптивно"); away()
tap("Слои"); tap("Новый слой"); shot("08-sloi"); tap("Закрыть панель"); alive("слои")
pen([(cx - 120 + i * 12, cy - 30 + (i % 3) * 20) for i in range(20)]); tap("Слои"); tap("Скрыть слой"); shot("08-sloi-skryt"); tap("Показать слой"); tap("Закрыть панель")

# 3а. Заливка: замкнутая фигура и щелчок внутри
tap("Ручка"); r = 90
pen([(cx + 250 + int(r * __import__("math").cos(i / 5)), cy + 160 + int(r * __import__("math").sin(i / 5))) for i in range(33)])
tap("Заливка"); tap("Голубой"); pen([(cx + 250, cy + 160), (cx + 251, cy + 160)]); time.sleep(1.5); shot("08-zalivka"); alive("заливка"); tap("Ручка")

# 3б. Печатный текст: коснулся — напечатал — «Готово»
tap("Текст"); pen([(cx - 420, cy + 400), (cx - 419, cy + 400)]); time.sleep(1.5); sh("input text 'F=ma'"); time.sleep(1); shot("08-tekst"); tap("Готово"); alive("текст")
time.sleep(1); shot("08-tekst-na-liste")

# 3в. Цвета, фигуры, линейка, таблица
tap("Ручка"); tap("Все цвета"); shot("21-cveta"); tap("Мягкая"); time.sleep(.5); tap("Qubite"); away(); alive("цвета")
tap("Фигуры"); shot("22-figury"); tap("Звезда"); pen([(cx - 560, cy + 300), (cx - 480, cy + 360), (cx - 380, cy + 470)]); time.sleep(1); shot("22-zvezda")
if find("Прилипать к фигурам", 1): failures.append("окошко фигур не закрылось, когда начали рисовать")
alive("фигуры"); tap("Ручка")
tap("Инструменты"); shot("23-instrumenty"); tap("Линейка"); time.sleep(1); pen([(cx - 300 + i * 25, h // 2 - 8 + (i % 3) * 7) for i in range(25)]); shot("23-lineika"); alive("линейка")
tap("Инструменты"); tap("Трансп."); time.sleep(1); shot("23-transportir"); tap("Инструменты"); tap("Трансп."); away(); alive("транспортир")
tap("Вставить"); shot("24-vstavit"); tap("Наклейки и украшения"); time.sleep(1); shot("24-nakleiki"); tap("Бумага"); tap("Жёлтая бумажка"); time.sleep(1.5); shot("24-bumazhka"); tap("Удалить"); alive("наклейки")
tap("Вставить"); tap("Таблица"); tap("Вставить таблицу"); time.sleep(1); shot("24-tablica"); tap("Править"); time.sleep(1); shot("24-tablica-pravka"); tap("Готово"); tap("Удалить"); alive("таблица")

# 3в2. График с живым числом и схема
tap("Вставить"); tap("График по формуле"); time.sleep(.5); at = find("y = a·x² + b")
if at: sh(f"input tap {at[0]} {at[1]}"); time.sleep(1); sh("input text 'y=a*x^2-2'"); tap("Построить"); time.sleep(2); shot("31-grafik"); tap("Двигать числа"); time.sleep(1); tap("a: больше"); tap("a: больше"); time.sleep(1); shot("31-grafik-chisla"); away(); tap("Удалить"); alive("график")
tap("Вставить"); tap("Схема"); time.sleep(1.5); shot("32-shema"); tap("Править"); time.sleep(1.5); shot("32-shema-pravka"); tap("Блок"); time.sleep(1); shot("32-shema-blok"); tap("Готово"); time.sleep(1); tap("Удалить"); alive("схема")

# 3г. Бумага, листы, кнопка пера, проверка пера, лупа
tap("Ещё"); tap("Бумага"); shot("25-bumaga"); reach("A5"); time.sleep(1); shot("25-a5"); tap("A4"); tap("Закрыть"); alive("бумага")
tap("Все листы"); time.sleep(2); shot("26-listy"); tap("Новый лист"); time.sleep(2); shot("26-dva-lista"); tap("Действия с листом 2"); tap("В корзину"); time.sleep(1.5); shot("26-korzina"); tap("Закрыть панель"); alive("листы")
tap("Ещё"); reach("Перо, жесты и кнопки"); reach("Кнопка пера и жесты"); shot("27-zhesty"); tap("Держать кнопку пера"); shot("27-vybor"); tap("Лазерная указка"); time.sleep(.5); reach("Проверить перо: нажим, наклон, задержка"); time.sleep(1)
pen([(cx - 500 + i * 25, cy + 200 + (i % 5) * 30) for i in range(40)]); shot("27-proverka-pera"); tap("Закрыть"); tap("Закрыть"); alive("проверка пера")
tap("Ручка"); tap("Инструменты"); reach("Окно для мелкого письма"); time.sleep(2); pen([(300 + i * 12, h - 260 + (i % 4) * 30) for i in range(30)]); time.sleep(1); shot("28-lupa"); alive("лупа"); tap("Закрыть окно письма")
tap("Весь лист"); time.sleep(1)

# 4. Лассо, меню, вопрос агенту
tap("Лассо")
pen([(cx - 560, cy - 330), (cx + 560, cy - 330), (cx + 560, cy + 10), (cx - 560, cy + 10), (cx - 560, cy - 320)]); time.sleep(1); shot("09-lasso"); alive("лассо")
if tap("Нейт") and tap("Спросить…"): time.sleep(1); shot("10-agent"); tap("Закрыть панель")
tap("Удалить", 5); shot("11-udaleno"); tap("Отменить", 5); time.sleep(1); shot("12-otmena")

# 5. Меню и выход: рисунок остался в библиотеке и после полного закрытия
tap("Ещё"); shot("13-menu"); tap("Закрыть"); tap("К рисункам"); time.sleep(2); shot("14-biblioteka")
sh(f"am force-stop {PKG}"); sh(f"am start -W -a android.intent.action.VIEW -n {PKG}/.ink.screen.LibraryActivity"); time.sleep(3); shot("15-posle-zakrytiya")
if not any("Тетрадь," in (n.get("text") or "") for n in nodes()): failures.append("тетрадь пропала после закрытия")

# 5а. Папка и корзина
tap("Название, папка и корзина"); shot("29-papka"); at = find("Папка: без папки")
if at: sh(f"input tap {at[0]} {at[1]}"); time.sleep(1); sh("input text 'Fizika'"); tap("Сохранить"); time.sleep(1); shot("29-v-papke")
if not find("Fizika", 3): failures.append("папка не появилась")
tap("Fizika"); time.sleep(1)
tap("Название, папка и корзина"); tap("В корзину"); time.sleep(1); shot("30-korzina"); tap("Корзина: 1"); time.sleep(1); tap("Название, папка и корзина"); shot("30-vernut"); tap("Вернуть"); time.sleep(1)
if not any("Тетрадь," in (n.get("text") or "") for n in nodes()):
    # С квадратными папками восстановленная тетрадь возвращается внутрь своей папки «Fizika».
    tap("Fizika"); time.sleep(1)
if not any("Тетрадь," in (n.get("text") or "") for n in nodes()): failures.append("тетрадь не вернулась из корзины")

# 6. Черновик без краёв
tap("Новый рисунок"); tap("Черновик без краёв"); time.sleep(3)
pen([(cx - 300, cy - 200), (cx, cy + 200), (cx + 300, cy - 200), (cx - 300, cy - 200)], hold=1); time.sleep(1); shot("16-chernovik"); alive("черновик")

# 7. Тёмная тема и телефон
sh("cmd uimode night yes"); sh(f"am force-stop {PKG}")
sh(f"am start -W -a android.intent.action.VIEW -n {PKG}/.ink.screen.LibraryActivity"); time.sleep(3); shot("17-temnaya")
card = next((list(map(int, re.findall(r"\d+", n.get("bounds")))) for n in nodes() if (n.get("content-desc") or "").startswith("Тетрадь,")), None)
if not card and find("Fizika", 2):
    tap("Fizika"); time.sleep(1)
    card = next((list(map(int, re.findall(r"\d+", n.get("bounds")))) for n in nodes() if (n.get("content-desc") or "").startswith("Тетрадь,")), None)
if card: sh(f"input tap {(card[0] + card[2]) // 2} {(card[1] + card[3]) // 2}"); time.sleep(3); shot("18-temnaya-tetrad"); alive("тёмная тетрадь")
else: failures.append("в тёмной теме нет тетради")
sh("wm size 1080x2340; wm density 420"); sh(f"am force-stop {PKG}")
sh(f"am start -W -a android.intent.action.VIEW -n {PKG}/.ink.screen.LibraryActivity"); time.sleep(4); shot("19-telefon")
if tap("Как это работает"):
    time.sleep(1); shot("19-telefon-uroki"); tap("Чем кисти отличаются"); time.sleep(3); shot("19-telefon-urok"); tap("Попробовать"); time.sleep(4); shot("19-telefon-proba"); tap("Закончить"); tap("Ко всем урокам"); tap("Закрыть"); alive("обучение на телефоне")
tap("Новый рисунок"); tap("Черновик без краёв"); time.sleep(3); shot("20-telefon-chernovik"); alive("телефон")
tap("Нейт, агент в тетради"); time.sleep(1.5); shot("20-telefon-neit"); tap("Закрыть панель"); alive("Нейт на телефоне")
sh("wm size reset; wm density reset; cmd uimode night no")

log = adb("logcat", "-d", "-v", "brief"); (SHOTS / "logcat.txt").write_text(log)
# «FATAL EXCEPTION» бывает и у служебных программ эмулятора: своё падение узнаём по имени приложения.
crashes = [l for l in log.splitlines() if f"Process: {PKG}" in l or ("Fatal signal" in l and "qubite" in l)]
if crashes: failures.append("падение: " + "; ".join(crashes[:3]))
print("\n".join(failures) or "всё прошло", flush=True)
sys.exit(1 if failures else 0)
