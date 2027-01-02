package com.tianmu.agent.application;

import com.tianmu.agent.interaction.*;
import com.tianmu.agent.core.*;
import com.tianmu.agent.core.AgentTypes.AccessScope;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CreatorPublicationTest {
    final AccessScope scope = new AccessScope("t","1",Set.of(1001L));
    CreatorDraft draft(String kind) { return new CreatorDraft(UUID.randomUUID(),"t","1","1001",kind,"DRAFT",List.of(new CreatorDraft.Item("123","原始草稿",kind.equals("COMMENT")?null:1000L))); }
    @Test void uncertainResponseFreezesPayloadAndRetryUsesStableIds() {
        var store = new MemoryCreatorDraftStore(); var port = mock(CreatorPublicationPort.class);
        var beans = new StaticListableBeanFactory(); beans.addBean("port",port);
        var service = new CreatorPublicationService(store,beans.getBeanProvider(CreatorPublicationPort.class));
        var draft = draft("COMMENT"); store.create(draft);
        var edited = List.of(new CreatorDraft.Item("123","作者编辑后的内容",null));
        assertThrows(AgentException.class,()->service.confirm(draft.runId(),"1002",0L,edited,scope));
        assertThrows(AgentException.class,()->service.confirm(draft.runId(),"1001",1L,edited,scope));
        when(port.published(any(),eq(scope))).thenReturn(false,true);
        doThrow(new AgentException("BUSINESS_TIMEOUT","timeout")).doNothing().when(port).publish(any(),any());
        assertThrows(AgentException.class,()->service.confirm(draft.runId(),draft.videoId(),draft.version(),edited,scope));
        assertEquals("PUBLISHING",store.get(draft.runId()).state());
        assertEquals(edited,store.get(draft.runId()).items());
        assertEquals("PUBLISHING",service.confirm(draft.runId(),draft.videoId(),draft.version(),edited,scope).state());
        assertThrows(AgentException.class,()->service.confirm(draft.runId(),draft.videoId(),draft.version(),draft.items(),scope));
        assertEquals("PUBLISHED",service.confirm(draft.runId(),draft.videoId(),draft.version(),edited,scope).state());
        assertEquals("PUBLISHED",service.confirm(draft.runId(),draft.videoId(),draft.version(),edited,scope).state());
        verify(port,times(1)).publish(any(),eq(scope));
    }
    @Test void foreignIdsForeignOwnersEmptyDuplicateAndInvalidTimesCannotPublish() {
        var store = new MemoryCreatorDraftStore(); var beans = new StaticListableBeanFactory();
        var service = new CreatorPublicationService(store,beans.getBeanProvider(CreatorPublicationPort.class));
        var draft = draft("DANMAKU"); store.create(draft);
        assertThrows(AgentException.class,()->service.confirm(draft.runId(),draft.videoId(),draft.version(),List.of(),scope));
        assertThrows(AgentException.class,()->service.confirm(draft.runId(),draft.videoId(),draft.version(),List.of(new CreatorDraft.Item("999","替换ID",1000L)),scope));
        assertThrows(AgentException.class,()->service.owned(draft.runId(),new AccessScope("t","2",Set.of(1001L))));
        assertThrows(AgentException.class,()->service.owned(draft.runId(),new AccessScope("t","1",Set.of(1002L))));
        assertThrows(AgentException.class,()->CreatorDraft.validate("DANMAKU",List.of(new CreatorDraft.Item("1","test",-1L))));
        assertThrows(AgentException.class,()->CreatorDraft.validate("COMMENT",List.of(new CreatorDraft.Item("1","同文",null),new CreatorDraft.Item("2","同 文",null))));
        assertThrows(AgentException.class,()->CreatorDraft.validate("COMMENT",List.of(new CreatorDraft.Item("1","test",1000L))));
        assertEquals("DRAFT",store.get(draft.runId()).state());
    }
    @Test void overlappingConfirmationsHaveOneWriter() throws Exception {
        var store = new MemoryCreatorDraftStore();
        var port = mock(CreatorPublicationPort.class);
        var beans = new StaticListableBeanFactory();
        beans.addBean("port",port);
        var service = new CreatorPublicationService(store,beans.getBeanProvider(CreatorPublicationPort.class));
        var draft = draft("COMMENT");
        store.create(draft);
        var start = new java.util.concurrent.CountDownLatch(1);
        var finish = new java.util.concurrent.CountDownLatch(1);
        doAnswer(call -> {
            start.countDown();
            assertTrue(finish.await(5,java.util.concurrent.TimeUnit.SECONDS));
            return null;
        }).when(port).publish(any(),any());
        var writer = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> service.confirm(draft.runId(),"1001",0L,draft.items(),scope));
        try {
            assertTrue(start.await(5,java.util.concurrent.TimeUnit.SECONDS));
            assertEquals("PUBLISHING",service.confirm(draft.runId(),"1001",0L,draft.items(),scope).state());
        } finally { finish.countDown(); }
        assertEquals("PUBLISHED",writer.get().state());
        verify(port,times(1)).publish(any(),any());
    }
    @Test void definiteRejectionAllowsCorrectionButDoesNotMarkAnythingPublished() {
        var store = new MemoryCreatorDraftStore(); var port = mock(CreatorPublicationPort.class);
        var beans = new StaticListableBeanFactory(); beans.addBean("port",port);
        var service = new CreatorPublicationService(store,beans.getBeanProvider(CreatorPublicationPort.class));
        var draft = draft("DANMAKU"); store.create(draft);
        doThrow(new AgentException("INVALID_DRAFT","outside duration")).doNothing().when(port).publish(any(),any());
        assertThrows(AgentException.class,()->service.confirm(draft.runId(),draft.videoId(),draft.version(),draft.items(),scope));
        assertEquals("DRAFT",store.get(draft.runId()).state());
        var corrected = List.of(new CreatorDraft.Item("123","修改时间后的弹幕",500L));
        assertThrows(AgentException.class,()->service.confirm(draft.runId(),"1001",0L,corrected,scope));
        assertEquals("PUBLISHED",service.confirm(draft.runId(),draft.videoId(),store.get(draft.runId()).version(),corrected,scope).state());
    }
    @Test void cancelBeforeConfirmBlocksStalePublishAndPreservesVersionFencing() {
        var store = new MemoryCreatorDraftStore(); var port = mock(CreatorPublicationPort.class);
        var beans = new StaticListableBeanFactory(); beans.addBean("port",port);
        var service = new CreatorPublicationService(store,beans.getBeanProvider(CreatorPublicationPort.class));
        var draft = draft("COMMENT"); store.create(draft);
        assertThrows(AgentException.class,()->service.cancel(draft.runId(),"1002",0L,scope));
        assertThrows(AgentException.class,()->service.cancel(draft.runId(),"1001",99L,scope));
        var cancelled = service.cancel(draft.runId(),"1001",0L,scope);
        assertEquals("CANCELLED",cancelled.state());
        assertEquals(1L,cancelled.version());
        // Idempotent repeat cancel returns CANCELLED
        assertEquals("CANCELLED",service.cancel(draft.runId(),"1001",1L,scope).state());
        // Stale confirm with old version or current version is rejected and never publishes
        assertThrows(AgentException.class,()->service.confirm(draft.runId(),"1001",0L,draft.items(),scope));
        assertThrows(AgentException.class,()->service.confirm(draft.runId(),"1001",1L,draft.items(),scope));
        assertThrows(AgentException.class,()->service.retry(draft.runId(),"1001",1L,draft.items(),scope));
        verify(port,never()).publish(any(),any());
    }
    @Test void explicitRetryChecksReceiptFirstReusesFrozenIdsAndBlocksConflict() {
        var store = new MemoryCreatorDraftStore(); var port = mock(CreatorPublicationPort.class);
        var beans = new StaticListableBeanFactory(); beans.addBean("port",port);
        var service = new CreatorPublicationService(store,beans.getBeanProvider(CreatorPublicationPort.class));
        var draft = draft("COMMENT"); store.create(draft);
        var frozen = List.of(new CreatorDraft.Item("123","已冻结正文",null));
        // Initial confirm times out before reaching business server
        doThrow(new AgentException("BUSINESS_TIMEOUT","timeout")).doNothing().when(port).publish(any(),any());
        assertThrows(AgentException.class,()->service.confirm(draft.runId(),"1001",0L,frozen,scope));
        assertEquals("PUBLISHING",store.get(draft.runId()).state());
        // Cannot cancel once PUBLISHING
        assertThrows(AgentException.class,()->service.cancel(draft.runId(),"1001",0L,scope));
        // Retry rejects modified text or stale version
        assertThrows(AgentException.class,()->service.retry(draft.runId(),"1001",0L,List.of(new CreatorDraft.Item("123","篡改正文",null)),scope));
        assertThrows(AgentException.class,()->service.retry(draft.runId(),"1001",99L,frozen,scope));
        // Partial publish / conflict receipt blocks retry without calling publish again
        when(port.published(any(),eq(scope))).thenThrow(new AgentException("DRAFT_CONFLICT","partial"));
        assertThrows(AgentException.class,()->service.retry(draft.runId(),"1001",0L,frozen,scope));
        verify(port,times(1)).publish(any(),eq(scope));
        // Receipt confirms 0 items on business server -> explicit retry reuses exact frozen IDs and publishes
        reset(port);
        when(port.published(any(),eq(scope))).thenReturn(false);
        var published = service.retry(draft.runId(),"1001",0L,frozen,scope);
        assertEquals("PUBLISHED",published.state());
        assertEquals(frozen,published.items());
        verify(port,times(1)).publish(argThat(d -> d.items().equals(frozen) && d.version()==1L),eq(scope));
        // Already published retry returns PUBLISHED idempotently without re-publishing
        assertEquals("PUBLISHED",service.retry(draft.runId(),"1001",1L,frozen,scope).state());
        verify(port,times(1)).publish(any(),eq(scope));
    }
    @Test void explicitRetryReconcilesLostResponseWithoutDuplicatePublish() {
        var store = new MemoryCreatorDraftStore(); var port = mock(CreatorPublicationPort.class);
        var beans = new StaticListableBeanFactory(); beans.addBean("port",port);
        var service = new CreatorPublicationService(store,beans.getBeanProvider(CreatorPublicationPort.class));
        var draft = draft("DANMAKU"); store.create(draft);
        doThrow(new AgentException("BUSINESS_TIMEOUT","response lost")).when(port).publish(any(),any());
        assertThrows(AgentException.class,()->service.confirm(draft.runId(),"1001",0L,draft.items(),scope));
        // Business server actually received and saved the batch
        when(port.published(any(),eq(scope))).thenReturn(true);
        var reconciled = service.retry(draft.runId(),"1001",0L,draft.items(),scope);
        assertEquals("PUBLISHED",reconciled.state());
        verify(port,times(1)).publish(any(),eq(scope));
    }
}
