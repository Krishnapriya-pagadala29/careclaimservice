package com.careclaim.user;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@Profile("demo")
class DemoIdentityData {
    private final JdbcClient db;
    private final PasswordEncoder encoder;
    private final String password;

    DemoIdentityData(JdbcClient db, PasswordEncoder encoder, @Value("${DEMO_PASSWORD}") String password) {
        this.db = db;
        this.encoder = encoder;
        this.password = password;
    }

    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    void load() {
        int bytes = password.getBytes(StandardCharsets.UTF_8).length;
        if (bytes < 12 || bytes > 72) {
            throw new IllegalStateException("DEMO_PASSWORD must contain 12 to 72 UTF-8 bytes.");
        }
        var idNamespace = "careclaim-demo:";
        String hash = encoder.encode(password);
        for (UserAdministration.Role role : UserAdministration.Role.values()) {
            String label = role.name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
            UUID id = id(idNamespace + label);
            db.sql("""
                INSERT INTO users (id, email, display_name, password_hash) VALUES (:id, :email, :label, :hash)
                ON CONFLICT (id) DO NOTHING
                """).param("id", id).param("email", label + "@demo.example.invalid")
                .param("label", "Demo " + label.replace('-', ' ')).param("hash", hash).update();
            db.sql("INSERT INTO user_roles (user_id, role_name) VALUES (:id, :role) ON CONFLICT DO NOTHING")
                .param("id", id).param("role", role.name()).update();
        }

        UUID member = id(idNamespace + "member-record");
        UUID provider = id(idNamespace + "provider-record");
        UUID policy = id(idNamespace + "policy-record");
        db.sql("""
            INSERT INTO members (id, user_id, member_number, given_name, family_name, birth_date, status)
            VALUES (:id, :user, 'M-DEMO-001', 'Casey', 'Example', DATE '1988-01-15', 'ACTIVE')
            ON CONFLICT (id) DO NOTHING
            """).param("id", member).param("user", id(idNamespace + "member")).update();
        db.sql("""
            INSERT INTO providers (id, provider_number, synthetic_npi, organization, specialty, active, in_network)
            VALUES (:id, 'P-DEMO-001', '9000000001', 'Evergreen Demo Health', 'Outpatient services', true, true)
            ON CONFLICT (id) DO NOTHING
            """).param("id", provider).update();
        db.sql("INSERT INTO provider_users (provider_id, user_id) VALUES (:id, :user) ON CONFLICT DO NOTHING")
            .param("id", provider).param("user", id(idNamespace + "provider")).update();
        db.sql("""
            INSERT INTO policies (id, policy_code, revision, name, starts_on, ends_on, status, annual_deductible, out_of_pocket_max)
            VALUES (:id, 'DEMO-NAVY', 1, 'CareClaim Demo PPO', DATE '2025-01-01', DATE '2035-12-31', 'ACTIVE', 100, 1000)
            ON CONFLICT (id) DO NOTHING
            """).param("id", policy).update();
        db.sql("""
            INSERT INTO policy_benefits (policy_id, procedure_code, category, covered, in_network_only,
                authorization_required, allowed_per_unit, copayment, coinsurance, annual_payable_limit)
            VALUES (:id, 'CC-101', 'Office', true, true, false, 150, 20, 0.2, 2000),
                   (:id, 'CC-205', 'Imaging', true, true, true, 800, 20, 0.2, 4000),
                   (:id, 'CC-310', 'Therapy', true, true, true, 100, 10, 0.1, 1200)
            ON CONFLICT DO NOTHING
            """).param("id", policy).update();
        db.sql("""
            INSERT INTO member_policies (id, member_id, policy_id, starts_on, ends_on)
            VALUES (:id, :member, :policy, DATE '2025-01-01', DATE '2035-12-31')
            ON CONFLICT (id) DO NOTHING
            """).param("id", id(idNamespace + "enrollment")).param("member", member).param("policy", policy).update();
    }

    private static UUID id(String name) {
        return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
    }
}
