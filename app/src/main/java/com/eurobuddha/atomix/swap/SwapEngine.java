// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/main/java/com/eurobuddha/atomix/swap/SwapEngine.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import android.os.Handler;

import org.json.JSONArray;
import org.json.JSONObject;
import com.eurobuddha.comms.NodeApi;
import com.eurobuddha.atomix.eth.EthHtlc;
import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthSend;
import com.eurobuddha.atomix.eth.EthTx;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.atomix.SwapLog;
import org.web3j.crypto.Credentials;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The end-to-end atomic-swap engine — a faithful native port of the bridge MiniDapp's service.js loop
 * plus its apiminima.js / apieth.js collect / expired / discovery routines.
 *
 * <p><b>Trustless model (verbatim upstream).</b> There is no server and no direct messaging. The party
 * who locks FIRST (the <i>initiator</i>) generates the secret and the hashlock and gets the LONGER
 * timelock; the counterparty (the <i>responder</i>, whose published order was taken) discovers that leg by
 * scanning the chain, validates it against their <b>own published order</b>, and locks the SECOND leg with
 * a SHORTER timelock. The initiator then claims the second leg, revealing the secret on-chain; the
 * responder reads the secret from that chain and claims the first leg. {@code contractId = sha256(hashlock)}
 * is deterministic, so nothing needs to be exchanged off-chain.
 *
 * <p><b>Idempotency / resume.</b> Every action is guarded by {@link SwapDb} (secrets / event log) exactly
 * like upstream, so the watcher can fire the same checks every cycle and a kill-and-restart simply
 * re-discovers in-flight swaps from the chains + DB. An in-memory {@link #inflight} set additionally stops
 * a duplicate post within overlapping cycles before the DB guard lands.
 *
 * <p><b>Timelocks (htlcvars.js).</b> first Minima leg = block+144; first ETH leg = now+7200s; second ETH
 * leg = now+1800s; second Minima leg = block+36. A responder refuses to lock the second leg unless the
 * first leg still has ≥ half its window left (72 Minima blocks / 3600 ETH secs).
 */
public final class SwapEngine {

    // timelock constants — verbatim from htlcvars.js (MINIMA_BLOCK_TIME 50, main 2h)
    public static final int TIMELOCK_BLOCKS              = MinimaHtlc.TIMELOCK_BLOCKS;       // 144
    public static final long TIMELOCK_SECS              = 60 * 60 * 2;                       // 7200
    public static final int  CP_BLOCKS_CHECK            = TIMELOCK_BLOCKS / 2;               // 72
    public static final long CP_SECS_CHECK              = TIMELOCK_SECS / 2;                 // 3600
    public static final int  CP_BLOCKS                  = (TIMELOCK_BLOCKS / 2) / 2;         // 36
    public static final long CP_SECS                    = (TIMELOCK_SECS / 2) / 2;           // 1800
    /** SECURITY (review 7 Nov): never reveal the secret into a counter-leg whose refund opens sooner than this — the
     *  owner could race the reveal with a refund and use the secret on my first leg. An honest counter-leg is seen with
     *  ~CP_SECS / ~CP_BLOCKS left, far above these. */
    public static final long REVEAL_MIN_SECS            = 10 * 60;                           // 600
    public static final int  REVEAL_MIN_BLOCKS          = 12;                                // ~10 min
    /** SECURITY (review 7 Nov, CRITICAL): HTLC v1.2 checks SHA2(secret) EQ hash on a secret of ANY length, while the vault's
     *  withdraw(bytes32,bytes32) takes exactly 32 bytes. On an ETH-first take the TAKER makes the secret: a 40-byte one
     *  claims my Minima counter-leg, and my USDT withdraw can never match it (the taker then refunds). Until a v1.3 script
     *  asserts LEN(secret) EQ 32, a maker does not lock a Minima counter-leg against a USDT lock. Swaps already in flight
     *  (a row exists) are untouched. HTLC v1.3 (0.2.6): while true, a USDT-paid take IS answered when the taker's handshake
     *  says it understands v1.3 — and then only with a lock at the v1.3 address; asks go out as bal.m13 so older clients
     *  never see them. False (tests only) restores the pre-review behaviour for takers without the capability. */
    public static volatile boolean ETH_FIRST_PAUSED    = true;   // volatile, not final: tests of the normal publish path turn it off
    private static final int  NOTIFY_SCAN_DEPTH         = 256;                               // bounded notify scan
    private static final int  HTLC_SCAN_DEPTH           = 256;                               // bounded HTLC coin scan
    /** REFUND discovery only. The node's `coins depth:` is a walk-back over BLOCKS from the tip
     *  (TxPoWSearcher.searchCoins: `if(depth++>zDepth) break;`), so HTLC_SCAN_DEPTH=256 made a coin invisible
     *  ~3h33m after it was created — while the responder leg only becomes refundable 36 blocks in. Miss that
     *  window (app closed, phone off, a wedged retry) and the coin was stranded for good: the engine never saw
     *  it again, and there is no manual refund anywhere in the UI. Cost a real 35.014005 MINIMA lock.
     *
     *  1024 is the practical ceiling — MINIMA_CASCADE_START_DEPTH, past which the tree cascades and
     *  `tip.getParent()` returns null, so a larger number buys nothing without MegaMMR (see scanExpired). The
     *  hot path keeps 256: this depth is used ONLY by the DB-driven expired sweep, which fires per-hash and
     *  only for a swap already known to be past its timelock, so the reply stays small and it is rare. */
    static final int  REFUND_SCAN_DEPTH                 = 1024;   // package-private: asserted by RefundRetryTest
    // F1: an ETH withdraw/refund broadcast is only an ACK, not a mined receipt. We treat a swap as settled
    // ONLY when the contract's own withdrawn/refunded flag confirms it (read every cycle via getContract);
    // between broadcast and that confirmation we re-attempt no more often than this. Chosen > EthTx's 120 s
    // nonce-heal window so a genuinely dropped/replaced tx gets a healed nonce on retry instead of a second
    // tx wedged behind a stuck one. Without this a dropped refund/withdraw would strand funds forever.
    private static final long ETH_RETRY_SECS            = 150;
    private static final BigInteger MAX_UINT = BigInteger.valueOf(2).pow(256).subtract(BigInteger.ONE);

    public interface Notifier {
        void notify(String title, String body);   // OS notification for a meaningful transition
        void onSwapsChanged();                     // ask the UI to re-render swap cards
    }
    public interface StartCb {
        /** Persist the recovery identity before the first leg is submitted. False stops submission. */
        default boolean onPrepared(String hash) { return true; }
        void ok(String hash);
        void err(String msg);
    }
    public interface ConfirmCb { void done(boolean onChain); }
    public interface InspectCb { void report(java.util.List<String> lines); }

    private final NodeApi node;
    private final MinimaHtlc minima;
    private final SwapDb db;
    private final EthWallet wallet;
    private final Handler ui;
    private final Notifier notifier;
    private final ExecutorService io = Executors.newFixedThreadPool(2);

    private static final long ETH_SCAN_CAP = 5000;             // max getLogs span (catch-up after downtime)

    private volatile EthRpc rpc;
    private volatile EthNet net;
    private volatile String myMinimaPk;                         // my persisted swap identity (one of 64)
    private volatile Set<String> myPubkeys = Collections.emptySet();  // all 64 default keys (owner/refund match)
    private volatile Order myOrder;                 // my published order — the responder-side match guard
    private volatile OtcDb otcDb;                   // OTC deal store — the OTC responder's agreed-terms gate

    private volatile long lastEthScanned = -1;      // ETH block bookmark (New-contract discovery)
    // STATIC, like CP_LOCKING below. MainActivity and SwapService each construct their OWN SwapEngine in
    // the SAME process, so an instance-scoped guard let both engines drive the same swap at once — two
    // refunds/claims of one coin, built as two DIFFERENT transactions, both signed. CP_LOCKING was made
    // process-wide for exactly this reason on the counter-leg path; the rest of the markers ("refundM:",
    // "claimM:", "cpEth:", "wdEth:") need the same treatment.
    private static final Set<String> inflight = Collections.synchronizedSet(new HashSet<>());
    private final Set<String> incoming = Collections.synchronizedSet(new HashSet<>());   // hashlocks announced by a buyer's handshake
    private final Set<String> declined = Collections.synchronizedSet(new HashSet<>());   // handshake buys we've already notified as declined
    private final Set<String> lowEth   = Collections.synchronizedSet(new HashSet<>());   // swaps we've already told the user need more ETH for gas
    // F1: last broadcast time (unix secs) of an ETH terminal action, keyed "wdEth:"/"refundE:"+hash. Gates
    // re-broadcast to ≥ ETH_RETRY_SECS apart. In-memory only: a restart re-drives terminal state from the
    // on-chain withdrawn/refunded flags anyway, so losing these timestamps just allows an immediate retry.
    // STATIC for the same reason as `inflight`: with one map per engine the effective retry interval
    // HALVED whenever the foreground and background engines were both alive, so a persistently failing
    // claim re-signed twice as often. Each retry burns a one-time key leaf permanently.
    private static final Map<String, Long> ethAttempt = new java.util.concurrent.ConcurrentHashMap<>();
    // H2: throttle the heavy market-history HTLC scan to at most every 5 min, and pause it while a claim is
    // pending (see poll()), so the single node command thread isn't starved when a claim is racing a timelock.
    private static final long MARKET_MIN_INTERVAL_MS = 5 * 60 * 1000;
    // Review MINOR: static (like inflight/ethAttempt/CP_LOCKING) so the fg Activity engine and the bg Service
    // engine share ONE market-poll bookmark — a per-instance one let the heavy whole-address scan run from both.
    private static volatile long lastMarketPollMs = 0;

    public SwapEngine(NodeApi node, MinimaHtlc minima, SwapDb db, EthWallet wallet,
                      Handler ui, Notifier notifier) {
        this.node = node; this.minima = minima; this.db = db; this.wallet = wallet;
        this.ui = ui; this.notifier = notifier;
    }

    public void setNetwork(EthRpc rpc, EthNet net) {
        this.rpc = rpc; this.net = net;
        lastEthScanned = -1;
        EthTx.resetAll();                 // cold-start the nonce serializer against the new node's "pending"
    }
    public void setMyMinimaPk(String pk) { this.myMinimaPk = pk; }

    /** One alarm per process — both engines route through setMyPubkeys, and this must not renotify per poll.
     *  (Kept as a same-tick guard; the authoritative, continuously re-checked verdict lives in IdentityWatch.) */
    private static volatile boolean identityAlarmRaised = false;

    /** The node's full 64-key set, so refunds work for a coin locked under any default key.
     *
     *  IDENTITY GUARD: the swap identity (address + pubkey) is persisted ONCE and reused forever — but a node
     *  reset with a different seed silently orphans it. The app then keeps publishing a receiver key the node
     *  cannot sign for, routes lock-change to an address the wallet no longer owns, and every incoming leg /
     *  change output lands in coins the wallet cannot see or spend. That is a silent, systemic fund leak
     *  (2,623 MINIMA of change + 4 unclaimable counter-legs in the field). Detect it HERE — the one point
     *  where the persisted key and the node's actual key set meet — and alarm loudly. */
    public void setMyPubkeys(Set<String> keys) {
        // Normalise on ingestion — membership checks compare normKey forms, so a caller passing 0x-prefixed
        // or lower-case keys must not silently break ownership matching (or falsely trip the guard below).
        Set<String> norm = new java.util.HashSet<>();
        if (keys != null) for (String k : keys) { String n = MinimaHtlc.normKey(k); if (!n.isEmpty()) norm.add(n); }
        this.myPubkeys = norm.isEmpty() ? Collections.emptySet() : norm;
        if (myMinimaPk != null && !myMinimaPk.isEmpty() && !this.myPubkeys.isEmpty()
                && !this.myPubkeys.contains(MinimaHtlc.normKey(myMinimaPk)) && !identityAlarmRaised) {
            identityAlarmRaised = true;
            SwapLog.w("IDENTITY CHECK: persisted swap identity " + myMinimaPk + " not among the "
                    + this.myPubkeys.size() + " node keys just read — verifying with complete re-reads before any halt.");
            // This list is not proven complete (a partial `keys` reply looks exactly like an orphan), so it is only a
            // suspicion: IdentityWatch decides, on two complete reads, and its verdict drives every gate.
            com.eurobuddha.atomix.IdentityWatch.noteMinimaOrphaned(minima, myMinimaPk, notifier);
        }
    }

    /** No NEW liabilities while the app's keys don't belong to the node. Settlement (claim/refund of swaps
     *  already in flight) deliberately keeps running — freezing that is how funds got stranded twice — but
     *  anything that commits fresh money must stop dead. */
    // Also true once handed over to Dexicon: no new liability, settlement untouched (every caller is a new-liability path).
    // And while the embedding host's own trading gate (setHostGate) says stop — Dexicon embeds this engine.
    public static boolean halted() {
        if (com.eurobuddha.atomix.IdentityWatch.halted() || com.eurobuddha.atomix.Handover.active()) return true;
        java.util.function.BooleanSupplier g = hostGate;
        try { return g != null && g.getAsBoolean(); }
        catch (RuntimeException e) { return true; }   // a gate that cannot answer is a closed gate
    }
    private static volatile java.util.function.BooleanSupplier hostGate;
    /** An app that embeds this engine (Dexicon) and has its own trading gate: {@code g} returns TRUE to stop every
     *  NEW liability — initiator starts, OTC executes, responder locks, publishes — exactly like
     *  {@link #halted()}. Settlement (claims, refunds, withdraws, locks already submitted) never consults it.
     *  Null (the default) = no extra gate. */
    public static void setHostGate(java.util.function.BooleanSupplier g) { hostGate = g; }
    private static final String HANDOVER_ERROR = "Handed over to Dexicon — AtomiX starts no new swaps. Take back on the main screen.";
    /** Why {@link #halted()} refused a new swap, for the user. */
    static String haltError() {
        if (com.eurobuddha.atomix.Handover.active()) return HANDOVER_ERROR;
        if (com.eurobuddha.atomix.IdentityWatch.halted()) return "Halted: app keys don't match your node — no new swap was started.";
        return "Trading is paused — no new swap was started.";
    }
    public void setMyOrder(Order o) { this.myOrder = o; }
    public void setOtcDb(OtcDb o) { this.otcDb = o; }
    public String swapStatus(String hash) { SwapDb.Swap s = db.getSwap(hash); return s == null ? null : s.status; }

    // ── maker coin-readiness: keep the ask ladder backed by enough separately-spendable mxUSDT coins ──────────
    // Minima is UTXO-based: locking N concurrent counter-legs for a swept N-tranche ask ladder needs N coins each
    // ≥ a tranche. With one big coin, lock 1 spends it and its change is unconfirmed, so later locks starve (the
    // 750-sweep leg-1 non-fill). We clamp the advertised ladder to what's lockable NOW and split coins toward full
    // depth in the background. The split is a self-send (all coins stay mine) → benign if it ever races a lock.
    private volatile long lastSplitMs = 0;
    private static final long SPLIT_MIN_INTERVAL_MS = 120_000;   // ≥ ~2 blocks between splits (rate limit)

    // Bounded-BURST responder locking: up to CP_LOCK_BURST counter-leg locks in flight at once, each PINNED to a
    // DISTINCT coin (lockFromCoin) so the concurrent sends can never double-select (the losers would be rejected
    // as double-spends but still look "locked", and the taker could never discover them). A slot frees when its
    // lock confirms on-chain (or a watchdog fires — that one leg refunds). Serial (K=1) was correct but ~1
    // leg/cycle; this is ~CP_LOCK_BURST× faster with the same coin-collision safety.
    private static final int  CP_LOCK_BURST = 2;            // max concurrent responder locks (each on a distinct coin-set)
    static final int  MAX_LOCK_COINS = 50;          // cap UTXOs combined into ONE counter-leg lock (tx-size bound)
    private static final long CP_LOCK_TIMEOUT_SECS = 600;   // per-leg watchdog (its leg refunds if it never confirms); ≫ a normal ~2-block confirm
    private static final Map<String,String> cpInFlight  = Collections.synchronizedMap(new HashMap<>());  // hash → pinned coinid ("" = slot reserved, coin not yet picked)
    private static final Map<String,Long>   cpLockSince = Collections.synchronizedMap(new HashMap<>());  // hash → lock time (watchdog)
    // PROCESS-WIDE per-hash marker: MainActivity + SwapService run SEPARATE engines (same process). The mxUSDT leg
    // has no on-chain hash-uniqueness, so without this a fg↔bg handoff mid-lock could lock a SECOND coin for the
    // SAME hash → the taker claims both with one secret → the maker loses the second coin. Shared + released on
    // err/watchdog/confirm; keyed by hash so it blocks a same-hash re-lock WITHOUT blocking distinct-hash bursts.
    private static final Map<String,Long> CP_LOCKING = Collections.synchronizedMap(new HashMap<>());

    // All cpInFlight/CP_LOCKING mutations go through the shared CP_LOCKING monitor (single lock, one invariant:
    // cpInFlight.size() ≤ CP_LOCK_BURST) — never two monitors on the same state.
    private final java.util.Set<String> cpNoted = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    /** One-time notify when the mxUSDT counter-leg can't be locked (insufficient / too-fragmented) — replaces the
     *  old silent return so an unfillable deal is visible to the LP instead of a mystery hang. */
    private void declineCpNote(String hash, String reason) {
        recordDecline(hash, reason, false);   // capacity/coins/busy: the maker keeps retrying
        if (!cpNoted.add(hash)) return;
        ui.post(() -> notifier.notify("Can't lock your " + com.eurobuddha.atomix.TradingContext.active().coinLabel, reason));
    }

    private static long lastFragmentationNoteMs;
    private static synchronized boolean shouldNoteFragmentation() {
        long now = System.currentTimeMillis();
        if (lastFragmentationNoteMs != 0 && now - lastFragmentationNoteMs < 30 * 60_000L) return false;
        lastFragmentationNoteMs = now;
        return true;
    }

    int cpInFlightSizeForTest() { synchronized (CP_LOCKING) { return cpInFlight.size(); } }
    static synchronized void resetFragmentationNoteForTest() { lastFragmentationNoteMs = 0; }

    // The existing CP maps reserve coins; this identity additionally owns delayed callbacks.
    // All accesses use their existing CP_LOCKING monitor, shared by Activity and Service engines.
    private static final Map<String, CounterLeg> cpAttempts = new HashMap<>();
    private final class CounterLeg {
        final EthHtlc.Contract contract;
        final String hash;
        final com.eurobuddha.atomix.TradingContext market;
        final long generation;
        final int block;
        final EthNet network = net;
        final EthRpc connection = rpc;
        // 0.2.57: whether the taker announced this take, read ONCE when the attempt starts. A later poll removes the hash
        // from `incoming` as soon as the row exists, and re-reading it at signing time aborted an honoured lock for good.
        final boolean announced;
        CounterLeg(EthHtlc.Contract contract, com.eurobuddha.atomix.TradingContext market, long generation, int block) {
            this.contract = contract; hash = contract.hashlock; this.market = market; this.generation = generation; this.block = block;
            announced = hash != null && incoming.contains(MinimaHtlc.normKey(hash));
        }
        boolean owned() { synchronized (CP_LOCKING) { return cpAttempts.get(hash) == this; } }
        boolean current() {
            synchronized (CP_LOCKING) {
                return owned() && CP_LOCKING.containsKey(hash) && cpInFlight.containsKey(hash)
                        && !io.isShutdown() && !halted() && network == net && connection == rpc
                        && generation == PublishGate.gen() && market == com.eurobuddha.atomix.TradingContext.active()
                        && market.tokenId.equalsIgnoreCase(minima.activeToken());
            }
        }
        boolean authorized() { return current() && terms(); }
        // Reuse the original acceptance boundaries immediately before creating a new liability.
        boolean terms() {
            if (contract.otc) {
                OtcDb.Deal deal = otcLpDeal(hash);
                return deal != null && otcVerifyBuy(contract, deal);
            }
            return myOrder != null && myOrder.market() == market && buyAnswerable(contract, block, announced);
        }
        void release() {
            synchronized (CP_LOCKING) {
                if (!owned()) return;
                releaseCpLeg(hash); inflight.remove("cpMin:" + hash);
            }
        }
    }

    private void releaseCpLeg(String hash) {
        synchronized (CP_LOCKING) { cpInFlight.remove(hash); cpLockSince.remove(hash); CP_LOCKING.remove(hash); cpAttempts.remove(hash); }
    }

    /** Fresh bid backing through the existing worker/main callback boundary, then fresh Minima backing. */
    public void publishFresh(com.goterl.lazysodium.LazySodium sodium,
                             com.eurobuddha.comms.CommsIdentity identity, Order order, long generation,
                             com.eurobuddha.comms.CommsTransport.SendCb cb) {
        final EthRpc connection=rpc;
        final EthNet network=net;
        final Credentials owner=wallet.creds();
        final String minimaKey=myMinimaPk;
        final com.eurobuddha.atomix.TradingContext market=order==null?null:order.market;
        final java.util.concurrent.atomic.AtomicReference<com.eurobuddha.minimaapi.ethereum.EthereumTransactions.FundingSnapshot> funding=new java.util.concurrent.atomic.AtomicReference<>();
        java.util.function.BooleanSupplier current=()->order!=null&&market!=null&&market==com.eurobuddha.atomix.TradingContext.active()
                &&generation==PublishGate.gen()&&!io.isShutdown()&&!halted()&&connection==rpc&&network==net
                &&owner!=null&&owner==wallet.creds()&&owner.getAddress().equalsIgnoreCase(order.ethAddress)
                &&java.util.Objects.equals(minimaKey,myMinimaPk)&&java.util.Objects.equals(minimaKey,order.minimaPublicKey)
                &&(funding.get()==null||funding.get().unchanged());
        if(!current.getAsBoolean()){cb.onFailed(SwapOrderBook.MARKET_ERROR);return;}
        boolean bids=false;
        for(String symbol:order.pairs.keySet())if(!order.effectiveBids(symbol).isEmpty())bids=true;
        if(!bids) {
            order.usdtAvail=0;
            SwapOrderBook.publishFresh(node,sodium,identity,order,generation,current,cb);return;
        }
        try { io.execute(()->{
            if(!current.getAsBoolean()){ui.post(()->cb.onFailed(SwapOrderBook.MARKET_ERROR));return;}
            final BigDecimal available;
            try {
                EthNet.Token token=network==null?null:network.token("USDT");
                if(token==null)throw new IllegalStateException();
                com.eurobuddha.minimaapi.ethereum.EthereumTransactions.FundingSnapshot snapshot=
                        com.eurobuddha.minimaapi.ethereum.EthereumTransactions.shared().fundingSnapshot(network.chainId,owner.getAddress());
                funding.set(snapshot);
                available=new BigDecimal(EthWallet.erc20AvailableRaw(connection,network,token.address,owner.getAddress(),snapshot),token.decimals);
            } catch(Exception unavailable){ui.post(()->cb.onFailed(SwapOrderBook.BALANCE_ERROR));return;}
            ui.post(()->{
                if(!current.getAsBoolean()){cb.onFailed(SwapOrderBook.MARKET_ERROR);return;}
                order.usdtAvail=available.doubleValue();order.clampBidsToBalance(available);
                SwapOrderBook.publishFresh(node,sodium,identity,order,generation,current,cb);
            });
        }); }catch(java.util.concurrent.RejectedExecutionException stopped){cb.onFailed(SwapOrderBook.MARKET_ERROR);}
    }

    /** At publish: trim the ask ladder to the tranches I can actually lock right now, run {@code afterPublish},
     *  then (if short + allowed) notify + split toward full depth. */
    public void ensureLadderCoins(Order o, boolean allowSplit, Runnable afterPublish) {
        checkLadderCoins(o, allowSplit, true, afterPublish);
    }

    /** Between publishes (poll tick): replenish coins consumed by fills so the already-advertised ladder stays
     *  backable — no clamp, no republish. */
    public void maintainLadderCoins(boolean allowSplit) {
        Order o = myOrder;
        if (o != null) checkLadderCoins(o, allowSplit, false, null);
    }

    private void checkLadderCoins(Order o, boolean allowSplit, boolean clamp, Runnable afterPublish) {
        // Single mxUSDT/USDT pair today: inspect the first enabled ask ladder. A second mxUSDT-quoted pair would
        // draw asks from the SAME coin pool, so multi-pair support would need pooled accounting across pairs here.
        String sym = null;
        for (java.util.Map.Entry<String, Order.Pair> e : o.pairs.entrySet()) {
            if (e.getValue().enable && !e.getValue().asks.isEmpty()) { sym = e.getKey(); break; }
        }
        final int N = sym == null ? 0 : o.effectiveAsks(sym).size();
        if (N < 2 || !clamp) { if (afterPublish != null) afterPublish.run(); return; }   // single/no ladder, or no clamp → as-is
        final String fsym = sym;
        minima.tokenBalance(balance -> {
            double totalFree = safeDouble(balance.sendable);
            // The responder locks a tranche by COMBINING coins (lockMinimaCounterLeg), like a wallet send — so
            // advertise the largest PREFIX of ask tranches whose CUMULATIVE amount the total free balance covers.
            // No "single coin ≥ tranche" gate, and no coin pre-splitting.
            double cum = 0; int backable = 0;
            for (Order.Level l : o.effectiveAsks(fsym)) { cum += l.amount; if (cum <= totalFree + 1e-9) backable++; else break; }
            o.trimAsks(fsym, backable);
            if (afterPublish != null) afterPublish.run();
        }, e -> {
            // Coin read failed → fail SAFE, not open: advertise only the best (1st) tranche rather than the full
            // unbacked ladder, so a node hiccup can't silently re-enable an over-advertise.
            o.trimAsks(fsym, 1);
            if (afterPublish != null) afterPublish.run();
        });
    }

    // (removed maybeSplitLadderCoins — obsolete with multi-UTXO counter-leg locking; the responder combines whatever
    //  coins exist, so we no longer pre-split coins into tranche-sized chunks.)

    private static double safeDouble(String s) {
        try { return Double.parseDouble(s.trim()); } catch (Exception e) { return 0; }
    }

    /** True while a coin-split self-send is in flight — a SELL sweep should wait, since both pick mxUSDT coins
     *  unpinned and could select the same one (fund-safe: the loser is dropped, but the sweep could abort). */
    public boolean isSplitting() { return inflight.contains("split"); }

    /** Coin selection must be excluded in BOTH directions, across Activity and Service engines. */
    public static boolean isConsolidating() { return inflight.contains("consolidate"); }
    public static boolean beginConsolidate() {
        synchronized (CP_LOCKING) {
            // Review of 0.2.73 (medium): a coin a sweep holds (a part's, its split's, a buy part's notice coin) also keeps
            // the node-chosen merge/split away — SWEEP_ACTIVE alone missed a buy sweep's notice funding.
            if (!CP_LOCKING.isEmpty() || !cpInFlight.isEmpty() || inflight.contains("sell") || sellPinnedHeld()
                    || inflight.contains("split") || !SWEEP_HELD.isEmpty() || com.eurobuddha.atomix.MainActivity.SWEEP_ACTIVE) return false;
            return inflight.add("consolidate");
        }
    }
    public static void endConsolidate() { synchronized (CP_LOCKING) { inflight.remove("consolidate"); } }

    /** An initiator start is between its entry check and its callback ("sell" / "buy:" markers in {@link #inflight}):
     *  its secret may not be written yet. The Dexicon handover waits on this as on any in-flight swap. */
    public static boolean initiatorStarting() {
        synchronized (inflight) {
            for (java.util.Iterator<String> it = inflight.iterator(); it.hasNext(); ) {
                String k = it.next();
                if (!"sell".equals(k) && !k.startsWith("sell:") && !k.startsWith("buy:")) continue;
                Long since = startMarkedAt.get(k);
                if (since != null && System.currentTimeMillis() - since < START_MARKER_TTL_MS) return true;
                // A lost NodeApi callback never clears its marker: age it out, as tryEthAttempt does. Safe — a start
                // that is somehow still running is refused at prepareUnlessHandedOver once AtomiX is handed over.
                it.remove();
                startMarkedAt.remove(k);
            }
        }
        return false;
    }

    static final long START_MARKER_TTL_MS = 10 * 60 * 1000;

    // ---- 0.2.53: per-coin reservation for sell-sweep parts (beside the single sell's "sell" marker) ----
    /** coinid → held until (unix ms). Guarded by CP_LOCKING, shared by both engines. */
    private static final Map<String, Long> SELL_PINNED = new HashMap<>();
    /** 0.2.73: coins a running sweep has handed to a part, to its split or to a part's maker notice, until that answers:
     *  no responder lock and no other sweep picks them (a part's own start does: it is not in {@link #pinnable}'s set).
     *  Guarded by CP_LOCKING, shared by both engines. */
    static final java.util.Set<String> SWEEP_HELD = new HashSet<>();
    /** Review of 0.2.73 (medium): which engine holds each {@link #SWEEP_HELD} coin, so a torn-down engine gives back its
     *  own holds and never another's. Guarded by CP_LOCKING. */
    private static final Map<String, SwapEngine> SWEEP_HOLDER = new HashMap<>();
    /** Hold {@code coins} for a sweep of this engine. Re-review of 0.2.73 (N3): refused — false, nothing held — once the
     *  engine was torn down; atomic with {@link #releaseSweepHoldsOnTeardown} (both under CP_LOCKING, the flag set first), so
     *  a late callback can never recreate a hold that teardown's one pass would miss. */
    private boolean holdForSweep(java.util.Collection<String> coins) {
        synchronized (CP_LOCKING) {
            if (sweepsStopped) return false;
            for (String c : coins) { SWEEP_HELD.add(c); SWEEP_HOLDER.put(c, this); }
            return true;
        }
    }

    /** Coins a sell-sweep part holds now (expired holds dropped). Caller holds CP_LOCKING. */
    private static java.util.Set<String> pinnedCoins() {
        long now = System.currentTimeMillis();
        SELL_PINNED.values().removeIf(until -> until <= now);
        return new java.util.HashSet<>(SELL_PINNED.keySet());
    }
    private static boolean sellPinnedHeld() { synchronized (CP_LOCKING) { return !pinnedCoins().isEmpty(); } }

    /** None of {@code coins} is held by another part or by a responder lock. Caller holds CP_LOCKING. */
    private static boolean pinnable(java.util.List<String> coins) {
        java.util.Set<String> taken = pinnedCoins();
        for (String v : cpInFlight.values()) if (v != null) for (String u : v.split(",")) if (!u.isEmpty()) taken.add(u);
        for (String c : coins) if (c == null || c.isEmpty() || taken.contains(c)) return false;
        return new java.util.HashSet<>(coins).size() == coins.size();
    }

    /** Release a part's coins: now, or — after an outcome that may have posted — once CP_LOCK_TIMEOUT_SECS pass. */
    private static void unpin(java.util.List<String> coins, boolean mayHavePosted) {
        if (coins == null) return;
        synchronized (CP_LOCKING) {
            long until = System.currentTimeMillis() + CP_LOCK_TIMEOUT_SECS * 1000;
            for (String c : coins) { if (mayHavePosted) SELL_PINNED.put(c, until); else SELL_PINNED.remove(c); }
        }
    }
    static void clearPinnedForTest() { synchronized (CP_LOCKING) { SELL_PINNED.clear(); SWEEP_HELD.clear(); SWEEP_HOLDER.clear(); } }
    static java.util.Set<String> sweepHeldForTest() { synchronized (CP_LOCKING) { return new HashSet<>(SWEEP_HELD); } }
    static java.util.Set<String> pinnedForTest() { synchronized (CP_LOCKING) { return pinnedCoins(); } }
    private static final Map<String, Long> startMarkedAt = new java.util.concurrent.ConcurrentHashMap<>();

    /** Set an initiator busy marker with its start time; returns that time, or 0 if the marker is already held. */
    private static long markStart(String k) {
        synchronized (inflight) {
            if (!inflight.add(k)) return 0;
            long t = System.currentTimeMillis();
            startMarkedAt.put(k, t);
            return t;
        }
    }

    /** Clear the marker only if it is still THIS start's — an aged-out marker may already belong to a newer start. */
    private static void clearStart(String k, long t) {
        synchronized (inflight) { if (startMarkedAt.remove(k, t)) inflight.remove(k); }
    }

    /** TEST SEAM: age every initiator start marker by {@code ms}. */
    static void ageStartMarkersForTest(long ms) { startMarkedAt.replaceAll((k, v) -> v - ms); }

    /** Write the initiator's row + secret unless AtomiX was handed over meanwhile — the entry check ran two node
     *  round-trips (or an on-chain approve) earlier. Under Handover.LOCK, so it cannot interleave with the
     *  handover's final re-check: either the row is written first and that check sees it, or this refuses. */
    private boolean prepareUnlessHandedOver(SwapDb.Swap s, String secret, String amount, String token) {
        synchronized (com.eurobuddha.atomix.Handover.LOCK) {
            if (halted()) return false;   // handover, key mismatch or the host's gate: no new liability
            db.prepareInitiator(s, secret, amount, token);
            return true;
        }
    }

    // ---- wallet keeper (maker): keep the active token's coins inside the band the engine can trade with ----
    // Every sell take lands as a new coin, so a busy maker fragments until the safe coin read (MinimaHtlc
    // maxSafeCoinRows) refuses and EVERY buy is declined (live 2026-10-26: a 56-coin MxUSD maker). Merge well before
    // that; split when one coin would serialise concurrent takes. Same commands as the manual Wallet tools. A split
    // makes 10 coins and merging stops at 30, so the two can never chase each other. Held under beginConsolidate,
    // which every lock path already treats as "wallet busy, retry next cycle".
    static final int KEEP_MERGE_ABOVE = 30, KEEP_MERGE_ABOVE_MINIMA = 120, KEEP_MERGE_INPUTS = 20;
    static final int KEEP_SPLIT_BELOW = 2, KEEP_SPLIT_INTO = 10;
    private static final long KEEP_GAP_MS = 120_000;
    private static volatile long keepLastMs = 0;   // static: the Activity and Service engines share one wallet

    /** Pure: "merge", "split" or null (wallet fine, or something still settling). */
    static String keepPlan(int coins, String sendable, String unconfirmed, boolean minimaToken) {
        java.math.BigDecimal send, unconf;
        try { send = new java.math.BigDecimal(sendable); unconf = new java.math.BigDecimal(unconfirmed); }
        catch (Exception e) { return null; }
        if (unconf.signum() != 0) return null;                                   // only ever act on a settled wallet
        if (coins > (minimaToken ? KEEP_MERGE_ABOVE_MINIMA : KEEP_MERGE_ABOVE)) return "merge";
        if (coins < KEEP_SPLIT_BELOW && send.compareTo(java.math.BigDecimal.valueOf(KEEP_SPLIT_INTO)) >= 0) return "split";
        return null;
    }

    /** Maker only (a published order). At most one merge/split in flight; never waits for it. */
    void keepWallet() {
        // 0.2.55 (review of 0.2.54): never while HALTED. A merge/split moves the whole sendable balance, and a wallet
        // mismatch means the keys this app holds may not be the wallet's.
        if (com.eurobuddha.atomix.IdentityWatch.halted()) return;
        if (myOrder == null || System.currentTimeMillis() - keepLastMs < KEEP_GAP_MS) return;
        final com.eurobuddha.atomix.TradingContext market = com.eurobuddha.atomix.TradingContext.active();
        minima.tokenBalance(b -> {
            final String plan = keepPlan(b.coins, b.sendable, b.unconfirmed, market == com.eurobuddha.atomix.TradingContext.MINIMA);
            if (plan == null || !beginConsolidate()) return;
            keepLastMs = System.currentTimeMillis();
            final String why = "merge".equals(plan)
                    ? b.coins + " coins (keeping it at or below " + (market == com.eurobuddha.atomix.TradingContext.MINIMA ? KEEP_MERGE_ABOVE_MINIMA : KEEP_MERGE_ABOVE) + ")"
                    : b.coins + " coin holding " + b.sendable + " (two takes cannot share one coin)";
            final String title = ("merge".equals(plan) ? "Merging " : "Splitting ") + market.coinLabel + " coins";
            SwapLog.d("wallet keeper: " + plan + " — " + why);
            MinimaHtlc.PostCb cb = new MinimaHtlc.PostCb() {
                @Override public void ok(String txpowid) {
                    endConsolidate(); keepLastMs = System.currentTimeMillis();
                    SwapLog.d("wallet keeper " + plan + " posted " + txpowid);
                    ui.post(() -> notifier.notify(title, why + ". Coins stay in your wallet." + (txpowid == null || txpowid.isEmpty() ? "" : " txpow " + txpowid)));
                }
                @Override public void err(String msg) {
                    endConsolidate(); keepLastMs = System.currentTimeMillis();
                    SwapLog.w("wallet keeper " + plan + " failed: " + msg);
                    ui.post(() -> notifier.notify(title + " failed", String.valueOf(msg)));
                }
            };
            if ("merge".equals(plan)) minima.consolidateCoins(KEEP_MERGE_INPUTS, cb);
            else minima.splitCoins(KEEP_SPLIT_INTO, b.sendable, cb);
        }, e -> { });
    }

    /** A taker told us (via the sealed handshake) the hashlock of a USDT lock addressed to us. We discover it
     *  by deterministic contractId via getContract (free-RPC-safe) instead of eth_getLogs, then respond. */
    public void addIncomingHashlock(String hash) { addIncomingHashlock(hash, null); }
    /** Hashes an OTC EXECUTE announced: exempt from {@link #NOTICE_NO_LOCK_TTL_MS} — the deal was agreed off the book and
     *  its lock may follow later than a ladder take's (agreed wire rule with the JS: OTC is never dropped). */
    private final java.util.Set<String> otcIncoming = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** An agreed OTC deal's EXECUTE: watched like a buy notice, never dropped for want of a lock. */
    public void addOtcHashlock(String hash) {
        if (hash == null || hash.isEmpty()) return;
        otcIncoming.add(MinimaHtlc.normKey(hash));
        addIncomingHashlock(hash, null);
    }

    /** Hashes whose taker handshake said it understands HTLC v1.3 (see {@link SwapTake#HTLC}). Static: the fg and bg
     *  engines share one decision, like CP_LOCKING. Hosts fill it from the handshake and from the persisted pref. */
    static final java.util.Set<String> HTLC13_TAKERS = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public static void takerUnderstands13(String hash) { if (MinimaHtlc.isHex(hash)) HTLC13_TAKERS.add(MinimaHtlc.normKey(hash)); }
    static boolean takerHas13(String hash) { return hash != null && HTLC13_TAKERS.contains(MinimaHtlc.normKey(hash)); }
    /** {@code fromPublicId} = the taker's comms id from the sealed handshake: where a decline notice goes back to. */
    public void addIncomingHashlock(String hash, String fromPublicId) {
        if (hash == null || hash.isEmpty()) return;
        incoming.add(MinimaHtlc.normKey(hash)); SwapLog.d("RX buy handshake hash=" + hash);
        incomingSince.putIfAbsent(MinimaHtlc.normKey(hash), System.currentTimeMillis());
        if (fromPublicId != null && !fromPublicId.isEmpty()) takerOf.put(MinimaHtlc.normKey(hash), fromPublicId);
    }

    // ---- 0.2.73: a take notice whose lock never appears is dropped (agreed wire rule with the JS, 7 Dec 2026) ----
    // A buy now tells its maker BEFORE its USDT locks, and never locks more than NOTICE_TO_LOCK_MAX_MS after the notice was
    // accepted, so a notice whose lock is still not visible this long after it arrived will never be answered: it is
    // dropped (no answer slot is ever held for it — a slot is taken only once the lock is visible and fits).
    public static final long NOTICE_NO_LOCK_TTL_MS = 30 * 60_000L;
    private final Map<String, Long> incomingSince = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile java.util.function.Consumer<String> incomingDropped;
    /** The host forgets a dropped notice too (its persisted re-arm list). Called on the UI thread. */
    public void setIncomingDropped(java.util.function.Consumer<String> c) { this.incomingDropped = c; }
    /** True when {@code hash}'s notice has waited longer than the TTL for its lock. Package-private for tests. */
    boolean noticeExpired(String hash, long nowMs) {
        if (otcIncoming.contains(MinimaHtlc.normKey(hash))) return false;   // an OTC EXECUTE is never dropped (as the JS)
        Long since = incomingSince.get(MinimaHtlc.normKey(hash));
        return since != null && nowMs - since > NOTICE_NO_LOCK_TTL_MS;
    }
    void ageIncomingForTest(String hash, long ms) { incomingSince.computeIfPresent(MinimaHtlc.normKey(hash), (k, v) -> v - ms); }
    private void dropIncoming(String hash) {
        String k = MinimaHtlc.normKey(hash);
        incoming.remove(k); incomingSince.remove(k);
        SwapLog.w("buy notice " + hash + ": no USDT lock appeared within " + (NOTICE_NO_LOCK_TTL_MS / 60_000) + " minutes — dropped");
        java.util.function.Consumer<String> c = incomingDropped;
        if (c != null) ui.post(() -> c.accept(hash));
    }

    // ============================================================ swap-status visibility (0.1.84)
    // Live 2026-10-26: a maker declined a buy ("too many coins") in silence; the taker saw "started" for two hours
    // and could neither learn why nor act. Now the maker records and SENDS every decline reason (sealed to the
    // taker), the taker gets its deadlines + a timeout notice, and a refund can be asked for by hand.

    /** Host-supplied sender of a sealed maker→taker notice (it owns the comms identity + node). */
    public interface NoticeSink { void send(String toPublicId, String hash, String state, String reason,
                                           com.eurobuddha.atomix.TradingContext market); }
    public static final String NOTICE_RETRYING = "retrying", NOTICE_DECLINED = "declined";
    private static final int MAX_NOTICES_PER_HASH = 3;            // each notice is a signed send — keep it bounded
    private final Map<String,String> takerOf = Collections.synchronizedMap(new HashMap<>());
    private final Map<String,Integer> noticesSent = Collections.synchronizedMap(new HashMap<>());
    private volatile NoticeSink noticeSink;
    private volatile int lastMinimaBlock = 0;
    public void setNoticeSink(NoticeSink sink) { this.noticeSink = sink; }

    /** Maker: record WHY a buy was not locked, once per (hash, reason), and tell the taker. {@code fin} = never. */
    void recordDecline(String hash, String reason, boolean fin) {
        if (hash == null || hash.isEmpty() || reason == null) return;
        String k = MinimaHtlc.normKey(hash);
        for (SwapDb.Event e : db.getEvents(k)) if (SwapDb.EV_DECLINED.equals(e.event) && reason.equals(e.note)) return;
        if (!declineBudget()) return;   // 0.2.56 (atomix-mds 0.1.84 N4): over this poll's budget — recorded on a later poll
        SwapLog.w("buy " + hash + " not locked: " + reason);
        db.logEvent(k, SwapDb.EV_DECLINED, "", "", reason);
        String to = takerOf.get(k); NoticeSink sink = noticeSink;
        Integer n = noticesSent.get(k);
        if (to == null || sink == null || (n != null && n >= MAX_NOTICES_PER_HASH)) return;
        noticesSent.put(k, n == null ? 1 : n + 1);
        final com.eurobuddha.atomix.TradingContext market = com.eurobuddha.atomix.TradingContext.active();
        ui.post(() -> { try { sink.send(to, hash, fin ? NOTICE_DECLINED : NOTICE_RETRYING, reason, market); } catch (RuntimeException ignore) { } });
    }

    // ============================================================ 0.2.56: a sell lock not answered says why
    // Port of atomix-mds 0.1.83 / 0.1.84 (recordSellDecline, sellDeclineReason, N4). A ladder sell lock addressed to my
    // key that is not answered records ONE BUY_DECLINED event per hash AND kind (the event's token column: gate / close /
    // retry / unknown / gaveup; a row with none counts as gate) and tells the host. Reporting only: the dedup gates stay
    // CPTXN_SENT and the swap row, so a declined lock is still answered the moment it fits. No sealed notice: a sell lock
    // carries no authenticated taker comms id. Kinds anyone can cause with a dust lock naming my key (gate, close) take a
    // budget of DECLINE_RECORDS_PER_POLL new records per poll (shared with buy declines) and at most one notification a
    // minute, the next one counting those held back; a lock already past answering at this engine's first pass is
    // recorded without a notification. Hashlocks are always printed in full.
    static final int DECLINE_RECORDS_PER_POLL = 10;
    static final long DECLINE_NOTIFY_GAP_MS = 60_000;
    /** htlcvars.js MINIMA_BLOCK_TIME: what a block count is in wall-clock words. */
    static final long MINIMA_BLOCK_SECS = 50;
    private int firstTip = 0, declBlock = 0, declN = 0;
    private static long declNotifyAt = 0;   // static: the Activity and the Service engines share one notification shade
    private static int declHeld = 0;

    /** A poll's tip: the replaced-order history's clock, and the decline budget's poll. */
    private synchronized void noteTip(int block) {
        if (block <= 0) return;
        if (firstTip == 0) firstTip = block;
        if (block != declBlock) { declBlock = block; declN = 0; }
        OrderHistory.noteTip(block);
    }
    /** Each poll's tip (package-private for tests). 0.2.56 (atomix-mds 0.1.83): a current order that is not live
     *  (withdrawn, disabled, emptied by armSafe) or a halt (keys, handover, the host's gate) means stop — every poll,
     *  so a later re-publish honours nothing from before it. An engine whose order is not loaded yet (null) clears
     *  nothing on that account. */
    void onTip(int block) {
        noteTip(block);
        Order cur = myOrder;
        if (halted() || cur != null && !cur.hasLiquidity()) OrderHistory.clear();   // a halt seen by the responder, too
    }
    private synchronized boolean declineBudget() { if (declN >= DECLINE_RECORDS_PER_POLL) return false; declN++; return true; }

    /** " Their lock refunds to them at block T (about HH:MM)." — the taker's own refund, in plain words. */
    static String refundsAt(long timelock, long tip, long nowMs) {
        if (timelock <= 0) return "";
        long left = Math.max(0, timelock - tip);
        java.text.SimpleDateFormat hm = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT);
        return " Their lock refunds to them at block " + timelock + " (about " + hm.format(new java.util.Date(nowMs + left * MINIMA_BLOCK_SECS * 1000)) + ").";
    }

    void recordSellDecline(String hash, String kind, String reason, boolean quiet) {
        if (hash == null || hash.isEmpty() || reason == null) return;
        String k = MinimaHtlc.normKey(hash);
        for (SwapDb.Event e : db.getEvents(k))
            if (SwapDb.EV_DECLINED.equals(e.event) && kind.equals(e.token == null || e.token.isEmpty() ? "gate" : e.token)) return;
        boolean dust = "gate".equals(kind) || "close".equals(kind);
        if (dust && !declineBudget()) return;   // over this poll's budget: recorded on a later poll
        SwapLog.w("sell lock " + hash + " not answered: " + reason);
        db.logEvent(k, SwapDb.EV_DECLINED, kind, "", reason);
        if (!quiet) { if (dust) notifyDecline(reason, hash); else { String body = reason + " Hashlock: " + hash; ui.post(() -> notifier.notify("Lock not answered", body)); } }
        ui.post(notifier::onSwapsChanged);
    }
    /** At most one "Lock not answered" notification per DECLINE_NOTIFY_GAP_MS; the next one counts those held back. */
    private void notifyDecline(String reason, String hash) {
        String body;
        synchronized (SwapEngine.class) {
            long now = System.currentTimeMillis();
            if (declNotifyAt != 0 && now - declNotifyAt < DECLINE_NOTIFY_GAP_MS) { declHeld++; return; }
            String more = declHeld > 0 ? " (" + declHeld + " more lock" + (declHeld == 1 ? " was" : "s were") + " not answered since the last notice; each is in the swap log.)" : "";
            declNotifyAt = now; declHeld = 0;
            body = reason + " Hashlock: " + hash + more;
        }
        ui.post(() -> notifier.notify("Lock not answered", body));
    }
    static synchronized void resetDeclineNotifyForTest() { declNotifyAt = 0; declHeld = 0; }

    /** A ladder sell lock seen with under CP_BLOCKS_CHECK blocks left. No row: it was never answered (said once, quiet on
     *  this engine's first pass). A counter-leg row of mine that never read back as sent: the final word, once. */
    private void declineTooClose(String hash, int timelock, int block) {
        String why = "this lock refunds at block " + timelock + ", " + (timelock - block) + " blocks after the tip " + block
                + " — under the " + CP_BLOCKS_CHECK + " blocks this maker needs to answer it safely.";
        SwapDb.Swap row = db.getSwap(hash);
        if (row == null) { recordSellDecline(hash, "close", "Not answered: " + why + refundsAt(timelock, block, System.currentTimeMillis()), block == firstTip); return; }
        if (!"RESPONDER".equals(row.role) || row.myLegIsMinima || !SwapDb.ST_LOCKED.equals(row.status)) return;
        String tried = null;
        for (SwapDb.Event e : db.getEvents(hash)) if (SwapDb.EV_CPTRY.equals(e.event)) { tried = e.note; break; }
        recordSellDecline(hash, "gaveup", "Not answered in time: " + why
                + (tried == null ? " No further attempt is sent." : " The earlier USDT counter-leg attempt (tx " + tried + ") may still land; if it does, this swap goes on as normal."), false);
    }

    /** Why a ladder sell lock was not answered, in the maker's terms (reporting only — re-derives, never decides). */
    String sellDeclineReason(JSONObject coin, String reqTokenAddr, int timelock, int block) {
        Order order = myOrder;
        Order.Pair p = order == null ? null : pairFor(order, reqTokenAddr);
        String label = com.eurobuddha.atomix.TradingContext.active().coinLabel, refunds = refundsAt(timelock, block, System.currentTimeMillis());
        if (!liveNow(order) || p == null || !p.enable) return "Not answered: this maker has no live order." + refunds;
        if (PriceOracle.jumpPending() || PriceOracle.pegOutdated())
            return "Not answered: the " + PriceOracle.source() + " price is outdated or a price jump is pending, so no lock is answered until the market is re-priced." + refunds;
        BigDecimal give = dec(MinimaHtlc.stateAt(coin, 1)), recv = dec(MinimaHtlc.coinAmount(coin));
        if (give.signum() <= 0 || recv.signum() <= 0) return "Not answered: this lock's amounts are not valid." + refunds;
        String g = give.stripTrailingZeros().toPlainString(), r = recv.stripTrailingZeros().toPlainString();
        if (validPos(p.min) && recv.compareTo(BigDecimal.valueOf(p.min)) < 0)
            return "Not answered: this lock sells " + r + " " + label + ", below this maker's minimum of " + plain(p.min) + "." + refunds;
        String grace = " or replaced at most " + Order.HONOUR_GRACE_BLOCKS + " blocks before this lock was created";
        if (p.bids.isEmpty()) return "Not answered: this lock pays " + g + " USDT for " + r + " " + label + ", above this maker's bid " + plain(p.sell) + "." + refunds;
        double big = 0;
        for (Order.Level l : p.bids) if (l.amount > big) big = l.amount;
        if (recv.compareTo(BigDecimal.valueOf(big)) > 0)
            return "Not answered: this lock sells " + r + " " + label + ", more than any bid of this maker takes, current (largest " + plain(big) + ")" + grace + "." + refunds;
        return "Not answered: this lock pays " + g + " USDT for " + r + " " + label + " (" + give.divide(recv, 10, java.math.RoundingMode.DOWN).stripTrailingZeros().toPlainString()
                + " each), above this maker's bids, current (top " + plain(p.bids.get(0).price) + ")" + grace + "." + refunds;
    }
    private static String plain(double d) { return validPos(d) ? BigDecimal.valueOf(d).stripTrailingZeros().toPlainString() : "0"; }

    /** A responder USDT counter-leg row of mine that has not read back as sent: the newest reason recorded for it (what
     *  the swap card shows instead of a plain "locked"), or null. */
    public static String unansweredNote(SwapDb.Swap s, java.util.List<SwapDb.Event> events) {
        if (s == null || !"RESPONDER".equals(s.role) || s.myLegIsMinima || !SwapDb.ST_LOCKED.equals(s.status) || events == null) return null;
        String note = null;
        for (SwapDb.Event e : events) {   // newest first
            if (SwapDb.EV_CPSENT.equals(e.event)) return null;
            if (note == null && SwapDb.EV_DECLINED.equals(e.event) && e.note != null && !e.note.isEmpty()) note = e.note;
        }
        return note;
    }

    /** Taker: remember which maker comms id I told about this lock — the only sender whose notice I accept. */
    public void noteTakeSent(String hash, String makerPublicId) {
        if (hash == null || makerPublicId == null || makerPublicId.isEmpty()) return;
        String k = MinimaHtlc.normKey(hash);
        if (!db.hasEvent(k, SwapDb.EV_TAKE_SENT)) db.logEvent(k, SwapDb.EV_TAKE_SENT, "", "", makerPublicId);
    }

    /** Taker: a sealed notice arrived. Accepted only for MY swap, from the maker I notified. Informational only —
     *  it never changes what the engine does with funds. Returns true when it was new. */
    public boolean onMakerNotice(String hash, String fromPublicId, String state, String reason) {
        if (hash == null || fromPublicId == null) return false;
        String k = MinimaHtlc.normKey(hash);
        SwapDb.Swap s = db.getSwap(k);
        if (s == null || !"INITIATOR".equals(s.role)) return false;
        String maker = null;
        for (SwapDb.Event e : db.getEvents(k)) if (SwapDb.EV_TAKE_SENT.equals(e.event)) maker = e.note;
        if (maker == null || !maker.equals(fromPublicId)) return false;
        String st = NOTICE_DECLINED.equals(state) ? NOTICE_DECLINED : NOTICE_RETRYING;
        String why = cleanReason(reason);
        String note = st + "|" + why;
        for (SwapDb.Event e : db.getEvents(k)) if (SwapDb.EV_MAKER_NOTICE.equals(e.event) && note.equals(e.note)) return false;
        db.logEvent(k, SwapDb.EV_MAKER_NOTICE, "", "", note);
        SwapLog.w("maker notice " + hash + ": " + note);
        ui.post(() -> {
            notifier.notify(NOTICE_DECLINED.equals(st) ? "Maker declined your swap" : "Maker is retrying your swap",
                    why + (NOTICE_DECLINED.equals(st) ? " Your lock refunds automatically at its timelock." : ""));
            notifier.onSwapsChanged();
        });
        return true;
    }
    static final int REASON_MAX = 240, REASON_WORD_MAX = 256;
    /** A maker's reason, kept short — but never cut inside a word (review of 0.2.73, RULE 1): the word the 240th character
     *  falls in is kept whole, so an address, hash or coin id stays usable. A "word" over {@value #REASON_WORD_MAX}
     *  characters is no identifier: it is left out whole, or cut at 240 when it starts the reason. " …" marks what was left out. */
    static String cleanReason(String r) {
        String t = r == null ? "" : r.replaceAll("[\\p{Cntrl}]", " ").trim();
        if (t.length() <= REASON_MAX) return t;
        int start = REASON_MAX, end = REASON_MAX;
        while (start > 0 && !Character.isWhitespace(t.charAt(start - 1))) start--;
        while (end < t.length() && !Character.isWhitespace(t.charAt(end))) end++;
        int cut = end - start <= REASON_WORD_MAX ? end : start > 0 ? start : REASON_MAX;   // a word that long is no identifier
        return cut >= t.length() ? t : t.substring(0, cut).trim() + " …";
    }

    /** When things happen for a swap I initiated. Unix seconds for an ETH-first lock, blocks for a Minima-first one. */
    public static final class Deadlines {
        public final boolean blocks; public final long respondBy, refundAt;
        Deadlines(boolean blocks, long respondBy, long refundAt) { this.blocks = blocks; this.respondBy = respondBy; this.refundAt = refundAt; }
    }
    public static Deadlines deadlines(SwapDb.Swap s) {
        if (s == null || !"INITIATOR".equals(s.role) || s.myTimelock <= 0) return null;
        return s.myLegIsMinima ? new Deadlines(true, s.myTimelock - CP_BLOCKS_CHECK, s.myTimelock)
                               : new Deadlines(false, s.myTimelock - CP_SECS_CHECK, s.myTimelock);
    }
    public int lastMinimaBlock() { return lastMinimaBlock; }

    /** What a swap card says about a swap I started — one pure derivation shared by every host's card. */
    public static final class StatusView {
        public String deadline = "";      // where we are against the maker / refund deadlines
        public String notice = "";        // the maker's latest sealed notice, if any
        public boolean noticeFinal;       // the maker said it will not lock
        public String refundTx = "";      // my refund broadcast, full tx hash
        public boolean refundOpen;        // the contract / chain accepts my refund now
        public String refundLabel = "";   // the button text ("" = no button)
    }
    public static StatusView statusView(SwapDb.Swap s, java.util.List<SwapDb.Event> events, long nowUnix, int block) {
        StatusView v = new StatusView();
        if (events != null) for (SwapDb.Event e : events) {   // newest first
            if (SwapDb.EV_MAKER_NOTICE.equals(e.event) && v.notice.isEmpty() && e.note != null) {
                int bar = e.note.indexOf('|');
                v.noticeFinal = bar > 0 && NOTICE_DECLINED.equals(e.note.substring(0, bar));
                v.notice = bar >= 0 ? e.note.substring(bar + 1) : e.note;
            }
            if (SwapDb.EV_REFUND_SENT.equals(e.event) && v.refundTx.isEmpty() && e.note != null) v.refundTx = e.note;
        }
        Deadlines d = deadlines(s);
        if (d == null || s.status == null || SwapDb.ST_COMPLETE.equals(s.status) || SwapDb.ST_REFUNDED.equals(s.status)) return v;
        if (neverLockedReason(events) != null) return v;   // 0.2.52: nothing was locked — no deadline, no refund to offer
        long now = d.blocks ? block : nowUnix;
        if (now <= 0) return v;
        v.refundOpen = now >= d.refundAt;
        boolean waiting = SwapDb.ST_STARTED.equals(s.status);
        if (v.refundOpen) v.deadline = v.refundTx.isEmpty() ? "Refund is open — it runs automatically; tap Refund now to send it at once." : "Refund sent — waiting for it to confirm.";
        else if (waiting && now < d.respondBy) v.deadline = "Maker must lock by " + when(d, d.respondBy) + " (" + left(d, d.respondBy - now) + ").";
        else if (waiting) v.deadline = "Maker did not lock in time. Your refund opens at " + when(d, d.refundAt) + " (" + left(d, d.refundAt - now) + ") and runs automatically, app open or not.";
        if (waiting || v.refundOpen) v.refundLabel = v.refundOpen ? "Refund now" : "Refund at " + when(d, d.refundAt);
        return v;
    }
    private static String when(Deadlines d, long at) { return d.blocks ? "block " + at : clock(at); }
    private static String left(Deadlines d, long n) {
        long mins = d.blocks ? (n * 50 + 59) / 60 : (n + 59) / 60;
        return (d.blocks ? n + " blocks, about " : "in ") + mins + " min";
    }

    /** Taker: once the maker's respond-by deadline passes with no counter-leg, say so ONCE (and when the refund opens). */
    void noteTimeouts(int minimaBlock) {
        long now = ethNowSoft();
        for (SwapDb.Swap s : db.allSwaps()) {
            if (!SwapDb.ST_STARTED.equals(s.status)) continue;
            Deadlines d = deadlines(s);
            if (d == null || (d.blocks ? minimaBlock : now) < d.respondBy || db.hasEvent(s.hash, SwapDb.EV_TIMEOUT)) continue;
            db.logEvent(s.hash, SwapDb.EV_TIMEOUT, "", "", "");
            final String when = d.blocks ? "block " + d.refundAt : clock(d.refundAt);
            SwapLog.w("maker timeout " + s.hash + " — refund opens " + when);
            ui.post(() -> { notifier.notify("Maker did not respond in time",
                    "Your " + s.sellAmount + " " + com.eurobuddha.atomix.TradingContext.shown(s.sellToken) + " refunds automatically after " + when + ", app open or not. Swap " + s.hash);
                    notifier.onSwapsChanged(); });
        }
    }
    static String clock(long unix) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("HH:mm:ss z", java.util.Locale.ROOT);
        return f.format(new java.util.Date(unix * 1000));
    }

    /** User asked for the refund now. Answers (on the UI thread) exactly why not yet; otherwise clears the retry
     *  window and runs a settlement pass at once — the same refund path the background service runs. */
    public void refundNow(String hash, java.util.function.Consumer<String> answer) {
        submitIo(() -> { final String msg = refundNowBlocking(hash); ui.post(() -> answer.accept(msg)); });
    }
    String refundNowBlocking(String hash) {
        SwapDb.Swap s = hash == null ? null : db.getSwap(MinimaHtlc.normKey(hash));
        if (s == null) return "No such swap on this device.";
        if (SwapDb.ST_REFUNDED.equals(s.status) || SwapDb.ST_COMPLETE.equals(s.status)) return "This swap is already " + s.status.toLowerCase(java.util.Locale.ROOT) + ".";
        Deadlines d = deadlines(s);
        if (d == null) return "Only a swap you started has a refund of your own lock.";
        if (d.blocks) {
            int b = lastMinimaBlock;
            if (b <= 0 || b < d.refundAt) return "Your lock refunds at block " + d.refundAt
                    + (b > 0 ? " (" + (d.refundAt - b) + " blocks, about " + ((d.refundAt - b) * 50 / 60) + " min, from now)." : ".") + " It then refunds automatically.";
        } else {
            long now = ethNowSoft();
            if (now < d.refundAt) return "The Ethereum contract only accepts a refund after " + clock(d.refundAt) + " ("
                    + ((d.refundAt - now + 59) / 60) + " min from now). It then refunds automatically, app open or not.";
        }
        ethAttempt.remove("refundE:" + s.hash);
        if (ready()) poll(); else pollEthOnly();
        return "Refunding now — you'll get a notification with the transaction id.";
    }

    /** Settlement with no Minima node (unpaired / node app closed): an ETH refund or withdraw needs only Ethereum. */
    public void pollEthOnly() {
        if (rpc == null || net == null || !wallet.ready()) return;
        submitIo(() -> {
            try {
                EthHtlc eth = new EthHtlc(rpc, wallet.creds(), net);
                for (SwapDb.Swap s : db.allSwaps()) {
                    if ((SwapDb.ST_REFUNDED.equals(s.status) || SwapDb.ST_COMPLETE.equals(s.status) || SwapDb.ST_ERROR.equals(s.status))
                            && !ethLegUnproven(s)) continue;
                    try { checkEthContractFor(eth, s, myEth()); } catch (Exception e) { SwapLog.w("ethOnly " + s.hash + ": " + e.getMessage()); }
                    repriceMyEthLock(eth, s);   // 8 Nov: an unpaired node's stuck lock is re-priced / cancelled too
                }
                SwapLog.skip("ethPass", "eth-only pass (node not ready)");
            } catch (Exception e) { SwapLog.w("ethOnly: " + e.getMessage()); }
        });
    }
    public SwapDb db() { return db; }
    public void shutdown() {
        sweepsStopped = true;
        releaseSweepHoldsOnTeardown();
        synchronized (GAS_SHARES) { GAS_SHARES.removeIf(g -> g.owner == this); }   // third review of 0.2.73, F9: an Activity torn down mid-sweep frees its gas now, not at the TTL
        for (Runnable task : io.shutdownNow()) if (task instanceof IoTask) ((IoTask) task).cancelQueued();
        // A buy part waiting on its notice is interrupted: it locks nothing (tellMaker answers "interrupted").
        for (Runnable task : starts.shutdownNow()) if (task instanceof IoTask) ((IoTask) task).cancelQueued();
    }

    private boolean ready() { return rpc != null && net != null && wallet.ready() && myMinimaPk != null && minima.ready(); }
    private String myEth() { return wallet.address(); }

    // ============================================================ initiate (user-driven)

    /** I give mxUSDT, want an ERC20 token. I lock mxUSDT FIRST (block+144) and generate the secret. */
    public void startMinimaToErc20(Order maker, String sellMinima, String tokenSymbol, String buyTokenAmount, StartCb cb) {
        startMinimaToErc20(maker, sellMinima, tokenSymbol, buyTokenAmount, false, cb);
    }

    /** As above, with the OTC bit: {@code otc=true} sets HTLC state[7]=TRUE so the ladder auto-responder skips it
     *  and only the negotiated OTC responder locks the counter-leg. */
    public void startMinimaToErc20(Order maker, String sellMinima, String tokenSymbol, String buyTokenAmount, boolean otc, StartCb result) {
        startMinimaToErc20(maker, sellMinima, tokenSymbol, buyTokenAmount, otc, com.eurobuddha.atomix.TradingContext.active(), result);
    }

    void startMinimaToErc20(Order maker, String sellMinima, String tokenSymbol, String buyTokenAmount, boolean otc, com.eurobuddha.atomix.TradingContext market, StartCb result) {
        startMinimaToErc20(maker, sellMinima, tokenSymbol, buyTokenAmount, otc, market, null, null, result);
    }

    /** 0.2.53: one part of a SELL SWEEP, locked from exactly {@code coinIds} (whole coins worth {@code coinsTotal}, change
     *  back to me) instead of the node's own coin choice, so parts can lock in parallel without ever sharing a coin.
     *  Every check of the single sell applies unchanged ($1 minimum, gas, market, halt, the refused-lock rule). The
     *  reservation is per coin ({@link #SELL_PINNED}), beside the single sell's "sell" marker: refused while any of these
     *  coins is reserved by another part or a responder lock, or while a single sell, a consolidation or a split runs.
     *  The coins come from {@link #sellSweep}'s plan (or a host's, via {@link #planSellFunding}). */
    public void startMinimaToErc20(Order maker, String sellMinima, String tokenSymbol, String buyTokenAmount,
                                   java.util.List<String> coinIds, String coinsTotal, StartCb result) {
        if (coinIds == null || coinIds.isEmpty() || coinsTotal == null) { result.err("No coins chosen for this part"); return; }
        startMinimaToErc20(maker, sellMinima, tokenSymbol, buyTokenAmount, false, com.eurobuddha.atomix.TradingContext.active(),
                new java.util.ArrayList<>(coinIds), coinsTotal, result);
    }

    private void startMinimaToErc20(Order maker, String sellMinima, String tokenSymbol, String buyTokenAmount, boolean otc,
                                    com.eurobuddha.atomix.TradingContext market, java.util.List<String> pinned, String pinnedTotal, StartCb result) {
        if (halted()) { result.err(haltError()); return; }
        if (!ready()) { result.err("Not ready"); return; }
        if (market == null || market != com.eurobuddha.atomix.TradingContext.active() || !market.tokenId.equalsIgnoreCase(minima.activeToken())) { result.err(OtcController.MARKET_ERROR); return; }
        if (!otc && (maker == null || maker.market != market)) { result.err(SwapOrderBook.MARKET_ERROR); return; }
        // Take minimum ($1 of USDT, owner 30 Nov 2026): a pure calculation, synchronous, before the gas check and before
        // the "sell" reservation — nothing is reserved, recorded or locked for a swap this small.
        final String tooSmall = Order.takeStartError(buyTokenAmount);
        if (tooSmall != null) { result.err(tooSmall); return; }
        // M3: a responder burst-lock (or a coin-split) draws mxUSDT from the SAME coin pool that this
        // user-initiated node-auto-select lock does; both could pick the same coin → one tx is rejected as a
        // double-spend (fund-safe) but can leave a phantom LOCKED row. Decline briefly while a responder lock or
        // split is in flight so the user just retries a moment later instead of racing it.
        final EthNet.Token token = net.token(tokenSymbol);
        if (token == null) { result.err("Unknown token " + tokenSymbol); return; }
        // The seller locks on Minima first and needs Ethereum gas only later, to withdraw the USDT: checked NOW, before
        // the lock, so a wallet with no ETH is told at once and no coin waits two hours for its refund. From the reading
        // every poll refreshes (this path must stay synchronous: its reservations are taken on the caller's thread).
        final Object gasShare = takeStartShare(false);
        final String noGas = startGasShortfallSeen(false, gasShare);
        if (noGas != null) { endStartShare(gasShare, false); submitIo(this::readStartGas); result.err(noGas); return; }   // re-read now: a retry after funding passes
        final String markKey = pinned == null ? "sell" : "sell:" + java.util.UUID.randomUUID();
        final long sellMark;
        synchronized (CP_LOCKING) {
            initiatorStarting();   // ages out a "sell" marker whose callback was lost, so it cannot wedge selling
            long mark = 0;
            if (pinned == null) {
                if (cpInFlight.isEmpty() && !isSplitting() && !isConsolidating() && !sellPinnedHeld()) mark = markStart("sell");
            } else if (!isSplitting() && !isConsolidating() && !inflight.contains("sell") && pinnable(pinned)) {
                mark = markStart(markKey);
                if (mark != 0) for (String c : pinned) SELL_PINNED.put(c, mark + START_MARKER_TTL_MS);   // held while this start runs; a lost callback ages out with its marker
            }
            if (mark == 0) { endStartShare(gasShare, false); result.err("Wallet busy — wait for the current lock or consolidation"); return; }
            sellMark = mark;
        }
        // pinned: on any outcome the lock provably did not post, the coins are free at once; after an unknown outcome
        // they stay reserved for CP_LOCK_TIMEOUT_SECS; after a posted lock they are spent in the mempool, which every coin
        // read excludes (checkmempool:true), so they are freed too.
        final boolean[] lockSent = {false};
        final StartCb cb = new StartCb() {
            public boolean onPrepared(String hash) { return result.onPrepared(hash); }
            public void ok(String hash) { synchronized (CP_LOCKING) { clearStart(markKey, sellMark); unpin(pinned, false); } endStartShare(gasShare, true); result.ok(hash); }
            public void err(String error) {
                synchronized (CP_LOCKING) { clearStart(markKey, sellMark); unpin(pinned, lockSent[0]); }
                endStartShare(gasShare, false);
                result.err(error);
            }
        };
        final String reqToken = "ETH:" + token.address;
        minima.generateSecret(new MinimaHtlc.SecretCb() {
            @Override public void ok(String secret, String hash) {
                if (market != com.eurobuddha.atomix.TradingContext.active()) { cb.err(OtcController.MARKET_ERROR); return; }
                minima.currentBlock(new MinimaHtlc.BlockCb() {
                    @Override public void ok(int block) {
                        if (market != com.eurobuddha.atomix.TradingContext.active()) { cb.err(OtcController.MARKET_ERROR); return; }
                        final int timelock = block + TIMELOCK_BLOCKS;
                        // M2: record the secret + swap row BEFORE the lock broadcast (parity with
                        // startErc20ToMinima). If lock() mines but its response is lost, the secret + row survive
                        // so the swap can still be claimed; the chain-scan refund (scanMyHtlcByKey →
                        // checkExpiredMinima) reclaims the coin at the timelock regardless of the DB. A row whose
                        // broadcast never landed is a harmless phantom (no coin at the HTLC address for this hash
                        // → no responder engages, nothing to refund).
                        SwapDb.Swap s = baseSwap(hash, "INITIATOR", "MINIMA_TO_ERC20",
                                market.coinLabel, sellMinima, tokenSymbol, buyTokenAmount, maker.ethAddress);
                        s.myTimelock = timelock; s.myLegIsMinima = true; s.status = SwapDb.ST_STARTED;
                        try {
                            if (!prepareUnlessHandedOver(s, secret, buyTokenAmount, reqToken)) { cb.err(haltError()); return; }
                            if (!cb.onPrepared(hash)) {
                                cb.err("The swap lock was not submitted because recovery data could not be saved."); return;
                            }
                        } catch (RuntimeException storageFailure) {
                            cb.err("The swap lock was not submitted because recovery data could not be saved."); return;
                        }
                        notifier.onSwapsChanged();
                        MinimaHtlc.PostCb posted = new MinimaHtlc.PostCb() {
                            @Override public void ok(String txpowid) {
                                db.logEvent(hash, SwapDb.EV_STARTED, "minima", sellMinima, txpowid);
                                cb.ok(hash);
                            }
                            // Any outcome that may have posted (timeout, lost reply, uncertain): the row stays open.
                            // lockFromCoins (pinned) tags every txnpost failure "POSTED:"; any other error of it came
                            // before txnpost, the only command that broadcasts, so nothing was posted: a refusal.
                            @Override public void err(String m) {
                                if (pinned != null && m != null && !m.startsWith("POSTED:")) refused(m); else cb.err(m);
                            }
                            // 0.2.52: the node DEFINITELY refused (MinimaHtlc.definiteRefusal) — close the row now.
                            @Override public void refused(String m) { lockSent[0] = false; closeRefusedLock(hash, m); cb.err(m); }
                        };
                        lockSent[0] = true;
                        if (pinned == null) minima.lock(sellMinima, buyTokenAmount, token.address, maker.minimaPublicKey,
                                myEth(), hash, timelock, otc ? "TRUE" : "FALSE", posted);
                        else minima.lockFromCoins(pinned, pinnedTotal, sellMinima, buyTokenAmount, token.address, maker.minimaPublicKey,
                                myEth(), hash, timelock, otc ? "TRUE" : "FALSE", () -> market == com.eurobuddha.atomix.TradingContext.active(), posted);
                    }
                    @Override public void err(String m) { cb.err(m); }
                });
            }
            @Override public void err(String m) { cb.err(m); }
        });
    }

    /** The note of an {@link SwapDb#EV_NEVER_LOCKED} written for a Minima lock the node refused; the node's words follow. */
    static final String REFUSED_NOTE = "the node refused the lock, nothing was posted: ";

    /** 0.2.52: the node DEFINITELY refused my Minima lock ({@link MinimaHtlc.PostCb#refused}). The row and secret were
     *  written before the send (M2), so without this it waited "for the maker" forever (live 30 Nov 2026: part 2 of a
     *  sweep, "send: Insufficient funds.. you only have 95.68826522 require:110.092292"). Same vocabulary as the
     *  Ethereum never-locked rule: the evidence event first, then ERROR. Only a STARTED row with no acknowledged lock. */
    private void closeRefusedLock(String hash, String nodeWords) {
        SwapDb.Swap cur = db.getSwap(hash);
        if (cur == null || !SwapDb.ST_STARTED.equals(cur.status) || db.hasEvent(hash, SwapDb.EV_STARTED)
                || db.hasEvent(hash, SwapDb.EV_NEVER_LOCKED)) return;
        db.logEvent(hash, SwapDb.EV_NEVER_LOCKED, "minima", "", REFUSED_NOTE + nodeWords);
        db.setSwapStatus(hash, SwapDb.ST_ERROR);
        SwapLog.w("swap " + hash + ": " + REFUSED_NOTE + nodeWords);
        notifier.onSwapsChanged();
    }

    /** What a swap card / report says about a row closed as never locked, or null: the node's own words when it refused
     *  the lock, otherwise that no lock was ever found on chain (the full evidence is in the inspect report). */
    public static String neverLockedReason(java.util.List<SwapDb.Event> events) {
        if (events == null) return null;
        for (SwapDb.Event e : events) {
            if (!SwapDb.EV_NEVER_LOCKED.equals(e.event)) continue;
            String note = e.note == null ? "" : e.note;
            if (note.startsWith(REFUSED_NOTE))
                return "Nothing was ever locked. The node refused the lock: " + note.substring(REFUSED_NOTE.length());
            if (note.startsWith(UNTOLD_NOTE))
                return "Nothing was ever locked. The maker could not be told about this buy: " + note.substring(UNTOLD_NOTE.length());
            return "Nothing was ever locked. No lock for this swap was found on chain, well past its timelock.";
        }
        return null;
    }

    /** I give an ERC20 token, want mxUSDT. I lock the ERC20 FIRST (now+7200s) and generate the secret. */
    public void startErc20ToMinima(Order maker, String tokenSymbol, String sellTokenAmount, String buyMinima, StartCb cb) {
        startErc20ToMinima(maker, tokenSymbol, sellTokenAmount, buyMinima, false, cb);
    }

    // ---- 0.2.73: a buy tells its maker BEFORE its USDT locks (owner, 7 Dec 2026: "send the buy's maker notice BEFORE the
    // USDT lock") ----
    // Before, the USDT locked first and the notice followed; a notice that then failed left USDT nobody would answer
    // waiting two hours for its refund, so a buy sweep had to run one part at a time and stop at the first untold maker.
    // Now: the row and secret are recorded, the notice goes out, and the USDT locks only once the node ACCEPTED that very
    // notice (a txpowid; a pending or uncertain reply is never success). A maker that cannot be told means no lock. The wire
    // is unchanged, so an older maker still completes: it already re-reads an announced hash's contract every poll until
    // the lock appears (Android 0.2.72 and earlier, atomix-mds responder.js). Agreed with the JS AtomiX (sweep-js, 7 Dec).

    /** Tells the maker about one buy. UI thread. {@code sent}: the node accepted the notice (its txpowid). {@code failed}:
     *  anything else, in words — refused, pending, uncertain, no contact id. Exactly one of them, at most once. */
    public interface TakeNotice {
        void send(String hash, java.util.function.Consumer<String> sent, java.util.function.Consumer<String> failed);
        /** Review of 0.2.73 (medium): asked once the notice was accepted, right before the USDT lock — does the maker still
         *  take this part (live, and its CURRENT level covers this part's price and size)? null = yes; else why not, and
         *  nothing is locked. Blocking, called off the UI thread; the host bounds its own wait. Default: no re-check. */
        default String stillTakes() { return null; }
    }

    /** The most a buy waits for its notice's answer; past it the notice counts as not sent and nothing is locked. */
    public static final long NOTICE_WAIT_MS = 240_000;
    /** The longest a notice may stand before its USDT lock is broadcast; past it the part is not locked (the maker drops
     *  an announced hash whose lock never appears after {@link #NOTICE_NO_LOCK_TTL_MS}). Agreed wire rule with the JS. */
    public static final long NOTICE_TO_LOCK_MAX_MS = 600_000;
    /** The note of the {@link SwapDb#EV_NEVER_LOCKED} a buy whose maker could not be told is closed with. */
    static final String UNTOLD_NOTE = "the maker could not be told, so no USDT was locked: ";

    /** A buy that tells {@code notice} first (null = the old order: lock, then the host tells; OTC deals use that). */
    public void startErc20ToMinima(Order maker, String tokenSymbol, String sellTokenAmount, String buyMinima, TakeNotice notice, StartCb cb) {
        startErc20ToMinima(maker, tokenSymbol, sellTokenAmount, buyMinima, false, com.eurobuddha.atomix.TradingContext.active(), notice, cb);
    }

    /** Blocking (start thread): send the notice on the UI thread and wait. null = accepted, else why not. {@code acceptedAt}
     *  gets the {@link #noticeClock} time the node's acceptance arrived (inside the callback, not after the wait). */
    private String tellMaker(TakeNotice notice, String hash, java.util.concurrent.atomic.AtomicLong acceptedAt) {
        final String accepted = "";   // marker: the node took the notice
        final java.util.concurrent.atomic.AtomicReference<String> answer = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        boolean posted = ui.post(() -> {
            try {
                notice.send(hash, txpow -> { if (answer.compareAndSet(null, accepted)) { acceptedAt.set(noticeClock.getAsLong()); done.countDown(); } },
                        m -> { if (answer.compareAndSet(null, m == null || m.isEmpty() ? "refused" : m)) done.countDown(); });
            } catch (RuntimeException e) {
                if (answer.compareAndSet(null, String.valueOf(e.getMessage()))) done.countDown();
            }
        });
        if (!posted) return "the app is closing";
        String timedOut = "no answer from the node within " + (NOTICE_WAIT_MS / 1000) + " s";
        try { done.await(NOTICE_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); timedOut = "interrupted"; }
        // A late answer loses to the timeout: the notice may still post, but this part locks nothing (the maker drops it).
        answer.compareAndSet(null, timedOut);
        String a = answer.get();
        return accepted.equals(a) ? null : a;
    }

    /** The buy's row was recorded but its maker was not told: nothing was or will be locked. Same vocabulary as a
     *  refused Minima lock (the evidence event, then ERROR). */
    private void closeUntold(String hash, String why) {
        try {
            if (!db.hasEvent(hash, SwapDb.EV_NEVER_LOCKED)) db.logEvent(hash, SwapDb.EV_NEVER_LOCKED, "eth", "", UNTOLD_NOTE + why);
            db.setSwapStatus(hash, SwapDb.ST_ERROR);
        } catch (RuntimeException storage) { SwapLog.w("buy " + hash + ": could not close the untold row: " + storage.getMessage()); }
        SwapLog.w("buy " + hash + ": " + UNTOLD_NOTE + why);
        ui.post(notifier::onSwapsChanged);
    }

    /** A buy that was not locked because its maker was not told (or the lock could not follow in time). Its row is
     *  closed as never locked; the message is what the person reads, and starts with {@link #NOT_STARTED_PREFIX}. */
    static final class Untold extends Exception { Untold(String m) { super(m); } }

    /** TEST SEAM: the clock of the notice-to-lock rule. */
    static java.util.function.LongSupplier noticeClock = System::currentTimeMillis;

    /** The notice-then-lock step of a buy (package-private for tests). {@code notice} null: just {@code lock} under the
     *  engine's own authorization (the old order — OTC deals, whose LP is told by EXECUTE). Otherwise tell the maker; then
     *  the maker must still take this part ({@link TakeNotice#stillTakes}), and {@code lock} runs under an authorization
     *  the Ethereum journal checks before signing and before broadcast: market and halt unchanged, the engine not shut
     *  down, and no more than {@link #NOTICE_TO_LOCK_MAX_MS} since the node ACCEPTED the notice (review of 0.2.73: the
     *  deadline was read once, right after the wait, so a lock queued behind the shared journal could still go out late).
     *  Any refusal closes the row as never locked and throws {@link Untold}: nothing was or will be locked (a refusal in
     *  the journal is raised before this lock's bytes are broadcast). {@code lock}'s other exceptions pass through (its
     *  broadcast may or may not have gone out). */
    String tellThenLock(TakeNotice notice, String hash, com.eurobuddha.atomix.TradingContext market,
                        java.util.function.Function<java.util.function.BooleanSupplier, java.util.concurrent.Callable<String>> lock) throws Exception {
        if (notice == null) return lock.apply(() -> !halted() && market == com.eurobuddha.atomix.TradingContext.active()).call();
        final java.util.concurrent.atomic.AtomicLong acceptedAt = new java.util.concurrent.atomic.AtomicLong();
        final String untold = tellMaker(notice, hash, acceptedAt);
        if (untold != null) { closeUntold(hash, untold); throw new Untold(untoldMessage(untold)); }
        final String moved = notice.stillTakes();
        if (moved != null) {
            closeUntold(hash, "the maker was told, but no longer takes this part: " + moved);
            throw new Untold(NOT_STARTED + "The maker no longer takes this part: " + moved + ".");
        }
        // Re-review of 0.2.73 (7): the maker's re-check is only as good as its age — the lock must also leave within
        // MAKER_RECHECK_MAX_MS of it (checked where the journal checks: before signing, before broadcast).
        final long checkedAt = noticeClock.getAsLong();
        final java.util.function.BooleanSupplier inTime = () -> !halted() && !starts.isShutdown()
                && market == com.eurobuddha.atomix.TradingContext.active()
                && noticeClock.getAsLong() - acceptedAt.get() <= NOTICE_TO_LOCK_MAX_MS
                && noticeClock.getAsLong() - checkedAt <= MAKER_RECHECK_MAX_MS;
        if (!inTime.getAsBoolean()) throw untoldLate(hash, market, acceptedAt.get());
        try { return lock.apply(inTime).call(); }
        catch (IllegalStateException refused) {
            if (!EthTx.SESSION_CHANGED.equals(refused.getMessage())) throw refused;
            throw untoldLate(hash, market, acceptedAt.get());
        }
    }

    /** The longest a told buy's lock may follow the maker's re-check ({@link TakeNotice#stillTakes}). */
    static final long MAKER_RECHECK_MAX_MS = 120_000;

    /** The told buy's lock was refused by its authorization: the row is closed as never locked; why, in words. */
    private Untold untoldLate(String hash, com.eurobuddha.atomix.TradingContext market, long acceptedAt) {
        final String why = halted() ? haltError() : market != com.eurobuddha.atomix.TradingContext.active() ? OtcController.MARKET_ERROR
                : starts.isShutdown() ? "the app stopped before the lock went out"
                : noticeClock.getAsLong() - acceptedAt > NOTICE_TO_LOCK_MAX_MS
                        ? "the lock could not go out within " + (NOTICE_TO_LOCK_MAX_MS / 1000) + " s of the notice"
                        : "the lock could not go out within " + (MAKER_RECHECK_MAX_MS / 1000) + " s of the maker's re-check";
        closeUntold(hash, "the maker was told, but " + why);
        return new Untold(NOT_STARTED + (halted() || market != com.eurobuddha.atomix.TradingContext.active() ? why
                : "The maker was told, but " + why + ", so no USDT was locked."));
    }

    /** What the person is told when a buy's maker could not be told. */
    static String untoldMessage(String why) {
        return NOT_STARTED + "The maker could not be told about this buy (" + why + "), so no USDT was locked.";
    }

    /** A buy start runs on its own thread so every part of a sweep reaches the signing queue at once (the engine's io pool
     *  has two threads and also carries the polls). One per part at most: a sweep has at most Order.MAX_LEVELS parts. */
    private final ExecutorService starts = Executors.newFixedThreadPool(Order.MAX_LEVELS);

    /** Instigator side: on an AGREED OTC deal, start the HTLC swap against the LP with otc=TRUE. Direction is
     *  derived from the LP's side; amounts from the negotiated terms (USDT = amount × price, at 6-dp). Returns the
     *  hashlock via cb — the caller then sends an EXECUTE message so the LP responds against this exact hash. */
    public void executeOtcDeal(OtcDb.Deal deal, StartCb cb) {
        if (!OtcController.validDeal(deal)) { cb.err("enter amount + price"); return; }
        final com.eurobuddha.atomix.TradingContext market = deal == null ? null : deal.market();
        if (market == null || market != com.eurobuddha.atomix.TradingContext.active()
                || !market.tokenId.equalsIgnoreCase(minima.activeToken())) {
            cb.err(OtcController.MARKET_ERROR); return;
        }
        Order lp = new Order();
        lp.minimaPublicKey = deal.peerMinimaPk;
        lp.ethAddress = deal.peerEthAddr;
        lp.commsPublicId = deal.peerCommsId;
        String usdt = dec(deal.amount).multiply(dec(deal.price)).setScale(6, java.math.RoundingMode.DOWN).toPlainString();
        if (OtcOffer.LP_SELLS_MINIMA.equals(deal.side))
            startErc20ToMinima(lp, "USDT", usdt, deal.amount, true, market, cb);   // LP sells mxUSDT → I BUY: lock USDT
        else
            startMinimaToErc20(lp, deal.amount, "USDT", usdt, true, market, cb);    // LP buys mxUSDT → I SELL: lock mxUSDT
    }

    /** As above, with the OTC bit: {@code otc=true} sets the ETH contract's otc flag so the ladder auto-responder
     *  skips it and only the negotiated OTC responder locks the counter-leg. */
    public void startErc20ToMinima(Order maker, String tokenSymbol, String sellTokenAmount, String buyMinima, boolean otc, StartCb cb) {
        startErc20ToMinima(maker, tokenSymbol, sellTokenAmount, buyMinima, otc, com.eurobuddha.atomix.TradingContext.active(), cb);
    }

    void startErc20ToMinima(Order maker, String tokenSymbol, String sellTokenAmount, String buyMinima, boolean otc, com.eurobuddha.atomix.TradingContext market, StartCb result) {
        startErc20ToMinima(maker, tokenSymbol, sellTokenAmount, buyMinima, otc, market, null, result);
    }

    void startErc20ToMinima(Order maker, String tokenSymbol, String sellTokenAmount, String buyMinima, boolean otc,
                            com.eurobuddha.atomix.TradingContext market, TakeNotice notice, StartCb result) {
        if (halted()) { result.err(haltError()); return; }
        if (!ready()) { result.err("Not ready"); return; }
        if (market == null || market != com.eurobuddha.atomix.TradingContext.active() || !market.tokenId.equalsIgnoreCase(minima.activeToken())) { result.err(OtcController.MARKET_ERROR); return; }
        if (!otc && (maker == null || maker.market != market)) { result.err(SwapOrderBook.MARKET_ERROR); return; }
        // Take minimum ($1 of USDT): before the busy marker, the secret, the gas and MINIMA checks — nothing reserved or locked.
        final String tooSmall = Order.takeStartError(sellTokenAmount);
        if (tooSmall != null) { result.err(tooSmall); return; }
        final EthNet.Token token = net.token(tokenSymbol);
        if (token == null) { result.err("Unknown token " + tokenSymbol); return; }
        // Mark the start busy until its callback (initiatorStarting) — the handover must not answer OK in between.
        final String busy = "buy:" + java.util.UUID.randomUUID();
        final long busyMark = markStart(busy);
        final Object gasShare = takeStartShare(true);
        final StartCb cb = new StartCb() {
            public boolean onPrepared(String hash) { return result.onPrepared(hash); }
            public void ok(String hash) { clearStart(busy, busyMark); endStartShare(gasShare, true); result.ok(hash); }
            public void err(String error) { clearStart(busy, busyMark); endStartShare(gasShare, false); result.err(error); }
        };
        // M1: request the mxUSDT at the 6dp trade grain. The responder locks grain(amount) (6dp), so a >6dp
        // request would be locked SHORT and the initiator's strict want>got check (amountTokenOk) would refuse
        // to claim → the whole deal mutual-refunds. Quantizing the request here makes it exactly fillable.
        final String reqMinima = MinimaHtlc.grain(buyMinima);
        minima.generateSecret(new MinimaHtlc.SecretCb() {
            @Override public void ok(String secret, String hash) {
                if (market != com.eurobuddha.atomix.TradingContext.active()) { cb.err(OtcController.MARKET_ERROR); return; }
                submitStart(notice != null, () -> {
                    try {
                        if (market != com.eurobuddha.atomix.TradingContext.active()) { ui.post(() -> cb.err(OtcController.MARKET_ERROR)); return; }
                        final String noGas = ethShortForStart(true, gasShare);
                        if (noGas != null) { ui.post(() -> cb.err(noGas)); return; }
                        final String noMinima = noticeMinimaForStart();
                        if (noMinima != null) { ui.post(() -> cb.err(noMinima)); return; }
                        Credentials creds = wallet.creds();
                        EthHtlc eth = new EthHtlc(rpc, creds, net, () -> !halted() && market == com.eurobuddha.atomix.TradingContext.active());
                        BigInteger sellRaw = parseUnits(sellTokenAmount, token.decimals);
                        BigInteger reqRaw = parseUnits(reqMinima, 18);
                        ensureAllowanceBlocking(eth, token.address, sellRaw);
                        // F2: base the timelock on CHAIN time (what the vault enforces), not the device clock.
                        final long timelock = ethChainNow() + TIMELOCK_SECS;
                        if (market != com.eurobuddha.atomix.TradingContext.active()) { ui.post(() -> cb.err(OtcController.MARKET_ERROR)); return; }
                        // CR-1: record the secret + swap row SYNCHRONOUSLY (on this io thread) BEFORE the lock
                        // broadcast. These were posted to the UI thread, but a busy or destroyed main thread can
                        // DROP the post while newContract has already mined — and there is NO contractsAsSender
                        // discovery scan, so a mined contract with no DB row is USDT stranded in the vault with no
                        // in-app recovery. Written before the broadcast, checkEthContractFor finds the row in
                        // db.allSwaps() and refunds at timelock even if the broadcast response is lost. A row whose
                        // broadcast never landed is a harmless phantom (getContract → null → no-op). Only the UI
                        // callback goes to ui.post.
                        SwapDb.Swap s = baseSwap(hash, "INITIATOR", "ERC20_TO_MINIMA",
                                tokenSymbol, sellTokenAmount, market.coinLabel, reqMinima, maker.minimaPublicKey);
                        s.myTimelock = timelock; s.myLegIsMinima = false; s.status = SwapDb.ST_STARTED;
                        s.contractId = EthHtlc.contractId(hash);
                        try {
                            if (!prepareUnlessHandedOver(s, secret, reqMinima, "minima")) { final String why = haltError(); ui.post(() -> cb.err(why)); return; }
                            if (!cb.onPrepared(hash)) {
                                ui.post(() -> cb.err("The swap lock was not submitted because recovery data could not be saved.")); return;
                            }
                        } catch (RuntimeException storageFailure) {
                            ui.post(() -> cb.err("The swap lock was not submitted because recovery data could not be saved.")); return;
                        }
                        ui.post(notifier::onSwapsChanged);
                        final String txhash;
                        try {
                            txhash = tellThenLock(notice, hash, market, auth -> () -> new EthHtlc(rpc, creds, net, auth).newContract(myMinimaPk, maker.ethAddress, hash,
                                    BigInteger.valueOf(timelock), token.address, sellRaw, reqRaw, otc));
                        } catch (Untold untold) { ui.post(() -> cb.err(untold.getMessage())); return; }
                        db.logEvent(hash, SwapDb.EV_STARTED, "ETH:" + token.address, sellTokenAmount, txhash);
                        ui.post(() -> cb.ok(hash));
                    } catch (Exception e) {
                        ui.post(() -> cb.err(e.getMessage()));
                    }
                }, () -> ui.post(() -> cb.err("Engine stopped — try again")));   // Review MINOR: don't drop cb on shutdown
            }
            @Override public void err(String m) { cb.err(m); }
        });
    }

    /**
     * Is MY first-leg lock for {@code hash} visible ON-CHAIN yet? Read-only. buy (myLegIsMinima=false) → the
     * ETH HTLC contract reads back with a non-zero amount; sell → my Minima HTLC coin (state[5]==hash) exists.
     * Used to gate a market sweep so the next (worse-priced) leg starts ONLY once the current best leg is
     * actually locked in — and so a dropped leg halts the sweep instead of executing the worse one.
     */
    public void confirmMyLock(String hash, boolean myLegIsMinima, ConfirmCb cb) {
        if (myLegIsMinima) {
            // My own lock, found by its hashlock at coinage:1 — one confirmation already spends the inputs, so
            // the next sweep leg can't re-select them. Reliable state-filter scan (not relevant:true).
            minima.scanHtlcByHash(hash, 1, HTLC_SCAN_DEPTH, arr -> {
                boolean found = false;
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject c = arr.optJSONObject(i);
                    if (c != null && isMyOwnedKey(MinimaHtlc.stateAt(c, 0)) && sameHash(MinimaHtlc.stateAt(c, 5), hash)) { found = true; break; }
                }
                final boolean f = found;
                ui.post(() -> cb.done(f));
            }, e -> ui.post(() -> cb.done(false)));
        } else {
            if (io.isShutdown()) return;   // engine torn down (Activity destroyed) — the sweep is already abandoned
            try {
                io.execute(() -> {
                    boolean ok = false;
                    try {
                        EthHtlc eth = new EthHtlc(rpc, wallet.creds(), net);
                        EthHtlc.Contract c = eth.getContract(EthHtlc.contractId(hash));
                        ok = c != null && c.amount != null && c.amount.signum() > 0;
                    } catch (Exception ignore) {}
                    final boolean f = ok;
                    ui.post(() -> cb.done(f));
                });
            } catch (java.util.concurrent.RejectedExecutionException ignore) { /* shut down mid-call — drop */ }
        }
    }

    private static boolean sameHash(String a, String b) {
        if (a == null || b == null) return false;
        a = a.trim(); b = b.trim();
        if (a.regionMatches(true, 0, "0x", 0, 2)) a = a.substring(2);
        if (b.regionMatches(true, 0, "0x", 0, 2)) b = b.substring(2);
        return !a.isEmpty() && a.equalsIgnoreCase(b);
    }

    // ============================================================ inspect (live diagnostic for one swap)

    /** Probe both legs on-chain for one swap and report a plain-language status (why it's stuck / where it is). */
    public void inspect(String hash, InspectCb cb) {
        if (!ready()) { ui.post(() -> cb.report(java.util.Collections.singletonList("Wallet/node not ready yet — open the app and wait a moment."))); return; }
        final SwapDb.Swap s = db.getSwap(hash);
        if (s == null) { ui.post(() -> cb.report(java.util.Collections.singletonList("No record of this swap."))); return; }
        // Review MINOR: if the io pool is shut down, report an error rather than silently dropping the task
        // and leaving the "inspecting…" UI hung forever.
        final Runnable onStopped = () -> ui.post(() -> cb.report(java.util.Collections.singletonList("Engine stopped — reopen the app to inspect.")));
        // Read the Minima side first (async node.cmd), then the ETH side (blocking, on io), then report.
        minima.currentBlock(new MinimaHtlc.BlockCb() {
            @Override public void ok(int block) {
                // DEEP: the whole point of inspecting a stuck swap is that it is OLD — a shallow walk-back
                // would report a fully-locked coin as "not found" (the exact lie that hid the 0.1.16 stall).
                minima.scanHtlcByHashDeep(hash, 2, REFUND_SCAN_DEPTH, coins -> {
                    JSONObject myMinimaCoin = null, counterMinimaCoin = null;
                    for (int i = 0; i < coins.length(); i++) {
                        JSONObject c = coins.optJSONObject(i);
                        if (c == null || !MinimaHtlc.normKey(MinimaHtlc.stateAt(c, 5)).equals(MinimaHtlc.normKey(hash))) continue;
                        if (isMyOwnedKey(MinimaHtlc.stateAt(c, 0))) myMinimaCoin = c;        // a coin I locked
                        if (isMyPublishKey(MinimaHtlc.stateAt(c, 4))) counterMinimaCoin = c; // a coin locked to me
                    }
                    final JSONObject myMin = myMinimaCoin, cpMin = counterMinimaCoin;
                    submitIo(() -> reportInspection(s, hash, block, myMin, cpMin, null, cb), onStopped);
                }, err -> submitIo(() -> reportInspection(s, hash, block, null, null, err, cb), onStopped));
            }
            @Override public void err(String m) { submitIo(() -> reportInspection(s, hash, -1, null, null, m, cb), onStopped); }
        });
    }

    /** [io] compose the inspection report from the Minima coins (already scanned) + a live ETH getContract read. */
    private void reportInspection(SwapDb.Swap s, String hash, int block, JSONObject myMin, JSONObject cpMin, String scanError, InspectCb cb) {
        java.util.List<String> L = new java.util.ArrayList<>();
        try {
            boolean sell = s.myLegIsMinima;
            boolean secretKnown = db.getSecret(hash) != null;
            L.add((sell ? "Sell " : "Buy ") + s.sellAmount + " " + com.eurobuddha.atomix.TradingContext.shown(s.sellToken) + " → " + s.buyAmount + " " + com.eurobuddha.atomix.TradingContext.shown(s.buyToken)
                    + "  ·  " + s.status.toLowerCase());
            L.add("Hashlock: " + hash);
            L.add("Minima lookup: " + (scanError == null ? "completed, depth " + REFUND_SCAN_DEPTH + ", minimum coin age 2"
                    : "FAILED — " + scanError + ". Leg presence is unknown; this is not evidence of a missing or spent coin."));
            if (block > 0) L.add("Node block: " + block + " · recorded refund block: " + (s.myLegIsMinima ? s.myTimelock : "not your Minima leg"));
            EthHtlc eth = new EthHtlc(rpc, wallet.creds(), net);
            final java.util.List<SwapDb.Event> events = db.getEvents(hash);
            final String neverLocked = neverLockedReason(events);

            // ---- my leg ----
            if (s.myLegIsMinima) {
                String myLeg = "• Your " + s.sellAmount + " " + com.eurobuddha.atomix.TradingContext.shown(s.sellToken) + ": ";
                if (myMin != null) {
                    int tl = parseInt(MinimaHtlc.stateAt(myMin, 3));
                    L.add(myLeg + "LOCKED — refundable at block " + tl
                            + (block > 0 ? " (~" + Math.max(0, (tl - block)) * 50 / 60 + " min)" : ""));
                } else if (neverLocked != null) {
                    L.add(myLeg + "NOT LOCKED. " + neverLocked);
                    for (SwapDb.Event e : events) if (SwapDb.EV_NEVER_LOCKED.equals(e.event)) L.add("Evidence: " + e.note);
                } else if (scanError != null) {
                    L.add(myLeg + "UNKNOWN — node lookup failed");
                } else if (SwapDb.ST_REFUNDED.equals(s.status)) {
                    L.add(myLeg + "refunded");
                } else if (SwapDb.ST_COMPLETE.equals(s.status)) {
                    L.add(myLeg + "claimed by the counterparty (complete)");
                } else {
                    // NEVER render an empty bounded scan as "spent". The lookup walks back a fixed number of
                    // blocks from the tip, so a lock that is simply OLD returns nothing while sitting perfectly
                    // unspent on chain — observed live 2026-10-01 on a 1,304-block-old lock the owner was told
                    // was "spent/claimed". Say which of the two it is, and what happens next.
                    boolean recorded = db.rememberedLockCoin(hash) != null;
                    L.add(myLeg + "not returned by the " + REFUND_SCAN_DEPTH + "-block lookup. This does NOT mean "
                            + "it was spent — the lookup only reaches " + REFUND_SCAN_DEPTH + " blocks back, so a "
                            + "lock older than that returns nothing whether or not it is still there."
                            + (recorded
                                ? " The coin was recorded when it was in range, so the refund is built from that record and does not need the scan."
                                : " No coin was recorded for this swap, so it needs manual recovery — the coin id can be read from an archive node."));
                }
            } else {
                boolean stillLocked = eth.canCollect(s.contractId);
                L.add("• Your " + s.sellAmount + " " + com.eurobuddha.atomix.TradingContext.shown(s.sellToken) + ": " + (stillLocked ? "LOCKED on Ethereum" : "claimed or refunded"));
            }

            // ---- counterparty leg ----
            // Keyed on WHOSE leg sits on which chain (myLegIsMinima), NOT on s.direction: direction names the
            // INITIATOR's flow, so for a RESPONDER row the old `sell` branch read my OWN ETH lock and reported
            // it as the counterparty's leg — "withdrawn (complete)" on a swap that was stuck. That mislabel is
            // what made the 4 frozen CLAIMING swaps look settled while 2036 MINIMA sat unclaimed.
            if (s.myLegIsMinima) {
                // counter = ERC20 to me — read by deterministic contractId (no eth_getLogs)
                EthHtlc.Contract gc = eth.getContract(EthHtlc.contractId(hash));
                if (gc == null) {
                    L.add("• Counterparty " + com.eurobuddha.atomix.TradingContext.shown(s.buyToken) + " leg: NOT FOUND yet — the maker hasn't locked it.");
                } else {
                    boolean open = !gc.withdrawn && !gc.refunded;
                    boolean claimable = open && secretKnown;
                    L.add("• Counterparty " + com.eurobuddha.atomix.TradingContext.shown(s.buyToken) + " leg: FOUND " + EthWallet.format(gc.amount, decimalsOf(gc.tokenContract), 6)
                            + " " + com.eurobuddha.atomix.TradingContext.shown(s.buyToken) + " — " + ethClaimStatus(gc, secretKnown));
                    if (claimable) L.add("The settlement poll can attempt collection, subject to amount/token validation and gas.");
                    else if (open) L.add("Waiting for the counterparty to claim the Minima leg and reveal the secret. Ethereum funds cannot be collected without it.");
                    else if (gc.refunded) L.add(myMin != null
                            ? "The counterparty refunded. Your visible Minima lock is refundable after block " + s.myTimelock + "; settlement will attempt recovery."
                            : "The counterparty refunded. No Minima lock was found to refund; the recorded submission needs on-chain verification.");
                }
            } else {
                // counter = a Minima-chain coin to me — real on-chain check of the counterparty's lock
                if (cpMin != null) {
                    L.add("• Counterparty " + com.eurobuddha.atomix.TradingContext.shown(s.buyToken) + " leg: FOUND " + MinimaHtlc.coinAmount(cpMin) + " " + com.eurobuddha.atomix.TradingContext.shown(s.buyToken) + " — "
                            + (secretKnown ? "secret known; settlement must validate and confirm the claim" : "waiting for the secret"));
                } else if (scanError != null) {
                    L.add("• Counterparty " + com.eurobuddha.atomix.TradingContext.shown(s.buyToken) + " leg: UNKNOWN — node lookup failed");
                } else {
                    L.add("• Counterparty " + com.eurobuddha.atomix.TradingContext.shown(s.buyToken) + " leg: no matching unspent coin returned — may be unposted, younger than 2 confirmations, spent/refunded, or outside available history.");
                }
            }

            L.add("• Secret: " + (secretKnown ? "known locally; collection also requires a valid matching leg" : "not revealed yet"));
            int recorded = 0;
            for (SwapDb.Event e : events) {
                if (e.note != null && MinimaHtlc.isHex(e.note)) { L.add("Recorded " + e.event + " transaction: " + e.note); recorded++; }
                String n = e.note == null ? "" : e.note.toLowerCase();
                if (n.contains("mismatch") || n.contains("invalid") || n.contains("incorrect")
                        || n.contains("too close") || n.contains("fail")) L.add("⚠ " + e.note);
            }
            L.add(recordedTxnSummary(recorded));
            if (!SwapDb.ST_COMPLETE.equals(s.status) && !SwapDb.ST_REFUNDED.equals(s.status) && neverLocked == null)
                L.add("(swaps take a few minutes — ~90s polls + 2 confirmations + on-phone PoW per step)");
        } catch (Exception e) {
            L.add("Check failed (RPC/node): " + e.getMessage());
        }
        final java.util.List<String> out = L;
        ui.post(() -> cb.report(out));
    }

    /** A missing local acknowledgement cannot distinguish an unposted write from a lost reply.
     * The swap and secret are saved before broadcast; only PostCb.ok records the transaction id. */
    static String recordedTxnSummary(int recordedCount) {
        if (recordedCount > 0) return "Recorded transactions: " + recordedCount + " (listed above).";
        return "Recorded transactions: NONE. No transaction id is recorded locally. A broadcast may have completed despite a lost reply. Check the on-chain state before retrying or deciding whether funds need recovery.";
    }

    /** Body of the "Add ETH for gas" notification. RULE 1: the wallet is named IN FULL, because this is the
     *  one surface the user reads while the swap is blocked and a truncated address cannot be pasted into a
     *  wallet. The old wording ("top up this wallet's ETH") named nothing at all — proven useless live on
     *  2026-09-20, when a maker sat on 0 ETH through five blocked swaps and the prompt never said where to send.
     *  A null address (wallet not derived yet) falls back to pointing at the Wallet tab rather than printing
     *  "null" — the address is still exactly one tap away there, never abbreviated. */
    /** The gas a TAKER must be able to pay before a swap is started. Buying (the taker locks USDT on Ethereum):
     *  approve + lock; what those two really burn leaves enough of this reserve for the refund too. Selling (the
     *  taker locks on Minima first): the later USDT withdraw. */
    static BigInteger startGasLimit(boolean takerLocksOnEthereum) {
        return takerLocksOnEthereum ? EthHtlc.GAS_APPROVE.add(EthHtlc.GAS_LOCK) : EthHtlc.GAS_WITHDRAW;
    }

    /** null when {@code haveWei} covers {@code needWei}; otherwise what the taker is told INSTEAD of starting. Said
     *  before anything is locked (owner, 30 Nov 2026: new users with an empty Ethereum wallet still started swaps
     *  that could only stall); the same full-address wording as the notification, RULE 1. */
    static String startGasShortfall(BigInteger haveWei, BigInteger needWei, String ethAddress) {
        if (haveWei == null || needWei == null || haveWei.compareTo(needWei) >= 0) return null;
        String shortEth = new BigDecimal(needWei.subtract(haveWei)).movePointLeft(18).stripTrailingZeros().toPlainString();
        return "Not started, nothing was locked. " + gasShortfallMessage(shortEth, ethAddress);
    }

    /** What the Ethereum wallet held and what one unit of gas cost when last read: {balance wei, wei per gas, read at ms}.
     *  null until the first read. Refreshed on every poll and after a refused start. */
    private volatile BigInteger[] startGasSeen;
    static final long START_GAS_MAX_AGE_MS = 10 * 60_000L;

    /** Re-review of 0.2.73 (6): set when the last reading could not learn what this wallet already owes (its signed,
     *  unmined transactions): new starts are refused with it until a reading succeeds. {reason, at ms}. */
    private volatile Object[] startGasUnreadable;
    static final String GAS_UNREADABLE = "Not started, nothing was locked: this wallet's pending Ethereum transactions could not be read, so the ETH left for gas is unknown — try again in a moment.";

    /** Blocking (io thread only): read the wallet and the gas price for the pre-start check. A failed balance or price read
     *  leaves the last reading in place (it ages out); a failed read of what the wallet already owes fails closed: new
     *  starts are refused until it can be read. */
    private void readStartGas() {
        try {
            BigInteger rawGp = EthRpc.hexToBig(rpc.callStr("eth_gasPrice", new JSONArray()));
            if (rawGp.signum() <= 0) rawGp = BigInteger.valueOf(1_000_000_000L);   // mirror EthTx.FALLBACK_GAS_PRICE
            BigInteger perGas = EthSend.gasReserveWei(rawGp, rpc.baseFeePerGasOrZero(), BigInteger.ONE);
            // Review of 0.2.73 (medium): the ETH this wallet already owes — every signed transaction of the durable journal
            // not yet mined (a lock in flight, a withdraw, an approve) — is not there for new starts. The mined nonce is
            // read BEFORE the balance, so a transaction mining in between is counted twice, never zero times.
            BigInteger owed;
            try { owed = pendingEthOwed(); }
            catch (Exception unreadable) {
                SwapLog.w("pending Ethereum debits unreadable (" + unreadable.getMessage() + ") — new starts refused until read");
                startGasUnreadable = new Object[]{GAS_UNREADABLE, System.currentTimeMillis()};
                return;
            }
            startGasSeen = new BigInteger[]{ wallet.ethBalanceWei(rpc).subtract(owed).max(BigInteger.ZERO), perGas, BigInteger.valueOf(System.currentTimeMillis()) };
            startGasUnreadable = null;
        } catch (Exception e) { /* keep the last reading */ }
    }

    /** [io] The pending-intent journal's ETH debits for this wallet ({@link #pendingEthDebits}). Throws when the journal or
     *  the mined nonce cannot be read: a new liability is then refused (re-review of 0.2.73, 6). */
    private BigInteger pendingEthOwed() throws Exception {
        String owner = wallet.address();
        java.util.List<com.eurobuddha.minimaapi.ethereum.EthereumTransactions.PendingIntent> intents =
                com.eurobuddha.minimaapi.ethereum.EthereumTransactions.shared().fundingSnapshot(net.chainId, owner).intents;
        if (intents == null || intents.isEmpty()) return BigInteger.ZERO;   // nothing signed and unmined: no nonce to read
        BigInteger mined = EthRpc.transactionCount(rpc.call("eth_getTransactionCount", new JSONArray().put(owner).put("latest")));
        return pendingEthDebits(intents, mined);
    }

    // ---- Re-review of 0.2.73 (6): the gas an admitted sweep's parts still need, reserved process-wide ----
    // sweepGas admits N parts against the ETH it reads; until each part's start has ended, that gas is reserved here (both
    // engines, one set), and every other new liability — a start that is not one of them, a maker's counter-leg lock — is
    // checked against the ETH left after the reservations. A start takes one share of its own direction for itself (a
    // sweep part takes its own; a concurrent start in the same direction takes one too, and the sweep's last part is then
    // checked without one). Third review (F4): the share stays reserved, marked as that start's, until the start ends —
    // spent once it succeeded (its swap row and its transactions now hold the gas: the open-swap reserve and the journal's
    // debits), given back to the pool when it failed or was refused — so no other start sees that gas free in between.
    // F9: shares belong to the engine that admitted them; its shutdown gives them back. Withdraws, refunds and claims never
    // look at any of this. ponytail: shares also expire after the longest a sweep can take to start its parts
    // (sweepGasShareTtlMs), so a part that never reaches its start cannot hold gas forever.

    private static final class GasShare {
        final Object sweep, owner; final boolean buy; final BigInteger wei; final long until;
        Object start;   // the start this share is reserved for, null while unclaimed
        GasShare(Object sweep, Object owner, boolean buy, BigInteger wei, long until) { this.sweep = sweep; this.owner = owner; this.buy = buy; this.wei = wei; this.until = until; }
    }
    private static final java.util.List<GasShare> GAS_SHARES = new java.util.ArrayList<>();

    /** The longest an admitted part can wait to start: the split's mining, the scaled sweep cap, the notice coins. */
    static long sweepGasShareTtlMs(int parts) { return sellSweepWaitCapMs(parts) + SPLIT_MINE_MAX_MS + NOTICE_COINS_WAIT_MS; }

    /** Reserve {@code parts} shares of {@code eachWei} for engine {@code owner}; the key gives the unclaimed ones back
     *  ({@link #releaseSweepGas}). */
    static Object reserveSweepGas(Object owner, int parts, boolean buy, BigInteger eachWei) {
        Object key = new Object();
        long until = System.currentTimeMillis() + sweepGasShareTtlMs(parts);
        synchronized (GAS_SHARES) { for (int i = 0; i < parts; i++) GAS_SHARES.add(new GasShare(key, owner, buy, eachWei, until)); }
        return key;
    }
    /** A sweep ended: its parts not started give their gas back (a part's start still running keeps its own share). */
    public static void releaseSweepGas(Object key) {
        if (key == null) return;
        synchronized (GAS_SHARES) { GAS_SHARES.removeIf(g -> g.sweep == key && g.start == null); }
    }
    /** A new start of direction {@code buy} takes one unclaimed share for itself, if there is one. The token it returns
     *  names the start: {@link #endStartShare} ends it. */
    static Object takeStartShare(boolean buy) {
        Object start = new Object();
        long now = System.currentTimeMillis();
        synchronized (GAS_SHARES) {
            GAS_SHARES.removeIf(g -> g.until <= now);
            for (GasShare g : GAS_SHARES) if (g.buy == buy && g.start == null) { g.start = start; break; }
        }
        return start;
    }
    /** The start ended: {@code spent} (it succeeded: its row and transactions hold the gas now) removes its share, else the
     *  share goes back to the pool. */
    static void endStartShare(Object start, boolean spent) {
        synchronized (GAS_SHARES) {
            if (spent) GAS_SHARES.removeIf(g -> g.start == start);
            else for (GasShare g : GAS_SHARES) if (g.start == start) g.start = null;
        }
    }
    /** What the shares still reserve, except the one start {@code mine} holds (null: every share). */
    static BigInteger reservedSweepGas(Object mine) {
        long now = System.currentTimeMillis();
        synchronized (GAS_SHARES) {
            GAS_SHARES.removeIf(g -> g.until <= now);
            BigInteger sum = BigInteger.ZERO;
            for (GasShare g : GAS_SHARES) if (mine == null || g.start != mine) sum = sum.add(g.wei);
            return sum;
        }
    }
    static void clearSweepGasForTest() { synchronized (GAS_SHARES) { GAS_SHARES.clear(); } }

    /** The ETH a new liability may use from {@code have} (balance less what the wallet owes): less every sweep share still
     *  reserved except the one start {@code mine} holds, and one withdraw per open swap. */
    private BigInteger freeForNewLiability(BigInteger have, BigInteger perGas, Object mine) {
        return have.subtract(reservedSweepGas(mine))
                .subtract(perGas.multiply(EthHtlc.GAS_WITHDRAW).multiply(BigInteger.valueOf(openSwapCount())));
    }

    /** Pure: what this wallet's saved, signed transactions at or above {@code minedNonce} can still take — each one's value
     *  plus its gas limit at its fee ceiling (the most it can cost; a replacement keeps the same fields). Those below the
     *  mined nonce are already in the balance. */
    static BigInteger pendingEthDebits(java.util.List<com.eurobuddha.minimaapi.ethereum.EthereumTransactions.PendingIntent> intents, BigInteger minedNonce) {
        BigInteger owed = BigInteger.ZERO;
        if (intents == null || minedNonce == null) return owed;
        for (com.eurobuddha.minimaapi.ethereum.EthereumTransactions.PendingIntent i : intents)
            if (i.nonce.compareTo(minedNonce) >= 0) owed = owed.add(i.value).add(i.gas.multiply(i.price));
        return owed;
    }

    /** null = start. From the last reading, when there is one and it is fresh; the per-step {@link #ethGasAffordable}
     *  still guards every broadcast. {@code start} is the start's share ({@link #takeStartShare}). */
    private String startGasShortfallSeen(boolean takerLocksOnEthereum, Object start) {
        final Object[] unreadable = startGasUnreadable;
        if (unreadable != null && System.currentTimeMillis() - (Long) unreadable[1] <= START_GAS_MAX_AGE_MS) {
            SwapLog.w("start refused: " + unreadable[0]);
            return (String) unreadable[0];
        }
        final BigInteger[] g = startGasSeen;
        if (g == null || System.currentTimeMillis() - g[2].longValue() > START_GAS_MAX_AGE_MS) return null;
        BigInteger free = freeForNewLiability(g[0], g[1], start).max(BigInteger.ZERO);
        String m = startGasShortfall(free, g[1].multiply(startGasLimit(takerLocksOnEthereum)), wallet.address());
        if (m != null) SwapLog.w("start refused: " + m);
        return m;
    }

    /** Blocking (io thread only): a fresh read, then the check. */
    private String ethShortForStart(boolean takerLocksOnEthereum, Object start) { readStartGas(); return startGasShortfallSeen(takerLocksOnEthereum, start); }

    // ---- 0.2.73: ONE gas check for a whole sweep, before any part locks (investigation Part 2 item 2: the per-part check
    // read the whole balance each time, so every sell part locked and the later withdraws ran out of ETH) ----

    /** How many of a sweep's {@code parts} the ETH covers, best price first: each part's start gas
     *  ({@link #startGasLimit}) on top of one withdraw for every swap already open (each still needs an Ethereum
     *  transaction of mine: a withdraw or a refund). Pure; 0..parts. */
    static int partsGasCovers(BigInteger haveWei, BigInteger perGasWei, int parts, boolean buy, int openSwaps) {
        if (parts <= 0) return 0;
        if (haveWei == null || perGasWei == null || perGasWei.signum() <= 0) return parts;   // unknown: the per-part check decides
        BigInteger left = haveWei.subtract(perGasWei.multiply(EthHtlc.GAS_WITHDRAW).multiply(BigInteger.valueOf(Math.max(0, openSwaps))));
        if (left.signum() <= 0) return 0;
        BigInteger k = left.divide(perGasWei.multiply(startGasLimit(buy)));
        return k.compareTo(BigInteger.valueOf(parts)) >= 0 ? parts : k.intValue();
    }

    /** The ETH a sweep of {@code parts} needs beyond {@code haveWei}, as text ("0" when covered). Pure. */
    static String sweepGasShort(BigInteger haveWei, BigInteger perGasWei, int parts, boolean buy, int openSwaps) {
        BigInteger need = perGasWei.multiply(startGasLimit(buy).multiply(BigInteger.valueOf(parts))
                .add(EthHtlc.GAS_WITHDRAW.multiply(BigInteger.valueOf(Math.max(0, openSwaps)))));
        BigInteger shortWei = need.subtract(haveWei).max(BigInteger.ZERO);
        return new BigDecimal(shortWei).movePointLeft(18).stripTrailingZeros().toPlainString();
    }

    /** What a part the gas does not cover says. Nothing of it was reserved, recorded or locked. RULE 1: the address in full. */
    static String sweepGasMessage(int covered, int parts, int openSwaps, String shortEth, String ethAddress) {
        return "not sent, nothing was locked: the Ethereum wallet's ETH covers the gas of " + covered + " of " + parts + " parts"
                + (openSwaps > 0 ? " on top of a withdraw for each of the " + openSwaps + " swaps already open" : "")
                + ". " + gasShortfallMessage(shortEth, ethAddress);
    }

    /** Swaps not yet finished: each will need one more Ethereum transaction of mine at most (a withdraw or a refund). */
    int openSwapCount() {
        int n = 0;
        for (SwapDb.Swap s : db.allSwaps()) {
            if (s == null || s.hash == null) continue;
            if (SwapDb.ST_COMPLETE.equals(s.status) || SwapDb.ST_REFUNDED.equals(s.status) || SwapDb.ST_ERROR.equals(s.status)) continue;
            n++;
        }
        return n;
    }

    /** The one gas check of a sweep: a fresh wallet read off the UI thread, then {@code answer} on the UI thread —
     *  {@code covered} parts (best price first) may start, their gas reserved; {@code whyNot} (null when all are covered) is
     *  what each of the others says. An unreadable balance covers every part (each part's own check still guards it); an
     *  unreadable record of what the wallet already owes covers none. */
    /** What {@link #sweepGas} answers on the UI thread: {@code covered} parts may start, {@code whyNot} is what the
     *  others say (null when all are covered), {@code reservation} the admitted parts' gas — give it back with
     *  {@link #releaseSweepGas} when the sweep ends. */
    public interface SweepGasCb { void answer(int covered, String whyNot, Object reservation); }

    public void sweepGas(int parts, boolean buy, SweepGasCb answer) {
        submitIo(() -> {
            readStartGas();
            final Object[] unreadable = startGasUnreadable;
            if (unreadable != null) { ui.post(() -> answer.answer(0, "not sent, nothing was locked: " + unreadable[0], null)); return; }
            final BigInteger[] g = startGasSeen;
            final int open = openSwapCount();
            if (g == null || System.currentTimeMillis() - g[2].longValue() > START_GAS_MAX_AGE_MS) { ui.post(() -> answer.answer(parts, null, null)); return; }
            // Re-review of 0.2.73 (6): what other admitted sweeps still reserve is not there for this one; what this one
            // admits is reserved before the answer, so nothing started meanwhile can take it.
            final Object reservation;
            final int covered;
            final String why;
            synchronized (GAS_SHARES) {
                BigInteger have = g[0].subtract(reservedSweepGas(null)).max(BigInteger.ZERO);
                covered = partsGasCovers(have, g[1], parts, buy, open);
                why = covered >= parts ? null : sweepGasMessage(covered, parts, open, sweepGasShort(have, g[1], parts, buy, open), wallet.address());
                reservation = covered > 0 ? reserveSweepGas(this, covered, buy, g[1].multiply(startGasLimit(buy))) : null;
            }
            if (why != null) SwapLog.w("sweep gas: " + why);
            ui.post(() -> answer.answer(covered, why, reservation));
        }, () -> ui.post(() -> answer.answer(0, "not sent: the engine stopped — try again", null)));
    }

    // ---- 0.2.47: a buyer needs a speck of MINIMA (owner, 30 Nov 2026) ----
    // A buyer locks USDT on Ethereum and then TELLS the maker with a 1-nano Minima message (SwapTake). A new user who
    // arrives with USDT and ETH holds no MINIMA: the message could not be sent, the maker never heard, and the USDT sat
    // locked until its refund. Seen on chain 30 Nov 2026 (lock 0x035ca490439ff2da261641f11437233824f3c91c53de1b3f61b76d04fc20236f,
    // no take coin after it). So before anything is locked the node's MINIMA is read, and an empty node is given a
    // little from the Minima faucet, automatically.
    static final String FAUCET_API = "https://eurobuddha.com/faucet/api/request";
    static final long FAUCET_AGAIN_MS = 10 * 60_000L;   // the faucet's own per-address cooldown
    private volatile long faucetAskedAt;
    private volatile String faucetAskedFor;

    /** "ok" = the notice can be paid; "wait" = MINIMA is here but not spendable yet; "none" = the node holds none. */
    static String noticeFunds(String sendable, String confirmed, String unconfirmed) {
        try {
            if (new BigDecimal(sendable).compareTo(new BigDecimal(com.eurobuddha.comms.CommsTransport.MESSAGE_AMOUNT)) >= 0) return "ok";
            return new BigDecimal(confirmed).signum() > 0 || new BigDecimal(unconfirmed).signum() > 0 ? "wait" : "none";
        } catch (Exception e) { return "ok"; }   // an unreadable balance never blocks a start
    }

    static final String NOT_STARTED = "Not started, nothing was locked. ";
    /** Every refusal that provably locked nothing starts with this (the gas, the take minimum, an untold maker, a moved
     *  price): a sweep reads a part so answered as "not sent", never "may have been sent". */
    public static final String NOT_STARTED_PREFIX = "Not started, nothing was locked.";
    static String noticeWaitMessage() {
        return NOT_STARTED + "The MINIMA in the wallet this app trades from is still confirming, and a speck of it is needed to tell the maker about your swap. Start the swap again in a few minutes.";
    }
    /** {@code faucetError} null = the faucet accepted the request (or was asked in the last ten minutes). RULE 1: the address in full. */
    static String noticeFaucetMessage(String address, String faucetError) {
        String why = "A swap needs a speck of MINIMA in the wallet this app trades from to tell the maker about it, and it has none. ";
        return NOT_STARTED + why + (faucetError == null
                ? "A little was requested for you from the Minima faucet, to " + address + ". It arrives in a few minutes: then start the swap again."
                : "The Minima faucet could not help (" + faucetError + "). Send any small amount of MINIMA to " + address + " and start the swap again.");
    }

    /** The faucet's refusal as an error, or null when it only says this address was served in the last ten minutes
     *  ("Faucet is recharging. Try again in N seconds.", controller.js): the MINIMA is already on its way. */
    static String faucetError(String message) {
        return message != null && message.toLowerCase(java.util.Locale.ROOT).contains("recharging") ? null : message;
    }

    /** Blocking (io thread only). null = start. Anything that cannot be read lets the start go on. */
    private String noticeMinimaForStart() {
        try {
            final MinimaHtlc.TokenBalance[] bal = new MinimaHtlc.TokenBalance[1];
            final java.util.concurrent.CountDownLatch read = new java.util.concurrent.CountDownLatch(1);
            minima.nativeBalance(b -> { bal[0] = b; read.countDown(); }, e -> read.countDown());
            if (!read.await(8, java.util.concurrent.TimeUnit.SECONDS) || bal[0] == null) return null;
            String state = noticeFunds(bal[0].sendable, bal[0].confirmed, bal[0].unconfirmed);
            if ("ok".equals(state)) return null;
            if ("wait".equals(state)) { SwapLog.w("start refused: MINIMA not spendable yet"); return noticeWaitMessage(); }
            final String[] addr = new String[1];
            final java.util.concurrent.CountDownLatch got = new java.util.concurrent.CountDownLatch(1);
            // Owner, 30 Nov 2026: the MINIMA must land where the notice is paid FROM. tradingAddress() and nativeBalance() go
            // through the same command channel as the notice's `send` (the Trading Account; the main node under a host).
            minima.tradingAddress(a -> { addr[0] = a; got.countDown(); }, e -> got.countDown());
            if (!got.await(8, java.util.concurrent.TimeUnit.SECONDS) || addr[0] == null) return null;
            if (faucetAskedFor != null && System.currentTimeMillis() - faucetAskedAt < FAUCET_AGAIN_MS) return noticeFaucetMessage(faucetAskedFor, null);
            String err = null;
            try {
                JSONObject r = PriceOracle.httpGet(FAUCET_API + "?address=" + java.net.URLEncoder.encode(addr[0], "UTF-8"));
                if (!r.optBoolean("status", false)) err = faucetError(r.optString("message", "it refused"));
            } catch (Exception e) { err = e.getMessage() == null ? "no answer" : e.getMessage(); }
            if (err == null) { faucetAskedAt = System.currentTimeMillis(); faucetAskedFor = addr[0]; }
            SwapLog.w("start refused: no MINIMA for the take notice; faucet asked for " + addr[0] + (err == null ? "" : ", it said: " + err));
            return noticeFaucetMessage(addr[0], err);
        } catch (Exception e) { return null; }
    }

    // ---- 0.2.52: a sell waits for SPENDABLE funds (live 30 Nov 2026) ----
    // A sell sweep started part 2 once part 1's lock had ONE confirmation, but the wallet spends a coin only at depth 3
    // (the node's MINIMA_CONFIRM_DEPTH; VirtualWallet's `sendable` likewise), so part 1's CHANGE was not spendable yet and
    // the node refused part 2: "send: Insufficient funds.. you only have 95.68826522 require:110.092292".
    public static final long SENDABLE_POLL_MS = 10_000, SENDABLE_WAIT_MS = 5 * 60_000;
    /** A sell sweep's whole-sweep clock stands still until its split is in a block; this is the most that wait may add,
     *  so a sweep whose split never lands ends after {@code sellSweepWaitCapMs(parts) + SPLIT_MINE_MAX_MS}. */
    public static final long SPLIT_MINE_MAX_MS = 10 * 60_000;
    /** 0.2.55 (review of 0.2.54): the most a sell sweep may spend WAITING for change in total, however many locks
     *  restart the per-part wait. Both hosts stand settlement (claims, refunds, reveals) down while a sweep runs, so an
     *  unbounded chain of restarts (5 min per lock) would have paused it for half an hour. */
    public static final long SELL_SWEEP_MAX_WAIT_MS = 15 * 60_000;

    /** null = {@code sendable} covers {@code need}; otherwise the shortfall in exact figures. Compared as BigDecimal; an
     *  unreadable figure never covers. */
    static String sendableShortfall(String sendable, String need, String label) {
        try {
            if (new BigDecimal(sendable.trim()).compareTo(new BigDecimal(need.trim())) >= 0) return null;
        } catch (RuntimeException unreadable) { /* falls through: not covered */ }
        return "have " + sendable + " " + label + " spendable, need " + need + " " + label;
    }

    /** ONE read of the wallet's SENDABLE balance of the active token — through {@link MinimaHtlc#tokenBalance}, the
     *  command channel the lock's own `send` uses (the Trading Account, or the node a host supplies; never cmdDirect,
     *  the bare node whose coins this app cannot send). {@code shortBy}: null = it covers {@code amount}, else the
     *  shortfall ("have X MxUSD spendable, need Y MxUSD"). {@code unreadable}: the read failed — nothing is known. A
     *  host's single-sell path calls this before {@link #startMinimaToErc20}, never inside it. */
    public void sendableShortfall(String amount, java.util.function.Consumer<String> shortBy, java.util.function.Consumer<String> unreadable) {
        final String label = com.eurobuddha.atomix.TradingContext.shown(com.eurobuddha.atomix.TradingContext.active().coinLabel);
        minima.tokenBalance(b -> shortBy.accept(sendableShortfall(b.sendable, amount, label)), unreadable);
    }

    /** For a SELL SWEEP, before each part after the first (a host's own sweep calls this exactly so): {@code done} gets
     *  null once the wallet's SENDABLE balance covers {@code amount}, or — after {@code maxWaitMs} of reads every
     *  {@link #SENDABLE_POLL_MS} (0 = one read) — why not, with exact figures. A failed read is retried like a short
     *  one; if the last read failed, the reason says so. {@code live} false stops it silently (sweep torn down). */
    public void awaitSendable(String amount, long maxWaitMs, java.util.function.BooleanSupplier live, java.util.function.Consumer<String> done) {
        readSendable(amount, (int) Math.max(0, maxWaitMs / SENDABLE_POLL_MS), live, done);
    }

    private void readSendable(String amount, int retriesLeft, java.util.function.BooleanSupplier live, java.util.function.Consumer<String> done) {
        if (live != null && !live.getAsBoolean()) return;
        java.util.function.Consumer<String> after = why -> {
            if (live != null && !live.getAsBoolean()) return;
            if (why == null || retriesLeft <= 0) { done.accept(why); return; }
            ui.postDelayed(() -> readSendable(amount, retriesLeft - 1, live, done), SENDABLE_POLL_MS);
        };
        sendableShortfall(amount, after, e -> after.accept("the wallet balance could not be read: " + e));
    }

    /** What a sell sweep says when it stops for funds: how many parts were sent, which were NOT, and why. */
    public static String sweepStoppedForFunds(int partsSent, int totalParts, String why) {
        int next = partsSent + 1;
        String notSent = next == totalParts ? "Part " + next + " of " + totalParts + " was NOT sent"
                : "Parts " + next + " to " + totalParts + " of " + totalParts + " were NOT sent";
        return "Sweep stopped — " + partsSent + " of " + totalParts + (totalParts == 1 ? " part" : " parts") + " sent. " + notSent
                + ": the wallet's change from the last part had not become spendable in time (" + why + ")."
                + (partsSent > 0 ? " The parts sent continue; unmatched ones refund automatically." : "");
    }

    // ---- 0.2.53: the parts of a SELL SWEEP are independent (owner, 30 Nov 2026: "independent of each other. And settle
    // in parallel"; "best price first and then in parallel. Not the largest.") ----
    // Each part is its own Minima transaction (a transaction's state is shared by all its outputs, so one cannot carry two
    // HTLCs). Two node-auto-select sends can pick one coin (M3), so parallel parts lock from DISJOINT coins chosen here.

    /** 0.2.54 (review of 0.2.53): the most coins one sweep part may lock from. Every new lock is signed by the Trading
     *  Account (no new swap starts without one: AtomixAccount.gateNewSwaps), whose posts are capped by SIZE
     *  (VirtualWallet.MAX_POST_HEX: ~3,000 hex per input proof + ~12,000 per signing key + the transaction). Its own
     *  consolidation proves 6 inputs at one address always fit; the lock adds only its HTLC state on top, so 6 is the
     *  count kept — conservative on purpose (a plain send allows 8 with no state). The old cap, 50, let the plan hand a
     *  part coins the wallet then refused at the lock. Coins spread over several of the account's addresses can still
     *  exceed the size; the wallet then refuses before signing (nothing signed, the row closed as never locked). */
    public static final int SELL_PART_MAX_COINS = com.eurobuddha.account.VirtualWallet.MAX_CONSOLIDATE_INPUTS;

    /** For each part, in the order given (best price first — never re-ordered), the whole coins that fund it, or null
     *  when the coins not yet used cannot. No coin is ever given to two parts, and an unfunded part takes none. Per part
     *  the wallet's own rule (VirtualWallet.select, from the node's send.selectCoins): the smallest single coin that
     *  covers it, else the largest coins first, at most {@link #SELL_PART_MAX_COINS}. Public: a host's own sweep plans with it. */
    public static java.util.List<java.util.List<String>> planSellFunding(java.util.LinkedHashMap<String, BigDecimal> coins,
                                                                       java.util.List<BigDecimal> parts) {
        java.util.Set<String> used = new HashSet<>();
        java.util.List<java.util.List<String>> out = new java.util.ArrayList<>();
        for (BigDecimal need : parts) {
            java.util.List<String> pick = null;
            if (need != null && need.signum() > 0) {
                String single = null;
                for (Map.Entry<String, BigDecimal> c : coins.entrySet())
                    if (!used.contains(c.getKey()) && c.getValue().compareTo(need) >= 0
                            && (single == null || c.getValue().compareTo(coins.get(single)) < 0)) single = c.getKey();
                if (single != null) pick = Collections.singletonList(single);
                else {
                    java.util.List<String> free = new java.util.ArrayList<>();
                    for (String k : coins.keySet()) if (!used.contains(k)) free.add(k);
                    free.sort((x, y) -> coins.get(y).compareTo(coins.get(x)));
                    java.util.List<String> acc = new java.util.ArrayList<>();
                    BigDecimal sum = BigDecimal.ZERO;
                    for (String k : free) {
                        if (acc.size() >= SELL_PART_MAX_COINS || sum.compareTo(need) >= 0) break;
                        acc.add(k); sum = sum.add(coins.get(k));
                    }
                    if (sum.compareTo(need) >= 0) pick = acc;
                }
            }
            if (pick != null) used.addAll(pick);
            out.add(pick);
        }
        return out;
    }

    /** One part of a sell sweep: sell {@code sell} of the active token to {@code maker} for {@code buy} of {@code symbol}. */
    public static final class SellPart {
        public final Order maker; public final String sell, symbol, buy;
        public SellPart(Order maker, String sell, String symbol, String buy) {
            this.maker = maker; this.sell = sell; this.symbol = symbol; this.buy = buy;
        }
    }

    /** What a sell sweep needs from its host (UI thread). */
    public interface SellSweepHost {
        /** Start part {@code part} (0-based) on exactly these coins: the host's own take-time checks (a maker gone stale),
         *  then {@link #startMinimaToErc20(Order, String, String, String, java.util.List, String, StartCb)}. */
        void start(int part, SellPart p, java.util.List<String> coins, String coinsTotal, StartCb cb);
        /** Every part's line, best price first, each time one changes; {@code finished} once every part is final. */
        void report(java.util.List<String> lines, boolean finished);
    }

    /** Run a SELL SWEEP whose parts are independent. Funding is planned up front from the wallet's spendable coins
     *  ({@link MinimaHtlc#mySpendableCoins}: depth ≥ 3, not in the mempool) less every coin reserved elsewhere, walking
     *  the parts best price first ({@link #planSellFunding}); every funded part starts at once, in that order, without
     *  waiting on any other. A part the free coins cannot fund WAITS — re-planned every {@link #SENDABLE_POLL_MS} for
     *  {@link #SENDABLE_WAIT_MS} — for change (its own coins, or a part's change once spendable), unless even the
     *  wallet's unconfirmed funds plus the change still to come cannot cover it, when it is not sent at once. A failure,
     *  refusal or wait of one part never stops or delays another. The host's sweep driver calls this.
     *  0.2.54 (review of 0.2.53): the change of a part that locked (or MAY have) stays counted as still to come for the
     *  whole wait — a posted lock's change is in no balance until its block, so dropping it when the part answered
     *  reported the 30 Nov sweep's part 2 unfundable ten seconds later; and every lock, or lock that may have gone out,
     *  restarts the wait for the parts still waiting (each hop of change needs mining plus 3 blocks; bounded, as each
     *  part answers once). */
    public void sellSweep(java.util.List<SellPart> parts, SellSweepHost host) {
        if (parts == null || parts.isEmpty()) { host.report(Collections.emptyList(), true); return; }
        new SellSweep(parts, host).step();
    }

    private static final int WAITING = 0, LOCKING = 1, DONE = 2;   // a sell-sweep part's state

    private final class SellSweep {
        final java.util.List<SellPart> parts; final SellSweepHost host;
        final String label = com.eurobuddha.atomix.TradingContext.shown(com.eurobuddha.atomix.TradingContext.active().coinLabel);
        final com.eurobuddha.atomix.TradingContext market = com.eurobuddha.atomix.TradingContext.active();
        final int[] state; final String[] line; final BigDecimal[] change;
        final java.util.Set<String> assigned = new HashSet<>();   // coins handed to a part still starting (also in SWEEP_HELD)
        final java.util.Set<String> held = new HashSet<>();       // every coin this sweep put in SWEEP_HELD
        final int waitPolls = (int) (SENDABLE_WAIT_MS / SENDABLE_POLL_MS);
        final int capPolls;
        int retriesLeft = waitPolls, totalLeft, hardLeft;
        // 0.2.73: the split (one self-send giving each unfunded part its own exact coin)
        int split = SPLIT_NONE; String splitTx; java.util.List<String> splitInputs = Collections.emptyList();

        SellSweep(java.util.List<SellPart> parts, SellSweepHost host) {
            this.parts = new java.util.ArrayList<>(parts); this.host = host;
            state = new int[parts.size()]; line = new String[parts.size()]; change = new BigDecimal[parts.size()];
            for (int i = 0; i < line.length; i++) { line[i] = "planning"; change[i] = BigDecimal.ZERO; }
            capPolls = (int) (sellSweepWaitCapMs(parts.size()) / SENDABLE_POLL_MS);
            totalLeft = capPolls;
            hardLeft = capPolls + (int) (SPLIT_MINE_MAX_MS / SENDABLE_POLL_MS);
        }

        private String head(int i) { return "Part " + (i + 1) + " of " + parts.size() + " (" + parts.get(i).sell + " " + label + "): "; }

        private void report() {
            java.util.List<String> out = new java.util.ArrayList<>();
            boolean finished = true;
            for (int i = 0; i < line.length; i++) { out.add(head(i) + line[i]); if (state[i] != DONE) finished = false; }
            if (finished) release(held);
            host.report(out, finished);
        }

        /** False once the engine was torn down: nothing was held, and the sweep must stop where it is. */
        private boolean hold(java.util.Collection<String> coins) {
            if (!holdForSweep(coins)) return false;
            held.addAll(coins);
            return true;
        }
        private void release(java.util.Collection<String> coins) {
            java.util.List<String> c = new java.util.ArrayList<>(coins);
            releaseSweepHeld(c);
            held.removeAll(c);
            idleSplitOutputs.removeAll(c);
        }

        /** A part that sent nothing: final, and no change of it is coming. */
        private void finish(int i, String why) { state[i] = DONE; line[i] = why; change[i] = BigDecimal.ZERO; }

        /** A part whose lock went out (or may have): final, its change still counted as coming, and every waiting part
         *  gets a fresh wait — that change needs mining plus 3 blocks before it can fund one. Never a shorter wait. */
        private void sent(int i, String why) { state[i] = DONE; line[i] = why; retriesLeft = Math.max(retriesLeft, Math.min(waitPolls, totalLeft)); }

        /** The split is posted but not yet seen in a block: the whole-sweep clock has not started. */
        private boolean splitUnmined() { return split == SPLIT_POSTING || split == SPLIT_POSTED && splitTx != null; }

        void step() {
            if (sweepsStopped) return;   // the engine was torn down: its holds were already given back
            if (split == SPLIT_POSTED && splitTx != null) {
                minima.confirmationDepth(splitTx, depth -> {
                    if (sweepsStopped) return;
                    if (depth >= 1) splitMined(); else readCoins();
                }, e -> { if (!sweepsStopped) readCoins(); });
                return;
            }
            readCoins();
        }

        /** 0.2.73: the split landed in a block. The whole-sweep cap starts NOW, and every part waiting for its coin gets
         *  all of it (one 3-block wait, then all lock together). Its inputs are spent on chain: no longer held. */
        private void splitMined() {
            split = SPLIT_MINED;
            release(splitInputs);
            totalLeft = capPolls; retriesLeft = capPolls;
            SwapLog.d("sell sweep: split " + splitTx + " mined; the parts lock once its coins are 3 blocks deep");
            readCoins();
        }

        /** Re-review of 0.2.73 (N3): each callback checks the engine is still running — a read outstanding at teardown
         *  must not go on to plan, split or hold. */
        private void readCoins() {
            minima.mySpendableCoins(coins -> {
                if (sweepsStopped) return;
                minima.tokenBalance(b -> { if (!sweepsStopped) plan(coins, b.unconfirmed); }, e -> { if (!sweepsStopped) plan(coins, "0"); });
            }, e -> { if (!sweepsStopped) unreadable(e); });
        }

        /** A failed read is retried like a wait; once out of time, every waiting part is not sent, saying why. */
        private void unreadable(String e) {
            for (int i = 0; i < state.length; i++) if (state[i] == WAITING) {
                if (retriesLeft <= 0) finish(i, "not sent: the wallet's coins could not be read (" + e + ")");
                else line[i] = "waiting: the wallet's coins could not be read (" + e + "), reading again";
            }
            report();
            next();
        }

        private void plan(org.json.JSONArray coins, String unconfirmed) {
            java.util.Set<String> taken0;
            synchronized (CP_LOCKING) {
                taken0 = pinnedCoins();
                for (String v : cpInFlight.values()) if (v != null) for (String u : v.split(",")) if (!u.isEmpty()) taken0.add(u);
                taken0.addAll(SWEEP_HELD);   // this sweep's own parts and split, any other sweep's, notice coins
                taken0.removeAll(splitOutputs);   // ...but this sweep's own split made those coins for its waiting parts
                taken0.addAll(assigned);          // (once handed to a part, a coin is that part's)
            }
            java.util.LinkedHashMap<String, BigDecimal> free = new java.util.LinkedHashMap<>();
            BigDecimal freeTotal = BigDecimal.ZERO;
            for (int k = 0; k < coins.length(); k++) {
                JSONObject c = coins.optJSONObject(k);
                String id = c == null ? "" : c.optString("coinid", "");
                if (id.isEmpty() || taken0.contains(id) || !MinimaHtlc.isHex(id)) continue;
                try {
                    BigDecimal a = new BigDecimal(MinimaHtlc.coinAmount(c));
                    if (a.signum() > 0 && free.put(id, a) == null) freeTotal = freeTotal.add(a);
                } catch (RuntimeException unreadableAmount) { /* skipped: never pinned */ }
            }
            java.util.List<Integer> open = new java.util.ArrayList<>();
            java.util.List<BigDecimal> needs = new java.util.ArrayList<>();
            for (int i = 0; i < state.length; i++) if (state[i] == WAITING) {
                BigDecimal need;
                try { need = new BigDecimal(parts.get(i).sell.trim()); } catch (RuntimeException bad) { finish(i, "not sent: unreadable amount " + parts.get(i).sell); continue; }
                open.add(i); needs.add(need);
            }
            java.util.List<java.util.List<String>> funded = planSellFunding(free, needs);
            boolean splitStartedNow = false;
            // 0.2.73: parts left unfunded get one exact coin each from ONE self-send. The best-priced funded parts keep
            // their coins and lock now; funded parts are given up to the split, worst price first, only as far as the
            // split's inputs need their coins (the 30 Nov wallet, one coin: every part joins the split). Never twice per
            // sweep, never while one is in flight.
            java.util.List<String> inputs = null;
            java.util.List<Integer> forSplit = Collections.emptyList();
            if (split == SPLIT_NONE && funded.contains(null)) {
                java.util.List<Integer> fundedK = new java.util.ArrayList<>();
                for (int k = 0; k < open.size(); k++) if (funded.get(k) != null) fundedK.add(k);
                for (int keep = fundedK.size(); keep >= 0 && inputs == null; keep--) {
                    java.util.List<String> rest = new java.util.ArrayList<>(free.keySet());
                    java.util.Set<Integer> kept = new HashSet<>(fundedK.subList(0, keep));
                    java.util.List<Integer> others = new java.util.ArrayList<>();
                    for (int k = 0; k < open.size(); k++) if (kept.contains(k)) rest.removeAll(funded.get(k)); else others.add(k);
                    inputs = splitInputs(free, rest, sum(needs, others));
                    if (inputs != null) {
                        forSplit = others;
                        for (int k : others) funded.set(k, null);
                    }
                }
                if (inputs != null) {
                    java.util.List<String> amounts = new java.util.ArrayList<>();
                    BigDecimal total = BigDecimal.ZERO;
                    for (String id : inputs) total = total.add(free.get(id));
                    for (int k : forSplit) {
                        amounts.add(needs.get(k).stripTrailingZeros().toPlainString());
                        line[open.get(k)] = "waiting for its own coin: one self-send gives each waiting part an exact coin, then they lock together";
                    }
                    if (!startSplit(inputs, total.stripTrailingZeros().toPlainString(), amounts)) return;   // torn down
                    splitStartedNow = true;
                }
            }
            BigDecimal leftover = freeTotal, incoming = dec(unconfirmed);
            java.util.List<Runnable> starts = new java.util.ArrayList<>();
            for (int k = 0; k < open.size(); k++) {
                java.util.List<String> pick = funded.get(k);
                if (pick == null) continue;
                final int i = open.get(k);
                BigDecimal total = BigDecimal.ZERO;
                for (String id : pick) total = total.add(free.get(id));
                leftover = leftover.subtract(total);
                change[i] = total.subtract(needs.get(k));
                state[i] = LOCKING; line[i] = "locking";
                if (!hold(pick)) return;   // torn down meanwhile: nothing more starts, nothing more is held
                assigned.addAll(pick); idleSplitOutputs.removeAll(pick);
                final java.util.List<String> coinsForPart = pick;
                final String totalText = total.toPlainString();
                starts.add(() -> startPart(i, coinsForPart, totalText));
            }
            if (splitStartedNow) leftover = leftover.subtract(splitSum);   // this plan's split inputs: not free any more
            // change still to come: of every part locking, locked or that may have locked (a failure zeroed its own)
            for (BigDecimal c : change) incoming = incoming.add(c);
            // the most one part can still be given: the largest SELL_PART_MAX_COINS coins no funded part took
            java.util.Set<String> taken = new HashSet<>(splitInputs);
            for (java.util.List<String> pick : funded) if (pick != null) taken.addAll(pick);
            java.util.List<BigDecimal> rest = new java.util.ArrayList<>();
            for (Map.Entry<String, BigDecimal> c : free.entrySet()) if (!taken.contains(c.getKey())) rest.add(c.getValue());
            rest.sort(Collections.reverseOrder());
            BigDecimal widest = BigDecimal.ZERO;
            for (int k = 0; k < Math.min(rest.size(), SELL_PART_MAX_COINS); k++) widest = widest.add(rest.get(k));
            for (int k = 0; k < open.size(); k++) {
                if (funded.get(k) != null) continue;
                int i = open.get(k);
                String figures = "have " + leftover.max(BigDecimal.ZERO).stripTrailingZeros().toPlainString() + " " + label + " spendable, need " + parts.get(i).sell + " " + label;
                boolean awaitingSplit = splitUnmined() || split == SPLIT_MINED;
                if (hardLeft <= 0) finish(i, "not sent: its coin from the split did not confirm in time (split txpow " + (splitTx == null ? "unknown" : splitTx) + ")");
                else if (awaitingSplit && retriesLeft > 0) line[i] = splitUnmined()
                        ? "waiting for its own coin: the split" + (splitTx == null ? "" : " (txpow " + splitTx + ")") + " is not in a block yet"
                        : "waiting for its own coin from the split (txpow " + (splitTx == null ? "unknown" : splitTx) + ") to be 3 blocks deep";
                else if (!awaitingSplit && leftover.compareTo(needs.get(k)) >= 0 && widest.compareTo(needs.get(k)) < 0)
                    finish(i, "not sent: it needs more than " + SELL_PART_MAX_COINS + " of the wallet's coins, more than one Trading Account"
                            + " transaction can carry — consolidate first, the wallet screen's CONSOLIDATE (have " + leftover.stripTrailingZeros().toPlainString()
                            + " " + label + " spendable in " + rest.size() + " coins, need " + parts.get(i).sell + " " + label + ")");
                else if (retriesLeft <= 0) finish(i, "not sent: its " + (awaitingSplit ? "coin from the split" : "change") + " did not become spendable in time (" + figures + ")");
                else if (!awaitingSplit && leftover.add(incoming).compareTo(needs.get(k)) < 0)
                    finish(i, "not sent: the wallet cannot fund it (" + figures + ", and only " + incoming.stripTrailingZeros().toPlainString() + " " + label + " is still confirming)");
                else if (split == SPLIT_POSTING) { /* its line already says it waits for its own coin */ }
                else line[i] = "waiting for change to become spendable (" + figures + ")";
            }
            report();
            for (Runnable r : starts) r.run();   // best price first, each without waiting on the others
            next();
        }

        BigDecimal splitSum = BigDecimal.ZERO;
        /** Review of 0.2.73 (medium): the split's exact coins, by id (MinimaHtlc#outputCoinId of its first input), held
         *  from the moment it is built. Responders answer during a sweep and take coins at depth one: unreserved, an
         *  incoming buy could take a part's exact coin before the part reached it at depth three. */
        java.util.List<String> splitOutputs = Collections.emptyList();

        /** Post the one split. Its inputs are held (no responder lock or other sweep takes them) until it is mined; its
         *  exact outputs are held for this sweep's waiting parts from the moment it is built. False (nothing held, nothing
         *  posted) once the engine was torn down. */
        private boolean startSplit(java.util.List<String> inputs, String total, java.util.List<String> amounts) {
            java.util.List<String> outs = MinimaHtlc.outputCoinIds(inputs.get(0), amounts.size());
            java.util.List<String> both = new java.util.ArrayList<>(inputs);
            both.addAll(outs);
            if (!hold(both)) return false;
            split = SPLIT_POSTING; splitInputs = new java.util.ArrayList<>(inputs);
            splitSum = new BigDecimal(total);
            splitOutputs = outs;
            idleSplitOutputs.addAll(splitOutputs);
            SwapLog.d("sell sweep: splitting " + inputs + " (" + total + ") into " + amounts);
            minima.splitExact(inputs, total, amounts, market.tokenId, () -> market == com.eurobuddha.atomix.TradingContext.active(), new MinimaHtlc.PostCb() {
                @Override public void ok(String txpowid) {
                    split = SPLIT_POSTED;
                    splitTx = txpowid != null && txpowid.matches("(?i)0x[0-9a-f]{64}") ? txpowid : null;
                    if (splitTx == null) { totalLeft = capPolls; retriesLeft = capPolls; }   // no id to watch: the clock runs from now
                }
                @Override public void err(String m) {
                    if (m != null && m.startsWith("POSTED:")) {   // it may have gone out: wait for its coins, clock from now
                        split = SPLIT_POSTED; splitTx = null; totalLeft = capPolls; retriesLeft = capPolls;
                        SwapLog.w("sell sweep: split outcome unknown: " + m);
                        return;
                    }
                    SwapLog.w("sell sweep: split not sent: " + m);
                    split = SPLIT_FAILED; splitSum = BigDecimal.ZERO;
                    release(splitInputs); splitInputs = Collections.emptyList();
                    release(splitOutputs); splitOutputs = Collections.emptyList();
                    for (int i = 0; i < state.length; i++) if (state[i] == WAITING) line[i] = "the split was not sent (" + m + "): waiting for change instead";
                    report();
                }
            });
            return true;
        }

        private void startPart(int i, java.util.List<String> coins, String total) {
            final boolean[] answered = {false};
            host.start(i, parts.get(i), coins, total, new StartCb() {
                public void ok(String hash) {
                    if (answered[0]) return; answered[0] = true;
                    assigned.removeAll(coins); release(coins);   // spent in the mempool now: no coin read offers them again
                    sent(i, "locked, swap " + hash);
                    report();
                }
                public void err(String m) {
                    if (answered[0]) return; answered[0] = true;
                    assigned.removeAll(coins); release(coins);   // the engine keeps them reserved if the lock may have posted
                    // the pinned lock tags every txnpost failure "POSTED:" (it may have gone out); any other error is a
                    // refusal before anything was posted. The tag is internal: the person reads the node's words.
                    if (m != null && m.startsWith("POSTED:"))
                        sent(i, "MAY have locked (" + m.substring("POSTED:".length()) + "): its swap card stays open until the lock is found or refunded");
                    else finish(i, "failed: " + m);
                    report();
                }
            });
        }

        /** Poll again while any part waits. The whole-sweep clock stands still while the split is not yet in a block
         *  (bounded by {@link #SPLIT_MINE_MAX_MS} on its own). */
        private void next() {
            boolean waiting = false;
            for (int s : state) if (s == WAITING) waiting = true;
            if (!waiting) return;
            hardLeft--;
            if (!splitUnmined()) {
                retriesLeft--; totalLeft--;
                if (totalLeft <= 0) retriesLeft = 0;   // the whole sweep's waiting limit: the next plan ends every waiting part
            }
            ui.postDelayed(this::step, SENDABLE_POLL_MS);
        }
    }

    // ---- 0.2.73: every part of a BUY sweep tells its maker from its OWN MINIMA coin (investigation Part 1 item 2) ----
    // A notice is a 1-nano MINIMA send. Paid from one pinned coin per part, the parts' notices never pick one coin, so the
    // parts run at once. A wallet with fewer free MINIMA coins than parts is split ONCE (one self-send, one coin per part),
    // and the parts start when those coins are 3 blocks deep. If no coin can be pinned the parts tell unpinned: two
    // notices may then pick one coin, and the loser is refused — fund-safe, because a buy whose notice was not accepted
    // locks nothing (notice before lock).

    /** Each notice coin a split makes. */
    public static final String NOTICE_COIN_AMOUNT = "0.0001";
    /** The longest a buy sweep waits for its notice coins before its parts tell unpinned. */
    public static final long NOTICE_COINS_WAIT_MS = SPLIT_MINE_MAX_MS + SENDABLE_WAIT_MS;

    /** What {@link #noticeCoins} reports. {@code ready}: one {coinid, amount} per part, in part order, or null for a part
     *  that tells unpinned. {@code waiting}: progress words while a split confirms. UI thread. */
    public interface NoticeCoinsCb { void ready(java.util.List<String[]> perPart); void waiting(String why); }

    /** Release coins a sweep of THIS engine held (a part's notice coin once it answered, or every one when a sweep ends).
     *  Re-review of 0.2.73 (11): a coin another engine holds is not this engine's to give back. */
    public void releaseSweepHeld(java.util.Collection<String> coins) {
        if (coins == null) return;
        synchronized (CP_LOCKING) {
            for (String c : coins) if (SWEEP_HOLDER.get(c) == this) { SWEEP_HELD.remove(c); SWEEP_HOLDER.remove(c); }
        }
    }

    /** The exact coins of a split this engine posted that no part has taken yet: idle, nothing of theirs was signed. */
    private final java.util.Set<String> idleSplitOutputs = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Set by {@link #shutdown}: a sweep's delayed steps stop (they would otherwise run on, holding nothing). */
    private volatile boolean sweepsStopped = false;

    /** Review of 0.2.73 (medium): an engine torn down mid-sweep (a destroyed Activity, a stopped service) leaves no
     *  callback to release its sweeps' holds, which never expire — the surviving engine and every later sweep would skip
     *  those coins forever. So: a split output no part took is released at once (nothing signed it); every other coin it
     *  held — a split's inputs, a part's coins, a buy part's notice coin — may be in a transaction that was posted, so it
     *  moves to the per-coin pins for {@link #CP_LOCK_TIMEOUT_SECS} (bounded, then free). Returns {released, pinned}. */
    java.util.List<java.util.List<String>> releaseSweepHoldsOnTeardown() {   // package-private: tests
        java.util.List<String> idle = new java.util.ArrayList<>(), maybePosted = new java.util.ArrayList<>();
        synchronized (CP_LOCKING) {
            for (Map.Entry<String, SwapEngine> e : SWEEP_HOLDER.entrySet())
                if (e.getValue() == this) (idleSplitOutputs.contains(e.getKey()) ? idle : maybePosted).add(e.getKey());
            SWEEP_HELD.removeAll(idle); SWEEP_HELD.removeAll(maybePosted);
            SWEEP_HOLDER.keySet().removeAll(idle); SWEEP_HOLDER.keySet().removeAll(maybePosted);
        }
        unpin(maybePosted, true);
        idleSplitOutputs.clear();
        if (!idle.isEmpty() || !maybePosted.isEmpty())
            SwapLog.w("engine stopped mid-sweep: released " + idle + "; pinned for " + CP_LOCK_TIMEOUT_SECS + " s " + maybePosted);
        return java.util.Arrays.asList(idle, maybePosted);
    }

    /** Pick, and hold, one MINIMA notice coin for each of {@code parts}; split first if the wallet has too few. */
    public void noticeCoins(int parts, java.util.function.BooleanSupplier live, NoticeCoinsCb cb) {
        new NoticeCoins(parts, live, cb).read(true);
    }

    private final class NoticeCoins {
        final int parts; final java.util.function.BooleanSupplier live; final NoticeCoinsCb cb;
        int pollsLeft = (int) (NOTICE_COINS_WAIT_MS / SENDABLE_POLL_MS);
        java.util.List<String> splitHeld = Collections.emptyList();
        NoticeCoins(int parts, java.util.function.BooleanSupplier live, NoticeCoinsCb cb) { this.parts = parts; this.live = live; this.cb = cb; }

        /** The notice split's exact coins (MinimaHtlc#outputCoinIds), held for this sweep from the moment it is built. */
        java.util.List<String> splitOuts = Collections.emptyList();

        void unpinned(String why) {
            releaseSweepHeld(splitHeld); releaseSweepHeld(splitOuts); idleSplitOutputs.removeAll(splitOuts);
            SwapLog.w("buy sweep: notices go unpinned (" + why + ")");
            java.util.List<String[]> none = new java.util.ArrayList<>();
            for (int i = 0; i < parts; i++) none.add(null);
            cb.ready(none);
        }

        void read(boolean mayStillSplit) {
            if (sweepsStopped) return;   // the engine was torn down: its holds were already given back
            if (live != null && !live.getAsBoolean()) { releaseSweepHeld(splitHeld); releaseSweepHeld(splitOuts); return; }
            minima.myNoticeCoins(coins -> {
                if (sweepsStopped) return;   // re-review of 0.2.73 (N3): a read outstanding at teardown holds nothing
                if (live != null && !live.getAsBoolean()) { releaseSweepHeld(splitHeld); releaseSweepHeld(splitOuts); return; }
                java.util.LinkedHashMap<String, BigDecimal> free = new java.util.LinkedHashMap<>();
                BigDecimal min = new BigDecimal(com.eurobuddha.comms.CommsTransport.MESSAGE_AMOUNT);
                java.util.List<String[]> picked = new java.util.ArrayList<>();
                synchronized (CP_LOCKING) {
                    if (sweepsStopped) return;   // torn down since the check above: teardown's pass is done, hold nothing
                    java.util.Set<String> taken = pinnedCoins();
                    for (String v : cpInFlight.values()) if (v != null) for (String u : v.split(",")) if (!u.isEmpty()) taken.add(u);
                    taken.addAll(SWEEP_HELD);
                    taken.removeAll(splitOuts);   // this sweep's own notice split made those for its parts
                    for (int k = 0; k < coins.length(); k++) {
                        JSONObject c = coins.optJSONObject(k);
                        String id = c == null ? "" : c.optString("coinid", "");
                        if (!MinimaHtlc.isHex(id) || taken.contains(id)) continue;
                        try { BigDecimal a = new BigDecimal(MinimaHtlc.coinAmount(c)); if (a.compareTo(min) >= 0) free.put(id, a); }
                        catch (RuntimeException unreadable) { /* skipped */ }
                    }
                    if (free.size() >= parts) {   // the smallest coins first: the big ones stay whole
                        java.util.List<String> ids = new java.util.ArrayList<>(free.keySet());
                        ids.sort((x, y) -> free.get(x).compareTo(free.get(y)));
                        for (int i = 0; i < parts; i++) { String id = ids.get(i); SWEEP_HELD.add(id); SWEEP_HOLDER.put(id, SwapEngine.this); picked.add(new String[]{id, free.get(id).toPlainString()}); }
                    }
                }
                if (!picked.isEmpty()) {
                    java.util.Set<String> pickedIds = new HashSet<>();
                    for (String[] p : picked) pickedIds.add(p[0]);
                    java.util.List<String> unused = new java.util.ArrayList<>(splitOuts);
                    unused.removeAll(pickedIds);
                    idleSplitOutputs.removeAll(splitOuts);
                    releaseSweepHeld(splitHeld); releaseSweepHeld(unused);
                    cb.ready(picked);
                    return;
                }
                if (!mayStillSplit) {
                    if (--pollsLeft <= 0) { unpinned("the split's coins were not spendable in time"); return; }
                    ui.postDelayed(() -> read(false), SENDABLE_POLL_MS);
                    return;
                }
                BigDecimal each = new BigDecimal(NOTICE_COIN_AMOUNT);
                java.util.List<String> inputs = splitInputs(free, new java.util.ArrayList<>(free.keySet()), each.multiply(BigDecimal.valueOf(parts)));
                if (inputs == null) { unpinned("the wallet's MINIMA cannot make " + parts + " notice coins of " + NOTICE_COIN_AMOUNT); return; }
                BigDecimal total = BigDecimal.ZERO;
                for (String id : inputs) total = total.add(free.get(id));
                java.util.List<String> outs = new java.util.ArrayList<>();
                for (int i = 0; i < parts; i++) outs.add(NOTICE_COIN_AMOUNT);
                java.util.List<String> outsIds = MinimaHtlc.outputCoinIds(inputs.get(0), parts);
                java.util.List<String> both = new java.util.ArrayList<>(inputs);
                both.addAll(outsIds);
                if (!holdForSweep(both)) return;   // torn down: nothing held, nothing posted
                splitHeld = inputs;
                splitOuts = outsIds;
                idleSplitOutputs.addAll(splitOuts);
                minima.splitExact(inputs, total.stripTrailingZeros().toPlainString(), outs, MinimaHtlc.MINIMA_TOKENID, live, new MinimaHtlc.PostCb() {
                    @Override public void ok(String txpowid) {
                        cb.waiting("splitting MINIMA into one notice coin per part (txpow " + txpowid + "); the parts start when those coins are 3 blocks deep");
                        ui.postDelayed(() -> read(false), SENDABLE_POLL_MS);
                    }
                    @Override public void err(String m) {
                        if (m != null && m.startsWith("POSTED:")) { cb.waiting("the MINIMA split may have gone out (" + m.substring(7) + "); waiting for its coins"); ui.postDelayed(() -> read(false), SENDABLE_POLL_MS); return; }
                        unpinned("the MINIMA split was not sent: " + m);
                    }
                });
            }, e -> unpinned("the wallet's MINIMA coins could not be read: " + e));
        }
    }

    private static final int SPLIT_NONE = 0, SPLIT_POSTING = 1, SPLIT_POSTED = 2, SPLIT_MINED = 3, SPLIT_FAILED = 4;

    /** 0.2.73: the whole-sweep wait cap, scaled by part count (each part beyond the first adds 3 minutes). */
    public static long sellSweepWaitCapMs(int parts) { return SELL_SWEEP_MAX_WAIT_MS + 3 * 60_000L * Math.max(0, parts - 1); }

    /** The coins (largest first, at most {@link #SELL_PART_MAX_COINS}) of {@code from} that cover {@code need}, or null. */
    static java.util.List<String> splitInputs(java.util.Map<String, BigDecimal> amounts, java.util.List<String> from, BigDecimal need) {
        if (need == null || need.signum() <= 0) return null;
        java.util.List<String> order = new java.util.ArrayList<>(from);
        order.sort((x, y) -> amounts.get(y).compareTo(amounts.get(x)));
        java.util.List<String> pick = new java.util.ArrayList<>();
        BigDecimal sum = BigDecimal.ZERO;
        for (String id : order) {
            if (sum.compareTo(need) >= 0 || pick.size() >= SELL_PART_MAX_COINS) break;
            pick.add(id); sum = sum.add(amounts.get(id));
        }
        return sum.compareTo(need) >= 0 ? pick : null;
    }

    private static BigDecimal sum(java.util.List<BigDecimal> needs, java.util.List<Integer> which) {
        BigDecimal s = BigDecimal.ZERO;
        for (int k : which) s = s.add(needs.get(k));
        return s;
    }

    /** What a single sell says when the wallet cannot send it now. Nothing was reserved, recorded or locked. */
    public static String notSendableMessage(String shortBy) {
        return NOT_STARTED + "The wallet cannot send this sell now: " + shortBy + ".";
    }

    static String gasShortfallMessage(String shortEth, String ethAddress) {
        return "This swap needs about " + shortEth + " more ETH for gas. Send ETH on Ethereum to "
                + (ethAddress == null || ethAddress.isEmpty()
                        ? "this app's Ethereum wallet — open the Wallet tab to copy the address"
                        : ethAddress);
    }

    static String ethClaimStatus(EthHtlc.Contract contract, boolean secretKnown) {
        if (contract.withdrawn) return "withdrawn (complete)";
        if (contract.refunded) return "refunded";
        return secretKnown ? "locked; secret available for collection" : "locked; waiting for the secret";
    }

    // ============================================================ watcher poll

    /** One watcher cycle: drive both chains. Safe to call repeatedly (every action is idempotency-guarded). */
    public void poll() {
        if (!ready()) { SwapLog.skip("ethPass", "poll skipped: engine not ready (rpc " + (rpc != null) + ", net " + (net != null)
                + ", wallet " + wallet.ready() + ", key " + (myMinimaPk != null) + ", node " + minima.ready() + ")"); return; }
        minima.currentBlock(new MinimaHtlc.BlockCb() {
            @Override public void ok(int block) {
                lastMinimaBlock = block;
                onTip(block);
                runMinimaChecks(block);
                keepWallet();
                noteTimeouts(block);
                submitIo(() -> { readStartGas(); runEthChecks(block); });
                // H2: the market-history collector scans the WHOLE shared HTLC address (heavy) on the node's
                // SINGLE command thread. Run it at most every MARKET_MIN_INTERVAL_MS, and SKIP it entirely while
                // a claim is pending — so a time-critical claim (racing a counter-leg timelock) is never starved
                // of the node thread by a background price-feed scan.
                long now = System.currentTimeMillis();
                if (now - lastMarketPollMs >= MARKET_MIN_INTERVAL_MS && pendingClaimMinimaHashes().isEmpty()) {
                    lastMarketPollMs = now;
                    MarketCollector.poll(minima, db, block);   // accrue network-wide trade history
                }
            }
            @Override public void err(String m) { /* node busy; next cycle */ }
        });
    }

    // ---- Minima side (node.cmd; main thread) ----

    void runMinimaChecks(final int block) {   // (package-private for tests)
        confirmPendingMinima();
        // Harvest the revealed secret for each leg I locked that's still waiting — one hashlock-FILTERED query
        // per pending swap, so we never pull the whole (global, unbounded) notify address.
        for (String h : pendingSecretHashes()) {
            minima.scanNotifySecret(h, NOTIFY_SCAN_DEPTH, coins -> harvestNotifySecrets(coins), e -> {});
        }
        // CLAIM discovery — find each counter mxUSDT leg I'm owed BY ITS HASHLOCK (reliable), not via
        // relevant:true (which can miss a coin I only RECEIVE — the second-leg-of-a-sweep bug). checkCanSwapCoin's
        // own guards (secret-known, haveCollect, inflight, amountTokenOk) are unchanged.
        // DEEP, like the refund sweep — the secret can be revealed at any time (the counterparty claims my ETH
        // leg on their own schedule), so by the time I learn it the counter-coin may be older than the shallow
        // walk-back. The shallow scan then returns nothing forever and the swap freezes in CLAIMING with the
        // funds sitting claimable on-chain — the claim-side twin of the 0.1.15 stranded-refund bug.
        // Throttled HARD, unlike the shallow scan it replaces: the deep scan is a heavy per-hash node query
        // (coinnotify + a 1024-block walk), this loop fires on EVERY ~30s poll from BOTH engines, and the node
        // runs commands on ONE thread. Unthrottled (4 pending claims = 16 heavy commands/poll) it built a
        // backlog that outlived every callback timeout — nothing settled and the responses drained as a
        // hundreds-deep "Invalid ResponseID" flood. So: ONE scan per cycle (the break), one scan per hash per
        // ETH_RETRY_SECS window (the gate, static → shared by both engines), round-robin across hashes.
        for (String h : pendingClaimMinimaHashes()) {
            if (!tryEthAttempt("claimScan:" + h)) continue;   // MA-20: atomic due-check-and-mark
            final String hh = h;
            minima.scanHtlcByHashDeep(h, 2, REFUND_SCAN_DEPTH, coins -> {
                SwapLog.d("claimScan " + hh + " -> " + coins.length() + " coin(s)");
                for (int i = 0; i < coins.length(); i++) {
                    JSONObject coin = coins.optJSONObject(i);
                    if (coin == null) continue;
                    if (isMyPublishKey(MinimaHtlc.stateAt(coin, 4)) && sameHash(MinimaHtlc.stateAt(coin, 5), hh))
                        checkCanSwapCoin(coin, block);      // a mxUSDT leg locked to me — claim it (I hold the secret)
                }
            }, e -> SwapLog.w("claimScan " + hh + " ERR: " + e));
            break;   // one deep scan per cycle — the next due hash goes next poll
        }
        // RESPONDER (incoming sell-take → lock ETH counter-leg) + REFUND (my expired coins) discovery — via a
        // state-filter scan bounded to MY key (owner state[0] or receiver state[4]): reliable like the per-hash
        // scans AND bounded like the old relevant:true, so it adds no unbounded global-address reply. coinage:2
        // STAYS: the maker commits real USDT against a taker's mxUSDT lock, so it must be ≥2-conf (reorg guard).
        minima.scanMyHtlcByKey(myMinimaPk, 2, HTLC_SCAN_DEPTH, coins -> {
            for (int i = 0; i < coins.length(); i++) {
                JSONObject coin = coins.optJSONObject(i);
                if (coin == null) continue;
                try {
                    String owner = MinimaHtlc.stateAt(coin, 0);
                    String receiver = MinimaHtlc.stateAt(coin, 4);
                    if (isMyPublishKey(receiver)) {
                        checkCanSwapCoin(coin, block);      // a swap addressed to my published identity
                    } else if (isMyOwnedKey(owner)) {
                        checkExpiredMinima(coin, block);    // a coin I locked under any of my 64 keys
                    }
                } catch (Exception ignore) {}
            }
        }, e -> {});
        // The scan above only reaches HTLC_SCAN_DEPTH blocks back, so it stops finding my own expired locks long
        // before they stop being refundable. Drive those from the DB instead — it has no depth window at all.
        sweepExpiredMinima(block);
    }

    /** REFUND backstop, driven from the DB rather than from a bounded chain scan.
     *
     *  The `coins depth:` walk-back meant a coin I locked vanished from runMinimaChecks ~3h33m after creation,
     *  while the refund only opens 36 blocks (responder) or 144 blocks (initiator) in. Anything that consumed
     *  that window — phone off, app closed, a wedged retry — stranded the coin permanently, because discovery
     *  and eligibility were both tied to the same short scan.
     *
     *  `swaps` knows every leg I locked and its absolute timelock, so eligibility is decided WITHOUT the chain,
     *  exactly as runEthChecks already decides the ETH side from db.allSwaps(). Only once a swap is known to be
     *  past its timelock do we go to the chain, per-hash and deep. That keeps the common case free: no active
     *  expired lock means not a single extra node command.
     *
     *  This is a backstop, not a replacement — the shallow scan above still handles the fast path. */
    void sweepExpiredMinima(int block) {
        SwapDb.Swap selected = null;
        long oldest = Long.MAX_VALUE;
        for (SwapDb.Swap s : db.allSwaps()) {
            if (s == null || s.hash == null || !s.myLegIsMinima) continue;
            // ERROR describes the trade outcome, not whether my own locked funds were recovered.
            if (SwapDb.ST_COMPLETE.equals(s.status) || SwapDb.ST_REFUNDED.equals(s.status)) continue;
            if (s.myTimelock <= 0 || block <= s.myTimelock || db.haveCollectExpired(s.hash)) continue;
            if (!ethRetryDue("refundM:" + s.hash)) continue;
            long attempted = ethAttempt.getOrDefault("refundScan:" + s.hash, 0L);
            if (nowUnix() - attempted >= ETH_RETRY_SECS && attempted < oldest) { selected = s; oldest = attempted; }
        }
        if (selected == null || !tryEthAttempt("refundScan:" + selected.hash)) return;
        final String hash = selected.hash;
        final SwapDb.Swap row = selected;
        minima.scanHtlcByHashDeep(hash, 2, REFUND_SCAN_DEPTH, coins -> {
            boolean found = false;
            for (int i = 0; i < coins.length(); i++) {
                JSONObject coin = coins.optJSONObject(i);
                if (coin == null) continue;
                if (isMyOwnedKey(MinimaHtlc.stateAt(coin, 0)) && sameHash(MinimaHtlc.stateAt(coin, 5), hash)) {
                    found = true;
                    checkExpiredMinima(coin, block);
                }
            }
            if (!found) refundFromRecord(hash);
            noteRefundTried(row, block, found);
            // Deliberately NOT on the error path below: an empty scan is a result, a FAILED scan is not.
            // Refunding on a node error would sign against a coin we could not look up, and MinimaHtlc.refund
            // signs BEFORE txncheck - so every failed attempt burns a one-time Winternitz leaf for no possible
            // benefit, in exactly the condition (node unreachable) where there is nothing to gain. The sweep
            // retries on its own window.
        }, e -> SwapLog.w("refundScan " + hash + " ERR: " + e + " (unknown, not gone — retrying next window)"));
    }

    /** Past my Minima timelock by this many blocks (~1 h), a refund pass is evidence for the Dexicon handover. */
    static final int REFUND_EVIDENCE_MARGIN_BLOCKS = 72;

    /** The refund-pass margin past myTimelock that counts as evidence. A RESPONDER's Minima lock times out at
     *  block+36 while the taker's Ethereum leg — which I collect once the taker's claim reveals the secret — runs
     *  ~2 h, so its evidence waits a full {@link #TIMELOCK_BLOCKS} past myTimelock, beyond that contract's life. */
    public static int refundEvidenceMargin(SwapDb.Swap s) {
        return "RESPONDER".equals(s.role) ? TIMELOCK_BLOCKS : REFUND_EVIDENCE_MARGIN_BLOCKS;
    }

    /** A "spent"/"absent" reading counts only when a second pass, at least this many blocks later, repeats it. */
    public static final int LOCK_GONE_CONFIRM_BLOCKS = 6;

    /** Durable evidence for {@link com.eurobuddha.atomix.Handover#stuck}: a refund pass (scan + refund attempt) of my
     *  Minima lock completed with the chain at {@code block}, at least {@link #refundEvidenceMargin} past my timelock
     *  ({@link SwapDb#EV_REFUND_TRIED}); then {@link #observeLock}. {@code seenUnspent}: this pass's deep scan (no
     *  relevant:true, so it sees a coin the node does not track) found an unspent lock with my key and this hash —
     *  that is the lock PRESENT, whatever a relevant:true read would say, so no "gone" reading is taken. */
    private void noteRefundTried(SwapDb.Swap s, int block, boolean seenUnspent) {
        if (s.myTimelock <= 0 || block < s.myTimelock + REFUND_EVIDENCE_MARGIN_BLOCKS) return;
        long need = s.myTimelock + refundEvidenceMargin(s);
        if (block >= need && com.eurobuddha.atomix.Handover.refundTriedAt(db, s.hash) < need)
            db.logEvent(s.hash, SwapDb.EV_REFUND_TRIED, "minima", "", "minima block " + block);
        if (seenUnspent) noteLockPresent(s.hash, block);
        else observeLock(s, block);
    }

    /** Is my lock gone? Only from the node's CURRENT key set ({@code myPubkeys}, non-empty) and never while
     *  IdentityWatch is halted — {@code relevant:true} sees only coins of keys the node holds now, so an orphaned
     *  identity would read every lock as gone.
     *  <ul><li>Recorded coin, owner key held: {@code coins relevant:true coinid:}; empty, AND a depth-free
     *      {@link MinimaHtlc#findMyLockByHash} finding no coin with my owner key and this hash, means spent
     *      ({@link SwapDb#EV_LOCK_SPENT}) — "no lock of mine for this hash", not "this coin id is gone" (the record
     *      could be a decoy, or not my only lock).</li>
     *  <li>No recorded coin, publish key held: one depth-free {@link MinimaHtlc#findMyLockByHash}. A lock of mine
     *      found is recorded and refunded ({@link #checkExpiredMinima}); none means absent ({@link SwapDb#EV_LOCK_ABSENT}).
     *      A missing record alone is never evidence.</li></ul>
     *  Every "gone" reading goes through {@link #noteLockGone}; a read error writes nothing. */
    private void observeLock(final SwapDb.Swap s, final int block) {
        final JSONObject coin = db.rememberedLockCoin(s.hash);
        final String needed = coin != null ? SwapDb.EV_LOCK_SPENT : SwapDb.EV_LOCK_ABSENT;
        if (db.hasEvent(s.hash, needed) || com.eurobuddha.atomix.IdentityWatch.halted() || myPubkeys.isEmpty()) return;
        final String hash = s.hash;
        if (coin != null) {
            final String owner = MinimaHtlc.stateAt(coin, 0), id = coin.optString("coinid", "");
            if (!myPubkeys.contains(MinimaHtlc.normKey(owner))) return;
            minima.lockCoinUnspent(id, unspent -> {
                if (unspent) { noteLockPresent(hash, block); return; }
                minima.findMyLockByHash(hash, coins -> {
                    if (presentLock(coins, hash, block)) return;
                    noteLockGone(hash, SwapDb.EV_LOCK_SPENT, owner, "coins relevant:true coinid:" + id
                            + " returned no unspent coin (owner " + owner + ") and coins relevant:true address:"
                            + String.join("|", MinimaHtlc.HTLC_ADDRESSES) + " state:" + MinimaHtlc.normKey(hash) + " returned no lock of mine");
                }, e -> SwapLog.w("lock read " + hash + " ERR: " + e + " (unknown, not spent)"));
            }, e -> SwapLog.w("lock coin read " + id + " ERR: " + e + " (unknown, not spent)"));
        } else {
            if (myMinimaPk == null || !myPubkeys.contains(MinimaHtlc.normKey(myMinimaPk))) return;
            minima.findMyLockByHash(hash, coins -> {
                if (presentLock(coins, hash, block)) return;
                noteLockGone(hash, SwapDb.EV_LOCK_ABSENT, myMinimaPk, "coins relevant:true address:" + String.join("|", MinimaHtlc.HTLC_ADDRESSES)
                        + " state:" + MinimaHtlc.normKey(hash) + " returned no lock of mine (keys " + myMinimaPk + ")");
            }, e -> SwapLog.w("lock read " + hash + " ERR: " + e + " (unknown, not absent)"));
        }
    }

    /** Any coin in {@code coins} with my owner key and this hash is a lock of mine PRESENT (a decoy included — that
     *  only keeps the row blocking): void pending "gone" readings and hand it to {@link #checkExpiredMinima}, which
     *  records it (if it is the expected lock) and refunds it once past its timelock. */
    private boolean presentLock(JSONArray coins, String hash, int block) {
        for (int i = 0; i < coins.length(); i++) {
            JSONObject c = coins.optJSONObject(i);
            if (c != null && isMyOwnedKey(MinimaHtlc.stateAt(c, 0)) && sameHash(MinimaHtlc.stateAt(c, 5), hash)) {
                noteLockPresent(hash, block);
                checkExpiredMinima(c, block);
                return true;
            }
        }
        return false;
    }

    /** A "gone" reading counts only with a live tip read right after it (a node without a tip answers {@code coins}
     *  with []). The first such reading is stored as a pending {@link SwapDb#EV_LOCK_GONE_SEEN} at that tip;
     *  {@code event} is written once a later reading, at least {@link #LOCK_GONE_CONFIRM_BLOCKS} blocks on, repeats it
     *  with no {@link SwapDb#EV_LOCK_PRESENT} at or above the first reading's block — and only after the node's key
     *  set is re-read ({@code myPubkeys} is otherwise loaded once per process) and still holds {@code key}, the key
     *  the reading was made under. */
    private void noteLockGone(final String hash, final String event, final String key, final String evidence) {
        minima.currentBlock(new MinimaHtlc.BlockCb() {
            @Override public void ok(int tip) {
                if (tip <= 0 || com.eurobuddha.atomix.IdentityWatch.halted() || db.hasEvent(hash, event)) return;
                final long first = pendingLockGone(db, hash, event);
                if (first < 0) { db.logEvent(hash, SwapDb.EV_LOCK_GONE_SEEN, "minima", "", event + " minima block " + tip); return; }
                if (tip < first + LOCK_GONE_CONFIRM_BLOCKS) return;
                minima.loadMyKeys(new MinimaHtlc.KeysCb() {
                    @Override public void ok(java.util.Set<String> keys) {
                        // an empty reply means "node busy/locked", never "no keys": never let it wipe the key set
                        if (keys == null || keys.isEmpty()) return;
                        setMyPubkeys(keys);   // raises the identity alarm (halt) if the publish key is gone
                        if (com.eurobuddha.atomix.IdentityWatch.halted() || !myPubkeys.contains(MinimaHtlc.normKey(key))
                                || db.hasEvent(hash, event) || pendingLockGone(db, hash, event) != first) return;
                        db.logEvent(hash, event, "minima", "", evidence + "; read at minima blocks " + first + " and " + tip
                                + "; node keys re-read, key " + key + " held");
                    }
                    @Override public void err(String m) { SwapLog.w("lock read " + hash + ": keys unreadable (" + m + ") — reading not counted"); }
                });
            }
            @Override public void err(String m) { SwapLog.w("lock read " + hash + ": no tip (" + m + ") — reading not counted"); }
        });
    }

    /** The lock read unspent/present: void every pending "gone" reading. The PRESENT note carries a block at or
     *  above every GONE_SEEN so far (this read happened after them), so voiding never depends on event order or
     *  the wall clock. */
    private void noteLockPresent(String hash, int block) {
        List<SwapDb.Event> events = db.getEvents(hash);
        long lastGone = -1;
        for (SwapDb.Event e : events)
            if (SwapDb.EV_LOCK_GONE_SEEN.equals(e.event)) lastGone = Math.max(lastGone, goneBlock(e.note));
        if (lastGone > presentBlock(events)) db.logEvent(hash, SwapDb.EV_LOCK_PRESENT, "minima", "", "minima block " + Math.max(block, lastGone));
    }

    /** The lowest block of a pending {@code event} reading above the highest {@link SwapDb#EV_LOCK_PRESENT} block, or -1.
     *  By block number, never by event order: a clock set backwards cannot resurrect a voided reading. */
    static long pendingLockGone(SwapDb db, String hash, String event) {
        List<SwapDb.Event> events = db.getEvents(hash);
        long voided = presentBlock(events), first = -1, presentId = 0;
        // ALSO by insertion: a reading logged before the newest PRESENT row is void even if its block is higher
        // (0.1.91/0.1.92 wrote PRESENT with the sweep's start block, a GONE_SEEN with the later tip).
        for (SwapDb.Event e : events) if (SwapDb.EV_LOCK_PRESENT.equals(e.event)) presentId = Math.max(presentId, e.id);
        for (SwapDb.Event e : events) {
            if (!SwapDb.EV_LOCK_GONE_SEEN.equals(e.event) || e.note == null || !e.note.startsWith(event + " minima block ")) continue;
            if (presentId > 0 && e.id > 0 && e.id < presentId) continue;
            long b = goneBlock(e.note);
            if (b > voided && (first < 0 || b < first)) first = b;
        }
        return first;
    }

    /** The block in a "&lt;event&gt; minima block N" GONE_SEEN note, or -1. */
    private static long goneBlock(String note) {
        int i = note == null ? -1 : note.lastIndexOf(" minima block ");
        String n = i < 0 ? "" : note.substring(i + " minima block ".length());
        return n.matches("\\d{1,18}") ? Long.parseLong(n) : -1;
    }

    /** The highest block in a {@link SwapDb#EV_LOCK_PRESENT} "minima block N" note, or -1. */
    private static long presentBlock(List<SwapDb.Event> events) {
        long best = -1;
        for (SwapDb.Event e : events)
            if (SwapDb.EV_LOCK_PRESENT.equals(e.event) && e.note != null && e.note.matches("minima block \\d{1,18}"))
                best = Math.max(best, Long.parseLong(e.note.substring("minima block ".length())));
        return best;
    }

    /**
     * Refund a lock the chain scan can no longer SEE, from what we recorded when we could.
     *
     * `coins depth:` is a fixed walk back from the tip, so a lock becomes invisible once it ages past the
     * window — and from then on the engine could never refund it, because finding it was a precondition of
     * refunding it. Observed live 2026-10-01: a 26.99025 MxUSD lock, 1,304 blocks old, provably UNSPENT in
     * the archive, invisible to the app, and reported to its owner as "spent/claimed" on the strength of an
     * empty scan. Waiting could never have fixed it; every new block made it worse.
     *
     * An empty scan is not evidence the coin is gone, so this does not need it to be. The spend is built from
     * the recorded coin and the NODE decides: a coin that really was spent, or a timelock not yet passed,
     * fails at txncheck and nothing is broadcast. The caller has already established from the DB that this
     * swap is non-terminal and past its own timelock.
     */
    private void refundFromRecord(String hash) {
        JSONObject coin = db.rememberedLockCoin(hash);
        if (coin == null) {
            // Nothing recorded — the lock predates the record (v3 DBs) or we never saw it in range.
            SwapLog.w("refund " + hash + ": out of scan range and no recorded coin — needs manual recovery");
            return;
        }
        if (db.haveCollectExpired(hash) || !tryEthAttempt("refundM:" + hash)) return;
        SwapLog.w("refund " + hash + ": coin is outside the " + REFUND_SCAN_DEPTH
                + "-block lookup — refunding from the recorded coin instead");
        submitMinimaRefund(hash, coin);
    }

    /** The refund submit + bookkeeping, shared by the scan path and the recorded-coin path. */
    private void submitMinimaRefund(final String hash, final JSONObject coin) {
        minima.refund(coin, new MinimaHtlc.PostCb() {
            @Override public void ok(String txpowid) {
                db.logEvent(hash, SwapDb.EV_MINIMA_REFUND_SUBMITTED, coin.optString("tokenid", "0x00"), MinimaHtlc.coinAmount(coin), txpowid);
                notifier.onSwapsChanged();
                SwapLog.d("refund SUBMITTED " + hash + " tx=" + txpowid + " — awaiting confirmation");
            }
            @Override public void err(String m) {
                SwapLog.w("refund ERR " + hash + ": " + m + " (retries after the window)");
                // leave the attempt timestamp → the next poll after ETH_RETRY_SECS retries it
            }
        });
    }

    /** Hashes of active swaps where I must CLAIM a mxUSDT counter-leg (my own leg is the ETH one): I hold the
     *  secret and haven't collected yet. Drives the per-hash counter-leg discovery in runMinimaChecks. */
    private java.util.List<String> pendingClaimMinimaHashes() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (SwapDb.Swap s : db.allSwaps()) {
            if (s == null || s.hash == null || s.myLegIsMinima) continue;   // my leg is ETH → I claim the mxUSDT leg
            if (SwapDb.ST_COMPLETE.equals(s.status) || SwapDb.ST_REFUNDED.equals(s.status)
                    || SwapDb.ST_ERROR.equals(s.status)) continue;
            // ZOMBIE-SCAN REAPER (0.1.41): an ERC20→mxUSDT INITIATOR whose own ETH leg is already past its refund
            // window can never still claim the (shorter, block+36) mxUSDT counter-leg — it expired long before my
            // ~2h ETH leg opened. If that ETH-leg refund never CONFIRMED on-chain (dropped/replaced tx, or a free
            // RPC that never surfaces gc.refunded) the row stays non-terminal forever and claimScan polls its dead
            // hash every ~90s. Membership only — no fund decision (the ETH refund scan is unchanged). Scoped to
            // this role+direction: a MINIMA_TO_ERC20 RESPONDER is also myLegIsMinima=false but its counter-leg
            // claim stays live ~2h, so a blanket cutoff would strand it.
            if ("INITIATOR".equals(s.role) && "ERC20_TO_MINIMA".equals(s.direction)
                    && s.myTimelock > 0 && nowUnix() > s.myTimelock) continue;
            if (db.getSecret(s.hash) != null && !db.haveCollect(s.hash)) out.add(s.hash);
        }
        return out;
    }

    /** Port of _checkCanSwapCoin: I am the receiver(state[4]) of a Minima HTLC coin. (package-private for tests) */
    void checkCanSwapCoin(JSONObject coin, int block) {
        final com.eurobuddha.atomix.TradingContext market = com.eurobuddha.atomix.TradingContext.active();
        final long generation = PublishGate.gen();
        String hash = MinimaHtlc.stateAt(coin, 5);
        if (hash.isEmpty()) return;
        // SECURITY (review 7 Nov, CRITICAL): the hashlock is counterparty-chosen. KISS `SHA2(secret) EQ hash` compares
        // BYTES exactly, but the ETH leg coerces it to 32 bytes (EthHtlc.b32 keeps the last 32), so a 0x00‖H lock got
        // an ETH counter-leg on H that the taker could withdraw while my Minima claim could never match. 32 bytes only.
        if (!hash.matches("0x[0-9A-Fa-f]{64}")) return;
        // 0.2.9: never answer (USDT counter-leg) or sign a claim against a lock its own script cannot run on
        if (!MinimaHtlc.lockSpendable(coin)) { logMismatchOnce(hash, "minima", "lock state is not spendable by its script (owner/timelock/ports) — ignored"); return; }
        int timelock = parseInt(MinimaHtlc.stateAt(coin, 3));
        String reqTokenAddr = stripReqToken(MinimaHtlc.stateAt(coin, 2));   // ERC20 the maker wants back
        String secret = db.getSecret(hash);

        if (secret != null) {
            // SECURITY (review 7 Nov): claiming reveals my secret. If this coin's refund opens within REVEAL_MIN_BLOCKS,
            // its owner can race my claim with a refund and then use the revealed secret on MY first leg. Too close =
            // don't reveal; my own first leg refunds at its timelock instead (no trade, no loss).
            if (iMadeTheSecret(hash) && timelock - block < REVEAL_MIN_BLOCKS) {
                logMismatchOnce(hash, "minima", "counter-leg refund opens in " + (timelock - block) + " blocks — not revealing the secret");
                return;
            }
            // I know the secret → claim this coin (reveals it via the notify coin).
            // FUND-SAFETY (backport from atomix-mds): the coin locked to me MUST be the currency I'm buying — a
            // taker's reqToken is the currency-agnostic literal 'minima', so amountTokenOk can't catch a maker
            // who locks a WORTHLESS coloured token of the right AMOUNT. Verify the coin's OWN tokenid against
            // the swap's buy-currency before revealing my secret (an honest maker always locks the right token).
            String expTok = expectedTokenId(db.getSwap(hash));
            if (!expTok.equalsIgnoreCase(coin.optString("tokenid", "0x00"))) {
                logMismatchOnce(hash, "minima", "wrong token locked to me");
                return;
            }
            String[] req = db.getRequest(hash);
            if (req != null && !amountTokenOk(req, MinimaHtlc.coinAmount(coin), reqTokenAddr, false)) {
                logMismatchOnce(hash, "minima", "counterparty amount/token mismatch");
                return;
            }
            // H1: SELF-HEALING gate (reuses the generic ethAttempt/ethRetryDue retry-window from F1, keyed
            // "claimM:"+hash). The OLD guard `inflight.add("claimM:")` was cleared ONLY in the claim callback —
            // so if a node command timed out and the callback was lost, the marker stuck forever and the claim
            // NEVER retried (the 30-min stall we hit). Now the timestamp is the gate: markEthAttempt stamps NOW
            // (same-cycle dedup), and after ETH_RETRY_SECS a lost/failed claim re-fires on its own. No inflight.
            if (db.haveCollect(hash) || !tryEthAttempt("claimM:" + hash)) return;   // MA-20: atomic due-check-and-mark
            db.setSwapStatus(hash, SwapDb.ST_CLAIMING);   // counterparty leg found — claiming now
            notifier.onSwapsChanged();
            SwapLog.d("claim MINIMA leg " + hash + " amount=" + MinimaHtlc.coinAmount(coin));
            MinimaHtlc.PostCb claimed = new MinimaHtlc.PostCb() {
                @Override public void ok(String txpowid) {
                    markSecretOut(hash);   // R3-1: only once the claim was really posted — a retry is then never blocked by the margin
                    db.logEvent(hash, SwapDb.EV_MINIMA_CLAIM_SUBMITTED, coin.optString("tokenid", "0x00"), MinimaHtlc.coinAmount(coin), txpowid);
                    notifier.onSwapsChanged();
                    SwapLog.d("claim SUBMITTED " + hash + " tx=" + txpowid + " — awaiting confirmation");
                }
                @Override public void err(String m) {
                    SwapLog.w("claim ERR " + hash + ": " + m + " (retries after the window)");
                    // leave the attempt timestamp → the next poll after ETH_RETRY_SECS retries it
                }
            };
            // Third review of 0.2.73 (F1/F2): only a FIRST reveal of my secret takes the guarded claim — inside the signing
            // queue it reads the tip afresh before the build and again right before the post, and records the attempt
            // (checked) before dispatch. Any other claim — a retry after an attempt, or a secret already public — is the
            // released 0.2.72 claim with nothing new in front of it; the margin above still holds a retry until the node
            // has accepted a post (EV_SECRET_OUT).
            if (iMadeTheSecret(hash) && !db.hasEvent(hash, SwapDb.EV_REVEAL_TRIED)) minima.claim(coin, hash, secret, revealGuard(hash, timelock), claimed);
            else minima.claim(coin, hash, secret, claimed);
            return;
        }

        // I don't know the secret → I'm a responder; lock the ETH counter-leg.
        // FUND-SAFETY (combine): only ever respond to a NEW take in the ACTIVE currency. The Minima settlement
        // scans are token-agnostic (so an in-flight swap in the OTHER currency is never stranded), which means a
        // STALE take coin of the non-active currency can surface here after a currency switch — matching it
        // against my active-currency order/price would misprice the counter-leg. Claiming a coin I'm OWED (secret
        // known, above) and refunding my own expired coins (checkExpiredMinima) stay token-agnostic; only this
        // new-liability path is gated.
        if (io.isShutdown() || halted()) return;   // stopped host/key mismatch: no new liability
        if (!minima.activeToken().equalsIgnoreCase(coin.optString("tokenid", "0x00"))) return;
        if (db.haveSentCounterParty(hash)) return;
        noteTip(block);
        final boolean otcLock = "TRUE".equals(MinimaHtlc.stateAt(coin, 7));
        if (timelock - block < CP_BLOCKS_CHECK) {                          // first leg too close to expiry
            // 0.2.56 (atomix-mds 0.1.83/0.1.84): a ladder lock not answered says why, once (an OTC lock stays quiet)
            if (!otcLock) declineTooClose(hash, timelock, block);
            return;
        }
        if (otcLock) {
            // OTC: respond ONLY if I'm the LP of an AGREED deal whose on-chain lock EXACTLY matches (otcVerifySell
            // is the fund-safety boundary), replacing the ladder acceptance gate.
            OtcDb.Deal d = otcLpDeal(hash);
            if (d == null || !otcVerifySell(coin, d, reqTokenAddr)) return;
        } else {
            // Take minimum: a NEW take worth under $1 of USDT (what they asked me to pay) is declined. A take I have already
            // begun answering has a row (recorded before the counter-leg broadcast) and is left to lockEthCounterLeg as before.
            final String tooSmall = db.getSwap(hash) == null ? Order.takeTooSmall(Order.usdWorth(MinimaHtlc.stateAt(coin, 1))) : null;
            if (tooSmall != null) { recordDecline(hash, "Maker declined: " + tooSmall, true); return; }
            // must match my published order — or (0.2.56) one of my orders replaced just before this lock was made
            if (!sellAnswerable(coin, reqTokenAddr, hash)) {
                // a lock already begun (its row is written before the broadcast) is never declined: its answer is in flight
                if (db.getSwap(hash) == null) recordSellDecline(hash, "gate", sellDeclineReason(coin, reqTokenAddr, timelock, block), false);
                return;
            }
        }
        final JSONObject operationCoin;
        try { operationCoin = new JSONObject(coin.toString()); }
        catch (org.json.JSONException invalid) { return; }
        final java.util.function.BooleanSupplier authorized = ethCounterLegGuard(operationCoin, hash, reqTokenAddr, market, generation);
        if (!authorized.getAsBoolean() || !inflight.add("cpEth:" + hash)) return;
        // CR-2: if the pool is shut down mid-call, release the marker we just claimed so the hash isn't wedged.
        submitIo(() -> lockEthCounterLeg(operationCoin, hash, reqTokenAddr, market, authorized), () -> inflight.remove("cpEth:" + hash));
    }

    /** TEST SEAM: the retry window is ETH_RETRY_SECS of real time, so a test proves the self-healing re-fire by
     *  ageing the marker rather than sleeping. Package-private — never called from app code. */
    static void ageRetryMarkerForTest(String key, long secondsAgo) {
        Long t = ethAttempt.get(key);
        if (t != null) ethAttempt.put(key, t - secondsAgo);
    }
    static void clearRetryMarkersForTest() { ethAttempt.clear(); }
    static void resetIdentityAlarmForTest() { identityAlarmRaised = false; }

    /** Is {@code coin} the Minima lock {@code s} records — its token (from sellToken) and its amount (sellAmount, or
     *  sellAmount at the 6dp grain the lock quantizes MxUSD to)? True when the row cannot say (no row, not a Minima
     *  leg, legacy label or no amount). */
    static boolean expectedLock(SwapDb.Swap s, JSONObject coin) {
        if (s == null || !s.myLegIsMinima || s.sellAmount == null || s.sellAmount.isEmpty()) return true;
        com.eurobuddha.atomix.TradingContext c = com.eurobuddha.atomix.TradingContext.forCoinLabel(s.sellToken);
        if (c == null) return true;
        if (!c.tokenId.equalsIgnoreCase(coin.optString("tokenid", ""))) return false;
        BigDecimal got = dec(MinimaHtlc.coinAmount(coin));
        return got.signum() > 0 && (got.compareTo(dec(s.sellAmount)) == 0 || got.compareTo(dec(MinimaHtlc.grain(s.sellAmount))) == 0);
    }

    /** (package-private for tests) */
    void checkExpiredMinima(JSONObject coin, int block) {
        long timelock = parseBlock(MinimaHtlc.stateAt(coin, 3));   // MI-1: -1 on garbage/overflow (never 0)
        String seenHash = MinimaHtlc.stateAt(coin, 5);
        // Record the coin the FIRST time we see it, whether or not it is expired yet. `coins depth:` walks
        // back a fixed number of blocks from the tip, so this lock will age out of view (256 on the hot path,
        // 1024 on the expired sweep) and from then on we could never refund it, because we could never find
        // it again. Write-once, so the earliest sighting is the one kept.
        // Only the lock the row says I made: anyone can send a coin with my key and this hash to the shared HTLC
        // address, and a write-once record of such a decoy would stand in for my real lock forever.
        if (expectedLock(db.getSwap(seenHash), coin))
            db.rememberLockCoin(seenHash, coin.optString("coinid", ""), MinimaHtlc.coinAmount(coin),
                    coin.optString("tokenid", "0x00"), MinimaHtlc.stateAt(coin, 0), MinimaHtlc.stateAt(coin, 4));
        if (timelock < 0 || block <= timelock) return;             // unparseable timelock → NEVER treat as expired
        String hash = seenHash;
        // SELF-HEALING gate, identical to the claim path above. The old guard was `inflight.add("refundM:")`
        // cleared ONLY inside ok()/err() — so when a node command's callback was lost (NodeApi drops pending
        // callbacks once the hosting Activity is finishing) the marker was never released and the refund NEVER
        // retried for the life of the process. `inflight` is static, so one lost callback wedged the foreground
        // AND background engines at once. The claim path was moved off this exact pattern; the refund path was
        // not, and a real 35.014005 MINIMA lock sat refundable-but-unrefunded because of it. A timestamp cannot
        // leak: worst case a lost callback costs one ETH_RETRY_SECS window before the next attempt.
        if (db.haveCollectExpired(hash) || !tryEthAttempt("refundM:" + hash)) return;   // MA-20: atomic due-check-and-mark
        submitMinimaRefund(hash, coin);
    }

    /** Reuse the ETH settlement rule: submission records are retryable; only chain evidence is terminal.
     * 0.2.73 (investigation Part 1 item 3: cards turned complete one per poll): EVERY due receipt is checked each poll,
     * oldest attempt first, at most {@link #RECEIPTS_PER_POLL} (each is one small node read), so the parts of a sweep
     * that settled together complete together. Shared throttle across foreground/background engines. The stored event
     * survives a restart and is checked even after the spent HTLC coin disappears from discovery. */
    static final int RECEIPTS_PER_POLL = 8;
    void confirmPendingMinima() {
        java.util.List<Object[]> due = new java.util.ArrayList<>();   // {attempted, event, hash}
        for (SwapDb.Swap swap : db.allSwaps()) {
            if (swap == null || swap.hash == null || SwapDb.ST_COMPLETE.equals(swap.status)
                    || SwapDb.ST_REFUNDED.equals(swap.status)) continue;
            for (SwapDb.Event e : db.getEvents(swap.hash)) {
                if (!SwapDb.EV_MINIMA_REFUND_SUBMITTED.equals(e.event) && !SwapDb.EV_MINIMA_CLAIM_SUBMITTED.equals(e.event)) continue;
                if (e.note == null || !e.note.matches("(?i)0x[0-9a-f]{64}")) continue;
                long attempted = ethAttempt.getOrDefault("receiptM:" + e.note, 0L);
                if (nowUnix() - attempted >= ETH_RETRY_SECS) due.add(new Object[]{attempted, e, swap.hash});
            }
        }
        // Rotate fairly: repeatedly missing recent receipts must not starve an older valid receipt.
        due.sort((x, y) -> Long.compare((Long) x[0], (Long) y[0]));
        int n = 0;
        for (Object[] d : due) {
            if (n >= RECEIPTS_PER_POLL) break;
            SwapDb.Event receipt = (SwapDb.Event) d[1];
            if (!tryEthAttempt("receiptM:" + receipt.note)) continue;
            n++;
            confirmReceipt(receipt, (String) d[2]);
        }
    }

    private void confirmReceipt(final SwapDb.Event receipt, final String hash) {
        final boolean refund = SwapDb.EV_MINIMA_REFUND_SUBMITTED.equals(receipt.event);
        minima.confirmationDepth(receipt.note, depth -> {
            if (depth < 2) return;
            SwapDb.Swap current = db.getSwap(hash);
            if (current == null || SwapDb.ST_COMPLETE.equals(current.status) || SwapDb.ST_REFUNDED.equals(current.status)) return;
            // Status first: a crash must not leave a permanent event veto on a nonterminal row.
            db.setSwapStatus(hash, refund ? SwapDb.ST_REFUNDED : SwapDb.ST_COMPLETE);
            db.logEvent(hash, refund ? SwapDb.EV_EXPIRED : SwapDb.EV_COLLECT, "minima", receipt.amount, receipt.note);
            ethAttempt.remove((refund ? "refundM:" : "claimM:") + hash);
            notifier.notify(refund ? "Swap refunded" : "Swap complete",
                    (refund ? "Reclaimed " : "Claimed ") + receipt.amount + " "
                            + com.eurobuddha.atomix.TradingContext.labelFor(receipt.token) + " — confirmed on-chain"
                            + (refund ? " (" + refundReason(hash) + ")" : ""));
            notifier.onSwapsChanged();
        }, error -> SwapLog.w("receipt " + hash + " ERR: " + error));
    }

    /** [io] lock the ETH counter-leg for a mxUSDT→ERC20 swap I'm responding to (now+1800s). */
    // Capture the same market/generation boundary used by the Minima responder before entering the IO queue.
    private java.util.function.BooleanSupplier ethCounterLegGuard(JSONObject coin, String hash, String reqTokenAddr,
            com.eurobuddha.atomix.TradingContext market, long generation) {
        final EthNet network = net;
        final EthRpc connection = rpc;
        final String ownerKey = myMinimaPk, ownerEth = myEth();
        return () -> {
            if (io.isShutdown() || halted() || network != net || connection != rpc
                    || generation != PublishGate.gen() || market != com.eurobuddha.atomix.TradingContext.active()
                    || !market.tokenId.equalsIgnoreCase(minima.activeToken())
                    || !market.tokenId.equalsIgnoreCase(coin.optString("tokenid", "0x00"))
                    || !java.util.Objects.equals(ownerKey, myMinimaPk) || !java.util.Objects.equals(ownerEth, myEth())) return false;
            if ("TRUE".equals(MinimaHtlc.stateAt(coin, 7))) {
                OtcDb.Deal deal = otcLpDeal(hash);
                return deal != null && otcVerifySell(coin, deal, reqTokenAddr);
            }
            return myOrder != null && myOrder.market() == market && sellAnswerable(coin, reqTokenAddr, hash);
        };
    }

    /** Review of 0.2.73 (high): the longest a maker's counter-leg may take from its re-check of the taker's lock
     *  ({@link #firstLegStillAnswerable}) to its broadcast — six blocks of the CP_BLOCKS_CHECK margin, at most. */
    static final long COUNTER_LEG_FRESH_MS = 5 * 60_000L;
    /** TEST SEAM: a monotonic millisecond clock for every in-process deadline (never the wall clock). */
    static java.util.function.LongSupplier monoClock = () -> System.nanoTime() / 1_000_000L;
    /** TEST SEAM: the longest the counter-leg re-check waits for each node read. */
    static long nodeReadWaitMs = 20_000;

    /** [io, blocking] null when the taker's lock {@code coin} is still unspent on chain and leaves at least
     *  {@link #CP_BLOCKS_CHECK} blocks at the tip read NOW; else why not (an unreadable tip or coin list is a no: nothing
     *  is locked on a reading that could not be made). */
    String firstLegStillAnswerable(JSONObject coin, String hash) {
        final String id = coin.optString("coinid", "");
        final long timelock = parseBlock(MinimaHtlc.stateAt(coin, 3));
        final int[] tip = {-1};
        final String[] err = {null};
        final java.util.concurrent.CountDownLatch read = new java.util.concurrent.CountDownLatch(1);
        minima.currentBlock(new MinimaHtlc.BlockCb() {
            @Override public void ok(int block) { tip[0] = block; read.countDown(); }
            @Override public void err(String m) { err[0] = m; read.countDown(); }
        });
        if (!awaitNode(read) || tip[0] <= 0) return "the chain tip could not be re-read before the lock (" + (err[0] == null ? "no answer" : err[0]) + ").";
        if (timelock < 0 || timelock - tip[0] < CP_BLOCKS_CHECK)
            return "the taker's lock refunds at block " + timelock + ", " + (timelock - tip[0]) + " blocks after the tip " + tip[0]
                    + " — under the " + CP_BLOCKS_CHECK + " a counter-leg needs.";
        final boolean[] unspent = {false};
        final java.util.concurrent.CountDownLatch scanned = new java.util.concurrent.CountDownLatch(1);
        final String[] scanErr = {null};
        minima.scanHtlcByHash(hash, 2, HTLC_SCAN_DEPTH, coins -> {
            for (int i = 0; i < coins.length(); i++) {
                JSONObject c = coins.optJSONObject(i);
                if (c != null && id.equalsIgnoreCase(c.optString("coinid", ""))) unspent[0] = true;
            }
            scanned.countDown();
        }, e -> { scanErr[0] = e; scanned.countDown(); });
        if (!awaitNode(scanned) || scanErr[0] != null)
            return "the taker's lock coin " + id + " could not be re-read before the lock (" + (scanErr[0] == null ? "no answer" : scanErr[0]) + ").";
        return unspent[0] ? null : "the taker's lock coin " + id + " is no longer unspent on chain (refunded or reorganised away).";
    }
    private static boolean awaitNode(java.util.concurrent.CountDownLatch l) {
        try { return l.await(nodeReadWaitMs, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
    }

    /** One maker USDT counter-leg at a time between its balance check and its broadcast (both engines of this process). */
    private static final Object USDT_LOCK_GATE = new Object();

    /** [io] null when this maker's USDT available — balance at the newest block less every signed, unmined USDT debit of
     *  this wallet (EthWallet.erc20AvailableRaw over the saved-intent journal) — covers {@code needRaw}; otherwise why not.
     *  An unreadable balance returns null: the lock goes out as before and the chain decides. */
    private String makerUsdtShort(EthNet.Token token, String owner, BigInteger needRaw) {
        try {
            com.eurobuddha.minimaapi.ethereum.EthereumTransactions.FundingSnapshot snap =
                    com.eurobuddha.minimaapi.ethereum.EthereumTransactions.shared().fundingSnapshot(net.chainId, owner);
            BigInteger avail = EthWallet.erc20AvailableRaw(rpc, net, token.address, owner, snap);
            return usdtShortText(avail, needRaw, token.decimals);
        } catch (Exception unreadable) {
            SwapLog.w("maker USDT balance unreadable (" + unreadable.getMessage() + ") — the lock is sent as before");
            return null;
        }
    }

    /** Pure: null when {@code availRaw} covers {@code needRaw}. */
    static String usdtShortText(BigInteger availRaw, BigInteger needRaw, int decimals) {
        if (availRaw == null || needRaw == null || availRaw.compareTo(needRaw) >= 0) return null;
        return "this maker's USDT available now (" + EthWallet.format(availRaw, decimals, decimals) + " USDT, after its locks still in flight)"
                + " is less than the " + EthWallet.format(needRaw, decimals, decimals) + " USDT this lock pays.";
    }

    private void lockEthCounterLeg(JSONObject coin, String hash, String reqTokenAddr,
                                   com.eurobuddha.atomix.TradingContext market,
                                   java.util.function.BooleanSupplier authorized) {
        boolean wroteNewRow = false;
        try {
            EthTx.requireAuthorized(authorized);
            EthNet.Token token = net.tokenByAddress(reqTokenAddr);
            if (token == null) { inflight.remove("cpEth:" + hash); return; }
            Credentials creds = wallet.creds();
            EthHtlc eth = new EthHtlc(rpc, creds, net, authorized);
            String tokenHuman = MinimaHtlc.stateAt(coin, 1);               // ERC20 amount the maker requested
            String reqMinimaHuman = MinimaHtlc.coinAmount(coin);        // mxUSDT they locked
            String receiverEth = MinimaHtlc.stateAt(coin, 6);             // maker's ETH address (ownereth)
            BigInteger sellRaw = parseUnits(tokenHuman, token.decimals);
            BigInteger reqRaw = parseUnits(reqMinimaHuman, 18);
            // Review of 0.2.73 (medium): a retry whose signed lock is already in the journal replays exactly those bytes,
            // paid from the reservation it already holds there — a funding check would count that same debit against it
            // and never let it go out again. Only a NEW lock is checked as a new liability. Third review (F5): detected
            // FIRST, so the gas check below does not charge a replay for a second lock either.
            final boolean replay = EthTx.pendingInJournal(net.chainId, creds.getAddress(), "lock:" + hash);
            // Don't commit this counter-leg if the wallet can't afford the newContract gas — an approve/lock that
            // the RPC rejects for gas would otherwise end as a silent mutual refund. GAS_LOCK is the dominant cost
            // (> the approve), so this one check covers the whole approve→lock sequence.
            if (!ethGasAffordable(hash, EthHtlc.GAS_LOCK, !replay)) { inflight.remove("cpEth:" + hash); return; }
            if (!approveIfReady(eth, token.address, sellRaw)) { inflight.remove("cpEth:" + hash); return; }
            // 0.2.73 (investigation Part 2 item 6): the USDT this lock pays must be there — the balance at the newest block
            // less every signed USDT debit of this wallet not yet mined (the saved-intent journal: earlier locks in flight).
            // Short: nothing is sent; the lock is answered on a later poll if the USDT is there then. The check and the
            // broadcast hold one lock, so two parallel answers cannot both pass on the same USDT — nor, third review (F4),
            // on the same ETH: a new lock's gas is checked again under it, after every lock signed before it is owed.
            synchronized (USDT_LOCK_GATE) {
            if (!replay && !ethGasAffordable(hash, EthHtlc.GAS_LOCK, true)) { inflight.remove("cpEth:" + hash); return; }
            final String usdtShort = replay ? null : makerUsdtShort(token, creds.getAddress(), sellRaw);
            if (usdtShort != null) {
                inflight.remove("cpEth:" + hash);
                recordSellDecline(hash, "retry", "Not answered yet: " + usdtShort + " Nothing went out; it is tried again on each poll while this lock leaves at least "
                        + CP_BLOCKS_CHECK + " blocks to answer it.", false);
                return;
            }
            // Review of 0.2.73 (high): the answer may have waited here behind other answers and RPC calls since the poll
            // that judged it. Re-read NOW, under the gate, that the taker's lock is still unspent and still leaves
            // CP_BLOCKS_CHECK blocks; then the lock must reach Ethereum within COUNTER_LEG_FRESH_MS of that reading (the
            // journal re-checks before signing and before broadcast), or nothing goes out.
            final String firstLeg = firstLegStillAnswerable(coin, hash);
            if (firstLeg != null) {
                inflight.remove("cpEth:" + hash);
                recordSellDecline(hash, "gone", "Not answered: " + firstLeg + " Nothing went out.", false);
                return;
            }
            final long checkedAt = monoClock.getAsLong();
            final EthHtlc lockEth = new EthHtlc(rpc, creds, net,
                    () -> authorized.getAsBoolean() && monoClock.getAsLong() - checkedAt <= COUNTER_LEG_FRESH_MS);
            // F2: the counter-leg MUST anchor to CHAIN time (block.timestamp) — STRICTLY. A device-clock
            // fallback here would re-open the very loss F2 closes: a fast phone clock pushes this leg's expiry
            // past the taker's first leg, letting them refund their leg AND claim mine. So if the chain read
            // fails (or is grossly implausible) we THROW → the catch below aborts this lock and the responder
            // retries next cycle; we never lock the counter-leg on a guessed clock.
            final SwapDb.Swap existing = db.getSwap(hash);
            final long chainNow = ethChainNowStrict();
            final long timelock = existing != null && !existing.myLegIsMinima && existing.myTimelock > 0
                    ? existing.myTimelock : chainNow + CP_SECS;
            if (timelock <= chainNow) throw new java.io.IOException("Saved Ethereum counter-leg expired; no new lock was sent.");
            EthTx.requireAuthorized(authorized);
            // CR-1: record the swap row SYNCHRONOUSLY (this io thread) BEFORE the broadcast, and log EV_CPSENT
            // synchronously AFTER it — both were in ui.post()s that a destroyed main thread can DROP. Losing the
            // row leaves a mined counter-leg with nothing to refund it (no contractsAsSender scan); losing
            // EV_CPSENT leaves haveSentCounterParty false, so the responder re-locks and DOUBLE-locks the leg.
            // The cpEth marker is likewise released here on the io thread, not in a droppable post.
            SwapDb.Swap s = baseSwap(hash, "RESPONDER", "MINIMA_TO_ERC20",
                    token.symbol, tokenHuman, market.coinLabel, reqMinimaHuman, receiverEth);
            s.myTimelock = timelock; s.myLegIsMinima = false; s.contractId = EthHtlc.contractId(hash);
            s.status = SwapDb.ST_LOCKED;
            db.upsertSwap(s);
            wroteNewRow = existing == null;
            ui.post(notifier::onSwapsChanged);
            String txhash = lockEth.newContract(myMinimaPk, receiverEth, hash,
                    BigInteger.valueOf(timelock), token.address, sellRaw, reqRaw, false);
            db.logEvent(hash, SwapDb.EV_CPSENT, "ETH:" + token.address, tokenHuman, txhash);
            inflight.remove("cpEth:" + hash);
            }
            ui.post(() -> notifier.notify("Locked your " + token.symbol, "Waiting for the counterparty to reveal the secret"));
        } catch (Exception e) {
            // 0.2.57: settle the row first; only then may another attempt start (the marker is released whatever happens)
            try { counterLegFailed(hash, e, wroteNewRow); } finally { inflight.remove("cpEth:" + hash); }
        }
    }

    /** 0.2.56 (port of atomix-mds 0.1.83 counterLegFailed; live 30 Nov 2026: a counter-leg failed, its row stayed LOCKED
     *  with no CPTXN_SENT and nothing said why). The durable signed-attempt journal (EthereumTransactions) already keeps
     *  every attempt's bytes before it is broadcast and re-sends exactly those, so a retry never pays twice; this says
     *  what happened, once per kind. An unknown outcome (Uncertain: it MAY be on chain) records CPTXN_TRY with the tx
     *  hash and keeps the row. Anything else sent nothing: a row this very attempt wrote is dropped (no CPTXN_SENT, no
     *  CPTXN_TRY: nothing of this hashlock was ever sent), so the next poll judges the lock afresh — and is told why
     *  again if it no longer fits. A superseded attempt (the market, wallet or order changed under it) stays quiet. */
    private void counterLegFailed(String hash, Exception e, boolean wroteNewRow) {
        boolean unknown = e instanceof com.eurobuddha.minimaapi.ethereum.EthereumTransactions.Uncertain;
        boolean superseded = e instanceof IllegalStateException && EthTx.SESSION_CHANGED.equals(e.getMessage());
        SwapLog.w("USDT counter-leg " + hash + (unknown ? " broadcast outcome unknown: " : superseded ? " superseded: " : " not sent: ") + e.getMessage());
        if (unknown) {
            String tx = ((com.eurobuddha.minimaapi.ethereum.EthereumTransactions.Uncertain) e).hash;
            boolean had = false;
            for (SwapDb.Event ev : db.getEvents(hash)) if (SwapDb.EV_CPTRY.equals(ev.event) && String.valueOf(tx).equalsIgnoreCase(ev.note)) had = true;
            if (!had) db.logEvent(hash, SwapDb.EV_CPTRY, "ETH:" + (net == null || net.token("USDT") == null ? "" : net.token("USDT").address), "", tx);
            recordSellDecline(hash, "unknown", "Not answered yet: the USDT counter-leg got no clear answer from Ethereum (tx " + tx
                    + "). Its signed transaction is kept and sent again on each poll — never a second one — until the contract is found on chain.", false);
            return;
        }
        if (wroteNewRow && !db.haveSentCounterParty(hash) && !db.hasEvent(hash, SwapDb.EV_CPTRY)) db.deleteSwap(hash);
        if (superseded) { ui.post(notifier::onSwapsChanged); return; }
        recordSellDecline(hash, "retry", "Not answered yet: the USDT counter-leg was not sent (" + e.getMessage() + "). Nothing went out; it is tried again on each poll while this lock leaves at least "
                + CP_BLOCKS_CHECK + " blocks to answer it.", false);
    }

    // ---- Ethereum side ([io]; blocking RPC) ----

    private void runEthChecks(final int minimaBlock) {
        EthHtlc eth;
        try { eth = new EthHtlc(rpc, wallet.creds(), net); } catch (Exception e) { SwapLog.skip("ethPass", "no ETH client: " + e.getMessage()); return; }
        SwapLog.skip("ethPass", "full pass");
        final String myEth = wallet.address();

        // Free any burst slot whose lock has confirmed on-chain (coinage:1 → its coin is safely spent, so the
        // NEXT take can lock), or whose watchdog fired (never confirmed → that one leg refunds; no wedge).
        final java.util.List<String> pendLegs;
        synchronized (CP_LOCKING) {
            pendLegs = new java.util.ArrayList<>(cpInFlight.keySet());
            // Prune stale CP_LOCKING markers (owning engine died mid-flight so its confirm-release never ran;
            // the DB row + haveSentCounterParty already dedup). Bounds the static map in a long-running process.
            CP_LOCKING.entrySet().removeIf(e -> nowUnix() - e.getValue() > CP_LOCK_TIMEOUT_SECS);
            cpAttempts.keySet().retainAll(CP_LOCKING.keySet());
        }
        for (String h : pendLegs) {
            Long since = cpLockSince.get(h);
            // MI-2: releaseCpLeg cleans the cp* maps but NOT the process-wide "cpMin:" marker — drop it here too,
            // so a leg whose lock callback was lost (dropped on a finishing Activity) doesn't leak the marker and
            // wedge that hash forever.
            if (since != null && nowUnix() - since > CP_LOCK_TIMEOUT_SECS) { releaseCpLeg(h); inflight.remove("cpMin:" + h); continue; }
            final CounterLeg attempt;
            synchronized (CP_LOCKING) { attempt = cpAttempts.get(h); }
            confirmMyLock(h, true, onChain -> {
                synchronized (CP_LOCKING) {
                    if (onChain && cpAttempts.get(h) == attempt) { releaseCpLeg(h); inflight.remove("cpMin:" + h); }
                }
            });
        }

        // PRIMARY (works on free/keyless RPCs): for every known swap, read its ETH leg by deterministic
        // contractId = sha256(hashlock) via getContract (eth_call) — claim, harvest the revealed preimage,
        // or refund. No eth_getLogs, which free nodes gate as an "archive" request.
        java.util.Set<String> termRaw = new java.util.HashSet<>(), termNorm = new java.util.HashSet<>();
        for (SwapDb.Swap s : db.allSwaps()) {
            if (SwapDb.ST_COMPLETE.equals(s.status) || SwapDb.ST_REFUNDED.equals(s.status)
                    || SwapDb.ST_ERROR.equals(s.status) && !ethLegUnproven(s)) {
                if (s.hash != null) { termRaw.add(s.hash); termNorm.add(MinimaHtlc.normKey(s.hash)); }
                continue;
            }
            try { checkEthContractFor(eth, s, myEth); } catch (Exception ignore) {}
            repriceMyEthLock(eth, s);
        }
        // Review MINOR: reap per-hash guard entries for terminal swaps so the static ethAttempt (and the
        // instance dedup sets) don't grow unbounded over a multi-day service — only CP_LOCKING was pruned before.
        if (!termRaw.isEmpty()) {
            ethAttempt.keySet().removeIf(k -> { int c = k.lastIndexOf(':'); return c >= 0 && termRaw.contains(k.substring(c + 1)); });
            cpNoted.removeAll(termRaw);         // keyed by raw hash
            incoming.removeAll(termNorm);       // keyed by normKey(hash)
            incomingSince.keySet().removeAll(termNorm);
            declined.removeAll(termNorm);
        }

        // Re-arm OTC buy-responder hashes from persisted EXECUTING deals. The EXECUTE that first added a hash to the
        // in-memory `incoming` set may have been handled by the OTHER engine (fg vs bg service) or a prior process,
        // leaving THIS engine's set empty after a restart/handoff. Deriving from the shared OtcDb makes the responder
        // fire regardless of which engine polls (and lets a stuck deal recover after an update).
        if (otcDb != null) {
            for (OtcDb.Deal d : otcDb.allDeals()) {
                if (OtcDb.ROLE_LP.equals(d.role) && OtcDb.ST_EXECUTING.equals(d.status)
                        && OtcOffer.LP_SELLS_MINIMA.equals(d.side) && d.hash != null && !d.hash.isEmpty())
                    incoming.add(d.hash);
            }
        }

        // BUY handshake (free-RPC-safe): a buyer told us the hashlock of a USDT lock addressed to us. Find it by
        // deterministic contractId via getContract (no eth_getLogs) and run the normal responder path (lock the
        // mxUSDT counter-leg). Once it becomes a known swap, the loop above + the secondary path take over.
        for (String hash : new java.util.ArrayList<>(incoming)) {
            if (processIncomingBuy(eth, myEth, hash, minimaBlock)) { incoming.remove(hash); incomingSince.remove(hash); }
        }

        // SECONDARY (best-effort): eth_getLogs to discover a brand-new incoming ERC20→mxUSDT lock whose
        // hashlock we don't know yet (the only case getContract can't cover). Needs an archive RPC; silently
        // skipped if the endpoint rejects eth_getLogs, so the sell-mxUSDT path keeps working on free nodes.
        try {
            long ethBlock = rpc.blockNumber().longValue();
            long cap = Math.max(0, ethBlock - ETH_SCAN_CAP);
            long recvFrom = scanFrom(ethBlock, 500, cap);
            for (EthHtlc.Contract c : eth.contractsAsReceiver(BigInteger.valueOf(recvFrom), BigInteger.valueOf(ethBlock))) {
                if (db.getSwap(c.hashlock) != null || db.haveCollect(c.hashlock)) continue;   // known swaps handled above
                try { checkCanCollectEth(eth, c, minimaBlock); } catch (Exception ignore) {}
            }
            lastEthScanned = ethBlock;
        } catch (Exception ignore) { /* free RPC without eth_getLogs — getContract path above still works */ }
    }

    /** Process ONE announced buy hashlock's ETH leg: if the taker's USDT lock is visible + addressed to me, run the
     *  responder path (lock the mxUSDT counter-leg). Shared by the runEthChecks incoming loop and the checkBuyNow
     *  fast-path. Returns true if the hash is terminal/handled and can be dropped from {@code incoming}. */
    private boolean processIncomingBuy(EthHtlc eth, String myEth, String hash, int minimaBlock) {
        if (db.getSwap(hash) != null || db.haveSentCounterParty(hash)) return true;   // already known — drop
        try {
            EthHtlc.Contract c = eth.getContract(EthHtlc.contractId(hash));
            if (c == null) {
                if (noticeExpired(hash, System.currentTimeMillis())) { dropIncoming(hash); return true; }
                SwapLog.d("buy " + hash + ": getContract NULL (USDT lock not visible on RPC yet) — retry"); return false;
            }
            if (c.withdrawn || c.refunded) return true;                   // terminal — stop polling it
            if (c.receiver != null && c.receiver.equalsIgnoreCase(myEth)) { SwapLog.d("buy " + hash + ": USDT lock visible, receiver=me → evaluate"); checkCanCollectEth(eth, c, minimaBlock); }
            else recordDecline(hash, "Maker declined: your USDT lock pays " + (c.receiver == null ? "nobody" : c.receiver) + ", not this maker's " + myEth + ".", true);
        } catch (Exception ignore) {}
        return false;
    }

    /** Discovery fast-path: act on ONE freshly-announced buy handshake IMMEDIATELY instead of waiting for the next
     *  ~90s poll (cuts a full poll cycle off buy discovery). Same guards as the poll loop (the getSwap/CP_LOCKING
     *  dedup in checkCanCollectEth) → idempotent and fund-safe, just earlier. Called from addIncoming on a NEW hash. */
    public void checkBuyNow(final String hash) {
        if (!ready() || hash == null || hash.isEmpty()) return;
        if (db.getSwap(hash) != null || db.haveSentCounterParty(hash)) return;   // already handled
        minima.currentBlock(new MinimaHtlc.BlockCb() {
            @Override public void ok(int block) {
                submitIo(() -> {
                    EthHtlc eth;
                    try { eth = new EthHtlc(rpc, wallet.creds(), net); } catch (Exception e) { return; }
                    processIncomingBuy(eth, wallet.address(), hash, block);
                });
            }
            @Override public void err(String m) { /* node busy; the next poll covers it */ }
        });
    }

    /** Read one swap's ETH leg by deterministic contractId and drive it: claim (receiver), harvest the
     *  revealed secret / refund (sender). All via getContract/withdraw/refund — no eth_getLogs. */
    private void checkEthContractFor(EthHtlc eth, SwapDb.Swap s, String myEth) throws Exception {
        final String hash = s.hash;
        final String contractId = EthHtlc.contractId(hash);
        EthHtlc.Contract gc = eth.getContract(contractId);
        if (gc == null) { finalizeIfNeverLocked(eth, s); return; }   // the ETH leg isn't locked (yet?)

        boolean iAmReceiver = gc.receiver != null && gc.receiver.equalsIgnoreCase(myEth);
        boolean iAmSender = gc.owner != null && gc.owner.equalsIgnoreCase(myEth);
        // contractId = sha256(hash): ONE contract per swap, so "refunded" proves the taker's leg is gone whoever the
        // receiver reads as (an ERROR responder row under an older ETH key would otherwise be re-read forever).
        if (gc.refunded && !iAmReceiver && ethLegUnproven(s)) {
            db.logEvent(hash, SwapDb.EV_ETH_LEG_REFUNDED, "eth-read", "", "contract " + contractId);
            return;
        }

        if (iAmReceiver) {
            // gc.withdrawn is AUTHORITATIVE: only the receiver (me) can withdraw, so it means MY claim settled.
            // Finalize on it — never on the broadcast ack — so a dropped tx retries below instead of being
            // marked COMPLETE while the USDT is still in the vault.
            if (gc.withdrawn) { confirmEthWithdrawn(hash, s); return; }
            if (gc.refunded) {                     // counterparty refunded before I claimed — this leg is gone
                // Handover.stuck's proof that no collect is owed (a responder may never have learned the secret).
                // token "eth-read" + "contract …" note: never parsed as an Ethereum tx by the CSV export (tools/dexHistory)
                if (!db.hasEvent(hash, SwapDb.EV_ETH_LEG_REFUNDED)) db.logEvent(hash, SwapDb.EV_ETH_LEG_REFUNDED, "eth-read", "", "contract " + contractId);
                finalizeEthLost(hash);
                return;
            }
            String secret = db.getSecret(hash);
            if (secret == null) return;            // (responder before harvesting the secret — nothing to do yet)
            String[] req = db.getRequest(hash);
            if (req != null) {
                String tokenHuman = EthWallet.format(gc.amount, decimalsOf(gc.tokenContract), 18);
                if (!amountTokenOk(req, tokenHuman, gc.tokenContract, true)) {
                    logMismatchOnce(hash, "ETH:" + gc.tokenContract, "counterparty amount/token mismatch");
                    return;
                }
            }
            // Third review of 0.2.73 (F2): a withdraw of an earlier attempt (or process) that an RPC accepted, or that the
            // mempool or the chain now shows, made the secret public: the margin no longer holds its retry back.
            if (iMadeTheSecret(hash) && withdrawSeenOut(contractId)) markSecretOut(hash);
            if (!revealWindowOk(hash, gc.timelock)) return;       // SECURITY (review 7 Nov): never reveal into a closing window
            if (iMadeTheSecret(hash) && !secondEndpointAgrees(eth, contractId, gc)) return;   // …nor on one RPC's word
            broadcastEthWithdraw(eth, contractId, hash, secret, gc.timelock);   // retryable; confirmed next cycle via gc.withdrawn
        } else if (iAmSender) {
            if (gc.withdrawn) {
                // The counterparty revealed the preimage IN the contract — read it directly (no eth_getLogs).
                if (gc.preimage != null && EthRpc.hexToBig(gc.preimage).signum() != 0 && MinimaHtlc.verifyPreimage(gc.preimage, hash) && db.insertSecret(hash, gc.preimage)) {
                    ui.post(() -> { notifier.notify("Secret revealed", "Claiming your side of the swap"); notifier.onSwapsChanged(); });
                }
            } else if (gc.refunded) {
                confirmEthRefunded(hash);          // AUTHORITATIVE: the vault says this leg is refunded — finalize
            } else if (nowUnix() > gc.timelock) {
                broadcastEthRefund(eth, contractId, hash);   // retryable; confirmed next cycle via gc.refunded
            }
        }
    }

    // ---- F1: broadcast vs. confirmation, split apart -----------------------------------------------------
    // The bug this fixes: refund()/withdraw() used to write the terminal status (+ the EV_ guard row) right
    // after eth_sendRawTransaction — a broadcast ACK, not a mined receipt. A dropped or fee-replaced tx (very
    // possible: the ETH wallet is shared byte-for-byte with minimaSwap, so nonces can collide) then looked
    // "done", was skipped by allSwaps(), and never retried — stranding the USDT with no in-app recovery. Now
    // broadcast is retryable + idempotent, and the terminal status is written ONLY when the contract's own
    // withdrawn/refunded flag — re-read every cycle by checkEthContractFor — confirms it.

    /** Broadcast a withdraw (reveals the preimage, claims the USDT). Never finalizes — {@code gc.withdrawn}
     *  does, on a later cycle. Spaced by ETH_RETRY_SECS so a dropped tx re-sends (with a healed nonce) rather
     *  than stranding, and so a still-pending tx isn't piled behind. */
    private void broadcastEthWithdraw(EthHtlc eth, String contractId, String hash, String secret, long counterLegTimelock) {
        if (!ethRetryDue("wdEth:" + hash) || !inflight.add("wdEth:" + hash)) return;
        if (!ethGasAffordable(hash, EthHtlc.GAS_WITHDRAW)) { inflight.remove("wdEth:" + hash); return; }
        try {
            markEthAttempt("wdEth:" + hash);
            db.setSwapStatus(hash, SwapDb.ST_CLAIMING);
            ui.post(notifier::onSwapsChanged);
            // Re-review of 0.2.73 (high): a FIRST reveal re-checks the margin inside the journal, before signing and before
            // broadcast, from the chain read at each check — the second-endpoint reads and the account's queue come between
            // the check above and the wire. Any other withdraw (a retry of a journaled attempt, a secret already public) is
            // the released 0.2.72 withdraw, nothing new in front of it (third review, F1).
            if (iMadeTheSecret(hash) && !withdrawTried(contractId)) eth.withdraw(contractId, secret, revealWindowHolds(eth, contractId, hash, counterLegTimelock));
            else eth.withdraw(contractId, secret);   // ack only; success is confirmed on-chain, not here
            markSecretOut(hash);                   // R3-1: only once it was really broadcast — a retry is then never blocked by the margin
        } catch (Exception e) {
            // pre-mine failure (RPC/nonce/gas) → nothing committed; the next cycle retries after the window.
            // LOGGED: a swap can sit in CLAIMING for hours on repeated failures here — silence made that
            // undiagnosable from logcat.
            SwapLog.w("wdEth ERR " + hash + ": " + e.getMessage() + " (retries after the window)");
        } finally { inflight.remove("wdEth:" + hash); }
    }

    /** A lock still useful if it mines: the taker needs REVEAL_MIN_SECS to claim a maker's lock; the maker answers a
     *  taker's lock only with CP_SECS_CHECK left. Five minutes of slack for the replacement itself to mine. */
    static boolean lockWorthRepricing(String role, long timelock, long now) {
        long need = ("INITIATOR".equals(role) ? CP_SECS_CHECK : REVEAL_MIN_SECS) + 300;
        return timelock > 0 && timelock - now >= need;
    }

    /** 8 Nov: a maker's USDT lock went out at 0.6 gwei, the base fee spiked 50x, and nothing ever re-priced it
     *  (withdraw/refund retry at today's price; a lock is sent once). Every ETH_RETRY_SECS, re-sign my own unmined lock at
     *  today's price - the journal's saved bytes, so no new liability - while it can still do its job. */
    void repriceMyEthLock(EthHtlc eth, SwapDb.Swap s) {   // package-private: LockRepriceCancelTest
        if (s.myLegIsMinima || s.hash == null || s.myTimelock <= 0) return;
        SwapLog.skip("lockWatch " + s.hash, s.status + " timelock " + s.myTimelock);
        cancelExpiredEthLock(eth, s);
        // Re-signing the journal's saved bytes adds no liability, so only the identity / hand-over halts stop it — not a
        // host's new-liability gate (AtomiX before its Trading Account exists still drains node-key locks this way).
        boolean stop = com.eurobuddha.atomix.IdentityWatch.halted() || com.eurobuddha.atomix.Handover.active();
        if (stop || com.eurobuddha.atomix.eth.EthTx.stuckLockTest() || !lockWorthRepricing(s.role, s.myTimelock, ethNowSoft())) return;
        if (!tryEthAttempt("repriceE:" + s.hash)) return;
        if (!ethGasAffordable(s.hash, EthHtlc.GAS_LOCK)) return;
        try {
            String tx = eth.repriceLock(s.hash);
            if (tx != null) {
                SwapLog.w("lock REPRICED " + s.hash + " tx=" + tx);
                db.logEvent(s.hash, SwapDb.EV_LOCK_REPRICED, "ETH", "", tx);
                ui.post(notifier::onSwapsChanged);
            }
        } catch (Exception e) {
            SwapLog.w("lock reprice ERR " + s.hash + ": " + e.getMessage());
        }
    }

    /** 8 Nov: a lock still unmined after its OWN deadline can only cost a refund later, and it holds the account's nonce
     *  so every later Ethereum send queues behind it. Cancel it: a 0-value self-transfer at the same nonce (journal-tracked,
     *  so whichever mines settles the row). STRICT chain time: a fast phone clock must never cancel a lock still in its
     *  window. A cancel of a lock that already mined is a no-op (the journal settles it first); one racing the lock is
     *  fund-safe either way (the lock mines expired and refunds, or the cancel mines and nothing was locked). */
    private void cancelExpiredEthLock(EthHtlc eth, SwapDb.Swap s) {
        if (!ownEthLockPending(s.status) || !ethRetryDue("cancelE:" + s.hash)) return;
        try {
            if (ethChainNowStrict() <= s.myTimelock) return;
        } catch (Exception e) { SwapLog.skip("cancel " + s.hash, "chain clock unreadable: " + e.getMessage()); return; }
        if (!tryEthAttempt("cancelE:" + s.hash)) return;
        if (!ethGasAffordable(s.hash, BigInteger.valueOf(21000))) return;
        try {
            String tx = eth.cancelLock(s.hash);
            if (tx == null) SwapLog.skip("cancel " + s.hash, "nothing to cancel: the lock settled, or no saved lock for it");
            if (tx != null) {
                SwapLog.w("lock CANCELLED " + s.hash + " tx=" + tx);
                if (!db.hasEvent(s.hash, SwapDb.EV_LOCK_CANCELLED)) {
                    db.logEvent(s.hash, SwapDb.EV_LOCK_CANCELLED, "ETH", "", tx);
                    ui.post(notifier::onSwapsChanged);
                }
            }
        } catch (Exception e) {
            SwapLog.w("lock cancel ERR " + s.hash + ": " + e.getMessage());
        }
    }

    /** Broadcast a refund of my own expired leg. Never finalizes — {@code gc.refunded} does, on a later cycle. */
    private void broadcastEthRefund(EthHtlc eth, String contractId, String hash) {
        if (!ethRetryDue("refundE:" + hash) || !inflight.add("refundE:" + hash)) return;
        if (!ethGasAffordable(hash, EthHtlc.GAS_REFUND)) { inflight.remove("refundE:" + hash); return; }
        try {
            markEthAttempt("refundE:" + hash);
            final String tx = eth.refund(contractId);
            SwapLog.w("refund SENT " + hash + " tx=" + tx);
            if (tx != null && !tx.isEmpty() && !db.hasEvent(hash, SwapDb.EV_REFUND_SENT)) {
                db.logEvent(hash, SwapDb.EV_REFUND_SENT, "ETH", "", tx);
                ui.post(() -> { notifier.notify("Refund sent", "Returning your tokens to " + myEth() + " — tx " + tx); notifier.onSwapsChanged(); });
            }
        } catch (Exception e) {
            // pre-mine failure → nothing committed; retry next cycle after the window
            SwapLog.w("refundE ERR " + hash + ": " + e.getMessage() + " (retries after the window)");
        } finally { inflight.remove("refundE:" + hash); }
    }

    /** An ERROR responder row (my Minima lock, the taker's Ethereum leg to collect) with no recorded proof that leg
     *  was collected or refunded: keep reading its contract so the proof (or the collect) can still be recorded —
     *  {@link com.eurobuddha.atomix.Handover#stuck} will not release the row without it. */
    private boolean ethLegUnproven(SwapDb.Swap s) {
        return s.hash != null && "RESPONDER".equals(s.role) && s.myLegIsMinima && SwapDb.ST_ERROR.equals(s.status)
                && !db.haveCollect(s.hash) && !db.hasEvent(s.hash, SwapDb.EV_ETH_LEG_REFUNDED);
    }

    /** Finalize a withdraw once the contract confirms it settled. Idempotent (single terminal write + notify). */
    private void confirmEthWithdrawn(String hash, SwapDb.Swap s) {
        ethAttempt.remove("wdEth:" + hash);
        SwapDb.Swap cur = db.getSwap(hash);
        if (cur != null && SwapDb.ST_COMPLETE.equals(cur.status)) return;
        if (!db.haveCollect(hash)) db.logEvent(hash, SwapDb.EV_COLLECT, "ETH", "", "confirmed on-chain");
        db.setSwapStatus(hash, SwapDb.ST_COMPLETE);
        ui.post(() -> { notifier.notify("Swap complete", "Withdrew your " + com.eurobuddha.atomix.TradingContext.shown(s.buyToken)); notifier.onSwapsChanged(); });
    }

    /** Finalize a refund once the contract confirms it. Idempotent (single terminal write + notify). */
    private void confirmEthRefunded(String hash) {
        ethAttempt.remove("refundE:" + hash);
        SwapDb.Swap cur = db.getSwap(hash);
        if (cur != null && SwapDb.ST_REFUNDED.equals(cur.status)) return;
        if (!db.haveCollectExpired(hash)) db.logEvent(hash, SwapDb.EV_EXPIRED, "ETH", "", "confirmed on-chain");
        db.setSwapStatus(hash, SwapDb.ST_REFUNDED);
        final String reason = "Reclaimed your tokens — " + refundReason(hash);   // 0.1.41: say WHY, not a bare "Reclaimed your tokens"
        SwapLog.w("refund CONFIRMED " + hash + " — " + reason);
        ui.post(() -> { notifier.notify("Swap refunded", reason); notifier.onSwapsChanged(); });
    }

    /** The counterparty refunded the ETH leg I was to receive (I missed my claim window), so this swap failed
     *  for me. Mark it terminal ONCE so checkEthContractFor stops re-polling it forever; my own first leg, if
     *  any, refunds independently at its own timelock (that path is not gated on this status). */
    private void finalizeEthLost(String hash) {
        SwapDb.Swap cur = db.getSwap(hash);
        if (cur == null || SwapDb.ST_ERROR.equals(cur.status) || SwapDb.ST_REFUNDED.equals(cur.status)
                || SwapDb.ST_COMPLETE.equals(cur.status)) return;
        db.setSwapStatus(hash, SwapDb.ST_ERROR);
        ui.post(notifier::onSwapsChanged);
    }

    /** Past my timelock by this much, a lock that never landed can be told apart from one that is merely slow:
     *  my own refund window has been open an hour, so a contract that ever existed would still read back. */
    static final long NEVER_LOCKED_MARGIN_SECS = 60 * 60;
    private static final java.util.concurrent.atomic.AtomicInteger neverLockedPair = new java.util.concurrent.atomic.AtomicInteger();

    /** A row whose OWN Ethereum lock never landed stays STARTED (ETH-first initiator) or LOCKED (responder: the
     *  counter-leg row is written LOCKED before newContract) forever and blocks the Dexicon handover. Role-agnostic:
     *  any !myLegIsMinima row in STARTED/LOCKED with a timelock. Once chain time is past my timelock +
     *  {@link #NEVER_LOCKED_MARGIN_SECS} — a newContract can no longer succeed and a contract that ever existed
     *  would still read back (contractId = sha256(hash), one contract per hash) — {@link #neverLockedEvidence}
     *  must hold on TWO independent built-in endpoints; only then is the row finalized (ERROR + an
     *  {@link SwapDb#EV_NEVER_LOCKED} event naming both endpoints and what each read). Any read failure or
     *  disagreement leaves it as it is; the next pair is tried after the retry window. (package-private for tests) */
    void finalizeIfNeverLocked(EthHtlc eth, SwapDb.Swap s) {
        if (s.myLegIsMinima) { finalizeIfMinimaNeverLocked(s); return; }
        if (s.myTimelock <= 0 || !ownEthLockPending(s.status)) return;
        long notBefore = s.myTimelock + NEVER_LOCKED_MARGIN_SECS;
        if (nowUnix() <= notBefore || !tryEthAttempt("neverLocked:" + s.hash)) return;
        String evidence = null;
        if (db.hasEvent(s.hash, SwapDb.EV_NEVER_LOCKED)) evidence = "recorded";
        else {
            // Every recorded attempt (the first lock and each fee replacement) must read unknown or reverted.
            int pair = neverLockedPair.getAndIncrement();
            java.util.List<String> txs = ethLockTxs(s.hash);
            if (txs.isEmpty()) txs.add(null);
            for (String tx : txs) {
                String e = neverLockedEvidence(rpc, eth, EthHtlc.contractId(s.hash), notBefore, pair, tx, myEth());
                if (e == null) return;
                evidence = evidence == null ? e : evidence + " | " + e;
            }
        }
        if (evidence == null) return;
        SwapDb.Swap cur = db.getSwap(s.hash);
        if (cur == null || !ownEthLockPending(cur.status)) return;
        // Evidence BEFORE status: an ERROR row without it would block the handover with nothing left to re-check it.
        if (!"recorded".equals(evidence)) db.logEvent(s.hash, SwapDb.EV_NEVER_LOCKED, "ETH", "", evidence);
        db.setSwapStatus(s.hash, SwapDb.ST_ERROR);
        SwapLog.w("swap " + s.hash + ": ETH lock never landed — " + evidence);
        ui.post(notifier::onSwapsChanged);
    }

    /** 0.2.52, the Minima twin of the rule above: a SELL I started whose Minima lock never landed (a refused send before
     *  0.2.52, or a reply lost on a lock that never mined) stays STARTED, "waiting for the maker", forever. Called from
     *  {@link #checkEthContractFor} only when the Ethereum read for its hash returned NO contract. {@link
     *  #minimaGhostEvidence} decides from the row and its recorded chain evidence; then the evidence event first, then
     *  ERROR, exactly as above. Nothing here reads a chain or moves a coin, and every refund path keeps running for an
     *  ERROR row (sweepExpiredMinima, scanMyHtlcByKey), so a lock that lands after this is still refunded. */
    private void finalizeIfMinimaNeverLocked(SwapDb.Swap s) {
        if (s.hash == null) return;
        final String evidence = minimaGhostEvidence(s, db.getEvents(s.hash), db.rememberedLockCoin(s.hash), EthHtlc.contractId(s.hash));
        if (evidence == null) return;
        SwapDb.Swap cur = db.getSwap(s.hash);
        if (cur == null || !SwapDb.ST_STARTED.equals(cur.status) || db.hasEvent(s.hash, SwapDb.EV_NEVER_LOCKED)) return;
        db.logEvent(s.hash, SwapDb.EV_NEVER_LOCKED, "minima", "", evidence);
        db.setSwapStatus(s.hash, SwapDb.ST_ERROR);
        SwapLog.w("swap " + s.hash + ": Minima lock never landed — " + evidence);
        ui.post(notifier::onSwapsChanged);
    }

    /** Events that show a lock existed, moved, or that the secret left this device: any one of them and the row is never
     *  called never-locked. */
    private static final java.util.Set<String> LOCK_EXISTED = new java.util.HashSet<>(java.util.Arrays.asList(
            SwapDb.EV_STARTED, SwapDb.EV_CPSENT, SwapDb.EV_COLLECT, SwapDb.EV_EXPIRED, SwapDb.EV_MINIMA_CLAIM_SUBMITTED,
            SwapDb.EV_MINIMA_REFUND_SUBMITTED, SwapDb.EV_SECRET_OUT, SwapDb.EV_REFUND_SENT, SwapDb.EV_LOCK_SPENT,
            SwapDb.EV_LOCK_PRESENT, SwapDb.EV_ETH_LEG_REFUNDED, SwapDb.EV_NEVER_LOCKED));

    private static final java.util.regex.Pattern ABSENT_BLOCKS = java.util.regex.Pattern.compile("read at minima blocks (\\d{1,18}) and (\\d{1,18})");

    /** The evidence that the sell {@code s} never locked anything, or null. ALL of:
     *  <ol><li>a sell I started: role INITIATOR, direction MINIMA_TO_ERC20, my leg Minima, status STARTED, a timelock;</li>
     *  <li>no lock coin ever recorded ({@link SwapDb#rememberLockCoin} is written the first time ANY scan sees my lock);</li>
     *  <li>none of {@link #LOCK_EXISTED}: no acknowledged lock, claim, refund, collect, revealed secret, "present"
     *      reading, spent reading or Ethereum-leg event;</li>
     *  <li>{@link SwapDb#EV_LOCK_ABSENT}: two readings at live chain tips at least {@link #LOCK_GONE_CONFIRM_BLOCKS}
     *      apart, the first at least {@link #REFUND_EVIDENCE_MARGIN_BLOCKS} (~1 h) past the timelock, each made only after a deep scan (both HTLC addresses, depth
     *      {@link #REFUND_SCAN_DEPTH}, megammr) found nothing, each a depth-free {@code coins relevant:true} read of both
     *      HTLC addresses filtered by the hash that found no lock of mine, the second after the node's keys were re-read
     *      (see {@link #observeLock}). Every read failure wrote nothing, so a failure can never reach here;</li>
     *  <li>the caller's Ethereum read found no contract for the hash ({@code contractId}): the secret never went into a
     *      contract, so no maker could have claimed my lock with it.</li></ol>
     *  Why depth is covered: the deep scan alone only reaches {@link #REFUND_SCAN_DEPTH} blocks back (past
     *  myTimelock − {@link #TIMELOCK_BLOCKS} + {@link #REFUND_SCAN_DEPTH} a lock made at the start would be older than
     *  its walk, unless the node runs MegaMMR), so it is NOT the absence evidence. The relevant:true read is: the node
     *  carries an unspent coin holding my key forward at any age, so it covers the lock's whole possible lifetime (no
     *  lock can predate the row). A lock that existed and was SPENT is excluded by 3, 4 and 6: my own refund records the
     *  coin and its events, and a maker's claim needs the secret, which leaves only through my Ethereum withdraw (status
     *  CLAIMING, EV_SECRET_OUT, and a contract). Package-private for tests. */
    static String minimaGhostEvidence(SwapDb.Swap s, java.util.List<SwapDb.Event> events, JSONObject rememberedCoin,
                                      String contractId) {
        if (s == null || s.hash == null || !"INITIATOR".equals(s.role) || !"MINIMA_TO_ERC20".equals(s.direction)
                || !s.myLegIsMinima || !SwapDb.ST_STARTED.equals(s.status) || s.myTimelock <= 0) return null;
        long notBefore = s.myTimelock + REFUND_EVIDENCE_MARGIN_BLOCKS;
        if (rememberedCoin != null || events == null) return null;
        String absent = null;
        for (SwapDb.Event e : events) {
            if (LOCK_EXISTED.contains(e.event)) return null;
            if (SwapDb.EV_LOCK_ABSENT.equals(e.event) && absent == null) absent = e.note;
        }
        if (absent == null) return null;
        java.util.regex.Matcher m = ABSENT_BLOCKS.matcher(absent);
        if (!m.find()) return null;
        long first = Long.parseLong(m.group(1)), second = Long.parseLong(m.group(2));
        if (first < notBefore || second < first + LOCK_GONE_CONFIRM_BLOCKS) return null;
        return "no lock found on chain: " + absent + "; no lock coin ever recorded; getContract " + contractId
                + " returned no contract; both readings past timelock " + s.myTimelock + " + " + REFUND_EVIDENCE_MARGIN_BLOCKS + " blocks";
    }

    private static boolean ownEthLockPending(String status) {
        return SwapDb.ST_STARTED.equals(status) || SwapDb.ST_LOCKED.equals(status);
    }

    /** Every tx hash of my own Ethereum lock for {@code hash}: EV_STARTED (initiator) or EV_CPSENT (responder), then each
     *  EV_LOCK_REPRICED fee replacement, on an "ETH:" token. Empty if none was recorded (newContract threw, or the answer was lost). */
    private java.util.List<String> ethLockTxs(String hash) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (SwapDb.Event e : db.getEvents(hash)) {
            if ((SwapDb.EV_STARTED.equals(e.event) || SwapDb.EV_CPSENT.equals(e.event) || SwapDb.EV_LOCK_REPRICED.equals(e.event))
                    && e.token != null && e.token.startsWith("ETH") && e.note != null && e.note.matches("(?i)0x[0-9a-f]{64}")
                    && !out.contains(e.note))
                out.add(e.note);
        }
        return out;
    }

    /** Evidence that contract {@code contractId} does not exist and never will, from two consecutive entries of
     *  {@link EthRpc#fallbacks()} starting at {@code pair}. EACH endpoint must show, in this order:
     *  <ol><li>a latest block whose time is past {@code notBefore};</li>
     *  <li>if a lock tx was recorded: {@code eth_getTransactionByHash} null, or mined with a receipt of status 0x0
     *      (a pending or successful tx refuses);</li>
     *  <li>{@code wallet}'s pending nonce equal to its latest nonce (nothing of mine waiting to mine);</li>
     *  <li>a zero-sender getContract pinned to the block number read in 1 (not "latest", so 1 and 4 are one block).</li></ol>
     *  Null on any failure, unreadable or malformed answer, a not-yet-late chain, a missing wallet, or a contract. */
    static String neverLockedEvidence(EthRpc rpc, EthHtlc eth, String contractId, long notBefore, int pair,
                                      String lockTx, String wallet) {
        if (wallet == null || wallet.isEmpty()) return null;
        java.util.List<String> eps = EthRpc.fallbacks();
        StringBuilder ev = new StringBuilder("getContract " + contractId + " returned no contract on");
        for (int i = 0; i < 2; i++) {
            String ep = eps.get(Math.floorMod(pair + i, eps.size()));
            try {
                long[] head = rpc.latestBlockOn(ep);
                if (head[1] <= notBefore) return null;
                String txNote = "no lock tx recorded";
                if (lockTx != null) {
                    Object tx = rpc.callOn(ep, "eth_getTransactionByHash", new JSONArray().put(lockTx));
                    if (tx == null || tx == JSONObject.NULL) txNote = "lock tx " + lockTx + " unknown";
                    else {
                        if (!(tx instanceof JSONObject) || ((JSONObject) tx).isNull("blockNumber")
                                || ((JSONObject) tx).optString("blockNumber", "").isEmpty()) return null;   // pending
                        Object rc = rpc.callOn(ep, "eth_getTransactionReceipt", new JSONArray().put(lockTx));
                        if (!(rc instanceof JSONObject) || !"0x0".equals(((JSONObject) rc).optString("status"))) return null;
                        txNote = "lock tx " + lockTx + " reverted (status 0x0)";
                    }
                }
                java.math.BigInteger pending = EthRpc.transactionCount(rpc.callOn(ep, "eth_getTransactionCount", new JSONArray().put(wallet).put("pending")));
                java.math.BigInteger latest = EthRpc.transactionCount(rpc.callOn(ep, "eth_getTransactionCount", new JSONArray().put(wallet).put("latest")));
                if (!pending.equals(latest)) return null;
                if (eth.getContractOn(ep, contractId, "0x" + Long.toHexString(head[0])) != null) return null;
                ev.append(i == 0 ? " " : " and ").append(ep).append(" at block ").append(head[0])
                        .append(" (time ").append(head[1]).append("; ").append(txNote).append("; ").append(wallet)
                        .append(" nonce ").append(latest).append(" with nothing pending)");
            } catch (Exception e) {
                SwapLog.w("never-locked check " + contractId + " on " + ep + ": " + e.getMessage());
                return null;
            }
        }
        return ev.append(", both past timelock + ").append(NEVER_LOCKED_MARGIN_SECS).append("s (").append(notBefore).append(')').toString();
    }

    private boolean ethRetryDue(String key) { return nowUnix() - ethAttempt.getOrDefault(key, 0L) >= ETH_RETRY_SECS; }
    private void markEthAttempt(String key) { ethAttempt.put(key, nowUnix()); }

    /** True iff this wallet can cover gas for one HTLC op of {@code gasLimit} at the price {@link EthTx} will
     *  broadcast at. On a genuine shortfall: notify ONCE ("Add ETH for gas — ~X"), log it, and return false so
     *  the caller SKIPS this broadcast (the poll loop retries once funded) instead of firing a doomed tx that
     *  the RPC rejects for "insufficient funds for gas" and that ends as a SILENT mutual refund. A brand-new
     *  node-derived ETH wallet holds almost nothing, so this is the difference between a clear prompt and an
     *  invisible failure (proven live: a new user's swaps mutual-refunded at 0.0005 ETH, completed at 0.001).
     *  On any read error returns true — never block a send on a transient RPC hiccup; let it try and surface. */
    private boolean ethGasAffordable(String hash, BigInteger gasLimit) { return ethGasAffordable(hash, gasLimit, false); }
    /** {@code newLiability} (re-review of 0.2.73, 6: a maker's counter-leg lock): the ETH must also cover what the wallet
     *  already owes, every admitted sweep part not yet started and one withdraw per open swap — and when what it owes
     *  cannot be read, nothing new is taken on. Withdraws, refunds, claims, re-prices and cancels pass false. */
    private boolean ethGasAffordable(String hash, BigInteger gasLimit, boolean newLiability) {
        BigInteger owed = BigInteger.ZERO;
        if (newLiability) {
            try { owed = pendingEthOwed(); }
            catch (Exception unreadable) { SwapLog.w("swap " + hash + " not answered yet: pending Ethereum debits unreadable (" + unreadable.getMessage() + ")"); return false; }
        }
        try {
            BigInteger rawGp = EthRpc.hexToBig(rpc.callStr("eth_gasPrice", new JSONArray()));
            if (rawGp.signum() <= 0) rawGp = BigInteger.valueOf(1_000_000_000L);   // mirror EthTx.FALLBACK_GAS_PRICE
            BigInteger need = EthSend.gasReserveWei(rawGp, rpc.baseFeePerGasOrZero(), gasLimit);
            BigInteger have = wallet.ethBalanceWei(rpc);
            if (newLiability) have = freeForNewLiability(have.subtract(owed), EthSend.gasReserveWei(rawGp, rpc.baseFeePerGasOrZero(), BigInteger.ONE), null);
            if (have.compareTo(need) >= 0) { lowEth.remove(hash); return true; }
            if (lowEth.add(hash)) {   // once per hash, until the wallet clears the bar again
                String shortEth = new BigDecimal(need.subtract(have)).movePointLeft(18)
                        .stripTrailingZeros().toPlainString();
                final String gasAddr = wallet.address();
                final String body = gasShortfallMessage(shortEth, gasAddr);
                SwapLog.w("swap " + hash + " BLOCKED: needs ~" + shortEth + " more ETH for gas at " + gasAddr);
                ui.post(() -> notifier.notify("Add ETH for gas", body));
            }
            return false;
        } catch (Exception e) {
            return true;   // couldn't read balance/price → don't block; let the broadcast try
        }
    }

    /** MA-20: atomic check-and-set on the shared retry-window map — true (and stamps NOW) iff the key is due
     *  (≥ ETH_RETRY_SECS since its last attempt). Replaces the racy ethRetryDue()+markEthAttempt() pair on the
     *  claim/refund paths so the foreground and background engines can't BOTH pass the check before either marks
     *  and then both sign the same coin, permanently burning two one-time key leaves instead of one. */
    private boolean tryEthAttempt(String key) {
        long now = nowUnix();
        Long prev = ethAttempt.putIfAbsent(key, now);
        if (prev == null) return true;                        // never attempted → claim it
        if (now - prev < ETH_RETRY_SECS) return false;        // still inside the window → not due
        return ethAttempt.replace(key, prev, now);            // due → win the slot atomically (false if another thread already did)
    }

    /** Unix seconds from the CHAIN (latest block timestamp) for setting an ETH HTLC timelock — the clock the
     *  vault enforces (F2). Falls back to the device clock only if the chain read fails. Safe ONLY for the
     *  INITIATOR's first leg, where a fast clock merely makes that leg LONGER (the safe direction) and a slow
     *  clock is independently rejected by the responder's own half-window gate. NOT for the counter-leg —
     *  use {@link #ethChainNowStrict()} there. */
    private long ethChainNow() {
        try { return rpc.latestBlockTimestamp(); } catch (Exception e) { return nowUnix(); }
    }

    /** Chain time for the RESPONDER counter-leg — no device-clock fallback. Throws if the chain read fails so
     *  the caller aborts the lock (retrying next cycle) rather than anchoring a fund-critical timelock to a
     *  possibly-skewed phone clock. Also refuses a grossly implausible RPC timestamp (>24 h from the device
     *  clock = a broken/hostile node or a broken device) — catches gross lies while tolerating any realistic
     *  device skew (the returned value is always chain time; the device clock is only a sanity bound). */
    private long ethChainNowStrict() throws java.io.IOException {
        long chain = rpc.latestBlockTimestamp();
        if (Math.abs(chain - nowUnix()) > 24L * 60 * 60)
            throw new java.io.IOException("chain/device clock skew too large (" + (chain - nowUnix()) + "s) — not locking");
        return chain;
    }

    // ETH chain time for the ADVISORY responder half-window guard (backport from atomix-mds 0.1.2): prefer the
    // clock the vault actually enforces; a slow DEVICE clock inflated the taker's apparent remaining window and
    // eroded the 2× safety margin. Cached ~30s (the guard runs per contract per poll); device-clock fallback on
    // an RPC failure — never worse than the old behavior. NOT for lock timelocks (those use ethChainNowStrict).
    /** SECURITY (review 7 Nov, CRITICAL): withdraw() puts my secret in public calldata — even a withdraw that reverts. A
     *  counter-leg whose refund opens within REVEAL_MIN_SECS (a maker can lock with timelock ≈ now) can be refunded
     *  ahead of my withdraw, and the maker then claims MY first leg with the secret. Too close = don't reveal; my own
     *  first leg refunds at its timelock (no trade, no loss). Chain time only: an RPC failure skips this cycle. */
    boolean revealWindowOk(String hash, long counterLegTimelock) throws java.io.IOException {
        if (!iMadeTheSecret(hash)) return true;   // a responder collects with a secret the initiator ALREADY revealed: nothing leaks, and a late collect must never be blocked
        long left = counterLegTimelock - ethChainNowStrict();
        if (left >= REVEAL_MIN_SECS) return true;
        logMismatchOnce(hash, "eth", "counter-leg refund opens in " + left + "s — not revealing the secret");
        return false;
    }

    /** SECURITY (review 7 Nov, known-open "single ETH RPC"): a lying endpoint could invent a counterparty lock and make
     *  me reveal my secret (even a reverted withdraw publishes it) or take on a liability. Before either, the SAME
     *  contract must read identically on a second, independent keyless endpoint. No second answer = skip this cycle. */
    boolean secondEndpointAgrees(EthHtlc eth, String contractId, EthHtlc.Contract seen) {
        // R4-3/R4-4: TWO distinct, explicitly named endpoints must each return the identical contract — independent of
        // which endpoint served the first read (the sticky primary may have failed over), and one stale or lying node
        // cannot block an honest reveal: it is simply outvoted by the next ones. Up to five are asked.
        int agree = 0, asked = 0;
        for (String ep : EthRpc.fallbacks()) {
            if (asked++ >= 5) break;
            try {
                EthHtlc.Contract c = eth.getContractOn(ep, contractId);
                if (c != null && sameContract(seen, c) && ++agree >= 2) return true;
            } catch (Exception unreachable) { /* try the next endpoint */ }
        }
        SwapLog.w("contract " + contractId + ": " + agree + " of " + Math.min(asked, 5) + " endpoints confirmed it — not acting this cycle");
        return false;
    }
    static boolean sameContract(EthHtlc.Contract a, EthHtlc.Contract b) {
        return eqI(a.owner, b.owner) && eqI(a.receiver, b.receiver) && eqI(a.tokenContract, b.tokenContract) && eqI(a.hashlock, b.hashlock)
                && java.util.Objects.equals(a.amount, b.amount) && java.util.Objects.equals(a.requestAmount, b.requestAmount)
                && a.timelock == b.timelock && a.withdrawn == b.withdrawn && a.refunded == b.refunded;
    }
    private static boolean eqI(String x, String y) { return x != null && y != null && x.equalsIgnoreCase(y); }

    /** True while this swap's secret is mine and has never gone out: I initiated it (I generated the secret) and no
     *  claim/withdraw of mine has carried it yet. Once one has (review 7 Nov R2-1), it is public and a retry — e.g. a
     *  claim that did not mine — must never be blocked, or the counterparty refunds and uses the secret on my first leg. */
    private boolean iMadeTheSecret(String hash) {
        SwapDb.Swap sw = db.getSwap(hash);
        return sw != null && "INITIATOR".equals(sw.role) && !db.hasEvent(hash, SwapDb.EV_SECRET_OUT);
    }
    /** Blocks a Minima tip may advance per this long, for the reveal margin: half the nominal 50 s (fast blocks). */
    static final long REVEAL_FAST_BLOCK_MS = 25_000;
    /** The FIRST Minima claim's guard (re-review of 0.2.73, 2/3/N1). Every answer reads the swap's durable state: once the
     *  node has accepted a post of the secret the claim is never held back. Until then the counter-leg {@code timelock}
     *  must be {@link #REVEAL_MIN_BLOCKS} beyond the tip the claim read inside the signing queue, aged one block per
     *  {@link #REVEAL_FAST_BLOCK_MS} since that read. Right before dispatch the post records the attempt
     *  ({@link SwapDb#EV_REVEAL_TRIED}, a checked write: no record, no post — third review, F3). The attempt does not lift
     *  the margin (F2): it sends the retry down the plain claim (F1). */
    MinimaHtlc.RevealGuard revealGuard(String hash, long timelock) {
        return new MinimaHtlc.RevealGuard() {
            @Override public boolean mayReveal(int tip, long msSinceTip) {
                return !iMadeTheSecret(hash) || timelock - (tip + Math.max(0, msSinceTip) / REVEAL_FAST_BLOCK_MS) >= REVEAL_MIN_BLOCKS;
            }
            @Override public boolean revealing() {
                return db.hasEvent(hash, SwapDb.EV_REVEAL_TRIED) || db.recordEvent(hash, SwapDb.EV_REVEAL_TRIED, "", "", "");
            }
        };
    }
    /** The Ethereum withdraw's authorization, asked by the journal before signing and before broadcast (re-review of
     *  0.2.73, 2/N1). Never holds back a secret that may already be public; otherwise reads the chain now, at every
     *  answer: its time must leave {@link #REVEAL_MIN_SECS} before the counter-leg's refund, and the contract must still
     *  be collectable. An unreadable chain is a no. */
    java.util.function.BooleanSupplier revealWindowHolds(EthHtlc eth, String contractId, String hash, long counterLegTimelock) {
        return () -> {
            if (!iMadeTheSecret(hash)) return true;
            try { return counterLegTimelock - ethChainNowStrict() >= REVEAL_MIN_SECS && eth.canCollect(contractId); }
            catch (Exception unreadable) { return false; }
        };
    }
    /** ANY attempt of my withdraw for {@code contractId} entered broadcast in the journal (POSTING onward, a reverted one
     *  included; this process or an earlier one). Such a withdraw is retried as released (third review of 0.2.73, F1);
     *  unreadable counts as none (a first reveal: the journal that cannot be read sends nothing either). */
    private boolean withdrawTried(String contractId) {
        try {
            for (String phase : EthTx.journalPhases(net.chainId, myEth(), "withdraw:" + contractId)) if (!"PREPARED".equals(phase)) return true;
            return false;
        } catch (Exception e) { return false; }
    }
    /** An attempt of my withdraw for {@code contractId} was accepted by an RPC, or the mempool or the chain shows it now
     *  ({@link com.eurobuddha.minimaapi.ethereum.EthereumTransactions#published}): the secret is out (third review of
     *  0.2.73, F2). An attempt that merely entered broadcast is not enough; unreadable is no. */
    private boolean withdrawSeenOut(String contractId) {
        try { return EthTx.journalPublished(rpc, net.chainId, myEth(), "withdraw:" + contractId); }
        catch (Exception e) { return false; }
    }
    private void markSecretOut(String hash) {
        SwapDb.Swap sw = db.getSwap(hash);
        if (sw != null && "INITIATOR".equals(sw.role) && !db.hasEvent(hash, SwapDb.EV_SECRET_OUT)) db.logEvent(hash, SwapDb.EV_SECRET_OUT, "", "", "");
    }

    private long ethNowCache = 0, ethNowCacheAt = 0;
    private long ethNowSoft() {
        long dev = nowUnix();
        if (ethNowCacheAt > 0 && dev - ethNowCacheAt < 30) return ethNowCache + (dev - ethNowCacheAt);
        try { long chain = rpc.latestBlockTimestamp(); ethNowCache = chain; ethNowCacheAt = dev; return chain; }
        catch (Exception e) { return dev; }
    }


    /** Port of _checkCanCollectETHCoin: I am the receiver of an ETH HTLC contract. */
    private void checkCanCollectEth(EthHtlc eth, EthHtlc.Contract c, int minimaBlock) throws Exception {
        final com.eurobuddha.atomix.TradingContext market = com.eurobuddha.atomix.TradingContext.active();
        final long generation = PublishGate.gen();
        String hash = c.hashlock;
        String secret = db.getSecret(hash);

        if (secret != null) {
            String[] req = db.getRequest(hash);
            if (req != null) {
                String tokenHuman = EthWallet.format(c.amount, decimalsOf(c.tokenContract), 18);
                if (!amountTokenOk(req, tokenHuman, c.tokenContract, true)) {
                    logMismatchOnce(hash, "ETH:" + c.tokenContract, "counterparty amount/token mismatch");
                    return;
                }
            }
            if (!eth.canCollect(c.contractId)) return;   // already withdrawn/refunded on-chain
            if (iMadeTheSecret(hash) && withdrawSeenOut(c.contractId)) markSecretOut(hash);   // third review of 0.2.73, as checkEthContractFor
            if (!revealWindowOk(hash, c.timelock)) return;   // SECURITY (review 7 Nov): never reveal into a closing window
            if (iMadeTheSecret(hash) && !secondEndpointAgrees(eth, c.contractId, c)) return;   // …nor on one RPC's word
            // F1: retryable broadcast; the terminal status is confirmed by checkEthContractFor via gc.withdrawn,
            // never on this ack (a dropped withdraw must not read as COMPLETE).
            broadcastEthWithdraw(eth, c.contractId, hash, secret, c.timelock);
            return;
        }

        // I don't know the secret → I'm an ERC20→mxUSDT responder; lock the mxUSDT counter-leg.
        if (io.isShutdown() || halted()) return;   // stopped host/key mismatch: no new liability
        if (db.haveSentCounterParty(hash)) return;
        noteTip(minimaBlock);
        // HTLC v1.3 (review 7 Nov): a USDT-paid take is answered only with a v1.3 lock, and only for a taker that said it can
        // claim one. The v1.2 script cannot require a 32-byte secret, so a v1.2 counter-leg could be claimed with a secret
        // the Ethereum vault refuses — the maker would lose its Minima side and never collect the USDT.
        if (ETH_FIRST_PAUSED && db.getSwap(hash) == null && !takerHas13(hash)) { declineNote(hash, "your AtomiX is too old for this maker: update it to buy with USDT (HTLC v1.3)"); return; }
        if (db.getSwap(hash) == null && !secondEndpointAgrees(eth, c.contractId, c)) return;   // a new liability never rests on one RPC's word
        // Persistent dedup (survives a restart / a lost txnpost response that the in-memory CP_LOCKING can't):
        // lockMinimaCounterLeg records the swap row BEFORE broadcast, so a row here means this hash is already
        // being (or was) locked — never re-lock it (the mxUSDT leg has no on-chain hash-uniqueness).
        if (db.getSwap(hash) != null) return;
        if (c.timelock - ethNowSoft() < CP_SECS_CHECK) { if (!c.otc) declineNote(hash, "their USDT lock is too close to its timeout"); return; }
        if (c.otc) {
            // OTC: the ladder gate doesn't apply. Respond ONLY if I'm the LP of an AGREED deal whose on-chain lock
            // EXACTLY matches the agreed terms (otcVerifyBuy = the fund-safety boundary). Then use the SAME dedup +
            // lock path below — c's own request-amount/pubkey (already verified == agreed) drive the counter-leg.
            OtcDb.Deal d = otcLpDeal(hash);
            if (d == null || !otcVerifyBuy(c, d)) return;
        } else {
            if (myOrder == null) return;                                  // order not loaded yet — retry next cycle
            // Take minimum: a NEW take (no row — returned above) worth under $1 of USDT is declined; my own minimum still applies after.
            final String tooSmall = Order.takeTooSmall(Order.usdWorth(EthWallet.format(c.amount, decimalsOf(c.tokenContract), 18)));
            if (tooSmall != null) { declineNote(hash, tooSmall); return; }
            // must fit my order — or (0.2.56) one replaced at most HONOUR_GRACE_BLOCKS before this tip, for an announced take
            if (!buyAnswerable(c, minimaBlock)) { declineNote(hash, "it didn't fit any level of your ladder (price, level size, or minimum)"); return; }
        }
        // Claim a burst slot AND the cross-engine per-hash marker atomically (under the shared CP_LOCKING monitor):
        // up to CP_LOCK_BURST distinct-hash locks in flight (each gets a DISTINCT coin in lockMinimaCounterLeg),
        // and no OTHER engine can re-lock this same hash mid-flight. Both released together in releaseCpLeg.
        synchronized (CP_LOCKING) {
            if (isConsolidating() || inflight.contains("sell")) {
                declineCpNote(hash, "Wallet busy consolidating or locking coins. Retry after confirmation. Deal: " + hash);
                return;
            }
            if (db.getSwap(hash) != null) return;                                        // re-check the persistent row ATOMICALLY with the reserve (closes a stale-getSwap TOCTOU)
            Long lk = CP_LOCKING.get(hash);
            if (lk != null && nowUnix() - lk < CP_LOCK_TIMEOUT_SECS) return;              // another engine is locking this hash
            if (cpInFlight.size() >= CP_LOCK_BURST || cpInFlight.containsKey(hash)) return; // burst full / already mine
            CP_LOCKING.put(hash, nowUnix());
            cpInFlight.put(hash, "");
            cpLockSince.put(hash, nowUnix());   // MA-18: inside the CP_LOCKING monitor with cpInFlight (lines 202-203)
        }
        if (!inflight.add("cpMin:" + hash)) { releaseCpLeg(hash); return; }
        lockMinimaCounterLeg(c, minimaBlock, market, generation);
    }

    /** Tell the maker (once) why a handshake-announced buy was declined, so a reject isn't silent. */
    private void declineNote(String hash, String reason) {
        recordDecline(hash, "Maker declined: " + reason, true);
        if (!incoming.contains(MinimaHtlc.normKey(hash)) || !declined.add(MinimaHtlc.normKey(hash))) return;
        ui.post(() -> notifier.notify("Buy request declined", reason));
    }

    /** Lock the mxUSDT counter-leg for an ERC20→mxUSDT swap I'm responding to (block+36). */
    private void lockMinimaCounterLeg(EthHtlc.Contract c, int minimaBlock,
                                      com.eurobuddha.atomix.TradingContext market, long generation) {
        final String hash = c.hashlock;
        final CounterLeg attempt;
        synchronized (CP_LOCKING) {
            if (!CP_LOCKING.containsKey(hash) || !cpInFlight.containsKey(hash) || cpAttempts.containsKey(hash)) return;
            attempt = new CounterLeg(c, market, generation, minimaBlock);
            cpAttempts.put(hash, attempt);
        }
        if (!attempt.current()) { attempt.release(); return; }
        if (isConsolidating()) {
            attempt.release();
            declineCpNote(hash, "Consolidation in progress. Retry after confirmation. Deal: " + hash);
            return;
        }
        final int timelock = minimaBlock + CP_BLOCKS;
        final String reqMinimaHuman = EthWallet.format(c.requestAmount, 18, 18);   // mxUSDT they want from me
        final String receiverPubkey = c.minimaPublicKey;                           // initiator's Minima pubkey
        if (!ui.post(() -> {
            if (!attempt.current() || !attempt.terms()) { attempt.release(); return; }
            minima.myFreeCoins(coins -> {
                if (!attempt.current() || !attempt.terms()) { attempt.release(); return; }
                // Gather DISTINCT confirmed coins totalling ≥ the lock amount (largest-first → fewest inputs), skipping
                // any coin reserved by another in-flight burst lock. This fills a deal larger than any SINGLE coin (like
                // a wallet send auto-selecting UTXOs) while burst siblings still never double-select. Pick + reserve atomically.
                final java.math.BigDecimal need = new java.math.BigDecimal(reqMinimaHuman);
                final java.util.List<String> pickIds = new java.util.ArrayList<>();
                java.math.BigDecimal pickSumTmp = java.math.BigDecimal.ZERO, freeTotal = java.math.BigDecimal.ZERO;
                synchronized (CP_LOCKING) {                       // single monitor for all cpInFlight mutations
                    if (!attempt.current()) { attempt.release(); return; }
                    java.util.Set<String> used = new java.util.HashSet<>();   // coinids reserved by other in-flight locks (values are comma-joined lists)
                    for (String v : cpInFlight.values()) if (v != null && !v.isEmpty()) for (String u : v.split(",")) if (!u.isEmpty()) used.add(u);
                    used.addAll(pinnedCoins());   // 0.2.53: coins a sell-sweep part holds
                    used.addAll(SWEEP_HELD);      // 0.2.73: coins a running sweep handed to a part, its split or a notice
                    java.util.List<String> ids = new java.util.ArrayList<>();
                    java.util.List<java.math.BigDecimal> amts = new java.util.ArrayList<>();
                    for (int i = 0; i < coins.length(); i++) {
                        JSONObject cc = coins.optJSONObject(i); if (cc == null) continue;
                        String cid = cc.optString("coinid", ""), amt = MinimaHtlc.coinAmount(cc);
                        if (cid.isEmpty() || used.contains(cid)) continue;
                        try { java.math.BigDecimal a = new java.math.BigDecimal(amt); ids.add(cid); amts.add(a); freeTotal = freeTotal.add(a); } catch (Exception ignore) {}
                    }
                    Integer[] ord = new Integer[ids.size()];
                    for (int i = 0; i < ord.length; i++) ord[i] = i;
                    java.util.Arrays.sort(ord, (x, y) -> amts.get(y).compareTo(amts.get(x)));   // largest-first
                    for (int oi = 0; oi < ord.length && pickSumTmp.compareTo(need) < 0 && pickIds.size() < MAX_LOCK_COINS; oi++) {
                        pickIds.add(ids.get(ord[oi])); pickSumTmp = pickSumTmp.add(amts.get(ord[oi]));
                    }
                    if (pickSumTmp.compareTo(need) >= 0) cpInFlight.put(hash, android.text.TextUtils.join(",", pickIds));
                    else pickIds.clear();
                }
                if (pickIds.isEmpty()) {   // can't cover `need` right now — DON'T hang silently; tell the LP why
                    attempt.release();
                    declineCpNote(hash, freeTotal.compareTo(need) < 0
                            ? "Can't fill deal — need " + reqMinimaHuman + " MxUSD, only " + freeTotal.toPlainString() + " free"
                            : "MxUSD too fragmented to lock " + reqMinimaHuman + " in one tx — consolidate your coins");
                    return;
                }
                final String totalSel = pickSumTmp.toPlainString();
                // RECORD-BEFORE-BROADCAST (mirrors lockEthCounterLeg's Fix D): persist the swap row NOW, so a process
                // kill or a lost txnpost response between broadcast and ok() can't re-lock this hash on restart. The
                // row (gated in checkCanCollectEth via getSwap!=null) is the only restart-proof dedup the mxUSDT leg
                // has (no on-chain hash-uniqueness). EV_CPSENT stays AFTER (→ haveSentCounterParty).
                EthNet.Token tk = net.tokenByAddress(c.tokenContract);
                String sym = tk == null ? "token" : tk.symbol;
                SwapDb.Swap s = baseSwap(hash, "RESPONDER", "ERC20_TO_MINIMA",
                        attempt.market.coinLabel, reqMinimaHuman, sym, EthWallet.format(c.amount, decimalsOf(c.tokenContract), 18),
                        receiverPubkey);
                s.myTimelock = timelock; s.myLegIsMinima = true; s.contractId = c.contractId;
                s.status = SwapDb.ST_LOCKED;
                synchronized (CP_LOCKING) {
                    if (!attempt.current() || !attempt.terms()) { attempt.release(); return; }
                    try { db.upsertSwap(s); }
                    catch (RuntimeException storageFailure) {
                        attempt.release(); SwapLog.w("Counter-leg could not be saved before signing"); return;
                    }
                }
                notifier.onSwapsChanged();
                minima.lockFromCoins(pickIds, totalSel, reqMinimaHuman, reqMinimaHuman, "minima", receiverPubkey,
                        myEth(), hash, timelock, "FALSE", attempt::authorized, takerHas13(hash), new MinimaHtlc.PostCb() {
                    @Override public void ok(String txpowid) {
                        db.logEvent(hash, SwapDb.EV_CPSENT, "minima", reqMinimaHuman, txpowid);
                        notifier.notify("Locked your " + attempt.market.coinLabel, "Waiting for the counterparty to reveal the secret");
                        notifier.onSwapsChanged();
                        // 0.2.73 (investigation Part 1 item 4: "2, then the next 2"): the answer slot is free once the post
                        // succeeds. Its coins are spent in the mempool, which every coin read here excludes (checkmempool:true)
                        // and the node's own send refuses; the row (written before signing) stops this hash being locked again.
                        attempt.release();
                    }
                    @Override public void err(String m) {
                        synchronized (CP_LOCKING) {
                        if (!attempt.owned()) return;
                        // Retry ONLY if the failure provably didn't broadcast (build phase, no "POSTED:" tag); a
                        // txnpost failure may have landed with a lost response → keep the row so we never re-lock.
                        if (m == null || !m.startsWith("POSTED:")) db.deleteSwap(hash);
                        attempt.release();
                        }
                    }
                });
            }, e -> {
                boolean report = attempt.current();
                attempt.release();
                if (!report) return;
                SwapLog.w("Buy " + hash + " counter-leg declined: " + e);
                if (e != null) recordDecline(hash, "Maker wallet: " + e + " — it consolidates automatically and retries.", false);
                if (e != null && e.startsWith(MinimaHtlc.ERR_TOO_MANY_COINS) && shouldNoteFragmentation())
                    declineCpNote(hash, e + ". Open Wallet → Consolidate before accepting buys. Deal: " + hash);
            });
        })) attempt.release();
    }

    // ============================================================ order-match guards (fund safety)

    /** Reject NaN/Infinity/≤0 before any BigDecimal.valueOf (valueOf throws on NaN/Infinity). */
    private static boolean validPos(double d) { return !Double.isNaN(d) && !Double.isInfinite(d) && d > 0; }

    /**
     * Responder guard when the taker is SELLING mxUSDT to me (they locked mxUSDT wanting USDT). I am BUYING
     * mxUSDT, so I pay one of my BID prices (USDT per mxUSDT). I auto-lock only if the pair is enabled, the
     * mxUSDT I'd receive meets my minimum, and it fits SOME enabled BID tranche — the take amount is within
     * that tranche's cap AND the USDT I'd pay is ≤ (mxUSDT received × tranche price). Per-take cap only; no
     * cross-take decrement (my real balance is the hard limit, enforced at the lock step).
     */
    /* package-private (not private) so unit tests can drive this fund-safety boundary directly. */
    boolean acceptTakerSellMinima(JSONObject coin, String reqTokenAddr) { return sellFit(myOrder, coin, reqTokenAddr, null) != null; }

    /** Marks a legacy single-price (scalar-only) fit: there is no level to record a fill against. */
    private static final Order.Level SCALAR = new Order.Level(0, 0);

    /** 0.2.56 (port of atomix-mds 0.1.83 sellFit): the bid of {@code o} a sell lock fits, {@link #SCALAR} for a legacy
     *  scalar-only order, null for none. The TIGHTEST fitting bid (lowest price) is chosen, so better-priced capacity
     *  stays for the locks that need it. {@code replacedHash} given = a replaced order: a bid also needs room for this
     *  lock beside the fills it already took (each replaced level fills at most once), and a scalar-only order fits nothing. */
    private Order.Level sellFit(Order o, JSONObject coin, String reqTokenAddr, String replacedHash) {
        Order.Pair p = pairFor(o, reqTokenAddr);
        if (p == null || !p.enable) return null;
        if (PriceOracle.jumpPending() || PriceOracle.pegOutdated()) return null;   // review 7 Nov: my peg may be priced off an outdated MEXC mid
        BigDecimal recvMinima = dec(MinimaHtlc.coinAmount(coin));   // mxUSDT the taker locked, I receive
        BigDecimal giveUsdt = dec(MinimaHtlc.stateAt(coin, 1));       // USDT they requested, I'd pay
        if (recvMinima.signum() <= 0) return null;
        if (validPos(p.min) && recvMinima.compareTo(BigDecimal.valueOf(p.min)) < 0) return null;   // min>0 = floor; min≤0/NaN = no floor (0.8.2 parity)
        if (p.bids.isEmpty())   // legacy single-price order (pre-0.9.0) — behave exactly as before; never from the history
            return replacedHash == null && validPos(p.sell) && giveUsdt.compareTo(recvMinima.multiply(BigDecimal.valueOf(p.sell))) <= 0 ? SCALAR : null;
        for (int i = p.bids.size() - 1; i >= 0; i--) {   // sanitized: valid, sorted desc (best first) → tightest first
            Order.Level t = p.bids.get(i);
            if (!validPos(t.price) || !validPos(t.amount)) continue;
            if (recvMinima.compareTo(BigDecimal.valueOf(t.amount)) > 0) continue;             // per-take cap
            if (giveUsdt.compareTo(recvMinima.multiply(BigDecimal.valueOf(t.price))) > 0) continue;   // EXACT: I pay ≤ received × price
            if (replacedHash != null && !OrderHistory.roomFor(o, true, t.price, t.amount, replacedHash, recvMinima)) continue;
            return t;
        }
        return null;
    }

    /**
     * Responder guard when the taker is BUYING mxUSDT from me (they locked USDT wanting mxUSDT). I am SELLING
     * mxUSDT, so I get one of my ASK prices. I auto-lock only if the pair is enabled, the mxUSDT I'd give meets
     * my minimum, and it fits SOME enabled ASK tranche — within that tranche's cap AND the USDT I'd receive is
     * ≥ (mxUSDT given × tranche price).
     */
    /* package-private (not private) so unit tests can drive this fund-safety boundary directly. */
    boolean acceptTakerBuyMinima(EthHtlc.Contract c) { return buyFit(myOrder, c, null) != null; }

    /** 0.2.56: the ask a buy lock fits ({@link #SCALAR} / null), the tightest (highest price) first; replacedHash as sellFit. */
    private Order.Level buyFit(Order o, EthHtlc.Contract c, String replacedHash) {
        Order.Pair p = pairFor(o, c.tokenContract);
        if (p == null || !p.enable) return null;
        if (PriceOracle.jumpPending() || PriceOracle.pegOutdated()) return null;   // review 7 Nov: my peg may be priced off an outdated MEXC mid
        BigDecimal giveMinima = dec(EthWallet.format(c.requestAmount, 18, 18));            // mxUSDT I'd give
        BigDecimal recvUsdt = dec(EthWallet.format(c.amount, decimalsOf(c.tokenContract), 18)); // USDT I'd receive
        if (giveMinima.signum() <= 0) return null;
        if (validPos(p.min) && giveMinima.compareTo(BigDecimal.valueOf(p.min)) < 0) return null;   // min>0 = floor; min≤0/NaN = no floor (0.8.2 parity)
        if (p.asks.isEmpty())   // legacy single-price order — behave exactly as before; never from the history
            return replacedHash == null && validPos(p.buy) && recvUsdt.compareTo(giveMinima.multiply(BigDecimal.valueOf(p.buy))) >= 0 ? SCALAR : null;
        for (int i = p.asks.size() - 1; i >= 0; i--) {
            Order.Level t = p.asks.get(i);
            if (!validPos(t.price) || !validPos(t.amount)) continue;
            if (giveMinima.compareTo(BigDecimal.valueOf(t.amount)) > 0) continue;             // per-take cap
            if (recvUsdt.compareTo(giveMinima.multiply(BigDecimal.valueOf(t.price))) < 0) continue;   // EXACT: I receive ≥ given × price
            if (replacedHash != null && !OrderHistory.roomFor(o, false, t.price, t.amount, replacedHash, giveMinima)) continue;
            return t;
        }
        return null;
    }

    // ---- 0.2.56 (port of atomix-mds 0.1.83 / 0.1.84 honour): a lock priced on my own recently REPLACED order ----
    // Every gate above applies unchanged to a replaced order (price gate, pair enabled, minimum, level size); the take
    // minimum, timelock margin, halt and burst stay in front of it in the callers. OTC never uses it.

    /** The current order answers takes: an enabled pair with a level (or a legacy best-price scalar). */
    private static boolean liveNow(Order o) { return o != null && o.hasLiquidity(); }

    /** Does this sell lock fit my current order or, failing that, one of my orders replaced at most
     *  HONOUR_GRACE_BLOCKS before the lock's coin was created (consensus data, so a slow maker still answers it)? On a
     *  fit the lock's fill is recorded against that level (idempotent per hashlock). */
    boolean sellAnswerable(JSONObject coin, String reqTokenAddr, String hash) {
        Order cur = myOrder;
        if (cur == null) return false;
        BigDecimal amt = dec(MinimaHtlc.coinAmount(coin));
        Order.Level l = sellFit(cur, coin, reqTokenAddr, null);
        if (l != null) { if (l != SCALAR) OrderHistory.noteFill(cur, true, l.price, hash, amt); return true; }
        if (!liveNow(cur)) { OrderHistory.clear(); return false; }   // no live order = stop
        long created = parseBlock(coin.optString("created", ""));
        if (created <= 0) return false;
        for (OrderHistory.Entry h : OrderHistory.replaced()) {
            if (created > h.replacedAtBlock + Order.HONOUR_GRACE_BLOCKS) continue;
            Order.Level r = sellFit(h.order, coin, reqTokenAddr, hash);
            if (r != null) { OrderHistory.noteFill(h.order, true, r.price, hash, amt); return true; }
        }
        return false;
    }

    /** Does this buy lock fit my current order or, failing that (only for a take announced by its taker's handshake),
     *  one of my orders replaced at most HONOUR_GRACE_BLOCKS before {@code tip}? Judged at the tip, never by a notice's
     *  block: a notice coin can be posted in advance, so its block proves nothing about when the taker priced. */
    boolean buyAnswerable(EthHtlc.Contract c, int tip) {
        return buyAnswerable(c, tip, c.hashlock != null && incoming.contains(MinimaHtlc.normKey(c.hashlock)));
    }
    boolean buyAnswerable(EthHtlc.Contract c, int tip, boolean announced) {
        Order cur = myOrder;
        if (cur == null) return false;
        BigDecimal amt = dec(EthWallet.format(c.requestAmount, 18, 18));
        Order.Level l = buyFit(cur, c, null);
        if (l != null) { if (l != SCALAR) OrderHistory.noteFill(cur, false, l.price, c.hashlock, amt); return true; }
        if (!liveNow(cur)) { OrderHistory.clear(); return false; }
        if (tip <= 0 || c.hashlock == null || !announced) return false;
        for (OrderHistory.Entry h : OrderHistory.replaced()) {
            if (tip > h.replacedAtBlock + Order.HONOUR_GRACE_BLOCKS) continue;
            Order.Level r = buyFit(h.order, c, c.hashlock);
            if (r != null) { OrderHistory.noteFill(h.order, false, r.price, c.hashlock, amt); return true; }
        }
        return false;
    }

    // ---- OTC responder gate: an AGREED deal REPLACES the ladder acceptance above (the fund-safety boundary) ----

    /** An AGREED/EXECUTING OTC deal I'm the LP for, keyed by this hash; null ⇒ do NOT respond to this otc lock. */
    private OtcDb.Deal otcLpDeal(String hash) {
        if (otcDb == null) return null;
        OtcDb.Deal d = otcDb.dealByHash(hash);
        if (d == null || !OtcDb.ROLE_LP.equals(d.role)) return null;
        // Both responder paths need explicit attribution. Unknown legacy deals remain visible,
        // but cannot create a new liability using a guessed market. Existing claim/refund paths are separate.
        if (!d.inActiveMarket() || !d.market().tokenId.equalsIgnoreCase(minima.activeToken())) return null;
        if (!OtcDb.ST_AGREED.equals(d.status) && !OtcDb.ST_EXECUTING.equals(d.status)) return null;
        String ss = swapStatus(hash);   // never re-respond to a hash whose swap already finished
        if (SwapDb.ST_COMPLETE.equals(ss) || SwapDb.ST_REFUNDED.equals(ss) || SwapDb.ST_ERROR.equals(ss)) return null;
        return d;
    }

    /** Compare two pubkeys/hex tolerantly of a 0x prefix / case, matching the rest of the engine (normKey). */
    private static boolean keyEq(String a, String b) {
        if (a == null || b == null) return false;
        return MinimaHtlc.normKey(a).equals(MinimaHtlc.normKey(b));
    }

    private static boolean approxEq(BigDecimal a, BigDecimal b) {
        if (a == null || b == null) return false;
        // Tolerance covers USDT's 6-dp truncation of amount×price (≤1e-6); ~1e-5 absolute caps any discrepancy at
        // a negligible fraction of a cent / a mxUSDT while never rejecting a correctly-rounded on-chain lock.
        return a.subtract(b).abs().compareTo(new BigDecimal("0.00001")) <= 0;
    }

    /** Verify an incoming ERC20 lock (instigator BUYS mxUSDT, I'm the LP selling) EXACTLY matches the agreed deal
     *  before I lock the mxUSDT counter-leg: the USDT must be addressed to me, the mxUSDT must go to the agreed
     *  counterparty, and both amounts must equal the negotiated terms. */
    /* package-private (not private) so unit tests can drive this OTC fund-safety boundary directly. */
    boolean otcVerifyBuy(EthHtlc.Contract c, OtcDb.Deal d) {
        if (!OtcController.validDeal(d)) return false;
        if (!OtcOffer.LP_SELLS_MINIMA.equals(d.side)) return false;
        EthNet.Token usdt = net.token("USDT");
        if (usdt == null || c.tokenContract == null || !c.tokenContract.equalsIgnoreCase(usdt.address)) return false;  // MUST settle in real USDT
        if (c.receiver == null || !c.receiver.equalsIgnoreCase(myEth())) return false;                       // USDT to me
        if (!keyEq(c.minimaPublicKey, d.peerMinimaPk)) return false;                                         // mxUSDT to the agreed peer
        BigDecimal wantMinima = dec(d.amount), wantUsdt = dec(d.amount).multiply(dec(d.price));
        BigDecimal gotMinima = dec(EthWallet.format(c.requestAmount, 18, 18));                        // mxUSDT they request = what I lock
        BigDecimal gotUsdt = dec(EthWallet.format(c.amount, decimalsOf(c.tokenContract), 18));        // USDT they locked
        return gotMinima.signum() > 0 && gotUsdt.signum() > 0 && approxEq(gotMinima, wantMinima) && approxEq(gotUsdt, wantUsdt);
    }

    /** Verify an incoming Minima lock (instigator SELLS mxUSDT, I'm the LP buying) EXACTLY matches the agreed deal
     *  before I lock the USDT counter-leg: I must be the coin receiver, the USDT must go to the agreed eth, the
     *  token must be the agreed USDT, and both amounts must equal the negotiated terms. */
    /* package-private (not private) so unit tests can drive this OTC fund-safety boundary directly. */
    boolean otcVerifySell(JSONObject coin, OtcDb.Deal d, String reqTokenAddr) {
        if (!OtcController.validDeal(d)) return false;
        if (!OtcOffer.LP_BUYS_MINIMA.equals(d.side)) return false;
        if (!minima.activeToken().equalsIgnoreCase(coin.optString("tokenid", "0x00"))) return false;  // active-currency token only (OTC negotiated live in the active market)
        if (!keyEq(MinimaHtlc.stateAt(coin, 4), myMinimaPk)) return false;                            // mxUSDT to me
        String payEth = MinimaHtlc.stateAt(coin, 6);
        if (payEth == null || !payEth.equalsIgnoreCase(d.peerEthAddr)) return false;                  // I'll pay USDT to the agreed eth
        EthNet.Token usdt = net.token("USDT");
        if (usdt == null || reqTokenAddr == null || !reqTokenAddr.equalsIgnoreCase(usdt.address)) return false;  // agreed token
        BigDecimal wantMinima = dec(d.amount), wantUsdt = dec(d.amount).multiply(dec(d.price));
        BigDecimal gotMinima = dec(MinimaHtlc.coinAmount(coin));                    // mxUSDT they locked
        BigDecimal gotUsdt = dec(MinimaHtlc.stateAt(coin, 1));                        // USDT they request = what I lock
        return gotMinima.signum() > 0 && gotUsdt.signum() > 0 && approxEq(gotMinima, wantMinima) && approxEq(gotUsdt, wantUsdt);
    }

    private Order.Pair pairFor(Order o, String tokenAddr) {
        EthNet.Token tk = net.tokenByAddress(tokenAddr);
        if (o == null || tk == null) return null;
        return o.pairs.get(tk.symbol);
    }

    /** Log a counterparty amount/token mismatch ONCE, as EV_MISMATCH — NEVER as EV_COLLECT (backport from
     *  atomix-mds 0.1.3). The claim gates on {@code haveCollect}, so the old EV_COLLECT log here let ANY third
     *  party permanently poison a victim's REAL claim with one hostile dust coin carrying the victim's active
     *  hash + receiver key and a wrong amount/token — a guaranteed mutual-refund grief for pennies. The
     *  once-guard also stops the per-poll event-table spam the old unguarded log produced. */
    void logMismatchOnce(String hash, String leg, String note) {
        if (!db.haveMismatch(hash)) {
            db.logEvent(hash, SwapDb.EV_MISMATCH, leg, "0", note);
            SwapLog.w("swap " + hash + " counter-leg REJECTED (" + leg + "): " + note);   // 0.1.41: was silent
        }
    }

    /** A human reason a swap refunded, for the notification subtext + log. Prefers a stored EV_MISMATCH note
     *  (the swap aborted on a counterparty amount/token mismatch); else by role: an INITIATOR's leg refunds
     *  because the counterparty never locked, a RESPONDER's counter-leg because the counterparty locked but
     *  never claimed (proven live 2026-08-27: a first-time buyer locked 438 USDT, never claimed the matching
     *  433.663366 mxUSDT counter-leg, and the bare "Timelock passed" left the operator diagnosing on-chain).
     *  Read-only; changes no refund decision (0.1.41, role-aware since 0.1.44). */
    String refundReason(String hash) {
        for (SwapDb.Event e : db.getEvents(hash))
            if (SwapDb.EV_MISMATCH.equals(e.event) && e.note != null && !e.note.isEmpty())
                return e.note;
        SwapDb.Swap sw = db.getSwap(hash);
        if (sw != null && "RESPONDER".equals(sw.role))
            return "the counterparty locked their side but never claimed yours before the timeout";
        return "the counterparty never locked their side before the timeout";
    }

    /** The tokenid of the currency a swap BOUGHT (from its buyToken label) — verifies the received Minima coin
     *  (backport from atomix-mds; fund gate: a maker could otherwise lock a WORTHLESS coloured token of the
     *  right AMOUNT, and amountTokenOk's currency-agnostic 'minima' literal would pass it). */
    static String expectedTokenId(SwapDb.Swap sw) {
        com.eurobuddha.atomix.TradingContext c =
                sw == null ? null : com.eurobuddha.atomix.TradingContext.forCoinLabel(sw.buyToken);
        return c != null ? c.tokenId : com.eurobuddha.atomix.TradingContext.active().tokenId;
    }

    /** Initiator's check that the counterparty locked at least what I asked, in the right token. */
    private boolean amountTokenOk(String[] req, String counterpartyAmountHuman, String tokenAddr, boolean ethLeg) {
        try {
            BigDecimal want = dec(req[0]);
            BigDecimal got = dec(counterpartyAmountHuman);
            if (want.compareTo(got) > 0) return false;                    // they locked less than I asked
            String reqToken = req[1] == null ? "" : req[1];
            if (reqToken.startsWith("ETH:")) reqToken = reqToken.substring(4);
            if (ethLeg) return reqToken.equalsIgnoreCase(tokenAddr);
            return reqToken.equalsIgnoreCase("minima") || reqToken.equalsIgnoreCase(tokenAddr);
        } catch (Exception e) { return false; }
    }

    // ============================================================ secret harvesting (Minima notify)

    /** Hashlocks of legs I locked as an ERC20→mxUSDT responder that are still waiting for the revealed secret. */
    private java.util.List<String> pendingSecretHashes() {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (SwapDb.Swap s : db.allSwaps()) {
            if ("RESPONDER".equals(s.role) && "ERC20_TO_MINIMA".equals(s.direction)
                    && SwapDb.ST_LOCKED.equals(s.status) && db.getSecret(s.hash) == null) out.add(s.hash);
        }
        return out;
    }

    private void harvestNotifySecrets(JSONArray coins) {
        boolean changed = false;
        for (int i = 0; i < coins.length(); i++) {
            JSONObject coin = coins.optJSONObject(i);
            if (coin == null) continue;
            String hash = MinimaHtlc.stateAt(coin, 101);
            String secret = MinimaHtlc.stateAt(coin, 100);
            if (hash.isEmpty() || secret.isEmpty()) continue;
            if (db.getSwap(hash) == null) continue;                       // only my swaps
            if (!MinimaHtlc.verifyPreimage(secret, hash)) continue;       // FUND-SAFETY: reject forged notify preimages (anyone-can-write sink)
            if (db.insertSecret(hash, secret)) changed = true;
        }
        if (changed) { notifier.notify("Secret revealed", "Claiming your side of the swap"); notifier.onSwapsChanged(); }
    }

    // ============================================================ ETH allowance helpers

    /** Review of 0.2.73 (medium): ONE allowance preparation at a time per owner, token and spender, across every part,
     *  both engines and the maker's non-blocking path. Parallel buy parts each read allowance zero and each approved MAX;
     *  Tether reverts the second (non-zero → non-zero) and burns its gas, and a residual reset could interleave with an
     *  approve. Inside the gate the allowance is read again, so the parts that waited find it set and send nothing. */
    private static final Map<String, java.util.concurrent.locks.ReentrantLock> ALLOWANCE_GATES = new java.util.concurrent.ConcurrentHashMap<>();
    private String allowanceKey(String token) {
        return net.chainId + ":" + String.valueOf(wallet.address()).toLowerCase(java.util.Locale.ROOT) + ":"
                + token.toLowerCase(java.util.Locale.ROOT) + ":" + net.htlc.toLowerCase(java.util.Locale.ROOT);
    }
    private java.util.concurrent.locks.ReentrantLock allowanceGate(String token) {
        return ALLOWANCE_GATES.computeIfAbsent(allowanceKey(token), k -> new java.util.concurrent.locks.ReentrantLock());
    }
    /** Third review of 0.2.73 (F7): the allowance, once no approve of it is still mining — else null. "Mining" is read from
     *  the durable journal: a signed approve of this token for the vault, from this wallet, at or above the mined nonce. It
     *  survives a restart and never expires (the five-minute in-memory record it replaces did both). The allowance is read
     *  only AFTER that, so an approve that mined in between is seen and never followed by a second (Tether reverts
     *  non-zero → non-zero). Throws when either cannot be read. ponytail: an approve dropped from every mempool stays
     *  "mining" until the journal re-sends it with this wallet's next transaction. */
    private BigInteger allowanceSettled(EthHtlc eth, String token) throws Exception {
        String owner = wallet.address();
        String to = token.toLowerCase(java.util.Locale.ROOT);
        String approveOfVault = EthHtlc.approveData(net.htlc, BigInteger.ZERO).toLowerCase(java.util.Locale.ROOT).substring(0, 2 + 8 + 64);
        BigInteger last = null;
        for (com.eurobuddha.minimaapi.ethereum.EthereumTransactions.PendingIntent i
                : com.eurobuddha.minimaapi.ethereum.EthereumTransactions.shared().fundingSnapshot(net.chainId, owner).intents)
            if (i.to.equals(to) && i.data.startsWith(approveOfVault) && (last == null || i.nonce.compareTo(last) > 0)) last = i.nonce;
        if (last != null && last.compareTo(EthRpc.transactionCount(rpc.call("eth_getTransactionCount", new JSONArray().put(owner).put("latest")))) >= 0) return null;
        return eth.allowance(token);
    }
    /** TEST SEAM: the wait between allowance reads while an approve mines. */
    static long allowancePollMs = 3000;

    /** Blocking (user-initiated start): approve MAX if needed and wait until the allowance lands. */
    void ensureAllowanceBlocking(EthHtlc eth, String token, BigInteger needed) throws Exception {   // package-private: tests
        java.util.concurrent.locks.ReentrantLock gate = allowanceGate(token);
        gate.lockInterruptibly();
        try {
            for (int i = 0; i < 80; i++) {                                    // up to ~4 min: a residual reset, then MAX, each mining
                if (i > 0) Thread.sleep(allowancePollMs);
                BigInteger cur = allowanceSettled(eth, token);
                if (cur == null) continue;                                    // an approve of any path or engine is mining: wait for it (re-review of 0.2.73, 8)
                if (cur.compareTo(needed) >= 0) return;
                // F4: Tether reverts a non-zero → non-zero approve (require value==0 || allowed==0). A residual sub-MAX
                // allowance — e.g. left by minimaSwap on the shared seed-derived wallet — is zeroed first, or EVERY
                // approve reverts and the swap can never start. A fresh wallet (cur==0) goes straight to the MAX approve.
                eth.approve(token, cur.signum() > 0 ? BigInteger.ZERO : MAX_UINT);
            }
            throw new Exception("Token approval not confirmed in time — try again");
        } finally { gate.unlock(); }
    }

    /** Non-blocking (watcher auto-lock): if allowance is short, fire one approve and defer to a later cycle; while an
     *  approve is mining, only wait (a later cycle sees it). */
    private boolean approveIfReady(EthHtlc eth, String token, BigInteger needed) throws Exception {
        java.util.concurrent.locks.ReentrantLock gate = allowanceGate(token);
        if (!gate.tryLock()) return false;   // another preparation of this allowance is running: a later poll answers
        try {
            BigInteger cur = allowanceSettled(eth, token);
            if (cur == null) return false;
            if (cur.compareTo(needed) >= 0) return true;
            eth.approve(token, cur.signum() > 0 ? BigInteger.ZERO : MAX_UINT);   // F4: a residual is zeroed first; a later cycle approves MAX
            return false;
        } finally { gate.unlock(); }
    }

    // ============================================================ small helpers

    /** A coin addressed to my published swap identity (the key I post in orders + lock under). */
    private boolean isMyPublishKey(String pk) {
        return myMinimaPk != null && MinimaHtlc.normKey(pk).equals(MinimaHtlc.normKey(myMinimaPk));
    }
    /** A coin I own / can refund — owner is any of my 64 default keys (or my publish key before they load). */
    private boolean isMyOwnedKey(String pk) {
        String n = MinimaHtlc.normKey(pk);
        return (!n.isEmpty() && myPubkeys.contains(n)) || isMyPublishKey(pk);
    }

    /** Discovery look-back start: a {@code window} back normally, extended to lastEthScanned+1 after
     *  downtime, never older than {@code cap}, never below 0. */
    private long scanFrom(long ethBlock, long window, long cap) {
        long base = ethBlock - window;
        if (lastEthScanned >= 0) base = Math.min(base, lastEthScanned + 1);
        return Math.max(0, Math.max(cap, base));
    }

    private SwapDb.Swap baseSwap(String hash, String role, String dir,
                                 String sellTok, String sellAmt, String buyTok, String buyAmt, String cp) {
        SwapDb.Swap s = new SwapDb.Swap();
        s.hash = hash; s.role = role; s.direction = dir;
        s.sellToken = sellTok; s.sellAmount = sellAmt; s.buyToken = buyTok; s.buyAmount = buyAmt;
        s.counterparty = cp;
        return s;
    }

    private int decimalsOf(String tokenAddr) {
        EthNet.Token t = net.tokenByAddress(tokenAddr);
        return t == null ? 18 : t.decimals;
    }

    /** Strip the "[ETH:…]" / "[…]" wrapper off a Minima requesttoken state value. */
    private static String stripReqToken(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = raw;
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1);
        if (s.startsWith("ETH:")) s = s.substring(4);
        return s;
    }

    private static BigInteger parseUnits(String human, int decimals) {
        return new BigDecimal(human).movePointRight(decimals).toBigInteger();
    }
    private static BigDecimal dec(String s) {
        try { return (s == null || s.isEmpty()) ? BigDecimal.ZERO : new BigDecimal(s); }
        catch (Exception e) { return BigDecimal.ZERO; }
    }
    private static int parseInt(String s) { try { return Integer.parseInt(s.trim()); } catch (Exception e) { return 0; } }
    /** MI-1: parse an HTLC timelock/block state field, returning -1 (not 0) on any non-integer or overflow. The
     *  refund path fails CLOSED on -1 — the old parseInt returned 0, which made an unparseable timelock read as
     *  already-expired and drove a doomed refund that burned a one-time key leaf on every retry. */
    private static long parseBlock(String s) { try { return Long.parseLong(s.trim()); } catch (Exception e) { return -1; } }

    /** CR-2: submit to the io pool, swallowing rejection once it is shut down (Activity destroyed / Service
     *  stopped). {@code onReject} runs if the task could not be scheduled (e.g. to release an in-flight marker
     *  claimed just before the call). Replaces bare io.execute(), which threw RejectedExecutionException on the
     *  calling thread — often a node callback thread — and could take down the process. */
    private void submitIo(Runnable task) { submitIo(task, null); }
    /** A buy start that tells its maker first ({@code told}) waits on that notice for up to {@link #NOTICE_WAIT_MS}: it
     *  runs on {@link #starts} (one thread per possible part), so parallel parts never wait for one another and never
     *  hold the two {@link #io} threads the polls need. An OTC first leg (no notice) stays on io. */
    private void submitStart(boolean told, Runnable task, Runnable onReject) {
        if (!told) { submitIo(task, onReject); return; }
        IoTask queued = new IoTask(task, onReject);
        if (starts.isShutdown()) { queued.cancelQueued(); return; }
        try { starts.execute(queued); }
        catch (java.util.concurrent.RejectedExecutionException e) { queued.cancelQueued(); }
    }
    private static final class IoTask implements Runnable {
        final Runnable task, onReject;
        final java.util.concurrent.atomic.AtomicInteger state = new java.util.concurrent.atomic.AtomicInteger();
        IoTask(Runnable task, Runnable onReject) { this.task = task; this.onReject = onReject; }
        public void run() {
            if (!state.compareAndSet(0, 1)) return;
            try { task.run(); } finally { state.set(2); }
        }
        void cancelQueued() { if (state.compareAndSet(0, 2) && onReject != null) onReject.run(); }
    }
    private void submitIo(Runnable task, Runnable onReject) {
        IoTask queued = new IoTask(task, onReject);
        if (io.isShutdown()) { queued.cancelQueued(); return; }
        try { io.execute(queued); }
        catch (java.util.concurrent.RejectedExecutionException e) { queued.cancelQueued(); }
    }
    private static long nowUnix() { return System.currentTimeMillis() / 1000L; }
}
