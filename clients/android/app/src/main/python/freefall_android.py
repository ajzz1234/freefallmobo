"""Run the Freefall brain inside the Android app (Chaquopy).

The brain is the repository's own `freefall` package, unchanged: this module
only starts `serve` on 127.0.0.1 in a thread the app owns, so the app can stop
and restart it when the model, keys or settings change, and keeps the last
lines it printed for the app's Diagnostics screen.

Keys arrive from the app's encrypted store as environment variables of this
process only (the same names the Mac app uses); they are never written to a
file, logged or sent anywhere but the provider they belong to.
"""

import asyncio
import collections
import json
import os
import sys
import threading
import time
import traceback

_LOG = collections.deque(maxlen=600)
_LOCK = threading.Lock()
_STATE = {"thread": None, "loop": None, "task": None, "status": "stopped", "error": "", "port": 0}
# Keys this module set, removed again on the next start.
_SET_KEYS: set[str] = set()


class _Tee:
    """stdout/stderr: keep each line for Diagnostics, and pass it on to logcat."""

    def __init__(self, inner, tag):
        self.inner = inner
        self.tag = tag
        self.buf = ""

    def write(self, text):
        try:
            self.inner.write(text)
        except Exception:
            pass
        self.buf += text
        while "\n" in self.buf:
            line, self.buf = self.buf.split("\n", 1)
            if line.strip():
                _LOG.append(f"{time.strftime('%H:%M:%S')} {self.tag}{_redact(line)}")
        return len(text)

    def flush(self):
        try:
            self.inner.flush()
        except Exception:
            pass

    def isatty(self):
        return False


def _redact(line: str) -> str:
    try:
        from freefall.redact import error_text

        return error_text(line)
    except Exception:
        return line


if not isinstance(sys.stdout, _Tee):
    sys.stdout = _Tee(sys.stdout, "")
    sys.stderr = _Tee(sys.stderr, "! ")


def log_lines(n: int = 300) -> str:
    return "\n".join(list(_LOG)[-int(n) :])


def status() -> str:
    t = _STATE["thread"]
    alive = bool(t and t.is_alive())
    return json.dumps(
        {
            "status": _STATE["status"] if alive or _STATE["status"] == "failed" else "stopped",
            "error": _STATE["error"],
            "port": _STATE["port"],
        }
    )


def _apply_env(cfg: dict) -> None:
    home = cfg["home"]
    os.environ["HOME"] = home
    os.makedirs(os.path.join(home, ".freefall"), mode=0o700, exist_ok=True)
    os.chmod(os.path.join(home, ".freefall"), 0o700)
    os.environ.setdefault("TMPDIR", cfg.get("tmp") or home)
    os.environ["PYTHONUNBUFFERED"] = "1"
    for k in list(_SET_KEYS):
        os.environ.pop(k, None)
    _SET_KEYS.clear()
    # Only the keys the app hands over reach the brain (as on the Mac).
    for k in list(os.environ):
        if k.upper().endswith("_API_KEY"):
            os.environ.pop(k, None)
    keys = {k: v for k, v in (cfg.get("keys") or {}).items() if v}
    for k, v in keys.items():
        os.environ[k] = v
        _SET_KEYS.add(k)
    os.environ["FREEFALL_APP_KEYS"] = ",".join(sorted(keys))
    for k, v in (cfg.get("env") or {}).items():
        if v is None or v == "":
            os.environ.pop(k, None)
        else:
            os.environ[k] = str(v)
    os.environ["FREEFALL_OWNER_TOKEN"] = cfg["token"]


def start(config_json: str) -> str:
    """Start the brain; returns at once. config: home, tmp, port, token,
    provider, keys {ENV: value}, env {NAME: value}, args [extra serve args]."""
    stop()
    cfg = json.loads(config_json)
    with _LOCK:
        _apply_env(cfg)
        _STATE.update(status="starting", error="", port=int(cfg["port"]))
        argv = ["serve", "--host", "127.0.0.1", "--port", str(int(cfg["port"]))]
        if cfg.get("provider"):
            argv += ["--app-provider", cfg["provider"]]
        argv += [str(a) for a in cfg.get("args") or []]
        t = threading.Thread(target=_run, args=(argv,), name="freefall-brain", daemon=True)
        _STATE["thread"] = t
        t.start()
    return "ok"


def _run(argv):
    try:
        from freefall import cli
        from freefall.server import serve

        args = cli.build_parser().parse_args(argv)
        cfg = cli._config_from_args(args)
        if getattr(args, "only_named_hosted", False):
            from freefall.safety.egress import keep_unnamed_local

            cfg.kept_local += keep_unnamed_local(cfg, "this brain sends data only to hosted services you named")
        if cfg.provider_note:
            print(f"note: {cfg.provider_note}", flush=True)
        for note in cli.serve_notes(cfg):
            print(f"note: {note}", flush=True)
        print(
            f"brain listening on ws://{args.host}:{args.port}/v1/session "
            f"(provider={cfg.provider} decider={cfg.decider} stt={cfg.stt})",
            flush=True,
        )
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        task = loop.create_task(serve(args.host, args.port, cfg))
        with _LOCK:
            _STATE.update(loop=loop, task=task, status="running")
        try:
            loop.run_until_complete(task)
        except asyncio.CancelledError:
            pass
        finally:
            try:
                pending = [t for t in asyncio.all_tasks(loop) if not t.done()]
                for t in pending:
                    t.cancel()
                if pending:
                    loop.run_until_complete(asyncio.gather(*pending, return_exceptions=True))
            finally:
                loop.close()
        with _LOCK:
            if _STATE["status"] != "failed":
                _STATE["status"] = "stopped"
    except SystemExit as exc:
        with _LOCK:
            _STATE.update(status="failed", error=f"brain exited: {exc}")
        print(f"error: brain exited: {exc}", file=sys.stderr, flush=True)
    except BaseException as exc:  # noqa: BLE001 - shown in Diagnostics, never swallowed silently
        msg = f"{type(exc).__name__}: {exc}"
        with _LOCK:
            _STATE.update(status="failed", error=_redact(msg))
        print("error: brain stopped: " + _redact(msg), file=sys.stderr, flush=True)
        for line in traceback.format_exc().splitlines()[-12:]:
            print(_redact(line), file=sys.stderr, flush=True)


def prepare() -> str:
    """Open the connection to the model's server while the user still speaks."""
    with _LOCK:
        loop = _STATE["loop"]
    if loop is None or loop.is_closed():
        return "no"
    from freefall.providers._http import rewarm

    try:
        asyncio.run_coroutine_threadsafe(rewarm(), loop)
    except RuntimeError:
        return "no"
    return "ok"


def stop(timeout: float = 5.0) -> str:
    with _LOCK:
        loop, task, t = _STATE["loop"], _STATE["task"], _STATE["thread"]
        _STATE.update(loop=None, task=None)
    if loop is not None and task is not None and not loop.is_closed():
        try:
            loop.call_soon_threadsafe(task.cancel)
        except RuntimeError:
            pass
    if t is not None and t.is_alive():
        t.join(timeout)
    with _LOCK:
        if _STATE["status"] != "failed":
            _STATE["status"] = "stopped"
    os.environ.pop("FREEFALL_OWNER_TOKEN", None)
    return "ok"


def check_imports() -> str:
    """Diagnostics: import the brain and its dependencies, report what fails."""
    out = []
    for mod in ("PIL.Image", "httpx", "websockets", "anyio", "certifi", "freefall.server", "freefall.brain.loop"):
        try:
            __import__(mod)
            out.append(f"ok {mod}")
        except Exception as exc:  # noqa: BLE001
            out.append(f"FAIL {mod}: {type(exc).__name__}: {exc}")
    return "\n".join(out)
