"""Small, single-request HTTP client for our MCP transport, not a general httpx.
No redirection or replays. Keep Host/SNI independent from the resolved address.
"""
import base64
import http.client as hc
import ipaddress
import json as codec
import os
import socket
import ssl
import subprocess
import sys
import time
import zlib
from urllib.parse import urlsplit, urlencode, quote, unquote

LIMIT = 16 * 1024 * 1024

class HTTPError(Exception):
    pass

class TimeoutException(HTTPError):
    pass

class Reply:
    def __init__(self, response, body):
        self.status_code = response.status
        self.headers = response.headers
        self.text = body.decode('utf-8-sig', errors='replace')

    def json(self):
        return codec.loads(self.text)


def localhost(host):
    if host.lower().rstrip('.') == 'localhost':
        return True
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


def addresses(host):
    if host.lower().rstrip('.') == 'localhost':
        return ['127.0.0.1', '::1']
    try:
        ipaddress.ip_address(host)
        return [host]
    except ValueError:
        pass
    # Musl has no access to Android's netd. Use a foreground Bionic helper in
    # the same installed native library directory as this interpreter's launcher.
    native = os.path.dirname(os.path.realpath(sys.executable))
    resolver = os.path.join(native, 'libagent_dns.so')
    if os.path.isfile(resolver):
        try:
            answer = subprocess.run([resolver, host], stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=15,
                env={'PATH':'/system/bin','ANDROID_ROOT':'/system','ANDROID_DATA':'/data'})
            if not answer.returncode:
                ips = [str(ipaddress.ip_address(x)) for x in answer.stdout.decode('ascii').splitlines()]
                if ips:
                    return ips
        except (OSError, ValueError, subprocess.TimeoutExpired):
            pass
        raise HTTPError('Android DNS resolution failed; check system network or MCP proxy')
    # Non-Android test harness or an earlier package without the optional helper.
    return list(dict.fromkeys(i[4][0] for i in socket.getaddrinfo(host, None, type=socket.SOCK_STREAM)))


def connect(address, timeout, source_address):
    host, port = address
    deadline = time.monotonic() + timeout
    last = None
    for ip in addresses(host):
        left = deadline - time.monotonic()
        if left <= 0:
            raise TimeoutException()
        try:
            s = socket.create_connection((ip, port), min(left, 15), source_address)
            s.settimeout(left)
            return s
        except OSError as exc:
            last = exc
    raise last or HTTPError('no IP available for MCP endpoint')


def read_body(resp, request_id, deadline):
    content_type = resp.getheader('Content-Type', '').lower()
    enc = resp.getheader('Content-Encoding', 'identity').lower().strip()
    if enc not in ('identity', '', 'gzip'):
        raise HTTPError('unsupported response encoding')
    if 'text/event-stream' in content_type and enc != 'gzip':
        # Streaming servers need not close the connection after a reply.
        total, data = 0, []
        while total <= LIMIT:
            if time.monotonic() >= deadline:
                raise TimeoutException()
            line = resp.readline(LIMIT + 1 - total)
            total += len(line)
            if total > LIMIT:
                break
            if line.rstrip(b'\r\n'):
                if line.startswith(b'data:'):
                    data.append(line[5:].lstrip(b' ').rstrip(b'\r\n'))
                continue
            if data:
                try:
                    msg = codec.loads(b'\n'.join(data))
                    if isinstance(msg, dict) and msg.get('id') == request_id and 'method' not in msg:
                        return b'data: ' + codec.dumps(msg, separators=(',', ':')).encode() + b'\n\n'
                except ValueError:
                    pass
                data = []
            if not line:
                return b''
        raise HTTPError('MCP event stream exceeded response limit')
    body = resp.read(LIMIT + 1)
    if len(body) > LIMIT:
        raise HTTPError('MCP response exceeded limit')
    if enc == 'gzip':
        d = zlib.decompressobj(16 + zlib.MAX_WBITS)
        body = d.decompress(body, LIMIT + 1)
        if len(body) > LIMIT or not d.eof:
            raise HTTPError('invalid or oversized compressed response')
    return body


def proxy_for(url, proxy, trust_env):
    if localhost(url.hostname):
        return None
    if proxy or not trust_env:
        return proxy
    # Preserve the existing shell HTTP(S)_PROXY behavior only if the dedicated
    # MCP proxy isn't present. Never bypass a selected MCP route on error.
    from urllib.request import getproxies_environment, proxy_bypass_environment
    proxies = getproxies_environment()
    if proxy_bypass_environment(url.hostname, proxies):
        return None
    return proxies.get(url.scheme) or proxies.get('all')


def tls_context():
    ca = os.environ.get('SSL_CERT_FILE', '')
    if not os.path.isabs(ca) or not os.path.isfile(ca):
        raise HTTPError('SSL_CERT_FILE requires an absolute readable CA bundle')
    ctx = ssl.create_default_context(cafile=ca)
    ctx.set_alpn_protocols(['http/1.1'])
    return ctx


def post(url, *, json=None, data=None, headers=None, timeout=300, proxy=None, trust_env=True):
    conn = None
    try:
        deadline = time.monotonic() + timeout
        u = urlsplit(url)
        if u.scheme not in ('http', 'https') or not u.hostname or u.username is not None:
            raise HTTPError('invalid MCP HTTP(S) endpoint')
        tls = u.scheme == 'https'
        host = u.hostname.encode('idna').decode('ascii')
        port = u.port or (443 if tls else 80)
        target = quote(u.path or '/', safe="/%:@!$&'()*+,;=-._~")
        if u.query:
            target += '?' + quote(u.query, safe="/%?:@!$&'()*+,;=-._~")
        h = {k:v for k,v in (headers or {}).items() if k.lower() not in ('proxy-authorization','connection','content-length','transfer-encoding','host','accept-encoding')}
        if any(not isinstance(v,str) or '\r' in v or '\n' in v for v in h.values()):
            raise HTTPError('invalid HTTP header')
        h['Accept-Encoding'] = 'identity'
        h['Connection'] = 'close'
        h.setdefault('User-Agent', 'minis-mcp-cli/1.0')
        if data is not None:
            h['Content-Type'] = 'application/x-www-form-urlencoded'
            body = urlencode(data).encode('ascii')
        else:
            body = codec.dumps(json, ensure_ascii=False, allow_nan=False, separators=(',',':')).encode('utf-8')
        proxy_url = proxy_for(u, proxy, trust_env)
        peer, peer_port = host, port
        tunnel = {}
        if proxy_url:
            p = urlsplit(proxy_url)
            if p.scheme != 'http' or not p.hostname:
                raise HTTPError('MCP route requires an HTTP proxy')
            peer, peer_port = p.hostname, p.port or 80
            if p.username is not None:
                raw = unquote(p.username) + ':' + unquote(p.password or '')
                tunnel['Proxy-Authorization'] = 'Basic ' + base64.b64encode(raw.encode()).decode()
            if not tls:
                h.update(tunnel)
                authority = ('[' + host + ']') if ':' in host else host
                target = 'http://' + authority + ((':%d' % port) if port != 80 else '') + target
        if tls:
            conn = hc.HTTPSConnection(peer, peer_port, timeout=timeout, context=tls_context())
            if proxy_url:
                conn.set_tunnel(host, port, headers=tunnel)
        else:
            conn = hc.HTTPConnection(peer, peer_port, timeout=timeout)
        conn._create_connection = connect
        conn.request('POST', target, body=body, headers=h)
        with conn.getresponse() as resp:
            if resp.status >= 300 or (json is not None and 'id' not in json):
                return Reply(resp, b'')
            return Reply(resp, read_body(resp, (json or {}).get('id'), deadline))
    except (TimeoutError, socket.timeout):
        raise TimeoutException() from None
    except ssl.SSLCertVerificationError:
        raise HTTPError('TLS certificate verification failed') from None
    except socket.gaierror:
        raise HTTPError('DNS lookup failed; check Android network or MCP proxy') from None
    except (OSError, ValueError, hc.HTTPException, zlib.error) as e:
        raise HTTPError('HTTP transport failed: ' + type(e).__name__) from None
    finally:
        if conn is not None:
            conn.close()
