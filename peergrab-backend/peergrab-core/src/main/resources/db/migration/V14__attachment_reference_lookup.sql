ALTER TABLE student_verification ADD INDEX idx_verification_evidence (evidence_file_id);
ALTER TABLE dispute_evidence ADD INDEX idx_dispute_evidence_file (file_id);
