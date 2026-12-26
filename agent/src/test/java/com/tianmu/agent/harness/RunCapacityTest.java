package com.tianmu.agent.harness;

import com.tianmu.agent.config.ExecutionConfiguration;
import com.tianmu.agent.core.AgentException;
import com.tianmu.agent.core.AgentTypes.*;
import com.tianmu.agent.runtime.RunState;
import com.tianmu.agent.runtime.control.*;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class RunCapacityTest {
    @Test void cancellationDoesNotRecycleBlockedWorkers() throws Exception {
        var timer=new ThreadPoolTaskScheduler();
        timer.initialize();
        var workers=ExecutionConfiguration.standalone("blocked",2,2,0);
        var control=new LoopControl(LoopPolicy.defaults(),timer,workers,workers,workers,workers,false);
        var callers=Executors.newFixedThreadPool(2);
        var release=new CountDownLatch(1);
        var owner=new AccessScope("demo","alice",Set.of(1001L));
        var active=new AtomicInteger();
        var peak=new AtomicInteger();
        try {
            for(int phase=0;phase<2;phase++){
                var entered=new CountDownLatch(2);
                var wait=phase==0?release:new CountDownLatch(1);
                var tasks=new ArrayList<Future<String>>();
                var runs=List.of(new RunState(owner,"a"),new RunState(owner,"b"));
                try {
                    for(var run:runs) tasks.add(callers.submit(()->{
                        try {
                            return control.toolCall(run,false,Duration.ofSeconds(10),work->work,c->{
                                peak.accumulateAndGet(active.incrementAndGet(),Math::max);
                                entered.countDown();
                                try {
                                    while(wait.getCount()>0)try {wait.await();} catch(InterruptedException ignored) {}
                                    return "complete";
                                } finally {active.decrementAndGet();}
                            });
                        } catch(AgentException e){return e.code();}
                    }));
                    assertTrue(entered.await(5,TimeUnit.SECONDS));
                    if(phase==0){
                        runs.forEach(RunState::cancel);
                        for(var task:tasks)assertEquals("CANCELLED",task.get(3,TimeUnit.SECONDS));
                        int rejected=0;
                        for(int i=0;i<100;i++){
                            var error=assertThrows(AgentException.class,()->control.toolCall(new RunState(owner,"probe"),false,
                                    Duration.ofSeconds(1),work->work,c->fail("third worker")));
                            if(error.code().equals("CALL_CAPACITY_EXCEEDED"))rejected++;
                        }
                        System.out.printf("E5,capacity,%d,%d,%d%n",active.get(),peak.get(),rejected);
                        assertEquals(100,rejected);
                        assertEquals(2,active.get());
                    }
                } finally {wait.countDown();}
                if(phase==1)for(var task:tasks)assertEquals("complete",task.get(3,TimeUnit.SECONDS));
                long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
                while(workers.getActiveCount()!=0 && System.nanoTime()<until)Thread.sleep(5);
                assertEquals(0,workers.getActiveCount());
            }
            assertEquals(2,peak.get());
        } finally {
            release.countDown();
            callers.shutdownNow();
            workers.shutdown();
            timer.shutdown();
        }
    }

    @Test void finalizerCanUseTheLastCallButNeverAnExtraCall(){
        for(int limit:List.of(1,2)){
            var policy=new LoopPolicy(1,Duration.ofSeconds(20),Duration.ofSeconds(3),Duration.ofSeconds(3),
                    Duration.ofSeconds(2),3,true,limit);
            try(var f=new LoopControlTest.Fixture(policy)){
                var run=f.run();
                var dispatched=new AtomicInteger();
                f.execute(run,c->{
                    dispatched.incrementAndGet();
                    if(!c.finalizing())return LoopControlTest.query();
                    return Decision.answer("128",List.of(run.execution().evidence().snapshot().keySet().iterator().next()));
                });
                System.out.printf("E5,final,%d,%d,%s,%s%n",limit,dispatched.get(),run.snapshot().status(),run.snapshot().errorCode());
                assertEquals(limit,dispatched.get());
                if(limit==1)assertEquals("MODEL_CALL_BUDGET_EXCEEDED",run.snapshot().errorCode());
                else assertEquals(Status.SUCCEEDED,run.snapshot().status());
            }
        }
    }
}
