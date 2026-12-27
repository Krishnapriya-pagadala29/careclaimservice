# CareClaim engineering notes

## Data relationships

```mermaid
erDiagram
  USERS ||--o{ USER_ROLES : has
  USERS ||--o{ REFRESH_SESSIONS : owns
  USERS |o--o| MEMBERS : signs_in_for
  PROVIDERS ||--o{ PROVIDER_USERS : delegates
  MEMBERS ||--o{ MEMBER_POLICIES : enrolls
  POLICIES ||--o{ MEMBER_POLICIES : covers
  POLICIES ||--o{ POLICY_BENEFITS : defines
  MEMBER_POLICIES ||--o{ BENEFIT_ACCUMULATORS : tracks
  MEMBERS ||--o{ PRIOR_AUTHORIZATIONS : requests
  MEMBERS ||--o{ CLAIMS : receives
  CLAIMS ||--|{ CLAIM_SERVICE_LINES : bills
  PRIOR_AUTHORIZATIONS |o--o{ CLAIM_SERVICE_LINES : supports
  CLAIMS ||--o{ ADJUDICATION_RESULTS : evaluates
  CLAIMS ||--o| PAYMENTS : settles
  ADJUDICATION_RESULTS ||--o{ APPEALS : retains
  USERS ||--o{ NOTIFICATIONS : receives
```

## Engineering decisions

| Concept | Where and why |
| --- | --- |
| Separation of concerns | Spring controllers validate and authorize request DTOs. Eligibility and authorization services expose reusable domain operations. Claim adjudication orchestrates persistence around a pure financial engine. |
| JPA and SQL | The member directory uses a versioned JPA entity, a Spring Data repository and a paged query. Workflow modules use named SQL parameters where conditional updates, row locks and PostgreSQL constraints provide explicit guarantees. |
| State transitions | Claims, authorizations and appeals define the states from which each action is available. Each successful transition emits timestamped history. |
| Financial correctness | The BigDecimal engine is deterministic and tested independently. Finalization captures policy revision, amounts and reasons in immutable adjudication versions. |
| Transactions | Claim drafts save the header and lines together. Approval rechecks balances under locks and commits the decision, balance updates and unit usage together. Simulated payment uses a unique constraint and a claim-row lock. |
| Concurrency | Member and authorization locks serialize competing approvals. Claim optimistic version checks protect draft edits. Auth refresh consumes the old session token with a conditional update. |
| Secure storage | Spring Security verifies access JWTs and the account token version. BCrypt stores passwords. CSRF protections cover cookie-backed session actions. Document content lives behind an authorization check. |
| Performance | Indexes support coverage date lookups, status queues and chronological audit records. Use PostgreSQL EXPLAIN ANALYZE with synthetic rows to confirm index choices as dataset sizes grow. |
| React | React Router stores the selected workspace in the URL. Hooks manage forms and local workflow steps. Redux Toolkit keeps the short-lived session in memory and RTK Query caches server reads and invalidates them after writes. |
| Verification | Unit tests cover financial reconciliation. MockMvc verifies rejected requests. A PostgreSQL HTTP suite tests competing approvals, idempotent payment and authorized records. Playwright exercises the browser. |

## Interview walkthrough

1. Explain how a provider verifies eligibility for the date and code using coverage, network rules and available benefits.
2. Walk a claim from draft through analyst review. Show how policy revisions and rounding rules produce a reproducible result.
3. Explain what happens when two claims contend for the last authorization unit. One final approval commits. A changed preview returns to the assigned analyst with a reason code.
4. Explain how a payment retry returns the existing payment reference and how an independent appeal preserves the original adjudication.

## Future service extraction

Start with the existing service interfaces. Consider extracting notifications or document storage first because they have clearer asynchronous or storage boundaries. Then evaluate Authentication, Eligibility, Prior Authorization, Claims, Adjudication and Payment individually.

An API gateway can route traffic and enforce common limits. Kafka or RabbitMQ can deliver domain events through a transactional outbox. Consumers should tolerate duplicates and late delivery. A saga can coordinate steps across per-service databases using compensating actions. Such a workflow has eventual consistency and no single cross-service ACID transaction. Distributed tracing, a service registry or platform discovery, and circuit breakers become relevant after there are independent deployable services.

Authorization and benefit consumption currently rely on one PostgreSQL transaction. Splitting those writes across services requires an explicit ownership and reservation redesign. Keep those modules together until that tradeoff is justified.
