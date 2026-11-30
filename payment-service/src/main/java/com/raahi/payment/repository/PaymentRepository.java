package com.raahi.payment.repository;

import com.raahi.payment.domain.Payment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import javax.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PaymentRepository extends JpaRepository<Payment, UUID> {

    Optional<Payment> findByTripId(UUID tripId);

    /**
     * Row lock for every financial mutation.
     *
     * <p>Two captures (or a capture and a refund) for the same payment serialize
     * here, so the lifecycle check that follows always sees the state the winner
     * committed. This is a database lock, not a JVM one: it works across
     * instances and is released by the transaction, including on rollback.</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    Optional<Payment> findByIdForUpdate(@Param("id") UUID id);
}
