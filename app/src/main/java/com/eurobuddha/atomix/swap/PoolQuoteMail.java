// VENDORED VERBATIM from apks/atomix 0.2.75 app/src/main/java/com/eurobuddha/atomix/swap/PoolQuoteMail.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import android.content.SharedPreferences;
import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.comms.CommsScanner;
import com.eurobuddha.comms.CommsTransport;
import com.eurobuddha.comms.CryptoProvider;
import com.eurobuddha.comms.NodeApi;
import com.eurobuddha.comms.Opened;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import org.web3j.crypto.Credentials;
import org.web3j.crypto.Hash;
import org.web3j.utils.Numeric;

public final class PoolQuoteMail {
    public final String owner;
    private final String maker, secret, hash, pay, minimum, creationTx;
    private final JSONObject terms, gasReview;

    private static String addressGetter(EthRpc rpc,String target,String method) throws Exception {
        String value=rpc.ethCall(target,Hash.sha3String(method).substring(0,10));
        if (!value.matches("0x0{24}[0-9a-fA-F]{40}") || value.matches("0x0{64}")) throw new IllegalArgumentException("Invalid Ethereum pool address.");
        return "0x"+value.substring(26);
    }
    public PoolQuoteMail(EthRpc rpc,Order order,PoolReview.Snapshot snapshot,PoolReview quote,PoolReview.Gas gas,boolean buy,
            String input,String traderNative,String trader,long chainTime) throws Exception {
        if (!snapshot.token.equalsIgnoreCase(addressGetter(rpc,order.ethAddress,"asset()"))
                || !snapshot.vault.equalsIgnoreCase(addressGetter(rpc,order.ethAddress,"vault()")))
            throw new IllegalArgumentException("Pool settlement addresses changed.");
        owner=addressGetter(rpc,order.ethAddress,"beneficiary()");
        maker=order.commsPublicId;
        creationTx=snapshot.creationTx;
        gasReview=gas.reviewInputs();
        byte[] entropy=new byte[32];new SecureRandom().nextBytes(entropy);
        secret=Numeric.toHexString(entropy); hash=Numeric.toHexString(Hash.sha256(entropy));
        terms=PoolAgreement.terms(snapshot,quote,gas,buy,order.ethAddress,order.minimaPublicKey,traderNative,trader,hash,chainTime);
        minimum=PoolReview.plain(quote.receive); pay=input;
    }
    public static String key(String identity,String trader) {
        return "pool_quote_"+identity.toLowerCase(java.util.Locale.ROOT)+"_"+trader.toLowerCase(java.util.Locale.ROOT);
    }
    public static long time(EthRpc rpc) throws Exception {
        JSONObject block=(JSONObject)rpc.call("eth_getBlockByNumber",new JSONArray().put("latest").put(false));
        return new BigDecimal(EthRpc.transactionCount(block.get("timestamp"))).longValueExact();
    }
    public void submit(EthRpc rpc,Credentials signer,CryptoProvider crypto,NodeApi node,SharedPreferences prefs,
            BooleanSupplier active,CommsTransport.SendCb callback) throws Exception {
        long now=time(rpc);
        JSONObject m=terms.getJSONObject("message");
        if (!EthRpc.transactionCount(rpc.call("eth_chainId",new JSONArray())).toString().equals(terms.getJSONObject("domain").getString("chainId"))
                || rpc.getBalance(signer.getAddress()).compareTo(new java.math.BigInteger(m.getString("maximumWei")))<0)
            throw new IllegalStateException("Review the initiating wallet's Ethereum balance and network again.");
        String from=crypto.identity(), key=key(from,signer.getAddress()), digest=terms.getString("digest");
        JSONObject request=PoolAgreement.sign(terms,signer,pay,minimum,now);
        JSONObject envelope=new JSONObject().put("p",Order.POOL_PAIR).put("to",maker).put("kind","request")
                .put("digest",digest).put("payload",request);
        byte[] body=envelope.toString().getBytes(StandardCharsets.UTF_8);
        if(body.length>4096)throw new IllegalStateException("Pool request exceeds the transport limit.");
        String wire=crypto.seal(maker,body);
        JSONObject state=new JSONObject().put("97",Hash.sha3(maker)).put("98",digest);
        JSONObject pending=new JSONObject().put("request",request).put("digest",digest).put("owner",owner).put("to",maker).put("from",from)
                .put("creationTx",creationTx).put("gasReview",gasReview);
        synchronized(PoolQuoteMail.class) {
            if(!active.getAsBoolean())throw new IllegalStateException("The trading wallet changed.");
            String old=prefs.getString(key,"");
            if(!old.isEmpty() && new JSONObject(old).getJSONObject("request").getJSONObject("terms").getJSONObject("message").getLong("quoteExpiry")>now)
                throw new IllegalStateException("A pool quote request is already pending.");
            // Keep the preimage out of the ordinary AtomiX settlement scanner.
            String secretKey=key+"_secret_"+hash;
            String existing=prefs.getString(secretKey,null);
            if((existing!=null && !secret.equals(existing)) ||
                    !prefs.edit().putString(secretKey,secret).putString(key,pending.toString()).commit())
                throw new IllegalStateException("Could not save the pool request and secret.");
        }
        CommsTransport.postBlob(node,TradingContext.MINIMA.takeAddr,CommsTransport.MESSAGE_AMOUNT,CommsTransport.NATIVE,
                wire,state,active,callback);
    }
    public static synchronized String confirm(SharedPreferences prefs,JSONObject pending,JSONArray coins,
            CryptoProvider crypto,long now) throws Exception {
        String trader=pending.getJSONObject("request").getJSONObject("terms").getJSONObject("message").getString("trader");
        String key=key(crypto.identity(),trader);
        JSONObject current=new JSONObject(prefs.getString(key,""));
        if(!current.getString("digest").equals(pending.getString("digest")))
            throw new IllegalStateException("The pending pool quote changed.");
        String signature=firm(current,coins,crypto,now);
        if(signature!=null) {
            String archiveKey=key+"_firm_"+current.getString("digest");
            String stored=current.put("firmSignature",signature).toString();
            String archived=prefs.getString(archiveKey,null);
            if(archived!=null && !stored.equals(archived))throw new IllegalStateException("The saved pool agreement changed.");
            if(archived==null && !prefs.edit().putString(key,stored).putString(archiveKey,stored).commit())
                throw new IllegalStateException("Could not save the maker's signed quote.");
        }
        return signature;
    }
    public static String confirmedFees(JSONObject pending,String signature,long now) throws Exception {
        JSONObject terms=pending.getJSONObject("request").getJSONObject("terms"), message=terms.getJSONObject("message");
        if(!pending.getString("digest").equals(terms.getString("digest")) ||
                !PoolAgreement.signedByMaker(terms,signature,pending.getString("owner"),now))
            throw new IllegalArgumentException("Could not verify the maker’s signed Ethereum fee.");
        String estimate="";
        if(pending.has("gasReview")){
            PoolReview.Gas original=PoolReview.Gas.restore(message,pending.getJSONObject("gasReview"));
            estimate="Estimated "+PoolReview.eth(original.estimated)+" ETH at review\n";
        }
        return "You pay all Ethereum gas\n"+estimate+"Maximum "+PoolReview.eth(PoolReview.Gas.uint(message,"maximumWei"))+
                " ETH\nIncludes "+PoolReview.eth(PoolReview.Gas.uint(message,"recoveryWei"))+
                " ETH for a claim or refund. Unused ETH returns to you.";
    }
    public static String query(JSONObject pending) throws Exception {
        String digest=pending.getString("digest");
        if(!digest.matches("0x[0-9a-fA-F]{64}"))throw new IllegalArgumentException("Invalid pool quote.");
        return "coins address:"+TradingContext.MINIMA.takeAddr+" state:"+MinimaHtlc.normKey(digest)+" depth:72 coinage:3";
    }
    public static String firm(JSONObject pending,JSONArray coins,CryptoProvider crypto,long now) throws Exception {
        JSONObject terms=pending.getJSONObject("request").getJSONObject("terms");
        String digest=pending.getString("digest"), from=crypto.identity(), maker=pending.getString("to");
        if(!from.equalsIgnoreCase(pending.getString("from")) || !digest.equals(terms.getString("digest")))
            throw new IllegalArgumentException("The trading identity changed.");
        if(now>=terms.getJSONObject("message").getLong("quoteExpiry")) throw new IllegalArgumentException("The firm quote expired.");
        String stored=pending.optString("firmSignature","");
        if(!stored.isEmpty() && PoolAgreement.signedByMaker(terms,stored,pending.getString("owner"),now))return stored;
        for(int i=0;i<coins.length();i++){
            JSONObject body=message(coins.optJSONObject(i),crypto,from,maker,digest,"firm");
            if(body==null)continue;
            String sig=body.optString("payload","");
            try{
                if(PoolAgreement.signedByMaker(terms,sig,pending.getString("owner"),now))return sig;
            }catch(java.security.SignatureException malformed){continue;}
        }
        return null;
    }
    static JSONObject sellLock(JSONObject pending,JSONArray coins,CryptoProvider crypto)throws Exception{
        String from=pending.getString("from"),maker=pending.getString("to"),digest=pending.getString("digest");
        if(crypto==null || !from.equalsIgnoreCase(crypto.identity()))throw new IllegalStateException("Different sale messaging identity.");
        for(int i=0;i<coins.length();i++){
            JSONObject body=message(coins.optJSONObject(i),crypto,from,maker,digest,"sellLock");
            if(body!=null && body.optJSONObject("payload")!=null)return body.getJSONObject("payload");
        }
        return null;
    }
    private static JSONObject message(JSONObject coin,CryptoProvider crypto,String from,String maker,String digest,String kind){
        try {
            if(coin==null || !Hash.sha3(from).equalsIgnoreCase(CommsScanner.statePort(coin,97))
                    || !digest.equalsIgnoreCase(CommsScanner.statePort(coin,98)))return null;
            String wire=CommsScanner.statePort(coin,99);
            if(wire==null || wire.length()>20000)return null;
                Opened opened=crypto.open(wire);
                if(opened==null || !opened.valid || !maker.equalsIgnoreCase(opened.fromPublicId))return null;
                JSONObject body=new JSONObject(new String(opened.plaintext,StandardCharsets.UTF_8));
                if(!Order.POOL_PAIR.equals(body.optString("p")) || !kind.equals(body.optString("kind"))
                        || !from.equalsIgnoreCase(body.optString("to")) || !digest.equals(body.optString("digest")))return null;
                return body;
        }catch(Exception malformed){return null;}
    }
}
