#!/usr/bin/env python3
"""Summarize an eval JSONL: per stratum x condition hits/denominator, paired discordance, latency, usage."""
import json, sys, statistics as st
from collections import defaultdict
recs = [json.loads(l) for l in open(sys.argv[1])]
cell = defaultdict(lambda: [0, 0, 0]); out = defaultdict(int)
for r in recs:
    k = (r["stratum"], "tree+img" if r["image"] else "tree")
    cell[k][0] += bool(r.get("hit")); cell[k][1] += 1; cell[k][2] += bool(r.get("strict"))
    out[(k[1], r["outcome"])] += 1
print("stratum | cond | hit/n | strict-ref/n")
for k in sorted(cell): print(k[0], "|", k[1], "|", f"{cell[k][0]}/{cell[k][1]}", "|", f"{cell[k][2]}/{cell[k][1]}")
print("outcomes:", dict(out))
# paired by (goal, rep)
p = defaultdict(dict)
for r in recs: p[(r["scenario"], r["rep"])][r["image"]] = bool(r.get("hit"))
b = sum(1 for v in p.values() if v.get(False) and not v.get(True)); c = sum(1 for v in p.values() if v.get(True) and not v.get(False))
print(f"paired discordant: tree-only right & img wrong = {b}; img right & tree-only wrong = {c}  (of {len(p)} pairs)")
for img in (False, True):
    rs = [r for r in recs if r["image"] == img and "elapsed" in r]
    el = sorted(r["elapsed"] for r in rs)
    u = [r["usage"] for r in rs if r.get("usage")]
    pin = st.mean(x["prompt_tokens"] for x in u); cached = st.mean((x.get("prompt_tokens_details") or {}).get("cached_tokens", 0) for x in u)
    print(f"{'tree+img' if img else 'tree'}: p50 {el[len(el)//2]}s p95 {el[int(len(el)*.95)-1]}s | mean prompt {pin:.0f} tok, cached {cached:.0f}, completion {st.mean(x['completion_tokens'] for x in u):.0f}")
# per goal
g = defaultdict(lambda: {False: 0, True: 0})
meta = {}
for r in recs: g[r["scenario"]][r["image"]] += bool(r.get("hit")); meta[r["scenario"]] = (r["screen"], r["stratum"])
print("per goal (tree / tree+img, of 3):")
for k in sorted(g): print(" ", k, meta[k][0], meta[k][1], g[k][False], g[k][True])
