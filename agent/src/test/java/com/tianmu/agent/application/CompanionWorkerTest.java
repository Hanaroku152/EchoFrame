package com.tianmu.agent.application;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CompanionWorkerTest {
    @Test void shutdownCancelsBothPollsWithoutWaitingForBlockedWork() throws Exception {
        var service = mock(CompanionCheckService.class);
        var started = new CountDownLatch(2);
        var stopped = new CountDownLatch(2);
        org.mockito.stubbing.Answer<Void> block = call -> {
            com.tianmu.agent.runtime.control.CancellationToken token = call.getArgument(0);
            started.countDown();
            try {
                stopped.await(5,TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                if (token.cancelled()) stopped.countDown();
            }
            return null;
        };
        doAnswer(block).when(service).poll(any());
        doAnswer(block).when(service).pollFollowups(any());
        var worker = new CompanionWorker(service);
        try {
            worker.start();
            assertTrue(started.await(5,TimeUnit.SECONDS));
        } finally {
            worker.close();
        }
        assertTrue(stopped.await(5,TimeUnit.SECONDS));
    }

    @Test void stalledCheckCannotStarveFollowups() throws Exception {
        var service = mock(CompanionCheckService.class);
        var checking = new CountDownLatch(1);
        var reviewed = new CountDownLatch(1);
        doAnswer(call -> {
            checking.countDown();
            reviewed.await();
            throw new IllegalStateException();
        }).when(service).poll(any());
        doAnswer(call -> {
            checking.await();
            reviewed.countDown();
            return null;
        }).when(service).pollFollowups(any());
        var worker = new CompanionWorker(service);
        try {
            worker.start();
            assertTrue(reviewed.await(5,TimeUnit.SECONDS));
        } finally {
            worker.close();
        }
    }
}
