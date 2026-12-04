#!/usr/bin/env bash
# End-to-end test on an emulator (google_apis image; needs `adb root`):
#   1. fresh install state, SMS permissions granted
#   2. scenario SMS written into the inbox (content provider; works without the emulator modem)
#   3. inbox scan triggered through the debug-only ForkDebugReceiver
#   4. dump pulled and checked against the spec's acceptance tests (tools/e2e_check.py)
#
#   tools/e2e-sms.sh [apk]      (default: app/build/outputs/apk/fdroid/debug/app-fdroid-debug.apk)
#   E2E_INGEST=direct tools/e2e-sms.sh   feed SMS through the receiver's processing path instead of the inbox
#                                        (Android 17 hides provider-inserted SMS from other apps); skips the resync phase
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
PKG=com.ritesh.cashiro.kushal
RECV="$PKG/com.ritesh.cashiro.fork.debug.ForkDebugReceiver"
APK="${1:-app/build/outputs/apk/fdroid/debug/app-fdroid-debug.apk}"
OUT="${E2E_OUT:-build/e2e}"
mkdir -p "$OUT"

adb wait-for-device
adb root >/dev/null 2>&1 || true
adb wait-for-device
adb install -r -t "$APK" >/dev/null
adb shell pm clear "$PKG" >/dev/null
for p in READ_SMS RECEIVE_SMS POST_NOTIFICATIONS; do adb shell pm grant "$PKG" "android.permission.$p" || true; done

# Wipe previous scenario SMS from the emulator inbox.
adb shell content delete --uri content://sms >/dev/null 2>&1 || true

now_ms=$(( $(date +%s) * 1000 ))
# sms <minutes-ago> <sender> <body>   (bodies must not contain single quotes)
MODE="${E2E_INGEST:-inbox}"
sms() {
  local ts=$(( now_ms - $1 * 60 * 1000 ))
  if [ "$MODE" = direct ]; then
    adb shell "am broadcast -n $RECV -a com.ritesh.cashiro.fork.DEBUG_INGEST --es sender $2 --es body '$3' --el ts $ts" >/dev/null
    sleep 1
    return
  fi
  local body="${3//:/\\:}"   # the content tool splits bindings on ':'
  adb shell "content insert --uri content://sms/inbox --bind address:s:$2 --bind body:s:'$body' --bind date:l:$ts --bind date_sent:l:$ts --bind read:i:1 --bind type:i:1" >/dev/null
}
DAY=$((24 * 60))

# --- scenarios (amounts are unique per scenario so the checker can find rows) ---
# A. self-transfer HDFC -> SBI, 4 minutes apart
sms $((2*DAY+10)) AX-HDFCBK-S "Sent Rs.5000.00 From HDFC Bank A/C *1234 To SELF On $(date -d '-2 day' +%d/%m/%y) Ref 612300000001 Not You? Call 18002586161/SMS BLOCK UPI to 7308080808"
sms $((2*DAY+6))  VM-SBIBNK-S "Your A/C XXXXX314567 has credit for transfer of Rs 5,000.00 on $(date -d '-2 day' +%d/%m/%y). Avl Bal Rs 1,05,000.00.-SBI"
# B. failed UPI + reversal (same reference)
sms $((DAY+120)) AX-HDFCBK-S "Sent Rs.499.00 From HDFC Bank A/C *1234 To SHOPKART On $(date -d '-1 day' +%d/%m/%y) Ref 612300000002 Not You? Call 18002586161/SMS BLOCK UPI to 7308080808"
sms $((DAY+60))  AX-HDFCBK-S "Rs.499.00 reversed and credited to HDFC Bank A/c XX1234 on $(date -d '-1 day' +%d-%m-%y) for UPI txn Ref 612300000002"
# C. purchase then partial refund (merchant match)
sms $((5*DAY)) AX-HDFCBK-S "Sent Rs.1000.00 From HDFC Bank A/C *1234 To AMAZON SELLER On $(date -d '-5 day' +%d/%m/%y) Ref 612300000003 Not You? Call 18002586161/SMS BLOCK UPI to 7308080808"
sms $((DAY+30)) AX-HDFCBK-S "Rs.300.00 credited to HDFC Bank A/c XX1234 on $(date -d '-1 day' +%d-%m-%y) from VPA amazon.refunds@okaxis (UPI 612300000004) refund of order"
# D. IPO block (not spend)
sms $((3*DAY)) VM-SBIBNK-S "Rs 15,000.00 has been blocked in your A/C XXXXX314567 against UPI mandate for ACME TECH IPO application. -SBI"
# D2. partial allotment of that IPO (bank debits 14,200 and sends no release SMS)
sms $((2*DAY+300)) VM-SBIBNK-S "Rs 14,200.00 debited from your A/C XXXXX314567 towards ACME TECH IPO allotment. Avl Bal Rs 90,000.00.-SBI"
# E. SIP via NACH (investment) and loan EMI via NACH (expense)
sms $((4*DAY)) VM-SBIBNK-S "Your A/C XXXXX314567 has a debit by NACH of Rs 2,500.00 on $(date -d '-4 day' +%d/%m/%y) towards BSE LTD SIP. Avl Bal Rs 1,02,500.00.-SBI"
sms $((4*DAY-60)) VM-SBIBNK-S "Your A/C XXXXX314567 has a debit by NACH of Rs 7,777.00 on $(date -d '-4 day' +%d/%m/%y) towards ACME FINANCE LTD loan EMI. Avl Bal Rs 94,723.00.-SBI"
# F. future-debit reminder (must not be saved)
sms $((DAY)) VM-SBIBNK-S "Rs 4,321.00 will be debited from your A/C XXXXX314567 on $(date -d '+3 day' +%d/%m/%y) towards BSE LTD SIP mandate."
# H. card swipe then bill paid via CRED (bank debit + CRED confirmation)
sms $((6*DAY)) AX-AXISBK-S "Spent INR 1500.00 Axis Bank Card no. XX4321 $(date -d '-6 day' +%d-%m-%y) 18:10:11 IST FLIPKART Avl Lmt INR 98500.00 Not you? SMS BLOCK 4321 to 919951860002"
sms $((3*DAY+30)) AX-ICICIB-S "ICICI Bank Acct XX123 debited for Rs 1500.00 on $(date -d '-3 day' +%d-%b-%y); CRED Club credited. UPI:612300000006. Call 18002662 for dispute. SMS BLOCK 123 to 9215676766."
sms $((3*DAY+29)) JD-CREDIN-S "Payment of Rs.1500 has been successfully credited towards your Axis Bank Credit Card. Your payment was settled in 3 seconds - CRED"
# G. plain spend
sms 90 AX-HDFCBK-S "Sent Rs.250.00 From HDFC Bank A/C *1234 To TEA STALL On $(date +%d/%m/%y) Ref 612300000005 Not You? Call 18002586161/SMS BLOCK UPI to 7308080808"

echo "inbox: $(adb shell content query --uri content://sms/inbox --projection _id | grep -c Row) messages"

scan() {
  adb logcat -c
  adb shell am broadcast -n "$RECV" -a com.ritesh.cashiro.fork.DEBUG_SCAN --ez force "$1" >/dev/null
  for i in $(seq 1 90); do
    adb logcat -d | grep -q "SMS parsing completed" && break
    sleep 2
  done
  sleep 4
}
dump() {
  adb shell rm -f "/data/data/$PKG/files/fork-dump.json" || true
  adb shell am broadcast -n "$RECV" -a com.ritesh.cashiro.fork.DEBUG_DUMP >/dev/null
  for i in $(seq 1 30); do
    adb shell "test -s /data/data/$PKG/files/fork-dump.json" && break
    sleep 1
  done
  adb shell cat "/data/data/$PKG/files/fork-dump.json" > "$1"
}

# Start the app once (initialises Hilt/WorkManager), then scan.
if [ "$MODE" = direct ]; then
  sleep 3
  adb shell am broadcast -n "$RECV" -a com.ritesh.cashiro.fork.DEBUG_SCAN_DONE >/dev/null
  sleep 4
else
  adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1
  sleep 5
  scan false
fi
dump "$OUT/fork-dump.json"
python3 -I tools/e2e_check.py "$OUT/fork-dump.json"

[ "$MODE" = direct ] && exit 0

# Phase 2: a manual override, then a FULL resync; the override (and the row) must survive.
tea_id=$(python3 -I -c "import json,sys;d=json.load(open(sys.argv[1]));print([r['id'] for r in d['rows'] if r['amount']=='250.00'][0])" "$OUT/fork-dump.json")
adb shell am broadcast -n "$RECV" -a com.ritesh.cashiro.fork.DEBUG_KIND --el id "$tea_id" --es kind TRANSFER >/dev/null
sleep 2
scan true
dump "$OUT/fork-dump-resync.json"
python3 -I tools/e2e_check.py "$OUT/fork-dump-resync.json" --after-resync
