#!/usr/bin/env python3
"""
NabdPhone MCP Latency Benchmark Harness.

Measures end-to-end latency (first, warm p50/p95/p99, concurrent-stateless, post-idle),
separates success vs. error outcomes, tracks payload sizes, and parses loopback
Server-Timing headers (queue, parse, route, total) when present.

Reads NABD_TOKEN from environment; never prints, logs, or commits the token.
"""

import argparse
import concurrent.futures
import json
import math
import os
import re
import sys
import time
import urllib.error
import urllib.request

DEFAULT_READ_TOOLS = [
    ("phone_status", {}),
    ("phone_list_commands", {}),
    ("phone_list_apps", {}),
    ("phone_get_notifications", {}),
    ("phone_get_tree", {"mode": "interactive"}),
    ("phone_get_tree", {"mode": "full"}),
    ("phone_screenshot", {"maxWidth": 1080}),
]

TIMING_RE = re.compile(r"([a-zA-Z0-9_-]+)\s*;\s*dur=([0-9]+(?:\.[0-9]+)?)")


def percentile(sorted_vals, pct):
    if not sorted_vals:
        return None
    idx = (len(sorted_vals) - 1) * (pct / 100.0)
    lo = math.floor(idx)
    hi = math.ceil(idx)
    if lo == hi:
        return sorted_vals[int(idx)]
    return sorted_vals[lo] + (sorted_vals[hi] - sorted_vals[lo]) * (idx - lo)


def parse_server_timing(header_val):
    if not header_val:
        return {}
    out = {}
    for name, dur in TIMING_RE.findall(header_val):
        out[name] = float(dur)
    return out


def call_tool(url, token, name, arguments, req_id, timeout=30.0):
    payload = json.dumps({
        "jsonrpc": "2.0",
        "id": req_id,
        "method": "tools/call",
        "params": {"name": name, "arguments": arguments},
    }).encode("utf-8")
    req = urllib.request.Request(
        url,
        data=payload,
        method="POST",
        headers={
            "Content-Type": "application/json",
            "Authorization": f"Bearer {token}",
        },
    )
    t0 = time.perf_counter()
    http_status = 0
    resp_bytes = b""
    server_timing = {}
    is_error = True
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            http_status = resp.status
            resp_bytes = resp.read()
            server_timing = parse_server_timing(resp.headers.get("Server-Timing", ""))
            data = json.loads(resp_bytes.decode("utf-8"))
            result = data.get("result", {})
            is_error = bool(result.get("isError", "error" in data))
    except urllib.error.HTTPError as e:
        http_status = e.code
        resp_bytes = e.read()
    except Exception:
        http_status = 0
    dt_ms = (time.perf_counter() - t0) * 1000.0
    return {
        "latency_ms": dt_ms,
        "http_status": http_status,
        "is_error": is_error,
        "payload_bytes": len(resp_bytes),
        "server_timing": server_timing,
    }


def summarize_samples(samples):
    ok_samples = [s for s in samples if not s["is_error"] and s["http_status"] == 200]
    err_samples = [s for s in samples if s["is_error"] or s["http_status"] != 200]
    lats = sorted(s["latency_ms"] for s in ok_samples)
    sizes = [s["payload_bytes"] for s in ok_samples]
    timing_buckets = {}
    for s in ok_samples:
        for k, v in s["server_timing"].items():
            timing_buckets.setdefault(k, []).append(v)
    timing_p50 = {k: round(percentile(sorted(vs), 50), 2) for k, vs in timing_buckets.items()}
    return {
        "ok_count": len(ok_samples),
        "err_count": len(err_samples),
        "p50_ms": round(percentile(lats, 50), 2) if lats else None,
        "p95_ms": round(percentile(lats, 95), 2) if lats else None,
        "p99_ms": round(percentile(lats, 99), 2) if lats else None,
        "avg_kb": round(sum(sizes) / len(sizes) / 1024.0, 2) if sizes else None,
        "server_timing_p50_ms": timing_p50,
    }


def main():
    parser = argparse.ArgumentParser(description="NabdPhone MCP benchmark harness")
    parser.add_argument("--url", default="http://127.0.0.1:8765/mcp")
    parser.add_argument("--iters", type=int, default=20)
    parser.add_argument("--concurrency", type=int, default=4)
    parser.add_argument("--idle-sec", type=float, default=2.0)
    parser.add_argument("--tools", help="Comma-separated tool names (defaults to read suite)")
    parser.add_argument("--json-out", help="Optional path to write JSON summary")
    args = parser.parse_args()

    token = os.environ.get("NABD_TOKEN", "").strip()
    if not token:
        print("ERROR: NABD_TOKEN environment variable is required.", file=sys.stderr)
        sys.exit(2)

    if args.tools:
        selected = [(t.strip(), {}) for t in args.tools.split(",") if t.strip()]
    else:
        selected = DEFAULT_READ_TOOLS

    report = {"url": args.url, "iters": args.iters, "tools": {}, "concurrent_stateless": {}}
    req_id = 1

    print(f"{'Tool':36s} {'First(ms)':>10s} {'p50(ms)':>9s} {'p95(ms)':>9s} {'p99(ms)':>9s} {'KB':>7s} {'OK/Err':>8s}  Server-Timing(p50)")
    print("-" * 115)

    for name, tool_args in selected:
        label = name if not tool_args else f"{name}({','.join(f'{k}={v}' for k,v in tool_args.items())})"
        first = call_tool(args.url, token, name, tool_args, req_id)
        req_id += 1

        warm = []
        for _ in range(args.iters):
            warm.append(call_tool(args.url, token, name, tool_args, req_id))
            req_id += 1

        time.sleep(args.idle_sec)
        post_idle = call_tool(args.url, token, name, tool_args, req_id)
        req_id += 1

        summary = summarize_samples(warm)
        summary["first_ms"] = round(first["latency_ms"], 2) if not first["is_error"] else None
        summary["post_idle_ms"] = round(post_idle["latency_ms"], 2) if not post_idle["is_error"] else None
        report["tools"][label] = summary

        st_str = " ".join(f"{k}={v}" for k, v in summary["server_timing_p50_ms"].items()) or "-"
        print(
            f"{label:36s} "
            f"{str(summary['first_ms'] or 'ERR'):>10s} "
            f"{str(summary['p50_ms'] or 'ERR'):>9s} "
            f"{str(summary['p95_ms'] or 'ERR'):>9s} "
            f"{str(summary['p99_ms'] or 'ERR'):>9s} "
            f"{str(summary['avg_kb'] or '-'):>7s} "
            f"{summary['ok_count']:>3d}/{summary['err_count']:<4d}  "
            f"{st_str}"
        )

    # Concurrent stateless reads
    for stat_tool in ("phone_status", "phone_list_commands"):
        with concurrent.futures.ThreadPoolExecutor(max_workers=args.concurrency) as ex:
            futs = [
                ex.submit(call_tool, args.url, token, stat_tool, {}, 10000 + i)
                for i in range(args.iters)
            ]
            res = [f.result() for f in futs]
        report["concurrent_stateless"][stat_tool] = summarize_samples(res)

    if args.json_out:
        with open(args.json_out, "w", encoding="utf-8") as f:
            json.dump(report, f, indent=2)


if __name__ == "__main__":
    main()
