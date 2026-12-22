"""Spoken web searches as one address (the Android app).

"Open the browser, go to Wikipedia and search for Elon Musk" is five or six
steps by hand: open the browser, tap its address bar, type, Return, tap the
site's search field, type, Return. Every site below has a public address for
its search page, so the phone opens the result in one step, with no model.

Only a sentence that is wholly a search on a site named here matches.
Anything more ("... and open the first result", "and read it to me") returns
None and goes to the model.
"""

from __future__ import annotations

import re
from urllib.parse import quote

# name as said -> (home page, search page). {q} is the percent-encoded query.
_WIKI = ("https://en.wikipedia.org/", "https://en.wikipedia.org/w/index.php?search={q}")
_YT = ("https://www.youtube.com/", "https://www.youtube.com/results?search_query={q}")
_GOOGLE = ("https://www.google.com/", "https://www.google.com/search?q={q}")
_MAPS = ("https://www.google.com/maps", "https://www.google.com/maps/search/?api=1&query={q}")
_PLAY = ("https://play.google.com/store", "https://play.google.com/store/search?q={q}&c=apps")
SITES: dict[str, tuple[str, str]] = {
    "wikipedia": _WIKI,
    "wiki": _WIKI,
    "youtube": _YT,
    "you tube": _YT,
    "google": _GOOGLE,
    "google maps": _MAPS,
    "maps": _MAPS,
    "play store": _PLAY,
    "google play": _PLAY,
    "google play store": _PLAY,
    "duckduckgo": ("https://duckduckgo.com/", "https://duckduckgo.com/?q={q}"),
    "bing": ("https://www.bing.com/", "https://www.bing.com/search?q={q}"),
    "reddit": ("https://www.reddit.com/", "https://www.reddit.com/search/?q={q}"),
    "github": ("https://github.com/", "https://github.com/search?q={q}"),
}
_SITE = "|".join(sorted((re.escape(s) for s in SITES), key=len, reverse=True))
_BROWSER = (
    r"(?:(?:the|my|a)\s+)?(?:(?:web\s+|internet\s+)?browser|google\s+chrome|chrome|samsung\s+internet|internet|"
    r"firefox|edge|brave|opera)(?:\s+(?:app|browser))?"
)
_OPEN = r"(?:open(?:\s+up)?|launch|start|go\s+to|goto|use|visit|navigate\s+to)"
_JOIN = r"(?:\s+(?:and\s+then|and|then))?\s+"
_THE_SITE = r"(?:(?:the|my)\s+)?(?P<site>" + _SITE + r")(?:\s+(?:app|website|site|page|tab))?(?:\.(?:com|org))?"
# "until" and "till" are what dictation often makes of "about" and "for".
_FOR = r"(?:(?:for|about|on|up|the\s+word|until(?!\s+dawn\b)|till)\s+)?"
_VERB = r"(?:search|look\s+up|look\s+for|find)"

_BROWSER_THEN = re.compile(rf"^{_OPEN}\s+{_BROWSER}(?P<rest>{_JOIN}(?:in\s+(?:it|there)\s+)?(?P<tail>\S.*))$")
_SITE_SEARCH = re.compile(rf"^{_OPEN}\s+{_THE_SITE}{_JOIN}{_VERB}\s+{_FOR}(?P<q>.+)$")
_SITE_ONLY = re.compile(rf"^{_OPEN}\s+{_THE_SITE}$")
_SEARCH_SITE_FOR = re.compile(rf"^search\s+(?:on\s+|in\s+)?{_THE_SITE}\s+(?:for|about)\s+(?P<q>.+)$")
_SEARCH_ON_SITE = re.compile(rf"^(?:search|look\s+up)\s+{_FOR}(?P<q>.+?)\s+(?:on|in|at)\s+{_THE_SITE}$")
_GOOGLE_IT = re.compile(r"^google\s+(?:for\s+)?(?P<q>.+)$")
_BARE_SEARCH = re.compile(rf"^(?:search|look\s+up)\s+{_FOR}(?P<q>.+)$")

# A query that goes on to ask for more than the search is a task for the model.
_MORE = re.compile(
    r"\b(?:and|then)\s+(?:then\s+)?(?:open|click|tap|press|play|select|choose|scroll|swipe|send|share|show|tell|read|"
    r"find|go|buy|order|add|copy|download|install|call|text|message|book|save|take|watch|like|subscribe|summari[sz]e|"
    r"write|translate|compare|check|give|get|close|come|search|start|turn|put|pick|see|look|type|bring|say)\b"
    r"|\b(?:first|second|third|last|top)\s+(?:result|video|link|one)\b|https?:|[;\n]",
)
_NOT_QUERIES = frozenset({"it", "this", "that", "something", "maps", "play", "chrome", "drive", "photos", "assistant",
                          "docs", "calendar", "translate", "lens", "pay", "play store", "home", "meet", "sheets"})
MAX_QUERY_CHARS = 120


def _query(q: str) -> str | None:
    q = q.strip(" .!?\"'“”").strip()
    if not q or len(q) > MAX_QUERY_CHARS or q in _NOT_QUERIES or _MORE.search(q):
        return None
    return q


def _address(site: str | None, q: str | None) -> str | None:
    if site is None or q is None:
        return None
    return SITES[site][1].format(q=quote(q, safe=""))


def link(text: str) -> str | None:
    """The address that does all of `text`, or None."""
    s = " ".join(text.replace("’", "'").replace(",", " ").lower().split()).rstrip(" .!?")
    if not s or len(s) > 200:
        return None
    in_browser = False
    if m := _BROWSER_THEN.match(s):
        s, in_browser = m["tail"].strip(), True
    for rx in (_SITE_SEARCH, _SEARCH_SITE_FOR, _SEARCH_ON_SITE):
        if m := rx.match(s):
            return _address(m["site"], _query(m["q"]))
    if m := _GOOGLE_IT.match(s):
        return _address("google", _query(m["q"]))
    if in_browser:
        # Inside "open the browser and ...": the site alone, or a plain web search.
        if m := _SITE_ONLY.match(s):
            return SITES[m["site"]][0]
        if (m := _BARE_SEARCH.match(s)) and not re.search(r"\b(?:on|in|at)\s+\S+$", s):
            return _address("google", _query(m["q"]))
    return None
