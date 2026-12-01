#!/usr/bin/env python3
"""The in-guest proxy: it holds the model API key, and the work inside the laboratory never sees it.

Step 3 of the laboratory guide. The guest has no default route and no DNS. The only thing it can reach is
the proxy on the bridge at 192.168.77.1:3128, which allows CONNECT to one host. This program sits in front
of that: the agent points ANTHROPIC_BASE_URL at http://127.0.0.1:8787, and this adds the key and forwards
the request upstream through the bridge proxy's tunnel.

Why a reverse proxy and not a transparent one. To add a header to an HTTPS request a transparent proxy has
to terminate the TLS, which means a local certificate authority the client trusts, which means a key that
can forge any site the guest talks to. A reverse proxy needs none of that: the only plaintext hop is a
loopback socket inside one microVM, and the TLS to api.anthropic.com is established from here with the
real certificate chain.

The key is read once from the metadata service at boot and held in memory. It is never written to disk, so
the separation from the model's own uid does not depend on file permissions holding. The guide says the key
is scrubbed from the metadata service thirty seconds after injection, so a restart of this program after
that window has nothing to read and the laboratory has to be relaunched; that is the intended trade.

  lab-api-proxy [--port 8787] [--upstream 192.168.77.1:3128] [--host api.anthropic.com]
"""
import argparse, http.client, json, os, socket, sys, threading, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

MMDS = '169.254.169.254'
# Headers that belong to one hop and must not be forwarded. Content-Length is recalculated, and the host
# header has to name the upstream rather than the loopback address the client used.
HOP = {'connection', 'keep-alive', 'proxy-authenticate', 'proxy-authorization', 'te', 'trailers',
       'transfer-encoding', 'upgrade', 'host', 'content-length'}

KEY = None
ARGS = None


def read_key_from_mmds(name, timeout=5):
    """Fetch the key from the microVM metadata service, which speaks version 2: a token, then a read."""
    def call(path, method='GET', headers=None):
        rq = urllib.request.Request(f'http://{MMDS}/{path}', method=method, headers=headers or {})
        with urllib.request.urlopen(rq, timeout=timeout) as r:
            return r.read().decode().strip()
    token = call('latest/api/token', 'PUT', {'X-metadata-token-ttl-seconds': '60'})
    raw = call(f'latest/meta-data/{name}', 'GET', {'X-metadata-token': token})
    # The data store may hand back a bare string or a JSON document, depending on how it was injected.
    try:
        parsed = json.loads(raw)
        return parsed if isinstance(parsed, str) else parsed.get(name, raw)
    except ValueError:
        return raw


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    server_version = 'lab-api-proxy/1'

    def log_message(self, fmt, *a):
        # One line per request, to stderr, which the init sends to the run's log. The body is never logged:
        # a prompt and a response are the transcript's business, and the transcript has its own retention.
        sys.stderr.write(f'{self.address_string()} {fmt % a}\n')

    def do_GET(self):
        self.forward('GET')

    def do_POST(self):
        self.forward('POST')

    def do_DELETE(self):
        self.forward('DELETE')

    def forward(self, method):
        body = None
        length = self.headers.get('Content-Length')
        if length:
            body = self.rfile.read(int(length))

        out = {k: v for k, v in self.headers.items() if k.lower() not in HOP}
        # The key goes on here and nowhere else. An agent that sent its own is overridden rather than
        # trusted, so a prompt cannot talk the proxy into using a different account.
        out['x-api-key'] = KEY
        out.setdefault('anthropic-version', '2023-06-01')
        out.pop('Authorization', None)
        out.pop('authorization', None)

        try:
            conn = http.client.HTTPSConnection(ARGS.upstream_host, ARGS.upstream_port, timeout=600)
            conn.set_tunnel(ARGS.host, 443)
            conn.request(method, self.path, body=body, headers=out)
            resp = conn.getresponse()
        except Exception as e:
            # A refusal from the bridge proxy arrives here, and it is worth saying plainly: the laboratory
            # allows one destination, and anything else is denied by the host and logged there.
            self.send_error(502, 'upstream unreachable', f'{type(e).__name__}: {e}')
            return

        self.send_response(resp.status, resp.reason)
        for k, v in resp.getheaders():
            if k.lower() not in HOP:
                self.send_header(k, v)
        # Chunked, because a streamed response has no length until it ends and the agent needs the tokens
        # as they arrive rather than in one piece at the end.
        self.send_header('Transfer-Encoding', 'chunked')
        self.end_headers()
        try:
            while True:
                chunk = resp.read1(65536)
                if not chunk:
                    break
                self.wfile.write(b'%x\r\n%s\r\n' % (len(chunk), chunk))
                self.wfile.flush()
            self.wfile.write(b'0\r\n\r\n')
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass
        finally:
            conn.close()


def main():
    global KEY, ARGS
    ap = argparse.ArgumentParser()
    ap.add_argument('--port', type=int, default=8787)
    ap.add_argument('--upstream', default='192.168.77.1:3128')
    ap.add_argument('--host', default='api.anthropic.com')
    ap.add_argument('--key-name', default='anthropic-api-key')
    ap.add_argument('--key-env', default='LAB_API_KEY',
                    help='read the key from here instead of the metadata service, for testing under docker')
    a = ap.parse_args()
    a.upstream_host, _, port = a.upstream.partition(':')
    a.upstream_port = int(port or 3128)
    ARGS = a

    KEY = os.environ.get(a.key_env) or read_key_from_mmds(a.key_name)
    if not KEY:
        sys.stderr.write('no key: the metadata service returned nothing. The guide says it is scrubbed '
                         '30 seconds after injection, so this proxy has to start before that.\n')
        return 1
    sys.stderr.write(f'holding a key of {len(KEY)} characters; listening on 127.0.0.1:{a.port}, '
                     f'forwarding to {a.host}:443 through {a.upstream}\n')

    srv = ThreadingHTTPServer(('127.0.0.1', a.port), Handler)
    srv.daemon_threads = True
    srv.serve_forever()


if __name__ == '__main__':
    sys.exit(main() or 0)
