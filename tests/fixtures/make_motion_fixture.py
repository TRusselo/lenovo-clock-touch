#!/usr/bin/env python3
"""Builds motion-2026-11-29.csv from Lenovo's accelerometer debug log (accel.csv).

Lenovo's log negates X and Y, logs only while the clock moves and dumps a 20-sample history with one
timestamp. To look like the root helper polling the chip, this keeps the last sample of every
POLL_MS slot, converts to chip axes in milli-g, and fills quiet gaps (the clock was still) by holding
the last value. Output: t_ms,x_mg,y_mg,z_mg,segment
"""
import csv
import sys

POLL_MS = int(sys.argv[3]) if len(sys.argv) > 3 else 20
src, dst = sys.argv[1], sys.argv[2]

rows = list(csv.DictReader(open(src)))
t0 = int(rows[0]['epoch_ms'])
slots = {}
for r in rows:
    t = int(r['epoch_ms']) - t0
    slots[t // POLL_MS] = (-float(r['x_g']), -float(r['y_g']), float(r['z_g']), r['segment'])

with open(dst, 'w', newline='') as f:
    w = csv.writer(f)
    w.writerow(['t_ms', 'x_mg', 'y_mg', 'z_mg', 'segment'])
    last = None
    for s in range(0, max(slots) + 1):
        if s in slots:
            last = slots[s]
        if last is None:
            continue
        x, y, z, seg = last
        w.writerow([s * POLL_MS, round(x * 1000), round(y * 1000), round(z * 1000), seg])
