package rooms;

import java.sql.*;
import java.time.LocalDate;
import java.util.*;

/** A snapshot for one recommendation. Each bit represents one available half hour. */
record RoomDayAvailability(BookingAssistant.Room room, boolean approvalRequired, BitSet free) {
    static Collection<RoomDayAvailability> load(BookingStore store, BookingStore.Window preferred,
                                                int earlier, int later, int people, String needs) throws SQLException {
        int first = Math.max(0, preferred.start - earlier);
        int last = Math.min(1440, preferred.end + later);
        LocalDate day = preferred.date.toLocalDate();
        StringBuilder sql = new StringBuilder("""
                SELECT r.id,r.label,r.capacity,r.equipment,r.approval,
                       COALESCE(d.opens,h.opens,540),COALESCE(d.closes,h.closes,1080),busy.lo,busy.hi
                FROM rooms r
                LEFT JOIN day_override d ON d.room=r.id AND d.booked_day=?
                LEFT JOIN room_hours h ON h.room=r.id AND h.weekday=?
                LEFT JOIN (
                    SELECT room,minute_of_day AS lo,minute_of_day+30 AS hi FROM slots
                    WHERE booked_day=? AND minute_of_day>=? AND minute_of_day<?
                    UNION ALL
                    SELECT room,first_min AS lo,last_min AS hi FROM maintenance
                    WHERE booked_day=? AND last_min>? AND first_min<?
                ) busy ON busy.room=r.id
                WHERE r.enabled=1 AND r.deleted=0 AND r.capacity>=?
                  AND (d.room IS NOT NULL OR NOT EXISTS (SELECT 1 FROM holidays WHERE booked_day=?))
                """);
        List<Object> args = new ArrayList<>(List.of(preferred.date,day.getDayOfWeek().getValue(),
                preferred.date,first,last,preferred.date,first,last,people,preferred.date));
        if (!needs.isEmpty()) {
            for (String item : needs.split(",")) {
                sql.append(" AND (',' || r.equipment || ',') LIKE ?");
                args.add("%,"+item+",%");
            }
        }
        Map<Integer,RoomDayAvailability> rooms = new HashMap<>();
        try (Connection c=store.open(); PreparedStatement p=Database.prepare(c,sql.toString(),args.toArray());
             ResultSet rows=p.executeQuery()) {
            while (rows.next()) {
                int id = rows.getInt(1);
                RoomDayAvailability availability = rooms.get(id);
                if (availability == null) {
                    BitSet free = new BitSet(48);
                    free.set(rows.getInt(6)/30,rows.getInt(7)/30);
                    var room = new BookingAssistant.Room(id,rows.getString(2),rows.getInt(3),rows.getString(4));
                    availability = new RoomDayAvailability(room,rows.getInt(5)!=0,free);
                    rooms.put(id,availability);
                }
                int lo = rows.getInt(8);
                if (!rows.wasNull()) availability.free.clear(lo/30,rows.getInt(9)/30);
            }
        }
        return rooms.values();
    }

    boolean fits(int start, int end, boolean approvalClosed) {
        return !(approvalRequired && approvalClosed) && free.nextClearBit(start/30)>=end/30;
    }
}
