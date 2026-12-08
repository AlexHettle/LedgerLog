package io.ledgerlog.registration;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

interface ApplicationRepository extends Repository<RegisteredApplication, UUID> {
    Optional<RegisteredApplication> findByOrganizationIdAndId(String organizationId, UUID id);
    List<RegisteredApplication> findByOrganizationIdOrderByApplicationId(String organizationId);

    @Modifying(clearAutomatically = true)
    @Query("update RegisteredApplication a set a.enabled = :enabled where a.organizationId = :org and a.id = :id")
    int setEnabled(String org, UUID id, boolean enabled);

    // PostgreSQL shares this lock across producers and serializes a disable with their transactions.
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select a from RegisteredApplication a where a.id = :id and a.organizationId = :organizationId and a.enabled = true")
    Optional<RegisteredApplication> lockForIngestion(UUID id, String organizationId);
}
