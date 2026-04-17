package com.sportsdata.prediction.entity;

import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "match_events")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class MatchEvent {

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "match_id", nullable = false)
    private Match match;

    @Column(name = "match_minute")
    private Integer minute;

    @Enumerated(EnumType.STRING)
    private EventType eventType;

    private String team;          // "home" | "away"
    private String playerName;
    private String description;

    public enum EventType {
        GOAL, YELLOW_CARD, RED_CARD, SUBSTITUTION, PENALTY_GOAL, OWN_GOAL
    }
}
