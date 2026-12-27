CREATE TABLE members (
    id uuid PRIMARY KEY,
    user_id uuid UNIQUE REFERENCES users(id),
    member_number varchar(30) NOT NULL UNIQUE,
    given_name varchar(80) NOT NULL,
    family_name varchar(80) NOT NULL,
    birth_date date NOT NULL,
    email varchar(254),
    phone varchar(30),
    status varchar(12) NOT NULL CHECK (status IN ('ACTIVE', 'INACTIVE', 'SUSPENDED', 'TERMINATED')),
    version bigint NOT NULL DEFAULT 0
);

CREATE INDEX members_name_idx ON members (family_name, given_name);

CREATE TABLE dependents (
    member_id uuid PRIMARY KEY REFERENCES members(id),
    subscriber_id uuid NOT NULL REFERENCES members(id),
    relationship varchar(30) NOT NULL,
    CHECK (member_id <> subscriber_id)
);
CREATE INDEX dependents_subscriber_idx ON dependents (subscriber_id);

CREATE TABLE providers (
    id uuid PRIMARY KEY,
    provider_number varchar(30) NOT NULL UNIQUE,
    synthetic_npi char(10) NOT NULL UNIQUE CHECK (synthetic_npi ~ '^[0-9]{10}$'),
    organization varchar(160) NOT NULL,
    specialty varchar(100) NOT NULL,
    email varchar(254),
    phone varchar(30),
    in_network boolean NOT NULL,
    active boolean NOT NULL,
    version bigint NOT NULL DEFAULT 0
);

CREATE TABLE provider_users (
    provider_id uuid NOT NULL REFERENCES providers(id),
    user_id uuid NOT NULL REFERENCES users(id),
    PRIMARY KEY (provider_id, user_id)
);
CREATE INDEX provider_users_user_idx ON provider_users (user_id);

CREATE TABLE policies (
    id uuid PRIMARY KEY,
    policy_code varchar(30) NOT NULL,
    revision integer NOT NULL CHECK (revision > 0),
    name varchar(150) NOT NULL,
    starts_on date NOT NULL,
    ends_on date NOT NULL CHECK (ends_on >= starts_on),
    status varchar(10) NOT NULL CHECK (status IN ('DRAFT', 'ACTIVE', 'EXPIRED', 'RETIRED')),
    annual_deductible numeric(14, 2) NOT NULL CHECK (annual_deductible >= 0),
    out_of_pocket_max numeric(14, 2) NOT NULL CHECK (out_of_pocket_max >= 0),
    UNIQUE (policy_code, revision)
);

CREATE TABLE procedure_codes (
    code varchar(16) PRIMARY KEY,
    description varchar(160) NOT NULL
);

CREATE TABLE diagnosis_codes (
    code varchar(16) PRIMARY KEY,
    description varchar(160) NOT NULL
);

CREATE TABLE policy_benefits (
    policy_id uuid REFERENCES policies(id),
    procedure_code varchar(16) REFERENCES procedure_codes(code),
    category varchar(60) NOT NULL,
    covered boolean NOT NULL,
    in_network_only boolean NOT NULL,
    authorization_required boolean NOT NULL,
    allowed_per_unit numeric(14, 2) NOT NULL CHECK (allowed_per_unit >= 0),
    copayment numeric(14, 2) NOT NULL CHECK (copayment >= 0),
    coinsurance numeric(5, 4) NOT NULL CHECK (coinsurance BETWEEN 0 AND 1),
    annual_payable_limit numeric(14, 2) CHECK (annual_payable_limit >= 0),
    PRIMARY KEY (policy_id, procedure_code)
);

CREATE TABLE member_policies (
    id uuid PRIMARY KEY,
    member_id uuid NOT NULL REFERENCES members(id),
    policy_id uuid NOT NULL REFERENCES policies(id),
    starts_on date NOT NULL,
    ends_on date NOT NULL CHECK (ends_on >= starts_on),
    UNIQUE (member_id, policy_id, starts_on)
);

CREATE INDEX member_policies_service_date_idx ON member_policies (member_id, starts_on DESC, ends_on);

CREATE TABLE benefit_accumulators (
    enrollment_id uuid REFERENCES member_policies(id),
    benefit_year integer NOT NULL,
    deductible_used numeric(14, 2) NOT NULL DEFAULT 0 CHECK (deductible_used >= 0),
    out_of_pocket_used numeric(14, 2) NOT NULL DEFAULT 0 CHECK (out_of_pocket_used >= 0),
    PRIMARY KEY (enrollment_id, benefit_year)
);

CREATE TABLE benefit_payable_accumulators (
    enrollment_id uuid,
    benefit_year integer,
    procedure_code varchar(16) REFERENCES procedure_codes(code),
    payable_used numeric(14, 2) NOT NULL DEFAULT 0 CHECK (payable_used >= 0),
    PRIMARY KEY (enrollment_id, benefit_year, procedure_code),
    FOREIGN KEY (enrollment_id, benefit_year) REFERENCES benefit_accumulators(enrollment_id, benefit_year)
);
