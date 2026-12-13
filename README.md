# Samp-java

## CRT (Candle Range Theory) weekly backtest

`src/main/java/crt/CrtBacktest.java` backtests the weekly CRT sweep-and-reject setup on the
Dow Jones Industrial Average (`^DJI` daily data from Yahoo Finance, 1992 to 2026, in `data/`).

Rules (bearish; bullish is the mirror image):
1. Candle 1 sets the range (CRT high / CRT low).
2. Candle 2 wicks above the CRT high and closes back inside the range.
3. Short at candle 3's open. Stop = candle 2's high. Target = CRT low.
4. Daily bars decide which level is hit first. If both fall in one day, it counts as a loss.

Run (Java 17+, no dependencies):

```
java src/main/java/crt/CrtBacktest.java [data/dji_daily.csv] [fromYear]
```

The trade-by-trade results are written to `results/`.
