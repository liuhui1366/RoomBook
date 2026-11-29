package rooms;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static rooms.Database.rows;
import static rooms.Database.update;

final class Waitlist {
    private final BookingStore db;
    Waitlist(BookingStore db) { this.db=db; }

    private boolean upcoming(BookingStore.Window w) {
        return w.date.toLocalDate().atStartOfDay().plusMinutes(w.start).isAfter(LocalDateTime.now(db.clock));
    }

    String subscribe(Accounts.User user,BookingStore.Window w,int people,String equipment,int target) throws SQLException {
        db.validateBooking(w);
        if(!upcoming(w)) throw new Problem(400,"候补时段已经开始");
        if(people<1 || target<0) throw new Problem(400,"人数或房间编号无效");
        String needs=BookingStore.equipment(equipment);
        return db.transaction(c -> {
            BookingStore.lockQuotaOwner(c,user.name);
            if(target!=0 && rows(c,"SELECT id FROM rooms WHERE id=? AND deleted=0",target).isEmpty())
                throw new Problem(404,"会议室不存在");
            List<String[]> existing=rows(c,"SELECT id FROM room_waitlist WHERE owner_name=? AND booked_day=? "+
                    "AND first_min=? AND last_min=? AND people=? AND needs=? AND target_room=?",
                    user.name,w.date,w.start,w.end,people,needs,target);
            if(!existing.isEmpty()) return existing.get(0)[0];
            String id=UUID.randomUUID().toString();
            update(c,"INSERT INTO room_waitlist(id,owner_name,booked_day,first_min,last_min,people,needs,target_room,state) "+
                    "VALUES (?,?,?,?,?,?,?,?,'WAITING')",id,user.name,w.date,w.start,w.end,people,needs,target);
            match(c,id);
            return id;
        });
    }

    List<String[]> mine(Accounts.User user) throws SQLException {
        LocalDateTime now=LocalDateTime.now(db.clock);
        java.sql.Date day=java.sql.Date.valueOf(now.toLocalDate());
        return db.query("SELECT w.id,w.booked_day,w.first_min,w.last_min,w.people,w.needs,w.target_room,w.state,"+
                "w.matched_room,r.label,w.booking_id FROM room_waitlist w LEFT JOIN rooms r ON r.id=w.matched_room "+
                "WHERE w.owner_name=? AND (w.booked_day>? OR (w.booked_day=? AND w.first_min>?)) "+
                "ORDER BY w.booked_day,w.first_min,w.id",user.name,day,day,now.getHour()*60+now.getMinute());
    }

    void remove(Accounts.User user,String id) throws SQLException {
        db.transaction(c -> {
            if(update(c,"DELETE FROM room_waitlist WHERE id=? AND owner_name=?",id,user.name)==0)
                throw new Problem(404,"找不到此候补记录");
            return null;
        });
    }

    // Each worker rechecks the row after obtaining its write lock; marking it and inserting the notice commit together.
    void scan() throws SQLException {
        LocalDateTime now=LocalDateTime.now(db.clock);
        java.sql.Date day=java.sql.Date.valueOf(now.toLocalDate());
        db.transaction(c -> update(c,"DELETE FROM room_waitlist WHERE booked_day<? OR (booked_day=? AND first_min<=?)",
                day,day,now.getHour()*60+now.getMinute()));
        for(String[] row:db.query("SELECT id FROM room_waitlist WHERE state='WAITING' ORDER BY booked_day,id"))
            db.transaction(c -> {
                if(update(c,"UPDATE room_waitlist SET state=state WHERE id=? AND state='WAITING'",row[0])==1)
                    match(c,row[0]);
                return null;
            });
    }

    private static BookingStore.Window window(String[] row) {
        return new BookingStore.Window(LocalDate.parse(row[0]),Integer.parseInt(row[1]),Integer.parseInt(row[2]));
    }

    private void match(Connection c,String id) throws SQLException {
        String[] row=rows(c,"SELECT booked_day,first_min,last_min,people,needs,target_room,owner_name FROM room_waitlist WHERE id=?",id).get(0);
        BookingStore.Window w=window(row);
        if(!upcoming(w)) return;
        int target=Integer.parseInt(row[5]);
        List<String[]> available=RoomCatalog.search(c,w,Integer.parseInt(row[3]),row[4],target==0?null:target,true);
        if(available.isEmpty()) return;
        String[] room=available.get(0);
        update(c,"UPDATE room_waitlist SET state='NOTIFIED',matched_room=? WHERE id=?",Integer.parseInt(room[0]),id);
        String message=room[1]+" 在 "+row[0]+" "+Server.time(row[1])+"–"+Server.time(row[2])+" 可预约，请到我的候补确认。";
        update(c,"INSERT INTO notices(id,recipient,waitlist_id,kind,body,state) VALUES (?,?,?,'WAITLIST_AVAILABLE',?,'INBOX_ONLY')",
                UUID.randomUUID().toString(),row[6],id,message);
    }

    // null means the selected room was taken and this subscription has been rearmed.
    String confirm(Accounts.User user,String id,int room) throws SQLException {
        return db.transaction(c -> {
            BookingStore.lockQuotaOwner(c,user.name);
            if(update(c,"UPDATE room_waitlist SET state=state WHERE id=? AND owner_name=?",id,user.name)==0)
                throw new Problem(404,"找不到此候补记录");
            String[] row=rows(c,"SELECT booked_day,first_min,last_min,people,needs,state,matched_room,booking_id "+
                    "FROM room_waitlist WHERE id=?",id).get(0);
            if(!Integer.toString(room).equals(row[6])) throw new Problem(409,"请刷新候补记录后选择房间");
            if("BOOKED".equals(row[5])) return row[7];
            BookingStore.Window w=window(row);
            if(!upcoming(w)) throw new Problem(409,"候补时段已经开始");
            int people=Integer.parseInt(row[3]);
            Savepoint beforeBooking=c.setSavepoint();
            String booking;
            try {
                booking=db.createBookings(c,user,room,w,row[4],people,1).get(0)[0];
            } catch(Problem unavailable) {
                if(!java.util.Arrays.asList("SLOT_CONFLICT","ROOM_CHANGED","ROOM_DISABLED","ROOM_CLOSED","ROOM_MAINTENANCE",
                        "CAPACITY_EXCEEDED","CONFLICT","NOT_FOUND").contains(unavailable.code)) throw unavailable;
                // A conflicting slot can be found after earlier slots or the booking row were inserted.
                c.rollback(beforeBooking);
                update(c,"UPDATE room_waitlist SET state='WAITING',matched_room=NULL WHERE id=?",id);
                return null;
            }
            update(c,"UPDATE room_waitlist SET state='BOOKED',booking_id=? WHERE id=?",booking,id);
            return booking;
        });
    }
}
