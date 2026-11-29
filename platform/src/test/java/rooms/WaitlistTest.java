package rooms;

import java.time.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class WaitlistTest {
    @Test void matchHonorsRequirementsAndRollsBackPartiallyClaimedSlots() throws Exception {
        String url="jdbc:derby:memory:wait"+UUID.randomUUID()+";create=true";
        Clock clock=Clock.fixed(Instant.parse("2030-06-03T02:00:00Z"),BookingStore.ZONE);
        BookingStore store=new BookingStore(url,clock);
        Accounts accounts=new Accounts(store);
        accounts.register("waiter","waiter-password");
        accounts.register("other","other-password");
        var user=new Accounts.User("waiter",false);
        var other=new Accounts.User("other",false);
        var admin=new Accounts.User("admin",true);
        var day=LocalDate.now(clock).plusDays(1);
        var window=new BookingStore.Window(day,840,900);
        String maintenance=store.addMaintenance(admin,3,window,"test");
        // Only room 3 has a camera; another free room with enough seats must not trigger a notice.
        String id=store.waitlist.subscribe(user,window,8,"camera",0);
        assertThat(store.waitlist.mine(user).get(0)[7]).isEqualTo("WAITING");
        store.removeMaintenance(admin,maintenance,"complete");
        store.waitlist.scan();
        assertThat(store.waitlist.mine(user).get(0)[8]).isEqualTo("3");
        String blocker=store.book(other,3,new BookingStore.Window(day,870,900),"",1);
        assertThat(store.waitlist.confirm(user,id,3)).isNull();
        assertThat(store.query("SELECT id FROM bookings WHERE owner_name='waiter'")).isEmpty();
        assertThat(store.query("SELECT booking FROM slots WHERE minute_of_day=840")).isEmpty();
        assertThat(store.waitlist.mine(user).get(0)[7]).isEqualTo("WAITING");
        store.cancel(other,blocker,null);
        var restarted=new BookingStore(url,clock);
        restarted.waitlist.scan();
        assertThat(restarted.query("SELECT id FROM notices WHERE waitlist_id=?",id)).hasSize(2);
        String booked=restarted.waitlist.confirm(user,id,3);
        assertThat(restarted.waitlist.confirm(user,id,3)).isEqualTo(booked);
        restarted.waitlist.remove(user,id);
        assertThat(restarted.query("SELECT id FROM bookings WHERE id=? AND status='CONFIRMED'",booked)).hasSize(1);
        String expired=restarted.waitlist.subscribe(user,window,100,"",0);
        var later=new BookingStore(url,Clock.offset(clock,Duration.ofDays(2)));
        later.waitlist.scan();
        assertThat(later.waitlist.mine(user)).isEmpty();
        assertThat(later.query("SELECT id FROM notices WHERE waitlist_id=?",expired)).isEmpty();
    }
}
