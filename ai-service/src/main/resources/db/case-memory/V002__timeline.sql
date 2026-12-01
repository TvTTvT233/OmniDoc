CREATE TABLE IF NOT EXISTS case_memory_rollout (
 id INT PRIMARY KEY,
 installed_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);
INSERT INTO case_memory_rollout(id) VALUES(1) ON DUPLICATE KEY UPDATE id=1;
CREATE TABLE IF NOT EXISTS case_memory_event (
 seq BIGINT AUTO_INCREMENT PRIMARY KEY,
 case_id VARCHAR(64) NOT NULL,
 actor VARCHAR(128) NOT NULL,
 action VARCHAR(32) NOT NULL,
 object_id VARCHAR(64) NOT NULL,
 source_id VARCHAR(64),
 revision BIGINT NOT NULL,
 snapshot_id VARCHAR(64),
 previous_uses TEXT,
 confirmed_uses TEXT,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 UNIQUE (case_id,object_id,revision,action),
 INDEX idx_memory_order(case_id,seq),
 FOREIGN KEY (case_id) REFERENCES review_m0_case(case_id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS case_memory_read_position (
 case_id VARCHAR(64) NOT NULL,
 user_id VARCHAR(128) NOT NULL,
 seen BIGINT NOT NULL,
 PRIMARY KEY(case_id,user_id),
 FOREIGN KEY (case_id) REFERENCES review_m0_case(case_id) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS case_memory_page (
 receipt VARCHAR(36) PRIMARY KEY,
 conversation_id VARCHAR(64) NOT NULL,
 start_seq BIGINT NOT NULL,
 last_seq BIGINT NOT NULL,
 ceiling BIGINT NOT NULL,
 reverse_page BOOLEAN NOT NULL DEFAULT FALSE,
 created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
 FOREIGN KEY (conversation_id) REFERENCES case_memory_conversation(conversation_id) ON DELETE CASCADE
);
