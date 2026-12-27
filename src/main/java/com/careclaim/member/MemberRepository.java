package com.careclaim.member;

import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

interface MemberRepository extends JpaRepository<Member, UUID> {
    Optional<Member> findByUserId(UUID userId);

    @Query("""
        select m from Member m
        where (:status is null or m.status = :status)
          and (lower(m.familyName) like :pattern escape '!'
            or lower(m.givenName) like :pattern escape '!'
            or lower(m.memberNumber) like :pattern escape '!')
        """)
    Page<Member> search(String pattern, Member.Status status, Pageable page);
}
