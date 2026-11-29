"""Deterministic model boundary for the single scripted demo utterance."""
import json
import re
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


class Fixture(BaseHTTPRequestHandler):
    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        message = json.loads(request["messages"][-1]["content"])["message"]
        match = re.fullmatch(r"(\d{4}-\d{2}-\d{2}) 14点，10人用摄像头，开半小时，最多推迟半小时。", message)
        if (self.path != "/v1/chat/completions" or request["model"] != "demo-fixture"
                or not match):
            self.send_error(400, "Use the scripted demo utterance")
            return
        args = dict(date=match[1], start="14:00", people=10, equipment=["camera"],
                    durationMinutes=30, earlierMinutes=0, laterMinutes=30)
        tool = {"name": "searchAvailableRooms", "arguments": json.dumps(args)}
        response = {"choices": [{"message": {"tool_calls": [{"type": "function", "function": tool}]}}]}
        body = json.dumps(response).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

if __name__ == "__main__":
    ThreadingHTTPServer(("0.0.0.0", 8000), Fixture).serve_forever()
