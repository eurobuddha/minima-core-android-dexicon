// VENDORED VERBATIM from apks/pandapools 0.10.30 app/src/main/java/com/eurobuddha/pandapools/TokenMeta.java by scripts/vendor-pandapools.sh — do not edit here; re-vendor.
package com.eurobuddha.pandapools;

import org.json.JSONObject;

import java.net.URLDecoder;

/**
 * Parsed token metadata. Minima token "name" can be a plain string or a JSON object
 * {name, url, description, ticker, ...}, and icon/description may live at either level —
 * so we dig defensively.
 */
public class TokenMeta {

    public String name = "Token";
    public String ticker = "";
    public String iconUrl = "";
    public String description = "";
    public String decimals = "";
    public String owner = "";
    public String webvalidate = "";
    public String externalUrl = "";

    /** Every token name and ticker any screen shows comes from here. The Minima dollar token's on-chain name and ticker
     *  are "USDT"; it is ALWAYS shown as MxUSD, decided by its token id, never by what the node calls it. */
    public static TokenMeta parse(Object token, String tokenid) {
        TokenMeta m = parseRaw(token, tokenid);
        if (Util.isMxUsd(tokenid)) { m.name = "MxUSD"; m.ticker = "MxUSD"; }
        else if (tokenid != null && !Util.isMinima(tokenid)) {   // another token that reads as the dollar token: its whole id, never a name that passes for MxUSD
            if (Util.looksLikeDollar(m.ticker)) m.ticker = "";
            if (Util.looksLikeDollar(m.name)) m.name = tokenid;
        }
        return m;
    }

    private static TokenMeta parseRaw(Object token, String tokenid) {
        TokenMeta m = new TokenMeta();
        if (Util.isMinima(tokenid)) {
            m.name = "Minima";
            m.ticker = "MINIMA";
            return m;
        }
        JSONObject structured = asObject(token);
        if (structured != null) token = structured;
        if (token instanceof String) {
            m.name = (String) token;
            return m;
        }
        if (token instanceof JSONObject) {
            JSONObject t = (JSONObject) token;
            m.decimals = t.optString("decimals", "");

            JSONObject meta = null;
            Object nameNode = t.opt("name");
            JSONObject structuredName = asObject(nameNode);
            if (structuredName != null) nameNode = structuredName;
            if (nameNode instanceof JSONObject) {
                meta = (JSONObject) nameNode;
                m.name = meta.optString("name", "Token");
            } else if (nameNode instanceof String) {
                m.name = (String) nameNode;
            }

            // Canonical location is c.token.url; resolve it (artimage / data / http / svg / base64) exactly
            // like the utxoWallet dapp. Returns "" when there's nothing image-shaped (→ identicon).
            String resolved = IconResolver.resolve(first(
                    meta != null ? meta.optString("url", "") : "",
                    t.optString("url", ""),
                    meta != null ? meta.optString("icon", "") : "",
                    t.optString("icon", "")));
            m.iconUrl = resolved == null ? "" : resolved;
            m.description = first(
                    meta != null ? meta.optString("description", "") : "",
                    t.optString("description", ""));
            m.ticker = first(
                    meta != null ? meta.optString("ticker", "") : "",
                    t.optString("ticker", ""));
            m.owner = first(
                    meta != null ? meta.optString("owner", "") : "",
                    t.optString("owner", ""));
            m.webvalidate = first(
                    meta != null ? meta.optString("webvalidate", "") : "",
                    t.optString("webvalidate", ""));
            m.externalUrl = decode(first(
                    meta != null ? meta.optString("external_url", "") : "",
                    t.optString("external_url", "")));
        }
        return m;
    }

    // Reuses the core wallet's asObject normalization for balance and raw coin metadata.
    static JSONObject asObject(Object value) {
        if (value instanceof JSONObject) return (JSONObject) value;
        if (value instanceof String && ((String) value).trim().startsWith("{")) {
            try { return new JSONObject((String) value); } catch (Exception malformed) { }
        }
        return null;
    }

    private static String first(String... vals) {
        for (String v : vals) if (v != null && !v.isEmpty()) return v;
        return "";
    }

    /** URL-decode http(s) urls (token urls are often percent-encoded); leave data: URIs intact. */
    private static String decode(String url) {
        if (url == null || url.isEmpty()) return "";
        if (url.startsWith("data:")) return url;
        if (url.indexOf('%') < 0) return url;
        try { return URLDecoder.decode(url, "UTF-8"); } catch (Exception e) { return url; }
    }
}
