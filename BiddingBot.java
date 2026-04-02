import java.io.*;

/**
 * BiddingBot — bot analyst
 *
 * Every 100 rounds receives a summary S {points} {spent}.
 * Based on the accumulated statistics of victories, the bot calculates
 * "weight" of each feature (age, subscription, gender, category,
 * engagement) and adjusts rates in the next segment.
 *
 * Teaching method is online-regression trought saving stats
 * wins in terms of each feature. Every 100 rounds the bot
 * recalculates "ebuck points" for each group and updates
 * weights via EMA..
 */
public class BiddingBot {

    //Extrimal optimization
    // it is used in high-load systems for example in stock exchange bots
    private static final byte[] buf     = new byte[4096];
    private static int           bufLen  = 0;
    private static final byte[] lineBuf = new byte[4096];
    private static final byte[] outBuf  = new byte[64];

    // Budget
    private static long   initialBudget;
    private static long   actualSpent     = 0;
    private static long   remainingBudget;
    private static int    roundNumber     = 0;

    // Current  slot
    private static boolean catIsFinance;
    private static boolean subscribedY;
    private static long    viewCount;
    private static long    commentCount;
    private static boolean interest0Finance;
    private static int     ageGroup;   // 0=13-17,1=18-24,2=25-34,3=35-44,4=45-54,5=55+
    private static int     gender;     // 0=M, 1=F
    private static int     bucketIndex;

    // ANALYTICS — FEATURES AND WEIGHTS
    // For each value of each feature, we store:
    // segWins[x] — wins when feature x is active (over 100 rounds)
    // segSpent[x] — ebucks spent on such wins

    // After the S summary, we update featureWeight[x] using EMA.

    // Features:
// AGE [0..5] — 6 age groups
// SUBSCRIBED [6..7] — N=6, Y=7
// GENDER [8..9] — M=8, F=9
// CAT_MATCH [10..11] — no=10, yes=11
// INTEREST0 [12..13] — no=12, Finance=13
// ENGAGEMENT [14..17] — 4 engagement levels
    private static final int IDX_AGE        = 0;
    private static final int IDX_SUBSCRIBED = 6;
    private static final int IDX_GENDER     = 8;
    private static final int IDX_CAT        = 10;
    private static final int IDX_INTEREST0  = 12;
    private static final int IDX_ENGAGEMENT = 14;
    private static final int FEAT_COUNT     = 18;

    // Segment statistics (resets every 100 rounds)
    private static final int[]  segWins  = new int[FEAT_COUNT];
    private static final long[] segSpent = new long[FEAT_COUNT];

    // Feature weights (updated via EMA, not reset)
    private static final double[] featureWeight = new double[FEAT_COUNT];

    // Global efficiency
    private static double globalEfficiency = 1.0;
    private static double prevGlobalEff    = 1.0;
    private static long   historicalMinWin = Long.MAX_VALUE;

    // EMA alpha
    private static final double EMA_ALPHA = 0.25;

    // Total number of rounds in the tournament
    private static final int TOTAL_ROUNDS = 1_000_000;

    // PACING
    private static double pacingMultiplier      = 1.0;
    private static final double SNIPER_THRESHOLD = 0.60;

    // WIN-RATE
    private static double winRateAdjuster    = 1.0;
    private static int    winsLast50         = 0;
    private static int    totalLast50        = 0;
    private static int    roundsSinceLastWin = 0;

    // Early adaptation (first 10 rounds)
    private static int     earlyWins  = 0;
    private static int     earlyTotal = 0;
    private static boolean earlyPhase = true;

    // Basic bet  ---- updated based on results
    private static double baseStake = 50.0;

    // Bucket multipliers : trash (bucket-3) gets the least
    private static final double[] BUCKET_MULT = {1.0, 0.6, 0.3, 0.10};

    // Parsing KEY
    private static final byte[] KEY_VCAT  = "video.category".getBytes();
    private static final byte[] KEY_VVIEW = "video.viewCount".getBytes();
    private static final byte[] KEY_VCOMM = "video.commentCount".getBytes();
    private static final byte[] KEY_VSUB  = "viewer.subscribed".getBytes();
    private static final byte[] KEY_VINT  = "viewer.interests".getBytes();
    private static final byte[] KEY_VAGE  = "viewer.age".getBytes();
    private static final byte[] KEY_VGEN  = "viewer.gender".getBytes();

    // INITIALIZING SCALES
    // Initial hypotheses are based on real CPM data from the advertising market
    // The bot will adjust them as data accumulates
    private static void initWeights() {
        featureWeight[IDX_AGE + 0] = 0.5;  // 13-17
        featureWeight[IDX_AGE + 1] = 1.4;  // 18-24
        featureWeight[IDX_AGE + 2] = 1.5;  // 25-34
        featureWeight[IDX_AGE + 3] = 1.2;  // 35-44
        featureWeight[IDX_AGE + 4] = 0.8;  // 45-54
        featureWeight[IDX_AGE + 5] = 0.6;  // 55+

        featureWeight[IDX_SUBSCRIBED + 0] = 0.7;  // N
        featureWeight[IDX_SUBSCRIBED + 1] = 1.3;  // Y

        featureWeight[IDX_GENDER + 0] = 1.0;  // M
        featureWeight[IDX_GENDER + 1] = 1.0;  // F

        featureWeight[IDX_CAT + 0] = 0.6;  // does not match
        featureWeight[IDX_CAT + 1] = 1.6;  // Finance video

        featureWeight[IDX_INTEREST0 + 0] = 0.7;  // not Finance
        featureWeight[IDX_INTEREST0 + 1] = 1.4;  // Finance first intress

        featureWeight[IDX_ENGAGEMENT + 0] = 0.6;  // < 0.005
        featureWeight[IDX_ENGAGEMENT + 1] = 0.9;  // 0.005-0.02
        featureWeight[IDX_ENGAGEMENT + 2] = 1.2;  // 0.02-0.05
        featureWeight[IDX_ENGAGEMENT + 3] = 1.4;  // > 0.05
    }

    // SLOT SCORE  multiply the weights of active features
    private static double scoreSlot() {
        double score = 1.0;
        score *= featureWeight[IDX_AGE + ageGroup];
        score *= featureWeight[IDX_SUBSCRIBED + (subscribedY ? 1 : 0)];
        score *= featureWeight[IDX_GENDER + gender];
        score *= featureWeight[IDX_CAT + (catIsFinance ? 1 : 0)];
        score *= featureWeight[IDX_INTEREST0 + (interest0Finance ? 1 : 0)];
        double eng = commentCount / (double) Math.max(viewCount, 1);
        int ei = eng >= 0.05 ? 3 : eng >= 0.02 ? 2 : eng >= 0.005 ? 1 : 0;
        score *= featureWeight[IDX_ENGAGEMENT + ei];
        return score;
    }

    // RECORDING THE SIGNS OF A WINNING SLOT
    private static void recordWinFeatures(long cost) {
        segWins[IDX_AGE + ageGroup]++;         segSpent[IDX_AGE + ageGroup] += cost;
        int si = subscribedY ? 1 : 0;
        segWins[IDX_SUBSCRIBED + si]++;        segSpent[IDX_SUBSCRIBED + si] += cost;
        segWins[IDX_GENDER + gender]++;        segSpent[IDX_GENDER + gender] += cost;
        int ci = catIsFinance ? 1 : 0;
        segWins[IDX_CAT + ci]++;               segSpent[IDX_CAT + ci] += cost;
        int ii = interest0Finance ? 1 : 0;
        segWins[IDX_INTEREST0 + ii]++;         segSpent[IDX_INTEREST0 + ii] += cost;
        double eng = commentCount / (double) Math.max(viewCount, 1);
        int ei = eng >= 0.05 ? 3 : eng >= 0.02 ? 2 : eng >= 0.005 ? 1 : 0;
        segWins[IDX_ENGAGEMENT + ei]++;        segSpent[IDX_ENGAGEMENT + ei] += cost;
    }
    // UPDATE WEIGHTS after S summary

// For each feature group:
// 1. Calculate the actual win rate for each value
// 2. Compare with the expected (uniform) win rate
// 3. The feature that appears in wins MORE OFTEN than expected increases
// 4. Update using EMA and normalize the group mean to 1.0

    private static void updateWeights(long totalPoints, long totalSpent) {
        if (totalSpent == 0) return;
        double segROI = (double) totalPoints / totalSpent;
        globalEfficiency = segROI;

        int totalWins = 0;
        long totalWinSpent = 0;
        for (int i = IDX_AGE; i < IDX_AGE + 6; i++) {
            totalWins += segWins[i];
            totalWinSpent += segSpent[i];
        }

        if (totalWins == 0) {
            baseStake = Math.min(baseStake * 1.15, initialBudget * 0.0005);
            System.err.println("[WEIGHTS] No wins — raising baseStake=" + String.format("%.1f", baseStake));
            resetSegStats();
            return;
        }

        // Approximation of points for each feature: distribute totalPoints
// proportionally (segWins[idx] / cost), i.e. cost-effectiveness
        double pointsPerWin = (double) totalPoints / totalWins;

        updateGroupWeights(IDX_AGE,        6, totalWins, totalWinSpent, pointsPerWin, "AGE");
        updateGroupWeights(IDX_SUBSCRIBED, 2, totalWins, totalWinSpent, pointsPerWin, "SUB");
        updateGroupWeights(IDX_GENDER,     2, totalWins, totalWinSpent, pointsPerWin, "GEN");
        updateGroupWeights(IDX_CAT,        2, totalWins, totalWinSpent, pointsPerWin, "CAT");
        updateGroupWeights(IDX_INTEREST0,  2, totalWins, totalWinSpent, pointsPerWin, "INT");
        updateGroupWeights(IDX_ENGAGEMENT, 4, totalWins, totalWinSpent, pointsPerWin, "ENG");

        // Updating the base rate - very conservatively
        if (segROI > prevGlobalEff * 1.2) {
            baseStake = Math.min(baseStake * 1.05, initialBudget * 0.0005);
        } else if (segROI < prevGlobalEff * 0.8) {
            baseStake = Math.max(baseStake * 0.90, 5.0);
        }
        prevGlobalEff = segROI;
        resetSegStats();
    }

    private static void updateGroupWeights(int startIdx, int size,
                                           int totalWins, long totalWinSpent,
                                           double pointsPerWin,
                                           String groupName) {
        StringBuilder sb = new StringBuilder("[LEARN] ").append(groupName).append(": ");

        // Use cost-efficiency: (wins * pointsPerWin) / spent
        // A feature that is CHEAP wins many is good
        // A feature that is EXPENSIVE wins is bad (overpaying for garbage)

        double[] efficiency = new double[size];
        double sumEff = 0;
        for (int i = 0; i < size; i++) {
            int idx = startIdx + i;
            if (segWins[idx] > 0 && segSpent[idx] > 0) {
                efficiency[i] = (segWins[idx] * pointsPerWin) / segSpent[idx];
            } else {
                efficiency[i] = 0;
            }
            sumEff += efficiency[i];
        }

        for (int i = 0; i < size; i++) {
            int idx = startIdx + i;
            if (efficiency[i] == 0 || sumEff == 0) {
                // No data - very gently moving towards 1.0
                featureWeight[idx] += (1.0 - featureWeight[idx]) * EMA_ALPHA * 0.1;
                featureWeight[idx] = Math.max(0.1, featureWeight[idx]);
            } else {
                double signal    = (efficiency[i] / (sumEff / size)); // >1 if better than average
                double newWeight = featureWeight[idx] * signal;
                featureWeight[idx] = (1.0 - EMA_ALPHA) * featureWeight[idx] + EMA_ALPHA * newWeight;
                featureWeight[idx] = Math.max(0.1, Math.min(3.0, featureWeight[idx]));
            }
            sb.append((long)(featureWeight[idx]*100)/100.0);
            if (i < size - 1) sb.append(',');
        }

        // Normalize: group mean = 1.0
        double sum = 0;
        for (int i = 0; i < size; i++) sum += featureWeight[startIdx + i];
        double mean = sum / size;
        if (mean > 0.01) for (int i = 0; i < size; i++) featureWeight[startIdx + i] /= mean;

        if (roundNumber % 10000 == 0) {
            sb.append(" → ");
            for (int i = 0; i < size; i++) {
                sb.append((long)(featureWeight[startIdx + i]*100)/100.0);
                if (i < size - 1) sb.append(',');
            }
            System.err.println(sb.toString());
        }
    }

    private static void resetSegStats() {
        for (int i = 0; i < FEAT_COUNT; i++) { segWins[i] = 0; segSpent[i] = 0; }
    }


    // ANALYTICAL REPORT

    private static void printInsights() {
        String[] ageNames = {"13-17","18-24","25-34","35-44","45-54","55+"};
        int bestAge = 0; double bestAgeW = featureWeight[IDX_AGE];
        int worstAge = 0; double worstAgeW = featureWeight[IDX_AGE];
        for (int i = 1; i < 6; i++) {
            if (featureWeight[IDX_AGE+i] > bestAgeW)  { bestAgeW  = featureWeight[IDX_AGE+i]; bestAge  = i; }
            if (featureWeight[IDX_AGE+i] < worstAgeW) { worstAgeW = featureWeight[IDX_AGE+i]; worstAge = i; }
        }
        System.err.println("[INSIGHT] AGE: best=" + ageNames[bestAge]
                + "(" + (long)(bestAgeW*100)/100.0 + ")"
                + " worst=" + ageNames[worstAge]
                + "(" + (long)(worstAgeW*100)/100.0 + ")");
        System.err.println("[INSIGHT] SUB: Y=" + (long)(featureWeight[IDX_SUBSCRIBED+1]*100)/100.0
                + " N=" + (long)(featureWeight[IDX_SUBSCRIBED]*100)/100.0);
        System.err.println("[INSIGHT] CAT: match=" + (long)(featureWeight[IDX_CAT+1]*100)/100.0
                + " no=" + (long)(featureWeight[IDX_CAT]*100)/100.0);
        System.err.println("[INSIGHT] baseStake=" + (long)baseStake
                + " globalEff=" + globalEfficiency
                + " wra=" + winRateAdjuster);
    }

    private static double computeSkipThreshold() {
        return winRateAdjuster > 1.3 ? 0.25 : 0.40;
    }

    // I/O
    private static void writeBid(OutputStream out, long startBid, long maxBid) throws IOException {
        int pos = outBuf.length;
        outBuf[--pos] = '\n';
        long v = maxBid;
        do { outBuf[--pos] = (byte)('0' + (int)(v % 10)); v /= 10; } while (v > 0);
        outBuf[--pos] = ' ';
        v = startBid;
        do { outBuf[--pos] = (byte)('0' + (int)(v % 10)); v /= 10; } while (v > 0);
        out.write(outBuf, pos, outBuf.length - pos);
    }

    private static int readLine(InputStream in) throws IOException {
        while (true) {
            for (int i = 0; i < bufLen; i++) {
                if (buf[i] == '\n') {
                    int ll = i;
                    if (ll > 0 && buf[ll-1] == '\r') ll--;
                    System.arraycopy(buf, 0, lineBuf, 0, ll);
                    int tail = bufLen - i - 1;
                    if (tail > 0) System.arraycopy(buf, i+1, buf, 0, tail);
                    bufLen = tail;
                    return ll;
                }
            }
            if (bufLen >= buf.length) bufLen = 0;
            int n = in.read(buf, bufLen, buf.length - bufLen);
            if (n == -1) {
                if (bufLen > 0) {
                    int ll = bufLen;
                    if (ll > 0 && buf[ll-1] == '\r') ll--;
                    System.arraycopy(buf, 0, lineBuf, 0, ll);
                    bufLen = 0;
                    return ll;
                }
                return -1;
            }
            bufLen += n;
        }
    }

    private static int findValue(int lineLen, byte[] key) {
        int klen = key.length;
        outer:
        for (int i = 0; i <= lineLen - klen - 1; i++) {
            for (int j = 0; j < klen; j++) if (lineBuf[i+j] != key[j]) continue outer;
            if (lineBuf[i+klen] == '=') return i + klen + 1;
        }
        return -1;
    }

    private static long parseLongAt(int pos, int lineLen) {
        long val = 0;
        while (pos < lineLen && lineBuf[pos] >= '0' && lineBuf[pos] <= '9')
            val = val * 10 + (lineBuf[pos++] - '0');
        return val;
    }

    private static boolean isFinanceAt(int off, int len) {
        return len == 7
                && lineBuf[off]   == 'F' && lineBuf[off+1] == 'i'
                && lineBuf[off+2] == 'n' && lineBuf[off+3] == 'a'
                && lineBuf[off+4] == 'n' && lineBuf[off+5] == 'c'
                && lineBuf[off+6] == 'e';
    }

    private static int findValueEnd(int pos, int lineLen) {
        while (pos < lineLen && lineBuf[pos] != ',' && lineBuf[pos] != ';') pos++;
        return pos;
    }

    // Parsing
    private static void resetSlot() {
        catIsFinance = subscribedY = interest0Finance = false;
        viewCount = commentCount = 0;
        ageGroup = 0; gender = 0; bucketIndex = 3;
    }

    private static void parseVideoLine(int lineLen) {
        int pos;
        pos = findValue(lineLen, KEY_VCAT);
        if (pos >= 0) catIsFinance = isFinanceAt(pos, findValueEnd(pos, lineLen) - pos);
        pos = findValue(lineLen, KEY_VVIEW);
        if (pos >= 0) viewCount = parseLongAt(pos, lineLen);
        pos = findValue(lineLen, KEY_VCOMM);
        if (pos >= 0) commentCount = parseLongAt(pos, lineLen);
        pos = findValue(lineLen, KEY_VSUB);
        if (pos >= 0) subscribedY = lineBuf[pos] == 'Y';
        pos = findValue(lineLen, KEY_VAGE);
        if (pos >= 0) ageGroup = parseAgeGroup(pos);
        pos = findValue(lineLen, KEY_VGEN);
        if (pos >= 0) gender = (lineBuf[pos] == 'M') ? 0 : 1;
        pos = findValue(lineLen, KEY_VINT);
        if (pos >= 0) interest0Finance = isFinanceAt(pos, findValueEnd(pos, lineLen) - pos);
    }

    private static int parseAgeGroup(int pos) {
        if (pos + 1 >= lineBuf.length) return 0;
        int age = (lineBuf[pos] - '0') * 10 + (lineBuf[pos+1] - '0');
        if (age <= 13) return 0;
        if (age <= 18) return 1;
        if (age <= 25) return 2;
        if (age <= 35) return 3;
        if (age <= 45) return 4;
        return 5;
    }

    private static void classifyBucket() {
        double eng = commentCount / (double) Math.max(viewCount, 1);
        if      (catIsFinance && subscribedY && eng > 0.02) bucketIndex = 0;
        else if (catIsFinance || interest0Finance)           bucketIndex = 1;
        else if (subscribedY && eng > 0.01)                 bucketIndex = 2;
        else                                                 bucketIndex = 3;
    }

    // PACING
    private static void updatePacing() {
        if (roundNumber <= 0) { pacingMultiplier = 1.0; return; }
        // Target Spending: Evenly throughout the tournament
        double progress = (double) roundNumber / TOTAL_ROUNDS;
        double targetSpent = initialBudget * progress;
        double delta = (targetSpent > 0) ? (targetSpent - actualSpent) / targetSpent : 0.0;
        pacingMultiplier = Math.max(0.2, Math.min(2.0, 1.0 + delta * 0.5));
    }

    private static boolean isSniperMode() {
        return actualSpent >= (long)(initialBudget * SNIPER_THRESHOLD);
    }


    // WIN-RATE
    private static void checkWinRate() {
        if (totalLast50 < 50) return;
        double wr = winsLast50 / (double) totalLast50;
        // Target WR: 15-25%. Aggressively reduce if overpaying
        if      (wr < 0.05)  winRateAdjuster = Math.min(2.0, winRateAdjuster * 1.20);
        else if (wr < 0.10)  winRateAdjuster = Math.min(2.0, winRateAdjuster * 1.10);
        else if (wr > 0.50)  winRateAdjuster = Math.max(0.05, winRateAdjuster * 0.50);
        else if (wr > 0.35)  winRateAdjuster = Math.max(0.05, winRateAdjuster * 0.70);
        else if (wr > 0.25)  winRateAdjuster = Math.max(0.05, winRateAdjuster * 0.85);
        if (roundNumber % 5000 == 0)
            System.err.println("[WR] r=" + roundNumber + " wr=" + wr
                    + " adj=" + winRateAdjuster);
        winsLast50 = totalLast50 = 0;
    }

    // RATE CALCULATION
    private static final long[] bidResult = new long[2];

    private static long[] computeBid() {
        remainingBudget = initialBudget - actualSpent;
        if (remainingBudget <= 0) { bidResult[0] = bidResult[1] = 1; return bidResult; }

        double score = scoreSlot();
        double skipThreshold = computeSkipThreshold();
        long maxBid, startBid;

        // Hard cap on the bet based on budget pacing
        int remainingRounds = Math.max(1, TOTAL_ROUNDS - roundNumber);
        long hardCap = Math.max(1, remainingBudget / (remainingRounds / 3));

        // Bucket multiplier - garbage gets the minimum
        double bucketMult = BUCKET_MULT[bucketIndex];

        if (isSniperMode()) {
            if (score >= 1.5) {
                maxBid = (long)(baseStake * score * 0.3 * winRateAdjuster * bucketMult);
            } else if (score >= 0.8 && bucketIndex <= 1) {
                maxBid = (historicalMinWin != Long.MAX_VALUE) ? historicalMinWin + 1 : 2;
            } else {
                bidResult[0] = bidResult[1] = 1;
                return bidResult;
            }
            maxBid = Math.max(1, Math.min(maxBid, Math.min(hardCap, remainingBudget)));
            bidResult[0] = bidResult[1] = maxBid;
            return bidResult;
        }

        if (score < skipThreshold) {
            bidResult[0] = 1; bidResult[1] = 1;
            return bidResult;
        }

        maxBid = (long)(baseStake * score * pacingMultiplier * winRateAdjuster * bucketMult);
        maxBid = Math.max(1, Math.min(maxBid, Math.min(hardCap, remainingBudget)));

        // Top slots (score > 2.0 and premium bucket) - hit for sure
        if (score >= 2.0 && bucketIndex <= 1) {
            bidResult[0] = maxBid;
            bidResult[1] = maxBid;
            return bidResult;
        }

        double jitter = 0.03 + ((viewCount % 7 + commentCount % 8) / 100.0);
        startBid = Math.max(1, maxBid - (long)(maxBid * jitter));
        bidResult[0] = startBid;
        bidResult[1] = maxBid;
        return bidResult;
    }

    // PROCESSORS
    private static void processWin(int lineLen) {
        long cost = parseLongAt(2, lineLen);
        actualSpent += cost;
        remainingBudget = initialBudget - actualSpent;
        winsLast50++; totalLast50++;
        roundsSinceLastWin = 0;
        if (cost > 0 && cost < historicalMinWin) historicalMinWin = cost;
        if (earlyPhase) { earlyWins++; earlyTotal++; }
        recordWinFeatures(cost);
        if (roundNumber % 1000 == 0)
            System.err.println("[WIN] r=" + roundNumber + " bkt=" + bucketIndex
                    + " cost=" + cost + " rem=" + remainingBudget);
        roundNumber++;
        checkWinRate();
    }

    private static void processLoss() {
        totalLast50++;
        roundsSinceLastWin++;
        if (earlyPhase) earlyTotal++;
        if (roundNumber % 1000 == 0)
            System.err.println("[LOSS] r=" + roundNumber + " rem=" + remainingBudget);
        roundNumber++;
        checkWinRate();

        if (earlyPhase && earlyTotal >= 10) {
            earlyPhase = false;
            double wr = earlyTotal > 0 ? earlyWins / (double) earlyTotal : 0;
            if (wr < 0.20) {
                winRateAdjuster = Math.min(2.0, winRateAdjuster * 1.3);
                baseStake = Math.min(baseStake * 1.1, initialBudget * 0.0005);
                if (roundNumber % 5000 == 0)
                    System.err.println("[EARLY] WR=" + wr
                            + " wra=" + winRateAdjuster
                            + " baseStake=" + baseStake);
            }
        }
    }

    private static void processSummary(int lineLen) {
        int pos = 2;
        long points = parseLongAt(pos, lineLen);
        while (pos < lineLen && lineBuf[pos] != ' ') pos++;
        pos++;
        long spent = parseLongAt(pos, lineLen);
        System.err.println("[SUMMARY] r=" + roundNumber + " pts=" + points
                + " spent=" + spent
                + " ROI=" + (spent > 0 ? ((double) points / spent) : 0));
        updateWeights(points, spent);
        if (roundNumber % 10000 == 0) printInsights();
    }

    // MAIN is a strict finite state machine
    // Order: video → bet → W/L → (every 100) S
    public static void main(String[] args) {
        try {
            initialBudget   = Long.parseLong(args[0]);
            remainingBudget = initialBudget;
            baseStake       = Math.max(10.0, initialBudget / 50000.0);

            initWeights();
            resetSegStats();

            InputStream  in  = System.in;
            OutputStream out = System.out;

            System.err.println("[INIT] Budget=" + initialBudget
                    + " baseStake=" + baseStake);

            out.write(new byte[]{'F','i','n','a','n','c','e','\n'});
            out.flush();

            while (remainingBudget > 0) {

                // Step 1: Read the video string
                int lineLen = readLine(in);
                if (lineLen == -1) break;
                if (lineLen == 0 || lineBuf[0] != 'v') continue;

                resetSlot();
                parseVideoLine(lineLen);
                classifyBucket();
                updatePacing();

                long[] bid = computeBid();
                writeBid(out, bid[0], bid[1]);
                out.flush();

                // Step 2: Read W or L
                lineLen = readLine(in);
                if (lineLen == -1) break;
                if (lineLen > 0 && lineBuf[0] == 'W' && lineLen > 1 && lineBuf[1] == ' ') {
                    processWin(lineLen);
                } else if (lineLen > 0 && lineBuf[0] == 'L') {
                    processLoss();
                }

                // Step 3: Every 100 rounds read S
                if (roundNumber % 100 == 0 && roundNumber > 0) {
                    lineLen = readLine(in);
                    if (lineLen > 0 && lineBuf[0] == 'S' && lineLen > 1 && lineBuf[1] == ' ') {
                        processSummary(lineLen);
                    }
                }
            }

            System.err.println("[DONE] totalSpent=" + actualSpent + " rem=" + remainingBudget);
            System.err.flush();

        } catch (java.io.IOException e) {
            System.err.println("[DONE] totalSpent=" + actualSpent + " rem=" + remainingBudget
                    + " (stream closed at r=" + roundNumber + ")");
            System.err.flush();
        } catch (Exception e) {
            System.err.println("[ERROR] " + e);
            System.err.flush();
        }
    }
}
