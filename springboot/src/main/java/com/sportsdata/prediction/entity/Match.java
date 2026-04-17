package com.sportsdata.prediction.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "matches", indexes = {
    @Index(name = "idx_match_league_season", columnList = "league, season"),
    @Index(name = "idx_match_status", columnList = "status"),
    @Index(name = "idx_match_date", columnList = "matchDate")
})
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class Match {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 20)
    private String league;

    @Column(nullable = false, length = 4)
    private String season;

    @Column(nullable = false)
    private String homeTeam;

    @Column(nullable = false)
    private String awayTeam;

    private String homeLogo;
    private String awayLogo;

    private Integer homeScore;
    private Integer awayScore;

    @Column(nullable = false)
    private LocalDateTime matchDate;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private MatchStatus status;

    @Column(name = "match_minute")
    private Integer currentMinute;

    private Double homeAvgScored;
    private Double homeAvgConceded;
    private Double awayAvgScored;
    private Double awayAvgConceded;
    private Double homeStrengthIndex;
    private Double awayStrengthIndex;

    @Lob
    @Column(columnDefinition = "CLOB")
    private String detailJson;

    // 골 넣은 선수 요약 (경기 목록 표시용) e.g. "Salah 23', Nunez 67'"
    @Column(length = 500)
    private String homeGoalScorers;

    @Column(length = 500)
    private String awayGoalScorers;

    @OneToMany(mappedBy = "match", cascade = CascadeType.ALL, fetch = FetchType.LAZY, orphanRemoval = true)
    @Builder.Default
    private List<MatchEvent> events = new ArrayList<>();

    @OneToMany(mappedBy = "match", cascade = CascadeType.ALL, fetch = FetchType.LAZY, orphanRemoval = true)
    @Builder.Default
    private List<ProbabilitySnapshot> probabilitySnapshots = new ArrayList<>();

    public enum MatchStatus {
        SCHEDULED, LIVE, FINISHED
    }
}
