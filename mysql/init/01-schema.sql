-- COMP20081 MySQL schema (remote DB)
-- User accounts, file metadata, ACLs, logs

USE comp20081;

-- User accounts and roles
CREATE TABLE IF NOT EXISTS users (
  id INT AUTO_INCREMENT PRIMARY KEY,
  username VARCHAR(255) NOT NULL UNIQUE,
  password_hash VARCHAR(512) NOT NULL,
  role VARCHAR(64) DEFAULT 'user',
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- File metadata (which file, which chunks, which storage nodes)
CREATE TABLE IF NOT EXISTS file_metadata (
  id INT AUTO_INCREMENT PRIMARY KEY,
  file_name VARCHAR(512) NOT NULL,
  owner_id INT NOT NULL,
  total_size BIGINT DEFAULT 0,
  chunk_count INT DEFAULT 0,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  FOREIGN KEY (owner_id) REFERENCES users(id)
);

-- Chunk placement (file_id, chunk_index, storage_node_id)
CREATE TABLE IF NOT EXISTS chunk_placement (
  id INT AUTO_INCREMENT PRIMARY KEY,
  file_id INT NOT NULL,
  chunk_index INT NOT NULL,
  storage_node VARCHAR(64) NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (file_id) REFERENCES file_metadata(id) ON DELETE CASCADE,
  UNIQUE KEY (file_id, chunk_index)
);

-- Access Control Lists
CREATE TABLE IF NOT EXISTS acls (
  id INT AUTO_INCREMENT PRIMARY KEY,
  file_id INT NOT NULL,
  user_id INT NOT NULL,
  permission ENUM('read','write','delete') NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (file_id) REFERENCES file_metadata(id) ON DELETE CASCADE,
  FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE,
  UNIQUE KEY (file_id, user_id, permission)
);

-- System and user logs
CREATE TABLE IF NOT EXISTS logs (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  log_type VARCHAR(32) NOT NULL,
  user_id INT NULL,
  message TEXT,
  details JSON NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE SET NULL
);

CREATE INDEX idx_logs_created ON logs(created_at);
CREATE INDEX idx_logs_type ON logs(log_type);

-- Path-based ACLs (persistent permissions per file path for each user)
CREATE TABLE IF NOT EXISTS path_acls (
  path VARCHAR(512) NOT NULL,
  username VARCHAR(255) NOT NULL,
  can_read TINYINT(1) DEFAULT 1,
  can_write TINYINT(1) DEFAULT 0,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (path(255), username(255))
);

-- Chunked file metadata (path -> num chunks, size, IV for decryption)
CREATE TABLE IF NOT EXISTS chunked_files (
  path VARCHAR(512) NOT NULL PRIMARY KEY,
  num_chunks INT NOT NULL,
  chunk_size INT NOT NULL,
  total_size BIGINT NOT NULL,
  iv_base64 VARCHAR(96) NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

-- Which chunk is stored on which storage node (path-based)
CREATE TABLE IF NOT EXISTS chunk_placement_path (
  path VARCHAR(512) NOT NULL,
  chunk_index INT NOT NULL,
  storage_node VARCHAR(64) NOT NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (path(255), chunk_index)
);
