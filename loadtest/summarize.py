#!/usr/bin/env python3
"""Turns one k6 --summary-export file into a CSV row.

Usage: summarize.py <summary.json> <scenario> <vus>
"""
import json
import sys


def metric(doc, name, key, default=0.0):
    value = doc.get("metrics", {}).get(name)
    if not value:
        return default
    return value.get(key, default)


def main():
    path, scenario, vus = sys.argv[1], sys.argv[2], sys.argv[3]
    with open(path, encoding="utf-8") as handle:
        doc = json.load(handle)

    reqs = metric(doc, "http_reqs", "count")
    rps = metric(doc, "http_reqs", "rate")
    duration = doc.get("metrics", {}).get("http_req_duration", {})
    failed = doc.get("metrics", {}).get("http_req_failed", {}).get("value", 0.0)
    checks = doc.get("metrics", {}).get("checks", {}).get("value", 0.0)
    iterations = metric(doc, "iterations", "rate")

    print(",".join(str(x) for x in [
        scenario, vus, int(reqs), round(rps, 3),
        round(duration.get("med", duration.get("p(50)", 0.0)), 3),
        round(duration.get("p(90)", 0.0), 3),
        round(duration.get("p(95)", 0.0), 3),
        round(duration.get("p(99)", 0.0), 3),
        round(failed, 5), round(checks, 5), round(iterations, 4),
    ]))


if __name__ == "__main__":
    main()
