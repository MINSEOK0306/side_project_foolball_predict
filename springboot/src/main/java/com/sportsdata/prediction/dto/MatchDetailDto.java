package com.sportsdata.prediction.dto;

import lombok.Builder;
import lombok.Getter;

@Getter
@Builder
public class MatchDetailDto {
    private MatchDto match;
    private Object detail;
}
