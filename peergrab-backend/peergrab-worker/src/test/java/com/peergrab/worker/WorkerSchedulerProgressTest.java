package com.peergrab.worker;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkerSchedulerProgressTest {
    @Test void stalledPaymentLaneIsUnhealthyWhileOtherLanesKeepTicking() throws Exception {
        Map<String,ThreadPoolTaskScheduler> schedulers=new LinkedHashMap<>();
        for(String name:List.of("fastTaskScheduler","paymentScheduler","mqConsumerScheduler","observabilityScheduler")) {
            var scheduler=new ThreadPoolTaskScheduler();scheduler.setPoolSize(1);scheduler.initialize();
            schedulers.put(name,scheduler);
        }
        var release=new CountDownLatch(1);
        try {
            var environment=new MockEnvironment()
                    .withProperty("peergrab.worker.roles.delivery","false")
                    .withProperty("peergrab.worker.roles.maintenance","false")
                    .withProperty("peergrab.worker.health.paymentScheduler-max-age-seconds","6");
            var metrics=new SimpleMeterRegistry();
            var health=new WorkerSchedulerHealthIndicator(schedulers,environment,metrics);
            var started=new CountDownLatch(1);
            schedulers.get("paymentScheduler").execute(()->{
                started.countDown();
                try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}
            });
            assertTrue(started.await(1,TimeUnit.SECONDS));
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(9);
            while(health.health().getStatus().equals(Status.UP) && System.nanoTime()<until)Thread.sleep(100);
            assertEquals(Status.DOWN,health.health().getStatus());
            assertTrue(metrics.get("peergrab.worker.scheduler.heartbeat.age.seconds")
                    .tag("scheduler","fastTaskScheduler").gauge().value()<5);
        } finally { release.countDown();schedulers.values().forEach(ThreadPoolTaskScheduler::shutdown); }
    }
}
