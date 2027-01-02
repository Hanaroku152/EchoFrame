package com.tianmu.agent.preparation;

import com.tianmu.agent.core.AgentTypes.Answer;
import com.tianmu.agent.core.DanmakuTarget;
import com.tianmu.agent.core.PreparationTypes.*;
import com.tianmu.agent.core.RequestContext;
import com.tianmu.agent.core.TaskTypes.Specification;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.regex.Pattern;

/** Proposes a goal task from explicit creator instructions; ambiguous targets stay in clarification. */
@Component
@ConditionalOnProperty(name="companion.enabled",havingValue="true",matchIfMissing=true)
public final class CompanionGoalTask {
    private static final Pattern COMMAND = Pattern.compile(
            "^(?:请|麻烦|帮我|帮忙|你|给我|以后|今后|从现在开始|每天|持续|长期|一直|自动|定期|继续|，|,)*"
            + "(取消关注|停止关注|撤销授权|撤销|暂停|恢复|开启|关闭|盯着|盯住|盯一下|关注|跟踪|监控|查看|列出)(.{0,100})$");

    public Optional<Result> prepare(String message, RequestContext page) {
        if (page!=null && page.viewerInput()!=null) return Optional.empty();
        String input=message.strip().replaceFirst("[。！!]$","");
        String[] parts=input.split("[，,]\\s*(?:尤其是|重点关注|主要关注|特别是)\\s*",2);
        String text=input.replace(" ","");
        String command=parts[0].replace(" ","");
        var match=COMMAND.matcher(command);
        if (!match.matches() || text.matches(".*(?:不要|不用|别再|能否|怎么|如何|是否|[？?；;]|然后|顺便|并且|为什么|什么意思).*")) return Optional.empty();
        String target=match.group(2);
        if (target.matches(".*(?:暂停|恢复|撤销|取消关注|关闭|开启).*")) return Optional.empty();
        boolean task=target.matches(".*(?:关注|任务|提醒|监控|自动检查|授权).*");
        boolean feedback=target.matches(".*(?:评论|弹幕|反馈).*");
        var action=switch(match.group(1)) {
            case "查看","列出" -> target.matches(".*(?:关注任务|任务列表|关注的视频|我的任务|长期任务|自动检查状态)") ? "LIST" : null;
            case "暂停" -> task || feedback ? "PAUSED" : null;
            case "恢复" -> task || feedback ? "ACTIVE" : null;
            case "撤销授权","停止关注","取消关注","撤销" -> "REVOKED";
            case "开启","关闭" -> text.contains("自动检查") ? (text.contains("开启")?"ENABLE":"DISABLE") : null;
            default -> feedback || target.contains("视频") ? "CREATE" : null;
        };
        if (action==null || !(task || feedback || text.contains("视频") || text.endsWith("撤销授权"))) return Optional.empty();
        if (text.matches(".*(?:播放|上传|直播|发布|发送|回复|生成报告).*") || command.contains("下载")) return Optional.empty();
        if (parts.length==2 && (!action.equals("CREATE") || parts[1].isBlank() || parts[1].length()>500
                || parts[1].matches("(?s).*(?:暂停|恢复|撤销|取消关注|关闭|开启|帮我|[\\r\\n]).*"))) return Optional.empty();
        var ids=DanmakuTarget.matcher(command).results().map(m->m.group(1)).distinct().toList();
        String video=ids.size()==1 && !target.matches(".*(?:和|、|以及)视频.*") ? ids.get(0) : ids.isEmpty() && page!=null
                && target.matches(".*(?:这期|这条|这个|当前).*") ? page.videoId() : null;
        var conditions=new LinkedHashMap<String,Object>();
        conditions.put("action",action);
        if (parts.length==2) conditions.put("objective",parts[1].strip());
        if (video!=null) conditions.put("video",video);
        else if (action.equals("CREATE") && ids.size()>1) conditions.put("candidates",ids);
        var spec=new Specification("companion.goal",conditions,Map.of());
        var request=new PreparedRequest(message,message,Emotion.UNKNOWN,Set.of(),Set.of("intent","understanding","emotion"),Intent.OTHER,spec);
        String reply=switch(action) {
            case "CREATE" -> video!=null
                    ? "已收到关注交办（视频 " + video + (parts.length==2 ? "，重点：" + parts[1].strip() : "") + "），正在为你创建关注。"
                    : ids.size()>1
                    ? "提到了多个视频（" + String.join("、",ids) + "），想持续关注哪一期？请选择具体视频，或取消。"
                    : "想持续关注哪一期？请选择具体视频，或取消。";
            case "LIST" -> "可以在「正在关注」里查看关注的视频和自动检查状态。";
            default -> "请核对要调整的任务，确认前不会改变设置。";
        };
        return Optional.of(new Result(Route.DIRECT,request,null,null,new Answer(reply,List.of())));
    }
}
