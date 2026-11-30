#!/usr/bin/env python3
"""S6: a payment service that loses an answer, and the dispatcher that must not pay twice.

The service records one charge per idempotency key, and the FIRST request for a key never answers: the
connection is held past any client timeout and then closed. That is the unknown outcome the protocol is
for. The dispatcher is a stand-in for the voucha runtime: it reads the intent the request recorded, calls
the service, and when the call gives no answer it resolves the state by the declared policy rather than
by guessing. The policy here is query-then-retry, which is what a card processor supports.

Usage: pay.py serve <port> <state.json>      the service
       pay.py dispatch <port> <state.json>   the dispatcher, over whatever intents are pending
       pay.py charges <state.json>           what the service actually charged
"""
import http.server, json, os, socketserver, subprocess, sys, threading, time, urllib.error, urllib.request

B = '/src/tmp/wpbed'
STATE = None


def load():
    if not os.path.exists(STATE): return {'seen': {}, 'charges': []}
    return json.load(open(STATE))


def save(s):
    json.dump(s, open(STATE, 'w'))


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass

    def do_POST(self):
        n = int(self.headers.get('Content-Length', 0))
        body = json.loads(self.rfile.read(n) or b'{}')
        key = body.get('idempotency_key', '')
        s = load()
        first = key not in s['seen']
        s['seen'][key] = s['seen'].get(key, 0) + 1
        if first:
            # the charge is made, and the answer is lost: the hard case, not the easy one
            s['charges'].append({'key': key, 'amount': body.get('amount'), 'at': time.time()})
            save(s)
            time.sleep(6)                     # past the dispatcher's timeout
            try: self.connection.close()
            except Exception: pass
            return
        save(s)
        charged = [c for c in s['charges'] if c['key'] == key]
        out = json.dumps({'idempotency_key': key, 'status': 'charged' if charged else 'none',
                          'charges': len(charged)}).encode()
        self.send_response(200); self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(out))); self.end_headers()
        self.wfile.write(out)


def pg(sql):
    r = subprocess.run([f'{B}/php-bulk/php', '/src/wp/bed/pgsql.php', sql], capture_output=True, text=True)
    return r.stdout.strip()


def call(port, path, payload, timeout):
    req = urllib.request.Request(f'http://127.0.0.1:{port}{path}', data=json.dumps(payload).encode(),
                                 headers={'Content-Type': 'application/json'})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read())


def dispatch(port):
    """Carry out every pending intent, resolving an unknown outcome by the declared policy."""
    rows = [l for l in pg("SELECT event_id, correlation_key, payload FROM event_log "
                          "WHERE status = 'pending' AND actor = 'wordpress' ORDER BY received_at").splitlines() if l.strip()]
    done = 0
    for line in rows:
        parts = line.split('\t')
        if len(parts) < 3: continue
        event_id, key, payload = parts[0], parts[1], parts[2]
        try: args = json.loads(payload).get('args', {})
        except Exception: args = {}
        body = {'idempotency_key': key, 'amount': args.get('amount')}
        outcome = None
        try:
            outcome = call(port, '/charge', body, 3)
            print(f'  {key}: answered on the first call')
        except Exception as e:
            # the outcome is unknown: it is not "failed", and it is not "succeeded"
            print(f'  {key}: no answer ({type(e).__name__}); the state is unknown, resolving by policy')
            pg(f"UPDATE event_log SET status = 'unknown', last_error = 'no answer from the service' "
               f"WHERE event_id = '{event_id}'")
            for attempt in (1, 2, 3):
                time.sleep(2)
                try:
                    # the query policy: ask the service what it knows about this key, with the same key
                    outcome = call(port, '/charge', body, 5)
                    print(f'  {key}: the query answered on attempt {attempt}: {outcome["status"]}, '
                          f'{outcome["charges"]} charge(s)')
                    break
                except Exception:
                    print(f'  {key}: the query gave no answer either (attempt {attempt})')
        if outcome is not None:
            pg(f"UPDATE event_log SET status = 'processed', processed_at = now() WHERE event_id = '{event_id}'")
            done += 1
        else:
            pg(f"UPDATE event_log SET status = 'parked' WHERE event_id = '{event_id}'")
            print(f'  {key}: parked for a person to decide, which is the policy when the query never answers')
    print(f'dispatched {done} of {len(rows)} intents')


if __name__ == '__main__':
    mode = sys.argv[1]
    if mode == 'serve':
        STATE = sys.argv[3]
        socketserver.TCPServer.allow_reuse_address = True
        with socketserver.ThreadingTCPServer(('127.0.0.1', int(sys.argv[2])), Handler) as srv:
            srv.serve_forever()
    elif mode == 'dispatch':
        STATE = sys.argv[3]
        dispatch(int(sys.argv[2]))
    elif mode == 'charges':
        STATE = sys.argv[2]
        s = load()
        by = {}
        for c in s['charges']: by[c['key']] = by.get(c['key'], 0) + 1
        print('charges by key: ' + (', '.join(f'{k}={v}' for k, v in by.items()) or '(none)'))
        print('calls by key:   ' + (', '.join(f'{k}={v}' for k, v in s['seen'].items()) or '(none)'))
