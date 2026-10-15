package com.orion.ingestion.auth.repository;

import com.orion.ingestion.auth.entity.UserEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface UserRepository extends JpaRepository<UserEntity, Long> {
    Optional<UserEntity> findByUsername(String username);
    boolean existsByUsername(String username);
    long countByRole(com.orion.ingestion.auth.enums.UserRole role);
    boolean existsByUsernameIgnoreCase(String username);
}
