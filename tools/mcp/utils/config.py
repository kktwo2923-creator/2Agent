"""servers.json read/write — mcpServers object format (Claude-Desktop compatible).

Shared by iOS (iSH) and Android (PRoot). The same file is also read/written by
the native Settings UI (Swift MCPStore / Kotlin), so the on-disk schema must
stay exactly the mcpServers object form:

    {
      "mcpServers": {
        "<name>": {
          "url": "...", "headers": {...},        # HTTP transport, OR
          "command": "...", "args": [...], "env": {...},  # STDIO transport
          "note": "...",
          "enabled": true
        }
      }
    }
"""

import json
import os

import contextlib, fcntl, tempfile
from urllib.parse import urlsplit

CONFIG_DIR = os.path.normpath(os.environ["MINIS_MCP_DIR"])
CONFIG_PATH = os.path.join(CONFIG_DIR, "servers.json")


def safe_name(name):
    return isinstance(name, str) and name.strip() not in ('', '.', '..') and not any(c in name for c in ('/', '\\', '\0', '\n', '\r'))


def oauth_path(name, ext='.json'):
    folder = os.path.join(CONFIG_DIR, 'oauth')
    if not safe_name(name) or os.path.islink(folder):
        raise ValueError('invalid OAuth bridge path')
    path = os.path.join(folder, name + ext)
    if os.path.islink(path):
        raise ValueError('invalid OAuth bridge path')
    return path


def write_private(path, text):
    parent = os.path.dirname(path)
    os.makedirs(parent, mode=0o700, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=parent, prefix='.mcp-')
    try:
        with os.fdopen(fd, 'w', encoding='utf-8') as fp:
            fp.write(text)
            fp.flush()
            os.fsync(fp.fileno())
        os.replace(tmp, path)
    finally:
        with contextlib.suppress(FileNotFoundError):
            os.unlink(tmp)


def locked(fn):
    def run(*args):
        os.makedirs(CONFIG_DIR, mode=0o700, exist_ok=True)
        fd = os.open(os.path.join(CONFIG_DIR, '.cli.lock'), os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW, 0o600)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX)
            return fn(*args)
        finally:
            os.close(fd)
    return run


def display(server):
    out = dict(server)
    for name in ('env', 'headers'):
        if isinstance(out.get(name), dict):
            out[name] = {k: '***' for k in out[name]}
    if 'url' in out:
        try:
            u = urlsplit(out['url'])
            out['url'] = u._replace(netloc=u.netloc.rsplit('@',1)[-1], query='***' if u.query else '', fragment='').geturl()
        except ValueError:
            out['url'] = '***'
    return out


# Startup / handshake timeout for a STDIO MCP server's first `initialize` RPC.
# This is a Minis server-configuration knob, NOT part of the MCP protocol (MCP
# only standardizes the JSON-RPC exchange after the client connects, not the
# client's local process-launch timeout). Slow-starting servers (e.g. a cold
# `uvx mcp-atlassian` that fetches packages) can take well over a minute before
# they answer `initialize`; the default gives them headroom, and the per-server
# field lets an operator extend it further.
DEFAULT_STARTUP_TIMEOUT = 60
# Upper bound so a fat-fingered value can't wedge a call thread indefinitely.
MAX_STARTUP_TIMEOUT = 900
# Primary field (highest priority) first, then compat aliases from other MCP
# clients, in descending priority. resolve_startup_timeout() reads these in
# order and uses the first present.
STARTUP_TIMEOUT_KEYS = (
    "startupTimeoutSeconds",   # Minis primary field (camelCase)
    "startup_timeout_sec",     # snake_case compat
    "startupTimeout",          # compat alias
    "handshakeTimeout",        # compat alias
    "initializeTimeout",       # compat alias
)


def load_config():
    """Return the parsed config dict ({"mcpServers": {...}}). Empty on missing
    or unparseable file (callers treat that as "no servers")."""
    try:
        with open(os.open(CONFIG_PATH, os.O_RDONLY | os.O_NOFOLLOW), 'r', encoding='utf-8') as fp:
            data = json.load(fp)
    except FileNotFoundError:
        return {"mcpServers": {}}
    if not isinstance(data, dict) or not isinstance(data.get("mcpServers"), dict):
        raise ValueError("invalid servers.json")
    return data


def save_config(config):
    write_private(CONFIG_PATH, json.dumps(config, ensure_ascii=False, indent=2))


def get_servers():
    """Return the mcpServers dict (name -> server object)."""
    return load_config().get("mcpServers", {})


def get_server(name):
    """Return one server object or None."""
    return get_servers().get(name)


@locked
def upsert_server(name, server):
    """Add or overwrite a server (last-write-wins on name collision)."""
    config = load_config()
    config.setdefault("mcpServers", {})[name] = server
    save_config(config)


@locked
def remove_server(name):
    """Delete a server. Returns True if it existed."""
    config = load_config()
    servers = config.setdefault("mcpServers", {})
    if name in servers:
        del servers[name]
        save_config(config)
        return True
    return False


@locked
def set_enabled(name, enabled):
    """Flip a server's enabled flag. Returns True if the server existed."""
    config = load_config()
    server = config.get("mcpServers", {}).get(name)
    if server is None:
        return False
    server["enabled"] = bool(enabled)
    save_config(config)
    return True


def is_http(server):
    return bool(server.get("url"))


def is_stdio(server):
    return bool(server.get("command"))


def resolve_startup_timeout(server):
    """Resolve a STDIO server's startup/handshake timeout in seconds.

    Reads STARTUP_TIMEOUT_KEYS in priority order and returns the first present
    value, coerced to a positive int within [1, MAX_STARTUP_TIMEOUT]. Missing
    → DEFAULT_STARTUP_TIMEOUT with no warning.

    Never silently swallows a bad value: a non-numeric / zero / negative /
    over-limit value falls back to the default AND returns a human/AI-readable
    warning naming the field, the given value, the accepted range, and the
    value actually used, so a misconfiguration is self-correctable.

    Returns (timeout:int, warning:str|None).
    """
    server = server or {}
    for key in STARTUP_TIMEOUT_KEYS:
        if key not in server:
            continue
        raw = server[key]
        # bool is an int subclass; treat true/false as invalid, not 1/0.
        if isinstance(raw, bool):
            return DEFAULT_STARTUP_TIMEOUT, _timeout_warning(key, raw)
        # Accept ints and integer-valued numeric strings only. A fractional
        # value (1.5, "1.5") is a misconfiguration, not silently truncated.
        try:
            fvalue = float(raw)
        except (TypeError, ValueError):
            return DEFAULT_STARTUP_TIMEOUT, _timeout_warning(key, raw)
        if not 1 <= fvalue <= MAX_STARTUP_TIMEOUT or fvalue != int(fvalue):
            return DEFAULT_STARTUP_TIMEOUT, _timeout_warning(key, raw)
        value = int(fvalue)
        if value < 1 or value > MAX_STARTUP_TIMEOUT:
            return DEFAULT_STARTUP_TIMEOUT, _timeout_warning(key, raw)
        return value, None
    return DEFAULT_STARTUP_TIMEOUT, None


def _timeout_warning(field, given):
    return (
        "ignoring %s=%r: startup timeout must be an integer number of seconds "
        "in [1, %d]; using default %ds instead"
        % (field, given, MAX_STARTUP_TIMEOUT, DEFAULT_STARTUP_TIMEOUT)
    )
