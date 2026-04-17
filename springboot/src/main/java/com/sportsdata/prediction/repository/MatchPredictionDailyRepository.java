package com.sportsdata.prediction.repository;

import com.sportsdata.prediction.entity.MatchPredictionDaily;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface MatchPredictionDailyRepository extends JpaRepository<MatchPredictionDaily, Long> {

    List<MatchPredictionDaily> findByMatchIdOrderByDaysBeforeMatchDesc(Long matchId);

    boolean existsByMatchId(Long matchId);
}
