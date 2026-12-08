// VENDORED VERBATIM from apks/atomix 0.2.75 app/src/main/java/com/eurobuddha/atomix/swap/PoolAgreement.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import java.math.BigDecimal;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Keys;
import org.web3j.crypto.Sign;
import org.web3j.crypto.StructuredDataEncoder;
import org.web3j.utils.Numeric;

/** Typed consent shared with pool-agreement.cjs. Both wallets sign the exact same integer amounts and ETH cap. */
public final class PoolAgreement {
    private static final String FIELDS = "nativeGenesis bytes32,makerNative bytes32,traderNative bytes32,trader address,vault address,token address,hashlock bytes32,buy bool,revision uint64,minimaReserve uint256,usdtReserve uint256,nativeLock uint256,usdtAmount uint256,minimumOutput uint256,quoteExpiry uint48,ethExpiry uint48,maximumWei uint256,recoveryWei uint256,maxFee uint128,maxPriority uint128,verificationGas uint128,callGas uint128,preVerificationGas uint128";
    private static final String DOMAIN = "name string,version string,chainId uint256,verifyingContract address";
    private static final String TAKE = "TakePoolQuote", FIRM = "AcceptPoolQuote";

    private static JSONArray fields(String definition) throws Exception {
        JSONArray array=new JSONArray();
        for (String item : definition.split(",")) {
            String[] pair=item.split(" ");
            array.put(new JSONObject().put("name",pair[0]).put("type",pair[1]));
        }
        return array;
    }
    private static byte[] digest(JSONObject terms, String type) throws Exception {
        JSONObject types=new JSONObject().put("EIP712Domain",fields(DOMAIN)).put(type,fields(FIELDS));
        JSONObject typed=new JSONObject().put("types",types).put("domain",terms.getJSONObject("domain"))
                .put("message",terms.getJSONObject("message")).put("primaryType",type);
        return new StructuredDataEncoder(typed.toString()).hashStructuredData();
    }
    public static JSONObject terms(PoolReview.Snapshot s, PoolReview q, PoolReview.Gas gas, boolean buy, String account,
            String makerNative, String traderNative, String trader, String hash, long now) throws Exception {
        if (!account.matches("0x[0-9a-fA-F]{40}") || !trader.matches("0x[0-9a-fA-F]{40}") ||
                !makerNative.matches("0x[0-9a-fA-F]{64}") || !traderNative.matches("0x[0-9a-fA-F]{64}") ||
                !hash.matches("0x[0-9a-fA-F]{64}") || now<=0) throw new IllegalArgumentException("Invalid pool identity.");
        JSONObject domain=new JSONObject().put("name","PandaPools AtomiX market").put("version","1")
                .put("chainId",s.chain).put("verifyingContract",account);
        JSONObject message=new JSONObject().put("nativeGenesis",s.genesis).put("makerNative",makerNative)
                .put("traderNative",traderNative).put("trader",trader).put("vault",s.vault).put("token",s.token)
                .put("hashlock",hash).put("buy",buy).put("revision",String.valueOf(s.revision))
                .put("minimaReserve",atoms(s.minima,44)).put("usdtReserve",atoms(s.usdt,6))
                .put("nativeLock",atoms(q.nativeLock,18)).put("usdtAmount",q.usdtAtoms.toString())
                .put("minimumOutput",atoms(q.receive,buy?18:6)).put("quoteExpiry",Math.addExact(now,900L))
                .put("ethExpiry",Math.addExact(now,buy?SwapEngine.TIMELOCK_SECS:SwapEngine.CP_SECS))
                .put("maximumWei",gas.maximum.toString()).put("recoveryWei",gas.recovery.toString())
                .put("maxFee",gas.cap.toString()).put("maxPriority",gas.tip.toString()).put("verificationGas","180000")
                .put("callGas","175000").put("preVerificationGas","75000");
        JSONObject terms=new JSONObject().put("domain",domain).put("message",message);
        return terms.put("digest",Numeric.toHexString(digest(terms,FIRM)));
    }
    private static String atoms(BigDecimal value,int places) {return value.movePointRight(places).toBigIntegerExact().toString();}
    public static JSONObject sign(JSONObject terms, Credentials signer, String pay, String minimum, long chainTime) throws Exception {
        JSONObject message=terms.getJSONObject("message");
        if (chainTime>=message.getLong("quoteExpiry") || !signer.getAddress().equalsIgnoreCase(message.getString("trader"))
                || !Numeric.toHexString(digest(terms,FIRM)).equals(terms.getString("digest")))
            throw new IllegalArgumentException("Wallet or reviewed terms changed.");
        Sign.SignatureData sig=Sign.signMessage(digest(terms,TAKE),signer.getEcKeyPair(),false);
        String hex=Numeric.toHexString(sig.getR())+Numeric.toHexStringNoPrefix(sig.getS())+Numeric.toHexStringNoPrefix(sig.getV());
        return new JSONObject().put("terms",terms).put("signature",hex).put("pay",pay).put("minimum",minimum);
    }
    public static boolean signedByMaker(JSONObject terms, String signature, String owner, long now) throws Exception {
        return now<terms.getJSONObject("message").getLong("quoteExpiry") && signedBy(terms,signature,owner,true);
    }
    static boolean signedBy(JSONObject terms,String signature,String owner,boolean maker)throws Exception {
        if(!signature.matches("0x[0-9a-fA-F]{130}"))return false;
        byte[] firm=digest(terms,FIRM);
        if(!Numeric.toHexString(firm).equals(terms.optString("digest")))return false;
        byte[] bytes=Numeric.hexStringToByteArray(signature),hash=maker?firm:digest(terms,TAKE);
        Sign.SignatureData decoded=new Sign.SignatureData(bytes[64],Arrays.copyOfRange(bytes,0,32),Arrays.copyOfRange(bytes,32,64));
        return ("0x"+Keys.getAddress(Sign.signedMessageHashToKey(hash,decoded))).equalsIgnoreCase(owner);
    }
    private PoolAgreement() {}
}
