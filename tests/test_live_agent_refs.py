"""Tests for LiveAgent target reference resolution in act() command lines."""

from __future__ import annotations

import asyncio
from io import BytesIO

from PIL import Image

from freefall.config import Config
from freefall.server.session import Session
from freefall.types import Frame

FIXTURE = [
    dict(role="AXTextField", placeholder="Search", id="search-field", x=907, y=558, w=259, h=20),
    dict(role="AXButton", label="Search", id="search-button", x=1172, y=558, w=57, h=20),
    dict(role="AXButton", title="Jev result 1", id="result-1", x=907, y=612, w=90, h=16),
]


def _jpeg(w: int = 1280, h: int = 831) -> bytes:
    buf = BytesIO()
    Image.new("RGB", (w, h), "black").save(buf, "JPEG")
    return buf.getvalue()


def _session() -> Session:
    cfg = Config(provider="fake:scripted", decider="local", grounder="", live_provider="fake:fixture")
    s = Session(cfg)
    s.capabilities = {"ax.query"}
    s.ring.push(Frame(_jpeg(), 1280, 831, s.clock.now()))

    async def ax_query():
        return FIXTURE

    s.ax_query = ax_query
    return s


def test_text_commands_keep_at_refs_and_emails_verbatim():
    async def run():
        s = _session()
        await s.live_start()
        try:
            a = s.live
            found = await a.tool_find("Search button")
            assert found["ref"] == "t1"

            # Typing a word glued to @t1 (as in an address) or text mentioning @t1 / @"..." must not fail or substitute coordinates.
            for line in (
                'type "alice@t1"',
                'type "bob@t99, hi"',
                'type "ping @t1"',
                "type 'ask @\"Search button\"'",
                'say "Look at @t1"',
            ):
                resolved, err = await a._resolve_line(line)
                assert err is None, (line, err)
                assert resolved == line
        finally:
            await s.live_stop()

    asyncio.run(run())


def test_drag_resolves_both_target_refs():
    async def run():
        s = _session()
        await s.live_start()
        try:
            a = s.live
            # Two inline @"..." descriptions in one drag line.
            resolved, err = await a._resolve_line('drag @"search field" @"Search button"')
            assert err is None, err
            assert resolved == "drag 1036 568 1200 568"

            # Two @tN refs in one drag line.
            resolved_refs, err_refs = await a._resolve_line("drag @t1 @t2")
            assert err_refs is None, err_refs
            assert resolved_refs == "drag 1036 568 1200 568"
        finally:
            await s.live_stop()

    asyncio.run(run())


def test_point_resolves_target_refs():
    # point shows a place (Guide); its @tN and @"..." expand like a click's.
    async def run():
        s = _session()
        await s.live_start()
        try:
            a = s.live
            found = await a.tool_find("Search button")
            resolved, err = await a._resolve_line(f"point @{found['ref']}")
            assert err is None, err
            assert resolved == "point 1200 568"
            resolved, err = await a._resolve_line('point @"search field"')
            assert err is None, err
            assert resolved == "point 1036 568"
            resolved, err = await a._resolve_line('point @t1 "Press here, not @t2"')
            assert err is None, err
            assert resolved == 'point 1200 568 "Press here, not @t2"'
            # A point instruction is text: an @ inside it stays as written.
            resolved, err = await a._resolve_line('point "see @t1"')
            assert err is None, err
            assert resolved == 'point "see @t1"'
        finally:
            await s.live_stop()

    asyncio.run(run())


def test_drag_rejects_ungrounded_destination_coordinates():
    async def run():
        s = _session()
        await s.live_start()
        try:
            a = s.live
            found = await a.tool_find("Search button")
            for bad in (f"drag @{found['ref']} 100 100", "drag 1200 568 100 100"):
                resolved, err = await a._resolve_line(bad)
                assert resolved is None, bad
                assert err is not None and "raw coordinates" in err, (bad, err)
        finally:
            await s.live_stop()

    asyncio.run(run())


def test_android_live_swipes_need_no_target_and_use_the_phone_prompt():
    """Live on the Android phone: `swipe left` is the instant swipe through the
    middle of the frame (the finger moves left: the next photo or page), and
    the instructions describe a phone, not a Mac."""
    from freefall.live.agent import LIVE_PROMPT, LIVE_PROMPT_ANDROID

    async def run():
        s = _session()
        s.platform = "android"
        s.ring.push(Frame(_jpeg(540, 1200), 540, 1200, s.clock.now()))
        await s.live_start()
        try:
            a = s.live
            assert a.prompt() == LIVE_PROMPT_ANDROID and "Mac" not in a.prompt() and "swipe left" in a.prompt()
            for line, want in (
                ("swipe left", "scroll 270 600 324 0"),
                ("swipe right", "scroll 270 600 -324 0"),
                ("Swipe up.", "scroll 270 600 0 510"),
                ("swipe down", "scroll 270 600 0 -510"),
            ):
                resolved, err = await a._resolve_line(line)
                assert err is None and resolved == want, (line, resolved, err)
        finally:
            await s.live_stop()

    asyncio.run(run())


def test_desktop_live_keeps_its_prompt_and_has_no_swipe_line():
    from freefall.live.agent import LIVE_PROMPT

    async def run():
        s = _session()
        await s.live_start()
        try:
            a = s.live
            assert a.prompt() == LIVE_PROMPT
            resolved, err = await a._resolve_line("swipe left")
            assert resolved is None and err
        finally:
            await s.live_stop()

    asyncio.run(run())
