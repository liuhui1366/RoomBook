CREATE TABLE room_waitlist (
    id VARCHAR(36) PRIMARY KEY,
    owner_name VARCHAR(40) NOT NULL,
    booked_day DATE NOT NULL,
    first_min INT NOT NULL,
    last_min INT NOT NULL,
    people INT NOT NULL,
    needs VARCHAR(120) NOT NULL,
    target_room INT NOT NULL,
    state VARCHAR(12) NOT NULL,
    matched_room INT,
    booking_id VARCHAR(36),
    FOREIGN KEY (owner_name) REFERENCES accounts(username),
    UNIQUE(owner_name,booked_day,first_min,last_min,people,needs,target_room)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
CREATE INDEX waitlist_pending ON room_waitlist(state,booked_day);
ALTER TABLE notices MODIFY booking VARCHAR(36) NULL;
ALTER TABLE notices ADD COLUMN waitlist_id VARCHAR(36);
