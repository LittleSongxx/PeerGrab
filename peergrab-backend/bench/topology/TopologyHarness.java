import com.peergrab.PeerGrabApplication;
import com.peergrab.worker.WorkerApplication;
import com.peergrab.worker.ReconciliationJob;
import com.peergrab.core.service.trade.PublishErrandService;
import com.peergrab.core.model.errand.ErrandType;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import java.time.LocalDate;
import java.util.*;

/**
 * Test-only launcher: identical API/Worker Spring contexts, either in one JVM or two.
 * Not shipped in the application Jar. Synthetic allocation is explicitly separate
 * from real reconciliation SQL; results do not describe production capacity.
 */
public class TopologyHarness {
    private static volatile byte[][] allocationWindow = new byte[8][];
    public static void main(String[] args) throws Exception {
        String mode=args[0];
        if(mode.equals("api") || mode.equals("combined")) {
            var api=start(PeerGrabApplication.class, "peergrab-bootstrap",8080);
            var publish=api.getBean(PublishErrandService.class);
            for(int i=0;i<20;i++) publish.publish(new PublishErrandService.Command(
                    1,1001,ErrandType.DELIVERY,"topology-fixture-"+i,800,1,"topology-fixture-"+i,
                    null,null,null,null));
        }
        if(mode.equals("worker") || mode.equals("combined")) {
            var worker=start(WorkerApplication.class, "peergrab-worker",8082);
            if(Boolean.parseBoolean(System.getenv().getOrDefault("TOPOLOGY_LOAD","false"))) {
                worker.getBean("maintenanceTaskScheduler",ThreadPoolTaskScheduler.class).execute(()->{
                    long end=System.nanoTime()+java.util.concurrent.TimeUnit.MINUTES.toNanos(5);
                    int n=0;long lastRecon=0;
                    while(System.nanoTime()<end && !Thread.currentThread().isInterrupted()) {
                        allocationWindow[n++ % allocationWindow.length]=new byte[4*1024*1024];
                        long now=System.nanoTime();
                        if(now-lastRecon>java.util.concurrent.TimeUnit.SECONDS.toNanos(1)) {
                            worker.getBean(ReconciliationJob.class).run(LocalDate.now());lastRecon=now;
                        }
                        try{Thread.sleep(30);}catch(InterruptedException e){Thread.currentThread().interrupt();}
                    }
                });
            }
        }
    }
    private static ConfigurableApplicationContext start(Class<?> source,String module,int port) {
        List<String> arguments=new ArrayList<>(List.of(
                "--spring.config.location=file:/workspace/"+module+"/src/main/resources/application.yaml",
                "--server.port="+port,
                "--spring.flyway.enabled=false",
                "--peergrab.mq.enabled="+System.getenv().getOrDefault("TOPOLOGY_MQ","false"),
                "--peergrab.auth.demo.enabled=true",
                "--peergrab.auth.allow-header-identity=true",
                "--peergrab.auth.demo.password-1001=topology-publisher-only",
                "--peergrab.auth.demo.password-2001=topology-runner-one-only",
                "--peergrab.auth.demo.password-2002=topology-runner-two-only",
                "--peergrab.auth.demo.password-9001=topology-arbitrator-only",
                "--peergrab.auth.demo.password-9002=topology-admin-only",
                "--peergrab.files.storage-dir=/tmp/topology-files",
                "--logging.level.com.peergrab=WARN"));
        return new SpringApplication(source).run(arguments.toArray(String[]::new));
    }
}
