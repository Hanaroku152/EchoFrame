package com.tianmu.agent.interaction;

import com.tianmu.agent.core.AnalysisContract;
import com.tianmu.agent.core.AgentTypes.ToolCall;
import com.tianmu.agent.tool.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CreatorDraftArgumentsTest {
    private ToolCall call(String tool, Object topic, boolean present) {
        Map<String,Object> item = new LinkedHashMap<>(); item.put("text","一条评论");
        if (tool.equals("prepare_danmaku_draft")) item.put("playback_ms",1000);
        if (present) item.put("feedback_topic_id",topic);
        return new ToolCall(tool,Map.of("video_id",1001,"video_evidence_id","video-evidence","items",List.of(item)),"provider-id");
    }
    @Test void findingDraftNumbersNeedVideoEvidenceBeforeTheAuthorReviewsThem() {
        var context=mock(ToolContext.class);
        var evidence=mock(com.tianmu.agent.core.AgentTypes.Evidence.class);
        var video=mock(com.tianmu.agent.core.VideoContent.Facts.class);
        when(context.hasViewerInput()).thenReturn(true);
        when(context.evidence("v")).thenReturn(evidence);
        when(evidence.videoContent()).thenReturn(video);
        when(video.summary()).thenReturn("Windows x64 安装包");
        when(video.transcript()).thenReturn("课程第一节");
        when(video.moments()).thenReturn(List.of(new com.tianmu.agent.core.VideoContent.Moment(17000,"JDK 21")));
        var draft=new ToolCall("prepare_comment_draft",Map.of("video_evidence_id","v","items",List.of(
                Map.of("text","我用的是 JDK １７，和 21 都兼容。"),Map.of("text","这里演示 Windows x64 上的 JDK 21。"))));
        assertEquals(List.of(new ToolArguments.Issue("items[0].text",ToolArguments.Problem.UNSUPPORTED_NUMBER)),
                CreatorDraftPreparation.preflight(draft,context).issues());
        when(context.hasViewerInput()).thenReturn(false);
        assertTrue(CreatorDraftPreparation.preflight(draft,context).valid());
    }
    @Test void flagsModelPromisesAndUnsupportedVideoClaimsEvenWithFeedbackSelected() {
        var context=mock(ToolContext.class);
        when(context.analysisContract()).thenReturn(new AnalysisContract(Set.of(AnalysisContract.Source.COMMENT),true));
        for (var text:List.of("正在补一段 JDK bin 目录加入 Path 的演示，稍后更新。",
                "后面补一期 Path 配置吧。","下一期补上 Path 配置的完整步骤","马上补。",
                "我整理一份图文步骤发出来。","下 一 期 我 会 补 拍。")) {
            var call=new ToolCall("prepare_comment_draft",Map.of("items",List.of(Map.of("text",text))));
            var result=CreatorDraftPreparation.preflight(call,context);
            assertEquals(List.of(new ToolArguments.Issue("items[0].text",ToolArguments.Problem.AUTHOR_COMMITMENT)),result.issues(),text);
        }
        var items=List.of("Path 里要加的是 JDK 的 bin 目录。","这段采样画面里没看到设置界面。",
                "下一期想看什么？","如果找不到 java，可以先检查 Path。","视频里没有演示环境变量。","终端显示系统正在更新。")
                .stream().map(text->Map.of("text",text)).toList();
        var result=CreatorDraftPreparation.preflight(new ToolCall("prepare_comment_draft",Map.of("items",items)),context);
        assertEquals(List.of(new ToolArguments.Issue("items[4].text",ToolArguments.Problem.VIDEO_OVERCLAIM)),result.issues());
    }
    @Test void feedbackAndClaimIssuesAreReportedTogetherWithoutEchoingText() {
        var items=Collections.nCopies(10,Map.of("text","这期确实漏讲了，马上补。","feedback_topic_id","unselected"));
        var result=CreatorDraftPreparation.preflight(new ToolCall("prepare_danmaku_draft",Map.of("items",items)),mock(ToolContext.class));
        assertTrue(result.truncated());
        assertEquals(8,result.issues().size());
        assertEquals(List.of(ToolArguments.Problem.FEEDBACK_NOT_SELECTED,ToolArguments.Problem.AUTHOR_COMMITMENT,
                ToolArguments.Problem.VIDEO_OVERCLAIM),result.issues().stream().limit(3).map(ToolArguments.Issue::code).toList());
    }
    @Test void distinguishesObservedFramesFromAnUninterruptedSequence() {
        var items = List.of("视频里装完 JDK 17 后直接跑了 java -version。","画面中看到了安装窗口和终端。",
                "装完后可以直接打开新终端。").stream().map(text -> Map.of("text",text)).toList();
        var result = CreatorDraftPreparation.preflight(new ToolCall("prepare_comment_draft",Map.of("items",items)),mock(ToolContext.class));
        assertEquals(List.of(new ToolArguments.Issue("items[0].text",ToolArguments.Problem.VIDEO_OVERCLAIM)),result.issues());
    }

    @Test void requestsCorrectionForUnverifiedScopeDiagnosisButAllowsChecks() {
        var items = List.of("检查一下是不是加到了用户变量而不是系统变量，或者终端没重启。",
                "Path 必须加到系统环境变量。","检查当前终端能否找到 java。","用户变量和系统变量作用范围不同。","Path 并非必须加到系统环境变量。")
                .stream().map(text -> Map.of("text",text)).toList();
        for (String tool : List.of("prepare_comment_draft","prepare_danmaku_draft")) {
            var result = CreatorDraftPreparation.preflight(new ToolCall(tool,Map.of("items",items)),mock(ToolContext.class));
            assertEquals(List.of(new ToolArguments.Issue("items[0].text",ToolArguments.Problem.UNSUPPORTED_DIAGNOSIS),
                    new ToolArguments.Issue("items[1].text",ToolArguments.Problem.UNSUPPORTED_DIAGNOSIS)),result.issues());
        }
    }

    @Test void blankOptionalTopicsAreRemovedBeforeSchemaValidationWithoutMutatingOriginal() {
        for (String name : List.of("prepare_comment_draft","prepare_danmaku_draft")) for(Object value : Arrays.asList(null,"", "  ")) {
            ToolCall original=call(name,value,true), normalized=CreatorDraftPreparation.normalize(original);
            assertTrue(ToolArguments.inspect(normalized,new ToolCatalog().all().get(name)).valid());
            assertFalse(((Map<?,?>)((List<?>)normalized.arguments().get("items")).get(0)).containsKey("feedback_topic_id"));
            assertTrue(((Map<?,?>)((List<?>)original.arguments().get("items")).get(0)).containsKey("feedback_topic_id"));
            assertEquals("provider-id",normalized.providerCallId());
        }
    }
    @Test void nonemptyTopicWithoutSelectedFeedbackGetsCorrectableIssue() {
        var context=mock(ToolContext.class);
        var result=CreatorDraftPreparation.preflight(call("prepare_comment_draft","topic-1",true),context);
        assertEquals(ToolArguments.Problem.FEEDBACK_NOT_SELECTED,result.issues().get(0).code());
        assertEquals("items[0].feedback_topic_id",result.issues().get(0).path());
        when(context.analysisContract()).thenReturn(new AnalysisContract(Set.of(AnalysisContract.Source.COMMENT),true));
        assertTrue(CreatorDraftPreparation.preflight(call("prepare_comment_draft","topic-1",true),context).valid());
    }
}
