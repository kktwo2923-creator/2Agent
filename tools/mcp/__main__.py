"""2Agent Android single-shot MCP CLI. No background service or local listener."""
import json, os, sys
os.umask(0o077)
if not os.path.isabs(os.environ.get("MINIS_MCP_DIR", "")):
    print(json.dumps({"error":"MINIS_MCP_DIR must be an absolute directory","code":"CONFIG_ERROR","server":None}))
    sys.exit(1)
from transport.http import MCPError
from utils import config

def _emit(obj, pretty):
    if pretty:
        print(json.dumps(obj, ensure_ascii=False, indent=2))
    else:
        print(json.dumps(obj, ensure_ascii=False))


def _fail(message, code, server=None, pretty=False):
    _emit({"error": message, "code": code, "server": server}, pretty)
    sys.exit(1)


def _require_server(name, pretty):
    server = config.get_server(name)
    if server is None:
        _fail("server not found: %s" % name, "NOT_FOUND", name, pretty)
    return server


def call_daemon(request, pretty):
    from daemon import DaemonServer
    handler = DaemonServer()
    try:
        resp = handler.handle_request(request)
    finally:
        handler.pool.shutdown()
    if not resp.get("ok"):
        _fail(resp.get("error", "request failed"), resp.get("code", "MCP_ERROR"), request.get("server"), pretty)
    return resp.get("result")


# --- argument helpers -------------------------------------------------------

def _pop_flag(args, name):
    """Remove a boolean flag; return True if present."""
    if name in args:
        args.remove(name)
        return True
    return False


def _pop_opt(args, name):
    """Remove `--name value` and return value, or None. Repeatable callers use
    _pop_opt_all."""
    if name in args:
        i = args.index(name)
        if i + 1 < len(args):
            val = args[i + 1]
            del args[i:i + 2]
            return val
        del args[i:i + 1]
    return None


def _pop_opt_all(args, name):
    """Remove every `--name value` and return the list of values."""
    out = []
    while name in args:
        v = _pop_opt(args, name)
        if v is None:
            break
        out.append(v)
    return out


# --- subcommands ------------------------------------------------------------

def cmd_list(args, pretty):
    show_all = _pop_flag(args, "--all")
    result = call_daemon({"cmd": "list", "all": show_all}, pretty)
    _emit(result, pretty)


def cmd_info(args, pretty):
    name = args[0] if args else None
    if not name:
        _fail("usage: info <server>", "PARSE_ERROR", None, pretty)
    server = _require_server(name, pretty)
    _emit({"name": name, "config": config.display(server)}, pretty)


def cmd_tools(args, pretty, force_refresh=False):
    # [T-mcp-tools-refresh] `tools --refresh` / the `refresh` alias evict the
    # daemon's live session first, so the tools list reflects tools the remote
    # server added after we first connected (fresh initialize + tools/list).
    refresh = _pop_flag(args, "--refresh") or force_refresh
    name = args[0] if args else None
    if not name:
        _fail("usage: tools <server> [--refresh]", "PARSE_ERROR", None, pretty)
    result = call_daemon({"cmd": "tools", "server": name, "refresh": refresh}, pretty)
    _emit(result, pretty)


def cmd_ping(args, pretty):
    name = args[0] if args else None
    if not name:
        _fail("usage: ping <server>", "PARSE_ERROR", None, pretty)
    result = call_daemon({"cmd": "ping", "server": name}, pretty)
    _emit(result, pretty)


def _looks_like_json(token):
    """A positional argument that is meant as a JSON payload: an object, or an
    array passed by mistake (rejected below with a clear message)."""
    t = token.strip()
    return (t.startswith("{") and t.endswith("}")) or (t.startswith("[") and t.endswith("]"))


def _parse_json_object(raw, label, name, pretty):
    """Parse `raw` as a JSON object or fail with a PARSE_ERROR naming `label`."""
    try:
        parsed = json.loads(raw)
    except ValueError as exc:
        _fail("invalid %s '%s': %s" % (label, raw, exc), "PARSE_ERROR", name, pretty)
    if not isinstance(parsed, dict):
        _fail("%s must be a JSON object {...} (got %s)" % (label, type(parsed).__name__),
              "PARSE_ERROR", name, pretty)
    return parsed


def cmd_call(args, pretty):
    """[GH#292] Arguments come from, in order: a positional JSON object OR
    --input (not both), then key=value pairs that extend / override it. The
    positional form is what users and agents reach for first
    (`call <server> <tool> '{"query":"x"}'`); it used to fail with
    "unexpected argument". It is detected before the key=value loop, so a JSON
    payload containing '=' (a URL query) is never split as a pair."""
    if len(args) < 2:
        _fail("usage: call <server> <tool> ['{\"k\":\"v\"}'] [--input '{}'] [key=value ...]. "
              "Run 'minis-mcp-cli --help' for examples.", "PARSE_ERROR", None, pretty)
    name, tool = args[0], args[1]
    rest = args[2:]
    raw_input = _pop_opt(rest, "--input")
    pos = next((i for i, token in enumerate(rest) if _looks_like_json(token)), None)
    raw_pos = rest.pop(pos).strip() if pos is not None else None
    if raw_pos is not None and raw_input:
        _fail("cannot specify both positional JSON and --input. Use one or the other.",
              "PARSE_ERROR", name, pretty)
    arguments = {}
    if raw_input:
        arguments.update(_parse_json_object(raw_input, "--input JSON", name, pretty))
    if raw_pos is not None:
        arguments.update(_parse_json_object(raw_pos, "positional JSON argument", name, pretty))
    # key=value pairs extend / override the JSON object.
    for token in rest:
        if "=" in token:
            k, v = token.split("=", 1)
            arguments[k] = v
        else:
            _fail("unexpected argument: %s. Expected a JSON object '{\"...\"}' or a key=value pair. "
                  "Example: minis-mcp-cli call %s %s '{\"query\":\"test\"}'" % (token, name, tool),
                  "PARSE_ERROR", name, pretty)
    result = call_daemon({"cmd": "call", "server": name, "tool": tool, "args": arguments}, pretty)
    _emit(result, pretty)


def cmd_shutdown(args, pretty):
    _emit({"shutdown": False, "running": False}, pretty)


def cmd_add(args, pretty):
    name = _pop_opt(args, "--name")
    if not name:
        _fail("add requires --name", "PARSE_ERROR", None, pretty)
    if not config.safe_name(name):
        _fail("invalid server name", "PARSE_ERROR", name, pretty)
    url = _pop_opt(args, "--url")
    command = _pop_opt(args, "--command")
    note = _pop_opt(args, "--note")
    headers_raw = _pop_opt_all(args, "--header")
    args_raw = _pop_opt(args, "--args")
    env_raw = _pop_opt_all(args, "--env")
    startup_timeout_raw = _pop_opt(args, "--startup-timeout")
    # [T-mcp-cli-oauth-flags] Static OAuth config (HTTP servers). Any of the
    # three core flags marks the server as OAuth; the trio is then required
    # so a half-configured server fails at add-time, not at authorize-time.
    oauth_client_id = _pop_opt(args, "--oauth-client-id")
    oauth_client_secret = _pop_opt(args, "--oauth-client-secret")
    oauth_auth_endpoint = _pop_opt(args, "--oauth-auth-endpoint")
    oauth_token_endpoint = _pop_opt(args, "--oauth-token-endpoint")
    oauth_scopes = _pop_opt(args, "--oauth-scopes")
    oauth_redirect = _pop_opt(args, "--oauth-redirect-uri")

    if url and command:
        _fail("choose --url or --command", "PARSE_ERROR", name, pretty)
    server = {"enabled": True}
    if note:
        server["note"] = note
    if startup_timeout_raw is not None:
        # Validate up front so a bad value is rejected at add-time (AI-visible)
        # rather than silently ignored later. Store the resolved integer as the
        # primary field (resolve_* already coerced/validated it).
        resolved, warning = config.resolve_startup_timeout(
            {"startupTimeoutSeconds": startup_timeout_raw})
        if warning:
            _fail("--startup-timeout: %s" % warning, "PARSE_ERROR", name, pretty)
        server["startupTimeoutSeconds"] = resolved
    if url:
        server["url"] = url
        headers = {}
        for h in headers_raw:
            if ":" in h:
                k, v = h.split(":", 1)
                headers[k.strip()] = v.strip()
        if headers:
            server["headers"] = headers
    elif command:
        server["command"] = command
        if args_raw:
            server["args"] = args_raw.split()
        env = {}
        for e in env_raw:
            if "=" in e:
                k, v = e.split("=", 1)
                env[k] = v
        if env:
            server["env"] = env
    else:
        _fail("add requires --url or --command", "PARSE_ERROR", name, pretty)

    # [T-mcp-cli-oauth-flags] Assemble the non-secret oauth object (schema
    # mirrors MCPStore.swift's MCPOAuthConfig; mode is always "static" here —
    # dynamic discovery/DCR is a future native-side feature).
    wants_oauth = any(v is not None for v in
                      (oauth_client_id, oauth_auth_endpoint, oauth_token_endpoint))
    seeded_secret = False
    if wants_oauth:
        if not url:
            _fail("OAuth flags apply to HTTP servers only (--url)", "PARSE_ERROR", name, pretty)
        missing = [flag for flag, v in (
            ("--oauth-client-id", oauth_client_id),
            ("--oauth-auth-endpoint", oauth_auth_endpoint),
            ("--oauth-token-endpoint", oauth_token_endpoint),
        ) if not v]
        if missing:
            _fail("OAuth config incomplete, missing: %s" % ", ".join(missing),
                  "PARSE_ERROR", name, pretty)
        oauth = {
            "mode": "static",
            "clientId": oauth_client_id,
            "authorizationEndpoint": oauth_auth_endpoint,
            "tokenEndpoint": oauth_token_endpoint,
        }
        if oauth_scopes:
            oauth["scopes"] = oauth_scopes
        if oauth_redirect:
            oauth["redirectURI"] = oauth_redirect
        server["oauth"] = oauth
        # Client Secret must NOT enter servers.json (it syncs via iCloud).
        # The Keychain is the authority, but the CLI runs in the guest and
        # cannot write it — so seed a handoff file next to the token bridge
        # (<oauth-dir>/<name>.secret, chmod 600, never synced). The native
        # side imports it into the Keychain and deletes the file the next
        # time the server's edit form is opened (or Authorize is tapped).
        if oauth_client_secret:
            try:
                config.write_private(config.oauth_path(name, ".secret"), oauth_client_secret)
                seeded_secret = True
            except OSError as exc:
                _fail("failed to seed client secret: %s" % exc, "MCP_ERROR", name, pretty)
    elif oauth_client_secret or oauth_scopes or oauth_redirect:
        _fail("OAuth flags require --oauth-client-id, --oauth-auth-endpoint and "
              "--oauth-token-endpoint", "PARSE_ERROR", name, pretty)

    config.upsert_server(name, server)
    out = {"added": name, "config": config.display(server)}
    if wants_oauth:
        out["oauth_note"] = (
            "OAuth config saved%s. The interactive PKCE login cannot run from "
            "the CLI — open Minis Settings > MCP Integrations > %s and tap "
            "Authorize to complete sign-in."
            % (" (client secret seeded for the app to import)" if seeded_secret else "",
               name))
    _emit(out, pretty)


def cmd_remove(args, pretty):
    name = args[0] if args else None
    if not name:
        _fail("usage: remove <server>", "PARSE_ERROR", None, pretty)
    if not config.remove_server(name):
        _fail("server not found: %s" % name, "NOT_FOUND", name, pretty)
    _emit({"removed": name}, pretty)


def cmd_set_enabled(args, pretty, enabled):
    name = args[0] if args else None
    if not name:
        _fail("usage: %s <server>" % ("enable" if enabled else "disable"), "PARSE_ERROR", None, pretty)
    if not config.set_enabled(name, enabled):
        _fail("server not found: %s" % name, "NOT_FOUND", name, pretty)
    _emit({"server": name, "enabled": enabled}, pretty)


USAGE = """minis-mcp-cli — MCP (Model Context Protocol) client for the 2Agent Android.

Usage: minis-mcp-cli <command> [args] [--pretty]

Commands:
  list [--all]                          List configured servers (--all includes disabled).
  tools <server> [--refresh]            List a server's tools. --refresh forces a
                                        reconnect first, picking up tools the
                                        remote added after we last connected.
  refresh <server>                      Alias for `tools <server> --refresh`.
  info <server>                         Show a server's stored config.
  ping <server>                         Reachability check (initialize handshake).
  call <server> <tool> ['{"k":"v"}'] [--input '{}'] [key=value ...]
                                        Invoke a tool. Pass the arguments as a JSON
                                        object (directly or via --input, not both)
                                        and/or key=value pairs; trailing key=value
                                        pairs extend/override the JSON object.
  add --name <n> --url <url> [--header "K: V" ...] [--note "..."]
  add --name <n> --command <cmd> [--args "..."] [--env "K=V" ...] [--note "..."]
      [--startup-timeout <seconds>]
  add ... --oauth-client-id <id> --oauth-auth-endpoint <url> --oauth-token-endpoint <url>
      [--oauth-client-secret <secret>] [--oauth-scopes "s1 s2"] [--oauth-redirect-uri <uri>]
                                        Configure Static OAuth (PKCE) on an HTTP
                                        server. Redirect defaults to
                                        http://localhost:54546/callback. The
                                        client secret is NOT stored in
                                        servers.json — it is seeded for the app
                                        to import into the Keychain. NOTE: the
                                        CLI only prepares the config; the
                                        interactive login must be completed in
                                        Minis Settings > MCP Integrations >
                                        <server> > Authorize.
                                        Add (or overwrite) an HTTP or STDIO server.
                                        --startup-timeout: how long to wait for a
                                        STDIO server's first initialize (default 60s;
                                        raise it for slow-starting servers).
  remove <server>                       Delete a server.
  enable <server>                       Enable a server.
  disable <server>                      Disable a server.
  shutdown                              Compatibility no-op: no daemon is started.

Global flags:
  --pretty                              Pretty-print JSON output.
  --help, -h                            Show this usage.

Files:
  Servers:  $MINIS_MCP_DIR/servers.json (mcpServers JSON object)
  OAuth:    $MINIS_MCP_DIR/oauth/
  Each command opens one session, then closes it. No package auto-install.

Examples:
  minis-mcp-cli list --pretty
  minis-mcp-cli tools notion
  minis-mcp-cli call notion search '{"query":"meeting"}'
  minis-mcp-cli call notion search --input '{"query":"meeting"}'
  minis-mcp-cli call notion search query="meeting" page_size=10
  minis-mcp-cli call notion search '{"query":"meeting"}' page_size=20
  minis-mcp-cli add --name notion --url https://mcp.notion.so/mcp --header "Authorization: Bearer $NOTION_TOKEN"
  minis-mcp-cli add --name local --command python3 --args "/path/to/server.py"

Server startup timeout (Minis config, not part of the MCP protocol):
  A STDIO server's first `initialize` handshake must complete within its
  startup timeout or the server is declared failed. Default 60s; set a larger
  per-server value for servers that install/compile on first launch.

    "mcpServers": { "atlassian": { "command": "uvx", "args": ["mcp-atlassian"],
                                   "startupTimeoutSeconds": 120 } }

  Accepted range: 1..900 seconds. The primary field is `startupTimeoutSeconds`;
  for configs migrated from other MCP clients these aliases are also read, in
  descending priority: startup_timeout_sec, startupTimeout, handshakeTimeout,
  initializeTimeout. An out-of-range / non-numeric value is rejected (add) or
  ignored with a warning (client), never silently applied.
"""


def _print_usage():
    """Print usage to stdout (human-facing; not the JSON channel)."""
    print(USAGE.rstrip())


def main():
    argv = sys.argv[1:]
    # Help / no-args: print usage to stdout and exit 0 (not the JSON error path).
    if not argv or argv[0] in ("--help", "-h", "help"):
        _print_usage()
        sys.exit(0)
    pretty = _pop_flag(argv, "--pretty")
    if not argv:
        _print_usage()
        return
    cmd = argv[0]
    rest = argv[1:]
    try:
        if cmd == "list":
            cmd_list(rest, pretty)
        elif cmd == "tools":
            cmd_tools(rest, pretty)
        elif cmd == "refresh":
            # High-frequency intent alias (CLI-design-for-LLM-priors): a model
            # or user asking to "refresh" a server's tools shouldn't need to
            # know it's spelled `tools --refresh`.
            cmd_tools(rest, pretty, force_refresh=True)
        elif cmd == "info":
            cmd_info(rest, pretty)
        elif cmd == "ping":
            cmd_ping(rest, pretty)
        elif cmd == "call":
            cmd_call(rest, pretty)
        elif cmd == "add":
            cmd_add(rest, pretty)
        elif cmd == "remove":
            cmd_remove(rest, pretty)
        elif cmd == "enable":
            cmd_set_enabled(rest, pretty, True)
        elif cmd == "disable":
            cmd_set_enabled(rest, pretty, False)
        elif cmd == "shutdown":
            cmd_shutdown(rest, pretty)
        else:
            # Keep the JSON error on stdout for programmatic callers; add a
            # human hint on stderr pointing at --help.
            sys.stderr.write("Run 'minis-mcp-cli --help' for usage.\n")
            _fail("unknown subcommand: %s" % cmd, "PARSE_ERROR", None, pretty)
    except MCPError as exc:
        _fail(exc.message, exc.code, None, pretty)
    except Exception as exc:  # noqa: BLE001 - last-resort, never crash to stdout
        _fail("request failed: %s" % type(exc).__name__, "MCP_ERROR", None, pretty)


if __name__ == "__main__":
    main()
