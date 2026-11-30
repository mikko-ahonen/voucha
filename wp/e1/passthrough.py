#!/usr/bin/env python3
"""A byte-forwarding TCP proxy (no parsing): 127.0.0.1:3309 -> 127.0.0.1:3307. Measures the cost of the hop alone."""
import asyncio, sys
async def pipe(r, w):
    try:
        while (data := await r.read(65536)): w.write(data); await w.drain()
    except Exception: pass
    finally:
        try: w.close()
        except Exception: pass
async def handle(cr, cw):
    sr, sw = await asyncio.open_connection('127.0.0.1', 3307)
    await asyncio.gather(pipe(cr, sw), pipe(sr, cw))
async def main():
    srv = await asyncio.start_server(handle, '127.0.0.1', 3309); print('passthrough on 3309', flush=True)
    async with srv: await srv.serve_forever()
asyncio.run(main())
