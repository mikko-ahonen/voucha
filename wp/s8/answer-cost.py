#!/usr/bin/env python3
"""What holding the answer costs.

Rule 7 decides at the end of a request whether the span commits, so the broker holds the response in a
buffer of its own until then: a span that rolls back has to be able to change a status the client has not
yet been given. The price is that nothing streams. This measures it three ways against the same pages --
no span at all, a span that streams (BED_STREAM=1, which gives up the correction), and a span that holds --
and prints the spread, because the differences here are tens of milliseconds and the noise is of the same
order.

  answer-cost.py "span, held" [base]
"""
import statistics, subprocess, sys

label = sys.argv[1]
base = sys.argv[2] if len(sys.argv) > 2 else 'http://127.0.0.1:8080'
PAGES = ['/', '/wp-json/', '/wp-json/bed/v1/contend?rows=z&witness=cost']

for url in PAGES:
    subprocess.run(['curl', '-s', '-o', '/dev/null', '-m', '60', base + url], capture_output=True)
    first, total, size = [], [], 0
    for _ in range(15):
        r = subprocess.run(['curl', '-s', '-o', '/dev/null', '-m', '60',
                            '-w', '%{time_starttransfer} %{time_total} %{size_download}',
                            base + url], capture_output=True, text=True)
        try:
            a, b, sz = r.stdout.split()
        except ValueError:
            continue
        first.append(float(a) * 1000)
        total.append(float(b) * 1000)
        size = int(sz)
    if not first:
        print(f"  {label:<22}{url[:26]:<28}no answer")
        continue
    # The gap is what the request used to spend after its first byte: WordPress's shutdown actions and the
    # span's own commit. Holding the answer is exactly that gap moved in front of the first byte.
    print(f"  {label:<22}{url[:26]:<28}{size // 1024:5d}K  "
          f"first byte {statistics.median(first):7.1f} +-{statistics.stdev(first):4.1f} ms   "
          f"total {statistics.median(total):7.1f} +-{statistics.stdev(total):4.1f} ms   "
          f"gap {statistics.median(total) - statistics.median(first):5.1f} ms")
