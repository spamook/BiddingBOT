# PlayTechBot — Bidding Bot for Playtech Attention Economy Tournament

> **1st place** | Score: 0.530 | Category: Finance  
> Final budget: 7.1M out of 10M — the bot spent only 28% of its budget and outperformed all competitors.

## About

**PlayTechBot** is an analytical bidding bot for the "Playtech Attention Economy Bid" tournament, where bots compete for advertising slots on a video platform. Each round the bot receives video and viewer data, decides on a bid, and learns from the results.

Written in pure Java with zero dependencies, using zero-allocation I/O and online learning via EMA (Exponential Moving Average).

## Architecture

```
+-----------------------------------------------------+
|                    MAIN LOOP                        |
|  video -> parseVideoLine -> classifyBucket -> bid -> W/L
+----------+----------+----------+----------+---------+
           |          |          |          |
     +-----v-----+ +--v--+ +----v----+ +---v---+
     | 18-Feature | |Pace | |Win-Rate | |Sniper |
     |  Weights   | |Ctrl | | Control | | Mode  |
     |   (EMA)    | |     | | 15-25%  | | >60%  |
     +-----------+ +-----+ +---------+ +-------+
```

### 6 Core Components

| # | Component | Description |
|---|-----------|-------------|
| 1 | **Zero-Alloc I/O** | Parsing via `byte[]` without creating String objects — stock exchange-grade optimization |
| 2 | **4-Level Bucketing** | Each slot is classified into buckets 0–3 by value |
| 3 | **18-Feature EMA Learning** | Online weight learning across 6 feature groups |
| 4 | **Budget Pacing** | Linear budget distribution over 1M rounds with hardCap |
| 5 | **Win-Rate Controller** | Target 15–25%, aggressive bid reduction on overpay |
| 6 | **Sniper Mode** | After 60% spent — precision bids on premium only |

## Bidding Strategy

### Bucket System — 4 Value Tiers

Each video is classified by relevance to the Finance category:

| Bucket | Condition | Multiplier | Description |
|--------|-----------|------------|-------------|
| **0** — Premium | Finance + Subscribed + Engagement > 2% | x1.0 | Perfect viewer — maximum bid |
| **1** — Target | Finance category OR Finance in interests | x0.6 | Target audience |
| **2** — Warm | Subscribed + Engagement > 1% | x0.3 | Engaged but not Finance |
| **3** — Junk | Everything else | x0.10 | Minimum bid — market pressure |

### Bid Formula

```
maxBid = baseStake * scoreSlot() * pacingMultiplier * winRateAdjuster * BUCKET_MULT[bucket]
maxBid = min(maxBid, hardCap, remainingBudget)
```

Where:
- `baseStake` = `budget / 50,000` (~200 for 10M budget)
- `scoreSlot()` = product of 6 active feature weights (range ~0.1 to ~5.0)
- `pacingMultiplier` = spending rate correction (0.2–2.0)
- `winRateAdjuster` = win rate correction (0.05–2.0)
- `hardCap` = `remainingBudget / (remainingRounds / 3)` — absolute ceiling

## Learning System

### 18 Feature Weights

The bot tracks 18 features across 6 groups:

| Group | Indices | Values |
|-------|---------|--------|
| **Age** | 0–5 | 13-17, 18-24, 25-34, 35-44, 45-54, 55+ |
| **Subscribed** | 6–7 | No, Yes |
| **Gender** | 8–9 | Male, Female |
| **Category** | 10–11 | Non-Finance, Finance |
| **Interest** | 12–13 | Other, Finance |
| **Engagement** | 14–17 | <0.5%, 0.5-2%, 2-5%, >5% |

### Cost-Efficiency EMA

Every 100 rounds (after summary `S {points} {spent}`):

1. For each feature, calculate **cost-efficiency**:
   ```
   efficiency[i] = (segWins[i] * pointsPerWin) / segSpent[i]
   ```
2. Signal: ratio of efficiency to group average
3. Weight update via EMA (alpha = 0.25):
   ```
   weight = 0.75 * weight + 0.25 * (weight * signal)
   ```
4. Normalization: group mean = 1.0

> **Key advantage:** learning considers not just win count, but **win cost**. Features where the bot wins cheaply are valued higher. Expensive wins on junk slots do not inflate weights.

### Initial Weights (CPM market hypotheses)

```
Age:        0.5  1.4  1.5  1.2  0.8  0.6   -> 25-34 most valuable
Subscribed: 0.7  1.3                        -> subscribers worth more
Gender:     1.0  1.0                        -> neutral
Category:   0.6  1.6                        -> Finance video = priority
Interest:   0.7  1.4                        -> Finance interest valued
Engagement: 0.6  0.9  1.2  1.4             -> higher engagement = better
```

## Protective Mechanisms

### 1. Win-Rate Controller (target 15–25%)

| Situation | Action |
|-----------|--------|
| WR < 5% | `adjuster * 1.20` — raise bids |
| WR < 10% | `adjuster * 1.10` |
| WR 15–25% | No change — optimal zone |
| WR > 25% | `adjuster * 0.85` |
| WR > 35% | `adjuster * 0.70` |
| WR > 50% | `adjuster * 0.50` — emergency reduction |

### 2. Budget Hard Cap

```java
hardCap = remainingBudget / (remainingRounds / 3)
```

Prevents spending the budget before the tournament ends. Even if all other modules suggest a high bid — hardCap overrides.

### 3. Sniper Mode (>60% spent)

Activates when more than 60% of the budget is spent:
- Bucket 0 (Premium): bid * 0.3
- Bucket 1 (Target): `historicalMinWin + 1` — minimum winning price
- Bucket 2–3: skip (bid = 1)

### 4. Early Adaptation

First 10 rounds: if WR < 20%, raises `winRateAdjuster` by 1.3x and `baseStake` by 1.1x.

## Competitive Advantages

### 1. Market Price Pressure
The bot bids on **all** slots, including junk (bucket-3 at x0.10). This raises auction prices for competitors — even when they win, they pay more. Result: **dumb-retro and dumb0 drain their budgets to 0**, while our bot retains 72%.

### 2. Zero-Allocation I/O
All I/O operates through pre-allocated `byte[]` buffers. No `new String()`, `Scanner`, or `BufferedReader`. This is stock exchange-grade optimization — 0ms latency, 0 GC pauses.

### 3. Adaptivity via Online Learning
The bot does not use a fixed strategy. Every 100 rounds it recalculates weights based on real data. If the market shifts — the bot adapts.

### 4. Budget Discipline
Three levels of budget protection:
- **Pacing**: linear distribution over 1M rounds
- **HardCap**: maximum bid per round
- **Sniper Mode**: economy mode after 60% spent

### 5. Immunity to "Death Spiral"
Previous versions suffered from EMA Death Spiral — weights collapsed to zero. Solution:
- Cost-efficiency instead of simple win counts
- Group normalization (mean = 1.0)
- Hard weight bounds [0.1, 3.0]

## Tournament Results

```
+----------+--------+-------+------------+---------+
| Position |  Bot   | Score |  Category  | Remain  |
+----------+--------+-------+------------+---------+
|    1     | Danila | 0.530 |  Finance   | 7.1M    |
|    2     | dumb-r | 0.371 |   Music    |   0     |
|    3     | dumb0  | 0.313 | VideoGames |   0     |
|    4     | silly  | 0.011 |  Finance   | 4.6M    |
+----------+--------+-------+------------+---------+
```

- **293,174 wins** out of 999,998 rounds
- **Win Rate**: ~29% (optimal range)
- **Spent**: ~2.8M out of 10M (28%)
- **Score**: 0.530 — 43% ahead of second place

## Quick Start

```bash
# Compile
javac BiddingBot.java

# Build JAR
jar cfe PlayTechBot.jar BiddingBot BiddingBot.class

# Run (argument = budget)
java -jar PlayTechBot.jar 10000000
```

The bot reads data from `stdin` and writes bids to `stdout`. Logs are written to `stderr`.

## Project Structure

```
PlayTechBot/
├── BiddingBot.java    # Main and only bot source file
├── BiddingBot.class   # Compiled class
├── PlayTechBot.jar    # Executable JAR
└── README.md          # Documentation
```

## Technical Details

- **Language**: Java (no external dependencies)
- **I/O**: Raw `InputStream`/`OutputStream`, zero-allocation
- **Memory**: ~50KB (fixed arrays, no dynamic allocation)
- **Latency**: 0ms (measured by harness)
- **Logging**: throttled — every 1000 rounds (prevents TimeoutException)
