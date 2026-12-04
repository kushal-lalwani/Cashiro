#!/usr/bin/env python3
"""Checks an e2e fork dump (from tools/e2e-sms.sh) against the spec's acceptance tests."""
import json
import sys
from decimal import Decimal

dump = json.load(open(sys.argv[1]))
if "error" in dump:
    print("dump error:", dump["error"])
    sys.exit(2)

rows = dump["rows"]
meta = {m["txnId"]: m for m in dump["meta"]}
links = dump["links"]
failures = []


def by_amount(amount, type_=None):
    return [r for r in rows if Decimal(r["amount"]) == Decimal(amount) and (type_ is None or r["type"] == type_)]


def kind(r):
    return meta.get(r["id"], {}).get("kind")


def check(name, cond, detail=""):
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else f"  {detail}"))
    if not cond:
        failures.append(name)


def linked(a, b, type_):
    return any(l["type"] == type_ and {l["from"], l["to"]} == {a["id"], b["id"]} for l in links)


# A. self-transfer
legs = by_amount(5000)
check("transfer: both legs saved", len(legs) == 2, legs)
if len(legs) == 2:
    check("transfer: legs linked as TRANSFER", linked(legs[0], legs[1], "TRANSFER"), links)
    check("transfer: excluded from totals", all(r["effType"] == "TRANSFER" for r in legs), legs)

# B. reversal
rev = by_amount(499)
check("reversal: payment and credit saved", len(rev) == 2, rev)
if len(rev) == 2:
    check("reversal: linked", linked(rev[0], rev[1], "REVERSAL"), links)
    check("reversal: nets to zero (both excluded)", all(r["effType"] == "TRANSFER" for r in rev), rev)

# C. partial refund
order, refund = by_amount(1000), by_amount(300)
check("refund: order and refund saved", len(order) == 1 and len(refund) == 1, (order, refund))
if order and refund:
    check("refund: linked to order", linked(order[0], refund[0], "REFUND"), links)
    check("refund: reduces spend (negative expense)", refund[0]["effType"] in ("EXPENSE", "CREDIT") and Decimal(refund[0]["effAmount"]) == Decimal(-300), refund)

# D. IPO block
ipo = by_amount(15000)
check("ipo: block saved once", len(ipo) == 1, ipo)
if ipo:
    check("ipo: kind BLOCK", kind(ipo[0]) == "BLOCK", meta.get(ipo[0]["id"]))
    check("ipo: not spend", ipo[0]["effType"] == "TRANSFER", ipo)

# E. SIP vs loan EMI
sip, emi = by_amount(2500), by_amount(7777)
check("sip: saved", len(sip) == 1, sip)
if sip:
    check("sip: investment, not spend", sip[0]["effType"] == "INVESTMENT" or sip[0]["type"] == "INVESTMENT", sip)
check("emi: saved as expense", len(emi) == 1 and emi[0]["effType"] == "EXPENSE", emi)

# F. future notice
check("future debit reminder not saved", len(by_amount(4321)) == 0, by_amount(4321))

# Totals: spend = 250 (tea) + 1000 - 300 (refund) + 7777 (EMI) ; income 0 ; investment 2500
t = dump["totals"]
check("totals: spend", Decimal(t["spend"]) == Decimal(250 + 1000 - 300 + 7777), t)
check("totals: income", Decimal(t["income"]) == Decimal(0), t)
check("totals: investment", Decimal(t["investment"]) == Decimal(2500), t)

print(f"\n{len(failures)} failure(s); {len(rows)} rows, {len(links)} links, {len(dump['reviews'])} open review items")
sys.exit(1 if failures else 0)
