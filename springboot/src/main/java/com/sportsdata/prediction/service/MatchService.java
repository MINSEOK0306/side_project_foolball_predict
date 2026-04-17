package com.sportsdata.prediction.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sportsdata.prediction.dto.LeagueStatsDto;
import com.sportsdata.prediction.dto.MatchDetailDto;
import com.sportsdata.prediction.dto.MatchDto;
import com.sportsdata.prediction.dto.MatchEventDto;
import com.sportsdata.prediction.dto.MatchPredictionDailyDto;
import com.sportsdata.prediction.dto.PagedMatchResponse;
import com.sportsdata.prediction.dto.ProbabilitySnapshotDto;
import com.sportsdata.prediction.entity.Match;
import com.sportsdata.prediction.repository.MatchEventRepository;
import com.sportsdata.prediction.repository.MatchPredictionDailyRepository;
import com.sportsdata.prediction.repository.MatchRepository;
import com.sportsdata.prediction.repository.ProbabilitySnapshotRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NoSuchElementException;

@Service
@RequiredArgsConstructor
public class MatchService {

    private final MatchRepository matchRepo;
    private final MatchEventRepository eventRepo;
    private final ProbabilitySnapshotRepository snapshotRepo;
    private final MatchPredictionDailyRepository dailyRepo;
    private final BayesianService bayesian;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private static final Map<String, String> LEAGUE_NAMES = Map.of(
        "EPL", "Premier League",
        "BUNDESLIGA", "Bundesliga",
        "SERIEA", "Serie A",
        "LALIGA", "La Liga"
    );

    public List<MatchDto> getMatches(String league, String season, String status) {
        Match.MatchStatus statusEnum = parseStatus(status);
        return matchRepo.search(league, season, statusEnum)
            .stream()
            .map(match -> {
                double[] probs = latestOrComputedProbabilities(match);
                return MatchDto.from(match, probs[0], probs[1], probs[2]);
            })
            .toList();
    }

    public PagedMatchResponse searchByTeamPaged(String q, String league, String season,
                                                 String status, int page, int size) {
        Match.MatchStatus statusEnum = parseStatus(status);
        String pattern = "%" + q.toLowerCase() + "%";
        Page<Match> pageResult = matchRepo.searchByTeam(
            pattern, league, season, statusEnum, PageRequest.of(page, size));

        List<MatchDto> content = pageResult.getContent().stream()
            .map(match -> {
                double[] probs = latestOrComputedProbabilities(match);
                return MatchDto.from(match, probs[0], probs[1], probs[2]);
            })
            .toList();

        return PagedMatchResponse.builder()
            .content(content)
            .page(pageResult.getNumber())
            .size(pageResult.getSize())
            .totalElements(pageResult.getTotalElements())
            .totalPages(pageResult.getTotalPages())
            .first(pageResult.isFirst())
            .last(pageResult.isLast())
            .build();
    }

    public PagedMatchResponse getMatchesPaged(String league, String season, String status,
                                               int page, int size) {
        Match.MatchStatus statusEnum = parseStatus(status);
        Page<Match> pageResult = matchRepo.searchPaged(
            league, season, statusEnum, PageRequest.of(page, size));

        List<MatchDto> content = pageResult.getContent().stream()
            .map(match -> {
                double[] probs = latestOrComputedProbabilities(match);
                return MatchDto.from(match, probs[0], probs[1], probs[2]);
            })
            .toList();

        return PagedMatchResponse.builder()
            .content(content)
            .page(pageResult.getNumber())
            .size(pageResult.getSize())
            .totalElements(pageResult.getTotalElements())
            .totalPages(pageResult.getTotalPages())
            .first(pageResult.isFirst())
            .last(pageResult.isLast())
            .build();
    }

    public List<MatchPredictionDailyDto> getDailyPredictions(Long matchId) {
        findOrThrow(matchId);
        return dailyRepo.findByMatchIdOrderByDaysBeforeMatchDesc(matchId)
            .stream()
            .map(MatchPredictionDailyDto::from)
            .toList();
    }

    public MatchDto getMatch(Long id) {
        Match match = findOrThrow(id);
        double[] probs = latestOrComputedProbabilities(match);
        return MatchDto.from(match, probs[0], probs[1], probs[2]);
    }

    public MatchDetailDto getMatchDetail(Long id) {
        Match match = findOrThrow(id);
        double[] probs = latestOrComputedProbabilities(match);
        MatchDto base = MatchDto.from(match, probs[0], probs[1], probs[2]);

        Object detail = null;
        if (match.getDetailJson() != null && !match.getDetailJson().isBlank()) {
            try {
                JsonNode node = objectMapper.readTree(match.getDetailJson());
                detail = objectMapper.convertValue(node, Object.class);
            } catch (IOException ignored) {
                detail = Map.of("raw", match.getDetailJson());
            }
        }

        return MatchDetailDto.builder()
            .match(base)
            .detail(detail)
            .build();
    }

    public List<MatchEventDto> getEvents(Long matchId) {
        findOrThrow(matchId);
        return eventRepo.findByMatchIdOrderByMinuteAsc(matchId)
            .stream()
            .map(MatchEventDto::from)
            .toList();
    }

    public List<ProbabilitySnapshotDto> getProbabilities(Long matchId) {
        Match match = findOrThrow(matchId);
        var snapshots = snapshotRepo.findByMatchIdOrderByMinuteAsc(matchId)
            .stream()
            .map(ProbabilitySnapshotDto::from)
            .toList();
        if (!snapshots.isEmpty()) {
            return snapshots;
        }
        return List.of(getLiveProb(matchId));
    }

    public ProbabilitySnapshotDto getLiveProb(Long matchId) {
        Match match = findOrThrow(matchId);
        int minute = match.getCurrentMinute() != null ? match.getCurrentMinute() : defaultMinute(match);
        int homeScore = match.getHomeScore() != null ? match.getHomeScore() : 0;
        int awayScore = match.getAwayScore() != null ? match.getAwayScore() : 0;

        double leagueAvg = leagueAvg(match.getLeague());
        double[] probs = bayesian.inGameProb(
            adjustedAvgScored(match, true), adjustedAvgConceded(match, true), 20,
            adjustedAvgScored(match, false), adjustedAvgConceded(match, false), 20,
            leagueAvg, minute, homeScore, awayScore
        );

        double elapsedRatio = Math.min(minute, 90) / 90.0;
        double timeRemainingRatio = Math.max(0, 90 - minute) / 90.0;
        double[] lambdas = bayesian.computeLambdas(
            adjustedAvgScored(match, true), adjustedAvgConceded(match, true), 20,
            adjustedAvgScored(match, false), adjustedAvgConceded(match, false), 20,
            leagueAvg, homeScore, awayScore, elapsedRatio, timeRemainingRatio
        );

        return ProbabilitySnapshotDto.builder()
            .minute(minute)
            .homeWinProb(probs[0])
            .drawProb(probs[1])
            .awayWinProb(probs[2])
            .homeLambda(round3(lambdas[0]))
            .awayLambda(round3(lambdas[1]))
            .homeScoreAtTime(homeScore)
            .awayScoreAtTime(awayScore)
            .build();
    }

    public Map<String, LeagueStatsDto> getLeagueStats(String season) {
        List<String> leagues = List.of("EPL", "BUNDESLIGA", "SERIEA", "LALIGA");
        Map<String, LeagueStatsDto> result = new LinkedHashMap<>();

        for (String league : leagues) {
            List<Match> matches = matchRepo.search(league, season, Match.MatchStatus.FINISHED);
            if (matches.isEmpty()) {
                continue;
            }

            long total = matches.size();
            long homeWins = matches.stream().filter(m -> score(m, true) > score(m, false)).count();
            long draws = matches.stream().filter(m -> score(m, true) == score(m, false)).count();
            long awayWins = matches.stream().filter(m -> score(m, true) < score(m, false)).count();
            int totalGoals = matches.stream().mapToInt(m -> score(m, true) + score(m, false)).sum();
            double avgHome = matches.stream().mapToInt(m -> score(m, true)).average().orElse(0);
            double avgAway = matches.stream().mapToInt(m -> score(m, false)).average().orElse(0);

            result.put(league, LeagueStatsDto.builder()
                .league(league)
                .leagueName(LEAGUE_NAMES.getOrDefault(league, league))
                .totalMatches((int) total)
                .totalGoals(totalGoals)
                .avgGoalsPerMatch(round2(totalGoals / (double) total))
                .homeWinRate(round2(homeWins * 100.0 / total))
                .drawRate(round2(draws * 100.0 / total))
                .awayWinRate(round2(awayWins * 100.0 / total))
                .avgHomeScore(round2(avgHome))
                .avgAwayScore(round2(avgAway))
                .build());
        }
        return result;
    }

    private double[] latestOrComputedProbabilities(Match match) {
        return snapshotRepo.findTopByMatchIdOrderByMinuteDesc(match.getId())
            .map(s -> new double[]{s.getHomeWinProb(), s.getDrawProb(), s.getAwayWinProb()})
            .orElseGet(() -> {
                double[] probs = bayesian.preMatchProb(
                    adjustedAvgScored(match, true), adjustedAvgConceded(match, true), 20,
                    adjustedAvgScored(match, false), adjustedAvgConceded(match, false), 20,
                    leagueAvg(match.getLeague())
                );
                return new double[]{probs[0], probs[1], probs[2]};
            });
    }

    private double adjustedAvgScored(Match match, boolean home) {
        double base = home ? safe(match.getHomeAvgScored()) : safe(match.getAwayAvgScored());
        double ownStrength = home ? safeStrength(match.getHomeStrengthIndex()) : safeStrength(match.getAwayStrengthIndex());
        double oppStrength = home ? safeStrength(match.getAwayStrengthIndex()) : safeStrength(match.getHomeStrengthIndex());
        double multiplier = Math.max(0.75, Math.min(1.35, ownStrength / oppStrength));
        return base * multiplier;
    }

    private double adjustedAvgConceded(Match match, boolean home) {
        double base = home ? safe(match.getHomeAvgConceded()) : safe(match.getAwayAvgConceded());
        double ownStrength = home ? safeStrength(match.getHomeStrengthIndex()) : safeStrength(match.getAwayStrengthIndex());
        return base / Math.max(0.80, Math.min(1.30, ownStrength));
    }

    private int defaultMinute(Match match) {
        return match.getStatus() == Match.MatchStatus.FINISHED ? 90 : 0;
    }

    private int score(Match match, boolean home) {
        Integer value = home ? match.getHomeScore() : match.getAwayScore();
        return value != null ? value : 0;
    }

    private Match findOrThrow(Long id) {
        return matchRepo.findById(id)
            .orElseThrow(() -> new NoSuchElementException("Match not found: " + id));
    }

    private Match.MatchStatus parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Match.MatchStatus.valueOf(raw.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private double leagueAvg(String league) {
        return switch (league) {
            case "BUNDESLIGA" -> 1.55;
            case "LALIGA" -> 1.33;
            case "SERIEA" -> 1.40;
            default -> 1.38;
        };
    }

    private double safe(Double value) {
        return value != null ? value : 1.35;
    }

    private double safeStrength(Double value) {
        return value != null && value > 0 ? value : 1.0;
    }

    private double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private double round3(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }
}
