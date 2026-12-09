#!/usr/bin/env python3
"""Write an SMS backup XML (masked) into a rooted emulator's inbox in one go, keeping original dates.

  python3 -I tools/replay-sms.py masked.xml      (needs `adb root`; clears the emulator's SMS first)

Uses sqlite3 on the device (one round-trip) instead of one `content insert` per message.
"""
import os, subprocess, sys, tempfile
import xml.etree.ElementTree as ET

DB = "/data/data/com.android.providers.telephony/databases/mmssms.db"


def q(s):
    return "'" + s.replace("'", "''") + "'"


def main(path):
    root = ET.parse(path).getroot()
    lines = ["BEGIN;", "DELETE FROM sms;"]
    n = 0
    for s in root.iter("sms"):
        if s.get("type", "1") != "1":
            continue
        d = s.get("date", "0")
        lines.append(
            "INSERT INTO sms(address,date,date_sent,read,type,body,seen) VALUES(%s,%s,%s,1,1,%s,1);"
            % (q(s.get("address", "")), d, d, q(s.get("body", "")))
        )
        n += 1
    lines.append("COMMIT;")
    with tempfile.NamedTemporaryFile("w", suffix=".sql", delete=False, encoding="utf-8") as f:
        f.write("\n".join(lines))
        tmp = f.name
    subprocess.run(["adb", "push", tmp, "/data/local/tmp/replay.sql"], check=True, stdout=subprocess.DEVNULL)
    subprocess.run(["adb", "shell", f"sqlite3 {DB} < /data/local/tmp/replay.sql && rm /data/local/tmp/replay.sql"], check=True)
    os.unlink(tmp)
    out = subprocess.run(["adb", "shell", f"sqlite3 {DB} 'select count(*) from sms'"], capture_output=True, text=True).stdout.strip()
    print(f"inserted {n} messages; inbox now has {out}")


if __name__ == "__main__":
    main(sys.argv[1])
