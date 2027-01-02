package com.tianmu.agent.interaction;

import com.tianmu.agent.core.*;
import com.tianmu.agent.core.AgentTypes.*;
import com.tianmu.agent.tool.*;
import java.util.*;
import java.util.regex.Pattern;

/** Shared draft admission. Comment and timed danmaku tools have distinct schemas and the same publication boundary. */
public final class CreatorDraftPreparation {
    // Keep author commitments in the human editor, outside model-generated drafts.
    private static final Pattern COMMITMENT = Pattern.compile(
            "(?:下(?:一|个|一个)?(?:期|集|条视频)|后面|稍后|接下来|回头|晚点|明天|马上|后续|我(?:们)?会|正在(?=补))"
            + "[，,]?(?:我(?:们)?)?(?:一定|再|会|就|专门|给大家|给你们){0,4}"
            + "(?:补(?:上|充|一|发|录|拍|更|做|讲|个|写|到|在|[，。！!～~]|$)|更新|上传|发布|出一[期集]|讲解|带大家|发(?:一|到|在)|安排上)"
            + "|我(?:们)?(?:整理|写|做|录)[^，。！？]{0,24}(?:发出来|发给大家|发到评论区)");
    private static final Pattern WHOLE_VIDEO = Pattern.compile(
            "(?:全片|整(?:个视频|期视频|期)|这期|本期|视频里)(?:确实|都|完全|一直|从头到尾|根本){0,3}"
            + "(?:漏讲|漏了|跳过了|没(?:有)?(?:提到|讲|演示|展示|出现|说过))");
    private static final Pattern CONTINUOUS_ACTION = Pattern.compile(
            "(?:视频里|画面中|片段里|看到)[^，。！？]{1,32}(?:后|完|接着|随后)(?:就)?直接[^，。！？]{1,8}了");
    private static final Pattern CONFIG_DIAGNOSIS = Pattern.compile(
            "(?:是不是|是否|可能是|因为|原因是|误加到|错加到)[^，。！？]{0,18}用户(?:环境)?变量(?:里|中)?(?:而非|而不是|不是)系统(?:环境)?变量"
            + "|(?i:path)(?:变量)?(?:必须|只能)(?:加|配|设置|添加)(?:在|到)?系统(?:环境)?变量");
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(?:\\.[0-9]+)*");
    private final CreatorDraftStore drafts;
    public CreatorDraftPreparation(CreatorDraftStore drafts){this.drafts=drafts;}
    public static ToolCall normalize(ToolCall call) {
        if (!(call.arguments().get("items") instanceof List<?> items)) return call;
        var normalized = new ArrayList<Object>();
        for (Object raw : items) {
            if (!(raw instanceof Map<?,?> item)) { normalized.add(raw); continue; }
            var copy = new LinkedHashMap<Object,Object>(item);
            Object topic = copy.get("feedback_topic_id");
            if (topic == null || topic instanceof String text && text.isBlank()) copy.remove("feedback_topic_id");
            normalized.add(copy);
        }
        var args = new LinkedHashMap<String,Object>(call.arguments()); args.put("items", normalized);
        return new ToolCall(call.name(),args,call.providerCallId(),call.providerGroupId(),call.assistantText(),call.reasoningContent());
    }
    private static Set<String> numbers(String text) {
        var result = new HashSet<String>();
        var matcher = NUMBER.matcher(java.text.Normalizer.normalize(text,java.text.Normalizer.Form.NFKC));
        while (matcher.find()) result.add(matcher.group());
        return result;
    }
    public static ToolArguments.Validation preflight(ToolCall call, ToolContext context) {
        var contract = context.analysisContract();
        boolean feedback = contract != null && !contract.textSources().isEmpty();
        var items = (List<?>) call.arguments().get("items");
        var issues = new ArrayList<ToolArguments.Issue>();
        Set<String> supported = null;
        if (context.hasViewerInput()) {
            var facts = context.evidence(ToolArguments.text(call,"video_evidence_id")).videoContent();
            if (facts!=null) {
                // Resource IDs, frame timestamps and viewer guesses do not support numbers in the public text.
                supported = numbers(facts.summary()+" "+facts.transcript());
                for (var moment : facts.moments()) supported.addAll(numbers(moment.observation()));
            }
        }
        for (int i=0;i<items.size();i++) {
            var item = (Map<?,?>)items.get(i);
            String path = "items["+i+"].";
            if (!feedback && item.containsKey("feedback_topic_id"))
                issues.add(new ToolArguments.Issue(path+"feedback_topic_id",ToolArguments.Problem.FEEDBACK_NOT_SELECTED));
            String text = ((String)item.get("text")).replaceAll("[\\s\\p{Z}\\p{Cf}]+","");
            if (supported!=null && !supported.containsAll(numbers((String)item.get("text"))))
                issues.add(new ToolArguments.Issue(path+"text",ToolArguments.Problem.UNSUPPORTED_NUMBER));
            if (COMMITMENT.matcher(text).find())
                issues.add(new ToolArguments.Issue(path+"text",ToolArguments.Problem.AUTHOR_COMMITMENT));
            if (CONFIG_DIAGNOSIS.matcher(text).find())
                issues.add(new ToolArguments.Issue(path+"text",ToolArguments.Problem.UNSUPPORTED_DIAGNOSIS));
            if (WHOLE_VIDEO.matcher(text).find() || CONTINUOUS_ACTION.matcher(text).find())
                issues.add(new ToolArguments.Issue(path+"text",ToolArguments.Problem.VIDEO_OVERCLAIM));
        }
        return new ToolArguments.Validation(issues.subList(0,Math.min(8,issues.size())),issues.size()>8);
    }
    public ToolResult prepare(String tool,String kind,ToolCall call,ToolContext context){
        long videoId=ToolArguments.integer(call,"video_id");var evidence=context.evidence(ToolArguments.text(call,"video_evidence_id"));
        if(evidence.videoContent()==null || evidence.videoContent().videoId()!=videoId)throw new AgentException("INVALID_EVIDENCE","Read this video's content first");
        context.checkVideoQuery(videoId,evidence.videoContent().startMs(),evidence.videoContent().endMs());context.checkCreatorDraft(videoId,kind);
        Evidence feedback=call.arguments().containsKey("feedback_evidence_id")?context.evidence(ToolArguments.text(call,"feedback_evidence_id")):null;
        var contract=context.analysisContract();boolean required=contract!=null && !contract.textSources().isEmpty();
        if(required && feedback==null)throw new AgentException("INVALID_EVIDENCE","This draft requires the frozen feedback analysis");
        if(feedback!=null){
            if(feedback.feedback()==null || feedback.feedback().request().query().videoId()!=videoId || !required)
                throw new AgentException("TASK_CONSTRAINT_VIOLATION","Feedback is not selected for this draft");
            context.checkFeedback(feedback.feedback().request());
        }
        List<CreatorDraft.Item> items=new ArrayList<>();Map<String,String> references=new LinkedHashMap<>();
        for(Object raw:(List<?>)call.arguments().get("items")){
            Map<?,?> item=(Map<?,?>)raw;Long at=item.containsKey("playback_ms")?new java.math.BigDecimal(item.get("playback_ms").toString()).longValueExact():null;
            if(at!=null && (at<evidence.videoContent().startMs() || at>=evidence.videoContent().endMs()))throw new AgentException("INVALID_DRAFT","Danmaku position must be inside the analyzed playback interval");
            String id;do{id=Long.toString(UUID.randomUUID().getMostSignificantBits()&Long.MAX_VALUE);}while(id.equals("0"));
            if(required){
                Object topic=item.get("feedback_topic_id");if(!(topic instanceof String ref) || ref.isBlank())throw new AgentException("INVALID_DRAFT","Feedback-driven drafts require an item-level topic reference");
                context.checkFeedbackTopic(feedback,ref);references.put(id,ref);
            }else if(item.containsKey("feedback_topic_id"))throw new AgentException("INVALID_DRAFT","No feedback evidence selected");
            items.add(new CreatorDraft.Item(id,(String)item.get("text"),at));
        }
        CreatorDraft.validate(kind,items);var scope=context.scope();
        var basis=new CreatorDraft.Basis(evidence.id(),feedback==null?null:feedback.id(),references);
        var draft=new CreatorDraft(context.runId(),scope.tenantId(),scope.userId(),Long.toString(videoId),kind,"DRAFT",items,basis);
        context.checkpoint();drafts.create(draft);var ids=new ArrayList<String>();ids.add(evidence.id());if(feedback!=null)ids.add(feedback.id());
        return new ToolResult(tool,Map.of("draft_ready",true,"count",items.size(),"kind",kind),evidence.id(),new Answer("已生成"+items.size()+"条"+(kind.equals("COMMENT")?"评论":"弹幕")+"草稿。请在下方预览、修改并勾选，确认后才会用你的作者账号发送。",ids));
    }
}
