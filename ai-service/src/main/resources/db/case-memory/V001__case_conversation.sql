CREATE TABLE IF NOT EXISTS case_memory_conversation (
 conversation_id VARCHAR(64) PRIMARY KEY,
 case_id VARCHAR(64) NOT NULL,
 INDEX idx_case_memory_case(case_id)
);
