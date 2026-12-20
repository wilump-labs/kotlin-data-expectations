CREATE SCHEMA IF NOT EXISTS analytics;
CREATE TABLE IF NOT EXISTS analytics.observations (
  series_id VARCHAR(64) NOT NULL,
  observed_at TIMESTAMP(6) NOT NULL,
  metric_value DECIMAL(24,8),
  metric_low DECIMAL(24,8),
  metric_high DECIMAL(24,8)
);
CREATE TABLE IF NOT EXISTS analytics.quality_issues (
  series_id VARCHAR(64) NOT NULL,
  observed_at TIMESTAMP(6) NOT NULL,
  metric_value DECIMAL(24,8),
  metric_low DECIMAL(24,8),
  metric_high DECIMAL(24,8)
);
CREATE TABLE IF NOT EXISTS analytics.coverage (
  series_id VARCHAR(64) NOT NULL,
  observed_at TIMESTAMP(6) NOT NULL,
  metric_value DECIMAL(24,8),
  metric_low DECIMAL(24,8),
  metric_high DECIMAL(24,8)
);
CREATE TABLE IF NOT EXISTS analytics.zero_history (
  series_id VARCHAR(64) NOT NULL,
  observed_at TIMESTAMP(6) NOT NULL,
  metric_value DECIMAL(24,8),
  metric_low DECIMAL(24,8),
  metric_high DECIMAL(24,8)
);
CREATE USER IF NOT EXISTS demo_reader PASSWORD 'demo-reader';
GRANT SELECT ON analytics.observations TO demo_reader;
GRANT SELECT ON analytics.quality_issues TO demo_reader;
GRANT SELECT ON analytics.coverage TO demo_reader;
GRANT SELECT ON analytics.zero_history TO demo_reader;
