// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/main/java/com/eurobuddha/atomix/eth/EthTx.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.eth;

import org.json.JSONArray;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.RawTransaction;
import org.web3j.crypto.TransactionEncoder;
import org.web3j.utils.Numeric;

import java.math.BigInteger;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Signs + sends a legacy (EIP-155) Ethereum transaction via our JSON-RPC client. We use legacy
 * gasPrice transactions (accepted on Ethereum mainnet) so we need no Infura gas API / key.
 * Blocking — call off the main thread.
 */
public final class EthTx {

    private static final BigInteger FALLBACK_GAS_PRICE = BigInteger.valueOf(1_000_000_000L); // 1 gwei (only used when eth_gasPrice returns ≤0)

    /** The refusal {@link #requireAuthorized} throws: the operation was superseded before anything was sent. */
    public static final String SESSION_CHANGED = "Wallet session changed. Review again.";
    /** Matches NodeApi's fail-closed BooleanSupplier contract. No signed transaction is sent on refusal. */
    public static void requireAuthorized(java.util.function.BooleanSupplier authorized) {
        boolean allowed;
        try { allowed = authorized != null && authorized.getAsBoolean(); }
        catch (RuntimeException failure) { allowed = false; }
        if (!allowed) throw new IllegalStateException(SESSION_CHANGED);
    }

    // Reuse ETH Wallet's hard fee caps (1500 gwei / 1M gas), checked before signing.
    public static final BigInteger MAX_GAS_PRICE = BigInteger.valueOf(1_500_000_000_000L);
    public static final BigInteger MAX_GAS_LIMIT = BigInteger.valueOf(1_000_000);
    public static void requireFees(BigInteger gasPrice, BigInteger gasLimit) {
        if (gasPrice == null || gasPrice.signum() <= 0 || gasPrice.compareTo(MAX_GAS_PRICE) > 0
                || gasLimit == null || gasLimit.signum() <= 0 || gasLimit.compareTo(MAX_GAS_LIMIT) > 0)
            throw new IllegalArgumentException("Ethereum fee is outside the safe range. Review your RPC endpoint.");
    }

    /** LIVE TEST HOOK (owner, 9 Nov: prove the stuck-lock cancel on a device). While this file exists - the host sets it to a
     *  file in its OWN app folder, creatable only over USB/adb - every new HTLC lock is sent at a tenth of the base fee, so it
     *  sits unmined past its deadline, and SwapEngine does not re-price it, so the cancel is what runs. Absent: no effect. */
    public static volatile java.io.File stuckLockSwitch;
    public static boolean stuckLockTest() { java.io.File f = stuckLockSwitch; return f != null && f.exists(); }

    /** Compatibility entry point. Connection changes cannot erase outstanding transactions. */
    public static void resetAll() { /* Durable nonce ownership survives endpoint and account changes. */ }

    public static String send(EthRpc rpc, Credentials creds, long chainId,
                              String to, String data, BigInteger value, BigInteger gasLimit) throws Exception {
        return send(rpc, creds, chainId, to, data, value, gasLimit, () -> true);
    }

    /** The existing nonce lock and fee calculation are unchanged; only unstarted writes can be cancelled. */
    public static String send(EthRpc rpc, Credentials creds, long chainId,
                              String to, String data, BigInteger value, BigInteger gasLimit,
                              java.util.function.BooleanSupplier authorized) throws Exception {
        return sendOperation(rpc,creds,chainId,to,data,value,gasLimit,authorized,"pending");
    }

    public static String sendOperation(EthRpc rpc,Credentials creds,long chainId,String to,String data,
                                       BigInteger value,BigInteger gasLimit,java.util.function.BooleanSupplier authorized,String operation) throws Exception {
        requireAuthorized(authorized);
        BigInteger rawGp = EthRpc.hexToBig(rpc.callStr("eth_gasPrice", new JSONArray()));
        if (rawGp.signum() <= 0) rawGp = FALLBACK_GAS_PRICE;
        BigInteger gasPrice = EthSend.effectiveGasPriceWei(rawGp, rpc.baseFeePerGasOrZero());
        if (operation != null && operation.startsWith("lock:") && stuckLockTest()) {
            BigInteger base = rpc.baseFeePerGasOrZero();
            gasPrice = (base.signum() > 0 ? base : gasPrice).divide(BigInteger.TEN).max(BigInteger.ONE);
        }
        requireFees(gasPrice,gasLimit);
        return submit(rpc,creds,chainId,to,data,value,gasLimit,gasPrice,authorized,operation);
    }

    /** Re-sign a still-unmined saved operation at TODAY's broadcast price (the same rule as a new send). Null when it has
     *  settled or the price has not risen 10%. The replacement carries the saved bytes, so it adds no new liability. */
    public static String repriceOperation(EthRpc rpc,Credentials creds,long chainId,String operation,BigInteger gasLimit) throws Exception {
        BigInteger rawGp = EthRpc.hexToBig(rpc.callStr("eth_gasPrice", new JSONArray()));
        if (rawGp.signum() <= 0) rawGp = FALLBACK_GAS_PRICE;
        BigInteger gasPrice = EthSend.effectiveGasPriceWei(rawGp, rpc.baseFeePerGasOrZero());
        requireFees(gasPrice,gasLimit);
        return com.eurobuddha.minimaapi.ethereum.EthereumTransactions.shared().reprice(rpcFor(rpc),creds,chainId,operation,gasPrice,()->{});
    }

    /** Cancel a still-unmined saved operation: a 0-value self-transfer at its nonce, at today's broadcast price (raised to
     *  the 110% replacement floor by the journal). Null when it already settled. */
    public static String cancelOperation(EthRpc rpc,Credentials creds,long chainId,String operation) throws Exception {
        BigInteger rawGp = EthRpc.hexToBig(rpc.callStr("eth_gasPrice", new JSONArray()));
        if (rawGp.signum() <= 0) rawGp = FALLBACK_GAS_PRICE;
        BigInteger gasPrice = EthSend.effectiveGasPriceWei(rawGp, rpc.baseFeePerGasOrZero());
        requireFees(gasPrice,BigInteger.valueOf(21000));
        return com.eurobuddha.minimaapi.ethereum.EthereumTransactions.shared().cancel(rpcFor(rpc),creds,chainId,operation,gasPrice,()->{});
    }

    /** Every attempt's phase of the operation, oldest first ({@link com.eurobuddha.minimaapi.ethereum.EthereumTransactions#phases}). */
    public static java.util.List<String> journalPhases(long chainId, String owner, String operation) throws Exception {
        return com.eurobuddha.minimaapi.ethereum.EthereumTransactions.shared().phases(chainId, owner, operation);
    }
    /** The latest attempt's phase ({@link com.eurobuddha.minimaapi.ethereum.EthereumTransactions#phase}). */
    public static String journalPhase(long chainId, String owner, String operation) throws Exception {
        return com.eurobuddha.minimaapi.ethereum.EthereumTransactions.shared().phase(chainId, owner, operation);
    }
    /** {@link com.eurobuddha.minimaapi.ethereum.EthereumTransactions#published}: an RPC accepted an attempt of the operation,
     *  or the mempool or the chain shows one now. Read-only. */
    public static boolean journalPublished(EthRpc rpc, long chainId, String owner, String operation) throws Exception {
        return com.eurobuddha.minimaapi.ethereum.EthereumTransactions.shared().published(rpcFor(rpc), chainId, owner, operation);
    }
    /** The operation's latest attempt is signed and not yet settled (POSTING or ACCEPTED): a retry replays exactly it. */
    public static boolean pendingInJournal(long chainId, String owner, String operation) {
        try { String p = journalPhase(chainId, owner, operation); return "POSTING".equals(p) || "ACCEPTED".equals(p); }
        catch (Exception unreadable) { return false; }
    }

    /** Same explicit-price boundary used by ETH Wallet. Never recompute a reviewed fee. */
    public static String send(EthRpc rpc, Credentials creds, long chainId,
                              String to, String data, BigInteger value, BigInteger gasLimit, BigInteger gasPrice,
                              java.util.function.BooleanSupplier authorized) throws Exception {
        requireAuthorized(authorized);
        requireFees(gasPrice, gasLimit);
        return submit(rpc,creds,chainId,to,data,value,gasLimit,gasPrice,authorized,null);
    }

    public static String sendCapped(EthRpc rpc,Credentials creds,long chainId,String to,String data,BigInteger value,
                                    BigInteger gas,BigInteger cap,BigInteger tip,String operation,
                                    java.util.function.BooleanSupplier authorized) throws Exception {
        requireAuthorized(authorized);
        requireFees(cap,gas);
        return com.eurobuddha.minimaapi.ethereum.EthereumTransactions.shared().sendCapped(
                rpcFor(rpc),creds,chainId,to,data,value,gas,cap,tip,operation,()->requireAuthorized(authorized));
    }

    private static String submit(EthRpc rpc,Credentials creds,long chainId,String to,String data,BigInteger value,
                                 BigInteger gas,BigInteger price,java.util.function.BooleanSupplier authorized,String operation) throws Exception {
        requireAuthorized(authorized);
        return com.eurobuddha.minimaapi.ethereum.EthereumTransactions.shared().send(
                rpcFor(rpc),creds,chainId,to,data,value,gas,price,operation,()->requireAuthorized(authorized));
    }
    private static com.eurobuddha.minimaapi.ethereum.EthereumTransactions.Rpc rpcFor(EthRpc rpc) {
        return new com.eurobuddha.minimaapi.ethereum.EthereumTransactions.Rpc() {
            public BigInteger chain() throws Exception { return EthRpc.transactionCount(rpc.call("eth_chainId",new JSONArray())); }
            public BigInteger pending(String address) throws Exception { return rpc.getTransactionCount(address); }
            public String broadcast(String raw) throws Exception { return rpc.sendRawTransaction(raw); }
            public org.json.JSONObject receipt(String hash) throws Exception { return object(rpc.call("eth_getTransactionReceipt",new JSONArray().put(hash))); }
            public org.json.JSONObject transaction(String hash) throws Exception { return object(rpc.call("eth_getTransactionByHash",new JSONArray().put(hash))); }
        };
    }
    private static org.json.JSONObject object(Object value) throws java.io.IOException {
        if(value==null||value==org.json.JSONObject.NULL)return null;
        if(!(value instanceof org.json.JSONObject))throw new java.io.IOException("Invalid Ethereum transaction lookup");
        return(org.json.JSONObject)value;
    }
}
