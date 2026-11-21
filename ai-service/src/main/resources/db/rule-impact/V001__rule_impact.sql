CREATE TABLE IF NOT EXISTS rule_impact_analysis (
 analysis_id VARCHAR(36) PRIMARY KEY,
 owner_id VARCHAR(128) NOT NULL,
 document_id VARCHAR(64) NOT NULL,
 old_version INT NOT NULL,
 new_version INT NOT NULL,
 revision INT NOT NULL,
 preview_json LONGTEXT NOT NULL,
 confirmed_json LONGTEXT,
 created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP NOT NULL
);
CREATE TABLE IF NOT EXISTS rule_impact_dependency (
 case_id VARCHAR(128) PRIMARY KEY,
 document_id VARCHAR(64) NOT NULL,
 old_version INT NOT NULL,
 revision INT NOT NULL,
 scope_json LONGTEXT NOT NULL
);
