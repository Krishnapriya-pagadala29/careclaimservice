package com.careclaim.member;

import java.time.LocalDate;
import java.util.UUID;
import jakarta.persistence.*;

@Entity
@Table(name = "members")
class Member {
    @Id UUID id;
    UUID userId;
    String memberNumber;
    String givenName;
    String familyName;
    LocalDate birthDate;
    String email;
    String phone;
    @Enumerated(EnumType.STRING) Status status;
    @Version long version;

    protected Member() {}

    enum Status { ACTIVE, INACTIVE, SUSPENDED, TERMINATED }
}
