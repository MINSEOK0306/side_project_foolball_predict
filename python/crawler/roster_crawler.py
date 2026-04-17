"""
ESPN 선수 로스터 크롤러
- EPL, La Liga, Bundesliga, Serie A, UCL 전 팀 현재 시즌 로스터 수집
- 선수명, 포지션, 출장수, 골, 어시스트, 경고/퇴장 카드 포함
"""
from __future__ import annotations

import logging
import time
from typing import Any

import requests

log = logging.getLogger(__name__)

ESPN_API_BASE = "https://site.api.espn.com/apis/site/v2/sports/soccer"

# 리그 코드 → ESPN 코드
LEAGUE_ESPN_CODES: dict[str, str] = {
    "EPL":        "eng.1",
    "LALIGA":     "esp.1",
    "BUNDESLIGA": "ger.1",
    "SERIEA":     "ita.1",
    "UCL":        "uefa.champions",
}

# ESPN 포지션 코드 → 내부 포지션
_POS_MAP: dict[str, str] = {
    "GK": "GK", "G": "GK",
    "CB": "DF", "LB": "DF", "RB": "DF", "LWB": "DF", "RWB": "DF",
    "SW": "DF", "D": "DF", "WB": "DF",
    "CM": "MF", "CDM": "MF", "CAM": "MF", "DM": "MF",
    "LM": "MF", "RM": "MF", "M": "MF", "AM": "MF",
    "LW": "FW", "RW": "FW", "ST": "FW", "CF": "FW",
    "SS": "FW", "F": "FW", "ATT": "FW",
}


class RosterCrawler:
    def __init__(self, delay_seconds: float = 0.15, timeout: int = 30):
        self.delay = delay_seconds
        self.timeout = timeout
        self.session = requests.Session()
        self.session.headers.update({
            "User-Agent": (
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
            ),
            "Accept": "application/json,*/*",
            "Accept-Language": "en-US,en;q=0.9",
        })

    # ── 공개 API ────────────────────────────────────────────────────────

    def fetch_all(self) -> dict[str, list[dict[str, Any]]]:
        """전 리그 팀 로스터를 수집해 {팀명: [선수 dict, ...]} 형태로 반환."""
        result: dict[str, list[dict[str, Any]]] = {}
        seen: set[str] = set()

        for league_key, espn_code in LEAGUE_ESPN_CODES.items():
            log.info("Fetching teams for %s (%s)...", league_key, espn_code)
            try:
                teams = self._fetch_teams(espn_code)
            except Exception as exc:
                log.error("  Team list failed (%s): %s", league_key, exc)
                continue

            log.info("  %d teams found", len(teams))
            for team in teams:
                name = team["name"]
                tid  = team["id"]
                if name in seen:
                    continue
                seen.add(name)

                roster = self._fetch_roster(espn_code, tid, name)
                if roster:
                    result[name] = roster
                    log.info("  [%s] %d players", name, len(roster))
                time.sleep(self.delay)

        log.info("Total teams with roster data: %d", len(result))
        return result

    # ── 내부 메서드 ─────────────────────────────────────────────────────

    def _fetch_teams(self, espn_code: str) -> list[dict[str, Any]]:
        url  = f"{ESPN_API_BASE}/{espn_code}/teams"
        data = self._get(url)
        teams: list[dict[str, Any]] = []
        for sport in data.get("sports", []):
            for league in sport.get("leagues", []):
                for entry in league.get("teams", []):
                    t = entry.get("team", {})
                    teams.append({
                        "id":   t.get("id", ""),
                        "name": t.get("displayName") or t.get("name", ""),
                    })
        return teams

    def _fetch_roster(
        self, espn_code: str, team_id: str, team_name: str
    ) -> list[dict[str, Any]]:
        url = f"{ESPN_API_BASE}/{espn_code}/teams/{team_id}/roster"
        try:
            data = self._get(url)
        except Exception as exc:
            log.warning("  Roster fetch failed [%s]: %s", team_name, exc)
            return []

        players: list[dict[str, Any]] = []

        # ESPN 로스터 API 응답 형식: {"athletes": [...]} or {"team": {...}, "athletes": [...]}
        athletes = data.get("athletes", [])
        if not athletes:
            # 일부 리그는 {"roster": [...]} 형식
            athletes = data.get("roster", [])

        for athlete in athletes:
            name = (
                athlete.get("displayName")
                or athlete.get("fullName")
                or athlete.get("shortName", "")
            )
            if not name:
                continue

            raw_pos = (
                athlete.get("position", {}).get("abbreviation", "")
                or athlete.get("position", {}).get("name", "")
            ).upper()
            position = _POS_MAP.get(raw_pos, "MF")

            # 통계는 있을 수도, 없을 수도 있음
            stats   = athlete.get("statistics") or {}
            stats_k = stats.get("splits", {}).get("categories", [])
            goals = assists = apps = yellows = reds = 0

            if stats_k:
                for cat in stats_k:
                    for stat in cat.get("stats", []):
                        sname = stat.get("name", "")
                        sval  = stat.get("value", 0) or 0
                        if sname == "goals":           goals   = int(sval)
                        elif sname == "goalAssists":   assists = int(sval)
                        elif sname == "appearances":   apps    = int(sval)
                        elif sname == "yellowCards":   yellows = int(sval)
                        elif sname == "redCards":      reds    = int(sval)
            else:
                # 단순 스탯 형식
                goals   = int(stats.get("goals", 0) or 0)
                assists = int(stats.get("goalAssists", 0) or 0)
                apps    = int(stats.get("appearances", 0) or 0)
                yellows = int(stats.get("yellowCards", 0) or 0)
                reds    = int(stats.get("redCards", 0) or 0)

            players.append({
                "name":        name,
                "position":    position,
                "appearances": apps,
                "goals":       goals,
                "assists":     assists,
                "yellowCards": yellows,
                "redCards":    reds,
            })

        return players

    def _get(self, url: str, params: dict | None = None) -> dict:
        resp = self.session.get(url, params=params, timeout=self.timeout)
        resp.raise_for_status()
        return resp.json()
