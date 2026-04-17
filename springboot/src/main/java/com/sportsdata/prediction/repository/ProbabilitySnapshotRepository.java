package com.sportsdata.prediction.repository;

import com.sportsdata.prediction.entity.ProbabilitySnapshot;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ProbabilitySnapshotRepository extends JpaRepository<ProbabilitySnapshot, Long> {

    List<ProbabilitySnapshot> findByMatchIdOrderByMinuteAsc(Long matchId);

    Optional<ProbabilitySnapshot> findTopByMatchIdOrderByMinuteDesc(Long matchId);
}
