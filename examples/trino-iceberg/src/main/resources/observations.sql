CREATE TABLE IF NOT EXISTS iceberg.trino_iceberg_demo.observations
WITH (format = 'PARQUET', format_version = 2)
AS
SELECT series_id, CAST(observed_at AS TIMESTAMP(6) WITH TIME ZONE) AS observed_at,
    CAST(metric_value AS DECIMAL(20,4)) AS metric_value
FROM (VALUES
    ('valid', TIMESTAMP '2026-01-01 00:30:00 UTC', 100),
    ('valid', TIMESTAMP '2026-01-01 01:30:00 UTC', 100),
    ('valid', TIMESTAMP '2026-01-01 02:30:00 UTC', 100),
    ('valid', TIMESTAMP '2026-01-01 03:30:00 UTC', 101),
    ('invalid', TIMESTAMP '2026-01-02 00:30:00 UTC', 100),
    ('invalid', TIMESTAMP '2026-01-02 01:30:00 UTC', 100),
    ('invalid', TIMESTAMP '2026-01-02 02:30:00 UTC', 100),
    ('invalid', TIMESTAMP '2026-01-02 03:30:00 UTC', 140)
) AS fixture (series_id, observed_at, metric_value)
