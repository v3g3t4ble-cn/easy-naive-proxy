package cn.easynaive.vpn;

import java.util.Locale;

/** One meter per native tunnel. All counts are bytes and rates are bytes per second. */
final class TrafficMeter {
    record Sample(long down, long up, long downRate, long upRate, long totalDown, long totalUp) {}

    private static final String[] UNITS = {"B", "KB", "MB", "GB", "TB", "PB", "EB"};
    private long previousDown;
    private long previousUp;
    private long previousTime = -1;
    private Sample last;

    TrafficMeter(long initialDown, long initialUp) {
        last = new Sample(0, 0, 0, 0, initialDown, initialUp);
    }

    Sample sample(long[] counters, long elapsedMillis) {
        if (counters == null || counters.length < 4 || elapsedMillis <= previousTime) return last;
        // hev 2.21.0 reports TX packets, TX bytes, RX packets, RX bytes from the device's perspective.
        long up = counters[1];
        long down = counters[3];
        if (up < 0 || down < 0) return last;
        long deltaDown = down >= previousDown ? down - previousDown : down;
        long deltaUp = up >= previousUp ? up - previousUp : up;
        double factor = previousTime < 0 ? 0 : 1000.0 / (elapsedMillis - previousTime);
        previousDown = down;
        previousUp = up;
        previousTime = elapsedMillis;
        last = new Sample(last.down + deltaDown, last.up + deltaUp,
                Math.round(deltaDown * factor), Math.round(deltaUp * factor),
                last.totalDown + deltaDown, last.totalUp + deltaUp);
        return last;
    }

    static String format(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double value = bytes;
        int unit = 0;
        while (value >= 1024 && unit < UNITS.length - 1) {
            value /= 1024;
            unit++;
        }
        long hundredths = Math.round(value * 100);
        if (hundredths == 102400 && unit < UNITS.length - 1) {
            hundredths = 100;
            unit++;
        }
        String number = hundredths % 100 == 0 ? Long.toString(hundredths / 100)
                : String.format(Locale.ROOT, hundredths % 10 == 0 ? "%.1f" : "%.2f", hundredths / 100.0);
        return number + " " + UNITS[unit];
    }
}
