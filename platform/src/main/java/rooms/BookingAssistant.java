package rooms;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import rooms.BookingLanguageModel.Criteria;

@Service
final class BookingAssistant {
    record Room(int id, String name, int capacity, String equipment) {}
    record Alternative(Room room, String start, String end, int shiftMinutes) {}
    record Reply(String state, String draftId, Criteria criteria, String message, List<Room> rooms,
                 List<Alternative> alternatives, String bookingId) {}
    record Draft(List<String> dialogue, Reply offer) {
        String lastRequest() {
            for (int i=dialogue.size()-1;i>=0;i--) {
                String turn=dialogue.get(i);
                if (turn.startsWith("员工：")) return turn.substring("员工：".length());
            }
            return offer.message();
        }
    }
    record DraftSummary(String draftId,String lastRequest,Criteria criteria,long expiresAt) {}
    private static final ObjectMapper JSON=new ObjectMapper();
    private final BookingStore store;
    private final BookingLanguageModel model;

    BookingAssistant(BookingStore store, BookingLanguageModel model) {
        this.store=store;
        this.model=model;
    }

    @Scheduled(fixedDelay=60000)
    void discardExpired() throws SQLException {
        try(var c=store.open()) {
            Database.update(c,"DELETE FROM assistant_drafts WHERE expires_at<=?",store.clock.millis());
        }
    }

    private Problem unavailable() {
        return new Problem(404,"DRAFT_NOT_FOUND","预约草稿已失效，请重新描述需求");
    }

    private Draft find(Connection c,Accounts.User user,String id) throws SQLException {
        var rows=Database.rows(c,"SELECT confirmed,payload FROM assistant_drafts WHERE draft_id=? AND owner_name=? AND expires_at>?",
                id,user.name,store.clock.millis());
        if(rows.isEmpty()) throw unavailable();
        if("1".equals(rows.get(0)[0])) throw new Problem(409,"ALREADY_BOOKED","该预约已经确认");
        return decode(rows.get(0)[1]);
    }

    private Draft decode(String payload) throws SQLException {
        try { return JSON.readValue(payload,Draft.class); }
        catch(JsonProcessingException e) { throw new SQLException("Cannot read assistant draft",e); }
    }

    Draft load(Accounts.User user,String id) throws SQLException {
        if(id==null || id.length()!=36) throw unavailable();
        try(var c=store.open()) { return find(c,user,id); }
    }

    List<DraftSummary> recent(Accounts.User user) throws SQLException {
        var rows=store.query("SELECT expires_at,payload FROM assistant_drafts WHERE owner_name=? AND confirmed=0 AND expires_at>? "+
                "ORDER BY expires_at DESC,draft_id DESC FETCH FIRST 10 ROWS ONLY",user.name,store.clock.millis());
        List<DraftSummary> result=new ArrayList<>();
        for(String[] row:rows) {
            Draft draft=decode(row[1]);
            result.add(new DraftSummary(draft.offer().draftId(),draft.lastRequest(),draft.offer().criteria(),Long.parseLong(row[0])));
        }
        return result;
    }

    Reply chat(Accounts.User user,String id,String message) throws SQLException {
        if(message==null || message.isBlank() || message.length()>1000) throw new Problem(400,"请输入 1–1000 字的预约需求");
        Draft previous=id==null ? null : load(user,id);
        List<String> context=previous==null ? List.of() : previous.dialogue;
        Criteria c=model.extract(LocalDateTime.now(store.clock),previous==null ? null : previous.offer.criteria(),context,message);
        List<String> dialogue=new ArrayList<>(context.subList(Math.max(0,context.size()-6),context.size()));
        dialogue.add("员工："+message);
        return offer(user,c,dialogue,false,id);
    }

    private BookingStore.Window window(Criteria c,String start) {
        LocalTime time=LocalTime.parse(start);
        int first=time.getHour()*60+time.getMinute();
        return new BookingStore.Window(LocalDate.parse(c.date()),first,first+c.durationMinutes());
    }

    private static int allowance(Integer minutes) {
        if(minutes==null) return 0;
        if(minutes<0 || minutes>1440) throw new Problem(400,"可调整的时间范围须在当天 0 至 1440 分钟以内");
        return minutes;
    }

    private List<Room> rooms(BookingStore.Window slot,Criteria c,String needs) throws SQLException {
        List<Room> result=new ArrayList<>();
        var startsAt=slot.date.toLocalDate().atStartOfDay().plusMinutes(slot.start);
        boolean approvalClosed=!LocalDateTime.now(store.clock).isBefore(startsAt);
        try(var connection=store.open()) {
            for(String[] r:RoomCatalog.search(connection,slot,c.people(),needs,null,true,approvalClosed))
                result.add(new Room(Integer.parseInt(r[0]),r[1],Integer.parseInt(r[2]),r[3]));
        }
        return result;
    }

    private List<Alternative> alternatives(BookingStore.Window preferred,Criteria c,String needs) throws SQLException {
        int earlier=allowance(c.earlierMinutes()), later=allowance(c.laterMinutes());
        List<Alternative> result=new ArrayList<>();
        Collection<RoomDayAvailability> dayRooms=null;
        for(int distance=30;distance<=Math.max(earlier,later) && result.size()<3;distance+=30) {
            List<Alternative> atDistance=new ArrayList<>();
            for(int shift:new int[]{-distance,distance}) {
                int start=preferred.start+shift, end=preferred.end+shift;
                if(shift < -earlier || shift > later || start<0 || end>1440) continue;
                var slot=new BookingStore.Window(preferred.date.toLocalDate(),start,end);
                try { store.validateBooking(slot); } catch(Problem outside) { continue; }
                if(dayRooms==null) {
                    dayRooms=RoomDayAvailability.load(store,preferred,earlier,later,c.people(),needs);
                    if(dayRooms.isEmpty()) return List.of();
                }
                var startsAt=slot.date.toLocalDate().atStartOfDay().plusMinutes(start);
                boolean approvalClosed=!LocalDateTime.now(store.clock).isBefore(startsAt);
                String startText=Server.time(""+start), endText=Server.time(""+end);
                for(var candidate:dayRooms) {
                    if(candidate.fits(start,end,approvalClosed))
                        atDistance.add(new Alternative(candidate.room(),startText,endText,shift));
                }
            }
            atDistance.sort(Comparator.comparingInt((Alternative a)->a.room().capacity())
                    .thenComparing(Alternative::start).thenComparingInt(a->a.room().id()));
            result.addAll(atDistance.subList(0,Math.min(3-result.size(),atDistance.size())));
        }
        return List.copyOf(result);
    }

    Reply offer(Accounts.User user,Criteria raw,List<String> dialogue,boolean conflict) throws SQLException {
        return offer(user,raw,dialogue,conflict,null);
    }

    private Reply offer(Accounts.User user,Criteria raw,List<String> dialogue,boolean conflict,String previousId) throws SQLException {
        List<String> missing=new ArrayList<>();
        LocalDate today=LocalDate.now(store.clock);
        try {
            if(raw.date()==null) missing.add("会议日期");
            else {
                LocalDate date=LocalDate.parse(raw.date());
                if(date.isBefore(today) || date.isAfter(today.plusDays(30))) throw new Problem(400,"请选择未来 30 天内的日期");
            }
            if(raw.start()==null) missing.add("几点开始");
            else if(!raw.start().matches("[0-2][0-9]:(00|30)")) throw new Problem(400,"开始时间须为整点或半点");
            else LocalTime.parse(raw.start());
        } catch(DateTimeParseException ex) { throw new Problem(400,"请提供有效的日期和时间"); }
        if(raw.durationMinutes()==null) missing.add("会议时长");
        else if(raw.durationMinutes()<30 || raw.durationMinutes()>240 || raw.durationMinutes()%30!=0)
            throw new Problem(400,"会议时长须为 30 至 240 分钟，以半小时为单位");
        if(raw.people()==null) missing.add("参会人数");
        else if(raw.people()<1) throw new Problem(400,"参会人数须大于零");
        String needs=BookingStore.equipment(raw.equipment()==null ? "" : String.join(",",raw.equipment()));
        allowance(raw.earlierMinutes());
        allowance(raw.laterMinutes());
        Criteria c=new Criteria(raw.date(),raw.start(),raw.durationMinutes(),raw.people(),
                needs.isEmpty()?List.of():List.of(needs.split(",")),raw.earlierMinutes(),raw.laterMinutes());
        List<Room> rooms=List.of();
        List<Alternative> alternatives=List.of();
        String state, prompt;
        if(missing.isEmpty()) {
            var w=window(c,c.start());
            try {
                store.validateBooking(w);
                rooms=rooms(w,c,needs);
            } catch(Problem expired) {
                if(!conflict || !"TIME_OUT_OF_RANGE".equals(expired.code)) throw expired;
            }
            if(!rooms.isEmpty()) {
                state="CHOICES";
                prompt="请选择会议室并确认预约。";
            } else {
                alternatives=alternatives(w,c,needs);
                if(!alternatives.isEmpty()) {
                    state="ALTERNATIVES";
                    prompt="原时段没有符合条件的空房，可以选择以下同一天的时段。";
                } else {
                    state="EMPTY";
                    prompt=c.earlierMinutes()==null && c.laterMinutes()==null
                            ? "原时段没有符合条件的空房。时间可以提前或推迟多少分钟？"
                            : "指定范围内没有符合条件的空房。可以重新指定日期或时间范围。";
                }
            }
            if(conflict) prompt="刚才选择的方案已不可用。"+prompt;
        } else {
            state="CLARIFY";
            prompt="请补充"+String.join("、",missing)+"。";
        }
        String id=UUID.randomUUID().toString();
        Reply reply=new Reply(state,id,c,prompt,List.copyOf(rooms),alternatives,null);
        var history=new ArrayList<>(dialogue);
        history.add("助手："+prompt);
        String payload;
        try { payload=JSON.writeValueAsString(new Draft(history,reply)); }
        catch(JsonProcessingException e) { throw new SQLException("Cannot persist assistant draft",e); }
        store.transaction(connection -> {
            // Model inference and availability queries finish before taking this lock.
            if(previousId!=null) {
                BookingStore.lockQuotaOwner(connection,user.name);
                if(Database.update(connection,"DELETE FROM assistant_drafts WHERE draft_id=? AND owner_name=? AND confirmed=0 AND expires_at>?",
                        previousId,user.name,store.clock.millis())!=1) {
                    find(connection,user,previousId); // Distinguish a confirmed draft from a stale one.
                    throw unavailable();
                }
            }
            Database.update(connection,"INSERT INTO assistant_drafts(draft_id,owner_name,expires_at,payload) VALUES (?,?,?,?)",
                    id,user.name,store.clock.instant().plusSeconds(600).toEpochMilli(),payload);
            return null;
        });
        return reply;
    }

    Reply confirm(Accounts.User user,String id,int room,String selectedStart) throws SQLException {
        if(id==null || id.length()!=36) throw new Problem(404,"DRAFT_NOT_FOUND","预约草稿已失效");
        try {
            return confirmOrReplay(user,id,room,selectedStart);
        } catch(Problem e) {
            if(!Set.of("SLOT_CONFLICT","ROOM_CHANGED","ROOM_DISABLED","ROOM_CLOSED","ROOM_MAINTENANCE",
                    "CAPACITY_EXCEEDED","CONFLICT","TIME_OUT_OF_RANGE","APPROVAL_CLOSED").contains(e.code)) throw e;
            Draft d=load(user,id);
            return offer(user,d.offer.criteria(),d.dialogue,true,id);
        }
    }

    private Reply confirmOrReplay(Accounts.User user,String id,int room,String selectedStart) throws SQLException {
        return store.transaction(connection -> {
            BookingStore.lockQuotaOwner(connection,user.name);
            var rows=Database.rows(connection,"SELECT room,preferred_start,chosen_start,booked_day,duration_min,attendees,equipment,booking_id "+
                    "FROM assistant_receipts WHERE draft_id=? AND owner_name=?",id,user.name);
            if(!rows.isEmpty()) {
                String[] r=rows.get(0);
                String start=selectedStart==null ? r[1] : selectedStart;
                if(room!=Integer.parseInt(r[0]) || !r[2].equals(start))
                    throw new Problem(409,"ALREADY_BOOKED","该草稿已经确认了其他预约方案");
                Criteria booked=new Criteria(r[3],start,Integer.parseInt(r[4]),Integer.parseInt(r[5]),
                        r[6].isEmpty()?List.of():List.of(r[6].split(",")),null,null);
                return receipt(id,booked,r[7]);
            }
            Draft d=find(connection,user,id);
            Criteria c=d.offer.criteria();
            String start=selectedStart==null ? c.start() : selectedStart;
            boolean exact=Objects.equals(start,c.start()) && d.offer.rooms().stream().anyMatch(r -> r.id()==room);
            boolean alternative=d.offer.alternatives().stream().anyMatch(a -> a.room().id()==room && a.start().equals(start));
            if(!exact && !alternative) throw new Problem(400,"请从本次结果中选择会议室和时段");
            if(Database.update(connection,"UPDATE assistant_drafts SET confirmed=1 WHERE draft_id=? AND owner_name=? AND expires_at>?",
                    id,user.name,store.clock.millis())!=1) throw unavailable();
            var window=window(c,start);
            String needs=String.join(",",c.equipment());
            String booking=store.createBookings(connection,user,room,window,needs,c.people(),1).get(0)[0];
            Database.update(connection,"INSERT INTO assistant_receipts(draft_id,owner_name,booking_id,room,booked_day,"+
                    "preferred_start,chosen_start,duration_min,attendees,equipment) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    id,user.name,booking,room,window.date,c.start(),start,c.durationMinutes(),c.people(),needs);
            return receipt(id,new Criteria(c.date(),start,c.durationMinutes(),c.people(),c.equipment(),null,null),booking);
        });
    }

    private Reply receipt(String id,Criteria c,String booking) {
        String end=Server.time(""+(Server.minute(c.start())+c.durationMinutes()));
        return new Reply("BOOKED",id,c,"已提交 "+c.date()+" "+c.start()+"–"+end+
                " 的预约，请在我的预约中查看状态。",List.of(),List.of(),booking);
    }
}
