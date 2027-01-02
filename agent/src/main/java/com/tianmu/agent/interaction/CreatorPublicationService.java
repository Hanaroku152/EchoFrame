package com.tianmu.agent.interaction;

import com.tianmu.agent.core.AgentException;
import com.tianmu.agent.core.AgentTypes.AccessScope;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.ObjectProvider;
import java.util.*;

@Service
public final class CreatorPublicationService {
    private final CreatorDraftStore drafts;
    private final ObjectProvider<CreatorPublicationPort> publications;
    public CreatorPublicationService(CreatorDraftStore drafts, ObjectProvider<CreatorPublicationPort> publications) {
        this.drafts = drafts; this.publications = publications;
    }
    public CreatorDraft owned(UUID runId, AccessScope scope) {
        CreatorDraft draft = drafts.get(runId);
        if (draft == null) return null;
        if (!draft.tenantId().equals(scope.tenantId()) || !draft.userId().equals(scope.userId())
                || !scope.videoIds().contains(Long.parseLong(draft.videoId())))
            throw new AgentException("FORBIDDEN", "只能操作本人视频的草稿。");
        return draft;
    }
    public CreatorDraft status(UUID runId, AccessScope scope) {
        var draft = owned(runId,scope);
        if (draft==null || !"PUBLISHING".equals(draft.state())) return draft;
        var port = publications.getIfAvailable();
        if (port==null || !port.published(draft,scope)) return draft;
        return complete(draft,scope);
    }

    public CreatorDraft confirm(UUID runId, String videoId, Long version, List<CreatorDraft.Item> selected, AccessScope scope) {
        CreatorDraft draft = owned(runId, scope);
        if (draft == null) throw new AgentException("DRAFT_NOT_FOUND", "草稿不存在。");
        if (!draft.videoId().equals(videoId) || version==null || version!=draft.version())
            throw new AgentException("DRAFT_CONFLICT", "视频或草稿版本已变化，请重新核对。");
        if (draft.state().equals("CANCELLED"))
            throw new AgentException("DRAFT_CONFLICT", "草稿已取消，不能发送。");
        CreatorDraft.validate(draft.kind(), selected);
        Set<String> known = new HashSet<>(); draft.items().forEach(item -> known.add(item.id()));
        if (selected.stream().anyMatch(item -> !known.contains(item.id()))) throw new AgentException("INVALID_DRAFT", "只能发送预览中的草稿。");
        CreatorPublicationPort port = publications.getIfAvailable();
        if (port == null && !draft.state().equals("PUBLISHED")) throw new AgentException("PUBLICATION_UNAVAILABLE", "当前环境尚未接入发送服务。");
        boolean send = draft.state().equals("DRAFT");
        if (send) {
            CreatorDraft frozen = draft.with("PUBLISHING", selected);
            if (!drafts.replace(draft, frozen)) throw new AgentException("DRAFT_CONFLICT", "草稿状态已更新，请刷新。");
            draft = frozen;
        } else if (!draft.items().equals(selected)) {
            throw new AgentException("DRAFT_CONFLICT", "发送已开始，重试必须使用已确认的原文和时间。");
        }
        if (draft.state().equals("PUBLISHED")) return draft;
        // Only the winner of DRAFT -> PUBLISHING may write. Subsequent requests only reconcile.
        if (!send) return status(runId,scope);
        try { port.publish(draft, scope); }
        catch (AgentException error) {
            // These responses prove no publication occurred (validation/authorization failed, batch transaction rolled back).
            // Unknown failures and timeouts must keep the payload frozen.
            if (Set.of("INVALID_DRAFT", "FORBIDDEN", "UNAUTHORIZED", "AUTH_CONTEXT_EXPIRED").contains(error.code()))
                drafts.replace(draft, draft.with("DRAFT", draft.items()));
            throw error;
        }
        return complete(draft,scope);
    }

    public CreatorDraft cancel(UUID runId, String videoId, Long version, AccessScope scope) {
        CreatorDraft draft = owned(runId, scope);
        if (draft == null) throw new AgentException("DRAFT_NOT_FOUND", "草稿不存在。");
        if (draft.state().equals("CANCELLED")) return draft;
        if (!draft.videoId().equals(videoId) || version == null || version != draft.version())
            throw new AgentException("DRAFT_CONFLICT", "视频或草稿版本已变化，请刷新后再操作。");
        if (!draft.state().equals("DRAFT"))
            throw new AgentException("DRAFT_CONFLICT", "草稿已进入发送或完成流程，不能取消。");
        CreatorDraft cancelled = draft.with("CANCELLED", draft.items());
        if (!drafts.replace(draft, cancelled)) throw new AgentException("DRAFT_CONFLICT", "草稿状态已更新，请刷新。");
        return cancelled;
    }

    public CreatorDraft retry(UUID runId, String videoId, Long version, List<CreatorDraft.Item> selected, AccessScope scope) {
        CreatorDraft draft = owned(runId, scope);
        if (draft == null) throw new AgentException("DRAFT_NOT_FOUND", "草稿不存在。");
        if (!draft.videoId().equals(videoId) || version == null || version != draft.version())
            throw new AgentException("DRAFT_CONFLICT", "视频或草稿版本已变化，请先刷新核对。");
        if (draft.state().equals("PUBLISHED")) return draft;
        if (!draft.state().equals("PUBLISHING"))
            throw new AgentException("DRAFT_CONFLICT", "当前状态不支持按原编号重发，请刷新核对。");
        CreatorDraft.validate(draft.kind(), selected);
        if (!draft.items().equals(selected))
            throw new AgentException("DRAFT_CONFLICT", "重试必须沿用已冻结的原编号、原文和时间。");
        CreatorPublicationPort port = publications.getIfAvailable();
        if (port == null) throw new AgentException("PUBLICATION_UNAVAILABLE", "当前环境尚未接入发送服务。");
        // Always reconcile business receipt first; never resend if already published or partially conflicted.
        if (port.published(draft, scope)) return complete(draft, scope);
        CreatorDraft attempt = draft.retryAttempt();
        if (!drafts.replace(draft, attempt)) throw new AgentException("DRAFT_CONFLICT", "草稿状态已更新，请刷新。");
        port.publish(attempt, scope);
        return complete(attempt, scope);
    }

    private CreatorDraft complete(CreatorDraft draft, AccessScope scope) {
        CreatorDraft published = draft.with("PUBLISHED", draft.items());
        if (!drafts.replace(draft, published)) {
            CreatorDraft current = owned(draft.runId(), scope);
            if (current != null && current.equals(published)) return current;
            throw new AgentException("DRAFT_CONFLICT", "请刷新以确认发送结果。");
        }
        return published;
    }
}
