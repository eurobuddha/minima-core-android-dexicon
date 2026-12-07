// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/main/java/com/eurobuddha/atomix/swap/MinimaHtlc.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import org.json.JSONObject;
import com.eurobuddha.atomix.SwapLog;
import com.eurobuddha.comms.NodeApi;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The Minima leg of the atomic swap — the native equivalent of the bridge MiniDapp's apiminima.js.
 *
 * The HTLC is a KISS script coin: a Minima coin locked with 7 PREVSTATE fields. It can be spent two
 * ways — CLAIM (the counterparty reveals the secret whose SHA2 equals the hashlock, and must pay a
 * 0.0001 "notify" coin to {@link #NOTIFY} so the reveal is observable on-chain) or REFUND (the owner
 * reclaims after the block timelock passes). Script + address + notify address are verbatim from the
 * upstream so coins are spend-compatible with the bridge MiniDapp.
 *
 * NodeApi delivers one JSONObject per command, so the multi-step claim/refund transactions are issued
 * as a *sequence* of single commands tied together by a shared txn id (Minima keeps the half-built txn
 * in memory until txnpost/txndelete).
 */
public final class MinimaHtlc {

    /** Verbatim from bridge dapp/js/scripts.js — changing a byte changes the address. */
    public static final String HTLC_SCRIPT =
            "LET version=1.2 LET owner=PREVSTATE(0) LET requestamount=PREVSTATE(1) LET requesttoken=PREVSTATE(2) "
          + "LET timelock=PREVSTATE(3) LET counterparty=PREVSTATE(4) LET hash=PREVSTATE(5) LET ownerethkey=PREVSTATE(6) "
          + "IF SIGNEDBY(owner) AND (@BLOCK GT timelock) THEN RETURN TRUE ENDIF LET secret=STATE(100) "
          + "ASSERT SIGNEDBY(counterparty) AND (SHA2(secret) EQ hash) ASSERT STATE(101) EQ hash "
          + "ASSERT STATE(102) EQ STRING(owner) ASSERT STATE(103) EQ STRING(counterparty) "
          + "RETURN VERIFYOUT(@INPUT 0xFFEEDD9999 0.0001 @TOKENID TRUE)";

    public static final String HTLC_ADDRESS = "MxG080CRJB1D4NHGRYGNF7Q52FK7023UM3FUUPVD1W1WCQZSA8MDQ25982N842G";

    /** SECURITY (review 7 Nov, HTLC v1.3): v1.2 never checks the secret's length, but the Ethereum vault's withdraw takes
     *  exactly 32 bytes — so on a USDT-paid take a 40-byte secret claimed the maker's Minima lock while the maker could never
     *  withdraw the USDT. v1.3 = v1.2 plus {@code ASSERT HEX(secret) EQ secret ASSERT LEN(secret) EQ 32}, before the secret
     *  is used (the refund branch above it is unchanged). The HEX type check comes first because for a STRING, LEN counts
     *  characters while SHA2 hashes the UTF-8 bytes: 32 characters of "é" plus ASCII is 48 bytes and passed LEN alone
     *  (0.2.7, independent review); EQ across value types throws, so a STRING or NUMBER secret fails the script. Tested in
     *  the KISS VM: a 32-byte HEX claims; 31/40-byte HEX and 32-character STRINGs (ASCII or UTF-8) are refused. The maker's counter-leg
     *  on a USDT-paid take locks here, and only for a taker whose handshake says it understands v1.3. Every scan, claim and
     *  refund covers BOTH addresses, so a lock at either one always settles. */
    public static final String HTLC_SCRIPT_V13 =
            "LET version=1.3 LET owner=PREVSTATE(0) LET requestamount=PREVSTATE(1) LET requesttoken=PREVSTATE(2) "
          + "LET timelock=PREVSTATE(3) LET counterparty=PREVSTATE(4) LET hash=PREVSTATE(5) LET ownerethkey=PREVSTATE(6) "
          + "IF SIGNEDBY(owner) AND (@BLOCK GT timelock) THEN RETURN TRUE ENDIF LET secret=STATE(100) "
          + "ASSERT HEX(secret) EQ secret ASSERT LEN(secret) EQ 32 "
          + "ASSERT SIGNEDBY(counterparty) AND (SHA2(secret) EQ hash) ASSERT STATE(101) EQ hash "
          + "ASSERT STATE(102) EQ STRING(owner) ASSERT STATE(103) EQ STRING(counterparty) "
          + "RETURN VERIFYOUT(@INPUT 0xFFEEDD9999 0.0001 @TOKENID TRUE)";
    public static final String HTLC_ADDRESS_V13 = "MxG0832NN9BNMM4FG9JQWHANJ47R1Y723VK1KKA3R6WTT63Y6JSERYYEMT9PTA7";
    /** Every address a swap lock can sit at: scans, refunds and the market feed walk all of them. */
    public static final String[] HTLC_ADDRESSES = {HTLC_ADDRESS, HTLC_ADDRESS_V13};
    public static boolean isHtlcAddress(String mx) {
        for (String a : HTLC_ADDRESSES) if (a.equalsIgnoreCase(mx)) return true;
        return false;
    }
    public static final String NOTIFY = "0xFFEEDD9999";
    /** The two Minima-side traded assets AtomiX supports. The vault script + address are token-independent
     *  (unchanged), so PUBLISHING/liquidity/market-feed scans filter on {@link #activeToken} to isolate the
     *  ACTIVE currency's coins at the SAME shared HTLC_ADDRESS. SETTLEMENT scans (by unique hashlock / my key)
     *  deliberately DROP the token filter so an in-flight swap in the OTHER currency is never stranded when the
     *  user switches the active currency — claim()/refund() read each coin's own tokenid, so both settle. */
    public static final String USDT_TOKENID   = "0x7D39745FBD29049BE29850B55A18BF550E4D442F930F86266E34193D89042A90"; // mxUSDT (8dp, coloured)
    public static final String MINIMA_TOKENID = "0x00";                                                                 // native MINIMA (44dp)

    /** The token AtomiX is currently PUBLISHING/market-making in (the selected currency). Governs new locks,
     *  the ask-ladder liquidity, the market feed and balance display — NOT settlement (see class notes). */
    private volatile String activeToken = USDT_TOKENID;
    public void setActiveToken(String tokenid) { if (tokenid != null && !tokenid.isEmpty()) this.activeToken = tokenid; }
    public String activeToken() { return activeToken; }
    /** Grain the active-currency lock amount: mxUSDT quantizes DOWN to 6dp (the 1:1 ERC20-USDT grain); native
     *  MINIMA has no counter-leg grain so it passes through untouched. */
    private String maybeGrain(String amt) { return USDT_TOKENID.equals(activeToken) ? grain(amt) : amt; }
    public static final int MINIMA_BLOCK_TIME = 50;                 // seconds/block (upstream htlcvars.js)
    public static final int TIMELOCK_BLOCKS = (60 * 60 * 2) / MINIMA_BLOCK_TIME;   // 2h ≈ 144 blocks

    private final NodeApi node;
    private String myAddress;   // Mx… address (fromaddress + change recipient)
    private String myPubkey;    // 0x… public key (signkey + state owner)

    public MinimaHtlc(NodeApi node) { this.node = node; }

    public String myAddress() { return myAddress; }
    public String myPubkey() { return myPubkey; }
    public boolean ready() { return myAddress != null && myPubkey != null; }

    public interface SetupCb { void ok(String address, String pubkey); void err(String msg); }
    public interface SecretCb { void ok(String secret, String hash); void err(String msg); }
    public interface BlockCb { void ok(int block); void err(String msg); }
    public interface PostCb {
        void ok(String txpowid); void err(String msg);
        /** 0.2.52: the node DEFINITELY refused the write — a complete reply with status:false, an error in the node's own
         *  words and nothing posted ({@link #definiteRefusal}). Only {@link #lock} reports it; every other outcome,
         *  unknown ones included, stays on {@link #err}. Default = {@link #err}, so no other caller changes. */
        default void refused(String msg) { err(msg); }
    }

    /** 0.2.52: true only when {@code reply} proves nothing was posted: {@code status} is the boolean false, it is not
     *  {@code pending}, it carries an error in words ({@code error}, else {@code message} — the node's `send` says
     *  "Insufficient funds.. you only have X require:Y" under {@code message}), it carries no txpowid, and those words
     *  neither name a transaction id nor speak of a post, a mine, a timeout or an unknown outcome. Everything else —
     *  a timeout, a dropped callback ({@code NodeApi} onError), a reply with a txpowid, {@code istransaction:false}
     *  (asynchronous mining, a SUCCESS), a malformed reply, the Trading Account's "UNCERTAIN" / "did not accept" /
     *  "posted a different transaction" — is NOT a refusal: the lock may have landed. */
    static boolean definiteRefusal(JSONObject reply) {
        if (reply == null || !Boolean.FALSE.equals(reply.opt("status")) || Boolean.TRUE.equals(reply.opt("pending"))) return false;
        if (reply.has("txpowid")) return false;
        Object resp = reply.opt("response");
        if (resp instanceof JSONObject && (((JSONObject) resp).has("txpowid") || ((JSONObject) resp).has("txpow"))) return false;
        Object words = reply.opt("error");
        if (!(words instanceof String) || ((String) words).trim().isEmpty()) words = reply.opt("message");
        if (!(words instanceof String) || ((String) words).trim().isEmpty()) return false;
        String w = ((String) words).toLowerCase(java.util.Locale.ROOT);
        if (w.matches("(?s).*0x[0-9a-f]{64}.*")) return false;   // names a transaction: not provably unposted
        for (String maybe : MAYBE_POSTED) if (w.contains(maybe)) return false;
        return true;
    }
    private static final String[] MAYBE_POSTED = {"post", "uncertain", "unknown", "may ", "accept", "check your coins",
            "to mine", "mining", "timeout", "timed out", "time out", "interfer", "pending"};
    public interface KeysCb {
        void ok(java.util.Set<String> pubkeys); void err(String msg);
        /** The same read with its completeness verdict, for IdentityWatch: {@code complete} only when every element
         *  parsed (an object carrying a publickey) and {@code count} reaches the node's own {@code response.total}
         *  ({@code total} is -1 when the node sent none). Default = plain {@link #ok}, so no other caller changes. */
        default void read(java.util.Set<String> pubkeys, boolean complete, int count, long total) { ok(pubkeys); }
    }

    // ---- setup: register the HTLC script + resolve a STABLE address/pubkey ----

    /**
     * Register the HTLC script and establish my swap identity. A Minima node has 64 permanent default
     * keys and {@code getaddress} returns a *different* one each call — so the identity MUST be persisted
     * once and reused, or discovery/resume/refund break across restarts. Pass the previously-saved
     * {@code savedAddress}/{@code savedPubkey} to reuse them; pass null on first run to pick one (returned
     * via {@code cb.ok} for the caller to persist). The chosen key is one of the 64 the node controls
     * forever, so it survives restarts.
     */
    public void setup(final String savedAddress, final String savedPubkey, final SetupCb cb) {
        // Register BOTH scripts: a node that knows only v1.2 cannot attach the v1.3 script to a claim or refund.
        cmd("newscript script:\"" + HTLC_SCRIPT + "\" trackall:false", r0 -> cmd("newscript script:\"" + HTLC_SCRIPT_V13 + "\" trackall:false", r1 -> {
            if (savedAddress != null && !savedAddress.isEmpty() && savedPubkey != null && !savedPubkey.isEmpty()) {
                // Verify the node still OWNS the persisted identity, then ADOPT IT EITHER WAY and let
                // IdentityWatch halt the app if it is orphaned.
                //
                // 0.1.18 re-picked a fresh identity here (self-heal). That is now deliberately gone (0.1.19,
                // user decision): silently swapping the identity hides the thing that actually matters — that
                // coins were routed to a key the node can no longer derive, and that only a rescue + clean
                // reinstall puts every piece (identity, ETH wallet, swap DB) back in line. Adopting the saved
                // key while HALTED is the safe combination: settlement of in-flight swaps still runs against
                // the key those swaps were made with, while no new liability can be taken on.
                loadMyKeys(new KeysCb() {
                    @Override public void ok(java.util.Set<String> keys) {
                        myAddress = savedAddress; myPubkey = savedPubkey;
                        // empty = node busy/locked: cannot verify, never treat that as orphaned.
                        if (!keys.isEmpty() && !keys.contains(normKey(savedPubkey)))
                            SwapLog.w("IDENTITY ORPHANED: node does not own persisted identity " + savedPubkey
                                    + " (" + keys.size() + " node keys checked) — halting; reinstall required");
                        cb.ok(myAddress, myPubkey);
                    }
                    @Override public void err(String m) {   // cannot verify now — trust it; IdentityWatch re-checks
                        myAddress = savedAddress; myPubkey = savedPubkey;
                        cb.ok(myAddress, myPubkey);
                    }
                });
                return;
            }
            pickFreshIdentity(cb);
        }, cb::err), cb::err);
    }

    /** First run only (nothing persisted yet): take one of the node's default keys as our identity. */
    private void pickFreshIdentity(final SetupCb cb) {
        cmd("getaddress", r2 -> {
            JSONObject resp = r2.optJSONObject("response");
            if (resp == null) { cb.err("getaddress returned nothing"); return; }
            myAddress = resp.optString("miniaddress", resp.optString("address", ""));
            myPubkey  = resp.optString("publickey", "");
            if (myAddress.isEmpty() || myPubkey.isEmpty()) { cb.err("Could not resolve my Minima address/key"); return; }
            cb.ok(myAddress, myPubkey);
        }, cb::err);
    }

    /** All 64 of my node's public keys (normalised), so refund/owner matching works for a coin locked
     *  under any default key — not just the one persisted swap identity. */
    public void loadMyKeys(KeysCb cb) {
        cmd("keys", r -> {
            java.util.Set<String> out = new java.util.HashSet<>();
            JSONObject resp = r.optJSONObject("response");
            org.json.JSONArray arr = resp == null ? null : resp.optJSONArray("keys");
            if (arr == null && r.opt("response") instanceof org.json.JSONArray) arr = (org.json.JSONArray) r.opt("response");
            int parsed = 0;
            if (arr != null) for (int i = 0; i < arr.length(); i++) {
                JSONObject k = arr.optJSONObject(i);
                if (k != null) { String pk = k.optString("publickey", ""); if (!pk.isEmpty()) { out.add(normKey(pk)); parsed++; } }
            }
            // A halt may only rest on the node's WHOLE list: a short/partial/oddly shaped reply is "cannot verify".
            // total absent = the node did not say (complete if all parsed); present but unreadable = incomplete.
            Object t = resp == null ? null : resp.opt("total");
            long total = t == null ? -1 : resp.optLong("total", Long.MAX_VALUE);
            boolean complete = arr != null && parsed == arr.length() && (total < 0 || parsed >= total);
            cb.read(out, complete, parsed, total);
        }, cb::err);
    }

    /** Canonical form of a Minima public key for set membership: no 0x, upper-case. */
    public static String normKey(String pk) {
        if (pk == null) return "";
        String s = pk.trim().toUpperCase();
        return s.startsWith("0X") ? s.substring(2) : s;
    }

    /** FUND-SAFETY: verify a candidate preimage hashes (SHA-256) to the lock BEFORE it is pinned. The NOTIFY sink
     *  is anyone-can-write and SwapDb.insertSecret is first-write-wins, so an unverified harvest lets a forged
     *  preimage poison the secret store and permanently block MY claim (fund loss). SHA-256 over the preimage bytes
     *  is byte-identical to the node's `random type:sha2` hashlock (verified). Returns true iff SHA-256(secret)==hash. */
    public static boolean verifyPreimage(String secret, String hash) {
        if (secret == null || hash == null || secret.isEmpty() || hash.isEmpty()) return false;
        try {
            String s = normKey(secret);                       // strip 0x, upper — hex nibbles only
            if ((s.length() & 1) != 0) return false;
            byte[] pre = new byte[s.length() / 2];
            for (int i = 0; i < pre.length; i++) pre[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
            byte[] dig = java.security.MessageDigest.getInstance("SHA-256").digest(pre);
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) sb.append(String.format("%02X", b));
            return sb.toString().equals(normKey(hash));
        } catch (Exception e) { return false; }
    }

    /** Review of 0.2.73: the coin ids of outputs 0..count-1 of any transaction whose FIRST input is coin {@code first} —
     *  Minima's Transaction.calculateCoinID: SHA3-256 of MiniData(first) (a 4-byte length, then its bytes) followed by
     *  MiniNumber(k) (scale 0, a length byte, then BigInteger(k).toByteArray()). The id is per spent coin, not per
     *  transaction, so it is known the moment the transaction is built. Port of Dexicon's fill.outputCoinId, checked there
     *  against a real node's ids. */
    static java.util.List<String> outputCoinIds(String first, int count) {
        String h = first == null ? "" : first.replaceFirst("^0[xX]", "");
        if (!h.matches("[0-9A-Fa-f]{64}") || count < 0 || count > 32767) throw new IllegalArgumentException("outputCoinIds: bad input " + first + " / " + count);
        byte[] coin = new java.math.BigInteger(h, 16).toByteArray();
        byte[] id32 = new byte[32];
        System.arraycopy(coin, Math.max(0, coin.length - 32), id32, Math.max(0, 32 - coin.length), Math.min(32, coin.length));
        java.util.List<String> out = new java.util.ArrayList<>();
        for (int k = 0; k < count; k++) {
            byte[] n = java.math.BigInteger.valueOf(k).toByteArray();
            org.bouncycastle.crypto.digests.SHA3Digest sha3 = new org.bouncycastle.crypto.digests.SHA3Digest(256);
            sha3.update(new byte[]{0, 0, 0, 32}, 0, 4);
            sha3.update(id32, 0, 32);
            sha3.update(new byte[]{0, (byte) n.length}, 0, 2);
            sha3.update(n, 0, n.length);
            byte[] d = new byte[32];
            sha3.doFinal(d, 0);
            StringBuilder b = new StringBuilder("0x");
            for (byte x : d) b.append(String.format("%02X", x));
            out.add(b.toString());
        }
        return out;
    }

    /** Strict hex guard for any value INTERPOLATED into a node command string. Minima commands are flat,
     *  space-separated {@code key:value} tokens handed verbatim to the node (see {@link #cmd}), so a space —
     *  or any non-hex byte — in a peer- or on-chain-sourced value would inject an extra command parameter into
     *  a fund-moving command (e.g. a crafted state value {@code "0x.. tokenid:EVIL"}). Accepts an optional
     *  0x/0X prefix; rejects null/empty and anything outside {@code [0-9A-Fa-f]}. Real pubkeys, hashlocks,
     *  coinids, token ids and ETH keys are ALWAYS strict hex, so this only ever rejects malformed/hostile input.
     *  Package-private so the swap-package tests can assert it directly. */
    static boolean isHex(String v) {
        if (v == null) return false;
        String s = v.trim();
        if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) return false;
        }
        return true;
    }

    /** Decimal-amount guard for values interpolated into node commands (a lock/refund amount read from an
     *  on-chain coin or a peer order). Rejects anything carrying a space/letter that could inject a parameter. */
    static boolean isDecimal(String v) {
        return v != null && v.trim().matches("[0-9]+(\\.[0-9]+)?");
    }

    // ---- helpers ----

    public void currentBlock(BlockCb cb) {
        cmd("block", r -> {
            JSONObject resp = r.optJSONObject("response");
            cb.ok(resp == null ? 0 : resp.optInt("block", 0));
        }, cb::err);
    }

    /** Generate a fresh 32-byte secret + its SHA2 (SHA256) hashlock, the same way the bridge does. */
    public void generateSecret(SecretCb cb) {
        cmd("random type:sha2", r -> {
            JSONObject resp = r.optJSONObject("response");
            if (resp == null) { cb.err("random returned nothing"); return; }
            String secret = resp.optString("random", "");
            String hash = resp.optString("hashed", "");
            if (secret.isEmpty() || hash.isEmpty()) { cb.err("random missing secret/hash"); return; }
            cb.ok(secret, hash);
        }, cb::err);
    }

    /**
     * Port 253 of every new lock: the RECEIVER's simple address, {@code RETURN SIGNEDBY(<port 4 key>)}. No contract reads
     * it (v1.2 and v1.3 read ports 0-6, and 100-103 at claim), so the HTLC address is unchanged and older apps simply
     * ignore it. A node keeps a coin, and notices its spend, when one of its state values equals an address the node
     * tracks: the receiver's node therefore holds the lock as soon as it is mined and sees the claim or refund — instead
     * of a hand import that never learns the coin was spent (the phantom MxUSD of 10 Nov 2026). Timing is untouched:
     * this never changes CP_BLOCKS / CP_SECS_CHECK (see the counter-leg analysis before changing either).
     */
    public static final int RECEIVER_ADDRESS_PORT = 253;

    /** The receiver's address from the node's read-only {@code runscript}; null when the node cannot say — the lock then
     *  goes out in today's format (no port 253), never blocked by this lookup. The CLEAN address: the node tracks an
     *  account by its cleaned script (newscript cleans; cleaning uppercases hex), and a counter-leg receiver key read
     *  off the Ethereum contract is lowercase — the raw-script address of that is one nobody tracks (review, 11 Nov).
     *  {@code then} runs exactly once (a NodeApi may report a callback's own exception as a second, error reply). */
    private void receiverAddress(String receiverPubkey, Consumer<String> then) {
        java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean();
        cmd("runscript script:\"RETURN SIGNEDBY(" + receiverPubkey + ")\"", r -> {
            JSONObject resp = r.optJSONObject("response");
            JSONObject clean = resp == null ? null : resp.optJSONObject("clean");
            String a = clean == null ? "" : clean.optString("address", "");
            if (once.compareAndSet(false, true)) then.accept(a.matches("0x[0-9a-fA-F]{64}") ? a : null);
        }, e -> { if (once.compareAndSet(false, true)) then.accept(null); });
    }

    // ---- LOCK: send a coin to the HTLC with the 7 PREVSTATE fields ----

    /**
     * @param amount        mxUSDT amount to lock (the owner's side)
     * @param requestAmount the ERC20 amount requested in return (string)
     * @param reqToken      the ERC20 token contract address (the script stores "[reqToken]")
     * @param receiverPubkey counterparty's Minima public key (who can claim with the secret)
     * @param ownerEthKey   the owner's ETH address
     * @param hashlock      SHA2(secret)
     * @param timelockBlock absolute Minima block after which the owner can refund
     * @param otc           "TRUE"/"FALSE"
     */
    public void lock(String amount, String requestAmount, String reqToken, String receiverPubkey,
                     String ownerEthKey, String hashlock, int timelockBlock, String otc, PostCb cb) {
        if (!ready()) { cb.err("Minima wallet not ready"); return; }
        // MA-19: every value below is interpolated into the `send` command; reject non-hex/non-decimal so a
        // hostile peer's order (receiverPubkey/ownerEthKey come from the order book) can't inject parameters.
        if (!isHex(receiverPubkey)) { cb.err("lock: non-hex counterparty key"); return; }
        if (!isHex(hashlock))       { cb.err("lock: non-hex hashlock"); return; }
        if (!isHex(ownerEthKey))    { cb.err("lock: non-hex owner ETH key"); return; }
        // reqToken is either an ETH token contract address (hex) or the protocol's currency-agnostic literal
        // "minima" (the mxUSDT counter-leg marker) — BOTH are our own values, never peer input. Accept both;
        // reject only genuinely malformed values. (0.1.23 wrongly required hex here, which silently rejected
        // every "minima" counter-leg lock and broke all ERC20->mxUSDT buys.)
        if (!isHex(reqToken) && !"minima".equalsIgnoreCase(reqToken.trim())) { cb.err("lock: bad request token"); return; }
        if (!isDecimal(requestAmount)) { cb.err("lock: non-decimal request amount"); return; }
        String lockAmt = maybeGrain(amount);
        if (!isDecimal(lockAmt))    { cb.err("lock: non-decimal amount"); return; }
        // Fixed NOW, with the grain and the caller's market check: the lookup is a node round trip, and a host can
        // switch the active market meanwhile (Dexicon) — a lock must never go out in another token than it was priced in.
        final String token = activeToken, owner = myPubkey;
        receiverAddress(receiverPubkey, receiverAddr -> {
        if (!token.equals(activeToken)) { cb.err(NodeApi.ERR_COMMAND_CHANGED); return; }
        JSONObject state = new JSONObject();
        try {
            state.put("0", owner);
            state.put("1", requestAmount);
            state.put("2", "[" + reqToken + "]");
            state.put("3", timelockBlock);
            state.put("4", receiverPubkey);
            state.put("5", hashlock);
            state.put("6", ownerEthKey);
            state.put("7", otc);
            if (receiverAddr != null) state.put(String.valueOf(RECEIVER_ADDRESS_PORT), receiverAddr);
        } catch (Exception e) { cb.err("state build: " + e.getMessage()); return; }

        // Fund from ANY of my 64 default addresses (no fromaddress/signkey constraint) — the node has no
        // dedicated "bridge wallet" here, so pinning to one address would fail when funds sit elsewhere.
        // The refund owner is set explicitly via state[0]=myPubkey, so the coin stays mine to reclaim.
        String send = "send amount:" + lockAmt + " mine:true address:" + HTLC_ADDRESS
                + " state:" + state.toString() + " tokenid:" + token;
        // M1: a `send` SIGNS on the node, so it must go through SignGate like every other signing path — a
        // user-initiated lock can otherwise sign a one-time key leaf concurrently with an autonomous claim/refund.
        // 0.2.52: a definite refusal of the send (definiteRefusal) goes to cb.refused, so the caller can close the row.
        runSeq(java.util.Collections.singletonList(send), null, r -> {
            JSONObject resp = r.optJSONObject("response");
            cb.ok(resp == null ? "" : resp.optString("txpowid", ""));
        }, cb::err, cb::refused);
        });
    }

    /** Lock the HTLC counter-leg from MULTIPLE pinned coins (combined), so the responder can fill a deal larger than
     *  any single coin — the way a wallet {@code send} auto-selects UTXOs, but with the coins pinned by the caller
     *  (no node coin-selection, so concurrent burst locks can't double-select). One {@code txninput} per coinid,
     *  one HTLC output ({@code amount}), change ({@code totalSelected − amount}) → myAddress. Same state[0..7],
     *  record-before-broadcast ordering and "POSTED:"-tag safety as the single-coin path. */
    public void lockFromCoins(List<String> coinids, String totalSelected, String amount, String requestAmount,
                              String reqToken, String receiverPubkey, String ownerEthKey, String hashlock,
                              int timelockBlock, String otc, PostCb cb) {
        lockFromCoins(coinids, totalSelected, amount, requestAmount, reqToken, receiverPubkey,
                ownerEthKey, hashlock, timelockBlock, otc, null, false, cb);
    }

    public void lockFromCoins(List<String> coinids, String totalSelected, String amount, String requestAmount,
                              String reqToken, String receiverPubkey, String ownerEthKey, String hashlock,
                              int timelockBlock, String otc, java.util.function.BooleanSupplier authorized, PostCb cb) {
        lockFromCoins(coinids, totalSelected, amount, requestAmount, reqToken, receiverPubkey,
                ownerEthKey, hashlock, timelockBlock, otc, authorized, false, cb);
    }

    /** New responder liabilities retain their authorization through SignGate and the node worker. */
    public void lockFromCoins(List<String> coinids, String totalSelected, String amount, String requestAmount,
                              String reqToken, String receiverPubkey, String ownerEthKey, String hashlock,
                              int timelockBlock, String otc, java.util.function.BooleanSupplier authorized,
                              boolean htlc13, PostCb cb) {
        buildLock(coinids,totalSelected,amount,requestAmount,reqToken,receiverPubkey,ownerEthKey,hashlock,timelockBlock,
                otc,authorized,htlc13,null,cb);
    }

    /** Private pool sales export and journal this signed builder row before broadcasting. */
    void preparePoolSale(List<String> inputs,String total,String amount,String requested,String usdt,String maker,
                         String trader,String hash,int height,String change,java.util.function.BooleanSupplier active,PostCb ready){
        if(change==null || !change.matches("0x[0-9a-fA-F]{64}")){ready.err("Invalid native change address");return;}
        buildLock(inputs,total,amount,requested,usdt,maker,trader,hash,height,"FALSE",active,true,change,ready);
    }
    private void buildLock(List<String> coinids,String totalSelected,String amount,String requestAmount,
                           String reqToken,String receiverPubkey,String ownerEthKey,String hashlock,int timelockBlock,
                           String otc,java.util.function.BooleanSupplier authorized,boolean htlc13,String poolChange,PostCb cb){
        final String token = poolChange==null?activeToken:MINIMA_TOKENID;
        final String htlcAddress = htlc13 ? HTLC_ADDRESS_V13 : HTLC_ADDRESS;
        final java.util.function.BooleanSupplier current = authorized == null ? null
                : () -> (poolChange!=null || token.equals(activeToken)) && authorized.getAsBoolean();
        if (!ready()) { cb.err("Minima wallet not ready"); return; }
        if (coinids == null || coinids.isEmpty()) { cb.err("no coins to lock"); return; }
        // MA-19: reject non-hex/non-decimal before building any txn command (receiverPubkey can come from an
        // on-chain event / peer order; each coinid pins an input).
        if (!isHex(receiverPubkey)) { cb.err("lock: non-hex counterparty key"); return; }
        if (!isHex(hashlock))       { cb.err("lock: non-hex hashlock"); return; }
        if (!isHex(ownerEthKey))    { cb.err("lock: non-hex owner ETH key"); return; }
        // reqToken is either an ETH token contract address (hex) or the protocol's currency-agnostic literal
        // "minima" (the mxUSDT counter-leg marker) — BOTH are our own values, never peer input. Accept both;
        // reject only genuinely malformed values. (0.1.23 wrongly required hex here, which silently rejected
        // every "minima" counter-leg lock and broke all ERC20->mxUSDT buys.)
        if (!isHex(reqToken) && !"minima".equalsIgnoreCase(reqToken.trim())) { cb.err("lock: bad request token"); return; }
        if (!isDecimal(requestAmount)) { cb.err("lock: non-decimal request amount"); return; }
        for (String cid : coinids) if (!isHex(cid)) { cb.err("lock: non-hex coinid"); return; }
        if(poolChange==null)amount = maybeGrain(amount); // active-currency trade grain — the change output below follows from it
        String change = subtract(totalSelected, amount);
        if (!isDecimal(amount)) { cb.err("lock: non-decimal amount"); return; }
        if (positive(change) && !isDecimal(change)) { cb.err("lock: non-decimal change"); return; }
        final String lockAmount = amount;
        Consumer<Consumer<String>> selectChange=done->{
            if(poolChange!=null)done.accept(positive(change)?poolChange:null);
            else changeAddress(change,done,cb::err);
        };
        receiverAddress(receiverPubkey, receiverAddr -> selectChange.accept(changeAddr -> {
        String id = txnId();
        List<String> seq = new ArrayList<>();
        seq.add("txncreate id:" + id);
        for (String cid : coinids) seq.add("txninput id:" + id + " coinid:" + cid);
        seq.add("txnstate id:" + id + " port:0 value:" + myPubkey);
        seq.add("txnstate id:" + id + " port:1 value:" + requestAmount);
        seq.add("txnstate id:" + id + " port:2 value:[" + reqToken + "]");
        seq.add("txnstate id:" + id + " port:3 value:" + timelockBlock);
        seq.add("txnstate id:" + id + " port:4 value:" + receiverPubkey);
        seq.add("txnstate id:" + id + " port:5 value:" + hashlock);
        seq.add("txnstate id:" + id + " port:6 value:" + ownerEthKey);
        seq.add("txnstate id:" + id + " port:7 value:" + otc);
        if (receiverAddr != null) seq.add("txnstate id:" + id + " port:" + RECEIVER_ADDRESS_PORT + " value:" + receiverAddr);
        seq.add("txnoutput id:" + id + " amount:" + lockAmount + " address:" + htlcAddress + " tokenid:" + token + " storestate:true");
        if (changeAddr != null) seq.add("txnoutput id:" + id + " amount:" + change + " address:" + changeAddr + " tokenid:" + token + " storestate:false");
        seq.add("txnsign id:" + id + " publickey:auto");
        addValidation(seq, id);
        // Split the broadcast (txnpost) from the build: a build failure PROVABLY didn't broadcast (caller may
        // retry); a txnpost failure MAY have broadcast with a lost response, so it's tagged "POSTED:" and the
        // caller must NOT retry (the mxUSDT leg has no on-chain hash-uniqueness → a retry would double-lock).
        if(poolChange!=null){
            runSeq(seq,current,built->cb.ok(id),error->{deleteTxn(id);cb.err(error);});
            return;
        }
        runSeq(seq, current, built -> cmd("txnpost id:" + id + " mine:true txndelete:true", current,
                posted -> cb.ok(txpowOf(posted)),
                e -> { deleteTxn(id); cb.err(NodeApi.ERR_COMMAND_CHANGED.equals(e) ? e : "POSTED:" + e); }),
            e -> { deleteTxn(id); cb.err(e); });
        }));
    }

    /** 0.2.54 (review of 0.2.53): where a pinned lock's change goes — the wallet's OWN address, read now through
     *  {@link #tradingAddress} (the Trading Account's address 0 when one is open, the node's otherwise), never the
     *  persisted swap identity {@code myAddress}, which nothing proves this wallet still owns (owner rule: the funds stay
     *  in the trading wallet). Read BEFORE txncreate; a failed or malformed read is an untagged error — nothing was
     *  built or posted (the pinned sell path closes the row and frees the coins). {@code ok(null)}: no change. */
    private void changeAddress(String change, Consumer<String> ok, Consumer<String> err) {
        if (!positive(change)) { ok.accept(null); return; }
        tradingAddress(ok, e -> err.accept("the wallet's own address for the change could not be read (" + e + "), so nothing was locked"));
    }

    // Measured MxUSD/native row costs with a margin below the observed fatal 270,864-byte parcel.
    public static final int PARCEL_CHAR_BUDGET = 60_000;
    public static final int CHARS_PER_TOKEN_COIN = 1_120;
    public static final int CHARS_PER_NATIVE_COIN = 300;
    public static final String ERR_TOO_MANY_COINS = "TOO_MANY_COINS";

    public static int maxSafeCoinRows(String tokenid) {
        return PARCEL_CHAR_BUDGET / (MINIMA_TOKENID.equals(tokenid)
                ? CHARS_PER_NATIVE_COIN : CHARS_PER_TOKEN_COIN);
    }

    public static final class TokenBalance {
        public final int coins;
        public final String sendable, confirmed, unconfirmed;
        TokenBalance(int coins, String sendable, String confirmed, String unconfirmed) {
            this.coins = coins; this.sendable = sendable;
            this.confirmed = confirmed; this.unconfirmed = unconfirmed;
        }
    }

    /** Fresh, small balance reply. Missing/malformed fields must never authorise a wallet coin read. */
    public void tokenBalance(Consumer<TokenBalance> ok, Consumer<String> err) {
        tokenBalance(activeToken, ok, err);
    }

    /** The MINIMA every on-chain message of this app is paid from (0.2.47). Read through cmd(), the channel the
     *  messages' own `send` uses: the Trading Account's wallet (VirtualWallet answers `balance`), or the main node when
     *  a host (Pandamonium) supplies the channel. NEVER cmdDirect: that is the bare node, whose coins this app cannot send. */
    public void nativeBalance(Consumer<TokenBalance> ok, Consumer<String> err) { tokenBalance(MINIMA_TOKENID, ok, err); }

    /** The address the app's own sends are paid from, Mx form, in full (0.2.48; where the faucet's MINIMA must land).
     *  Same channel as {@link #nativeBalance}: the Trading Account's address (what Deposit shows), never the bare node's. */
    public void tradingAddress(Consumer<String> ok, Consumer<String> err) {
        cmd("getaddress", r -> {
            JSONObject resp = r.optJSONObject("response");
            String mx = resp == null ? "" : resp.optString("miniaddress", "");
            if (mx.matches("Mx[0-9A-Z]{20,80}")) ok.accept(mx); else err.accept("getaddress returned no address");
        }, err);
    }

    private void tokenBalance(String token, Consumer<TokenBalance> ok, Consumer<String> err) {
        cmd("balance tokenid:" + token, r -> {
            final TokenBalance balance;
            try {
                if (!r.getBoolean("status")) throw new IllegalArgumentException("unsuccessful balance");
                Object resp = r.get("response");
                JSONObject row;
                if (resp instanceof org.json.JSONArray) {
                    org.json.JSONArray rows = (org.json.JSONArray) resp;
                    // The node legitimately returns [] when this wallet has none of the requested token.
                    if (rows.length() == 0) { ok.accept(new TokenBalance(0, "0", "0", "0")); return; }
                    if (rows.length() != 1) throw new IllegalArgumentException("multiple token balances");
                    row = rows.getJSONObject(0);
                } else if (resp instanceof JSONObject) row = (JSONObject) resp;
                else throw new IllegalArgumentException("missing token balance");
                if (row.has("tokenid") && !token.equalsIgnoreCase(row.getString("tokenid")))
                    throw new IllegalArgumentException("wrong token balance");
                int count = new java.math.BigDecimal(row.get("coins").toString()).intValueExact();
                if (count < 0) throw new IllegalArgumentException("negative coin count");
                String sendable = balanceAmount(row, "sendable");
                String confirmed = balanceAmount(row, "confirmed");
                String unconfirmed = balanceAmount(row, "unconfirmed");
                balance = new TokenBalance(count, sendable, confirmed, unconfirmed);
            } catch (Exception bad) { err.accept("balance: invalid reply (" + bad.getMessage() + ")"); return; }
            ok.accept(balance);
        }, err);
    }

    private static String balanceAmount(JSONObject row, String field) throws org.json.JSONException {
        java.math.BigDecimal value = new java.math.BigDecimal(row.get(field).toString());
        if (value.signum() < 0) throw new IllegalArgumentException("negative " + field);
        return value.toPlainString();
    }

    private void guardedCoinRead(String token, String command, Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        guardedCoinRead(token, command, ok, err, null);
    }

    private void guardedCoinRead(String token, String command, Consumer<org.json.JSONArray> ok, Consumer<String> err,
                                 Consumer<TokenBalance> oversized) {
        tokenBalance(token, balance -> {
            int cap = maxSafeCoinRows(token);
            if (balance.coins > cap) {
                if (oversized != null) { oversized.accept(balance); return; }
                err.accept(ERR_TOO_MANY_COINS + ": " + balance.coins + " coins, safe limit " + cap);
                return;
            }
            if (!token.equals(activeToken)) { err.accept("Trading currency changed; retry"); return; }
            cmd(command, r -> {
                if (!token.equals(activeToken)) { err.accept("Trading currency changed; retry"); return; }
                Object resp = r.opt("response");
                if (!(resp instanceof org.json.JSONArray)) { err.accept("coins: invalid reply"); return; }
                ok.accept((org.json.JSONArray) resp);
            }, err);
        }, err);
    }

    /** Spendable active-token coins. Preflight is mandatory: legacy nodes can kill the app delivering rows. */
    public void myFreeCoins(Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        String token = activeToken;
        guardedCoinRead(token, "coins relevant:true sendable:true tokenid:" + token + " coinage:1 checkmempool:true", ok, err);
    }

    /** 0.2.53: the coins a sell sweep may pin — active token, spendable, not in the mempool, at least
     *  {@link #CONFIRM_DEPTH} deep (the depth the wallet itself spends at). Same preflight and channel as
     *  {@link #myFreeCoins}. */
    public void mySpendableCoins(Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        String token = activeToken;
        guardedCoinRead(token, "coins relevant:true sendable:true tokenid:" + token + " coinage:" + CONFIRM_DEPTH + " checkmempool:true", ok, err);
    }
    /** The node's GlobalParams.MINIMA_CONFIRM_DEPTH; the Trading Account's `send` and `balance` use the same 3. */
    public static final int CONFIRM_DEPTH = 3;

    /** Diagnostic wallet read uses the same preflight and compact state representation. */
    public void myRelevantCoins(Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        String token = activeToken;
        guardedCoinRead(token, "coins relevant:true tokenid:" + token + " simplestate:true", ok, err);
    }

    public void myRelevantCoins(Consumer<org.json.JSONArray> ok, Consumer<String> err, Consumer<TokenBalance> oversized) {
        String token = activeToken;
        guardedCoinRead(token, "coins relevant:true tokenid:" + token + " simplestate:true", ok, err, oversized);
    }

    /** Is my own recorded lock coin still unspent? {@code relevant:true}: the coin carries my key in state port 0, so
     *  the node carries it forward at ANY age (TxPoWTreeNode.copyParentRelevantCoins); a bare {@code coins coinid:}
     *  walks only the TxPoW tree and reads an old unspent lock as absent. One coin at most, so no row-count risk. */
    public void lockCoinUnspent(String coinid, Consumer<Boolean> ok, Consumer<String> err) {
        if (coinid == null || !coinid.matches("0x[0-9a-fA-F]{2,128}")) { err.accept("bad coin id"); return; }
        cmd("coins relevant:true coinid:" + coinid, r -> {
            Object resp = r.opt("response");
            if (!(resp instanceof org.json.JSONArray)) { err.accept("coins: no coin list"); return; }
            ok.accept(((org.json.JSONArray) resp).length() > 0);
        }, err);
    }

    /** My own lock(s) for one hashlock with NO depth window: {@code relevant:true} walks the node's relevant set, which
     *  carries a coin holding my key forward at any age, and the server-side {@code state:} filter (a substring match
     *  on any state port; the hash is unique) keeps the reply to this swap's coin(s). The caller re-checks owner and
     *  state[5]. A non-list reply is an error, never "none". */
    public void findMyLockByHash(String hash, Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        if (!isHex(hash)) { err.accept("scan: non-hex hash"); return; }   // interpolated into the coins command
        acrossAddresses(a -> "coins relevant:true address:" + a + " state:" + normKey(hash), true, ok, err);
    }

    /** Is there any UNCONFIRMED native mxUSDT in my wallet (a split/lock/payment still settling)? The chain's
     *  unconfirmed pool is global, so this is a cross-process check — it stops a second engine (after a
     *  foreground↔background handoff) from re-issuing a split whose coins from the first engine haven't landed yet. */
    public void hasPendingMinima(Consumer<Boolean> ok, Consumer<String> err) {
        tokenBalance(b -> ok.accept(new java.math.BigDecimal(b.unconfirmed).signum() > 0), err);
    }

    /** Split my own coins into {@code count} equal coins totalling {@code totalAmount} mxUSDT, in ONE tx, from
     *  CONFIRMED inputs only (coinage:1) — so a multi-tranche ask ladder has enough separately-spendable coins to
     *  lock every leg of a sweep concurrently (native {@code send split:} sends to my own address). */
    public void splitCoins(int count, String totalAmount, PostCb cb) {
        // 0.2.55 (review of 0.2.54): to the wallet's OWN address read now (tradingAddress: the Trading Account's address 0
        // when one is open, the node's otherwise), never the persisted swap identity myAddress — this moves the WHOLE
        // sendable balance, and nothing proves the wallet still owns a saved address. A failed read sends nothing.
        tradingAddress(own -> {
            String send = "send amount:" + totalAmount + " address:" + own
                    + " tokenid:" + activeToken + " split:" + count + " coinage:1 mine:true";
            // M1: `send split:` signs on the node → route through SignGate (same reason as lock()).
            runSigned(send, r -> {
                JSONObject resp = r.optJSONObject("response");
                cb.ok(resp == null ? "" : resp.optString("txpowid", ""));
            }, cb::err);
        }, e -> cb.err("the wallet's own address could not be read (" + e + "), so nothing was sent"));
    }

    /** 0.2.73 (sweep fix): ONE self-send turning exactly {@code coinids} (whole coins of {@code tokenid} worth {@code total})
     *  into one coin per amount in {@code outputs}, plus change, every output to the wallet's OWN address read now
     *  ({@link #tradingAddress}, the rule of {@link #splitCoins} and of a pinned lock's change). No node coin choice, so a
     *  sweep can pin the inputs. Checked by the node before posting; a txnpost failure is tagged "POSTED:" (it may have
     *  gone out), any other error posted nothing. */
    public void splitExact(List<String> coinids, String total, List<String> outputs, String tokenid,
                           java.util.function.BooleanSupplier authorized, PostCb cb) {
        if (!ready()) { cb.err("Minima wallet not ready"); return; }
        if (coinids == null || coinids.isEmpty() || outputs == null || outputs.isEmpty()) { cb.err("split: nothing to split"); return; }
        if (!isHex(tokenid)) { cb.err("split: non-hex token"); return; }
        for (String cid : coinids) if (!isHex(cid)) { cb.err("split: non-hex coinid"); return; }
        java.math.BigDecimal sum = java.math.BigDecimal.ZERO;
        for (String o : outputs) {
            if (!isDecimal(o) || !positive(o)) { cb.err("split: bad output amount " + o); return; }
            sum = sum.add(new java.math.BigDecimal(o));
        }
        if (!isDecimal(total) || new java.math.BigDecimal(total).compareTo(sum) < 0) { cb.err("split: the coins do not cover the outputs"); return; }
        final String change = new java.math.BigDecimal(total).subtract(sum).stripTrailingZeros().toPlainString();
        tradingAddress(own -> {
            String id = txnId();
            List<String> seq = new ArrayList<>();
            seq.add("txncreate id:" + id);
            for (String cid : coinids) seq.add("txninput id:" + id + " coinid:" + cid);
            for (String o : outputs) seq.add("txnoutput id:" + id + " amount:" + o + " address:" + own + " tokenid:" + tokenid + " storestate:false");
            if (positive(change)) seq.add("txnoutput id:" + id + " amount:" + change + " address:" + own + " tokenid:" + tokenid + " storestate:false");
            seq.add("txnsign id:" + id + " publickey:auto");
            addValidation(seq, id);
            runSeq(seq, authorized, built -> cmd("txnpost id:" + id + " mine:true txndelete:true", authorized,
                    posted -> cb.ok(txpowOf(posted)),
                    e -> { deleteTxn(id); cb.err(NodeApi.ERR_COMMAND_CHANGED.equals(e) ? e : "POSTED:" + e); }),
                e -> { deleteTxn(id); cb.err(e); });
        }, e -> cb.err("the wallet's own address could not be read (" + e + "), so nothing was sent"));
    }

    /** 0.2.73: a sealed message ({@code blobHex} in state 99, as {@link com.eurobuddha.comms.CommsTransport#postBlob}
     *  writes it) paid from exactly ONE pinned native coin, change to the wallet's own address. A buy sweep gives every
     *  part its own notice coin this way, so parallel notices never pick one coin. "POSTED:" as {@link #splitExact}. */
    public void postFromCoin(String coinid, String coinTotal, String address, String amount, String blobHex,
                             java.util.function.BooleanSupplier authorized, PostCb cb) {
        if (!ready()) { cb.err("Minima wallet not ready"); return; }
        String blob = blobHex == null ? "" : blobHex.startsWith("0x") || blobHex.startsWith("0X") ? blobHex.substring(2) : blobHex;
        if (!isHex(coinid) || !isHex(address) || !blob.matches("[0-9a-fA-F]+")) { cb.err("notice: bad coin, address or message"); return; }
        if (!isDecimal(amount) || !isDecimal(coinTotal) || new java.math.BigDecimal(coinTotal).compareTo(new java.math.BigDecimal(amount)) < 0) {
            cb.err("notice: the coin does not cover the message"); return;
        }
        final String change = subtract(coinTotal, amount);
        Consumer<String> build = own -> {
            String id = txnId();
            List<String> seq = new ArrayList<>();
            seq.add("txncreate id:" + id);
            seq.add("txninput id:" + id + " coinid:" + coinid);
            seq.add("txnoutput id:" + id + " amount:" + amount + " address:" + address + " tokenid:" + MINIMA_TOKENID + " storestate:true");
            if (own != null) seq.add("txnoutput id:" + id + " amount:" + change + " address:" + own + " tokenid:" + MINIMA_TOKENID + " storestate:false");
            seq.add("txnstate id:" + id + " port:99 value:0x" + blob);
            seq.add("txnsign id:" + id + " publickey:auto");
            addValidation(seq, id);
            runSeq(seq, authorized, built -> cmd("txnpost id:" + id + " mine:true txndelete:true", authorized,
                    posted -> cb.ok(txpowOf(posted)),
                    e -> { deleteTxn(id); cb.err(NodeApi.ERR_COMMAND_CHANGED.equals(e) ? e : "POSTED:" + e); }),
                e -> { deleteTxn(id); cb.err(e); });
        };
        if (!positive(change)) build.accept(null);
        else tradingAddress(build, e -> cb.err("the wallet's own address could not be read (" + e + "), so nothing was sent"));
    }

    /** 0.2.73: the native MINIMA coins a buy sweep may pin for its notices — spendable, at least {@link #CONFIRM_DEPTH}
     *  deep, not spent in the mempool. Read through the same channel the notices are paid from, after a balance read that
     *  refuses a reply too large for the IPC parcel (as every coin read here). */
    public void myNoticeCoins(Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        tokenBalance(MINIMA_TOKENID, balance -> {
            int cap = maxSafeCoinRows(MINIMA_TOKENID);
            if (balance.coins > cap) { err.accept(ERR_TOO_MANY_COINS + ": " + balance.coins + " MINIMA coins, safe limit " + cap); return; }
            cmd("coins relevant:true sendable:true tokenid:" + MINIMA_TOKENID + " coinage:" + CONFIRM_DEPTH + " checkmempool:true", r -> {
                Object resp = r.opt("response");
                if (!(resp instanceof org.json.JSONArray)) { err.accept("coins: invalid reply"); return; }
                ok.accept((org.json.JSONArray) resp);
            }, err);
        }, err);
    }

    /** One manual self-send, signed through the same gate as lock/split. */
    public void consolidateCoins(int maxCoins, PostCb cb) {
        if (maxCoins < 3 || maxCoins > 20) { cb.err("Consolidate requires 3–20 inputs"); return; }
        runSigned(consolidateCommand(activeToken, maxCoins), r -> cb.ok(txpowOf(r)), cb::err);
    }

    /** The node constructs the transaction without signing or posting it. */
    public void previewConsolidate(int maxCoins, Consumer<JSONObject> ok, Consumer<String> err) {
        if (maxCoins < 3 || maxCoins > 20) { err.accept("Consolidate requires 3–20 inputs"); return; }
        cmd(consolidateCommand(activeToken, maxCoins) + " dryrun:true", ok, err);
    }

    private static String consolidateCommand(String token, int maxCoins) {
        return "consolidate tokenid:" + token + " coinage:3 maxcoins:" + maxCoins + " maxsigs:5";
    }

    // ---- CLAIM: counterparty reveals the secret + pays the notify coin ----

    /** coin = the HTLC coin JSON (needs coinid, tokenid, amount, state[]). I am the receiver (state[4]). */
    public void claim(JSONObject coin, String hash, String secret, PostCb cb) {
        claim(coin,hash,secret,myAddress,null,cb);
    }
    void claim(JSONObject coin,String hash,String secret,String payoutAddress,java.util.function.BooleanSupplier authorized,PostCb cb) {
        if (!ready()) { cb.err("Minima wallet not ready"); return; }
        String id = txnId();
        List<String> seq = claimSeq(coin, hash, secret, payoutAddress, id, cb);
        if (seq == null) return;
        // Review of 0.2.73 (high): the post carries the secret in state port 100. A post whose answer is anything but a
        // definite refusal (or the authorization's own refusal, before dispatch) MAY have reached the network, so its
        // error is tagged "POSTED:" — the caller then treats the secret as possibly public (as splitExact's callers do).
        runSeq(seq, authorized, built -> cmd("txnpost id:" + id + " mine:true txndelete:true", authorized,
                posted -> cb.ok(txpowOf(posted)),
                e -> { deleteTxn(id); cb.err(NodeApi.ERR_COMMAND_CHANGED.equals(e) ? e : "POSTED:" + e); },
                e -> { deleteTxn(id); cb.err(e); }),
            e -> { deleteTxn(id); cb.err(e); });
    }

    /** What the FIRST claim that reveals my secret asks before it goes out (re-review of 0.2.73, findings 2, 3 and N1). */
    public interface RevealGuard {
        /** May the secret go out with the chain tip at {@code tip}, read {@code msSinceTip} ago inside the signing queue?
         *  Asked before every command of the claim; consults the swap's durable state each time. */
        boolean mayReveal(int tip, long msSinceTip);
        /** The post is about to be dispatched: record, durably and BEFORE it leaves, that it was tried. False when that
         *  record did not reach the disk: the post is then not dispatched (third review of 0.2.73, F3). */
        boolean revealing();
    }

    /** The FIRST claim of a lock whose secret I made (a retry, or any claim of a secret already public, uses the plain
     *  {@link #claim(JSONObject, String, String, PostCb)}: no guard of this kind in front of a recovery, third review of
     *  0.2.73, F1). The whole claim runs inside the SignGate: a fresh tip read, the build (each command asks {@code guard}
     *  at that tip), a SECOND fresh tip read right before the post, then the post, whose authorization asks {@code guard}
     *  once more and, on yes, records the attempt ({@link RevealGuard#revealing}) before dispatch; a failed record stops
     *  it. Every failure deletes the transaction before the gate frees. Errors as
     *  {@link #claim(JSONObject, String, String, String, java.util.function.BooleanSupplier, PostCb)}. */
    public void claim(JSONObject coin, String hash, String secret, RevealGuard guard, PostCb cb) {
        if (!ready()) { cb.err("Minima wallet not ready"); return; }
        String id = txnId();
        List<String> seq = claimSeq(coin, hash, secret, myAddress, id, cb);
        if (seq == null) return;
        final int[] tip = {0};
        final long[] tipAt = {0};
        final java.util.function.BooleanSupplier inWindow = () -> tip[0] > 0 && guard.mayReveal(tip[0], SwapEngine.monoClock.getAsLong() - tipAt[0]);
        final java.util.function.BooleanSupplier posting = () -> inWindow.getAsBoolean() && guard.revealing();
        com.eurobuddha.comms.SignGate.submit(gate -> {
            Consumer<String> failed = e -> { deleteTxn(id); gate.free(); cb.err(e); };
            Consumer<Runnable> readTip = then -> currentBlock(new BlockCb() {
                @Override public void ok(int block) { tip[0] = block; tipAt[0] = SwapEngine.monoClock.getAsLong(); then.run(); }
                @Override public void err(String m) { failed.accept("the chain tip could not be read (" + m + "). Nothing was posted."); }
            });
            readTip.accept(() -> runSeqAt(seq, 0, inWindow, built -> readTip.accept(() ->
                    cmd("txnpost id:" + id + " mine:true txndelete:true", posting,
                            posted -> { gate.free(); cb.ok(txpowOf(posted)); },
                            e -> { deleteTxn(id); gate.free(); cb.err(NodeApi.ERR_COMMAND_CHANGED.equals(e) ? e : "POSTED:" + e); },
                            e -> { deleteTxn(id); gate.free(); cb.err(e); })),
                    failed, null));
        });
    }

    /** The claim's commands up to and including its validation (no post), or null once {@code cb} was told why not. */
    private List<String> claimSeq(JSONObject coin, String hash, String secret, String payoutAddress, String id, PostCb cb) {
        String coinid = coin.optString("coinid", "");
        if (coinid.isEmpty()) { cb.err("claim: coin has no coinid"); return null; }   // fail safe — never build a spend with an empty input
        String tokenid = coin.optString("tokenid", "0x00");
        String amount = MinimaHtlc.coinAmount(coin);
        String owner = stateAt(coin, 0);
        String receiver = stateAt(coin, 4);
        // MA-19: coinid/tokenid/owner/receiver come from a coin at the anyone-can-write shared HTLC address, and
        // secret is harvested from the anyone-can-write NOTIFY sink — reject non-hex/non-decimal before any command.
        if (!isHex(coinid))                    { cb.err("claim: non-hex coinid"); return null; }
        if (!isHex(tokenid))                   { cb.err("claim: non-hex tokenid"); return null; }
        if (!isHex(owner) || !isHex(receiver)) { cb.err("claim: non-hex coin state key"); return null; }
        if (!isHex(secret) || !isHex(hash))    { cb.err("claim: non-hex secret/hash"); return null; }
        if (!isDecimal(amount))                { cb.err("claim: non-decimal coin amount"); return null; }
        String change = subtract(amount, "0.0001");

        List<String> seq = new ArrayList<>();
        seq.add("txncreate id:" + id);
        seq.add("txninput id:" + id + " coinid:" + coinid);
        // notify coin MUST be output 0 (the script's VERIFYOUT(@INPUT 0xFFEEDD9999 ...))
        seq.add("txnoutput id:" + id + " tokenid:" + tokenid + " amount:0.0001 address:" + NOTIFY);
        // skip the change output for a dust-only lock (amount == 0.0001 → change == 0). storestate:false: only output 0 (the
        // notify) must keep the state (VERIFYOUT ... TRUE); the coin paid to me must be a PLAIN wallet coin, or a wallet that
        // spends only stateless coins (PandaPools, PandaDEX) cannot use what this swap delivered (owner, 4 Nov 2026).
        if (positive(change)) seq.add("txnoutput id:" + id + " tokenid:" + tokenid + " amount:" + change + " address:" + payoutAddress + " storestate:false");
        seq.add("txnstate id:" + id + " port:100 value:" + secret);
        seq.add("txnstate id:" + id + " port:101 value:" + hash);
        seq.add("txnstate id:" + id + " port:102 value:[" + owner + "]");
        seq.add("txnstate id:" + id + " port:103 value:[" + receiver + "]");
        // sign with the coin's receiver key (the counterparty the script requires) — one of my 64 defaults.
        seq.add("txnsign id:" + id + " publickey:" + receiver);
        addValidation(seq, id);
        return seq;
    }

    // ---- REFUND: owner reclaims after the timelock ----

    public void refund(JSONObject coin, PostCb cb) { refund(coin,myAddress,null,cb); }
    void refund(JSONObject coin,String address,java.util.function.BooleanSupplier active,PostCb cb) {
        if (!ready()) { cb.err("Minima wallet not ready"); return; }
        String coinid = coin.optString("coinid", "");
        if (coinid.isEmpty()) { cb.err("refund: coin has no coinid"); return; }   // fail safe — never build a spend with an empty input
        String tokenid = coin.optString("tokenid", "0x00");
        String amount = MinimaHtlc.coinAmount(coin);
        String owner = stateAt(coin, 0);                    // the script's refund signer = state[0]
        // MA-19: coinid/tokenid/owner/amount come from a coin at the anyone-can-write shared HTLC address —
        // reject non-hex/non-decimal before building the refund command (owner is interpolated into txnsign).
        if (!isHex(coinid))     { cb.err("refund: non-hex coinid"); return; }
        if (!isHex(tokenid))    { cb.err("refund: non-hex tokenid"); return; }
        if (!isHex(owner))      { cb.err("refund: non-hex owner key"); return; }
        if (!isDecimal(amount)) { cb.err("refund: non-decimal coin amount"); return; }
        String id = txnId();

        List<String> seq = new ArrayList<>();
        seq.add("txncreate id:" + id);
        seq.add("txninput id:" + id + " coinid:" + coinid);
        seq.add("txnoutput id:" + id + " tokenid:" + tokenid + " amount:" + amount + " address:" + address + " storestate:false");   // a plain wallet coin back
        // sign with the coin's owner key (SIGNEDBY(owner)) — one of my 64 defaults, whichever locked it.
        seq.add("txnsign id:" + id + " publickey:" + owner);
        addValidation(seq, id);
        seq.add("txnpost id:" + id + " mine:true txndelete:true");
        runSeq(seq, active, last -> cb.ok(txpowOf(last)), e -> { deleteTxn(id); cb.err(e); });
    }

    /**
     * EVERY currently-open lock at the shared HTLC address, network-wide (the market data feed). The address is
     * shared/unowned, so {@code relevant:false} returns 0 until tracked — coinnotify-add it first (idempotent),
     * then query BARE with simplestate. Bounded by {@code depth} (a heavy reply on a busy shared address can
     * crash the node over the IPC). Includes the upstream miniSwap dapp's locks (same contract).
     */
    public void scanAllHtlcCoins(int coinageMin, int depth, Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        notifyAll(() -> doScanAllHtlc(coinageMin, depth, ok, err));
    }

    private void doScanAllHtlc(int coinageMin, int depth, Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        acrossAddresses(a -> "coins coinage:" + coinageMin + " tokenid:" + activeToken + " depth:" + depth + " address:" + a, false, ok, err);
    }

    /** Find HTLC coin(s) carrying a specific hashlock (state[5]==hash) via the reliable coinnotify-add +
     *  state-filter path. Discovers a counterparty's mxUSDT leg — which we only RECEIVE (state[4]), so the
     *  node's one-shot relevant:true set can miss it (the second-leg-of-a-sweep bug) — and confirms our own
     *  lock. The server-side state: filter returns only our coin(s), so it stays cheap at any global volume. */
    public void scanHtlcByHash(String hash, int coinageMin, int depth, Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        scanHtlcByState(hash, coinageMin, depth, ok, err);
    }

    /** Per-hash scan for the REFUND sweep: same filter, but asks the node to fall through into the MegaMMR once
     *  the TxPoW tree runs out. `coins` accepts megammr and downgrades it itself — coins.java does
     *  {@code checkmegammr = GeneralParams.IS_MEGAMMR} — so a node not run with -megammr silently ignores it and
     *  this behaves exactly like scanHtlcByHash. On a MegaMMR node a coin I locked is findable at ANY age, which
     *  is the only way to refund a lock older than the ~1024-block tree. */
    public void scanHtlcByHashDeep(String hash, int coinageMin, int depth, Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        notifyAll(() -> doScanHtlcByState(hash, coinageMin, depth, true, ok, err));
    }

    /** All open HTLC coins carrying MY key (owner state[0] for coins I locked, or receiver state[4] for coins
     *  locked to me) — the bounded, relevance-independent replacement for the old relevant:true scan. The
     *  server-side state: filter keeps the reply small even though the HTLC address is a global shared sink. */
    public void scanMyHtlcByKey(String myPubkey, int coinageMin, int depth, Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        scanHtlcByState(myPubkey, coinageMin, depth, ok, err);
    }

    private void scanHtlcByState(String value, int coinageMin, int depth, Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        notifyAll(() -> doScanHtlcByState(value, coinageMin, depth, false, ok, err));
    }

    private void doScanHtlcByState(String value, int coinageMin, int depth, boolean megammr, Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        if (!isHex(value)) { err.accept("scan: non-hex state value"); return; }   // MA-19: value is interpolated into the coins command
        // SETTLEMENT scan: NO tokenid filter. The state: value (a unique hashlock, or my pubkey) already scopes the
        // reply, so this stays cheap; and dropping the token filter is what lets a claim/refund find an in-flight
        // swap's coin in EITHER currency after the user switched the active currency. claim()/refund() read the
        // coin's own tokenid, so both mxUSDT and native-MINIMA legs settle correctly.
        acrossAddresses(a -> "coins coinage:" + coinageMin + " state:" + normKey(value)
          + " address:" + a + " depth:" + depth + (megammr ? " megammr:true" : ""), false, ok, err);
    }

    // (removed scanMyHtlcCoins: relevant:true reads the node's one-shot block-time relevance set, which is
    //  unreliable for a coin I only RECEIVE — it missed the 2nd+ legs of a sweep. All callers now use the
    //  coinnotify-add + state-filter scans above: scanHtlcByHash (per hash) and scanAllHtlcCoins (bare).)

    /**
     * Scan the notify address for revealed-secret coins (the 0.0001 coins a claim forces to {@link #NOTIFY}).
     * The ERC20→mxUSDT responder reads the secret here. Bounded by {@code depth} — the address is global,
     * so we never query it unbounded; the caller filters by the hashlocks it actually cares about.
     */
    /**
     * Find the revealed-secret notify coin for ONE hashlock. The notify address is a SHARED, global sink —
     * EVERY bridge claim on the network drops a dust coin here forever — so we must (a) {@code coinnotify}-add
     * it (else a shared address returns 0 coins until tracked) and (b) filter by {@code state:<hash>} so the
     * node returns only OUR coin (the claim writes the hashlock to state[101]), not the whole address. Without
     * the state filter a busy mainnet could return a multi-MB reply and crash Minima Core over the IPC.
     */
    public void scanNotifySecret(String hash, int depth, Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        cmd("coinnotify action:add address:" + NOTIFY, r -> doScanNotify(hash, depth, ok, err), e -> doScanNotify(hash, depth, ok, err));
    }

    private void doScanNotify(String hash, int depth, Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        if (!isHex(hash)) { err.accept("scan: non-hex hash"); return; }   // MA-19: hash is interpolated into the coins command
        // The node stores state hex UPPER-CASE ("0x259C…") and matches `state:` case-sensitively (a .contains).
        // normKey → UPPER-CASE, no 0x — a guaranteed substring of the stored value regardless of the caller's
        // case (SwapDb keys are lower-case). Passing the raw lower-case hash here would match NOTHING and
        // re-strand the maker's USDT — the exact bug coinnotify-add fixed.
        cmd("coins depth:" + depth + " state:" + normKey(hash) + " address:" + NOTIFY, r -> {  // SETTLEMENT: no token filter (hash is unique across currencies)
            Object resp = r.opt("response");
            ok.accept(resp instanceof org.json.JSONArray ? (org.json.JSONArray) resp : new org.json.JSONArray());
        }, err);
    }

    /** {@code coinnotify} every HTLC address (a shared address returns 0 coins until tracked), then run {@code next}.
     *  A failed add is not fatal, as before: the scan still runs. */
    private void notifyAll(Runnable next) { notifyFrom(0, next); }
    private void notifyFrom(int i, Runnable next) {
        if (i >= HTLC_ADDRESSES.length) { next.run(); return; }
        cmd("coinnotify action:add address:" + HTLC_ADDRESSES[i], r -> notifyFrom(i + 1, next), e -> notifyFrom(i + 1, next));
    }

    /** Run one {@code coins} query per HTLC address and return the rows of all of them. {@code strict}: a non-list reply
     *  is an error (never "none"); otherwise it counts as empty, as the single-address scans always did. */
    static void acrossAddresses(java.util.function.Function<String, String> query, boolean strict,
                                java.util.function.BiConsumer<String, Consumer<org.json.JSONArray>> runOne,
                                Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        final org.json.JSONArray all = new org.json.JSONArray();
        step(0, query, runOne, all, ok, err);
    }
    private static void step(int i, java.util.function.Function<String, String> query,
                             java.util.function.BiConsumer<String, Consumer<org.json.JSONArray>> runOne,
                             org.json.JSONArray all, Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        if (i >= HTLC_ADDRESSES.length) { ok.accept(all); return; }
        runOne.accept(query.apply(HTLC_ADDRESSES[i]), rows -> {
            for (int k = 0; k < rows.length(); k++) all.put(rows.opt(k));
            step(i + 1, query, runOne, all, ok, err);
        });
    }
    private void acrossAddresses(java.util.function.Function<String, String> query, boolean strict,
                                 Consumer<org.json.JSONArray> ok, Consumer<String> err) {
        final boolean[] failed = {false};
        acrossAddresses(query, strict, (command, rows) -> cmd(command, r -> {
            if (failed[0]) return;
            Object resp = r.opt("response");
            if (resp instanceof org.json.JSONArray) rows.accept((org.json.JSONArray) resp);
            else if (strict) { failed[0] = true; err.accept("coins: no coin list"); }
            else rows.accept(new org.json.JSONArray());
        }, e -> { if (!failed[0]) { failed[0] = true; err.accept(e); } }), ok, err);
    }

    // ---- command plumbing ----

    private void cmd(String command, Consumer<JSONObject> ok, Consumer<String> err) {
        cmd(command, null, ok, err);
    }
    private void cmd(String command, java.util.function.BooleanSupplier authorized,
                     Consumer<JSONObject> ok, Consumer<String> err) {
        cmd(command, authorized, ok, err, null);
    }
    /** {@code refused} (nullable) takes a status:false reply that {@link #definiteRefusal} proves unposted; without it,
     *  or for any other failure, {@code err} — as before. */
    private void cmd(String command, java.util.function.BooleanSupplier authorized,
                     Consumer<JSONObject> ok, Consumer<String> err, Consumer<String> refused) {
        NodeApi.Cb callback = new NodeApi.Cb() {
            @Override public void onResult(JSONObject j) {
                if (!j.optBoolean("status", true)) {
                    String words = shortCmd(command) + ": " + j.optString("error", j.optString("message", "command failed"));
                    if (refused != null && definiteRefusal(j)) refused.accept(words); else err.accept(words);
                    return;
                }
                ok.accept(j);
            }
            @Override public void onError(String m) { err.accept(m); }
        };
        if (authorized == null) node.cmd(command, callback);
        else node.cmd(command, authorized, callback);
    }

    /**
     * Run a command sequence behind the {@link com.eurobuddha.comms.SignGate}, so this app never has two
     * signing sequences in flight at once.
     *
     * Every sequence routed through here ends in a txnsign. Signing one key concurrently makes the node
     * issue the SAME one-time leaf for two different transactions, which leaks that leaf's private key —
     * confirmed on a live node, 7 of 64 keys. AtomiX is especially exposed: MainActivity and SwapService
     * each build their own engine and MinimaHtlc, and the swap identity is deliberately pinned to a
     * single key so the maker's published key stays constant.
     */
    private void runSeq(List<String> cmds, Consumer<JSONObject> finalOk, Consumer<String> err) {
        runSeq(cmds, null, finalOk, err);
    }
    private void runSeq(List<String> cmds, java.util.function.BooleanSupplier authorized,
                        Consumer<JSONObject> finalOk, Consumer<String> err) {
        runSeq(cmds, authorized, finalOk, err, null);
    }
    /** {@code refused} (nullable) applies to the LAST command only — see {@link #cmd}. */
    private void runSeq(List<String> cmds, java.util.function.BooleanSupplier authorized,
                        Consumer<JSONObject> finalOk, Consumer<String> err, Consumer<String> refused) {
        com.eurobuddha.comms.SignGate.submit(gate -> runSeqAt(cmds, 0, authorized,
                r -> { gate.free(); finalOk.accept(r); },
                e -> { gate.free(); err.accept(e); },
                refused == null ? null : e -> { gate.free(); refused.accept(e); }));
    }

    /** A single node command that SIGNS on the node ({@code send} or {@code consolidate}) — gated through {@link
     *  com.eurobuddha.comms.SignGate} exactly like a multi-step txnsign sequence, so a lock/split can never
     *  sign a one-time key leaf concurrently with an autonomous claim/refund (M1). */
    void signSharedPoolRow(String id, String pubkey, java.util.function.BooleanSupplier authorized, PostCb callback) {
        if (!id.matches("shared_[0-9a-f]{32}") || !pubkey.matches("0x[0-9a-fA-F]{64}")) {
            callback.err("Invalid shared-pool signing request.");
            return;
        }
        runSeq(java.util.Collections.singletonList("txnsign id:" + id + " publickey:" + pubkey),
                authorized, result -> callback.ok(id), callback::err);
    }

    private void runSigned(String sendCmd, Consumer<JSONObject> ok, Consumer<String> err) {
        runSeq(java.util.Collections.singletonList(sendCmd), ok, err);
    }
    private void runSeqAt(List<String> cmds, int i, java.util.function.BooleanSupplier authorized,
                          Consumer<JSONObject> finalOk, Consumer<String> err, Consumer<String> refused) {
        boolean last = i == cmds.size() - 1;
        cmd(cmds.get(i), authorized, resp -> {
            if (cmds.get(i).startsWith("txncheck ")) {
                String invalid = transactionCheckFailure(resp);
                if (invalid != null) { err.accept(invalid); return; }
            }
            if (last) finalOk.accept(resp);
            else runSeqAt(cmds, i + 1, authorized, finalOk, err, refused);
        }, err, last ? refused : null);
    }

    /** Small read-only receipt lookup. A locally mined TxPoW is not necessarily on-chain. */
    public void confirmationDepth(String txpowid, Consumer<Integer> ok, Consumer<String> err) {
        if (txpowid == null || !txpowid.matches("(?i)0x[0-9a-f]{64}")) { err.accept("Invalid TxPoW identifier"); return; }
        cmd("txpow onchain:" + txpowid, reply -> ok.accept(confirmedDepth(reply)), err);
    }

    /** Reuses NFT TransactionEvidence.inclusion's shape and height-consistency checks.
     * Returns observed depth; the swap controller retains its existing settlement threshold. */
    static int confirmedDepth(JSONObject reply) {
        JSONObject r = reply == null ? null : reply.optJSONObject("response");
        if (reply == null || !Boolean.TRUE.equals(reply.opt("status"))
                || r == null || !Boolean.TRUE.equals(r.opt("found"))) return -1;
        try {
            Object raw = r.opt("blockid");
            if (!(raw instanceof String) || !((String) raw).matches("(?i)0x[0-9a-f]{64}")) return -1;
            if (new java.math.BigInteger(((String) raw).substring(2), 16).signum() == 0) return -1;
            java.math.BigInteger block = whole(r, "block"), tip = whole(r, "tip"), depth = whole(r, "confirmations");
            if (block.signum() <= 0 || !tip.subtract(block).equals(depth)) return -1;
            return new java.math.BigDecimal(depth).intValueExact();
        } catch (Exception invalid) { return -1; }
    }
    private static java.math.BigInteger whole(JSONObject object, String key) {
        Object raw = object.opt(key);
        if (!(raw instanceof String) || !((String) raw).matches("[0-9]{1,30}"))
            throw new IllegalArgumentException("Incomplete chain evidence");
        return new java.math.BigInteger((String) raw);
    }

    private static void addValidation(List<String> seq, String id) {
        // Core appends proofs: txnpost must NOT use auto:true after txnbasics.
        seq.add("txnbasics id:" + id);
        seq.add("txncheck id:" + id);
    }

    /** Reused from PandaPools TxPost.checkFailure: command success alone is not transaction validity. */
    static String transactionCheckFailure(JSONObject reply) {
        JSONObject r = reply == null ? null : reply.optJSONObject("response");
        JSONObject valid = r == null ? null : r.optJSONObject("valid");
        if (!checkFlag(reply, "status")) return "The node could not check the transaction. Nothing was posted.";
        if (!checkFlag(valid, "mmrproofs")) return "An input coin was already spent or its proof is invalid. Nothing was posted.";
        if (!checkFlag(r, "validamounts")) return "The transaction amounts do not balance. Nothing was posted.";
        if (!checkFlag(valid, "scripts")) return "The contract rejects this transaction. Nothing was posted.";
        if (!checkFlag(valid, "basic") || !checkFlag(r, "allsignaturesvalid") || !checkFlag(r, "validtransaction"))
            return "The node did not validate the complete transaction and signatures. Nothing was posted.";
        return null;
    }

    private static boolean checkFlag(JSONObject o, String key) {
        Object v = o == null ? null : o.opt(key);
        if (v instanceof Boolean) return (Boolean) v;
        if (v instanceof Number) {
            try { return new java.math.BigDecimal(v.toString()).compareTo(java.math.BigDecimal.ONE) == 0; }
            catch (NumberFormatException e) { return false; }
        }
        if (v instanceof String) return "1".equals(((String) v).trim()) || "true".equalsIgnoreCase(((String) v).trim());
        return false;
    }

    private void deleteTxn(String id) { node.cmd("txndelete id:" + id, new NodeApi.Cb() {
        @Override public void onResult(JSONObject j) {} @Override public void onError(String m) {} }); }

    /** SECURITY (review 7 Nov, 0.2.9): can the HTLC script run at all on this lock? Its prelude reads ports 0-6 and does
     *  {@code IF SIGNEDBY(owner) AND (@BLOCK GT timelock)} on EVERY path; KISS does not short-circuit AND, aborts on an
     *  absent port, SIGNEDBY throws on a non-HEX key and GT throws on a non-NUMBER timelock. A counterparty can lock with
     *  owner "5", "[0x..]" or timelock "0x1E8480" (plain send state:{..}): the lock then can be neither claimed nor
     *  refunded, and a maker that answered it with USDT loses the USDT once the taker withdraws (proven with runscript).
     *  KISS types a value from its text, so these checks on the text are exactly what the script will see. */
    static boolean lockSpendable(JSONObject coin) {
        for (int p = 0; p <= 6; p++) if (stateAt(coin, p).isEmpty()) return false;
        return stateAt(coin, 0).matches("0x[0-9A-Fa-f]+") && stateAt(coin, 3).matches("[0-9]+")
            && stateAt(coin, 4).matches("0x[0-9A-Fa-f]+") && stateAt(coin, 5).matches("0x[0-9A-Fa-f]{64}");
    }

    /** Read a coin state port. State may be a simplestate object {"4":…} or an array [{port,data}].
     *  SECURITY (review 7 Nov, 0.2.8): every fund-deciding scan asks for the ARRAY and this returns the FIRST entry for
     *  the port — the one KISS reads (Contract.getPrevState). A transaction can carry two entries for one port (txnimport
     *  keeps both; proven on a -test chain), and simplestate's JSON object keeps the LAST, so a lock could show this app
     *  a safe timelock or key while its script enforces another. */
    static String stateAt(JSONObject coin, int port) {
        Object st = coin.opt("state");
        if (st instanceof JSONObject) {
            return ((JSONObject) st).optString(String.valueOf(port), "");
        }
        if (st instanceof org.json.JSONArray) {
            org.json.JSONArray a = (org.json.JSONArray) st;
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null && o.optInt("port", -1) == port) return o.optString("data", "");
            }
        }
        return "";
    }

    private static String txpowOf(JSONObject postResp) {
        JSONObject resp = postResp.optJSONObject("response");
        return resp == null ? "" : resp.optString("txpowid", "");
    }

    /** package-private (not private) so the swap-package unit tests can assert the change arithmetic directly —
     *  it computes the change output on every claim/refund, so a bug here silently burns funds. */
    static String subtract(String a, String b) {
        try { return new java.math.BigDecimal(a).subtract(new java.math.BigDecimal(b)).stripTrailingZeros().toPlainString(); }
        catch (Exception e) { return a; }
    }

    /** Quantize a Minima-leg (mxUSDT) lock amount DOWN to the 6dp trade grain. mxUSDT is 8dp but the ERC20 USDT
     *  counter-leg is 6dp, so 6dp is the 1:1 grain; this is the last-line guard that a >6dp amount from any caller
     *  (an odd-precision peer order, a hand-typed amount) can never reach the node as a sub-grain send it rejects. */
    public static String grain(String amt) {
        try { return new java.math.BigDecimal(amt.trim()).setScale(6, java.math.RoundingMode.DOWN).stripTrailingZeros().toPlainString(); }
        catch (Exception e) { return amt; }
    }

    /** The traded VALUE of a coin. mxUSDT is a COLOURED token: a coin's `amount` field is the tiny underlying
     *  coloured-Minima (~1e-37 at this token's scale), while the real token value is `tokenamount`. For native
     *  0x00 there is no `tokenamount` and `amount` IS the value. ALWAYS read a traded coin's amount through here —
     *  reading `amount` directly on an mxUSDT coin gives ~1e-37, which breaks coin selection / change / claim /
     *  refund (fund loss). (`send`/`txnoutput amount:` conversely take the TOKEN amount, so those stay as-is.) */
    public static String coinAmount(JSONObject coin) {
        if (coin == null) return "0";
        String ta = coin.optString("tokenamount", "");
        if (!ta.isEmpty()) return ta;
        String a = coin.optString("amount", "");   // native 0x00 fallback (no tokenamount → amount IS the value)
        return a.isEmpty() ? "0" : a;
    }

    /** package-private (not private) so unit tests can assert it directly — it decides whether a change/dust
     *  output is emitted at all, so its boundary (exactly-zero change → no output) is fund-relevant. */
    static boolean positive(String a) {
        try { return new java.math.BigDecimal(a).signum() > 0; } catch (Exception e) { return false; }
    }

    private static String txnId() { return "swap_" + Long.toHexString(System.nanoTime()); }
    private static String shortCmd(String c) { int sp = c.indexOf(' '); return sp < 0 ? c : c.substring(0, sp); }
}
