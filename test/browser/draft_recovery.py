"""Exercise draft recovery against the RoomBook demo in a real browser."""
import argparse
from datetime import datetime, timedelta, timezone
from uuid import uuid4

from playwright.sync_api import expect, sync_playwright


def data(response, status=200):
    assert response.status == status, f"{response.url}: {response.status} {response.text()}"
    return response.json()["data"]


def account(api):
    credentials = {"username": "ui_" + uuid4().hex, "password": uuid4().hex}
    data(api.post("/api/register", form=credentials), 201)
    token = data(api.post("/api/login", form=credentials))["token"]
    return credentials, {"Authorization": "Bearer " + token}


def sign_in(page, credentials):
    for name, value in credentials.items():
        page.locator(f"#auth [name={name}]").fill(value)
    page.get_by_role("button", name="登录", exact=True).click()
    expect(page.locator("#findDrafts")).to_be_visible()
    expect(page.get_by_role("button", name="发送", exact=True)).to_be_enabled()


def describe(page, message):
    page.locator("#chat textarea").fill(message)
    with page.expect_response(lambda r: r.url.endswith("/api/assistant/messages")) as response:
        page.get_by_role("button", name="发送", exact=True).click()
    offer = data(response.value)
    expect(page.locator("#rooms button").first).to_be_visible()
    return offer


def available_days(api, headers):
    today = datetime.now(timezone(timedelta(hours=8))).date()
    days = []
    for offset in range(1, 31):
        day = (today + timedelta(days=offset)).isoformat()
        rooms = data(api.get("/api/availability", headers=headers, params={
            "date": day, "start": "14:00", "end": "15:00", "people": 10, "equipment": "camera",
        }))
        if rooms:
            days.append(day)
        if len(days) == 2:
            return days
    raise AssertionError("The demo needs two days with a free camera room from 14:00 to 15:00")


def run(base, channel):
    with sync_playwright() as pw:
        api = pw.request.new_context(base_url=base)
        browser = pw.chromium.launch(channel=channel)
        owner, owner_headers = account(api)
        colleague, colleague_headers = account(api)
        days = available_days(api, owner_headers)
        original, later = [day + " 14点，10人用摄像头，开半小时，最多推迟半小时。" for day in days]
        try:
            tab = browser.new_page()
            tab.goto(base + "/assistant")
            sign_in(tab, owner)
            offer = describe(tab, original)
            tab.locator("#newBooking").click()
            describe(tab, later)

            tab.reload()
            sign_in(tab, colleague)
            tab.locator("#findDrafts").click()
            expect(tab.locator("#savedDrafts")).to_have_text("暂无可继续的预约草稿。")
            expect(tab.locator("#turns")).to_be_empty()

            tab.reload()
            sign_in(tab, owner)
            expect(tab.locator("#turns")).to_contain_text(later)
            expect(tab.locator("#turns")).not_to_contain_text(original)

            # A new browser context has neither the first tab's storage nor its login.
            device = browser.new_page()
            writes = []

            def track_writes(request):
                if request.method == "POST" and "/api/assistant/" in request.url:
                    writes.append(request.url)

            device.on("request", track_writes)
            device.goto(base + "/assistant")
            sign_in(device, owner)
            device.locator("#findDrafts").click()
            device.locator("#savedDrafts button").filter(has_text=original).click()
            expect(device.locator("#turns")).to_contain_text(original)
            assert not writes, "Restoring a draft sent a message or a confirmation"

            room = offer["rooms"][0]["id"]
            data(api.post("/api/bookings", headers=colleague_headers, form={
                "room": room, "attendees": 1, "date": days[0], "start": "14:00", "end": "14:30",
            }), 201)
            with device.expect_response(lambda r: r.url.endswith("/api/assistant/confirm")) as conflict:
                device.locator("#rooms button").first.click()
            assert data(conflict.value, 409)["state"] == "ALTERNATIVES"

            # Deliver the confirmation to the real server and drop only its reply to the browser.
            receipts = []

            def drop_reply(route):
                try:
                    receipts.append(data(route.fetch())["bookingId"])
                finally:
                    route.abort("failed")

            device.route("**/api/assistant/confirm", drop_reply, times=1)
            device.locator("#rooms button").filter(has_text="14:30").first.click()
            expect(device.locator("#retries button")).to_be_visible()
            assert len(receipts) == 1
            before_reload = len(writes)
            device.reload()
            sign_in(device, owner)
            expect(device.locator("#retries button")).to_be_visible()
            device.locator("#findDrafts").click()
            device.locator("#savedDrafts button").filter(has_text=later).click()
            expect(device.locator("#turns")).to_contain_text(later)
            assert len(writes) == before_reload, "Login or recovery resubmitted a confirmation"

            device.locator("#retries button").click()
            expect(device.locator("#turns")).to_contain_text(receipts[0])
            expect(device.locator("#rooms button").first).to_be_visible()
            expect(device.locator("#retries")).to_be_empty()
            device.reload()
            sign_in(device, owner)
            expect(device.locator("#turns")).to_contain_text(later)
            bookings = data(api.get("/api/my-bookings", params={"date": days[0]}, headers=owner_headers))
            assert [item["id"] for item in bookings] == receipts
            assert not data(api.get("/api/my-bookings", params={"date": days[1]}, headers=owner_headers))
        finally:
            try:
                for headers in (owner_headers, colleague_headers):
                    cancel_headers = {**headers, "Content-Type": "application/x-www-form-urlencoded"}
                    for day in days:
                        for item in data(api.get("/api/my-bookings", params={"date": day}, headers=headers)):
                            data(api.post(f"/api/bookings/{item['id']}/cancel", headers=cancel_headers, data=""))
            finally:
                browser.close()
                api.dispose()
    print("PASS: reload, account isolation, cross-browser recovery, live conflict and one receipt after a lost reply.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("base", nargs="?", default="http://127.0.0.1:18080")
    parser.add_argument("--channel", help="Use an installed browser, e.g. chrome or msedge")
    args = parser.parse_args()
    run(args.base.rstrip("/"), args.channel)
