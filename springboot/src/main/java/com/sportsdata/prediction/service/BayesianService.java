package com.sportsdata.prediction.service;

import org.springframework.stereotype.Service;

/**
 * Bayesian Poisson 승부예측 서비스
 *
 * 수학적 배경
 * -----------
 *  Prior    : λ ~ Gamma(α₀, β₀)
 *               α₀ = avg_scored × games_played
 *               β₀ = games_played
 *  Likelihood: Goals ~ Poisson(λ × t/90)
 *  Posterior : λ|data ~ Gamma(α₀ + k, β₀ + t/90)
 *  E[λ|data] = (α₀ + k) / (β₀ + t/90)
 *
 *  포아송과의 차이: λ가 고정값이 아닌 분포 → 불확실성 반영
 *  초반 골은 약한 증거, 후반 골은 강한 증거로 업데이트
 */
@Service
public class BayesianService {

    private static final int    MAX_GOALS  = 12;
    private static final double HOME_ADV   = 1.25;
    private static final double MIN_LAMBDA = 0.01;

    // ─── λ 계산 ─────────────────────────────────────────────────────

    /**
     * Gamma 사후분포 평균 E[λ|data] 계산
     *
     * @param avgScored    팀 평균 득점 (사전분포 mean)
     * @param gamesPlayed  누적 경기수 (prior 강도)
     * @param goalsObserved 이 경기에서 현재까지 득점
     * @param elapsedRatio  경과 시간 / 90 (0.0 ~ 1.0)
     */
    public double posteriorLambda(double avgScored, int gamesPlayed,
                                  int goalsObserved, double elapsedRatio) {
        double alpha0 = avgScored * gamesPlayed;   // shape
        double beta0  = gamesPlayed;               // rate
        double alphaN = alpha0 + goalsObserved;    // 사후 shape
        double betaN  = beta0  + elapsedRatio;     // 사후 rate
        return alphaN / betaN;
    }

    /**
     * 홈/원정 기대 득점(λ) 계산
     * — 경기 전: elapsedRatio=0, goalsObserved=0
     * — 경기 중: elapsedRatio > 0, goalsObserved 실제 관측 골
     *
     * Returns: [homeLambda, awayLambda]  (남은 시간 기준)
     */
    public double[] computeLambdas(
        double homeAvgScored,  double homeAvgConceded, int homeGames,
        double awayAvgScored,  double awayAvgConceded, int awayGames,
        double leagueAvgGoals,
        int homeGoalsObserved, int awayGoalsObserved,
        double elapsedRatio,   double timeRemainingRatio
    ) {
        if (leagueAvgGoals <= 0) leagueAvgGoals = 1.35;

        // 팀 공격/수비력 지수
        double homeAtt = homeAvgScored   / leagueAvgGoals;
        double homeDef = homeAvgConceded / leagueAvgGoals;
        double awayAtt = awayAvgScored   / leagueAvgGoals;
        double awayDef = awayAvgConceded / leagueAvgGoals;

        double homeLamFull, awayLamFull;

        if (elapsedRatio > 0) {
            // 베이즈 사후 평균으로 λ 업데이트
            double postH = posteriorLambda(homeAvgScored, homeGames,
                                           homeGoalsObserved, elapsedRatio);
            double postA = posteriorLambda(awayAvgScored, awayGames,
                                           awayGoalsObserved, elapsedRatio);
            homeLamFull = postH * HOME_ADV * awayDef;
            awayLamFull = postA * homeDef;
        } else {
            homeLamFull = leagueAvgGoals * homeAtt * awayDef * HOME_ADV;
            awayLamFull = leagueAvgGoals * awayAtt * homeDef;
        }

        return new double[]{
            Math.max(homeLamFull * timeRemainingRatio, MIN_LAMBDA),
            Math.max(awayLamFull * timeRemainingRatio, MIN_LAMBDA)
        };
    }

    // ─── 확률 계산 ──────────────────────────────────────────────────

    /**
     * 경기 전 승/무/패 확률 [%]
     */
    public double[] preMatchProb(
        double homeAvgScored, double homeAvgConceded, int homeGames,
        double awayAvgScored, double awayAvgConceded, int awayGames,
        double leagueAvg
    ) {
        double[] lams = computeLambdas(
            homeAvgScored, homeAvgConceded, homeGames,
            awayAvgScored, awayAvgConceded, awayGames,
            leagueAvg, 0, 0, 0.0, 1.0
        );
        return winDrawLoss(lams[0], lams[1]);
    }

    /**
     * 경기 중 실시간 확률 [%] — 현재 스코어 + 베이즈 업데이트
     */
    public double[] inGameProb(
        double homeAvgScored, double homeAvgConceded, int homeGames,
        double awayAvgScored, double awayAvgConceded, int awayGames,
        double leagueAvg,
        int currentMinute, int homeScore, int awayScore
    ) {
        int remaining     = Math.max(90 - currentMinute, 0);
        double elapsed    = Math.min(currentMinute, 90) / 90.0;
        double timeRatio  = remaining / 90.0;

        double[] lams = computeLambdas(
            homeAvgScored, homeAvgConceded, homeGames,
            awayAvgScored, awayAvgConceded, awayGames,
            leagueAvg, homeScore, awayScore, elapsed, timeRatio
        );

        // 현재 스코어 기반 나머지 경기 확률
        double hw = 0, d = 0, aw = 0;
        for (int addH = 0; addH <= MAX_GOALS; addH++) {
            double ph = poissonPmf(addH, lams[0]);
            if (ph < 1e-9) continue;
            for (int addA = 0; addA <= MAX_GOALS; addA++) {
                double pa = poissonPmf(addA, lams[1]);
                if (pa < 1e-9) continue;
                double p  = ph * pa;
                int fh = homeScore + addH, fa = awayScore + addA;
                if      (fh > fa) hw += p;
                else if (fh == fa) d  += p;
                else               aw += p;
            }
        }
        double total = hw + d + aw;
        if (total <= 0) return new double[]{33.3, 33.3, 33.3};
        return new double[]{round(hw/total*100), round(d/total*100), round(aw/total*100)};
    }

    // ─── 수치 헬퍼 ──────────────────────────────────────────────────

    public double poissonPmf(int k, double lambda) {
        if (lambda <= 0) return k == 0 ? 1.0 : 0.0;
        double logP = -lambda;
        for (int i = 1; i <= k; i++) logP += Math.log(lambda) - Math.log(i);
        return Math.exp(logP);
    }

    private double[] winDrawLoss(double homeLam, double awayLam) {
        double hw = 0, d = 0, aw = 0;
        for (int i = 0; i <= MAX_GOALS; i++) {
            double pi = poissonPmf(i, homeLam);
            for (int j = 0; j <= MAX_GOALS; j++) {
                double pj = poissonPmf(j, awayLam);
                double p  = pi * pj;
                if      (i > j) hw += p;
                else if (i == j) d  += p;
                else             aw += p;
            }
        }
        double t = hw + d + aw;
        return new double[]{round(hw/t*100), round(d/t*100), round(aw/t*100)};
    }

    private double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
