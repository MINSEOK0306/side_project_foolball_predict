package com.sportsdata.prediction.dto;

import com.sportsdata.prediction.entity.MatchEvent;
import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class MatchEventDto {

    private Long id;
    private Integer minute;
    private String eventType;
    private String team;
    private String playerName;
    private String description;

    public static MatchEventDto from(MatchEvent e) {
        return MatchEventDto.builder()
            .id(e.getId())
            .minute(e.getMinute())
            .eventType(e.getEventType().name())
            .team(e.getTeam())
            .playerName(e.getPlayerName())
            .description(e.getDescription())
            .build();
    }
}
