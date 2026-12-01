package rooms;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

final class Delivery implements Runnable {
    private final BookingStore db;
    private static final String DUE = "state IN ('QUEUED','SENDING') AND (delivery_due IS NULL OR delivery_due<=CURRENT_TIMESTAMP)";
    private static final int LEASE_SECONDS = 60;
    Delivery(BookingStore db) { this.db=db; }
    public void run() {
        try {
            for(String[] candidate:db.query("SELECT id FROM notices WHERE "+DUE+" ORDER BY created,id FETCH FIRST 20 ROWS ONLY"))
                deliver(candidate[0]);
        } catch(SQLException e) { System.err.println("Email worker database error "+e.getSQLState()); }
    }

    private void deliver(String id) throws SQLException {
        String claim=UUID.randomUUID().toString();
        List<String[]> claimed=db.transaction(c -> {
            int changed=Database.update(c,"UPDATE notices SET state='SENDING',claim_token=?,delivery_due="+
                    afterSeconds(LEASE_SECONDS)+" WHERE id=? AND "+DUE,claim,id);
            if(changed==0) return java.util.Collections.emptyList();
            return Database.rows(c,"SELECT n.id,a.email,n.kind,n.body,n.attempts FROM notices n "+
                    "LEFT JOIN accounts a ON a.username=n.recipient WHERE n.id=?",id);
        });
        if(claimed.isEmpty()) return;
        String[] row=claimed.get(0);
        int attempts=Integer.parseInt(row[4])+1;
        String state="INBOX_ONLY";
        if(row[1]!=null) {
            try { send(row); state="SENT"; }
            catch(InterruptedException e) { Thread.currentThread().interrupt(); return; }
            catch(IOException e) { state=attempts>=4?"DEAD":"QUEUED"; }
        }
        // A reclaimed lease gets a new token. Its predecessor cannot acknowledge it.
        String due="QUEUED".equals(state)?afterSeconds(30 << (attempts-1)):"NULL";
        try(Connection c=db.open()) {
            Database.update(c,"UPDATE notices SET state=?,attempts=?,claim_token=NULL,delivery_due="+due+
                    " WHERE id=? AND state='SENDING' AND claim_token=?",state,attempts,id,claim);
        }
    }

    private static String afterSeconds(int seconds) {
        return "{fn TIMESTAMPADD(SQL_TSI_SECOND,"+seconds+",CURRENT_TIMESTAMP)}";
    }
    private void send(String[] row) throws IOException,InterruptedException {
        String python=System.getenv().getOrDefault("ROOMBOOK_PYTHON","python");
        ProcessBuilder builder=new ProcessBuilder(python,"mail_delivery.py");
        Process process=builder.start();
        try {
            try(Writer writer=new OutputStreamWriter(process.getOutputStream(),StandardCharsets.UTF_8)) {
                writer.write("{\"id\":"+Server.q(row[0])+",\"to\":"+Server.q(row[1])+",\"subject\":"+Server.q(row[2])+",\"body\":"+Server.q(row[3])+"}");
            }
            if(!process.waitFor(15,TimeUnit.SECONDS) || process.exitValue()!=0) throw new IOException("Delivery failed");
        } finally { process.destroyForcibly(); }
    }
}
