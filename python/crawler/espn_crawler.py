from __future__ import annotations

import logging
import re
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass
from datetime import datetime
from typing import Any

import requests

log = logging.getLogger(__name__)

ESPN_API_BASE = "https://site.api.espn.com/apis/site/v2/sports/soccer"

LEAGUES = {
    "EPL": {"espn_code": "eng.1", "name": "Premier League"},
    "LALIGA": {"espn_code": "esp.1", "name": "La Liga"},
    "BUNDESLIGA": {"espn_code": "ger.1", "name": "Bundesliga"},
    "SERIEA": {"espn_code": "ita.1", "name": "Serie A"},
    "UCL": {"espn_code": "uefa.champions", "name": "Champions League"},
}


@dataclass(frozen=True)
class SeasonWindow:
    season_code: str
    label: str
    start_ymd: str
    end_ymd: str


def season_windows(last_n: int = 5, today: datetime | None = None) -> list[SeasonWindow]:
    today = today or datetime.utcnow()
    start_year = today.year if today.month >= 7 else today.year - 1

    windows: list[SeasonWindow] = []
    for year in range(start_year - (last_n - 1), start_year + 1):
        next_year = year + 1
        season_code = f"{str(year)[2:]}{str(next_year)[2:]}"
        windows.append(
            SeasonWindow(
                season_code=season_code,
                label=f"{year}-{str(next_year)[2:]}",
                start_ymd=f"{year}0801",
                end_ymd=f"{next_year}0630",
            )
        )
    return windows


class ESPNSoccerCrawler:
    def __init__(self, delay_seconds: float = 0.05, timeout_seconds: int = 30, max_workers: int = 8):
        self.headers = {
            "User-Agent": (
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
            ),
            "Accept": "application/json,text/plain,*/*",
            "Accept-Language": "en-US,en;q=0.9",
        }
        self.delay_seconds = delay_seconds
        self.timeout_seconds = timeout_seconds
        self.max_workers = max_workers

    def fetch_all(self, season_list: list[SeasonWindow] | None = None, league_filter: list[str] | None = None) -> list[dict[str, Any]]:
        season_list = season_list or season_windows()
        league_filter = set(league_filter or LEAGUES.keys())
        all_matches: list[dict[str, Any]] = []

        for league_code, league_info in LEAGUES.items():
            if league_code not in league_filter:
                continue
            for season in season_list:
                season_matches = self.fetch_season(league_code, league_info["espn_code"], season)
                all_matches.extend(season_matches)
                log.info("%s %s: %s matches", league_code, season.season_code, len(season_matches))

        return all_matches

    def fetch_season(self, league_code: str, espn_league_code: str, season: SeasonWindow) -> list[dict[str, Any]]:
        scoreboard = self._get_json(
            f"{ESPN_API_BASE}/{espn_league_code}/scoreboard",
            params={"dates": f"{season.start_ymd}-{season.end_ymd}", "limit": 500},
        )
        events = scoreboard.get("events", []) if isinstance(scoreboard, dict) else []
        event_ids = [str(event.get("id", "")).strip() for event in events if str(event.get("id", "")).strip()]

        results: list[dict[str, Any]] = []
        with ThreadPoolExecutor(max_workers=self.max_workers) as executor:
            future_map = {
                executor.submit(self._fetch_and_parse_event, league_code, season.season_code, espn_league_code, event_id): event_id
                for event_id in event_ids
            }
            for future in as_completed(future_map):
                event_id = future_map[future]
                try:
                    parsed = future.result()
                    if parsed:
                        results.append(parsed)
                except Exception as exc:
                    log.warning("Failed parsing %s/%s event=%s: %s", league_code, season.season_code, event_id, exc)
                if self.delay_seconds:
                    time.sleep(self.delay_seconds)

        return sorted(results, key=lambda item: item.get("matchDate", ""))

    def _fetch_and_parse_event(self, league_code: str, season_code: str, espn_league_code: str, event_id: str) -> dict[str, Any] | None:
        summary = self._get_json(
            f"{ESPN_API_BASE}/{espn_league_code}/summary",
            params={"event": event_id},
        )
        return self._parse_match_summary(league_code, season_code, summary)

    def _get_json(self, url: str, params: dict[str, Any] | None = None) -> dict[str, Any]:
        for attempt in range(3):
            try:
                response = requests.get(url, params=params, headers=self.headers, timeout=self.timeout_seconds)
                if response.status_code == 429:
                    time.sleep(2 ** attempt)
                    continue
                response.raise_for_status()
                data = response.json()
                if isinstance(data, dict):
                    return data
                return {}
            except Exception:
                if attempt == 2:
                    raise
                time.sleep(1 + attempt)
        return {}

    def _parse_match_summary(self, league_code: str, season_code: str, summary: dict[str, Any]) -> dict[str, Any] | None:
        if not isinstance(summary, dict):
            return None
        header = summary.get("header", {})
        competitions = header.get("competitions", [])
        if not competitions:
            return None

        competition = competitions[0]
        competitors = competition.get("competitors", [])
        if len(competitors) < 2:
            return None

        home = next((c for c in competitors if c.get("homeAway") == "home"), competitors[0])
        away = next((c for c in competitors if c.get("homeAway") == "away"), competitors[-1])

        match_date = competition.get("date")
        if not match_date:
            return None

        status = self._normalize_status(competition.get("status", {}).get("type", {}).get("name"))
        home_team_id = str(home.get("team", {}).get("id", "")).strip()
        away_team_id = str(away.get("team", {}).get("id", "")).strip()

        home_stats = self._parse_team_stats(summary.get("boxscore", {}).get("teams", []), "home")
        away_stats = self._parse_team_stats(summary.get("boxscore", {}).get("teams", []), "away")

        rosters = summary.get("rosters", [])
        home_players = self._parse_roster(rosters, "home")
        away_players = self._parse_roster(rosters, "away")

        key_events = self._parse_key_events(summary.get("keyEvents", []))
        commentary = self._parse_commentary(summary.get("commentary", []))
        standings = self._parse_standings(summary.get("standings"), home_team_id, away_team_id)
        recent_form = self._parse_recent_form(summary.get("boxscore", {}).get("form"), home_team_id, away_team_id)
        real_scorers = self._extract_real_scorers(rosters)
        odds = self._parse_odds(summary)

        home_score = self._to_int(home.get("score"))
        away_score = self._to_int(away.get("score"))

        return {
            "source": "espn",
            "espnEventId": str(header.get("id") or competition.get("id") or ""),
            "league": league_code,
            "leagueName": LEAGUES[league_code]["name"],
            "season": season_code,
            "matchDate": match_date,
            "status": status,
            "venue": {
                "name": summary.get("gameInfo", {}).get("venue", {}).get("fullName"),
                "city": summary.get("gameInfo", {}).get("venue", {}).get("address", {}).get("city"),
                "country": summary.get("gameInfo", {}).get("venue", {}).get("address", {}).get("country"),
            },
            "attendance": self._to_int(summary.get("gameInfo", {}).get("attendance")),
            "homeTeam": home.get("team", {}).get("displayName"),
            "awayTeam": away.get("team", {}).get("displayName"),
            "homeTeamId": home_team_id,
            "awayTeamId": away_team_id,
            "homeLogo": self._extract_logo(home.get("team", {})),
            "awayLogo": self._extract_logo(away.get("team", {})),
            "homeScore": home_score,
            "awayScore": away_score,
            "winner": (
                "HOME" if home_score is not None and away_score is not None and home_score > away_score else
                "AWAY" if home_score is not None and away_score is not None and away_score > home_score else
                "DRAW" if home_score is not None and away_score is not None else None
            ),
            "homeTeamStats": home_stats,
            "awayTeamStats": away_stats,
            "homePlayers": home_players,
            "awayPlayers": away_players,
            "keyEvents": key_events,
            "commentary": commentary,
            "odds": odds,
            "standings": standings,
            "recentForm": recent_form,
            "scorers": real_scorers,
        }

    def _normalize_status(self, raw: str | None) -> str:
        raw = (raw or "").upper()
        if raw in {"STATUS_FINAL", "FINAL", "FULL_TIME"}:
            return "FINISHED"
        if raw in {"STATUS_SCHEDULED", "SCHEDULED", "STATUS_POSTPONED"}:
            return "SCHEDULED"
        if raw in {"STATUS_IN_PROGRESS", "IN_PROGRESS", "STATUS_HALFTIME", "HALFTIME"}:
            return "LIVE"
        return "SCHEDULED"

    def _parse_team_stats(self, teams_boxscore: list[dict[str, Any]], side: str) -> dict[str, Any]:
        team_entry = next((t for t in teams_boxscore if t.get("homeAway") == side), {})
        stats = {}
        for item in team_entry.get("statistics", []):
            key = item.get("name")
            if not key:
                continue
            value = item.get("value")
            if value is None:
                value = self._coerce_number(item.get("displayValue"))
            stats[key] = value
        return stats

    def _parse_roster(self, rosters: list[dict[str, Any]], side: str) -> list[dict[str, Any]]:
        team_roster = next((r for r in rosters if r.get("homeAway") == side), {})
        players: list[dict[str, Any]] = []

        for entry in team_roster.get("roster", []):
            athlete = entry.get("athlete", {})
            athlete_id = str(athlete.get("id", "")).strip()
            stat_map: dict[str, Any] = {}
            for stat in entry.get("stats", []):
                key = stat.get("name")
                if not key:
                    continue
                stat_map[key] = stat.get("value", self._coerce_number(stat.get("displayValue")))

            players.append(
                {
                    "athleteId": athlete_id,
                    "name": athlete.get("displayName"),
                    "shortName": athlete.get("shortName"),
                    "position": entry.get("position", {}).get("abbreviation"),
                    "starter": bool(entry.get("starter")),
                    "subbedIn": bool(entry.get("subbedIn")),
                    "subbedOut": bool(entry.get("subbedOut")),
                    "minutesPlayed": self._infer_minutes(entry),
                    "imageUrl": self._player_image_url(athlete_id),
                    "stats": {
                        "goals": self._get_stat(stat_map, "totalGoals"),
                        "assists": self._get_stat(stat_map, "goalAssists"),
                        "shots": self._get_stat(stat_map, "totalShots"),
                        "shotsOnTarget": self._get_stat(stat_map, "shotsOnTarget"),
                        "accuratePasses": self._get_stat(stat_map, "accuratePasses"),
                        "totalPasses": self._get_stat(stat_map, "totalPasses"),
                        "passPct": self._get_stat(stat_map, "passPct"),
                        "effectiveTackles": self._get_stat(stat_map, "effectiveTackles"),
                        "interceptions": self._get_stat(stat_map, "interceptions"),
                        "effectiveClearance": self._get_stat(stat_map, "effectiveClearance"),
                        "blockedShots": self._get_stat(stat_map, "blockedShots"),
                        "yellowCards": self._get_stat(stat_map, "yellowCards"),
                        "redCards": self._get_stat(stat_map, "redCards"),
                        "foulsCommitted": self._get_stat(stat_map, "foulsCommitted"),
                        "foulsSuffered": self._get_stat(stat_map, "foulsSuffered"),
                        "offsides": self._get_stat(stat_map, "offsides"),
                        "saves": self._get_stat(stat_map, "saves"),
                        "goalsConceded": self._get_stat(stat_map, "goalsConceded"),
                        "shotsFaced": self._get_stat(stat_map, "shotsFaced"),
                    },
                    "rawStats": stat_map,
                    "plays": self._parse_player_plays(entry.get("plays", [])),
                }
            )
        return players

    def _parse_player_plays(self, plays: list[dict[str, Any]]) -> list[dict[str, Any]]:
        parsed = []
        for play in plays:
            minute = self._minute_from_clock(play.get("clock", {}).get("displayValue"))
            parsed.append(
                {
                    "minute": minute,
                    "scoringPlay": bool(play.get("scoringPlay")),
                    "substitution": bool(play.get("substitution")),
                    "yellowCard": bool(play.get("yellowCard")),
                    "redCard": bool(play.get("redCard")),
                    "penaltyKick": bool(play.get("penaltyKick")),
                    "ownGoal": bool(play.get("ownGoal")),
                    "didScore": bool(play.get("didScore")),
                }
            )
        return parsed

    def _extract_real_scorers(self, rosters: list[dict[str, Any]]) -> list[dict[str, Any]]:
        """rosters의 plays에서 실제 골 넣은 선수를 추출한다."""
        scorers = []
        for roster in rosters:
            side = roster.get("homeAway", "home")
            for entry in roster.get("roster", []):
                athlete = entry.get("athlete", {})
                name = athlete.get("displayName") or athlete.get("shortName")
                for play in entry.get("plays", []):
                    if not isinstance(play, dict):
                        continue
                    if play.get("scoringPlay") or play.get("didScore"):
                        clock = play.get("clock", {})
                        minute = self._minute_from_clock(
                            clock.get("displayValue") if isinstance(clock, dict) else str(clock)
                        )
                        scorers.append({
                            "name": name,
                            "minute": minute or 0,
                            "team": side,
                            "ownGoal": bool(play.get("ownGoal")),
                            "penalty": bool(play.get("penaltyKick")),
                        })
        scorers.sort(key=lambda s: s["minute"])
        return scorers

    def _parse_key_events(self, events: list[dict[str, Any]]) -> list[dict[str, Any]]:
        parsed = []
        for event in events:
            clock = event.get("clock", {})
            parsed.append(
                {
                    "text": event.get("text"),
                    "shortText": event.get("shortText"),
                    "type": event.get("type", {}).get("text"),
                    "minute": self._minute_from_clock(clock.get("displayValue")),
                    "homeScore": self._to_int(event.get("homeScore")),
                    "awayScore": self._to_int(event.get("awayScore")),
                }
            )
        return parsed

    def _parse_commentary(self, commentary: list[dict[str, Any]]) -> list[dict[str, Any]]:
        parsed = []
        for item in commentary[:80]:
            minute = self._minute_from_clock(item.get("displayTime") or item.get("time"))
            parsed.append(
                {
                    "minute": minute,
                    "text": item.get("text"),
                    "type": item.get("type"),
                }
            )
        return parsed

    def _parse_standings(self, standings_raw: Any, home_team_id: str, away_team_id: str) -> dict[str, Any]:
        """ESPN standings는 시즌에 따라 list 또는 dict 형태로 옴."""
        result: dict[str, Any] = {"home": {}, "away": {}}
        if not standings_raw:
            return result

        # 새 API 형태: {"fullViewLink": ..., "groups": [{"standings": {"entries": [...]}}]}
        if isinstance(standings_raw, dict):
            groups = standings_raw.get("groups", [])
            entries_list = []
            for group in groups:
                group_st = group.get("standings", {})
                if isinstance(group_st, dict):
                    entries_list.extend(group_st.get("entries", []))
                elif isinstance(group_st, list):
                    for sub in group_st:
                        if isinstance(sub, dict):
                            entries_list.extend(sub.get("entries", []))
        # 구 API 형태: [{"standings": [...]}]
        elif isinstance(standings_raw, list):
            entries_list = []
            for block in standings_raw:
                if not isinstance(block, dict):
                    continue
                for group in block.get("standings", []):
                    if isinstance(group, dict):
                        entries_list.extend(group.get("entries", []))
        else:
            return result

        for entry in entries_list:
            if not isinstance(entry, dict):
                continue
            team_id = str(entry.get("id", "")).strip()
            if team_id not in {home_team_id, away_team_id}:
                continue
            stats_map = {}
            for stat in entry.get("stats", []):
                if isinstance(stat, dict):
                    stats_map[stat.get("name")] = stat.get("value", self._coerce_number(stat.get("displayValue")))
            side = "home" if team_id == home_team_id else "away"
            result[side] = {"team": entry.get("team"), "stats": stats_map}
        return result

    def _parse_recent_form(self, form_raw: Any, home_team_id: str, away_team_id: str) -> dict[str, Any]:
        result: dict[str, Any] = {"home": [], "away": []}
        if not isinstance(form_raw, list):
            return result
        for item in form_raw:
            if not isinstance(item, dict):
                continue
            team_obj = item.get("team", {})
            team_id = str(team_obj.get("id", "") if isinstance(team_obj, dict) else "").strip()
            if team_id not in {home_team_id, away_team_id}:
                continue
            side = "home" if team_id == home_team_id else "away"
            result[side] = [
                {
                    "eventId": str(ev.get("id", "")),
                    "gameDate": ev.get("gameDate"),
                    "score": ev.get("score"),
                    "result": ev.get("gameResult"),
                    "competition": ev.get("competitionName"),
                    "opponent": ev.get("opponent", {}).get("displayName") if isinstance(ev.get("opponent"), dict) else None,
                }
                for ev in item.get("events", [])[:5]
                if isinstance(ev, dict)
            ]
        return result

    def _parse_odds(self, summary: dict[str, Any]) -> dict[str, Any]:
        odds_entries = summary.get("odds", []) or []
        first = odds_entries[0] if odds_entries else {}
        details = first.get("details", "") or first.get("summary", "")
        numeric_values = re.findall(r"\d+\.\d+|\d+", details)

        return {
            "provider": first.get("provider", {}).get("name"),
            "details": details,
            "home": self._coerce_number(numeric_values[0]) if len(numeric_values) > 0 else None,
            "draw": self._coerce_number(numeric_values[1]) if len(numeric_values) > 1 else None,
            "away": self._coerce_number(numeric_values[2]) if len(numeric_values) > 2 else None,
            "spread": first.get("spread"),
            "overUnder": first.get("overUnder"),
        }

    def _extract_logo(self, team_obj: dict[str, Any]) -> str | None:
        if team_obj.get("logo"):
            return team_obj["logo"]
        logos = team_obj.get("logos", [])
        if logos:
            return logos[0].get("href")
        return None

    def _infer_minutes(self, entry: dict[str, Any]) -> int | None:
        plays = entry.get("plays", [])
        sub_in_minute = None
        sub_out_minute = None
        for play in plays:
            if not play.get("substitution"):
                continue
            minute = self._minute_from_clock(play.get("clock", {}).get("displayValue"))
            if minute is None:
                continue
            if entry.get("subbedIn"):
                sub_in_minute = minute
            if entry.get("subbedOut"):
                sub_out_minute = minute

        if entry.get("starter"):
            return sub_out_minute or 90
        if entry.get("subbedIn"):
            return max(0, 90 - (sub_in_minute or 0))
        return 0 if not entry.get("active") else None

    def _minute_from_clock(self, clock: str | None) -> int | None:
        if not clock:
            return None
        match = re.search(r"(\d+)", str(clock))
        return int(match.group(1)) if match else None

    def _player_image_url(self, athlete_id: str) -> str | None:
        if not athlete_id:
            return None
        return f"https://a.espncdn.com/i/headshots/soccer/players/full/{athlete_id}.png"

    def _to_int(self, value: Any) -> int | None:
        if value is None or value == "":
            return None
        try:
            return int(float(value))
        except (TypeError, ValueError):
            return None

    def _coerce_number(self, value: Any) -> float | int | None:
        if value is None or value == "":
            return None
        if isinstance(value, (int, float)):
            return value
        text = str(value).strip().replace("%", "")
        try:
            number = float(text)
            return int(number) if number.is_integer() else number
        except ValueError:
            return None

    def _get_stat(self, stat_map: dict[str, Any], key: str) -> float | int:
        value = stat_map.get(key)
        return 0 if value is None else value
