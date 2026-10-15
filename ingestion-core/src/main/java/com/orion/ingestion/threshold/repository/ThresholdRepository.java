package com.orion.ingestion.threshold.repository;

import com.orion.ingestion.threshold.entity.ThresholdEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface ThresholdRepository extends JpaRepository<ThresholdEntity, String> {}
