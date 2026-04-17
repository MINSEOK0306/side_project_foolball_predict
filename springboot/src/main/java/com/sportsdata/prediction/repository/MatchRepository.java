package com.sportsdata.prediction.repository;

import com.sportsdata.prediction.entity.Match;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface MatchRepository extends JpaRepository<Match, Long> {

    List<Match> findByStatusOrderByMatchDateDesc(Match.MatchStatus status);

    List<Match> findByLeagueAndSeasonOrderByMatchDateDesc(String league, String season);

    @Query("""
        SELECT m FROM Match m
        WHERE (:league IS NULL OR m.league = :league)
          AND (:season IS NULL OR m.season = :season)
          AND (:status IS NULL OR m.status = :status)
        ORDER BY
          CASE WHEN m.status = 'SCHEDULED' THEN m.matchDate END ASC,
          CASE WHEN m.status <> 'SCHEDULED' THEN m.matchDate END DESC
    """)
    List<Match> search(
        @Param("league") String league,
        @Param("season") String season,
        @Param("status") Match.MatchStatus status
    );

    @Query("SELECT m FROM Match m WHERE m.status = 'LIVE'")
    List<Match> findLiveMatches();

    @Query("SELECT m FROM Match m WHERE m.matchDate BETWEEN :from AND :to ORDER BY m.matchDate ASC")
    List<Match> findByDateRange(
        @Param("from") LocalDateTime from,
        @Param("to")   LocalDateTime to
    );

    boolean existsByLeagueAndSeasonAndHomeTeamAndAwayTeamAndMatchDate(
        String league, String season, String homeTeam, String awayTeam, LocalDateTime matchDate
    );

    @Query("""
        SELECT m FROM Match m
        WHERE (:league IS NULL OR m.league = :league)
          AND (:season IS NULL OR m.season = :season)
          AND (:status IS NULL OR m.status = :status)
        ORDER BY
          CASE WHEN m.status = 'SCHEDULED' THEN 0 ELSE 1 END ASC,
          CASE WHEN m.status = 'SCHEDULED' THEN m.matchDate END ASC,
          CASE WHEN m.status <> 'SCHEDULED' THEN m.matchDate END DESC
    """)
    Page<Match> searchPaged(
        @Param("league") String league,
        @Param("season") String season,
        @Param("status") Match.MatchStatus status,
        Pageable pageable
    );

    @Query("""
        SELECT m FROM Match m
        WHERE (LOWER(m.homeTeam) LIKE :pattern
            OR LOWER(m.awayTeam) LIKE :pattern)
          AND (:league IS NULL OR m.league = :league)
          AND (:season IS NULL OR m.season = :season)
          AND (:status IS NULL OR m.status = :status)
        ORDER BY
          CASE WHEN m.status = 'SCHEDULED' THEN 0 ELSE 1 END ASC,
          CASE WHEN m.status = 'SCHEDULED' THEN m.matchDate END ASC,
          CASE WHEN m.status <> 'SCHEDULED' THEN m.matchDate END DESC
    """)
    Page<Match> searchByTeam(
        @Param("pattern") String pattern,
        @Param("league")  String league,
        @Param("season")  String season,
        @Param("status")  Match.MatchStatus status,
        Pageable pageable
    );
}
