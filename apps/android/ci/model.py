#!/usr/bin/env python3
"""Поддельная модель для проверок на планшете: отвечает, как ds-free, заранее известными словами и потоком.

    apps/android/ci/model.py 4999

Что просят, видно по инструкциям сервера; по ответу видно, что до модели дошло: картинка, тетрадь словами, прошлые реплики.
"""
import http.server, json, re, sys, time


def words(message):
    """Текст сообщения и сколько в нём картинок."""
    content = message["content"]
    if isinstance(content, str):
        return content, 0
    return "\n".join(p.get("text", "") for p in content), sum(p["type"] == "image_url" for p in content)


DRAWINGS = """Рисую, как растягивается пружина.
@рисунок Пружина
Слева стена, от неё пружина вправо, на конце груз. Стрелка — сила F. Снизу удлинение x.
@схема Закон Гука
flowchart TD
A[Растянули пружину] --> B{Вдвое сильнее?}
B -->|да| C[Сила вдвое больше]
B -->|нет| D[Сила прежняя]
@таблица Что здесь что
| Буква | Что это | Единица |
|---|---|---|
| k | жёсткость | Н/м |
| x | удлинение | м |
@график y = 2x"""

# Как пишет настоящий художник: имена, цикл на несколько строк, подписи; одна строка с ошибкой — остальные рисуются.
PICTURE = """size(520);
const wall = [120, 120], floor = [120, 400];
line(wall, floor, {width: 6});
line(floor, [900, 400], {width: 6});
for (let y = 140; y < 400; y += 40) {
  line([120, y], [90, y + 26], {width: 2.5});
}
const coil = [];
for (let i = 0; i <= 80; i++) coil.push([120 + i * 5, 290 - 44 * Math.sin(i * 0.785)]);
curve(coil, {color: blue});
rect([520, 220], 180, 180, {width: 6, fill: "orange"});
neverHeardOf(1, 2);
circle([610, 310], 12, {fill: ink});
arrow([700, 310], [860, 310], {color: red, width: 6});
label([866, 310], "F", "right", {color: red, size: 46});
line([120, 450], [520, 450], {dash: true, width: 2.5});
text([320, 482], "x = 3 см");
callout([300, 246], [330, 90], "пружина k = 200 Н/м");"""


def answer(messages):
    rules, _ = words(messages[0])
    data, images = words(messages[-1])
    asked = re.search(r'source="owner">\n(.*?)\n</', data, re.S)
    asked = asked.group(1) if asked else ""
    if "рисуешь в тетради школьника пером" in rules:
        return PICTURE
    if "живёшь в тетради" in rules:
        if "нарисуй" in asked.lower():
            return DRAWINGS
        # Второй круг того же ответа: программа уже посчитала.
        if "Программа напечатала" in data:
            return "Вышло " + data.split("Программа напечатала:")[1].split()[0] + "."
        if "программой" in asked:
            return "Считаю.\n@код\nlet s = 0;\nfor (let i = 1; i <= 100; i++) s += i;\nprint(s);"
        if "выдели" in asked:
            return "Выделяю формулу.\n@выдели зелёным\nзакон гука: F = kx\nчего здесь нет"
        if "дело" in asked:
            return "Передаю это главному агенту Qubite.\n@агент Поставь дело: решить № 5 про пружину"
        if "напиши" in asked:
            return "Пишу на лист.\n@лист\n# Закон Гука\nF = k · x"
        sheets = re.search(r"листов: (\d+)", data)
        seen = "вижу обведённое" if "который он обвёл" in data else "вижу лист" if images else "картинки нет"
        return (
            f"Это про пружину: {seen}, листов в тетради {sheets.group(1) if sheets else 0}, прошлых реплик {data.count('Вопрос: ')}.\n"
            "- сила растёт вместе с удлинением\n- жёсткость не меняется\n\n**Ответ:** F = 6 Н"
        )
    if "Проверь решение" in rules:
        steps = [
            {"t": "F = k · x", "box": [0.05, 0.05, 0.9, 0.25], "ok": True, "note": ""},
            {"t": "F = 60 Н", "box": [0.05, 0.6, 0.9, 0.3], "ok": False, "note": "200 · 0,03 = 6, а не 60"},
        ]
        return json.dumps({"steps": steps, "summary": "Ход верный, ошибка в счёте."}, ensure_ascii=False)
    if "одну подсказку" in rules:
        return "Вспомни, как сила связана с удлинением."
    if "строки его листа" in rules:
        return json.dumps({"lines": [{"n": n, "t": f"строка {n}"} for n in range(1, 13)]}, ensure_ascii=False)
    if '"tools"' in rules:
        return json.dumps({"say": "Готово: дело «Решить № 5 про пружину» в Планере.", "tools": []}, ensure_ascii=False)
    return "Не знаю такой задачи."


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["content-length"])))
        text = answer(body["messages"])
        usage = {"prompt_tokens": 100, "completion_tokens": 50}
        if not body.get("stream"):
            message = {"message": {"role": "assistant", "content": text}, "finish_reason": "stop"}
            data = json.dumps({"choices": [message], "usage": usage}).encode()
            self.send_response(200)
            self.send_header("content-type", "application/json")
            self.send_header("content-length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return
        self.send_response(200)
        self.send_header("content-type", "text/event-stream")
        self.send_header("connection", "close")
        self.end_headers()
        self.close_connection = True
        # Сначала «думает», потом пишет по нескольку букв: на планшете видно и то и другое.
        time.sleep(1.5)
        for start in range(0, len(text), 6):
            piece = {"choices": [{"delta": {"content": text[start : start + 6]}}]}
            self.wfile.write(f"data: {json.dumps(piece)}\n\n".encode())
            self.wfile.flush()
            time.sleep(0.06)
        end = {"choices": [{"delta": {}, "finish_reason": "stop"}], "usage": usage}
        self.wfile.write(f"data: {json.dumps(end)}\n\ndata: [DONE]\n\n".encode())

    def log_message(self, *_):
        pass


if __name__ == "__main__":
    http.server.ThreadingHTTPServer(("127.0.0.1", int(sys.argv[1])), Handler).serve_forever()
