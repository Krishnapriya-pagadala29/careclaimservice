package com.careclaim.member;

import java.time.LocalDate;
import java.time.Period;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/members")
class MemberController {
    private static final Set<String> SORT_FIELDS = Set.of("familyName", "givenName", "memberNumber", "birthDate");
    private final MemberRepository members;

    MemberController(MemberRepository members) {
        this.members = members;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'CLAIMS_ANALYST', 'MEDICAL_REVIEWER')")
    PageResult list(@RequestParam(defaultValue = "") String q,
                    @RequestParam(required = false) Member.Status status,
                    @RequestParam(defaultValue = "0") int page,
                    @RequestParam(defaultValue = "25") int size,
                    @RequestParam(defaultValue = "familyName") String sort,
                    @RequestParam(defaultValue = "asc") String direction) {
        if (page < 0 || size < 1 || size > 100 || !SORT_FIELDS.contains(sort)
            || !Set.of("asc", "desc").contains(direction)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid member paging or sorting.");
        }
        String pattern = "%" + q.toLowerCase(Locale.ROOT).replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
        var result = members.search(pattern, status, PageRequest.of(page, size,
            Sort.by(Sort.Direction.fromString(direction), sort).and(Sort.by("id"))));
        return new PageResult(result.map(MemberController::view).getContent(), result.getTotalElements());
    }

    @GetMapping("/me")
    @PreAuthorize("hasRole('MEMBER')")
    View own(@AuthenticationPrincipal Jwt jwt) {
        return members.findByUserId(UUID.fromString(jwt.getSubject())).map(MemberController::view)
            .orElseThrow(MemberController::notFound);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('ADMIN')")
    View create(@Valid @RequestBody Enrollment enrollment) {
        var member = new Member();
        member.id = UUID.randomUUID();
        member.memberNumber = "M-" + member.id.toString().substring(0, 18).toUpperCase(Locale.ROOT);
        member.userId = enrollment.userId();
        member.givenName = enrollment.givenName().strip();
        member.familyName = enrollment.familyName().strip();
        member.birthDate = enrollment.birthDate();
        member.email = enrollment.email();
        member.phone = enrollment.phone();
        member.status = Member.Status.ACTIVE;
        return view(members.saveAndFlush(member));
    }

    @PatchMapping("/{id}/status")
    @PreAuthorize("hasRole('ADMIN')")
    View updateStatus(@PathVariable UUID id, @Valid @RequestBody StatusChange input) {
        var member = members.findById(id).orElseThrow(MemberController::notFound);
        member.status = input.status();
        return view(members.saveAndFlush(member));
    }

    private static View view(Member member) {
        return new View(member.id, member.memberNumber, member.givenName, member.familyName,
            member.birthDate, Period.between(member.birthDate, LocalDate.now()).getYears(),
            member.email, member.phone, member.status);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Member not found.");
    }

    record Enrollment(UUID userId, @NotBlank @Size(max=80) String givenName,
        @NotBlank @Size(max=80) String familyName, @NotNull @PastOrPresent LocalDate birthDate,
        @Email @Size(max=254) String email, @Size(max=30) String phone) {}
    record StatusChange(@NotNull Member.Status status) {}
    record View(UUID id, String memberNumber, String givenName, String familyName,
        LocalDate birthDate, int age, String email, String phone, Member.Status status) {}
    record PageResult(java.util.List<View> items, long total) {}
}
