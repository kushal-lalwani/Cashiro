#!/usr/bin/env python3
"""
Filter and mask an SMS backup so it can be used as parser test data.

Run it yourself on the raw export; only the masked output should ever be shared.

  python3 tools/sms-mask/mask_sms.py sms-backup.xml masked.xml
  python3 tools/sms-mask/mask_sms.py sms-backup.xml masked.xml --review   # also prints tokens to eyeball

Input: "SMS Backup & Restore" XML (<smses><sms address=.. body=.. date=.. type=../></smses>)
       or a CSV with columns address/sender, body, date.
Output: the same XML shape, financial inbox messages only, masked:
  * OTP / verification messages and non-financial senders are dropped
  * account / card / long numbers keep only their last 4 digits (amounts are kept)
  * UPI IDs, person names after to/from/by, and reference numbers are replaced by
    deterministic pseudonyms (same input -> same pseudonym, so transfer legs still match)
  * phone numbers and e-mail addresses are removed
The pseudonym key is stored next to the output as .mask-key (keep it private; never commit it).

Standard library only. Self-test: python3 tools/sms-mask/mask_sms.py --self-test
"""
import argparse
import csv
import hashlib
import hmac
import os
import re
import secrets
import sys
import xml.etree.ElementTree as ET
from collections import Counter

DLT_SENDER = re.compile(r"^(?:[A-Z]{2}-)?[A-Z0-9]{5,9}(?:-[A-Z])?$")
MONEY = re.compile(r"(?i)(?:rs\.?|inr|₹)\s*[0-9]")
TXN_WORDS = re.compile(
    r"(?i)\b(debit(?:ed)?|credit(?:ed)?|spent|paid|received|withdrawn|deposited|transferred|refund(?:ed)?|"
    r"revers(?:ed|al)|blocked|unblocked|mandate|nach|sip|emi|payment|txn|transaction|a/c|acct|card)\b"
)
OTP = re.compile(r"(?i)\b(otp|one[\s-]*time[\s-]*password|verification code|passcode|do not share)\b")
PROMO_SENDER_SUFFIX = re.compile(r"-P$")

AMOUNT = re.compile(r"(?i)(?:rs\.?|inr|₹|amt|amount)\s*:?\s*[0-9][0-9,]*(?:\.[0-9]{1,2})?")
EMAIL = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}")
VPA = re.compile(r"\b([A-Za-z0-9._-]{2,})@([A-Za-z][A-Za-z0-9]{1,15})\b(?!\.)")
PHONE = re.compile(r"(?i)((?:call|contact|whatsapp|mobile|mob|phone|ph|sms\b[^0-9]{0,24}?\bto|or)\s*:?\s*)(?:\+?91[\s-]?)?[6-9][0-9]{9}(?![0-9])")
REF = re.compile(r"(?i)\b(utr|rrn|ref(?:erence)?(?:\s*no\.?)?|upi(?:\s*ref)?|imps(?:\s*ref)?|neft|txn\s*id|transaction\s*id)\s*[:.#-]?\s*([0-9]{8,22})\b")
LONG_DIGITS = re.compile(r"(?<![0-9.,])([Xx*]*)([0-9]{5,20})(?![0-9])")
UPI_INFO_NAME = re.compile(r"(?i)\b(UPI|IMPS|NEFT|RTGS)/(?:[A-Z0-9]+/){0,3}([A-Z][A-Za-z .]{2,40}?)(?=/|$|\s{2})")
PERSON_AFTER = re.compile(
    r"(?<![A-Za-z])((?i:to|from|by|favouring|beneficiary|sender|paid to|received from|transfer to|transfer from))\s+"
    r"((?:[A-Z][A-Za-z.']+\s?){1,4})"
)
NAME_STOP = {"on", "at", "ref", "avl", "info", "not", "via", "using", "upi", "imps", "neft", "rtgs", "dt", "date",
             "a/c", "ac", "acct", "for", "is", "has", "was", "and", "or", "the", "of", "in", "with", "bal", "balance"}
MERCHANTISH = re.compile(
    r"(?i)\b(ltd|limited|pvt|private|llp|inc|bank|store|stores|mart|services|technologies|tech|retail|foods?|"
    r"restaurant|cafe|hotel|pay|payments|wallet|card|credit|a/c|account|vpa|upi|imps|neft|rtgs|amazon|flipkart|"
    r"swiggy|zomato|google|paytm|phonepe|cred|irctc|uber|ola|airtel|jio|vodafone|bse|nse|sip|mutual|fund|amc|"
    r"finance|insurance|your|the|you|self|merchant|india)\b"
)


class Masker:
    def __init__(self, key: bytes):
        self.key = key
        self.review = Counter()

    def _pseudo(self, kind: str, value: str, digits: int = 0, length: int = 6) -> str:
        mac = hmac.new(self.key, f"{kind}:{value.lower()}".encode(), hashlib.sha256).hexdigest()
        if digits:
            n = int(mac, 16)
            return str(n)[-digits:].rjust(digits, "0")
        return mac[:length]

    def mask(self, body: str) -> str:
        # Protect amounts first so digit masking never touches them.
        amounts = {}

        def keep_amount(m):
            token = f"\u0000A{len(amounts)}\u0000"
            amounts[token] = m.group(0)
            return token

        s = AMOUNT.sub(keep_amount, body)
        s = EMAIL.sub("user@example.com", s)
        s = VPA.sub(lambda m: f"vpa{self._pseudo('vpa', m.group(1))}@{m.group(2)}", s)
        def keep_ref(m):
            token = f"\u0000A{len(amounts)}\u0000"
            amounts[token] = f"{m.group(1)} {self._pseudo('ref', m.group(2), digits=len(m.group(2)))}"
            return token

        s = REF.sub(keep_ref, s)
        s = PHONE.sub(lambda m: m.group(1) + "XXXXXXXXXX", s)

        def mask_long(m):
            prefix, digits = m.group(1), m.group(2)
            return "X" * (len(prefix) + len(digits) - 4) + digits[-4:]

        s = LONG_DIGITS.sub(mask_long, s)

        def mask_upi_name(m):
            name = m.group(2).strip()
            if MERCHANTISH.search(name):
                self.review[f"kept(upi-info): {name}"] += 1
                return m.group(0)
            return m.group(0).replace(name, f"PERSON{self._pseudo('name', name)}")

        s = UPI_INFO_NAME.sub(mask_upi_name, s)

        def mask_person(m):
            words = m.group(2).split()
            while words and words[-1].lower().strip(".") in NAME_STOP:
                words.pop()
            if all(re.fullmatch(r"[Xx*]+", w) for w in words):  # already-masked digits, not a name
                return m.group(0)
            if not words:
                return m.group(0)
            name = " ".join(words)
            tail = m.group(2)[m.group(2).find(name) + len(name):]
            if MERCHANTISH.search(name) or name.isupper() and len(name.split()) == 1 and len(name) <= 3:
                self.review[f"kept(after '{m.group(1)}'): {name}"] += 1
                return m.group(0)
            self.review[f"masked: {name}"] += 1
            return f"{m.group(1)} PERSON{self._pseudo('name', name)}{tail if tail.strip() else ' '}"

        s = PERSON_AFTER.sub(mask_person, s)
        for token, original in amounts.items():
            s = s.replace(token, original)
        return re.sub(r"[ \t]{2,}", " ", s).strip()


def is_financial(sender: str, body: str) -> bool:
    s = (sender or "").strip().upper()
    if not s or PROMO_SENDER_SUFFIX.search(s):
        return False
    if not DLT_SENDER.match(s):  # plain phone numbers are personal messages
        return False
    if OTP.search(body):
        return False
    return bool(MONEY.search(body) and TXN_WORDS.search(body))


def read_messages(path: str):
    if path.lower().endswith(".csv"):
        with open(path, newline="", encoding="utf-8") as fh:
            for row in csv.DictReader(fh):
                lower = {k.lower(): v for k, v in row.items()}
                yield {
                    "address": lower.get("address") or lower.get("sender") or "",
                    "body": lower.get("body") or lower.get("message") or "",
                    "date": lower.get("date") or "0",
                    "type": lower.get("type") or "1",
                }
        return
    for _, el in ET.iterparse(path, events=("end",)):
        if el.tag == "sms":
            yield dict(el.attrib)
            el.clear()
        elif el.tag == "mms":
            el.clear()  # MMS parts carry base64 media; drop them so big backups don't fill RAM


def load_key(out_path: str) -> bytes:
    key_path = os.path.join(os.path.dirname(os.path.abspath(out_path)), ".mask-key")
    if os.path.exists(key_path):
        return open(key_path, "rb").read()
    key = secrets.token_bytes(32)
    with open(key_path, "wb") as fh:
        fh.write(key)
    os.chmod(key_path, 0o600)
    return key


def run(src: str, dst: str, review: bool) -> int:
    masker = Masker(load_key(dst))
    root = ET.Element("smses")
    kept = Counter()
    dropped = Counter()
    for msg in read_messages(src):
        if str(msg.get("type", "1")) != "1":
            dropped["not inbox"] += 1
            continue
        sender, body = msg.get("address", ""), msg.get("body", "")
        if not is_financial(sender, body):
            dropped["not financial / OTP / personal"] += 1
            continue
        ET.SubElement(root, "sms", {
            "protocol": "0",
            "address": sender.strip().upper(),
            "date": str(msg.get("date", "0")),
            "type": "1",
            "body": masker.mask(body),
        })
        kept[sender.strip().upper()] += 1
    root.set("count", str(sum(kept.values())))
    ET.ElementTree(root).write(dst, encoding="utf-8", xml_declaration=True)

    print(f"kept {sum(kept.values())} messages from {len(kept)} senders -> {dst}")
    for reason, n in dropped.most_common():
        print(f"  dropped {n}: {reason}")
    for sender, n in kept.most_common():
        print(f"  {sender:<14} {n}")
    if review:
        print("\nName handling (check nothing personal was kept):")
        for token, n in masker.review.most_common():
            print(f"  {n:>4}  {token}")
    return 0


def self_test() -> int:
    m = Masker(b"k" * 32)
    cases = {
        "Sent Rs.250.00 From HDFC Bank A/C *1234 To ASHA KUMAR On 01/11/26 Ref 612345678901 Not You? Call 18002586161":
            ["Rs.250.00", "*1234", "PERSON", "Ref "],
        "Rs.1,50,000.00 credited to A/c XXXXXX987654 from VPA jane.doe@okaxis (UPI 612345678902)":
            ["Rs.1,50,000.00", "XXXXXXXX7654", "@okaxis", "vpa"],
        "Call 9876543210 or mail someone@gmail.com": ["XXXXXXXXXX", "user@example.com"],
        "Not You? SMS BLOCK UPI to 7308080808": ["SMS BLOCK UPI to XXXXXXXXXX"],
        "INR 2000.00 debited from A/c no. XX589034 on AMAZON PAY INDIA": ["INR 2000.00", "XXXX9034", "AMAZON"],
        "debited Rs 200 from A/c XX9876543210": ["Rs 200", "XXXXXXXX3210"],
    }
    ok = True
    for raw, must in cases.items():
        out = m.mask(raw)
        missing = [t for t in must if t not in out]
        leaked = [t for t in ("ASHA KUMAR", "jane.doe", "9876543210", "someone@gmail", "987654", "612345678901") if t in out]
        if missing or leaked:
            ok = False
            print(f"FAIL\n  in : {raw}\n  out: {out}\n  missing={missing} leaked={leaked}")
    # Same reference masks the same way (transfer legs must still match).
    a = m.mask("Ref 612345678901 debited Rs 10")
    b = m.mask("credited Rs 10 Ref 612345678901")
    if a.split()[1] != b.split()[-1]:
        ok = False
        print(f"FAIL ref pseudonym not stable: {a} | {b}")
    for sender, body, expect in [
        ("AX-HDFCBK-S", "Rs.500 debited from A/c XX1234", True),
        ("AX-HDFCBK-S", "123456 is your OTP for Rs.500 txn. Do not share", False),
        ("+919876543210", "Send Rs 500 for dinner", False),
        ("AX-OFFERS-P", "Get Rs 500 cashback on card", False),
    ]:
        if is_financial(sender, body) != expect:
            ok = False
            print(f"FAIL filter {sender}: {body} expected {expect}")
    print("self-test", "passed" if ok else "FAILED")
    return 0 if ok else 1


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("src", nargs="?")
    ap.add_argument("dst", nargs="?")
    ap.add_argument("--review", action="store_true", help="print kept/masked name tokens for manual review")
    ap.add_argument("--self-test", action="store_true")
    a = ap.parse_args()
    if a.self_test:
        sys.exit(self_test())
    if not a.src or not a.dst:
        ap.error("src and dst are required")
    sys.exit(run(a.src, a.dst, a.review))
