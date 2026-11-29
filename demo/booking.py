"""Run the no-key booking demo against the demo Compose project."""
import argparse
from datetime import datetime, timedelta, timezone
import json
import time
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen
from uuid import uuid4


class Client:
    def __init__(self, base):
        self.base = base.rstrip("/") + "/api"
        self.token = None

    def call(self, path, data=None, *, as_json=False, status=200, discard=False):
        headers = {"Authorization": "Bearer " + self.token} if self.token else {}
        body = None
        if data is not None:
            if as_json:
                headers["Content-Type"] = "application/json"
                body = json.dumps(data).encode()
            else:
                body = urlencode(data).encode()
        try:
            response = urlopen(Request(self.base + path, data=body, headers=headers), timeout=10)
        except HTTPError as error:
            if error.code != status:
                raise RuntimeError(f"{path} returned {error.code}: {error.read().decode()}") from error
            response = error
        with response:
            if response.status != status and not (status == 200 and 200 <= response.status < 300):
                raise RuntimeError(f"{path}: expected HTTP {status}, got {response.status}")
            if not discard:
                return json.load(response)["data"]

    def register(self):
        account = {"username": "demo_" + uuid4().hex, "password": uuid4().hex}
        self.call("/register", account)
        self.token = self.call("/login", account)["token"]


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def run(base):
    employee, colleague = Client(base), Client(base)
    for attempt in range(90):
        try:
            employee.call("/rooms", status=401, discard=True)
            break
        except (URLError, RuntimeError):
            if attempt == 89:
                raise
            time.sleep(1)
    employee.register()
    colleague.register()
    date = (datetime.now(timezone(timedelta(hours=8))).date() + timedelta(days=1)).isoformat()
    message = f"{date} 14点，10人用摄像头，开半小时，最多推迟半小时。"
    offer = employee.call("/assistant/messages", {"message": message}, as_json=True)
    require(offer["state"] == "CHOICES", "Expected a free camera room in the demo database")
    room = offer["rooms"][0]
    require(room["capacity"] >= 10 and "camera" in room["equipment"], "Room failed employee filters")
    print(f"1. {message} → {room['name']}", flush=True)
    blocker = colleague.call("/bookings", dict(date=date, start="14:00", end="14:30",
                                               room=room["id"], attendees=1))["id"]
    agenda = "/my-bookings?" + urlencode({"date": date})
    try:
        conflict = employee.call("/assistant/confirm", {"draftId": offer["draftId"], "room": room["id"]},
                                 as_json=True, status=409)
        require(conflict["state"] == "ALTERNATIVES", "Expected an alternative after the conflict")
        alternative = conflict["alternatives"][0]
        require(alternative["start"] == "14:30" and alternative["room"]["id"] == room["id"],
                "Alternative violated the requested room or time constraints")
        print("2. 同事先订了 14:00 → HTTP 409 → 推荐 14:30", flush=True)
        selection = dict(draftId=conflict["draftId"], room=room["id"], start=alternative["start"])
        employee.call("/assistant/confirm", selection, as_json=True, discard=True)
        bookings = employee.call(agenda)
        require(len(bookings) == 1, "Expected one booking after discarding the response body")
        booked = bookings[0]["id"]
        print(f"3. 丢弃首次确认响应体；从员工日程查到预约 {booked}", flush=True)
        replay = employee.call("/assistant/confirm", selection, as_json=True)
        require(replay["state"] == "BOOKED" and replay["bookingId"] == booked
                and [item["id"] for item in employee.call(agenda)] == [booked],
                "Retry returned a different receipt or duplicated the booking")
        print(f"4. 重试确认返回 {booked}；员工日程仅有这一笔预约", flush=True)
    finally:
        try:
            for item in employee.call(agenda):
                employee.call("/bookings/" + item["id"] + "/cancel", {})
        finally:
            colleague.call("/bookings/" + blocker + "/cancel", {})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", nargs="?", default="http://127.0.0.1:18080")
    run(parser.parse_args().base)
