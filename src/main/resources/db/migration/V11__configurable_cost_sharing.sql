ALTER TABLE policies ADD COLUMN cost_share_order varchar(20) NOT NULL DEFAULT 'DEDUCTIBLE_FIRST';
ALTER TABLE policies ADD CONSTRAINT policies_cost_share_order_check
    CHECK (cost_share_order IN ('DEDUCTIBLE_FIRST', 'COPAY_FIRST'));
