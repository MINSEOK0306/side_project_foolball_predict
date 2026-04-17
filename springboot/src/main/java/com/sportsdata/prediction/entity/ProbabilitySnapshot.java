package com.sportsdata.prediction.entity;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "probability_snapshots")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class ProbabilitySnapshot {

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "match_id", nullable = false)
    private Match match;

    @Column(name = "match_minute")
    private Integer minute;       // 0 = 경기 전

    private Double homeWinProb;   // 0.0 ~ 100.0 (%)
    private Double drawProb;
    private Double awayWinProb;

    private Double homeLambda;    // 해당 시점 기대 득점
    private Double awayLambda;

    private Integer homeScoreAtTime;
    private Integer awayScoreAtTime;
}
