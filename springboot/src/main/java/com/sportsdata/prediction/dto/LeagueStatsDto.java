package com.sportsdata.prediction.dto;

import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class LeagueStatsDto {
    private String league;
    private String leagueName;
    private int    totalMatches;
    private int    totalGoals;
    private double avgGoalsPerMatch;
    private double homeWinRate;
    private double drawRate;
    private double awayWinRate;
    private double avgHomeScore;
    private double avgAwayScore;
}
