CREATE INDEX slots_day_minute ON slots (booked_day, minute_of_day);
CREATE INDEX maintenance_day_window ON maintenance (booked_day, first_min, last_min, room);
