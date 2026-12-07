// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/GasPromptTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;
import org.junit.Test;
import static org.junit.Assert.*;

/** The "Add ETH for gas" prompt must name the wallet to fund IN FULL (RULE 1) — the shade is the only surface
 *  the user reads while a swap is blocked, and a truncated address cannot be pasted into a wallet. */
public class GasPromptTest {
    private static final String ADDR = "0xf95ddec507956bd35e991cffbb4d550940b4a561";

    @Test public void promptCarriesTheWholeAddress() {
        String m = SwapEngine.gasShortfallMessage("0.0000985", ADDR);
        assertTrue(m.contains(ADDR));
        assertTrue(m.contains("0.0000985"));
        assertFalse("never abbreviate an identifier", m.contains("…") || m.contains("..."));
    }

    @Test public void missingWalletPointsAtTheWalletTabNotNull() {
        for (String empty : new String[]{null, ""}) {
            String m = SwapEngine.gasShortfallMessage("0.0001", empty);
            assertFalse(m.contains("null"));
            assertTrue(m.contains("Wallet tab"));
        }
    }

    // ---- 0.2.46: the check BEFORE a swap is started (owner, 30 Nov 2026) ----
    @Test public void aBuyerNeedsApproveAndLockASellerOnlyTheWithdraw() {
        assertEquals(java.math.BigInteger.valueOf(455_000), SwapEngine.startGasLimit(true));
        assertEquals(java.math.BigInteger.valueOf(160_000), SwapEngine.startGasLimit(false));
    }

    @Test public void anEmptyWalletIsToldBeforeAnythingIsLockedWithTheWholeAddress() {
        java.math.BigInteger need = new java.math.BigInteger("200000000000000");            // 0.0002 ETH
        String m = SwapEngine.startGasShortfall(java.math.BigInteger.ZERO, need, ADDR);
        assertTrue(m.startsWith("Not started, nothing was locked."));
        assertTrue(m.contains("0.0002")); assertTrue(m.contains(ADDR));
        assertFalse(m.contains("…") || m.contains("..."));
        // exactly the shortfall, never rounded up or down
        assertTrue(SwapEngine.startGasShortfall(new java.math.BigInteger("150000000000000"), need, ADDR).contains("0.00005 more ETH"));
    }

    @Test public void enoughOrUnreadNeverBlocksAStart() {
        java.math.BigInteger need = new java.math.BigInteger("200000000000000");
        assertNull(SwapEngine.startGasShortfall(need, need, ADDR));
        assertNull(SwapEngine.startGasShortfall(need.add(java.math.BigInteger.ONE), need, ADDR));
        assertNull(SwapEngine.startGasShortfall(null, need, ADDR));
    }

    // ---- 0.2.47: a buyer needs a speck of MINIMA to tell the maker (owner, 30 Nov 2026) ----
    private static final String MX = "MxG0865V9S2UC51ANNP3RDWZ7B25P6R0A1WAKUD793F4FUFZ9ZWAQ0FPBZFVE4K";

    @Test public void oneNanoOfSpendableMinimaIsEnough() {
        assertEquals("ok", SwapEngine.noticeFunds("0.000000001", "0.000000001", "0"));
        assertEquals("ok", SwapEngine.noticeFunds("12.5", "12.5", "0"));
    }

    @Test public void anEmptyNodeIsNoneAndMinimaOnItsWayIsWait() {
        assertEquals("none", SwapEngine.noticeFunds("0", "0", "0"));
        assertEquals("none", SwapEngine.noticeFunds("0.0000000009", "0", "0"));   // under one nano spendable, nothing coming
        assertEquals("wait", SwapEngine.noticeFunds("0", "0", "0.0001"));          // the faucet's coin, not confirmed yet
        assertEquals("wait", SwapEngine.noticeFunds("0", "0.0001", "0"));          // confirmed but not spendable yet
    }

    @Test public void anUnreadableBalanceNeverBlocksAStart() {
        assertEquals("ok", SwapEngine.noticeFunds(null, "0", "0"));
        assertEquals("ok", SwapEngine.noticeFunds("?", "0", "0"));
    }

    @Test public void theFaucetMessageSaysNothingWasLockedAndNamesTheWholeAddress() {
        for (String err : new String[]{null, "Faucet is recharging. Try again in 120 seconds."}) {
            String m = SwapEngine.noticeFaucetMessage(MX, err);
            assertTrue(m.startsWith("Not started, nothing was locked."));
            assertTrue(m.contains(MX));
            assertFalse(m.contains("…") || m.contains("..."));
        }
        assertTrue(SwapEngine.noticeFaucetMessage(MX, null).contains("requested for you from the Minima faucet"));
        assertTrue(SwapEngine.noticeFaucetMessage(MX, "no answer").contains("Send any small amount of MINIMA to " + MX));
        assertTrue(SwapEngine.noticeWaitMessage().startsWith("Not started, nothing was locked."));
    }

    @Test public void theFaucetsCooldownIsNotAFailure() {
        assertNull(SwapEngine.faucetError("Faucet is recharging. Try again in 412 seconds."));
        assertEquals("Node communication failed. Try again later.", SwapEngine.faucetError("Node communication failed. Try again later."));
    }

    // ---- 0.2.49: the Minima token is shown as MxUSD, also on rows stored before the rename (owner, 30 Nov 2026) ----
    @Test public void aStoredLegLabelIsShownAsMxUsdAndEthereumUsdtIsLeftAlone() {
        assertEquals("MxUSD", com.eurobuddha.atomix.TradingContext.shown("mxUSDT"));
        assertEquals("MxUSD", com.eurobuddha.atomix.TradingContext.shown("mxUSD"));
        assertEquals("MxUSD", com.eurobuddha.atomix.TradingContext.shown("MxUSD"));
        assertEquals("MINIMA", com.eurobuddha.atomix.TradingContext.shown("MINIMA"));
        assertEquals("USDT", com.eurobuddha.atomix.TradingContext.shown("USDT"));   // the real ERC-20 on the Ethereum leg
        assertEquals("", com.eurobuddha.atomix.TradingContext.shown(null));
    }
}
