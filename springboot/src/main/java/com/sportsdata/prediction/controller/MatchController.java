package com.sportsdata.prediction.controller;

import com.sportsdata.prediction.dto.LeagueStatsDto;
import com.sportsdata.prediction.dto.MatchDetailDto;
import com.sportsdata.prediction.dto.MatchDto;
import com.sportsdata.prediction.dto.MatchEventDto;
import com.sportsdata.prediction.dto.MatchPredictionDailyDto;
import com.sportsdata.prediction.dto.PagedMatchResponse;
import com.sportsdata.prediction.dto.ProbabilitySnapshotDto;
import com.sportsdata.prediction.service.MatchService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/api/matches")
@RequiredArgsConstructor
@CrossOrigin(origins = "*")
public class MatchController {

    private final MatchService matchService;

    /** 전체 목록 (기존 호환) */
    @GetMapping
    public ResponseEntity<List<MatchDto>> getMatches(
        @RequestParam(required = false) String league,
        @RequestParam(required = false) String season,
        @RequestParam(required = false) String status
    ) {
        return ResponseEntity.ok(matchService.getMatches(league, season, status));
    }

    /** 팀명 검색 */
    @GetMapping("/search")
    public ResponseEntity<PagedMatchResponse> searchByTeam(
        @RequestParam String q,
        @RequestParam(required = false) String league,
        @RequestParam(required = false) String season,
        @RequestParam(required = false) String status,
        @RequestParam(defaultValue = "0") int page,
        @RequestParam(defaultValue = "20") int size
    ) {
        return ResponseEntity.ok(matchService.searchByTeamPaged(q, league, season, status, page, size));
    }

    /** 페이지네이션 목록 */
    @GetMapping("/paged")
    public ResponseEntity<PagedMatchResponse> getMatchesPaged(
        @RequestParam(required = false) String league,
        @RequestParam(required = false) String season,
        @RequestParam(required = false) String status,
        @RequestParam(defaultValue = "0") int page,
        @RequestParam(defaultValue = "20") int size
    ) {
        return ResponseEntity.ok(matchService.getMatchesPaged(league, season, status, page, size));
    }

    @GetMapping("/{id}")
    public ResponseEntity<MatchDto> getMatch(@PathVariable Long id) {
        return ResponseEntity.ok(matchService.getMatch(id));
    }

    @GetMapping("/{id}/detail")
    public ResponseEntity<MatchDetailDto> getMatchDetail(@PathVariable Long id) {
        return ResponseEntity.ok(matchService.getMatchDetail(id));
    }

    @GetMapping("/{id}/events")
    public ResponseEntity<List<MatchEventDto>> getEvents(@PathVariable Long id) {
        return ResponseEntity.ok(matchService.getEvents(id));
    }

    @GetMapping("/{id}/probabilities")
    public ResponseEntity<List<ProbabilitySnapshotDto>> getProbabilities(@PathVariable Long id) {
        return ResponseEntity.ok(matchService.getProbabilities(id));
    }

    @GetMapping("/{id}/live-prob")
    public ResponseEntity<ProbabilitySnapshotDto> getLiveProb(@PathVariable Long id) {
        return ResponseEntity.ok(matchService.getLiveProb(id));
    }

    /** D-7 ~ D-0 일별 예측 히스토리 */
    @GetMapping("/{id}/daily-predictions")
    public ResponseEntity<List<MatchPredictionDailyDto>> getDailyPredictions(@PathVariable Long id) {
        return ResponseEntity.ok(matchService.getDailyPredictions(id));
    }

    @GetMapping("/leagues")
    public ResponseEntity<List<Map<String, String>>> getLeagues() {
        return ResponseEntity.ok(List.of(
            Map.of("code", "EPL", "name", "Premier League"),
            Map.of("code", "BUNDESLIGA", "name", "Bundesliga"),
            Map.of("code", "SERIEA", "name", "Serie A"),
            Map.of("code", "LALIGA", "name", "La Liga")
        ));
    }

    public ResponseEntity<Map<String, LeagueStatsDto>> getLeagueStats(
        @RequestParam(required = false) String season
    ) {
        return ResponseEntity.ok(matchService.getLeagueStats(season));
    }

    @ExceptionHandler(NoSuchElementException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(NoSuchElementException e) {
        return ResponseEntity.status(404).body(Map.of("error", e.getMessage()));
    }
}
