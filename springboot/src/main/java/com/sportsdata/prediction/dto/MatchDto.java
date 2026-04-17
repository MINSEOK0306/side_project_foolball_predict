package com.sportsdata.prediction.dto;

import com.sportsdata.prediction.entity.Match;
import lombok.Builder;
import lombok.Getter;

import java.time.format.DateTimeFormatter;
import java.util.Map;

@Getter
@Builder
public class MatchDto {

    private Long id;
    private String league;
    private String leagueName;
    private String season;
    private String homeTeam;
    private String awayTeam;
    private String homeLogo;
    private String awayLogo;
    private Integer homeScore;
    private Integer awayScore;
    private String matchDate;
    private String status;
    private Integer currentMinute;
    private Double homeWinProb;
    private Double drawProb;
    private Double awayWinProb;
    private String homeGoalScorers;
    private String awayGoalScorers;

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private static final Map<String, String> LEAGUE_NAMES = Map.of(
        "EPL", "Premier League",
        "BUNDESLIGA", "Bundesliga",
        "SERIEA", "Serie A",
        "LALIGA", "La Liga"
    );

    public static MatchDto from(Match match, Double homeWin, Double draw, Double awayWin) {
        return MatchDto.builder()
            .id(match.getId())
            .league(match.getLeague())
            .leagueName(LEAGUE_NAMES.getOrDefault(match.getLeague(), match.getLeague()))
            .season(match.getSeason())
            .homeTeam(match.getHomeTeam())
            .awayTeam(match.getAwayTeam())
            .homeLogo(match.getHomeLogo())
            .awayLogo(match.getAwayLogo())
            .homeScore(match.getHomeScore())
            .awayScore(match.getAwayScore())
            .matchDate(match.getMatchDate().format(FMT))
            .status(match.getStatus().name())
            .currentMinute(match.getCurrentMinute())
            .homeWinProb(homeWin)
            .drawProb(draw)
            .awayWinProb(awayWin)
            .homeGoalScorers(match.getHomeGoalScorers())
            .awayGoalScorers(match.getAwayGoalScorers())
            .build();
    }
}
