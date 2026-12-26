package com.tianmu.agent.harness;

import com.tianmu.agent.core.AgentTypes.*;
import com.tianmu.agent.runtime.*;
import com.tianmu.agent.runtime.control.LoopPolicy;
import java.io.*;
import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;

/** Opt-in E7 driver. Each line on stdin is "round concurrency delayMicros samples". */
public final class HarnessCostProbe {
    private static final com.sun.management.ThreadMXBean THREADS =
            (com.sun.management.ThreadMXBean)ManagementFactory.getThreadMXBean();
    private static final com.sun.management.OperatingSystemMXBean OS =
            (com.sun.management.OperatingSystemMXBean)ManagementFactory.getOperatingSystemMXBean();
    private static final AccessScope OWNER=new AccessScope("demo","alice",Set.of(1001L));
    private static final com.tianmu.agent.config.ExecutionPolicyFactory POLICIES=new PolicySnapshotContractTest().factory(true);
    private record Sample(long elapsed,long queue,String result){}
    private static long bytes(){
        long total=0;
        for(long value:THREADS.getThreadAllocatedBytes(THREADS.getAllThreadIds()))if(value>0)total+=value;
        return total;
    }
    private static long quantile(long[] sorted,double p){
        return sorted.length==0?-1:sorted[(int)Math.ceil(sorted.length*p)-1]/1000;
    }
    private static void delay(int us){if(us>0)LockSupport.parkNanos(us*1000L);}
    private static void measure(String label,int concurrency,int delay,int count) throws Exception {
        var executor=new ThreadPoolExecutor(2,4,60,TimeUnit.SECONDS,new ArrayBlockingQueue<>(32));
        try(var f=new LoopControlTest.Fixture(LoopPolicy.defaults(),(q,s)->{
            delay(delay);
            return new MetricData(q.videoId(),q.date(),q.metric(),128,"v1","fixture",Instant.now(),"Asia/Shanghai",true,true);
        })){
            var model=new com.tianmu.agent.model.ModelPort(){
                public Decision decide(ModelContext c){
                    delay(delay);
                    if(c.observations().isEmpty())return LoopControlTest.query();
                    return Decision.answer("128",List.of(c.observations().get(0).evidenceId()));
                }
            };
            var runtime=com.tianmu.agent.application.AgentRuntimeFactory.create(model,f.tools,f.harness);
            var results=new ExecutorCompletionService<Sample>(executor);
            for(int n:new int[]{100,count}){
                var samples=new ArrayList<Sample>(n);
                long allocated=bytes(),cpu=OS.getProcessCpuTime(),began=System.nanoTime();
                int sent=0,active=0;
                while(samples.size()<n){
                    while(sent<n && active<concurrency){
                        long submit=System.nanoTime();
                        sent++;
                        try {
                            results.submit(()->{
                                long start=System.nanoTime();
                                var r=new RunState(OWNER,"查询视频1001昨天的弹幕数");
                                try {
                                    r.initializePolicy(POLICIES.capture(r.createdAt,null,r.sessionId));
                                    r.execution().activateSkill("video-metrics");
                                    runtime.execute(r);
                                    var end=r.snapshot();
                                    if(end.status()==Status.SUCCEEDED && (end.modelCalls()!=2 || end.answer()==null ||
                                            !end.answer().text().contains("128") || r.execution().observations().size()!=1))
                                        throw new AssertionError("Unexpected result "+end);
                                    return new Sample(System.nanoTime()-submit,start-submit,
                                            end.status()==Status.SUCCEEDED?"ok":String.valueOf(end.errorCode()));
                                } finally {f.harness.forget(r.id);}
                            });
                            active++;
                        } catch(RejectedExecutionException rejected){
                            samples.add(new Sample(System.nanoTime()-submit,0,"rejected"));
                        }
                    }
                    if(active>0){samples.add(results.take().get());active--;}
                }
                long wall=System.nanoTime()-began,process=OS.getProcessCpuTime()-cpu,memory=bytes()-allocated;
                var ok=samples.stream().filter(x->x.result.equals("ok")).toList();
                var times=ok.stream().mapToLong(Sample::elapsed).sorted().toArray();
                var queues=ok.stream().mapToLong(Sample::queue).sorted().toArray();
                var errors=new TreeMap<String,Integer>();
                for(var x:samples)if(!x.result.equals("ok"))errors.merge(x.result,1,Integer::sum);
                if(n==count || ok.isEmpty())System.out.printf(Locale.ROOT,
                        "E7,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%s%n",
                        label,concurrency,delay,n,ok.size(),wall,process,memory,quantile(times,.5),quantile(times,.95),
                        quantile(times,.99),quantile(queues,.5),quantile(queues,.95),quantile(queues,.99),errors.toString().replace(',','|'));
                if(!errors.isEmpty() && concurrency<=32)throw new AssertionError(errors);
            }
        }finally{executor.shutdownNow();}
    }

    public static void main(String[] args) throws Exception {
        var fixed=POLICIES.capture(Instant.parse("2026-01-05T00:00:00Z"),null,new UUID(0,1));
        System.out.println("READY "+fixed.contentHash()+" "+fixed.business().resources().size()+" "+fixed.foreground());
        var input=new BufferedReader(new InputStreamReader(System.in));
        for(String line;(line=input.readLine())!=null;){
            var f=line.split(" ");
            measure(f[0],Integer.parseInt(f[1]),Integer.parseInt(f[2]),Integer.parseInt(f[3]));
            System.out.println("FINISHED");
        }
    }
}
