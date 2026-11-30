CREATE TABLE IF NOT EXISTS case_memory_conversation (
 conversation_id VARCHAR(64) PRIMARY KEY,
 case_id VARCHAR(64) NOT NULL,
 FOREIGN KEY (conversation_id) REFERENCES ai_conversation(conversation_id) ON DELETE CASCADE,
 FOREIGN KEY (case_id) REFERENCES review_m0_case(case_id) ON DELETE CASCADE,
 INDEX idx_case_memory_case(case_id)
);
