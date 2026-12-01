#!/usr/bin/env python3
"""S8: what a request-long transaction does when requests overlap.

Every stage so far drove the bed one request at a time, because PHP's built-in server accepts the next
connection only after the last response. So the broker's central design decision -- one request is one
transaction -- has never met a second request. This drives several at once and asks three things:

  throughput  does serving N at a time serve more than serving one at a time, or do the locks a span
              holds for a whole request turn concurrency back into a queue
  failures    what the site answers when the database refuses to go on, which it will when two spans
              want the same two rows in opposite orders
  lost writes whether a request that answered 200 actually kept its writes. Each statement inside a span
              runs under a savepoint of its own, so a statement the database kills is rolled back to that
              savepoint and the span carries on without it. A span can therefore lose its middle and keep
              its ends, and a witness row at either end would not notice. So each writer also reads its
              own rows back inside its own transaction, where it must see its own uncommitted writes, and
              a row that does not hold what this request just put there is a write that was lost under a
              request that is about to answer 200

  concurrent.py --base http://127.0.0.1:8080 --clients 8 --rounds 5 --out run/s8.csv
  concurrent.py --deadlock --pairs 10
"""
import argparse, csv, http.cookiejar, json, statistics, sys, threading, time, urllib.error, urllib.request, uuid


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--base', default='http://127.0.0.1:8080')
    ap.add_argument('--clients', type=int, default=8)
    ap.add_argument('--rounds', type=int, default=5)
    ap.add_argument('--out', default='/src/tmp/wpbed/run/s8/concurrent.csv')
    ap.add_argument('--label', default='')
    ap.add_argument('--rows', default='a,b', help='the option rows every client writes, so they contend')
    ap.add_argument('--hold', type=int, default=0, help='ms to wait between row writes, widening the window')
    ap.add_argument('--mix', default='read,contend', help='read, contend, cart')
    ap.add_argument('--deadlock', action='store_true', help='two clients, the same rows in opposite orders')
    ap.add_argument('--pairs', type=int, default=10)
    a = ap.parse_args()
    bed = Bed(a.base, a.out, a.label)
    if a.deadlock:
        ok = bed.deadlock(a.pairs, a.rows.split(','), a.hold or 300)
    else:
        ok = bed.load(a.clients, a.rounds, a.mix.split(','), a.rows, a.hold)
    bed.close()
    sys.exit(0 if ok else 1)


class Bed:
    def __init__(self, base, out, label):
        self.base, self.label = base, label
        self.f = open(out, 'a', newline='')
        self.w = csv.writer(self.f)
        self.lock = threading.Lock()
        self.rows = []          # (op, status, ms, client, size)
        self.unstuck = []       # writes a request made, could not read back, and answered 200 over anyway

    def close(self):
        self.f.close()

    def client(self):
        """One client, with a cookie jar of its own: WooCommerce gives each its own cart and session row."""
        jar = http.cookiejar.CookieJar()
        op = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
        op.addheaders = [('User-Agent', 'bed-concurrent/1')]
        return op

    def get(self, op, path, name, who, timeout=180):
        s = time.perf_counter()
        try:
            with op.open(self.base + path, timeout=timeout) as r:
                body, status = r.read(), r.status
        except urllib.error.HTTPError as e:
            body, status = e.read(), e.code
        except Exception as e:                       # a connection the server dropped is a result too
            body, status = str(e).encode(), 0
        ms = (time.perf_counter() - s) * 1000
        with self.lock:
            self.rows.append((name, status, ms, who, len(body)))
            self.w.writerow([self.label, name, status, round(ms, 1), who, len(body)])
        return status, body

    # --- the load ---------------------------------------------------------------------------------------

    def load(self, clients, rounds, mix, rows, hold):
        witnesses = []
        wl = threading.Lock()

        def run(who):
            op = self.client()
            for r in range(rounds):
                for what in mix:
                    if what == 'read':
                        self.get(op, '/', 'read:home', who)
                    elif what == 'contend':
                        w = uuid.uuid4().hex[:12]
                        st, body = self.get(op, f'/wp-json/bed/v1/contend?rows={rows}&hold={hold}&witness={w}',
                                            'contend', who)
                        if st == 200:
                            with wl:
                                witnesses.append((w, who))
                    elif what == 'cart':
                        self.get(op, '/shop/', 'read:shop', who)

        start = time.perf_counter()
        threads = [threading.Thread(target=run, args=(i,)) for i in range(clients)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        wall = time.perf_counter() - start

        done = len(self.rows)
        print(f"clients {clients}, rounds {rounds}, requests {done} in {wall:.2f}s "
              f"= {done / wall:.1f} req/s")
        self.report()
        lost = self.check_witnesses([w for w, _ in witnesses])
        print(f"  writes claimed by a 200: {len(witnesses)}, of those lost: {len(lost)}")
        if lost:
            print(f"    lost witnesses: {', '.join(lost[:6])}")
        return not lost and not any(s >= 500 or s == 0 for _, s, _, _, _ in self.rows)

    # --- the deliberate deadlock ------------------------------------------------------------------------

    def deadlock(self, pairs, rows, hold):
        """Two requests that want the same two rows in opposite orders.

        Neither can finish before the other gives up a lock it is holding for the rest of its request, so
        the database has to break the tie by aborting one of them. The question is what the site does with
        a transaction that has been taken away from it halfway through a page.
        """
        if len(rows) < 2:
            rows = ['a', 'b']
        witnesses, results = [], []
        wl = threading.Lock()

        for p in range(pairs):
            out = {}

            def one(order, who):
                op = self.client()
                w = f"{p}-{who}-{uuid.uuid4().hex[:8]}"
                st, body = self.get(op, f"/wp-json/bed/v1/contend?rows={order}&hold={hold}&witness={w}",
                                    f'deadlock:{who}', who)
                try:
                    payload = json.loads(body)
                except Exception:
                    payload = {'error': body[:120].decode('utf-8', 'replace')}
                out[who] = (st, payload)
                with wl:
                    for row, kept in (payload.get('stuck') or {}).items():
                        if not kept:
                            self.unstuck.append((who, row, st))
                if st == 200:
                    with wl:
                        witnesses.append(w)

            fwd = ','.join(rows[:2])
            rev = ','.join(reversed(rows[:2]))
            ta = threading.Thread(target=one, args=(fwd, 'fwd'))
            tb = threading.Thread(target=one, args=(rev, 'rev'))
            ta.start()
            tb.start()
            ta.join()
            tb.join()
            results.append(out)

        print(f"pairs {pairs}, each wanting rows {rows[0]} and {rows[1]} in opposite orders, "
              f"{hold} ms apart")
        codes = {}
        errs = {}
        for out in results:
            for who, (st, payload) in out.items():
                codes[(who, st)] = codes.get((who, st), 0) + 1
                e = (payload or {}).get('error') or ''
                if e:
                    errs[e[:90]] = errs.get(e[:90], 0) + 1
        for (who, st), n in sorted(codes.items()):
            print(f"  {who} answered {st}: {n}")
        seen = {}
        for out in results:
            for who, (st, payload) in out.items():
                for row, msg in ((payload or {}).get('errors') or {}).items():
                    seen[msg[:90]] = seen.get(msg[:90], 0) + 1
        for e, n in sorted(errs.items(), key=lambda kv: -kv[1])[:6]:
            print(f"    page saw at the end: {n}x {e}")
        if seen:
            print("  what the database said on the write itself:")
            for e, n in sorted(seen.items(), key=lambda kv: -kv[1])[:6]:
                print(f"    {n}x {e}")
        else:
            print("  no write reported an error to the page")
        if self.unstuck:
            print(f"  writes the request could not read back afterwards: {len(self.unstuck)}")
            for who, row, st in self.unstuck[:6]:
                print(f"    {who} wrote row {row}, read back something else, answered {st}")
        else:
            print("  every request read back every row it wrote")
        self.report()
        lost = self.check_witnesses(witnesses) + self.check_witnesses(witnesses, 'first')
        print(f"  writes claimed by a 200: {len(witnesses)}, of those lost at either end: {len(lost)}")
        if lost:
            print(f"    lost witnesses: {', '.join(lost[:6])}")
        return not lost and not self.unstuck

    # --- reading back -----------------------------------------------------------------------------------

    def check_witnesses(self, names, which='witness'):
        """Ask, in a request of its own, which of the claimed writes are actually there."""
        if not names:
            return []
        lost = []
        op = self.client()
        for i in range(0, len(names), 40):
            chunk = names[i:i + 40]
            st, body = self.get(op, f'/wp-json/bed/v1/witness?which={which}&names=' + ','.join(chunk),
                                'witness', -1)
            if st != 200:
                print(f"  witness check itself answered {st}")
                return lost
            try:
                seen = json.loads(body)
            except Exception:
                print("  witness check returned something that is not JSON")
                return lost
            lost += [n for n in chunk if not seen.get(n)]
        return lost

    def report(self):
        by = {}
        for name, status, ms, who, size in self.rows:
            if name == 'witness':
                continue
            by.setdefault(name, []).append((status, ms))
        for name, got in sorted(by.items()):
            times = sorted(ms for _, ms in got)
            codes = {}
            for st, _ in got:
                codes[st] = codes.get(st, 0) + 1
            shape = ' '.join(f"{st}x{n}" for st, n in sorted(codes.items()))
            p95 = times[min(len(times) - 1, int(len(times) * 0.95))]
            print(f"  {name:<16} n={len(got):<4} {shape:<18} "
                  f"p50 {statistics.median(times):7.0f} ms  p95 {p95:7.0f} ms  max {times[-1]:7.0f} ms")


if __name__ == '__main__':
    main()
