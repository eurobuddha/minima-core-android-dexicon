// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/PartialBidFloorTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;

import org.junit.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Random;

/** 0.2.54 (review of 0.2.53): a reader trims a bid its maker's USDT only partly backs to what that USDT buys. Dividing in
 *  double landed one ulp short about half the time, so a bid backed by exactly $5 read $4.999999 and the $5 make floor
 *  hid it. The trimmed level is now worth EXACTLY its backing (truncated to 6 decimals): never less, never more. */
public class PartialBidFloorTest {

    /** The maker's whole bid side as a reader sees it after the balance clamp and the floor. */
    private static List<Order.Level> readerBids(double price, double size, BigDecimal usdt) {
        Order o = new Order();
        Order.Pair p = new Order.Pair(true, 0, 0, 0);
        p.bids.add(new Order.Level(price, size));
        o.pairs.put("USDT", p);
        o.usdtAvail = usdt.doubleValue();
        o.clampBidsToBalance(usdt, true);
        o.dropUnderFloor();
        return o.effectiveBids("USDT");
    }

    /** The reviewer's sweep: every price 0.0001 .. 2.0000, a bid far larger than its $5 backing. */
    @Test public void aBidBackedByExactlyFiveDollarsIsShownAtEveryPrice() {
        BigDecimal five = new BigDecimal("5");
        for (int k = 1; k <= 20_000; k++) {
            double price = k / 10_000.0;
            List<Order.Level> bids = readerBids(price, 1e7, five);
            assertEquals("price " + price, 1, bids.size());
            assertEquals("price " + price, 0, Order.usdWorth(bids.get(0).amount, price).compareTo(new BigDecimal("5.000000")));
        }
    }

    /** ...and never lets a level truly under $5 through: backed by one grain less, it is hidden at every price. */
    @Test public void aBidBackedByOneGrainUnderFiveDollarsIsHiddenAtEveryPrice() {
        BigDecimal under = new BigDecimal("4.999999");
        for (int k = 1; k <= 20_000; k++) {
            double price = k / 10_000.0;
            assertTrue("price " + price, readerBids(price, 1e7, under).isEmpty());
        }
    }

    /** Any backing, any price: the trimmed level is worth exactly its backing truncated to the USDT grain. */
    @Test public void aTrimmedBidIsWorthExactlyItsBacking() {
        Random r = new Random(30_11_2026L);
        for (int run = 0; run < 50_000; run++) {
            double price = BigDecimal.valueOf(1 + r.nextInt(5_000_000), 6).doubleValue();   // 0.000001 .. 5
            BigDecimal usdt = BigDecimal.valueOf(1 + r.nextInt(2_000_000_000), 6 + r.nextInt(3));   // up to 8 decimals
            double a = Order.affordableBid(usdt, price);
            assertTrue(a > 0);
            assertEquals("usdt " + usdt + " price " + price, 0,
                    Order.usdWorth(a, price).compareTo(usdt.setScale(6, RoundingMode.DOWN)));
        }
        assertEquals(0, Order.affordableBid(BigDecimal.ZERO, 1), 0);
        assertEquals(0, Order.affordableBid(new BigDecimal("5"), 0), 0);
        assertEquals(0, Order.affordableBid(null, 1), 0);
    }
}
