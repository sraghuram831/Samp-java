#!/usr/bin/env python3
"""Download EUR/USD hourly candles to CSV (epoch_utc,open,high,low,close).

  python3 tools/fetch_data.py yahoo      data/eurusd_h1_yahoo.csv
  python3 tools/fetch_data.py dukascopy  data/eurusd_h1_dukascopy.csv 2023-12 2026-11
"""
import csv, json, lzma, struct, sys, time, urllib.request, datetime as dt

UA = {"User-Agent": "Mozilla/5.0"}

def get(url):
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=60) as r:
        return r.read()

def yahoo(out):
    d = json.loads(get("https://query1.finance.yahoo.com/v8/finance/chart/EURUSD=X?interval=1h&range=730d"))
    r = d["chart"]["result"][0]; q = r["indicators"]["quote"][0]
    rows = [(t, o, h, l, c) for t, o, h, l, c in zip(r["timestamp"], q["open"], q["high"], q["low"], q["close"])
            if None not in (o, h, l, c)]
    write(out, rows)

def dukascopy(out, start, end):
    y, m = map(int, start.split("-")); ey, em = map(int, end.split("-"))
    rows = []
    while (y, m) <= (ey, em):
        url = f"https://datafeed.dukascopy.com/datafeed/EURUSD/{y}/{m-1:02d}/BID_candles_hour_1.bi5"
        base = int(dt.datetime(y, m, 1, tzinfo=dt.timezone.utc).timestamp())
        for attempt in range(12):
            try:
                raw = get(url); break
            except Exception as e:
                wait = 30 * (attempt + 1)
                print(f"{y}-{m:02d} failed ({e}); retry in {wait}s", flush=True); time.sleep(wait)
        else:
            sys.exit(f"giving up on {y}-{m:02d}")
        data = lzma.decompress(raw) if raw else b""
        for i in range(0, len(data), 24):
            t, o, c, l, h, v = struct.unpack(">iiiiif", data[i:i+24])
            if v > 0:  # skip weekend/flat filler bars
                rows.append((base + t, o/1e5, h/1e5, l/1e5, c/1e5))
        print(f"{y}-{m:02d} ok", flush=True)
        m += 1
        if m > 12: y, m = y + 1, 1
        time.sleep(10)
    write(out, rows)

def write(out, rows):
    with open(out, "w", newline="") as f:
        w = csv.writer(f); w.writerow(["epoch_utc", "open", "high", "low", "close"]); w.writerows(rows)
    print(f"wrote {len(rows)} bars to {out}")

if __name__ == "__main__":
    yahoo(sys.argv[2]) if sys.argv[1] == "yahoo" else dukascopy(*sys.argv[2:5])
