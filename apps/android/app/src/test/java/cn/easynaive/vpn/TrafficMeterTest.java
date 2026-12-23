package cn.easynaive.vpn;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import cn.easynaive.vpn.TrafficMeter.Sample;

public class TrafficMeterTest {
    @Test public void countsFirstSampleAndUsesElapsedTimeForRates() {
        TrafficMeter meter = new TrafficMeter(1_000, 2_000);
        assertEquals(new Sample(300, 100, 0, 0, 1_300, 2_100),
                meter.sample(new long[]{2, 100, 4, 300}, 200));
        assertEquals(new Sample(302, 104, 1, 3, 1_302, 2_104),
                meter.sample(new long[]{3, 104, 5, 302}, 1_700));
        assertEquals(new Sample(302, 104, 0, 0, 1_302, 2_104),
                meter.sample(new long[]{3, 104, 5, 302}, 2_200));
    }

    @Test public void invalidSamplesDoNotChangeTheRateBaseline() {
        TrafficMeter meter = new TrafficMeter(0, 0);
        meter.sample(new long[]{1, 10, 2, 20}, 1_000);
        Sample previous = meter.sample(new long[]{2, 30, 3, 60}, 2_000);
        assertEquals(previous, meter.sample(null, 2_100));
        assertEquals(previous, meter.sample(new long[]{4, 80, 5}, 2_200));
        assertEquals(previous, meter.sample(new long[]{4, 80, 5, 100}, 2_000));
        assertEquals(previous, meter.sample(new long[]{4, 80, 5, 100}, 1_900));
        assertEquals(new Sample(65, 40, 3, 5, 65, 40),
                meter.sample(new long[]{3, 40, 4, 65}, 4_000));
    }

    @Test public void handlesIndependentCounterRollbacksAndFullReset() {
        TrafficMeter meter = new TrafficMeter(100, 200);
        meter.sample(new long[]{5, 500, 9, 900}, 1_000);
        assertEquals(new Sample(950, 520, 50, 20, 1_050, 720),
                meter.sample(new long[]{1, 20, 10, 950}, 2_000));
        assertEquals(new Sample(960, 530, 20, 20, 1_060, 730),
                meter.sample(new long[]{2, 30, 1, 10}, 2_500));
        assertEquals(new Sample(960, 530, 0, 0, 1_060, 730),
                meter.sample(new long[4], 3_000));
        assertEquals(new Sample(990, 540, 30, 10, 1_090, 740),
                meter.sample(new long[]{1, 10, 2, 30}, 4_000));
    }

    @Test public void restoresLargeTotalsWithoutCarryingOverSessionBytesOrRates() {
        long gb = 1L << 30;
        TrafficMeter first = new TrafficMeter(0, 0);
        first.sample(new long[4], 1_000);
        Sample end = first.sample(new long[]{100, 5 * gb, 300, 9 * gb}, 1_500);
        assertEquals(new Sample(9 * gb, 5 * gb, 18 * gb, 10 * gb, 9 * gb, 5 * gb), end);

        TrafficMeter next = new TrafficMeter(end.totalDown(), end.totalUp());
        assertEquals(new Sample(60, 20, 0, 0, 9 * gb + 60, 5 * gb + 20),
                next.sample(new long[]{1, 20, 2, 60}, 5_000));
    }

    @Test public void formatsBinaryUnitsWithAtMostTwoDecimals() {
        assertEquals("0 B", TrafficMeter.format(0));
        assertEquals("512 B", TrafficMeter.format(512));
        assertEquals("1023 B", TrafficMeter.format(1023));
        assertEquals("1 KB", TrafficMeter.format(1024));
        assertEquals("1.24 KB", TrafficMeter.format(1265));
        assertEquals("1.5 MB", TrafficMeter.format(1536L * 1024));
        assertEquals("1 GB", TrafficMeter.format(1L << 30));
        assertEquals("1 TB", TrafficMeter.format(1L << 40));
    }
}
