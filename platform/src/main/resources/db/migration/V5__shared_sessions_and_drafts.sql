CREATE TABLE login_sessions (
    token_hash CHAR(44) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_name VARCHAR(40) NOT NULL,
    expires_at BIGINT NOT NULL,
    INDEX session_expiry (expires_at),
    FOREIGN KEY (owner_name) REFERENCES accounts(username) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE assistant_drafts (
    draft_id VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    owner_name VARCHAR(40) NOT NULL,
    expires_at BIGINT NOT NULL,
    confirmed SMALLINT NOT NULL DEFAULT 0,
    payload MEDIUMTEXT NOT NULL,
    INDEX draft_expiry (expires_at),
    FOREIGN KEY (owner_name) REFERENCES accounts(username) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
