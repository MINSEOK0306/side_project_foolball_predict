from __future__ import annotations

import argparse
import json
import logging
import unicodedata
from collections import defaultdict
from pathlib import Path
from typing import Any

from crawler.analyst_crawler import AnalystCrawler, AnalystTarget
from crawler.espn_crawler import ESPNSoccerCrawler, season_windows
from crawler.roster_crawler import RosterCrawler


logging.basicConfig(level=logging.INFO, format="[%(levelname)s] %(message)s")
log = logging.getLogger(__name__)

DATA_DIR = Path(__file__).parent / "data"


def normalize_team_name(raw: str | None) -> str | None:
    if not raw:
        return None

    name = " ".join(str(raw).split())
    ascii_name = unicodedata.normalize("NFKD", name).encode("ascii", "ignore").decode("ascii")

    mapping = {
        "Manchester City": "Man City",
        "Manchester United": "Man United",
        "Tottenham Hotspur": "Tottenham",
        "Brighton & Hove Albion": "Brighton",
        "Wolverhampton Wanderers": "Wolves",
        "Athletic Club": "Athletic Bilbao",
        "Atletico Madrid": "Atletico Madrid",
        "Atletico de Madrid": "Atletico Madrid",
        "Internazionale": "Inter",
        "Inter Milan": "Inter",
        "AC Milan": "Milan",
        "Borussia Monchengladbach": "Borussia M'Gladbach",
    }

    return mapping.get(name, mapping.get(ascii_name, name))


def build_team_feature_index(
    matches: list[dict[str, Any]],
    analyst_priors: dict[str, dict[str, Any]],
) -> dict[str, dict[str, Any]]:
    per_team: dict[str, dict[str, list[float]]] = defaultdict(
        lambda: defaultdict(lambda: defaultdict(list))
    )
    form_points: dict[str, dict[str, list[int]]] = defaultdict(lambda: defaultdict(list))

    for match in matches:
        if match.get("status") != "FINISHED":
            continue

        league_season = f"{match['league']}_{match['season']}"
        home = normalize_team_name(match.get("homeTeam"))
        away = normalize_team_name(match.get("awayTeam"))
        if not home or not away:
            continue

        home_score = match.get("homeScore") or 0
        away_score = match.get("awayScore") or 0
        home_stats = match.get("homeTeamStats", {}) or {}
        away_stats = match.get("awayTeamStats", {}) or {}

        _add_team_sample(per_team[league_season][home], home_score, away_score, home_stats, away_stats)
        _add_team_sample(per_team[league_season][away], away_score, home_score, away_stats, home_stats)

        form_points[league_season][home].append(3 if home_score > away_score else 1 if home_score == away_score else 0)
        form_points[league_season][away].append(3 if away_score > home_score else 1 if home_score == away_score else 0)

    result: dict[str, dict[str, Any]] = {}
    for league_season, teams in per_team.items():
        analyst = analyst_priors.get(league_season, {})
        analyst_avg_points = analyst.get("averagePoints", {})
        analyst_title = analyst.get("titleChance", {})
        analyst_top4 = analyst.get("top4Chance", {})
        analyst_releg = analyst.get("relegationChance", {})

        result[league_season] = {}
        for team, stats in teams.items():
            matches_played = len(stats["goalsFor"])
            if matches_played == 0:
                continue

            ppg = sum(form_points[league_season][team]) / matches_played
            avg_points = analyst_avg_points.get(team)
            title_chance = analyst_title.get(team)
            top4_chance = analyst_top4.get(team)
            relegation_chance = analyst_releg.get(team)

            strength_index = (
                (avg(stats["goalsFor"]) / 1.4) * 0.24
                + (max(0.3, 2.1 - avg(stats["goalsAgainst"])) / 1.4) * 0.16
                + (avg(stats["shots"]) / 14.0) * 0.12
                + (avg(stats["shotsOnTarget"]) / 5.0) * 0.10
                + (max(0.3, 16.0 - avg(stats["shotsAllowed"])) / 10.0) * 0.08
                + (max(0.3, 5.5 - avg(stats["shotsOnTargetAllowed"])) / 3.5) * 0.08
                + (avg(stats["possession"]) / 55.0) * 0.06
                + (avg(stats["passCompletion"]) / 85.0) * 0.05
                + (ppg / 2.0) * 0.06
                + ((avg_points or 50.0) / 75.0) * 0.05
            )

            result[league_season][team] = {
                "matchesPlayed": matches_played,
                "avgGoalsFor": round(avg(stats["goalsFor"]), 3),
                "avgGoalsAgainst": round(avg(stats["goalsAgainst"]), 3),
                "avgShots": round(avg(stats["shots"]), 3),
                "avgShotsOnTarget": round(avg(stats["shotsOnTarget"]), 3),
                "avgShotsAllowed": round(avg(stats["shotsAllowed"]), 3),
                "avgShotsOnTargetAllowed": round(avg(stats["shotsOnTargetAllowed"]), 3),
                "avgCorners": round(avg(stats["corners"]), 3),
                "avgCornersAgainst": round(avg(stats["cornersAgainst"]), 3),
                "avgPossession": round(avg(stats["possession"]), 3),
                "avgPassCompletion": round(avg(stats["passCompletion"]), 3),
                "avgFoulsCommitted": round(avg(stats["foulsCommitted"]), 3),
                "avgYellowCards": round(avg(stats["yellowCards"]), 3),
                "avgRedCards": round(avg(stats["redCards"]), 3),
                "avgOffsides": round(avg(stats["offsides"]), 3),
                "avgSaves": round(avg(stats["saves"]), 3),
                "avgTackles": round(avg(stats["tackles"]), 3),
                "avgInterceptions": round(avg(stats["interceptions"]), 3),
                "avgClearances": round(avg(stats["clearances"]), 3),
                "avgBlockedShots": round(avg(stats["blockedShots"]), 3),
                "shotAccuracy": round(avg(stats["shotAccuracy"]), 3),
                "cleanSheetRate": round(rate(stats["cleanSheets"], matches_played), 3),
                "winRate": round(rate(stats["wins"], matches_played), 3),
                "drawRate": round(rate(stats["draws"], matches_played), 3),
                "lossRate": round(rate(stats["losses"], matches_played), 3),
                "recentPointsPerGame": round(ppg, 3),
                "analystAveragePoints": avg_points,
                "analystTitleChance": title_chance,
                "analystTop4Chance": top4_chance,
                "analystRelegationChance": relegation_chance,
                "strengthIndex": round(strength_index, 4),
            }
    return result


def _add_team_sample(
    bucket: dict[str, list[float]],
    goals_for: int,
    goals_against: int,
    own_stats: dict[str, Any],
    opp_stats: dict[str, Any],
) -> None:
    bucket["goalsFor"].append(goals_for)
    bucket["goalsAgainst"].append(goals_against)
    bucket["shots"].append(number(own_stats.get("totalShots")))
    bucket["shotsOnTarget"].append(number(own_stats.get("shotsOnTarget")))
    bucket["shotsAllowed"].append(number(opp_stats.get("totalShots")))
    bucket["shotsOnTargetAllowed"].append(number(opp_stats.get("shotsOnTarget")))
    bucket["corners"].append(number(own_stats.get("wonCorners")))
    bucket["cornersAgainst"].append(number(opp_stats.get("wonCorners")))
    bucket["possession"].append(number(own_stats.get("possessionPct")))
    pass_pct = number(own_stats.get("passPct"))
    bucket["passCompletion"].append(pass_pct * 100 if pass_pct <= 1 else pass_pct)
    bucket["foulsCommitted"].append(number(own_stats.get("foulsCommitted")))
    bucket["yellowCards"].append(number(own_stats.get("yellowCards")))
    bucket["redCards"].append(number(own_stats.get("redCards")))
    bucket["offsides"].append(number(own_stats.get("offsides")))
    bucket["saves"].append(number(own_stats.get("saves")))
    bucket["tackles"].append(number(own_stats.get("effectiveTackles")))
    bucket["interceptions"].append(number(own_stats.get("interceptions")))
    bucket["clearances"].append(number(own_stats.get("effectiveClearance")))
    bucket["blockedShots"].append(number(own_stats.get("blockedShots")))
    shots = max(1.0, number(own_stats.get("totalShots")))
    bucket["shotAccuracy"].append(number(own_stats.get("shotsOnTarget")) / shots)
    bucket["cleanSheets"].append(1 if goals_against == 0 else 0)
    bucket["wins"].append(1 if goals_for > goals_against else 0)
    bucket["draws"].append(1 if goals_for == goals_against else 0)
    bucket["losses"].append(1 if goals_for < goals_against else 0)


def analyst_targets(leagues: list[str], seasons) -> list[AnalystTarget]:
    return [
        AnalystTarget(league=league, season_code=season.season_code, season_label=season.label)
        for league in leagues
        for season in seasons
    ]


def number(value: Any) -> float:
    try:
        if value is None or value == "":
            return 0.0
        return float(value)
    except (TypeError, ValueError):
        return 0.0


def avg(values: list[float]) -> float:
    return sum(values) / len(values) if values else 0.0


def rate(values: list[int], n: int) -> float:
    return (sum(values) / n) if n else 0.0


def write_json(filename: str, data: Any) -> None:
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    path = DATA_DIR / filename
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
    log.info("wrote %s", path)


def read_json(filename: str, fallback: Any) -> Any:
    path = DATA_DIR / filename
    if not path.exists():
        return fallback
    return json.loads(path.read_text(encoding="utf-8"))


def merge_matches(existing: list[dict[str, Any]], new_items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    by_id = {item.get("espnEventId"): item for item in existing if item.get("espnEventId")}
    for item in new_items:
        event_id = item.get("espnEventId")
        if event_id:
            by_id[event_id] = item
    merged = list(by_id.values())
    return sorted(merged, key=lambda item: (item.get("league", ""), item.get("season", ""), item.get("matchDate", "")))


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser()
    parser.add_argument("--league", action="append", choices=["EPL", "LALIGA", "BUNDESLIGA", "SERIEA", "UCL"])
    parser.add_argument("--season", action="append", help="e.g. 2526")
    parser.add_argument("--delay", type=float, default=0.05)
    parser.add_argument("--max-workers", type=int, default=8)
    parser.add_argument("--merge-existing", action="store_true")
    parser.add_argument("--skip-roster", action="store_true", help="Skip roster crawling")
    parser.add_argument("--roster-only", action="store_true", help="Only crawl rosters, skip match data")
    return parser.parse_args()


def main() -> None:
    args = parse_args()
    seasons = season_windows(last_n=5)
    if args.season:
      seasons = [season for season in seasons if season.season_code in set(args.season)]
    leagues = args.league or ["EPL", "LALIGA", "BUNDESLIGA", "SERIEA", "UCL"]

    # ── 로스터 크롤링 ──────────────────────────────────────────────────
    if not args.skip_roster:
        log.info("Collecting team rosters from ESPN...")
        roster_crawler = RosterCrawler(delay_seconds=0.15)
        rosters = roster_crawler.fetch_all()
        if args.merge_existing:
            existing = read_json("rosters.json", {})
            existing.update(rosters)
            rosters = existing
        write_json("rosters.json", rosters)
        log.info("Rosters done: %d teams", len(rosters))

    if args.roster_only:
        log.info("--roster-only: stopping after roster crawl.")
        return

    # ── 경기 데이터 크롤링 ─────────────────────────────────────────────
    espn = ESPNSoccerCrawler(delay_seconds=args.delay, max_workers=args.max_workers)
    analyst = AnalystCrawler()

    log.info("Collecting ESPN match data for leagues=%s seasons=%s", leagues, [season.season_code for season in seasons])
    matches = espn.fetch_all(seasons, leagues)
    if args.merge_existing:
        matches = merge_matches(read_json("espn_matches.json", []), matches)

    log.info("Collecting The Analyst priors...")
    priors = analyst.fetch_all(analyst_targets(leagues, seasons))
    if args.merge_existing:
        merged_priors = read_json("analyst_priors.json", {})
        merged_priors.update(priors)
        priors = merged_priors

    log.info("Building aggregated team feature index...")
    feature_index = build_team_feature_index(matches, priors)

    write_json("espn_matches.json", matches)
    write_json("analyst_priors.json", priors)
    write_json("team_feature_index.json", feature_index)
    log.info("done: matches=%s priors=%s indexes=%s", len(matches), len(priors), len(feature_index))


if __name__ == "__main__":
    main()
