-- 单价表按版本生效，暂不区分分时费率。采用官方美元高峰价保守估算，不回算历史调用。
INSERT INTO llm_model_prices (
    provider, model, currency,
    input_cache_hit_price_per_million, input_cache_miss_price_per_million, output_price_per_million,
    effective_from, source_reference
)
SELECT 'deepseek', 'deepseek-flash', 'USD',
       0.00600000, 0.30000000, 1.20000000,
       '2026-12-12 00:00:00', 'https://api-docs.deepseek.com/quick_start/pricing/'
WHERE NOT EXISTS (
    SELECT 1 FROM llm_model_prices
    WHERE provider = 'deepseek' AND model = 'deepseek-flash' AND deleted = 0
      AND effective_from <= '2026-12-12 00:00:00'
      AND (effective_to IS NULL OR effective_to > '2026-12-12 00:00:00')
);
