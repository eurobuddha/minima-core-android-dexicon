#!/usr/bin/env bash
# Re-vendor the AtomiX Android TAKER engine (the DOORS: USDT <-> MxUSD / MINIMA via HTLCs on both chains) VERBATIM from
# ../atomix into app/src/main/java, under AtomiX's own packages (com.eurobuddha.atomix.*, com.eurobuddha.comms.*,
# com.eurobuddha.minimaapi.ethereum). Each copy gets ONE header line naming its source and the AtomiX version; the rest
# of the file is AtomiX's bytes. `--check` fails on any drift (run it before every commit that touches app/src).
#
# NOT vendored — Dexicon-owned shims, because Dexicon has its own transport and host:
#   com/eurobuddha/comms/NodeApi.java      adapter onto com.eurobuddha.dexicon.NodeApi (one IPC queue, one pairing)
#   com/eurobuddha/atomix/MainActivity.java  host flag only (SWEEP_ACTIVE) that SwapEngine reads — not an Activity
#   com/eurobuddha/atomix/Design.java        the three palette colours the vendored MarketChartView draws with
#   com/eurobuddha/atomix/DoorBuySweep.java  public face of the vendored (package-private) BuySweep for dexicon.doors.DoorHost
#   com/eurobuddha/atomix/swap/PoolBuyJob.java, SharedPoolJournal.java  only unfinished() (always empty): the vendored
#                                            Handover names AtomiX's own pool trades (0.2.58+), which only AtomiX's
#                                            MainActivity starts and Dexicon never runs; vendoring them pulls in AtomiX's
#                                            whole pool and account stack (about 5,000 lines) for nothing.
# The Ethereum RPC endpoint list therefore lives ONLY in the vendored EthRpc.java / EthNet.java — AtomiX's bytes —
# so Dexicon is never a fifth divergent copy (see CLAUDE.md).
set -euo pipefail
cd "$(dirname "$0")/.."
SRC=../atomix/app/src/main/java
DST=app/src/main/java
FILES="com/eurobuddha/atomix/TradingContext.java com/eurobuddha/atomix/SwapLog.java com/eurobuddha/atomix/IdentityWatch.java
com/eurobuddha/atomix/swap/MinimaHtlc.java com/eurobuddha/atomix/swap/Order.java com/eurobuddha/atomix/swap/SwapDb.java
com/eurobuddha/atomix/swap/SwapEngine.java com/eurobuddha/atomix/swap/SwapOrderBook.java com/eurobuddha/atomix/swap/SwapTake.java
com/eurobuddha/atomix/swap/PublishGate.java com/eurobuddha/atomix/swap/MarketCollector.java com/eurobuddha/atomix/swap/OtcDb.java
com/eurobuddha/atomix/swap/OtcController.java com/eurobuddha/atomix/swap/OtcOffer.java com/eurobuddha/atomix/swap/OtcMessage.java
com/eurobuddha/atomix/eth/EthHtlc.java com/eurobuddha/atomix/eth/EthNet.java com/eurobuddha/atomix/eth/EthRpc.java
com/eurobuddha/atomix/eth/EthSend.java com/eurobuddha/atomix/eth/EthTx.java com/eurobuddha/atomix/eth/EthWallet.java
com/eurobuddha/atomix/eth/PendingTokenDebits.java com/eurobuddha/minimaapi/ethereum/EthereumTransactions.java
com/eurobuddha/comms/CommsIdentity.java com/eurobuddha/comms/CommsTransport.java com/eurobuddha/comms/CommsScanner.java
com/eurobuddha/comms/CryptoProvider.java com/eurobuddha/comms/LocalEcCryptoProvider.java com/eurobuddha/comms/Hex.java
com/eurobuddha/comms/Hkdf.java com/eurobuddha/comms/Sodium.java com/eurobuddha/comms/Opened.java com/eurobuddha/comms/WriteSafety.java
com/eurobuddha/comms/SignGate.java com/eurobuddha/comms/QrUtil.java com/eurobuddha/atomix/MarketChartView.java
com/eurobuddha/atomix/Handover.java com/eurobuddha/atomix/CcyRing.java com/eurobuddha/atomix/MarketDraft.java
com/eurobuddha/atomix/swap/PriceOracle.java com/eurobuddha/atomix/swap/OtcBook.java com/eurobuddha/atomix/swap/SwapVisibility.java
com/eurobuddha/atomix/BuySweep.java com/eurobuddha/atomix/swap/OrderHistory.java
com/eurobuddha/atomix/swap/PoolReview.java com/eurobuddha/atomix/swap/PoolCurve.java
com/eurobuddha/atomix/swap/PoolAgreement.java com/eurobuddha/atomix/swap/PoolQuoteMail.java"
# AtomiX's own JVM tests for those classes, ported with them (same header rule). Tests of classes NOT vendored
# (the AtomiX NodeApi/publish queue, the wallet journal UI) are left out, and so is HandoverTest: since AtomiX 0.1.90 it
# drives AtomiX's own MainActivity (restoreMarket), which Dexicon replaces with a host-flag shim. AtomiX runs it. So do
# KeepAliveCadenceTest and SweepSummaryTest (AtomiX 0.2.51/0.2.53: MainActivity.REPUBLISH_INTERVAL_MS / sweepSummary);
# their Dexicon twins are DoorHost.REPUBLISH_INTERVAL_MS / DoorHost.sweepSummary (DoorHostSweepTest). ReviewSweepTextTest
# (AtomiX 0.2.73 review: MainActivity.SWEEP_POLICY_TEXT) likewise; its Dexicon twin is DoorsTab.SWEEP_POLICY_TEXT.
# Re-review of AtomiX 0.2.73: comms/TxnLine (one txn* command at a time, on AtomiX's own NodeApi) is not vendored — every
# Dexicon node command already goes through ONE process-wide serial IPC queue (dexicon.NodeApi IPC_QUEUE), and with the
# Trading Account the txn* verbs never reach the node's TxnDB. TxnLineTest and BookScansTest (MainActivity's new-scan
# rule) stay in AtomiX; the Dexicon twin of the latter is DoorHost.withNewBook.
# Third review of AtomiX 0.2.73 (F8: a timed-out txn* command holds TxnLine until the node answers) changes AtomiX's own
# NodeApi and TxnLine only; ReviewRevealMarkerWriteTest and ReviewGasShareLifeTest are vendored with the engine.
TESTS="com/eurobuddha/atomix/AtomixKeyBoundaryTest.java com/eurobuddha/atomix/eth/EthAuthorizationTest.java com/eurobuddha/atomix/eth/EthContractReplyTest.java com/eurobuddha/atomix/eth/EthEncodingTest.java com/eurobuddha/atomix/eth/EthEventReplyTest.java com/eurobuddha/atomix/eth/EthNonceTest.java com/eurobuddha/atomix/eth/EthSendTest.java com/eurobuddha/atomix/eth/JournalFixture.java com/eurobuddha/atomix/eth/PendingTokenDebitsTest.java com/eurobuddha/atomix/eth/ReviewedEthSendTest.java com/eurobuddha/atomix/IdentityWatchTest.java com/eurobuddha/atomix/swap/AmountGrainTest.java com/eurobuddha/atomix/swap/BidBackingTest.java com/eurobuddha/atomix/swap/ClaimDeepDiscoveryTest.java com/eurobuddha/atomix/swap/CoinCountGuardTest.java com/eurobuddha/atomix/swap/ConsolidateGateTest.java com/eurobuddha/atomix/swap/CpLockDeclineTest.java com/eurobuddha/atomix/swap/EthereumCounterRetryTest.java com/eurobuddha/atomix/swap/EthResponderContextTest.java com/eurobuddha/atomix/swap/GasPromptTest.java com/eurobuddha/atomix/swap/GateTest.java com/eurobuddha/atomix/swap/HtlcTxnConstructionTest.java com/eurobuddha/atomix/swap/IdentityBlockTest.java com/eurobuddha/atomix/swap/IdentityGuardTest.java com/eurobuddha/atomix/swap/InspectionStatusTest.java com/eurobuddha/atomix/swap/LadderCoinsBalanceTest.java com/eurobuddha/atomix/swap/MinimaReceiptTest.java com/eurobuddha/atomix/swap/MismatchPoisonTest.java com/eurobuddha/atomix/swap/OrderBackingTest.java com/eurobuddha/atomix/swap/OrderBookTest.java com/eurobuddha/atomix/swap/OrderBookTombstoneTest.java com/eurobuddha/atomix/swap/OrderMarketContextTest.java com/eurobuddha/atomix/swap/OrderPublicationContextTest.java com/eurobuddha/atomix/swap/OtcAmountsTest.java com/eurobuddha/atomix/swap/OtcConsentTest.java com/eurobuddha/atomix/swap/OtcCurrencyGuardTest.java com/eurobuddha/atomix/swap/OtcFirstLegTest.java com/eurobuddha/atomix/swap/RefundRetryTest.java com/eurobuddha/atomix/swap/ResponderContextTest.java com/eurobuddha/atomix/swap/RoutingOrderTest.java com/eurobuddha/atomix/swap/SwapOrderBookTest.java com/eurobuddha/atomix/swap/SwapPersistenceTest.java com/eurobuddha/atomix/swap/SwapStatusVisibilityTest.java com/eurobuddha/atomix/swap/TimelockSafetyTest.java com/eurobuddha/atomix/swap/TombstoneTest.java com/eurobuddha/atomix/swap/WalletKeeperTest.java com/eurobuddha/atomix/TradingContextTest.java com/eurobuddha/comms/CommsScannerTest.java com/eurobuddha/comms/CommsSwapFlowTest.java com/eurobuddha/comms/HexTest.java com/eurobuddha/comms/HkdfTest.java com/eurobuddha/comms/InteropVectorsTest.java com/eurobuddha/comms/SignGateTest.java com/eurobuddha/comms/WriteAcknowledgementTest.java com/eurobuddha/comms/WriteSafetyTest.java com/eurobuddha/minimaapi/ethereum/EthereumFundingSnapshotTest.java com/eurobuddha/minimaapi/ethereum/EthereumTransactionsTest.java com/eurobuddha/atomix/MarketDraftTest.java com/eurobuddha/atomix/swap/SwapVisibilityTest.java com/eurobuddha/atomix/swap/PriceModelGuardTest.java com/eurobuddha/atomix/swap/PegLevelsTest.java com/eurobuddha/atomix/swap/Htlc13Test.java com/eurobuddha/atomix/swap/ReceiverAddressPortTest.java com/eurobuddha/atomix/BuySweepTest.java com/eurobuddha/atomix/swap/NeverLockedSellTest.java com/eurobuddha/atomix/swap/ParallelSellSweepTest.java com/eurobuddha/atomix/swap/SweepFixTest.java com/eurobuddha/atomix/swap/SweepTxnTest.java com/eurobuddha/atomix/swap/PartialBidFloorTest.java com/eurobuddha/atomix/swap/StaleMakerTest.java com/eurobuddha/atomix/swap/TradeLimitsTest.java com/eurobuddha/atomix/swap/HonourReplacedOrderTest.java com/eurobuddha/atomix/swap/CleanPricePublishTest.java com/eurobuddha/atomix/swap/CounterLegFailureTest.java com/eurobuddha/atomix/swap/ReviewMakerRecheckTest.java com/eurobuddha/atomix/swap/ReviewMakerFreshnessTest.java com/eurobuddha/atomix/swap/ReviewRevealAmbiguousTest.java com/eurobuddha/atomix/swap/ReviewRevealDeadlineTest.java com/eurobuddha/atomix/swap/ReviewMakerReplayTest.java com/eurobuddha/atomix/swap/ReviewNoticeDeadlineTest.java com/eurobuddha/atomix/swap/ReviewSweepGasTest.java com/eurobuddha/atomix/swap/ReviewAllowanceGateTest.java com/eurobuddha/atomix/swap/ReviewSweepHoldsTest.java com/eurobuddha/atomix/swap/ReviewSplitOutputIdsTest.java com/eurobuddha/atomix/swap/ReviewReasonTest.java com/eurobuddha/atomix/swap/ReviewOtcExecuteTest.java com/eurobuddha/atomix/swap/ReviewRevealRecoveryTest.java com/eurobuddha/atomix/swap/ReviewRevealMarkerWriteTest.java com/eurobuddha/atomix/swap/ReviewGasShareLifeTest.java"
VER=$(grep -E 'versionName' ../atomix/app/build.gradle | head -1 | grep -oE '"[^"]+"' | tr -d '"')
head_for() { echo "// VENDORED VERBATIM from apks/atomix $VER ${1#../atomix/}/$2 by scripts/vendor-atomix.sh — do not edit here; re-vendor."; }
fail=0
run() {  # $1 = source root, $2 = destination root, $3 = file
  local f="$3"
  if [ "$MODE" = "--check" ]; then
    [ -f "$2/$f" ] || { echo "MISSING: $f"; fail=1; return; }
    tail -n +2 "$2/$f" | cmp -s - "$1/$f" || { echo "DRIFT: $2/$f vs $1/$f"; fail=1; }
  else
    mkdir -p "$2/$(dirname "$f")"
    { head_for "$1" "$f"; cat "$1/$f"; } > "$2/$f"
  fi
}
MODE="${1:-}"
for f in $FILES; do run "$SRC" "$DST" "$f"; done
for f in $TESTS; do run ../atomix/app/src/test/java app/src/test/java "$f"; done
# Test fixtures the vendored tests read, copied byte-for-byte (JSON takes no header line).
for f in pool-firm-desktop.json; do
  if [ "$MODE" = "--check" ]; then cmp -s "../atomix/app/src/test/resources/$f" "app/src/test/resources/$f" || { echo "DRIFT: app/src/test/resources/$f"; fail=1; }
  else mkdir -p app/src/test/resources; cp "../atomix/app/src/test/resources/$f" "app/src/test/resources/$f"; fi
done
if [ "${1:-}" = "--check" ]; then
  # the ETH RPC endpoint list may exist only in the vendored AtomiX files
  extra=$(grep -rl "ethereum-rpc.publicnode.com" app/src/main/java | grep -vE 'com/eurobuddha/atomix/eth/(EthRpc|EthNet)\.java$' || true)
  [ -z "$extra" ] || { echo "RPC LIST COPY outside the vendored AtomiX eth/: $extra"; fail=1; }
  [ $fail = 0 ] && echo "ATOMIX VENDOR PASS — matches apks/atomix $VER" || { echo "ATOMIX VENDOR FAIL — run scripts/vendor-atomix.sh"; exit 1; }
else
  echo "vendored apks/atomix $VER"
fi
