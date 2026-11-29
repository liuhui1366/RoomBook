package rooms;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RoomDayAvailabilityTest {
    @Test void everyCandidateMatchesExistingWindowQuery() throws Exception {
        LocalDate monday=LocalDate.of(2030,6,3);
        var db=new BookingStore("jdbc:derby:memory:availability"+UUID.randomUUID()+";create=true",
                Clock.fixed(monday.atStartOfDay(BookingStore.ZONE).toInstant(),BookingStore.ZONE));
        var holiday=java.sql.Date.valueOf(monday.plusDays(1));
        db.transaction(c -> {
            Database.update(c,"UPDATE rooms SET approval=1 WHERE id=2");
            Database.update(c,"INSERT INTO rooms(id,label,capacity,equipment,enabled) VALUES (11,'off',12,'projector',0)");
            Database.update(c,"INSERT INTO rooms(id,label,capacity,equipment,deleted) VALUES (12,'gone',12,'projector',1)");
            Database.update(c,"INSERT INTO room_hours VALUES (2,1,450,690)");
            Database.update(c,"INSERT INTO room_hours VALUES (3,1,0,0)");
            Database.update(c,"INSERT INTO day_override VALUES (3,?,570,840)",java.sql.Date.valueOf(monday));
            Database.update(c,"INSERT INTO holidays VALUES (?)",holiday);
            Database.update(c,"INSERT INTO day_override VALUES (3,?,0,1440)",holiday);
            Database.update(c,"INSERT INTO maintenance VALUES ('repair',3,?,600,630,'test')",holiday);
            Database.update(c,"INSERT INTO maintenance VALUES ('repair2',3,?,660,690,'test')",holiday);
            Database.update(c,"INSERT INTO bookings(id,room,booked_day,first_min,last_min,holder,owner_name,status) "+
                    "VALUES ('pending',3,?,630,660,'old','/legacy','PENDING_APPROVAL')",holiday);
            Database.update(c,"INSERT INTO slots VALUES (3,?,630,'pending')",holiday);
            return null;
        });
        try(var connection=db.open()) {
            for(LocalDate date:List.of(monday,monday.plusDays(1))) {
                for(String needs:List.of("","projector,whiteboard","camera")) {
                    var preferred=new BookingStore.Window(date,720,780);
                    var snapshot=RoomDayAvailability.load(db,preferred,720,720,6,needs);
                    for(int start=0;start<=1380;start+=30) {
                        int end=start+60;
                        var slot=new BookingStore.Window(date,start,end);
                        for(boolean approvalClosed:List.of(false,true)) {
                            var expected=RoomCatalog.search(connection,slot,6,needs,null,true,approvalClosed)
                                    .stream().map(row->Integer.parseInt(row[0])).toList();
                            List<Integer> actual=new ArrayList<>();
                            for(var room:snapshot)
                                if(room.fits(start,end,approvalClosed)) actual.add(room.room().id());
                            assertThat(actual).as("%s %s %d approvalClosed=%s",date,needs,start,approvalClosed)
                                    .containsExactlyInAnyOrderElementsOf(expected);
                        }
                    }
                }
            }
        }
    }
}
