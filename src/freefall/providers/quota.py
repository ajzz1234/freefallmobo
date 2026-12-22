"""Move to a sibling Gemini model when one is out of quota.

Gemini counts its limits per project and per model
(https://ai.google.dev/gemini-api/docs/rate-limits), so when one Flash-Lite
answers HTTP 429 the other usually still works with the same key. The Android
app runs mostly on free keys, where a voice session reaches the per-minute
limit quickly: without this, one 429 ended the task.

Only models of the same company, key and coordinate space are tried, only on
429, and only before any text of the reply arrived, so no line can run twice.
"""

from __future__ import annotations

import asyncio
import sys
import time
from typing import Any, AsyncIterator, Sequence

from .base import ProviderError

# Tried in this order after the chosen model.
GEMINI_SIBLINGS = ("gemini-3.1-flash-lite", "gemini-3.5-flash-lite")
FIRST_REST_S = 45.0  # a per-minute limit is over by then
MAX_REST_S = 900.0  # a per-day limit is not: ask again now and then
# Every model at its per-minute limit: waiting this long at most for the first
# one to come back beats ending the task half done.
MAX_WAIT_S = 20.0

# model name -> (rest until, monotonic; how long the last rest was)
_resting: dict[str, tuple[float, float]] = {}


def _rest(name: str, exc: ProviderError) -> float:
    last = _resting.get(name, (0.0, 0.0))[1]
    if is_daily(exc):
        wait = MAX_REST_S
    elif exc.retry_after:
        wait = min(MAX_REST_S, exc.retry_after + 0.5)
    else:
        wait = min(MAX_REST_S, last * 2 or FIRST_REST_S)
    _resting[name] = (time.monotonic() + wait, wait)
    return wait


def is_quota(exc: BaseException) -> bool:
    return isinstance(exc, ProviderError) and (
        exc.status == 429 or "HTTP 429" in str(exc) or "RESOURCE_EXHAUSTED" in str(exc)
    )


def is_daily(exc: BaseException) -> bool:
    return "[daily limit]" in str(exc)


class QuotaFallback:
    """A provider that is `providers[0]`, or the next one while it is out of quota."""

    def __init__(self, providers: Sequence[Any], *, patient: bool = False):
        self.providers = list(providers)
        self.patient = patient  # wait out a short per-minute limit when every model is at one
        self.current = self._ready()[0]

    def __getattr__(self, key: str) -> Any:  # timing, coordinate_space, base_url, supports_images...
        if key in ("providers", "current", "patient"):
            raise AttributeError(key)
        return getattr(self.current, key)

    @property
    def name(self) -> str:
        return self.current.name

    def _ready(self) -> list[Any]:
        """The providers not resting, the chosen one first; all of them when every one rests."""
        now = time.monotonic()
        return [p for p in self.providers if _resting.get(p.name, (0.0, 0.0))[0] <= now] or list(self.providers)

    async def stream(self, messages, **kw) -> AsyncIterator[str]:
        first: ProviderError | None = None
        order = self._ready()
        waited = False
        while order:
            p = order.pop(0)
            self.current = p
            started = False
            try:
                async for chunk in p.stream(messages, **kw):
                    started = True
                    yield chunk
                _resting.pop(p.name, None)
                return
            except ProviderError as exc:
                if started or not is_quota(exc):
                    raise
                first = first or exc
                wait = _rest(p.name, exc)
                print(
                    f"{p.name} is out of quota (HTTP 429{', daily limit' if is_daily(exc) else ''}): "
                    f"not asked again for {wait:.0f} s",
                    file=sys.stderr,
                    flush=True,
                )
                if not order and self.patient and not waited:
                    waited = True
                    soonest = min(self.providers, key=lambda q: _resting.get(q.name, (0.0, 0.0))[0])
                    left = _resting.get(soonest.name, (0.0, 0.0))[0] - time.monotonic()
                    if left <= MAX_WAIT_S:
                        print(f"every model is at its limit: waiting {max(0.0, left):.0f} s", file=sys.stderr, flush=True)
                        await asyncio.sleep(max(0.0, left))
                        order.append(soonest)
        assert first is not None
        raise first


def with_siblings(provider: Any, config: Any, *, patient: bool = False) -> Any:
    """`provider`, able to move to a sibling when it is a plain Gemini model; else unchanged."""
    from . import get_provider
    from .gemini import GeminiProvider

    if type(provider) is not GeminiProvider:
        return provider
    others = [get_provider(f"gemini:{m}", config) for m in GEMINI_SIBLINGS if m != provider.model]
    return QuotaFallback([provider, *others], patient=patient)
