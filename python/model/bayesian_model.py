"""
Bayesian Poisson 승부예측 모델
===============================

수학적 배경
-----------
축구 득점은 포아송 분포를 따른다 (Dixon & Coles 1997).
단, λ(기대득점)의 불확실성을 명시적으로 모델링하기 위해
켤레사전분포(Conjugate Prior)인 Gamma를 사용한다.

  Prior    : λ ~ Gamma(α₀, β₀)
               α₀ = 팀의 역사적 평균득점 × 경기수
               β₀ = 경기수
  Likelihood: Goals ~ Poisson(λ × 시간비율)
  Posterior : λ|data ~ Gamma(α₀ + 관측골, β₀ + 경과시간/90)

  사후 평균: E[λ|data] = (α₀ + k) / (β₀ + t/90)

포아송과의 차이
--------------
  포아송: λ는 고정 → 골이 들어가도 λ 변화 없음
  베이즈: λ는 분포 → 골이 들어갈수록 신뢰구간이 좁아지며 λ 업데이트
  효과:   경기 초반 골은 약한 증거, 후반 골일수록 강한 증거

홈어드밴티지 & 팀 공격/수비력 보정 (Dixon-Coles 방식)
--------------------------------------------------
  공격력  = 팀 평균득점 / 리그 평균득점
  수비력  = 팀 평균실점 / 리그 평균득점   (낮을수록 수비 강함)
  λ_home = 리그평균 × 홈공격력 × 원정수비력 × HOME_ADV
  λ_away = 리그평균 × 원정공격력 × 홈수비력
"""

from __future__ import annotations
import math
from dataclasses import dataclass, field
from typing import Optional

MAX_GOALS    = 12    # 결합분포 계산 최대 골 수
HOME_ADV     = 1.25  # 홈 어드밴티지 계수
MIN_LAMBDA   = 0.01


# ──────────────────────────────────────────────────────────────────────
# 데이터 클래스
# ──────────────────────────────────────────────────────────────────────

@dataclass
class TeamPrior:
    """팀의 시즌 누적 통계 → 사전분포 파라미터"""
    name: str
    avg_scored:   float   # 경기당 평균 득점
    avg_conceded: float   # 경기당 평균 실점
    games_played: int     # 경기수 (prior 강도)

    @property
    def alpha_attack(self) -> float:
        """공격력 사전분포 형태(shape) α₀ = 평균득점 × 경기수"""
        return max(self.avg_scored * self.games_played, 0.5)

    @property
    def beta_prior(self) -> float:
        """사전분포 비율(rate) β₀ = 경기수"""
        return max(float(self.games_played), 1.0)


@dataclass
class MatchPrediction:
    """예측 결과"""
    home_win:    float
    draw:        float
    away_win:    float
    home_lambda: float
    away_lambda: float
    # 베이즈 추가 정보
    home_lambda_lower: float = 0.0   # 95% 신뢰구간 하한
    home_lambda_upper: float = 0.0
    away_lambda_lower: float = 0.0
    away_lambda_upper: float = 0.0
    explanation: str = ""

    def to_dict(self) -> dict:
        return {
            "homeWin":          round(self.home_win * 100, 2),
            "draw":             round(self.draw     * 100, 2),
            "awayWin":          round(self.away_win * 100, 2),
            "homeLambda":       round(self.home_lambda, 3),
            "awayLambda":       round(self.away_lambda, 3),
            "homeLambdaCI":     [round(self.home_lambda_lower, 3),
                                 round(self.home_lambda_upper, 3)],
            "awayLambdaCI":     [round(self.away_lambda_lower, 3),
                                 round(self.away_lambda_upper, 3)],
            "explanation":      self.explanation,
        }


# ──────────────────────────────────────────────────────────────────────
# 수치 계산 헬퍼
# ──────────────────────────────────────────────────────────────────────

def _log_poisson_pmf(k: int, lam: float) -> float:
    """로그 포아송 PMF (오버플로우 방지)"""
    if lam <= 0:
        return 0.0 if k == 0 else -math.inf
    return -lam + k * math.log(lam) - sum(math.log(i) for i in range(1, k + 1))


def _poisson_pmf(k: int, lam: float) -> float:
    return math.exp(_log_poisson_pmf(k, lam))


def _gamma_credible_interval(alpha: float, beta: float, level: float = 0.95) -> tuple[float, float]:
    """Gamma 분포의 신뢰구간 (chi-squared 근사)"""
    from scipy import stats as st
    try:
        lo = st.gamma.ppf((1 - level) / 2, a=alpha, scale=1 / beta)
        hi = st.gamma.ppf((1 + level) / 2, a=alpha, scale=1 / beta)
        return lo, hi
    except Exception:
        mean = alpha / beta
        return mean * 0.5, mean * 1.5


def _win_draw_loss(home_lam: float, away_lam: float) -> tuple[float, float, float]:
    """포아송 결합분포로 승/무/패 확률 계산"""
    hw = draw = aw = 0.0
    for i in range(MAX_GOALS + 1):
        ph = _poisson_pmf(i, home_lam)
        if ph < 1e-9:
            continue
        for j in range(MAX_GOALS + 1):
            pa = _poisson_pmf(j, away_lam)
            if pa < 1e-9:
                continue
            p = ph * pa
            if   i > j: hw   += p
            elif i == j: draw += p
            else:        aw   += p
    total = hw + draw + aw
    return hw / total, draw / total, aw / total


# ──────────────────────────────────────────────────────────────────────
# 핵심 모델 클래스
# ──────────────────────────────────────────────────────────────────────

class BayesianMatchModel:
    """
    베이즈 기반 축구 경기 승부 예측 모델

    사용법:
        model = BayesianMatchModel(league_avg_goals=2.7)
        prior = model.pre_match(home_prior, away_prior)
        live  = model.in_game(home_prior, away_prior, minute=60,
                              home_goals=1, away_goals=0,
                              home_observed=1, away_observed=0)
    """

    def __init__(self, league_avg_goals: float = 2.7):
        self.league_avg = league_avg_goals / 2  # 팀당 평균 (홈+원정 / 2)

    def _compute_lambdas(
        self,
        home: TeamPrior,
        away: TeamPrior,
        time_ratio: float = 1.0,   # 남은 시간 / 90
        home_goals_seen: int = 0,  # 경기 중 현재까지 홈 득점
        away_goals_seen: int = 0,  # 경기 중 현재까지 원정 득점
        elapsed_ratio:  float = 0.0,  # 경과 시간 / 90
    ) -> tuple[float, float, float, float]:
        """
        베이즈 사후분포 기반 λ 계산

        Returns:
            (home_lambda, away_lambda, home_posterior_mean, away_posterior_mean)
        """
        # Dixon-Coles 공격/수비력
        lav = self.league_avg if self.league_avg > 0 else 1.3
        home_att = home.avg_scored   / lav
        home_def = home.avg_conceded / lav
        away_att = away.avg_scored   / lav
        away_def = away.avg_conceded / lav

        # 경기 전 기대득점 (경기 전체 90분 기준)
        base_home = lav * home_att * away_def * HOME_ADV
        base_away = lav * away_att * home_def

        # 베이즈 업데이트: Gamma 사후분포
        # α_post = α₀ + 관측골,  β_post = β₀ + 경과시간비율
        if elapsed_ratio > 0:
            # 홈팀 λ 사후평균
            alpha_h = home.alpha_attack + home_goals_seen
            beta_h  = home.beta_prior   + elapsed_ratio
            # 원정팀 λ 사후평균
            alpha_a = away.alpha_attack + away_goals_seen
            beta_a  = away.beta_prior   + elapsed_ratio

            # 사후 λ (경기 전체 90분 환산)
            lam_h_full = (alpha_h / beta_h) * (HOME_ADV * away_def)
            lam_a_full = (alpha_a / beta_a) * (home_def)

            # 남은 시간에 기대되는 골수
            home_lam = max(lam_h_full * time_ratio, MIN_LAMBDA)
            away_lam = max(lam_a_full * time_ratio, MIN_LAMBDA)
            return home_lam, away_lam, alpha_h / beta_h, alpha_a / beta_a
        else:
            # 경기 전 → 사전분포 평균
            home_lam = max(base_home * time_ratio, MIN_LAMBDA)
            away_lam = max(base_away * time_ratio, MIN_LAMBDA)
            return home_lam, away_lam, base_home, base_away

    def pre_match(self, home: TeamPrior, away: TeamPrior) -> MatchPrediction:
        """경기 전 승부 확률"""
        home_lam, away_lam, _, _ = self._compute_lambdas(home, away)
        hw, d, aw = _win_draw_loss(home_lam, away_lam)

        # 신뢰구간 (사전분포 기반)
        h_lo, h_hi = _gamma_credible_interval(home.alpha_attack, home.beta_prior)
        a_lo, a_hi = _gamma_credible_interval(away.alpha_attack, away.beta_prior)

        return MatchPrediction(
            home_win=hw, draw=d, away_win=aw,
            home_lambda=home_lam, away_lambda=away_lam,
            home_lambda_lower=h_lo * HOME_ADV, home_lambda_upper=h_hi * HOME_ADV,
            away_lambda_lower=a_lo,            away_lambda_upper=a_hi,
            explanation=(
                f"Prior: {home.name} α={home.alpha_attack:.1f}/β={home.beta_prior:.0f} "
                f"→ E[λ]={home_lam:.2f} | "
                f"{away.name} E[λ]={away_lam:.2f}"
            )
        )

    def in_game(
        self,
        home: TeamPrior,
        away: TeamPrior,
        minute: int,
        home_score: int,
        away_score: int,
        home_goals_this_match: int,
        away_goals_this_match: int,
    ) -> MatchPrediction:
        """
        경기 중 실시간 확률 갱신

        Parameters:
            minute                  현재 경과 분 (0~90)
            home_score / away_score 현재 스코어 (이미 들어간 골)
            home_goals_this_match   홈팀이 이 경기에서 넣은 골 (= home_score)
            away_goals_this_match   원정팀이 이 경기에서 넣은 골 (= away_score)
        """
        elapsed_ratio  = min(minute, 90) / 90.0
        remaining_mins = max(90 - minute, 0)
        time_ratio     = remaining_mins / 90.0

        home_lam, away_lam, h_post_mean, a_post_mean = self._compute_lambdas(
            home, away,
            time_ratio     = time_ratio,
            home_goals_seen = home_goals_this_match,
            away_goals_seen = away_goals_this_match,
            elapsed_ratio  = elapsed_ratio,
        )

        # 현재 스코어 기준 남은 경기 확률 계산
        hw = d = aw = 0.0
        for add_h in range(MAX_GOALS + 1):
            ph = _poisson_pmf(add_h, home_lam)
            if ph < 1e-9:
                continue
            for add_a in range(MAX_GOALS + 1):
                pa = _poisson_pmf(add_a, away_lam)
                if pa < 1e-9:
                    continue
                p = ph * pa
                fh = home_score + add_h
                fa = away_score + add_a
                if   fh > fa: hw += p
                elif fh == fa: d  += p
                else:         aw += p

        total = hw + d + aw
        if total > 0:
            hw, d, aw = hw / total, d / total, aw / total

        # 사후분포 신뢰구간
        alpha_h = home.alpha_attack + home_goals_this_match
        beta_h  = home.beta_prior   + elapsed_ratio
        alpha_a = away.alpha_attack + away_goals_this_match
        beta_a  = away.beta_prior   + elapsed_ratio
        h_lo, h_hi = _gamma_credible_interval(alpha_h, beta_h)
        a_lo, a_hi = _gamma_credible_interval(alpha_a, beta_a)

        leader = ("홈" if home_score > away_score else
                  ("무" if home_score == away_score else "원정"))
        return MatchPrediction(
            home_win=hw, draw=d, away_win=aw,
            home_lambda=home_lam, away_lambda=away_lam,
            home_lambda_lower=h_lo, home_lambda_upper=h_hi,
            away_lambda_lower=a_lo, away_lambda_upper=a_hi,
            explanation=(
                f"{minute}분 {home.name} {home_score}:{away_score} {away.name} "
                f"({leader} 리드) | "
                f"베이즈 사후: λ홈={home_lam:.2f}[{h_lo:.2f},{h_hi:.2f}] "
                f"λ원정={away_lam:.2f}[{a_lo:.2f},{a_hi:.2f}] "
                f"| 잔여 {remaining_mins}분"
            )
        )

    def timeline(
        self,
        home: TeamPrior,
        away: TeamPrior,
        goal_events: list[dict],   # [{"minute":23,"team":"home"}, ...]
    ) -> list[dict]:
        """경기 타임라인 전체 확률 변화 (5분 간격)"""
        snapshots = []
        home_score = away_score = 0
        goal_by_min: dict[int, list[str]] = {}
        for ev in goal_events:
            goal_by_min.setdefault(ev["minute"], []).append(ev["team"])

        for minute in range(0, 91, 5):
            for m in range(max(0, minute - 4), minute + 1):
                for team in goal_by_min.get(m, []):
                    if team == "home":
                        home_score += 1
                    else:
                        away_score += 1

            if minute == 0:
                pred = self.pre_match(home, away)
            else:
                pred = self.in_game(
                    home, away, minute,
                    home_score, away_score,
                    home_score, away_score,
                )

            snap = pred.to_dict()
            snap["minute"]        = minute
            snap["homeScore"]     = home_score
            snap["awayScore"]     = away_score
            snapshots.append(snap)

        return snapshots


# ──────────────────────────────────────────────────────────────────────
# 팀 통계 → TeamPrior 변환 헬퍼
# ──────────────────────────────────────────────────────────────────────

def build_prior(team_stats: dict, team_name: str,
                fallback_avg: float = 1.3) -> TeamPrior:
    s = team_stats.get(team_name)
    if s:
        return TeamPrior(
            name=team_name,
            avg_scored   = s["avgScored"],
            avg_conceded = s["avgConceded"],
            games_played = s["gamesPlayed"],
        )
    return TeamPrior(
        name=team_name,
        avg_scored   = fallback_avg,
        avg_conceded = fallback_avg,
        games_played = 5,
    )


# ──────────────────────────────────────────────────────────────────────
# 빠른 테스트
# ──────────────────────────────────────────────────────────────────────
if __name__ == "__main__":
    model = BayesianMatchModel(league_avg_goals=2.7)

    mc = TeamPrior("Man City",  avg_scored=2.5, avg_conceded=0.9, games_played=30)
    ar = TeamPrior("Arsenal",   avg_scored=2.1, avg_conceded=1.0, games_played=30)

    print("=== 경기 전 ===")
    pre = model.pre_match(mc, ar)
    print(pre.to_dict())

    print("\n=== 23분 홈 1:0 ===")
    live = model.in_game(mc, ar, 23, 1, 0, 1, 0)
    print(live.to_dict())

    print("\n=== 67분 무 1:1 ===")
    live2 = model.in_game(mc, ar, 67, 1, 1, 1, 1)
    print(live2.to_dict())

    print("\n=== 타임라인 (주요 지점) ===")
    tl = model.timeline(mc, ar, [{"minute": 23, "team": "home"},
                                   {"minute": 67, "team": "away"}])
    for s in tl:
        if s["minute"] in [0, 25, 45, 70, 90]:
            print(f"  {s['minute']}분 ({s['homeScore']}:{s['awayScore']}) "
                  f"홈승 {s['homeWin']}% 무 {s['draw']}% 원정 {s['awayWin']}%")
