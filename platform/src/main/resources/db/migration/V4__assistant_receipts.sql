CREATE TABLE assistant_receipts (
    draft_id VARCHAR(36) PRIMARY KEY,
    owner_name VARCHAR(40) NOT NULL,
    booking_id VARCHAR(36) NOT NULL UNIQUE,
    room INT NOT NULL,
    booked_day DATE NOT NULL,
    preferred_start VARCHAR(5) NOT NULL,
    chosen_start VARCHAR(5) NOT NULL,
    duration_min INT NOT NULL,
    attendees INT NOT NULL,
    equipment VARCHAR(120) NOT NULL,
    FOREIGN KEY (booking_id) REFERENCES bookings(id),
    FOREIGN KEY (owner_name) REFERENCES accounts(username)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
