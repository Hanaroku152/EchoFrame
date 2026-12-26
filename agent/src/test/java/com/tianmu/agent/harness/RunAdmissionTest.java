package com.tianmu.agent.harness;

import com.tianmu.agent.adapters.storage.MemoryRunRepository;
import com.tianmu.agent.core.AgentException;
import com.tianmu.agent.core.AgentTypes.AccessScope;
import com.tianmu.agent.runtime.*;
import com.tianmu.agent.runtime.store.RunRepository;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class RunAdmissionTest {
    @Test void expiredOperationCannotConsumeAStillActiveRunWindow() {
        var repository=new MemoryRunRepository();
        var owner=new AccessScope("demo","alice",Set.of(1001L));
        var run=repository.create("expiry",owner,null,null,null).run();
        run.start();
        var op=new com.tianmu.agent.core.PendingOperation(UUID.randomUUID(),"feedback-analysis",run.createdAt);
        var call=new com.tianmu.agent.core.AgentTypes.ToolCall("analyze_feedback",Map.of());
        run.execution().observe(call,new com.tianmu.agent.core.AgentTypes.ToolResult(call.name(),Map.of(),null,null,op));
        run.waitFor(op);
        var executor=new ThreadPoolTaskExecutor(){
            @Override public void execute(Runnable work){work.run();}
        };
        executor.initialize();
        try {
            var runs=new RunService(null,null,repository,executor);
            runs.resumeOperation(run,op,new com.tianmu.agent.core.AgentTypes.ToolResult(call.name(),Map.of(),null));
            assertEquals("DEADLINE_EXCEEDED",run.snapshot().errorCode());
            assertEquals(op,run.execution().observations().get(0).pending());
        } finally {executor.shutdown();}
    }

    @Test void memoryCapacity() throws Exception {
        exercise(new MemoryRunRepository(),new AccessScope("demo","alice",Set.of(1001L)));
    }

    private static String submit(RunService runs, AccessScope owner, String message, String key) {
        try { return runs.create(message,owner,null,key,null).id.toString(); }
        catch (AgentException failure) { return failure.code(); }
    }

    static void exercise(RunRepository repository,AccessScope owner) throws Exception {
        var submissions = new AtomicInteger();
        var queue = new ThreadPoolTaskExecutor() {
            @Override public void execute(Runnable task) { submissions.incrementAndGet(); }
        };
        queue.initialize();
        var pool = Executors.newFixedThreadPool(20);
        var runs = new RunService(null,mock(RuntimeHarness.class),repository,queue);
        var records = new ArrayList<RunState>();
        try {
            var gate = new CountDownLatch(1);
            var futures = new ArrayList<Future<String>>();
            for (int i=0;i<20;i++) futures.add(pool.submit(()->{gate.await();return submit(runs,owner,"first","shared");}));
            gate.countDown();
            var ids = new HashSet<String>();
            for (var future:futures) ids.add(future.get(20,TimeUnit.SECONDS));
            assertEquals(1,ids.size());
            assertEquals(1,submissions.get());
            String id=ids.iterator().next();
            records.add(runs.owned(UUID.fromString(id),owner));
            for(int i=1;i<199;i++) records.add(runs.create("filler",owner));
            assertEquals(id,submit(runs,owner,"first","shared"));
            assertEquals("IDEMPOTENCY_CONFLICT",submit(runs,owner,"other","shared"));
            records.add(runs.create("last",owner));
            var requests = new ArrayList<Callable<String>>();
            for(int i=0;i<20;i++) {
                requests.add(()->submit(runs,owner,"first","shared"));
                requests.add(()->submit(runs,owner,"other","shared"));
                requests.add(()->submit(runs,owner,"new","new"));
            }
            var results=pool.invokeAll(requests);
            int hits=0,conflicts=0,rejections=0;
            for(int i=0;i<results.size();i++){
                String value=results.get(i).get();
                if(i%3==0 && value.equals(id))hits++;
                if(i%3==1 && value.equals("IDEMPOTENCY_CONFLICT"))conflicts++;
                if(i%3==2 && value.equals("CAPACITY_EXCEEDED"))rejections++;
            }
            var reduced=new AccessScope(owner.tenantId(),owner.userId(),Set.of(1002L));
            String revoked=submit(runs,reduced,"first","shared");
            String noKey=submit(runs,owner,"new",null);
            records.forEach(RunState::cancel);
            boolean retained=id.equals(submit(runs,owner,"first","shared"));
            System.out.printf("E2,%s,%d,%d,%d,%s,%s,%s,%d%n",repository.getClass().getSimpleName(),
                    hits,conflicts,rejections,revoked,noKey,retained,submissions.get());
            assertEquals(List.of(20,20,20,"FORBIDDEN","CAPACITY_EXCEEDED",true,200),
                    List.of(hits,conflicts,rejections,revoked,noKey,retained,submissions.get()));
        } finally {
            pool.shutdownNow();
            queue.shutdown();
        }
    }
}
