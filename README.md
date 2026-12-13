# Samp-java
## London Open Range Breakout backtest (EUR/USD)

```
python3 tools/fetch_data.py yahoo data/eurusd_h1_yahoo.csv      # ~2.8 years of hourly bars
java src/LondonBreakoutBacktest.java data/eurusd_h1_yahoo.csv data/trades_yahoo.csv
```

Rules and assumptions are documented at the top of `src/LondonBreakoutBacktest.java`.
