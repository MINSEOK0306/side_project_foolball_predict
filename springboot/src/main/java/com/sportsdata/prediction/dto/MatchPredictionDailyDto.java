package com.sportsdata.prediction.dto;

import com.sportsdata.prediction.entity.MatchPredictionDaily;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDate;

@Getter
@Builder
public class MatchPredictionDailyDto {

    private Long id;
    private LocalDate predictionDate;
    private Integer daysBeforeMatch;
    private Double homeWinProb;
    private Double drawProb;
    private Double awayWinProb;
    private Double deltaHome;
    private Double deltaAway;
    private String eventType;
    private String eventDescription;

    public static MatchPredictionDailyDto from(MatchPredictionDaily e) {
        return MatchPredictionDailyDto.builder()
            .id(e.getId())
            .predictionDate(e.getPredictionDate())
            .daysBeforeMatch(e.getDaysBeforeMatch())
            .homeWinProb(e.getHomeWinProb())
            .drawProb(e.getDrawProb())
            .awayWinProb(e.getAwayWinProb())
            .deltaHome(e.getDeltaHome())
            .deltaAway(e.getDeltaAway())
            .eventType(e.getEventType())
            .eventDescription(e.getEventDescription())
            .build();
    }
}
