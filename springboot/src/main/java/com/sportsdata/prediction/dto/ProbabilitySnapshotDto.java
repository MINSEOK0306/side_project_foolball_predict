package com.sportsdata.prediction.dto;

import com.sportsdata.prediction.entity.ProbabilitySnapshot;
import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class ProbabilitySnapshotDto {

    private Integer minute;
    private Double homeWinProb;
    private Double drawProb;
    private Double awayWinProb;
    private Double homeLambda;
    private Double awayLambda;
    private Integer homeScoreAtTime;
    private Integer awayScoreAtTime;

    public static ProbabilitySnapshotDto from(ProbabilitySnapshot s) {
        return ProbabilitySnapshotDto.builder()
            .minute(s.getMinute())
            .homeWinProb(s.getHomeWinProb())
            .drawProb(s.getDrawProb())
            .awayWinProb(s.getAwayWinProb())
            .homeLambda(s.getHomeLambda())
            .awayLambda(s.getAwayLambda())
            .homeScoreAtTime(s.getHomeScoreAtTime())
            .awayScoreAtTime(s.getAwayScoreAtTime())
            .build();
    }
}
