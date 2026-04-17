package com.sportsdata.prediction.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDate;

@Entity
@Table(name = "match_predictions_daily", indexes = {
    @Index(name = "idx_mpd_match_id", columnList = "match_id"),
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class MatchPredictionDaily {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "match_id", nullable = false)
    private Match match;

    /** 예측 생성 기준일 */
    private LocalDate predictionDate;

    /** 경기 전 D-7 → 7, D-6 → 6, … D-0 → 0 */
    private Integer daysBeforeMatch;

    private Double homeWinProb;
    private Double drawProb;
    private Double awayWinProb;

    /** 이전 날 대비 홈 승률 변화량 (+/-) */
    private Double deltaHome;
    private Double deltaAway;

    /**
     * 이벤트 유형 코드
     * NONE / ACE_INJURY_HOME / ACE_INJURY_AWAY / KEY_MISS_HOME / KEY_MISS_AWAY /
     * FORM_DROP_HOME / FORM_DROP_AWAY / HOME_CROWD_BOOST / WEATHER_NEUTRAL /
     * TACTICAL_HOME / TACTICAL_AWAY / SUSPENSION_HOME / SUSPENSION_AWAY
     */
    @Column(length = 40)
    private String eventType;

    /** 화면에 표시할 한국어 분석 문구 */
    @Column(length = 300)
    private String eventDescription;
}
