CREATE TABLE IF NOT EXISTS ai_summary_job (
  id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  owner_id VARBINARY(128) NOT NULL,
  request_key VARBINARY(128),
  fingerprint BINARY(32) NOT NULL,
  content LONGTEXT NOT NULL,
  max_length INT NOT NULL,
  model VARCHAR(64) NOT NULL,
  status VARCHAR(12) NOT NULL DEFAULT 'queued',
  execution INT NOT NULL DEFAULT 0,
  lease_until DATETIME(3),
  submitted DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  started DATETIME(3),
  finished DATETIME(3),
  result JSON,
  error VARCHAR(100),
  UNIQUE KEY summary_intent (owner_id,request_key),
  KEY summary_recovery (status,lease_until),
  KEY summary_retention (finished)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS ai_summary_event (
  id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
  job_id VARCHAR(40) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  execution INT NOT NULL,
  state VARCHAR(12) NOT NULL DEFAULT 'pending',
  attempts INT NOT NULL DEFAULT 0,
  due DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  reason VARCHAR(80),
  UNIQUE KEY summary_generation (job_id,execution),
  KEY summary_dispatch (state,due),
  FOREIGN KEY (job_id) REFERENCES ai_summary_job(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
