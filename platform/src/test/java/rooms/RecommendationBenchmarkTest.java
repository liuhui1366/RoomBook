package rooms;

import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.logging.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.assertj.core.api.Assertions.assertThat;
import rooms.BookingLanguageModel.Criteria;

/** Run on an empty disposable MySQL database, with the background jobs disabled. */
@EnabledIfEnvironmentVariable(named="ROOMBOOK_RECOMMENDATION_BENCH",matches="1")
@EnabledIfEnvironmentVariable(named="ROOMBOOK_MYSQL_TEST_URL",matches="jdbc:mysql:.+")
@SpringBootTest(properties={"spring.datasource.url=${ROOMBOOK_MYSQL_TEST_URL}","roombook.jobs.enabled=false"})
class RecommendationBenchmarkTest {
    private static final LocalDate FIRST = LocalDate.of(2030,6,4);
    private static final int WARMUP = 30, RUNS = 200, PEOPLE = 120;
    @Autowired DataSource source;

    private static class Counter extends Handler {
        int selects;
        final Thread thread = Thread.currentThread();
        public void publish(LogRecord record) {
            if (Thread.currentThread()==thread && record.getMessage().startsWith("SELECT")) selects++;
        }
        public void flush() {}
        public void close() {}
    }

    private static void seed(BookingStore db) throws SQLException {
        db.transaction(c -> {
            Database.update(c,"INSERT INTO accounts(username,salt,verifier,is_admin) VALUES ('rec-benchmark','-','-',0)");
            for (int i=0;i<12;i++) {
                int room=4000+i;
                Database.update(c,"INSERT INTO rooms(id,label,capacity,equipment) VALUES (?,?,?,'projector')",
                        room,"Bench "+i,PEOPLE+(i%3)*10);
                for (int offset=1;offset<=2;offset++) {
                    var date=java.sql.Date.valueOf(FIRST.plusDays(offset));
                    String id="bench-"+room+"-"+offset;
                    int start=offset==1 ? 810 : 540;
                    int end=offset==1 ? 870 : 1080;
                    // Fully occupied days are split into bookings within the four-hour limit.
                    for(int begin=start;begin<end;begin+=240) {
                        int finish=Math.min(begin+240,end);
                        String booking=id+"-"+begin;
                        Database.update(c,"INSERT INTO bookings(id,room,booked_day,first_min,last_min,holder,owner_name) VALUES (?,?,?,?,?,'bench','rec-benchmark')",
                                booking,room,date,begin,finish);
                        for(int minute=begin;minute<finish;minute+=30)
                            Database.update(c,"INSERT INTO slots(room,booked_day,minute_of_day,booking) VALUES (?,?,?,?)",room,date,minute,booking);
                    }
                }
            }
            return null;
        });
    }

    @Test void measureOfferWithoutModel() throws Exception {
        var db=new BookingStore(source,Clock.fixed(FIRST.minusDays(1).atStartOfDay(BookingStore.ZONE).toInstant(),BookingStore.ZONE));
        seed(db);
        var assistant=new BookingAssistant(db,null);
        var user=new Accounts.User("rec-benchmark",false);
        Logger log=Logger.getLogger("rooms.sql");
        Level original=log.getLevel();
        var counter=new Counter();
        log.addHandler(counter);
        log.setLevel(Level.FINE);
        try {
            for(int scenario=0;scenario<3;scenario++) {
                var criteria=new Criteria(FIRST.plusDays(scenario).toString(),"14:00",60,PEOPLE,List.of("projector"),240,240);
                long[] nanos=new long[RUNS];
                int count=-1;
                for(int i=-WARMUP;i<RUNS;i++) {
                    counter.selects=0;
                    long started=System.nanoTime();
                    var offer=assistant.offer(user,criteria,List.of(),false);
                    long elapsed=System.nanoTime()-started;
                    if(i>=0) nanos[i]=elapsed;
                    if(count==-1) count=counter.selects;
                    assertThat(counter.selects).isEqualTo(count);
                    verify(scenario,offer);
                }
                Arrays.sort(nanos);
                assertThat(count).isEqualTo(scenario==0 ? 1 : 2);
                System.out.printf(Locale.ROOT,"REC_BENCH scenario=%s selects=%d samples=%d p95_ms=%.3f%n",
                        List.of("exact","half-hour","full").get(scenario),count,RUNS,nanos[(int)Math.ceil(.95*RUNS)-1]/1e6);
            }
        } finally {
            log.removeHandler(counter);
            log.setLevel(original);
            db.transaction(c -> {
                Database.update(c,"DELETE FROM slots WHERE booking IN (SELECT id FROM bookings WHERE owner_name='rec-benchmark')");
                Database.update(c,"DELETE FROM bookings WHERE owner_name='rec-benchmark'");
                for (int i=0;i<12;i++)
                    Database.update(c,"DELETE FROM rooms WHERE id=? AND label=?",4000+i,"Bench "+i);
                Database.update(c,"DELETE FROM accounts WHERE username='rec-benchmark'");
                return null;
            });
        }
    }

    private static void verify(int scenario, BookingAssistant.Reply offer) {
        if(scenario==0) {
            assertThat(offer.state()).isEqualTo("CHOICES");
            assertThat(offer.rooms()).extracting(BookingAssistant.Room::id)
                    .containsExactly(4000,4003,4006,4009,4001,4004,4007,4010,4002,4005,4008,4011);
            assertThat(offer.alternatives()).isEmpty();
        } else if(scenario==1) {
            assertThat(offer.rooms()).isEmpty();
            assertThat(offer.state()).isEqualTo("ALTERNATIVES");
            assertThat(offer.alternatives()).extracting(a -> a.room().id()).containsExactly(4000,4003,4006);
            assertThat(offer.alternatives()).allSatisfy(a -> {
                assertThat(a.start()).isEqualTo("14:30");
                assertThat(a.end()).isEqualTo("15:30");
                assertThat(a.shiftMinutes()).isEqualTo(30);
            });
        } else {
            assertThat(offer.state()).isEqualTo("EMPTY");
            assertThat(offer.rooms()).isEmpty();
            assertThat(offer.alternatives()).isEmpty();
        }
    }
}
