package com.tianmu.agent.core;

/** Page selection is an input hint, never an authorization grant. IDs stay strings on the wire. */
public record RequestContext(String videoId, String videoTitle, Long playbackMs, String sourceVersion,
                             @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                             ViewerInput viewerInput) {
    public static final String CREATOR_REPLY = "\n创作者追问：";

    public record ViewerInput(String title, java.util.List<String> quotes) {
        public ViewerInput {
            if (title==null || title.isBlank() || title.length()>80 || quotes==null || quotes.isEmpty()
                    || quotes.size()>3 || quotes.stream().anyMatch(q -> q==null || q.isBlank() || q.length()>350))
                throw new AgentException("INVALID_REQUEST","Invalid viewer references");
            quotes = java.util.List.copyOf(quotes);
        }
    }
    public RequestContext(String videoId,String videoTitle,Long playbackMs,String sourceVersion) {
        this(videoId,videoTitle,playbackMs,sourceVersion,null);
    }
    public RequestContext(String videoId) { this(videoId, "", null, null); }
    public RequestContext(String videoId,String videoTitle,Long playbackMs){this(videoId,videoTitle,playbackMs,null);}
    public String forParsing(String message) {
        // Only server-bound findings carry viewerInput. The suffix is for the author-facing answer.
        int reply = viewerInput == null ? -1 : message.indexOf(CREATOR_REPLY);
        if (reply > 0) message = message.substring(0, reply);
        return DanmakuTarget.matcher(message).find() ? message : message+"\n视频"+videoId;
    }
    public RequestContext {
        if (videoId == null || !videoId.matches("[1-9][0-9]{0,18}"))
            throw new AgentException("INVALID_REQUEST", "Invalid context videoId");
        try { Long.parseLong(videoId); }
        catch (NumberFormatException e) { throw new AgentException("INVALID_REQUEST", "Invalid context videoId"); }
        if(sourceVersion!=null && !sourceVersion.matches("[a-f0-9]{64}")) throw new AgentException("INVALID_REQUEST", "Invalid player source version");
        videoTitle = videoTitle == null ? "" : videoTitle;
        if (videoTitle.length() > 160 || playbackMs != null && (playbackMs < 0 || playbackMs > 3_600_000))
            throw new AgentException("INVALID_REQUEST", "Invalid page context");
    }
}
