package com.example.payment_api;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface MasterTransactionRepository
        extends JpaRepository<MasterTransaction, Long>, JpaSpecificationExecutor<MasterTransaction> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM MasterTransaction m WHERE m.id = :id")
    Optional<MasterTransaction> findByIdForUpdate(@Param("id") Long id);

    Optional<MasterTransaction> findByMasterRef(String masterRef);

    Optional<MasterTransaction> findBySplitId(Long splitId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM MasterTransaction m WHERE m.splitId = :splitId")
    Optional<MasterTransaction> findBySplitIdForUpdate(@Param("splitId") Long splitId);

    Optional<MasterTransaction> findByOwnerScopeKeyAndIdempotencyKey(String ownerScopeKey, String idempotencyKey);

    Optional<MasterTransaction> findByOwnerScopeKeyAndOriginalOrderRef(String ownerScopeKey, String originalOrderRef);

    Page<MasterTransaction> findByOwnershipStatus(String ownershipStatus, Pageable pageable);
}
