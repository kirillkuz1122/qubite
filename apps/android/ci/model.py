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


def answer(messages):
    rules, _ = words(messages[0])
    data, images = words(messages[-1])
    asked = re.search(r'source="owner">\n(.*?)\n</', data, re.S)
    asked = asked.group(1) if asked else ""
    if "живёшь в тетради" in rules:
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
