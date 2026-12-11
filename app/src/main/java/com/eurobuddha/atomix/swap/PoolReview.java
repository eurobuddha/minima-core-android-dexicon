// VENDORED VERBATIM from apks/atomix 0.2.75 app/src/main/java/com/eurobuddha/atomix/swap/PoolReview.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import org.json.JSONObject;
import com.eurobuddha.atomix.eth.EthHtlc;

/** Exact payable quote and the initiating wallet's ETH budget for an online PandaPools listing. */
public final class PoolReview {
    private static final BigDecimal NOTICE = new BigDecimal("0.0001");
    public final BigDecimal receive, price, fee, nativeLock;
    public final BigInteger usdtAtoms;
    /** The curve quote this review was built from (reserves after the swap, effective price). */
    final PoolCurve.Quote curve;

    public static final class Snapshot {
        public final BigDecimal minima, usdt;
        /** The provider's per-swap limit on the USDT side of one swap, or null when it set none. */
        public final BigDecimal cap;
        public final String genesis, chain, token, vault, creationTx;
        public final long revision;
        private Snapshot(JSONObject json) throws Exception {
            Object version = json.get("version"), rev = json.get("revision");
            if (!(version instanceof Number) || !"1".equals(version.toString()) || !(rev instanceof Number)
                    || !rev.toString().matches("[0-9]{1,16}")) throw new IllegalArgumentException("Invalid pool revision");
            revision = Long.parseLong(rev.toString());
            if (revision > 9007199254740991L) throw new IllegalArgumentException("Invalid pool revision");
            minima = amount(text(json, "m"), 44);
            usdt = amount(text(json, "u"), 6);
            genesis = text(json, "nativeGenesis"); chain = text(json, "chainId");
            token = text(json, "token"); vault = text(json, "vault");
            creationTx = json.has("creationTx") ? text(json, "creationTx") : null;
            if (creationTx != null && !creationTx.matches("0x[0-9a-fA-F]{64}"))
                throw new IllegalArgumentException("Invalid pool deployment transaction");
            // Same checks as pool-snapshot.cjs reserveSnapshot: an optional cap, and owner signatures that must be well formed.
            cap = json.has("cap") ? amount(text(json, "cap"), 6) : null;
            if (json.has("marketCert")) {
                JSONObject cert = json.optJSONObject("marketCert");
                Object nativeSig = cert == null ? null : cert.opt("native"), ethSig = cert == null ? null : cert.opt("eth");
                if (!(nativeSig instanceof String) || ((String) nativeSig).length() > 45000
                        || ((String) nativeSig).length() % 2 != 0 || !((String) nativeSig).matches("0x[0-9a-fA-F]+")
                        || ((String) nativeSig).length() < 4
                        || !(ethSig instanceof String) || !((String) ethSig).matches("0x[0-9a-fA-F]{130}"))
                    throw new IllegalArgumentException("Invalid market owner signatures");
            }
            if (!genesis.matches("0x[0-9a-fA-F]{64}") || !chain.matches("[1-9][0-9]{0,19}")
                    || !token.matches("0x[0-9a-fA-F]{40}") || !vault.matches("0x[0-9a-fA-F]{40}"))
                throw new IllegalArgumentException("Invalid pool network");
        }
        static Snapshot parse(JSONObject json) {
            try { return new Snapshot(json); } catch (Exception malformed) { return null; }
        }
        private static String text(JSONObject o, String key) throws Exception {
            Object value = o.get(key);
            if (!(value instanceof String)) throw new IllegalArgumentException("Invalid pool field");
            return (String) value;
        }
    }
    private static BigDecimal amount(String text, int scale) {
        if (text == null || text.length() > 65 || !text.matches("[0-9]{1,20}(\\.[0-9]+)?"))
            throw new IllegalArgumentException("Enter a positive decimal amount.");
        BigDecimal value = new BigDecimal(text);
        if (value.signum() <= 0 || value.scale() > scale) throw new IllegalArgumentException("Amount exceeds asset precision.");
        return value;
    }
    public static PoolReview fromRequest(JSONObject request)throws Exception {
        JSONObject terms=request.getJSONObject("terms"),m=terms.getJSONObject("message");
        JSONObject snapshot=new JSONObject().put("version",1).put("revision",new BigDecimal(Gas.uint(m,"revision")).longValueExact())
                .put("m",new BigDecimal(Gas.uint(m,"minimaReserve"),44).toPlainString())
                .put("u",new BigDecimal(Gas.uint(m,"usdtReserve"),6).toPlainString())
                .put("nativeGenesis",m.getString("nativeGenesis")).put("chainId",terms.getJSONObject("domain").getString("chainId"))
                .put("vault",m.getString("vault")).put("token",m.getString("token"));
        return new PoolReview(new Snapshot(snapshot),m.getBoolean("buy"),request.getString("pay"));
    }
    public PoolReview(Snapshot snapshot, boolean buy, String input) {
        BigDecimal pay = amount(input, buy ? 6 : 18);
        PoolCurve.Pool pool = new PoolCurve.Pool(snapshot.minima, snapshot.usdt);
        BigDecimal curveInput = buy ? pay : pay.subtract(NOTICE);
        PoolCurve.Quote q = buy ? PoolCurve.quoteTtoM(pool, curveInput) : PoolCurve.quoteMtoT(pool, curveInput);
        curve = q;
        if (!q.ok || (buy && q.outAmount.compareTo(NOTICE) <= 0))
            throw new IllegalArgumentException("Output is below the payable minimum.");
        // The Ethereum vault represents the native leg in 18-place units.
        nativeLock = (buy ? q.outAmount : pay).setScale(18, RoundingMode.UNNECESSARY);
        receive = buy ? q.outAmount.subtract(NOTICE) : q.outAmount;
        BigDecimal usdt = buy ? pay : receive;
        usdtAtoms = usdt.movePointRight(6).toBigIntegerExact();
        price = usdt.divide(buy ? receive : pay, 18, RoundingMode.DOWN);
        fee = curveInput.multiply(new BigDecimal("0.005"));
    }
    public static final class Gas {
        public final BigInteger estimated, maximum, recovery, cap, tip;
        private final BigInteger allowanceAtReview, baseFeeAtReview;
        public Gas(boolean buy, BigInteger allowance, BigInteger amount, BigInteger baseFee) {
            if (baseFee.signum() < 0 || allowance.signum() < 0 || amount.signum() <= 0)
                throw new IllegalArgumentException("Invalid pool fee inputs.");
            allowanceAtReview = allowance;
            baseFeeAtReview = baseFee;
            tip = BigInteger.TEN.pow(9);
            cap = tip.add(baseFee.shiftLeft(1)).max(tip.multiply(BigInteger.valueOf(5)));
            if (cap.compareTo(com.eurobuddha.atomix.eth.EthTx.MAX_GAS_PRICE) > 0)
                throw new IllegalArgumentException("Ethereum gas exceeds the pool wallet limit.");
            long approvals = buy && allowance.compareTo(amount) < 0 ? (allowance.signum() == 0 ? 1 : 2) : 0;
            // swap-gas.cjs budgets a direct refund on an abandoned buy as well as sponsored recovery.
            long direct = 525000 + (buy ? new BigDecimal(EthHtlc.GAS_LOCK).longValueExact() : 650000)
                    + new BigDecimal(EthHtlc.GAS_WITHDRAW).longValueExact() + 150000 + approvals * new BigDecimal(EthHtlc.GAS_APPROVE).longValueExact();
            long normal = 350000 + (buy ? 272000 + 305000 : 380000 + 125000) + 92000 + approvals * 50000;
            recovery = cap.multiply(BigInteger.valueOf(180000 + 175000 + 75000));
            maximum = cap.multiply(BigInteger.valueOf(direct)).add(recovery);
            estimated = baseFee.add(tip).multiply(BigInteger.valueOf(normal));
        }
        public JSONObject reviewInputs() throws Exception {
            return new JSONObject().put("allowance",allowanceAtReview.toString()).put("baseFee",baseFeeAtReview.toString());
        }
        public static Gas restore(JSONObject message, JSONObject review) throws Exception {
            Gas gas=new Gas(message.getBoolean("buy"),uint(review,"allowance"),uint(message,"usdtAmount"),uint(review,"baseFee"));
            if (!gas.cap.equals(uint(message,"maxFee")) || !gas.tip.equals(uint(message,"maxPriority"))
                    || !gas.maximum.equals(uint(message,"maximumWei")) || !gas.recovery.equals(uint(message,"recoveryWei"))
                    || !BigInteger.valueOf(180000).equals(uint(message,"verificationGas"))
                    || !BigInteger.valueOf(175000).equals(uint(message,"callGas"))
                    || !BigInteger.valueOf(75000).equals(uint(message,"preVerificationGas")))
                throw new IllegalArgumentException("The saved Ethereum fee plan differs from your signed quote.");
            return gas;
        }
        static BigInteger uint(JSONObject object, String key) throws Exception {
            Object value=object.get(key);
            if (!(value instanceof String) || !((String)value).matches("0|[1-9][0-9]{0,77}"))
                throw new IllegalArgumentException("Invalid saved Ethereum fee.");
            BigInteger number=new BigInteger((String)value);
            if (number.bitLength()>256) throw new IllegalArgumentException("Invalid saved Ethereum fee.");
            return number;
        }
    }
    public static String plain(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }
    public static String eth(BigInteger wei) { return plain(new BigDecimal(wei, 18)); }
}
