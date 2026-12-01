import java.io.PrintWriter;
import javax.management.*;
import javax.management.remote.*;

/** Sample Hikari's number of waiting borrowers on both local JVMs during a load test. */
class PoolSample {
    public static void main(String[] args) throws Exception {
        MBeanServerConnection[] servers = new MBeanServerConnection[2];
        ObjectName pool = new ObjectName("com.zaxxer.hikari:type=Pool (HikariPool-1)");
        for (int i=0; i<servers.length; i++) {
            JMXServiceURL url=new JMXServiceURL("service:jmx:rmi:///jndi/rmi://127.0.0.1:"+(9101+i)+"/jmxrmi");
            servers[i]=JMXConnectorFactory.connect(url).getMBeanServerConnection();
        }
        try (PrintWriter out=new PrintWriter("/qa/pool.csv")) {
            while (true) {
                long time=System.currentTimeMillis();
                Object a=servers[0].getAttribute(pool,"ThreadsAwaitingConnection");
                Object b=servers[1].getAttribute(pool,"ThreadsAwaitingConnection");
                out.println(time+","+a+","+b);
                out.flush();
                Thread.sleep(20);
            }
        }
    }
}
