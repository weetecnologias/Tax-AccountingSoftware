package com.taxpilot.auth;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface UserSessionRepository extends JpaRepository<UserSession, UUID> {

    Optional<UserSession> findByRefreshTokenHash(String hash);

    @Query(nativeQuery = true, value = """
            select count(*) > 0 from user_sessions s join users u on u.id = s.user_id
              join organisations o on o.id = u.organisation_id
            where s.id = :sid and s.user_id = :userId and s.revoked_at is null and s.expires_at > :now
              and u.active and o.status = 'ACTIVE'
            """)
    boolean isSessionActive(@Param("sid") UUID sid, @Param("userId") UUID userId, @Param("now") Instant now);

    @Modifying
    @Query("update UserSession s set s.revokedAt = :now where s.userId = :userId and s.revokedAt is null")
    int revokeAllForUser(@Param("userId") UUID userId, @Param("now") Instant now);

    @Modifying
    @Query("""
            update UserSession s set s.revokedAt = :now
            where s.userId = :userId and s.revokedAt is null and s.id <> :keep
            """)
    int revokeOthersForUser(@Param("userId") UUID userId, @Param("keep") UUID keep, @Param("now") Instant now);
}
