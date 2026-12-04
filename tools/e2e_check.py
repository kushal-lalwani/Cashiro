#!/usr/bin/env python3
"""Checks an e2e fork dump (from tools/e2e-sms.sh) against the spec's acceptance tests."""
import json
import sys
from decimal import Decimal

dump = json.load(open(sys.argv[1]))
after_resync = "--after-resync" in sys.argv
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
ipo = [r for r in by_amount(15000) if not r["manual"]]
check("ipo: block saved once", len(ipo) == 1, ipo)  # the synthetic release has the same amount but is filtered below
if ipo:
    check("ipo: kind BLOCK", kind(ipo[0]) == "BLOCK", meta.get(ipo[0]["id"]))
    check("ipo: not spend", ipo[0]["effType"] == "TRANSFER", ipo)

# D2. partial allotment: investment for the allotted part, release of the rest
allot = by_amount(14200)
check("ipo: allotment debit saved as investment", len(allot) == 1 and allot[0]["effType"] == "INVESTMENT", allot)
ipos = dump.get("ipos", [])
check("ipo: application partially allotted", len(ipos) == 1 and ipos[0]["status"] == "PARTIALLY_ALLOTTED"
      and Decimal(ipos[0]["allotted"]) == 14200, ipos)
release = [r for r in rows if r["merchant"].startswith("IPO release")]
check("ipo: block released (synthetic unblock, not income)", len(release) == 1 and release[0]["effType"] == "TRANSFER", release)

# E. SIP vs loan EMI
sip, emi = by_amount(2500), by_amount(7777)
check("sip: saved", len(sip) == 1, sip)
if sip:
    check("sip: investment, not spend", sip[0]["effType"] == "INVESTMENT" or sip[0]["type"] == "INVESTMENT", sip)
check("emi: saved as expense", len(emi) == 1 and emi[0]["effType"] == "EXPENSE", emi)

# F. future notice
check("future debit reminder not saved", len(by_amount(4321)) == 0, by_amount(4321))

# H. card bill via CRED: spend once, card owed back to zero
card = by_amount(1500)
check("card: swipe, bank debit and CRED confirmation saved", len(card) == 3, card)
owed = dump.get("cardsOwed", {})
axis = {k: v for k, v in owed.items() if k.lower().startswith("axis")}
check("card: amount owed is zero after payment", len(axis) == 1 and Decimal(list(axis.values())[0]) == 0, owed)
check("card: bill payment not counted as spend", sum(1 for r in card if r["effType"] in ("EXPENSE", "CREDIT")) == 1, card)

# G. manual override after full resync
tea = by_amount(250)
if after_resync:
    check("resync: manually re-classified row survived", len(tea) == 1, tea)
    if tea:
        m = meta.get(tea[0]["id"], {})
        check("resync: manual kind kept (TRANSFER, MANUAL)", m.get("kind") == "TRANSFER" and m.get("source") == "MANUAL", m)

# Totals: spend = 250 (tea) + 1000 - 300 (refund) + 7777 (EMI) + 1500 (card swipe); after resync tea is a transfer
t = dump["totals"]
expected_spend = (0 if after_resync else 250) + 1000 - 300 + 7777 + 1500
check("totals: spend", Decimal(t["spend"]) == Decimal(expected_spend), t)
check("totals: income", Decimal(t["income"]) == Decimal(0), t)
check("totals: investment", Decimal(t["investment"]) == Decimal(2500 + 14200), t)

print(f"\n{len(failures)} failure(s); {len(rows)} rows, {len(links)} links, {len(dump['reviews'])} open review items")
sys.exit(1 if failures else 0)
