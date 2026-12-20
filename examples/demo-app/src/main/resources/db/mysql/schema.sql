CREATE TABLE IF NOT EXISTS expectations_demo.observations (
  series_id VARCHAR(64) NOT NULL,
  observed_at TIMESTAMP(6) NOT NULL,
  metric_value DECIMAL(24,8),
  metric_low DECIMAL(24,8),
  metric_high DECIMAL(24,8)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS expectations_demo.quality_issues (
  series_id VARCHAR(64) NOT NULL,
  observed_at TIMESTAMP(6) NOT NULL,
  metric_value DECIMAL(24,8),
  metric_low DECIMAL(24,8),
  metric_high DECIMAL(24,8)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS expectations_demo.coverage (
  series_id VARCHAR(64) NOT NULL,
  observed_at TIMESTAMP(6) NOT NULL,
  metric_value DECIMAL(24,8),
  metric_low DECIMAL(24,8),
  metric_high DECIMAL(24,8)
) ENGINE=InnoDB;
CREATE TABLE IF NOT EXISTS expectations_demo.zero_history (
  series_id VARCHAR(64) NOT NULL,
  observed_at TIMESTAMP(6) NOT NULL,
  metric_value DECIMAL(24,8),
  metric_low DECIMAL(24,8),
  metric_high DECIMAL(24,8)
) ENGINE=InnoDB;
