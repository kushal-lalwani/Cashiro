# Cashiro K — money-flow fork of Cashiro

Personal fork of [ritesh-kanwar/Cashiro](https://github.com/ritesh-kanwar/Cashiro) (AGPL-3.0, same licence here).
It makes the numbers right: transfers between your own accounts, credit-card bill payments, refunds, failed-payment
reversals, IPO blocks and SIPs stop being counted as spending, and account balances can be reconciled.

Installs as **Cashiro K** (`com.ritesh.cashiro.kushal`, fdroid flavor) next to upstream Cashiro.

## What it does

| Area | Behaviour |
|---|---|
| Transaction kinds | Every transaction has a kind: expense, income, transfer, refund, reversal, block/unblock, investment, adjustment. Only expense and income count in spend/income; refunds reduce spend in the original's category (in the month the refund arrives); investments have their own total. |
| Self-transfers | Debit in one own account + credit of the same amount in another within 30 min (24 h for NEFT/RTGS) are linked and excluded. Several candidates → "Needs attention". Reference numbers / own names break ties. |
| Credit cards | Card spends are expenses; paying the bill (direct, NEFT, CRED) is a transfer. Amount owed per card = spends − refunds − payments, with the bank debit, CRED confirmation and card "payment received" SMS counted as one payment. |
| Refunds & reversals | Reversals match by UPI reference, else same account + amount within 3 days, and net to zero. Refunds match by merchant within 60 days, partials accumulate. "Mark reversed/refunded" links now or marks pending; pending payments auto-link when the credit arrives, with a reminder after 5 days. |
| IPO tracker | ASBA / UPI-mandate block SMS create an application; unblock or allotment settles it. Blocked money lowers available balance but is never spend. Partial allotment = investment for the allotted part + release of the rest. A re-created mandate for the same IPO replaces the old block; registrar (KFintech) and SBI "revoked / unblocked" SMS release a block (matched by amount + name); "Your A/c has been debited towards <company>" is the allotment. Axis sends no release SMS for a non-allotment, so a block with no news after 10 days is treated as released ("I got shares" fixes it). Add / Mark unblocked / Mark allotted / Edit / Delete; reminder after 7 days. |
| SIPs | NACH/ACH SIP debits (BSE, ICCL, CAMS, KFintech, AMC…) are investments, grouped per mandate (UMRN) or fund; monthly debited-vs-expected, missed after day + 3. Loan EMIs over NACH stay expenses. |
| UPI / wallets | UPI Lite top-ups count as spend (switchable); Amazon Pay top-ups are a transfer to the wallet (switchable). Merchant aliases rename a UPI ID once for past and future transactions. |
| Reconciliation | Enter the real balance (or card statement total due); see the difference, suspects (duplicates, unmatched transfers, manual entries), accept an adjustment (not spend), lock, keep history. |
| Statement import | **Settings › Money flow › Import statement**: bank statements (Axis PDF/CSV, generic CSV/XLSX/HTML-XLS), credit-card PDFs (password-protected too; passwords can be remembered, Keystore-encrypted), Paytm and GPay UPI statements (several banks per file). Preview with per-line checkboxes and account choice. Rows already in the app from SMS are recognised (reference, account, date) and only enriched; re-importing a file adds nothing. Imported rows go through the same matching as SMS (card bill ↔ payment received, refunds/reversals by UPI reference, Groww/ICCL/MF payments = investment, redemptions and FD closures = transfers, transfers to your own name = self transfers, ATM = cash). Direction comes from the running balance (Axis CSV labels DR/CR the other way round). Bank closing balance updates the account; card statements offer Reconcile with the total due. Imported rows survive Full Resync. |
| Card cycle | **Money flow › Credit cards**: per card, the last bill (from an imported statement or the issuer's "statement generated" / "payment due" SMS), minimum due, due date, paid since the statement, still to pay, unbilled spends for the next bill, credit limit and estimated available limit. Reminders 3 days before, the day before and on the due date. |
| Cash | ATM withdrawals move money into upstream's Cash wallet and cash deposits (CDM / branch) move it out, as linked transfers (not spend / income). Add cash spends against the Cash wallet. Switch in Money-flow settings. |
| Splits | On an expense, **Split with friends** (your share, or ÷2…÷5) records what others owe. On a credit, **Someone paying me back** links it to that expense: it lowers the expense (a refund of it), it is not income. Likely paybacks are suggested in Needs attention, never linked on their own. |
| Couldn't read | Money SMS (and payment-app notifications) no parser understood are listed per sender. Mark the amount, in/out, kind, optional merchant and account on one: a rule is saved and reads it and every message worded the same way (now and in future). "Not a transaction" hides one or all like it. Rules are in backups. |
| Payment-app notifications | Off by default (Money-flow settings + notification access): Amazon Pay, Paytm, CRED, PhonePe and GPay notifications become transactions. Wallet-balance spends are booked on the app's wallet; a payment the bank also sends an SMS for is dropped as a duplicate, whichever arrives first. |
| Needs attention | One queue for every question the app can't answer alone, with a daily reminder notification. |
| Manual control | Every automatic decision can be overridden; manual decisions are never changed by matching, re-parsing or a Full Resync; "Unlink" is remembered. |
| Backups | Fork data travels inside upstream's backup zip (local and cloud). |

Where: **Settings › Money flow**, and **Money flow…** in any transaction's ⋯ menu.

## Installing on your phone

Use the **release** build for daily use: the debug build contains an exported test receiver that any app could call.

```bash
. ~/Android/env.sh
./gradlew :app:assembleFdroidRelease -Dorg.gradle.jvmargs="-Xmx4g -XX:MaxMetaspaceSize=1g"
adb install app/build/outputs/apk/fdroid/release/app-fdroid-release.apk
```

Signed with the personal key `~/Android/cashiro-k-release.jks` (passwords in the git-ignored `local.properties`).
**Back both up**: an update signed with a different key cannot install over the existing app.

## Upstream bugs fixed here

| Bug | Fix |
|---|---|
| Full Resync deleted every transaction and balance (manual entries, edits, deletions, manual accounts) | Deletes only SMS rows a rescan re-creates; keeps manual, edited, deleted, attached, lend/borrow-linked and fork-protected rows |
| ~60% of parser test cases never ran (dynamic tests discarded inside plain `@Test`) | 46 calls go through `run*AndAssert`; all 395 parser tests run |
| Investment detection matched substrings ("expense" → NSE, "each" → ACH) and treated every NACH debit (loan EMIs) as an investment | Whole-word matching; NACH/ACH/ECS alone is not an investment |
| SBI "has credit for transfer of Rs …" credits were parsed as expenses | Credit phrases checked before the "transfer" debit rule |
| "Will be debited" reminders saved as real transactions (some banks) | Fork rule marks them not-a-transaction |
| Backup import dropped the transaction `reference` (UPI ref) | Kept |
| Stale instrumented test asserted the old PennyWise package | Fixed |

## Layout

| Where | What |
|---|---|
| `fork-core/` | Pure JVM: `TxnKind`, pre-parsers, `SpendPolicy`, `MatchingEngine`, IPO/SIP trackers, `Reconciler`, SMS audit CLI |
| `app/src/main/java/com/ritesh/cashiro/fork/` | Android: `ForkDatabase` (own file `fork_ledger.db`), hooks, services, screens, daily worker |
| `app/src/debug/…/fork/debug/` | Debug-only test receiver (scan / dump / open screen / set kind) |
| `tools/sms-mask/mask_sms.py` | Filters + masks an SMS backup locally (stdlib only) |
| `tools/replay-sms.py` | Writes a (masked) SMS backup into a rooted emulator inbox for a full replay |
| `tools/e2e-sms.sh`, `tools/e2e_check.py` | Emulator end-to-end acceptance tests |
| `tools/check-upstream-diff.sh` | Patch budget: modified upstream files must be in `tools/upstream-allowlist.txt` |

The fork keeps its own database file so upstream's frequent schema migrations never collide with the fork's.
Fork rows reference upstream transactions by id **and** hash, and are re-bound by hash after a resync or restore.

## Android 16 / 17

compileSdk/targetSdk 36 (Android 16). Checked: edge-to-edge screens, predictive back (no `onBackPressed`), no exact
alarms (reminders are a periodic job, tolerant of Android 16 job quotas), all 64-bit native libraries 16 KB aligned
(zip and ELF). Matching windows tolerate late SMS (Android 17 delays OTP-bearing SMS for non-default apps).
targetSdk 37 is deliberately not used yet.

## Testing

```bash
. ~/Android/env.sh
./gradlew :parser-core:test :fork-core:test :app:testFdroidDebugUnitTest      # JVM
./gradlew :fork-core:test -PfixturesDir=../cashiro-fixtures                    # + real masked fixtures (private repo)
./gradlew :app:assembleFdroidDebug && tools/e2e-sms.sh                        # emulator acceptance tests
./gradlew :app:connectedFdroidDebugAndroidTest                                 # resync, password-PDF import (uninstalls the app after)
python3 tools/sms-mask/mask_sms.py --self-test
tools/check-upstream-diff.sh
```

Emulator notes for this machine: boot with `-gpu guest -feature -Vulkan` (host GPU emulation crashes) and inject SMS
through the content provider (`tools/e2e-sms.sh`), because console `sms send` needs the modem simulator, which fails
to resolve `::1` here.

## SMS audit (your real messages)

```bash
python3 tools/sms-mask/mask_sms.py sms-backup.xml masked.xml --review   # run yourself; check the review list
./gradlew :fork-core:audit -Pin=masked.xml -Pout=audit/                   # report + draft fixtures
```

Correct the `expect:` lines in `audit/draft.fixtures`, commit them to the private fixtures repo, and run the suite
with `-PfixturesDir`.

Replay a whole masked export on a rooted emulator (keeps original dates; one round-trip):

```bash
python3 -I tools/replay-sms.py masked.xml   # then trigger a scan (ForkDebugReceiver DEBUG_SCAN) and DEBUG_DUMP
```

Audit of the real export (2026-12): 1,958 money SMS from 210 senders; 1,067 read before the audit fixes, 1,422 after
(Paytm Payments Bank and wallet, Axis IPO mandates / TD / ATM, SBI UPI credits and IPO mandates, KFintech unblocks;
fund-house confirmations, failed attempts, promotions and collect requests ignored). The rest are merchant
notices, promotions and NSE "application received" messages, which are not transactions.

## Sharing a statement for parser tuning (masked)

```bash
read -rs PDF_PASSWORD; export PDF_PASSWORD        # only for password-protected PDFs; not saved anywhere
./gradlew :fork-core:statementMask -Pin=statement.pdf -Pout=statement-masked.txt [-Pnames="Other Name"]
```

Reads the file the same way the app does and writes masked text: holder name, address/header lines, other people's
names in transfers, emails, phones, PAN and IFSC branch removed; long numbers replaced by consistent fake digits that
keep the last 4. Dates, amounts, merchants and company names (e.g. an employer in a salary NEFT) are kept. It prints
the lines outside the transaction table so you can check them before sharing.

## Known limitations

- The reconciliation lock is shown in the fork screens; upstream's own edit screen does not block edits to locked rows.
- On-device AI chat summaries still use upstream totals.
- Refunds always reduce spend in the month they arrive (the totals queries filter by date before the fork sees rows).
- Statement import: binary .xls (old Excel) is not read; save it as .xlsx or CSV. Scanned (image) PDFs have no text.
- Amazon Pay / Paytm wallet spends are not in bank SMS: turn on payment-app notifications, or log them against the wallet.
- Card "amount owed" from SMS alone can be off (even negative) when the SMS history starts after the card's first bill
  or the issuer sends no SMS for some credits; import one card statement (or Reconcile) to anchor it. The card cycle
  view uses the statement, so it is not affected.
- Payment-app notification wording was written from common formats, not from real notifications yet; anything it
  can't read lands in "Couldn't read" where one tap-through teaches it.
- A taught rule matches the same wording only (numbers, amounts and the marked merchant may differ).
- Duplicate SMS of one transaction from two sender prefixes (e.g. AX- and JD-) are both saved (upstream hashes the sender); rare (7 in the real export).

## Merging upstream

```bash
git fetch upstream && git merge upstream/main     # conflicts should only touch allow-listed files
tools/check-upstream-diff.sh
./gradlew :parser-core:test :fork-core:test :app:testFdroidDebugUnitTest && tools/e2e-sms.sh
```

## Known disabled upstream tests

| Test | Reason |
|---|---|
| `CBEBankParserTest` | stale merchant expectations; `TestCBEBankParser` covers the same cases and passes |
