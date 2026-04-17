package com.sportsdata.prediction.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sportsdata.prediction.entity.Match;
import com.sportsdata.prediction.entity.Match.MatchStatus;
import com.sportsdata.prediction.repository.MatchRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 주기적으로 경기 데이터와 로스터를 갱신합니다.
 *
 * - LIVE 경기: 1시간 주기로 football-data.org API 또는 시뮬레이션
 * - SCHEDULED → LIVE 전환: 경기 시작 시간이 지난 경기 자동 전환
 * - 로스터: 1시간 주기로 Python roster_crawler 실행 (rosters.json 갱신)
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FootballDataApiService {

    private final MatchRepository matchRepo;
    private final RestTemplate    restTemplate;
    private final DataInitializer dataInitializer;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${football.api.key:}")
    private String apiKey;

    @Value("${football.python.exe:python}")
    private String pythonExe;

    @Value("${football.python.script:../python/main.py}")
    private String pythonScript;

    private static final String API_BASE = "https://api.football-data.org/v4";

    // ── 1시간 주기: LIVE 경기 갱신 + SCHEDULED→LIVE 전환 ─────────────

    @Scheduled(fixedDelayString = "${football.api.refresh-ms:3600000}")
    @Transactional
    public void refreshLiveMatches() {
        transitionScheduledToLive();

        List<Match> live = matchRepo.findLiveMatches();
        if (live.isEmpty()) {
            log.debug("No live matches.");
            return;
        }

        log.info("Refreshing {} live match(es)...", live.size());

        if (apiKey != null && !apiKey.isBlank()) {
            refreshFromApi(live);
        } else {
            simulateLiveProgress(live);
        }
    }

    // ── 1시간 주기: 로스터 갱신 (Python 크롤러 실행) ─────────────────

    @Scheduled(fixedDelayString = "${football.roster.refresh-ms:3600000}",
               initialDelayString = "${football.roster.initial-delay-ms:60000}")
    public void refreshRosters() {
        log.info("Starting roster refresh via Python crawler...");
        try {
            ProcessBuilder pb = new ProcessBuilder(
                pythonExe, pythonScript, "--roster-only", "--merge-existing"
            );
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            int exit = proc.waitFor();
            if (exit == 0) {
                log.info("Roster refresh completed. Reloading player pools...");
                dataInitializer.reloadRosters();
            } else {
                log.warn("Roster crawler exited with code {}.", exit);
            }
        } catch (Exception e) {
            log.warn("Roster refresh failed: {}", e.getMessage());
        }
    }

    // ── SCHEDULED → LIVE 전환 ─────────────────────────────────────────

    private void transitionScheduledToLive() {
        LocalDateTime now = LocalDateTime.now();
        List<Match> scheduled = matchRepo.findByStatusOrderByMatchDateDesc(MatchStatus.SCHEDULED);
        boolean changed = false;
        for (Match m : scheduled) {
            if (m.getMatchDate() != null && m.getMatchDate().isBefore(now)) {
                m.setStatus(MatchStatus.LIVE);
                m.setCurrentMinute(1);
                changed = true;
            }
        }
        if (changed) {
            matchRepo.saveAll(scheduled);
        }
    }

    // ── football-data.org API ─────────────────────────────────────────

    private void refreshFromApi(List<Match> liveMatches) {
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.set("X-Auth-Token", apiKey);
            HttpEntity<Void> entity = new HttpEntity<>(headers);

            ResponseEntity<String> response = restTemplate.exchange(
                API_BASE + "/matches?status=LIVE",
                HttpMethod.GET,
                entity,
                String.class
            );

            JsonNode root       = objectMapper.readTree(response.getBody());
            JsonNode apiMatches = root.path("matches");

            for (Match local : liveMatches) {
                for (JsonNode apiMatch : apiMatches) {
                    if (isSameFixture(local, apiMatch)) {
                        applyApiData(local, apiMatch);
                        break;
                    }
                }
            }
            matchRepo.saveAll(liveMatches);
            log.debug("API refresh done.");

        } catch (Exception e) {
            log.warn("API refresh failed ({}), falling back to simulation.", e.getMessage());
            simulateLiveProgress(liveMatches);
        }
    }

    private boolean isSameFixture(Match local, JsonNode apiMatch) {
        String apiHome   = apiMatch.path("homeTeam").path("shortName").asText("").toLowerCase();
        String apiAway   = apiMatch.path("awayTeam").path("shortName").asText("").toLowerCase();
        String localHome = local.getHomeTeam().toLowerCase();
        String localAway = local.getAwayTeam().toLowerCase();
        return (localHome.contains(apiHome) || apiHome.contains(localHome))
            && (localAway.contains(apiAway) || apiAway.contains(localAway));
    }

    private void applyApiData(Match match, JsonNode apiMatch) {
        JsonNode score    = apiMatch.path("score");
        int homeScore = score.path("fullTime").path("home").asInt(
                        score.path("halfTime").path("home").asInt(
                        match.getHomeScore() != null ? match.getHomeScore() : 0));
        int awayScore = score.path("fullTime").path("away").asInt(
                        score.path("halfTime").path("away").asInt(
                        match.getAwayScore() != null ? match.getAwayScore() : 0));
        int minute = apiMatch.path("minute").asInt(
                     match.getCurrentMinute() != null ? match.getCurrentMinute() : 0);

        match.setHomeScore(homeScore);
        match.setAwayScore(awayScore);
        match.setCurrentMinute(minute);

        String status = apiMatch.path("status").asText("");
        if ("FINISHED".equals(status) || "FULL_TIME".equals(status)) {
            match.setStatus(MatchStatus.FINISHED);
            match.setCurrentMinute(null);
        } else {
            match.setStatus(MatchStatus.LIVE);
        }
    }

    // ── 시뮬레이션 (API 키 없을 때) ───────────────────────────────────

    private void simulateLiveProgress(List<Match> liveMatches) {
        for (Match m : liveMatches) {
            int current = m.getCurrentMinute() != null ? m.getCurrentMinute() : 0;
            int next    = current + 2;

            if (next >= 90) {
                m.setStatus(MatchStatus.FINISHED);
                m.setCurrentMinute(null);
                log.info("Simulated finish: {} {}-{} {}",
                    m.getHomeTeam(), m.getHomeScore(), m.getAwayScore(), m.getAwayTeam());
            } else {
                m.setCurrentMinute(next);
            }
        }
        matchRepo.saveAll(liveMatches);
    }
}
