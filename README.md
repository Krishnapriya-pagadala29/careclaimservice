# CareClaim service

Spring Boot backend for the CareClaim healthcare claims and prior authorization simulator.

## Local startup

Use Java 17 or newer. Create a local PostgreSQL database and set the runtime variables listed in `.env.example` in your shell or IntelliJ run configuration. Spring Boot reads the process environment. Flyway applies migrations at startup, and Hibernate validates the schema.

Run `./mvnw spring-boot:run` or `.\mvnw.cmd spring-boot:run` on Windows. Check `GET /actuator/health` for application and database readiness. Run `./mvnw verify` to build and test.

## Foundation design

Maven manages the build. Spring Boot auto-configuration provides the web server and database pool. Flyway owns schema changes. The audit migration indexes each resource’s events by descending timestamp to support history lookups. REST validation errors use Spring Problem Details and expose field messages without echoing rejected values.

## Identity and demo data

Set `JWT_SECRET_BASE64` to at least 32 cryptographically random bytes encoded as Base64. The optional `BOOTSTRAP_ADMIN_EMAIL` and `BOOTSTRAP_ADMIN_PASSWORD` variables create the first administrator on a fresh database. Remove them from the process configuration after initialization.

To load synthetic accounts, enable the Spring profile `demo` and set `DEMO_PASSWORD` to a local-only password. Sign in with a lowercase hyphen-separated role followed by `@demo.example.invalid`, such as `medical-reviewer@demo.example.invalid`. Use the demo profile only with an isolated demonstration database.

The normal refresh cookie is secure and requires HTTPS. For loopback HTTP development only, set `CARECLAIM_AUTH_SECURE_COOKIES=false`. Login, refresh, and logout require a CSRF token obtained from `GET /api/auth/csrf`. Access tokens last five minutes and are retained in frontend memory. The database stores only hashes of opaque refresh tokens. Deactivating an account or changing its password invalidates existing sessions.

Run the identity and coverage smoke checks against a fresh disposable database using Node.js 22 and `node scripts/smoke-identity.mjs`. Supply `CARECLAIM_TEST_URL` and the same bootstrap variables used to start the service. The check creates synthetic records and deactivates its synthetic member account.

## Claims and coverage design

```mermaid
flowchart LR
  Provider --> Eligibility
  Eligibility --> Policy[Versioned policy and benefit balances]
  Provider --> Authorization[Prior authorization]
  Reviewer --> Authorization
  Provider --> Claims
  Analyst --> Claims
  Claims --> Eligibility
  Claims --> Authorization
  Claims --> Adjudication
```

- **Domain boundaries.** Claims uses the eligibility and authorization service interfaces. Controllers publish request and response records rather than returning JPA entities. The member directory uses Spring Data JPA and optimistic version checks. Workflow SQL uses bound parameters through JdbcClient.
- **Policy revisions.** Benefits can change while a revision is a draft. A published revision preserves the pricing and coverage assumptions attached to a decision. Enrollment overlap is checked while locking the member row.
- **Cost sharing.** The demonstration policy caps the billed amount at the configured allowed amount per unit, applies the configured deductible-first or copay-first order, then coinsurance, caps patient cost at the remaining out-of-pocket amount, then caps insurer payment at the remaining benefit limit. Insurer shortfalls due to that final cap appear as denied amounts. Monetary rounding uses BigDecimal with HALF_UP to the cent.
- **Financial reconciliation.** For a $1,000 billed line with $800 allowed, a $100 deductible, a $20 copay and 20% coinsurance on the remaining $680, the adjustment is $200, patient responsibility is $256 and insurer payment is $544.
- **Final approval.** The claim row serializes concurrent actions. Approval locks the member and authorization rows, recalculates the decision, and compares it against the analyst preview. Changed inputs return the claim to review. A matching preview commits the decision, audit history, benefit balances and approved-unit consumption together. Finalization retries return the existing result.
- **Query design.** Composite indexes cover coverage by member and service date, provider and member workflow queues, and per-record timelines. Unique constraints enforce one active duplicate fingerprint, one final adjudication and consistent relationships.

The core synthetic smoke test is `node scripts/smoke-core.mjs` on an isolated database with the demo profile. It runs simultaneous approval requests for the last authorized unit and checks the resulting status, history and consumed units.

## API and deployment

Use the [engineering notes](ENGINEERING.md) for the ER diagram, architecture decisions and interview walkthrough. Enable local OpenAPI and Swagger with `CARECLAIM_API_DOCS_ENABLED=true` and use `/v3/api-docs` or `/swagger-ui/index.html`. Use a demo account or valid bearer token for protected API calls.

`application-dev.yml` supports loopback HTTP. `application-prod.yml` uses secure cookies and JSON logs. Build a standalone container with `docker build -t careclaimservice .`. Provide the PostgreSQL connection variables and JWT signing material at runtime. CI runs Maven tests, starts PostgreSQL, executes the HTTP workflows and builds this image. See the [workspace README](../README.md) for Compose and deployment topology.

Deploy with HTTPS and authenticated, private database access. This is a synthetic-data application. The included upload checks cover size and file signature. Production document scanning, shared identity, retention policies, and formal security review are separate deployment work.

## Optional enhancements

- Set `CARECLAIM_CACHE_ENABLED=true` and configure `SPRING_DATA_REDIS_HOST` for a 30-second cache of dashboard summaries. Keys include the viewer, roles and date range. PostgreSQL remains authoritative for eligibility, claims and payments. An unavailable cache falls back to PostgreSQL.
- The assistant is off by default. To enable it in an isolated synthetic demo, use the `demo` profile and set `CARECLAIM_AI_ENABLED=true`, `OPENAI_API_KEY`, and `CARECLAIM_AI_MODEL` to an approved model that supports structured output. The application submits a request only after the user confirms the input is synthetic. No application decisions are written by the assistant.
- The policy assistant retrieves the selected revision and its benefit terms from PostgreSQL. The other tasks can summarize pasted document text, extract fields, flag inconsistencies, help a reviewer organize evidence, or explain aggregate data. PDF, PNG, and JPEG attachment upload/download works in the core product. Automatic extraction from binary attachments is outside the current assistant flow.
- When configured, the OpenAI provider uses the Responses API with a bounded timeout, structured output, no tools, and `store: false`. Treat model output as reviewer assistance. Review the provider integration and billing settings before enabling it. [OpenAI developer quickstart](https://developers.openai.com/api/docs/quickstart)
- Access JVM, HTTP, and connection pool measurements through protected `/actuator/metrics` endpoints. Readiness probes and structured production logs support deployment health checks.

The note on future service extraction is in [ENGINEERING.md](ENGINEERING.md).
