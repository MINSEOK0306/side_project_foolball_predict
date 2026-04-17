from __future__ import annotations

import html
import logging
import re
import unicodedata
from dataclasses import dataclass
from typing import Any

import requests
from bs4 import BeautifulSoup

log = logging.getLogger(__name__)

WP_BASE = "https://theanalyst.com/wp-json/wp/v2"

ANALYST_QUERIES = {
    "EPL": "Premier League",
    "LALIGA": "La Liga",
    "BUNDESLIGA": "Bundesliga",
    "SERIEA": "Serie A",
    "UCL": "Champions League",
}


@dataclass(frozen=True)
class AnalystTarget:
    league: str
    season_code: str
    season_label: str


class AnalystCrawler:
    def __init__(self, timeout_seconds: int = 30):
        self.session = requests.Session()
        self.session.headers.update(
            {
                "User-Agent": (
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
                ),
                "Accept": "application/json,text/plain,*/*",
                "Accept-Language": "en-US,en;q=0.9",
            }
        )
        self.timeout_seconds = timeout_seconds

    def fetch_all(self, targets: list[AnalystTarget]) -> dict[str, dict[str, Any]]:
        results: dict[str, dict[str, Any]] = {}
        for target in targets:
            data = self.fetch_one(target)
            if data:
                results[f"{target.league}_{target.season_code}"] = data
        return results

    def fetch_one(self, target: AnalystTarget) -> dict[str, Any] | None:
        queries = [
            f"{ANALYST_QUERIES[target.league]} predictions {target.season_label}",
            f"{ANALYST_QUERIES[target.league]} supercomputer predictions {target.season_label}",
            f"{ANALYST_QUERIES[target.league]} preview {target.season_label}",
        ]

        search_results: list[dict[str, Any]] = []
        for query in queries:
            search_results = self._search(query)
            if search_results:
                break

        if not search_results:
            log.info("The Analyst article not found for %s %s", target.league, target.season_code)
            return None

        endpoint = search_results[0].get("_links", {}).get("self", [{}])[0].get("href")
        if not endpoint:
            return None

        post = self._get_json(endpoint)
        rendered = post.get("content", {}).get("rendered", "")
        soup = BeautifulSoup(rendered, "html.parser")
        text = soup.get_text("\n", strip=True)

        return {
            "league": target.league,
            "season": target.season_code,
            "articleId": post.get("id"),
            "articleTitle": html.unescape(post.get("title", {}).get("rendered", "")),
            "articleUrl": post.get("link"),
            "publishedAt": post.get("date_gmt") or post.get("date"),
            "averagePoints": self._extract_average_points(text),
            "titleChance": self._extract_section_probabilities(soup, ["Who Will Win", "title"]),
            "top4Chance": self._extract_section_probabilities(soup, ["Champions League", "top four", "Top 4"]),
            "relegationChance": self._extract_section_probabilities(soup, ["Relegated", "relegation"]),
        }

    def _search(self, query: str) -> list[dict[str, Any]]:
        return self._get_json_list(f"{WP_BASE}/search", params={"search": query, "per_page": 10})

    def _extract_average_points(self, text: str) -> dict[str, float]:
        matches: dict[str, float] = {}
        pattern = re.compile(
            r"(?:\d{1,2}(?:st|nd|rd|th)\s*[:\-]\s*)?([A-Z][A-Za-z&\-\s\.']+?)\s*(?:-|–|—|:)\s*(\d+\.\d+)",
            re.IGNORECASE,
        )

        capture = False
        for line in text.splitlines():
            lower = line.lower()
            if "average points" in lower or "simulated table" in lower or "simulated average points" in lower:
                capture = True
            if not capture:
                continue
            for team, points in pattern.findall(line):
                normalized = self._normalize_team_name(team)
                if normalized:
                    matches[normalized] = float(points)
        return matches

    def _extract_section_probabilities(self, soup: BeautifulSoup, heading_fragments: list[str]) -> dict[str, float]:
        heading = None
        for tag in soup.find_all(["h2", "h3"]):
            text = tag.get_text(" ", strip=True).lower()
            if any(fragment.lower() in text for fragment in heading_fragments):
                heading = tag
                break
        if heading is None:
            return {}

        buffer: list[str] = []
        node = heading.find_next_sibling()
        while node:
            if getattr(node, "name", None) in {"h2", "h3"}:
                break
            buffer.append(node.get_text(" ", strip=True))
            node = node.find_next_sibling()

        section_text = "\n".join(buffer)
        probabilities: dict[str, float] = {}
        sentence_pattern = re.compile(r"([A-Z][A-Za-z&\-\s\.']+?).{0,80}?(\d+\.\d+)%")
        for team, pct in sentence_pattern.findall(section_text):
            normalized = self._normalize_team_name(team)
            if normalized and normalized not in probabilities:
                probabilities[normalized] = float(pct)
        return probabilities

    def _normalize_team_name(self, raw: str) -> str | None:
        name = html.unescape(raw or "").strip()
        name = re.sub(r"\s+", " ", name)
        ascii_name = unicodedata.normalize("NFKD", name).encode("ascii", "ignore").decode("ascii")

        mapping = {
            "Brighton & Hove Albion": "Brighton",
            "Manchester City": "Man City",
            "Manchester United": "Man United",
            "Tottenham Hotspur": "Tottenham",
            "Wolverhampton Wanderers": "Wolves",
            "Athletic Club": "Athletic Bilbao",
            "Atletico Madrid": "Atletico Madrid",
            "Atletico de Madrid": "Atletico Madrid",
            "Internazionale": "Inter",
            "Inter Milan": "Inter",
            "AC Milan": "Milan",
            "Borussia Monchengladbach": "Borussia M'Gladbach",
        }

        normalized = mapping.get(name, mapping.get(ascii_name, name))
        return normalized if normalized else None

    def _get_json(self, url: str, params: dict[str, Any] | None = None) -> dict[str, Any]:
        response = self.session.get(url, params=params, timeout=self.timeout_seconds)
        response.raise_for_status()
        return response.json()

    def _get_json_list(self, url: str, params: dict[str, Any] | None = None) -> list[dict[str, Any]]:
        response = self.session.get(url, params=params, timeout=self.timeout_seconds)
        response.raise_for_status()
        data = response.json()
        return data if isinstance(data, list) else []
