"""The Android client's mic and Live paths: a refused tap does not end the
task, no model call that cannot change anything, one-step web searches, and
Live acting on the names in the phone's element table.

No TCP, model or OS input: real WebSocket frames against a fake planner.
"""

import asyncio
import json

import pytest

from brain_host import as_brain_host
from test_background_recovery import planner, refuse
from test_live_agent_refs import _jpeg
from test_server import ack, client, send, until

from freefall import instant, web_search
from freefall.commands import parse_line
from freefall.config import Config
from freefall.decide.fake import FakeDecider
from freefall.elements import parse_table
from freefall.live.resolve import Resolver, match_ax
from freefall.providers import quota
from freefall.providers._http import quota_details
from freefall.providers.base import ProviderError
from freefall.safety.gate import SafetyGate
from freefall.server.dispatch import MAX_RECOVERIES_ANDROID, recoverable
from freefall.server.session import Session
from freefall.types import Frame

PHONE = [
    dict(role="field", id="url_bar", placeholder="Search or type URL", x=60, y=60, w=500, h=60),
    dict(role="button", label="Home", id="home_button", x=0, y=60, w=60, h=60),
    dict(role="text", title="Gallery", x=40, y=700, w=100, h=100),
    dict(role="button", label="Send", x=600, y=1500, w=80, h=80),
    dict(role="field", id="search_box_text", title="Search", x=60, y=400, w=500, h=60),
    dict(role="tab", title="Images", x=300, y=200, w=80, h=60),
]


def phone(mode="drive"):
    return client(mode, platform="android", drive_consent=True, confirmations=False)


# ------------------------------------------------------------- the mic (planner)


def run_phone(monkeypatch, turns, script, text="find Elon Musk"):
    """Play `script` [(line, error or None)...] as the phone; returns what the planner saw."""
    as_brain_host(monkeypatch, "linux")
    seen = []
    planner(monkeypatch, turns, seen)

    async def run():
        async with phone() as (ws, s):
            s.cfg.provider = "openrouter:test/planner"
            s.cfg.app_response_timeout_s = 0.01
            await send(ws, "input.text.append", text=text)
            for line, error in script:
                c = (await until(ws, "computer.commands"))["cmds"][0]
                assert c["line"] == line
                await (ack(ws, c) if error is None else refuse(ws, c, error))
            await until(ws, "task.updated", state="done")
            assert not s.stopped

    asyncio.run(run())
    return seen


def test_the_reported_task_goes_on_after_the_browser_opened(monkeypatch):
    """0.3.8 on a phone: `open "Chrome"` ran, the tap written in the same reply
    came back as no_frame_mapping, and the task ended at the open browser.
    That tap was aimed at the old screen: it must not even be sent."""
    seen = run_phone(
        monkeypatch,
        [['open "Chrome"', "click 60 50", 'type "elon"', 'done "x"'], ["click 20 20"], ['done "found"']],
        [('open "Chrome"', None), ("click 20 20", None), ('done "found"', None)],
    )
    assert "changed the screen" in seen[1][1] and "click 60 50" in seen[1][1]


@pytest.mark.parametrize(
    "error", ["no_frame_mapping", "stale_target", "bad_command: no text field has focus", "ax_press_failed"]
)
def test_a_refused_tap_in_phone_mode_is_feedback(monkeypatch, error):
    seen = run_phone(
        monkeypatch,
        [["click 60 50"], ["click 20 20"], ['done "found"']],
        [("click 60 50", error), ("click 20 20", None), ('done "found"', None)],
    )
    assert "click 60 50 did not run" in seen[1][1]
    assert "The user interrupted" not in seen[1][1]


def test_done_right_after_open_finishes_in_one_turn(monkeypatch):
    seen = run_phone(
        monkeypatch,
        [['open "Gallery"', 'done "opened"']],
        [('open "Gallery"', None), ('done "opened"', None)],
        text="show me my photos please",
    )
    assert len(seen) == 1


def test_refusals_on_a_phone_are_still_capped_and_say_why(monkeypatch):
    as_brain_host(monkeypatch, "linux")
    seen = []
    planner(monkeypatch, [[f"click {n} 50"] for n in (10, 40, 70, 100, 25, 55, 85)], seen)

    async def run():
        async with phone() as (ws, s):
            s.cfg.provider = "openrouter:test/planner"
            await send(ws, "input.text.append", text="find it")
            for _ in range(MAX_RECOVERIES_ANDROID + 1):
                c = (await until(ws, "computer.commands"))["cmds"][0]
                await refuse(ws, c, "bad_command: tap failed")
            await until(ws, "task.updated", state="stopped")

    asyncio.run(run())
    assert len(seen) == MAX_RECOVERIES_ANDROID + 1


@pytest.mark.parametrize(
    "error",
    [
        "denied",
        "bad_command: stopped by the user",
        "bad_command: interrupted by the user",
        "bad_command: drive needs consent",
        "bad_command: mode drive in a dry-run session",
        "bad_command: Freefall's accessibility service is off",
        "no acknowledgement",
        "",
        None,
    ],
)
def test_what_still_ends_a_phone_task(error):
    assert recoverable(error, "drive", "android") is None


def test_other_platforms_still_fail_closed_in_drive():
    for platform in (None, "macos", "windows", "linux"):
        assert recoverable("no_frame_mapping", "drive", platform) is None


def test_confirmations_off_on_a_phone_asks_no_model_but_keeps_the_rules(monkeypatch):
    as_brain_host(monkeypatch, "linux")

    def check(line, confirmations=False):
        d = FakeDecider({"risk": 4})
        gate = SafetyGate(d, live=True, confirmations=confirmations, platform="android")
        return d, asyncio.run(gate.check(parse_line(line)))

    d, v = check("click 10 10")
    assert v.action == "allow" and not d.calls
    d, v = check('type "sudo rm -rf /"')
    assert v.action == "deny"
    d, v = check("click 10 10", confirmations=True)
    assert len(d.calls) == 1 and v.action != "allow"


# ------------------------------------------------------------- one-step searches


@pytest.mark.parametrize(
    "text, address",
    [
        ("open browser go to Wikipedia search until Elon Musk", "https://en.wikipedia.org/w/index.php?search=elon%20musk"),
        ("Open Chrome, go to YouTube and search for lofi beats.", "https://www.youtube.com/results?search_query=lofi%20beats"),
        ("search C++ on google", "https://www.google.com/search?q=c%2B%2B"),
        ("open google and search until dawn", "https://www.google.com/search?q=until%20dawn"),
        ("open browser and go to wikipedia", "https://en.wikipedia.org/"),
    ],
)
def test_web_searches_open_their_result(text, address):
    intent = instant.match(text, platform="android")
    assert intent and instant.plan(intent, 720, 1600) == [f'open "{address}"']
    assert instant.match(text, platform="macos") is None or "http" not in str(instant.match(text, platform="macos").text)


@pytest.mark.parametrize(
    "text",
    [
        "open YouTube and search for lofi beats and play the first video",
        "open Swiggy and search pizza",
        "open chrome and search pizza on swiggy",
        "search elon musk",
        "open chrome",
        "open the internet and tell me a joke",
        "find the button on google",
        "open whatsapp and send hi to mom",
        "google maps",
    ],
)
def test_anything_more_goes_to_the_model(text):
    assert web_search.link(text) is None


def test_faster_scrolls_are_instant_and_longer():
    def far(text):
        intent = instant.match(text, platform="android")
        assert intent, text
        return int(instant.plan(intent, 720, 1767)[0].split()[-1])

    assert far("scroll down") < far("scroll down more") < far("scroll down faster")
    assert far("more scroll down faster") == far("scroll down faster")
    assert far("scroll up faster") == -far("scroll down faster")
    assert instant.match("scroll down faster", platform="macos") is None


# ------------------------------------------------------------- quota


class Model:
    def __init__(self, name, *outcomes):
        self.name, self.outcomes, self.calls = name, list(outcomes), 0

    async def stream(self, messages, **kw):
        self.calls += 1
        out = self.outcomes.pop(0) if self.outcomes else "ok"
        if isinstance(out, Exception):
            raise out
        yield out


def limited(text="HTTP 429 from x", retry_after=None):
    return ProviderError(text, status=429, retry_after=retry_after)


async def read(p):
    return "".join([c async for c in p.stream([])])


@pytest.fixture(autouse=True)
def no_rest():
    quota._resting.clear()
    yield
    quota._resting.clear()


def test_a_model_out_of_quota_hands_over_and_rests():
    a, b = Model("a", limited()), Model("b")
    p = quota.QuotaFallback([a, b])

    async def run():
        assert await read(p) == "ok" and p.name == "b"
        assert await read(p) == "ok" and (a.calls, b.calls) == (1, 2)

    asyncio.run(run())


def test_only_a_quota_error_hands_over():
    a, b = Model("a", ProviderError("HTTP 401 from x", status=401)), Model("b")
    with pytest.raises(ProviderError, match="401"):
        asyncio.run(read(quota.QuotaFallback([a, b])))
    assert b.calls == 0


def test_every_model_limited_waits_for_a_short_limit_once(monkeypatch):
    slept = []

    async def sleep(s):
        slept.append(s)
        quota._resting.clear()

    monkeypatch.setattr(quota.asyncio, "sleep", sleep)
    a, b = Model("a", limited(retry_after=8)), Model("b", limited(retry_after=30))
    assert asyncio.run(read(quota.QuotaFallback([a, b], patient=True))) == "ok"
    assert len(slept) == 1 and 7 < slept[0] < 9
    daily = "HTTP 429 from x: quota [daily limit]"
    a, b = Model("a", limited(daily, 3)), Model("b", limited(daily, 3))
    with pytest.raises(ProviderError, match="daily"):
        asyncio.run(read(quota.QuotaFallback([a, b], patient=True)))
    assert len(slept) == 1


def test_gemini_quota_details():
    body = json.dumps(
        {"error": {"code": 429, "details": [
            {"violations": [{"quotaId": "GenerateRequestsPerMinutePerProjectPerModel-FreeTier"}]},
            {"retryDelay": "12.5s"},
        ]}}
    ).encode()
    assert quota_details(429, body) == (" [per-minute limit]", 12.5)
    assert quota_details(429, b'{"quotaId": "GenerateRequestsPerDayPerProjectPerModel-FreeTier"}') == (" [daily limit]", None)
    assert quota_details(500, body) == ("", None)


# ------------------------------------------------------------- Live


@pytest.mark.parametrize(
    "target, at",
    [
        ("the search field", 4),
        ("address bar", 0),
        ("url bar", 0),
        ("Search or type URL", 0),
        ("Gallery icon", 2),
        ("send button", 3),
        ("Images tab", 5),
    ],
)
def test_live_finds_phone_elements_by_role_and_name(target, at):
    found = match_ax(target, PHONE)
    assert found and found[0] is PHONE[at], found


def test_a_miss_asks_no_model_when_the_screen_has_names():
    class Never:
        name = "never"

        async def decide(self, *a, **kw):
            raise AssertionError("asked")

        async def locate(self, *a, **kw):
            raise AssertionError("asked")

    async def run():
        async def query():
            return PHONE

        r = Resolver(query, Never(), lambda: None, chooser=Never())
        assert await r.find("checkout basket", wait_s=0, ask_models=False) is None

    asyncio.run(run())


def live_phone(ran):
    s = Session(Config(provider="fake:scripted", decider="local", grounder="", live_provider="fake:fixture"))
    s.capabilities = {"ax.query", "ax.elements"}
    s.platform, s.mode = "android", "drive"
    s.tables_allowed = lambda: True  # no socket here
    s.ring.push(Frame(_jpeg(720, 1600), 720, 1600, s.clock.now()))
    s.elements.put(
        parse_table(
            dict(table="t1", frame_seq=s.ring.newest().seq, frame=[720, 1600], elements=[dict(n=i + 1, **e) for i, e in enumerate(PHONE)])
        )
    )

    async def query():
        return PHONE

    async def act(lines):
        ran.extend(lines)
        return [f"{lines[0]} (ok)"]

    s.ax_query, s.live_act = query, act
    return s


def test_live_act_answers_with_the_new_screen():
    async def run():
        ran = []
        s = live_phone(ran)
        await s.live_start()
        try:
            out = await s.live.tool_act(['click @"address bar"', "wait 800", 'type "cats"', "press return"])
            assert out["ok"], out
            assert ran == ["click 310 90", 'type "cats"', "press return"]
            assert "field: Search or type URL" in out["screen"] and "button: Send" in out["screen"]
            miss = await s.live.tool_act(['click @"checkout basket"'])
            assert not miss["ok"] and "could not find" in miss["error"] and miss["screen"] == out["screen"]
        finally:
            await s.live_stop()

    asyncio.run(run())


def test_live_waits_for_the_screen_to_be_still():
    async def run():
        ran = []
        s = live_phone(ran)
        await s.live_start()
        try:
            async def animate():
                for i in range(4):
                    await asyncio.sleep(0.1)
                    s.ring.push(Frame(_jpeg(720, 1600) + bytes([i]), 720, 1600, s.clock.now(), changed=True))

            job = asyncio.create_task(animate())
            t0 = asyncio.get_running_loop().time()
            await s.live.tool_act(['click @"Send"'])
            took = asyncio.get_running_loop().time() - t0
            await job
            assert 0.55 < took < 1.6, took
        finally:
            await s.live_stop()

    asyncio.run(run())
