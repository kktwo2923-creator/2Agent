"""In-process one-shot routing and MCP transports, adapted from the upstream daemon."""
import json, logging, os, signal, subprocess, threading, time
from transport.http import HTTPTransport, MCPError, expand_env
from utils import config
RPC_TIMEOUT = 300.0
log = logging.getLogger("mcp")
log.addHandler(logging.NullHandler())

class MCPServerProcess:
    """A long-lived STDIO MCP server child. The daemon holds proc.stdin /
    proc.stdout directly and serializes RPCs on this server via _lock."""

    def __init__(self, name, cfg):
        self.name = name
        self.cfg = cfg
        self.proc = None
        self._lock = threading.Lock()
        self._id = 0
        self.last_activity = time.time()
        # [T-mcp-pool-stdio-cap] Requests currently leased on this session
        # (MCPPool.get(lease=True) .. release). Guarded by the pool lock; a
        # session with inflight > 0 is never chosen for LRU eviction.
        self.inflight = 0

    def _next_id(self):
        self._id += 1
        return self._id

    def start(self):
        command = self.cfg.get("command", "")
        args = self.cfg.get("args", []) or []
        env = dict(os.environ)
        for k, v in (self.cfg.get("env") or {}).items():
            env[k] = expand_env(v)
        try:
            self.proc = subprocess.Popen(
                [command] + list(args),
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                env=env,
                text=True, encoding="utf-8",
                bufsize=1,
                start_new_session=True,  # detach from the daemon's process group
            )
        except FileNotFoundError:
            raise MCPError("CONNECTION_ERROR", "command not found: %s" % command)
        except OSError as exc:
            raise MCPError("CONNECTION_ERROR", str(exc))
        log.info("[%s] spawned pid=%s", self.name, self.proc.pid)
        self._handshake()
        log.info("[%s] initialized", self.name)

    def _send(self, method, params=None, notify=False):
        body = {"jsonrpc": "2.0", "method": method}
        if not notify:
            body["id"] = self._next_id()
        if params is not None:
            body["params"] = params
        try:
            self.proc.stdin.write(json.dumps(body) + "\n")
            self.proc.stdin.flush()
        except (BrokenPipeError, ValueError, OSError):
            raise MCPError("STDIO_CRASH", "[%s] child closed stdin" % self.name)
        return body.get("id")

    def _read_reply(self, want_id, timeout=RPC_TIMEOUT):
        result_box = {}

        def reader():
            try:
                for raw in self.proc.stdout:
                    raw = raw.strip()
                    if not raw:
                        continue
                    try:
                        msg = json.loads(raw)
                    except ValueError:
                        continue
                    if isinstance(msg, dict) and msg.get("id") == want_id and "method" not in msg:
                        result_box["msg"] = msg
                        return
            except (OSError, ValueError):
                pass
            result_box.setdefault("eof", True)

        t = threading.Thread(target=reader, daemon=True)
        t.start()
        t.join(timeout)
        if t.is_alive():
            raise MCPError("TIMEOUT", "[%s] no reply after %ss" % (self.name, timeout))
        if "msg" not in result_box:
            raise MCPError("STDIO_CRASH", "[%s] process exited before replying" % self.name)
        return result_box["msg"]

    def _rpc(self, method, params=None, timeout=RPC_TIMEOUT):
        want_id = self._send(method, params)
        reply = self._read_reply(want_id, timeout=timeout)
        if reply.get("error"):
            err = reply["error"]
            raise MCPError("MCP_ERROR", err.get("message", json.dumps(err)))
        return reply.get("result")

    def _handshake(self):
        # Startup/handshake timeout is per-server configurable (Minis config,
        # not MCP protocol). resolve_startup_timeout returns the effective
        # seconds plus a warning for any invalid value (which we log rather
        # than silently swallow). Default is DEFAULT_STARTUP_TIMEOUT.
        timeout, warning = config.resolve_startup_timeout(self.cfg)
        if warning:
            log.warning("[%s] %s", self.name, warning)
        try:
            self._rpc("initialize", {
                "protocolVersion": "2025-06-18",
                "capabilities": {},
                "clientInfo": {"name": "minis-mcp-cli", "version": "1.0.0"},
            }, timeout=timeout)
        except MCPError as exc:
            if exc.code == "TIMEOUT":
                raise MCPError("TIMEOUT", (
                    "[%s] initialization timed out after %ss. This server may "
                    "still be starting. Set mcpServers.%s.startupTimeoutSeconds "
                    "to e.g. %d for slow-starting servers."
                    % (self.name, timeout, self.name, max(timeout * 2, 120)))
                )
            raise
        self._send("notifications/initialized", notify=True)

    def is_alive(self):
        return self.proc is not None and self.proc.poll() is None

    def list_tools(self):
        with self._lock:
            self.last_activity = time.time()
            return (self._rpc("tools/list") or {}).get("tools", [])

    def call_tool(self, tool, arguments):
        with self._lock:
            self.last_activity = time.time()
            return self._rpc("tools/call", {"name": tool, "arguments": arguments or {}})

    def ping(self):
        with self._lock:
            self.last_activity = time.time()
            self._rpc("tools/list", timeout=10)
            return True

    def stop(self):
        """No detached service. Close stdin then reap the command and its group."""
        if self.proc is None:
            return
        proc = self.proc
        try:
            proc.stdin.close()
        except (OSError, ValueError):
            pass
        try:
            proc.wait(timeout=0.5)
        except subprocess.TimeoutExpired:
            pass
        for sig in (signal.SIGTERM, signal.SIGKILL):
            try:
                os.killpg(proc.pid, sig)
            except ProcessLookupError:
                if proc.poll() is not None:
                    break
            except PermissionError:
                pass
            if proc.poll() is None:
                try:
                    proc.wait(timeout=0.5)
                except subprocess.TimeoutExpired:
                    continue
        if proc.poll() is None:
            proc.kill()
            proc.wait(timeout=1)


# --- HTTP MCP session (wraps the existing stateless HTTPTransport) ----------

class MCPHTTPSession:
    """Interface-compatible with MCPServerProcess so the pool treats both the
    same. HTTP is stateless, so there is no child process to keep alive."""

    def __init__(self, name, cfg):
        self.name = name
        self._transport = HTTPTransport(cfg, name)
        self._lock = threading.Lock()
        self.last_activity = time.time()
        self.inflight = 0

    def is_alive(self):
        return True

    def list_tools(self):
        with self._lock:
            self.last_activity = time.time()
            return self._transport.list_tools()

    def call_tool(self, tool, arguments):
        with self._lock:
            self.last_activity = time.time()
            return self._transport.call_tool(tool, arguments)

    def ping(self):
        with self._lock:
            self.last_activity = time.time()
            return self._transport.ping()

    def stop(self):
        pass


# --- connection pool --------------------------------------------------------

class MCPPool:
    """One session per foreground invocation. No retry after delivery."""
    def __init__(self):
        self._pool = {}
        self._lock = threading.RLock()

    def _make_session(self, name, cfg):
        if config.is_stdio(cfg):
            session = MCPServerProcess(name, cfg)
            try:
                session.start()
            except BaseException:
                # [T-mcp-failed-handshake-orphan] start() has already spawned
                # the child by the time _handshake() can time out or fail. The
                # exception propagates past get()'s `self._pool[name] = session`
                # assignment, so nothing ever owns this session: evict(), gc()'s
                # TTL scan and on_empty all iterate the pool and cannot see it.
                # The child is spawned with start_new_session=True, so it is not
                # in the daemon's process group either and does not die with it.
                #
                # Result: one orphan per failed handshake, forever. Reproduced
                # on macOS with a server that never answers initialize — 1 leak
                # became 4 after 3 more pings, and call_with_retry() retries
                # TIMEOUT once, so one user-visible call leaks two.
                #
                # stop() is the owner's cleanup; run it here since no owner will.
                try:
                    session.stop()
                except Exception:
                    log.warning("[%s] failed-start cleanup did not complete", name)
                raise
            return session
        return MCPHTTPSession(name, cfg)

    def dispatch(self, name, fn):
        cfg = config.get_server(name)
        if cfg is None:
            raise MCPError("NOT_FOUND", "server '%s' not found" % name)
        if not cfg.get("enabled", True):
            raise MCPError("DISABLED", "server '%s' is disabled" % name)
        if config.is_http(cfg) == config.is_stdio(cfg):
            raise MCPError("CONFIG_ERROR", "server must specify one URL or command")
        session = self._make_session(name, cfg)
        self._pool[name] = session
        # A dropped response may have followed a successful mutation. Never replay.
        return fn(session)

    def evict(self, name):
        session = self._pool.pop(name, None)
        if session is not None:
            session.stop()


    def alive_servers(self):
        with self._lock:
            return list(self._pool.keys())

    def shutdown(self):
        with self._lock:
            sessions = list(self._pool.values())
            self._pool.clear()
        for session in sessions:
            session.stop()


# --- daemon server ----------------------------------------------------------

class DaemonServer:
    def __init__(self):
        self.pool = MCPPool()

    def handle_request(self, data):
        cmd = data.get("cmd", "")
        server = data.get("server", "")
        try:
            if cmd == "list":
                servers = config.get_servers()
                alive = self.pool.alive_servers()
                rows = []
                for name, cfg in servers.items():
                    enabled = cfg.get("enabled", True)
                    if not data.get("all") and not enabled:
                        continue
                    rows.append({
                        "name": name,
                        "enabled": enabled,
                        "transport": "http" if config.is_http(cfg) else ("stdio" if config.is_stdio(cfg) else "unknown"),
                        "target": config.display(cfg).get("url") or cfg.get("command"),
                        "note": cfg.get("note"),
                        "alive": name in alive,
                    })
                return {"ok": True, "result": {"servers": rows, "count": len(rows)}}

            if cmd == "tools":
                # Optional force-refresh: evict the live session first so the
                # next call re-handshakes (fresh initialize + tools/list) —
                # picks up tools the remote server added after we connected.
                # [T-mcp-tools-refresh]
                if data.get("refresh"):
                    self.pool.evict(server)
                tools = self.pool.dispatch(server, lambda s: s.list_tools())
                return {"ok": True, "result": {"server": server, "tools": tools, "count": len(tools)}}

            if cmd == "call":
                tool = data.get("tool", "")
                args = data.get("args") or {}
                result = self.pool.dispatch(server, lambda s: s.call_tool(tool, args))
                return {"ok": True, "result": {"server": server, "tool": tool, "result": result}}

            if cmd == "ping":
                start = time.time()
                self.pool.dispatch(server, lambda s: s.ping())
                elapsed = int((time.time() - start) * 1000)
                return {"ok": True, "result": {"server": server, "ok": True, "elapsed_ms": elapsed}}

            if cmd == "shutdown":
                self._running = False
                return {"ok": True, "result": {"shutdown": True}}

            return {"ok": False, "error": "unknown cmd: %s" % cmd, "code": "PARSE_ERROR", "server": server}

        except MCPError as exc:
            code = exc.code
            if code == "MCP_ERROR" and "not found" in (exc.message or "").lower():
                code = "TOOL_NOT_FOUND"
            return {"ok": False, "error": exc.message, "code": code, "server": server}
        except Exception as exc:  # noqa: BLE001 - never crash the connection thread
            log.exception("unexpected error handling %s", cmd)
            return {"ok": False, "error": str(exc), "code": "MCP_ERROR", "server": server}

