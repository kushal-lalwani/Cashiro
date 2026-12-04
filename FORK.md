# Cashiro fork — money-flow correctness

Personal fork of [ritesh-kanwar/Cashiro](https://github.com/ritesh-kanwar/Cashiro) (AGPL-3.0, same licence here).
Adds transaction *kinds* so that transfers, credit-card bill payments, refunds, reversals, IPO blocks and SIPs
stop being counted as spending, plus reconciliation of account balances.

## Layout

| Where | What |
|---|---|
| `fork-core/` | Pure-JVM fork logic: `TxnKind`, pre-parsers, spend policy, matching engine, SMS audit CLI |
| `app/src/main/java/com/ritesh/cashiro/fork/` | Android side: fork database, Hilt module, screens, workers |
| `tools/sms-mask/` | Filters + masks an SMS backup locally (run by the owner; only masked output is shared) |
| `tools/check-upstream-diff.sh` | Patch-budget guard: modified upstream files must be in `tools/upstream-allowlist.txt` |

## Rules

1. Minimal diffs to upstream files; new logic lives in new files. `tools/check-upstream-diff.sh` enforces it.
2. Every automatic classification can be overridden by hand; manual decisions are never overwritten.
3. No new network calls.

## Upstream changes (and why)

| File | Change |
|---|---|
| `parser-core/.../BankParserFactory.kt` | `preParsers` hook consulted before built-in parsers; `getBuiltInParsers()` |
| `parser-core/.../ParsedTransaction.kt` | defaulted `kindHint` field set by fork pre-parsers |
| `parser-core/.../BankParser.kt`, `BaseIndianBankParser.kt` | investment keywords matched as whole words; NACH/ACH/ECS alone is not an investment (loan EMIs) |
| `parser-core/src/test/...` | upstream bug: 46 `runTestSuite`/`runFactoryTestSuite` calls inside plain `@Test` methods discarded their dynamic tests, so ~60% of parser cases never ran. They now go through `run*AndAssert`. |
| `settings.gradle.kts` | includes `:fork-core` |

## Known disabled upstream tests

| Test | Reason |
|---|---|
| `CBEBankParserTest` | stale merchant expectations; `TestCBEBankParser` covers the same cases and passes |

## Testing

```bash
. ~/Android/env.sh
./gradlew :parser-core:test :fork-core:test          # JVM, fast
./gradlew :fork-core:test -PfixturesDir=../cashiro-fixtures   # + real masked fixtures (private repo)
./gradlew :fork-core:audit -Pin=masked.xml           # audit a masked SMS export
python3 tools/sms-mask/mask_sms.py --self-test
tools/check-upstream-diff.sh
```

## Merging upstream

```bash
git fetch upstream && git merge upstream/main   # conflicts should only touch allow-listed files
tools/check-upstream-diff.sh && ./gradlew :parser-core:test :fork-core:test :app:testFdroidDebugUnitTest
```
